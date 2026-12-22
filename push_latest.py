#!/usr/bin/env python3
"""Deliver the latest RemoteTail APK to the phone over RemoteTail push.

Usage:
    RT_HOST=<tailscale-ip> RT_TOKEN=<token> python3 push_latest.py [apk-path]

Host/port/token are NOT hardcoded: pass them via argv / env
(RT_HOST, RT_PORT, RT_TOKEN). The token may also come from
REMOTETAIL_TOKEN or the repo-relative ``skill/references/nodes.yaml``
(containing {host, port, token} entries) named by $RT_NODES_YAML.

Flow (store-then-install aware):
  1. push with an EMPTY path -> the server stores the APK in the app
     cache (``uploadTarget()``) and replies {"status":"stored",...},
     then runs its built-in ``cat <stored> | pm install -r -d -S <size>``
     step. We read until the done/FIN frame (or EOF on self-install).
  2. Explicit install shell step (on the same session if still alive,
     else a fresh connection): copy the stored cache file to Download,
     md5-verify it, and if the server's built-in install did not already
     apply (check via dumpsys when --install is given), run
     ``pm install -r -d`` from a shell-staged copy.

Exit codes:
  0  Download copy present and md5 matches the local APK
  1  missing host/token, auth failed / connection refused
  2  push never reported "stored"
  3  Download copy missing or md5 mismatch
  4  cleanup (rm) failed (Download copy is still valid)

Chunking note (important, learned the hard way):
  handlePush expects ONE binary frame for the whole APK. Sending the APK
  as multiple binary frames makes the server store only the first chunk
  (65536 bytes). A single multi-MB frame is what the protocol wants;
  sendall handles it. Do not "optimize" this into chunks.

The token must never be printed to stdout.
"""
import hashlib
import json
import os
import socket
import struct
import sys

REPO_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_APK = os.path.join(
    REPO_DIR, "app/build/outputs/apk/debug/app-debug.apk")
PORT = 5555
DOWNLOAD_PATH = "/sdcard/Download/remotetail-latest.apk"
MAGIC = b"RT01"
FLAG_JSON = 1
FLAG_BINARY = 2
FLAG_FIN = 4


def load_nodes():
    """Return list of {host, port, token} dicts from the nodes registry.

    Path: $RT_NODES_YAML if set, else the repo-relative
    skill/references/nodes.yaml (gitignored live registry).
    """
    cfg = os.environ.get("RT_NODES_YAML") or os.path.join(
        REPO_DIR, "skill/references/nodes.yaml")
    nodes = []
    try:
        with open(cfg) as f:
            cur = None
            for raw in f:
                line = raw.strip()
                if line.startswith("- "):
                    if cur:
                        nodes.append(cur)
                    cur = {}
                    line = line[2:].strip()
                    if not line:
                        continue
                if ":" not in line:
                    continue
                key, val = line.split(":", 1)
                key = key.strip()
                val = val.strip().strip('"').strip("'")
                if cur is None:
                    cur = {}
                if key in ("host", "port", "token"):
                    cur[key] = val
            if cur:
                nodes.append(cur)
    except OSError:
        pass
    return nodes


def resolve(host_arg, token_arg):
    """Resolve (host, port, token) from argv/env/nodes.yaml. No defaults
    except port 5555. Returns (host, port, token) with '' for missing.

    Supports 'host:port' combined format for Tailscale addresses.
    """
    import re
    nodes = load_nodes()
    node = nodes[0] if nodes else {}
    host_raw = host_arg or os.environ.get("RT_HOST", "") or node.get("host", "")
    # Parse combined host:port format (e.g., "100.97.30.56:5555")
    if ":" in host_raw and not host_raw.count(".") == 3:  # IPv4 has 3 dots
        parts = host_raw.rsplit(":", 1)
        host_raw, port_s = parts[0], parts[1]
    else:
        port_s = os.environ.get("RT_PORT", "") or node.get("port", "") or str(PORT)
    try:
        port = int(port_s)
    except ValueError:
        port = PORT
    token = (token_arg or os.environ.get("RT_TOKEN", "")
             or os.environ.get("REMOTETAIL_TOKEN", "")
             or node.get("token", ""))
    if token and "FILL ME" in token:
        token = ""
    return host_raw, port, token


def send_frame(sock, flags, payload=b""):
    if isinstance(payload, (str, bytes)):
        payload = payload.encode() if isinstance(payload, str) else payload
    buf = MAGIC + struct.pack(">II", flags, len(payload)) + payload
    view = memoryview(buf)
    while view:
        n = sock.send(view)
        view = view[n:]


def read_exact(sock, n):
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError(f"EOF after {len(buf)}/{n} bytes")
        buf += chunk
    return buf


def read_frame(sock, timeout=120):
    sock.settimeout(timeout)
    hdr = read_exact(sock, 12)
    flags, length = struct.unpack(">II", hdr[4:12])
    assert hdr[:4] == MAGIC, hdr[:4]
    payload = read_exact(sock, length) if length else b""
    return flags, payload


def connect(host, port, token):
    s = socket.create_connection((host, port), timeout=10)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    send_frame(s, FLAG_JSON, json.dumps({"token": token}))
    _, p = read_frame(s, 20)
    if b"authenticated" not in p:
        s.close()
        raise RuntimeError(f"auth rejected (token wrong or whitelist block): {p[:200]!r}")
    return s


def shell(sock, cmd, timeout=120):
    send_frame(sock, FLAG_JSON, json.dumps({"type": "shell", "command": cmd}))
    lines = []
    done = False
    while True:
        flags, p = read_frame(sock, timeout)
        if flags & FLAG_JSON:
            txt = p.decode("utf-8", "replace")
            if '"done"' in txt:
                done = True
                nm = txt.split('"exit":"')[-1].split('"')[0] if '"exit":"' in txt else "?"
                return "".join(lines), nm, done
            lines.append(txt)
        elif flags & FLAG_FIN:
            return "".join(lines), "?", done
        else:
            lines.append(p.decode("utf-8", "replace"))


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    flags = {a for a in sys.argv[1:] if a.startswith("--")}
    host_arg = args[0] if len(args) > 0 else ""
    token_arg = args[1] if len(args) > 1 else ""
    apk_path = args[2] if len(args) > 2 else None

    host, port, token = resolve(host_arg, token_arg)
    if not host:
        print("ERROR: no host (pass argv host or set RT_HOST, or fill "
              "skill/references/nodes.yaml)", file=sys.stderr)
        return 1
    if not token:
        print("ERROR: no token (set RT_TOKEN/REMOTETAIL_TOKEN or fill "
              "skill/references/nodes.yaml)", file=sys.stderr)
        return 1

    APK_PATH = apk_path or DEFAULT_APK
    if not os.path.exists(APK_PATH):
        print(f"ERROR: APK not found at {APK_PATH}", file=sys.stderr)
        return 1
    data = open(APK_PATH, "rb").read()
    expected = hashlib.md5(data).hexdigest()
    print(f"local APK: {len(data)} bytes md5={expected}")

    try:
        s = connect(host, port, token)
    except (ConnectionRefusedError, TimeoutError, OSError) as e:
        print(f"ERROR: cannot connect to {host}:{port}: {e}", file=sys.stderr)
        return 1
    except RuntimeError as e:
        print(f"ERROR: {e}", file=sys.stderr)
        return 1

    # --- push: empty path (app cache) + ONE binary frame ---
    stored_path = None
    try:
        send_frame(s, FLAG_JSON, json.dumps({"type": "push", "path": ""}))
        send_frame(s, FLAG_BINARY, data)
        stored = False
        reading = True
        while reading:
            flags_r, p = read_frame(s, 120)
            if flags_r & FLAG_JSON:
                txt = p.decode("utf-8", "replace")
                if '"stored"' in txt:
                    stored = True
                    print("push stored:", txt)
                    try:
                        stored_path = json.loads(txt).get("path")
                    except Exception:
                        stored_path = None
                if '"done"' in txt:
                    reading = False
            elif flags_r & FLAG_FIN:
                reading = False
            # binary frames here are the server's built-in pm-install output
        if not stored:
            print("ERROR: push never reported 'stored'", file=sys.stderr)
            try:
                send_frame(s, FLAG_FIN, b"")
            except OSError:
                pass
            s.close()
            return 2
    except (EOFError, OSError) as e:
        # A self-install after `stored` resets the connection — that is
        # expected; verify on a fresh connection below.
        if "stored_path" not in locals():
            stored_path = None
        print(f"push connection dropped ({e}); verifying on a fresh connection")
        try:
            s.close()
        except OSError:
            pass
        s = None

    # --- explicit install/deliver shell step ---
    # The server resolved the empty path; discover the stored file on
    # device rather than assuming a cache path. Fall back to the
    # `stored` reply path when we have it.
    cache_glob = "/storage/emulated/0/Android/data/*/cache/remotetail-upload.apk"
    stage = stored_path or cache_glob
    out = None
    if s is not None:
        try:
            out, _, _ = shell(
                s,
                f"ls -l {stage}; md5sum {stage}; "
                f"cp {stage} {DOWNLOAD_PATH} && ls -l {DOWNLOAD_PATH} && md5sum {DOWNLOAD_PATH}",
            )
            print(out)
        except (EOFError, OSError) as e:
            print(f"deliver step dropped ({e}); retrying on a fresh connection")
            out = None
            try:
                s.close()
            except OSError:
                pass
            s = None
    if out is None:
        s = connect(host, port, token)
        out, _, _ = shell(
            s,
            f"ls -l {stage}; md5sum {stage}; "
            f"cp {stage} {DOWNLOAD_PATH} && ls -l {DOWNLOAD_PATH} && md5sum {DOWNLOAD_PATH}",
        )
        print(out)

    if "--install" in flags:
        # Explicit install: only run pm install of the Download copy if
        # asked. Server may already have installed via its built-in step;
        # `pm install -r -d` is idempotent for the same APK.
        try:
            out_i, _, _ = shell(
                s,
                f"cat {stage} | pm install -r -d -S {len(data)}",
            )
            print(out_i)
        except (EOFError, OSError) as e:
            print(f"install step dropped ({e}); verify with dumpsys in a fresh session")

    try:
        send_frame(s, FLAG_FIN, b"")
    except OSError:
        pass
    s.close()

    got = None
    for line in (out or "").splitlines():
        parts = line.strip().split()
        if len(parts) >= 2 and len(parts[0]) == 32 and DOWNLOAD_PATH in line:
            got = parts[0]
            break
    if got is None:
        print("ERROR: no md5sum line for the Download copy", file=sys.stderr)
        return 3
    if got != expected:
        print(f"ERROR: md5 mismatch (phone={got} local={expected})", file=sys.stderr)
        return 3

    # --- cleanup staging cache copy (fresh connection) ---
    try:
        s2 = connect(host, port, token)
        out2, _, _ = shell(s2, f"rm -f {stage}; ls -l {DOWNLOAD_PATH}")
        print(out2)
        try:
            send_frame(s2, FLAG_FIN, b"")
        except OSError:
            pass
        s2.close()
    except Exception as e:
        print(f"WARNING: cleanup dropped ({e}); Download copy is intact", file=sys.stderr)
        return 4

    print("OK: latest APK is in /sdcard/Download/remotetail-latest.apk")
    return 0


if __name__ == "__main__":
    sys.exit(main())
