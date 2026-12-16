#!/usr/bin/env python3
"""Roaming-aware connect helper for RemoteTail.

Selection order (Wi-Fi preferred, Tailscale fallback):
  1. `wifi_hosts` from nodes.yaml (plus cached `wifi_seen`) -- probe each with
     a 1.5s TCP connect + RT01 auth, first to answer wins.
  2. `host` (Tailscale) with normal timeouts.

After a successful Tailscale-path connect, `hello` is sent; the optional
`addresses` block is used to re-probe LAN candidates and atomically update
`wifi_hosts` / `wifi_seen` in nodes.yaml. If the phone runs an older build
(no `addresses` key), we fall back to `ip -4 -o addr show` over the shell
(needs the shell channel) and probe those.

Usage:
    from rt_connect import load_nodes, connect_with_fallback
    rt, via, chosen = connect_with_fallback("Fold 8")
"""
import datetime
import json
import os
import re
import socket
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rt_ui import RemoteTail  # noqa: E402

NODES_PATH = os.environ.get(
    "REMOTETAIL_NODES",
    os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                 "references", "nodes.yaml"),
)


def load_nodes(path=None):
    """Parse the simple nodes.yaml subset (list of flat maps) without PyYAML."""
    path = path or NODES_PATH
    nodes, cur = [], None
    with open(path) as fh:
        for raw in fh:
            line = raw.rstrip("\n")
            s = line.strip()
            if not s or s.startswith("#"):
                continue
            m = re.match(r"^-\s+([a-zA-Z_][\w-]*):\s*(.*)$", s)
            if m:
                if cur:
                    nodes.append(cur)
                cur = {}
                key, val = m.group(1), m.group(2).strip().strip('"').strip("'")
                cur[key] = _scalar(val)
                continue
            m = re.match(r"^([a-zA-Z_][\w-]*):\s*(.*)$", s)
            if m and cur is not None:
                key, val = m.group(1), m.group(2).strip().strip('"').strip("'")
                cur[key] = _scalar(val)
    if cur:
        nodes.append(cur)
    for n in nodes:
        wh = n.get("wifi_hosts")
        if isinstance(wh, str):
            n["wifi_hosts"] = [x for x in re.split(r"[,\s]+", wh) if x]
        elif wh is None:
            n["wifi_hosts"] = []
        n["port"] = int(n.get("port", 5555))
    return nodes


def _scalar(v):
    v = v.strip()
    if v.startswith("[") and v.endswith("]"):
        inner = v[1:-1].strip()
        return [x.strip().strip('"').strip("'") for x in inner.split(",") if x.strip()]
    return v


def find_node(nodes, query):
    """Match by name (case-insensitive) or exact host."""
    q = (query or "").strip().lower()
    for n in nodes:
        if str(n.get("name", "")).lower() == q or str(n.get("host", "")) == query:
            return n
    for n in nodes:
        if q and q in str(n.get("name", "")).lower():
            return n
    raise KeyError("node %r not found in nodes.yaml" % query)


def _probe(host, port, tok, timeout=1.5):
    try:
        rt = RemoteTail(host, port, tok, connect_timeout=timeout, auth_timeout=timeout)
        return rt
    except Exception:
        return None


def _tcp_probe(host, port, timeout=1.5):
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def _update_wifi_hosts(path, name, hosts):
    """Line-targeted rewrite of wifi_hosts/wifi_seen for one node."""
    with open(path) as fh:
        lines = fh.readlines()
    out, in_node, node_indent, done = [], False, None, False
    today = datetime.date.today().isoformat()
    i = 0
    while i < len(lines):
        line = lines[i]
        stripped = line.strip()
        m_node = re.match(r"^(\s*)-\s+name:\s*[\'\"]?([^\'\"\n]+)[\'\"]?\s*$", line)
        if m_node:
            in_node = m_node.group(2).strip().lower() == str(name).lower()
            node_indent = len(m_node.group(1))
            out.append(line); i += 1; continue
        if in_node and stripped and not line.startswith(" " * ((node_indent or 0) + 1)) and stripped.startswith("-"):
            in_node = False  # next node block
        if in_node and re.match(r"^\s*wifi_(hosts|seen):", line):
            i += 1  # drop old key
            continue
        if in_node and not done and stripped.startswith("notes:"):
            indent = line[:len(line) - len(line.lstrip())]
            out.append("%swifi_hosts: [%s]\n" % (indent, ", ".join(hosts)))
            out.append("%swifi_seen: %s\n" % (indent, today))
            done = True
        out.append(line); i += 1
    if in_node and not done:
        out.append("  wifi_hosts: [%s]\n" % ", ".join(hosts))
        out.append("  wifi_seen: %s\n" % today)
    tmp = path + ".tmp"
    with open(tmp, "w") as fh:
        fh.writelines(out)
    os.replace(tmp, path)


def refresh_wifi_hosts(rt, node, path=NODES_PATH):
    """Ask the phone for its addresses (hello, else shell fallback) and re-probe."""
    addrs = None
    try:
        from rt_ui import _send_frame, _read_frame, FLAG_JSON
        _send_frame(rt.s, FLAG_JSON, json.dumps({"type": "hello"}))
        _, payload = _read_frame(rt.s, 5)
        data = json.loads(payload.decode("utf-8", "replace"))
        addrs = data.get("addresses") or {}
    except Exception:
        addrs = None
    lan = []
    if isinstance(addrs, dict):
        lan = [a for a in (addrs.get("lan") or []) if a]
    if not lan:
        try:
            out, _ = rt.shell("ip -4 -o addr show scope global 2>/dev/null || ifconfig 2>/dev/null")
            for m in re.finditer(r"inet\s+(\d+\.\d+\.\d+\.\d+)", out):
                ip = m.group(1)
                if not ip.startswith(("100.", "127.")):
                    lan.append(ip)
        except Exception:
            pass
    good = [ip for ip in dict.fromkeys(lan) if _tcp_probe(ip, int(node.get("port", 5555)))]
    if good:
        try:
            _update_wifi_hosts(path, node.get("name"), good)
        except Exception as e:
            sys.stderr.write("[remotetail] wifi_hosts update failed: %s\n" % e)
    return good


def connect_with_fallback(query, nodes_path=None):
    path = nodes_path or NODES_PATH
    nodes = load_nodes(path)
    node = find_node(nodes, query)
    port = int(node.get("port", 5555))
    token = node.get("token", "")
    wifi_hosts = node.get("wifi_hosts") or []
    wifi_reason = "no wifi_hosts known"
    for h in wifi_hosts:
        rt = _probe(h, port, token, timeout=1.5)
        if rt is not None:
            sys.stderr.write("[remotetail] via wifi %s\n" % h)
            return rt, "wifi", h
        wifi_reason = "probe failed"
    rt = RemoteTail(node["host"], port, token)  # raises on failure
    endpoint = node["host"]
    if node.get("port"):
        endpoint = "%s:%s" % (endpoint, node["port"])
    sys.stderr.write("[remotetail] via %s %s (wifi unreachable: %s)\n" % (node.get("primary_label", "tailscale"), endpoint, wifi_reason))
    try:
        refresh_wifi_hosts(rt, node, path)
    except Exception as e:
        sys.stderr.write("[remotetail] wifi refresh failed: %s\n" % e)
    return rt, "tailscale", node["host"]


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.stderr.write("usage: rt_connect.py <node-name-or-host>\n")
        sys.exit(2)
    rt, via, chosen = connect_with_fallback(sys.argv[1])
    out, code = rt.shell("id")
    sys.stdout.write(out + "\n[exit=%s via=%s %s]\n" % (code, via, chosen))
    rt.close()
