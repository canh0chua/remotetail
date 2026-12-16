#!/usr/bin/env python3
"""RemoteTail remote-UI smoke probe (stdlib only).

Usage: ui_smoke.py <host> <port> <token>

Framing mirrors rt_client.py: 'RT01' + BE int32 flags + BE int32 len + payload.
FLAG_JSON=1, FLAG_BINARY=2, FLAG_FIN=4.

Flow: auth (first frame {"token": ...}) -> hello -> ui_capabilities ->
ui_tree -> print samples -> ui_click on a chosen node -> ui_global back ->
ui_wait_idle. Exits 0 on a successful click, 1 otherwise. Every read is
time-bounded so the probe never hangs.
"""
import socket, struct, json, sys

MAGIC = b'RT01'
FLAG_JSON = 1
FLAG_BINARY = 2
FLAG_FIN = 4
TIMEOUT = 3


def send_frame(s, flags, payload=b''):
    if isinstance(payload, str):
        payload = payload.encode()
    hdr = MAGIC + struct.pack('>II', flags, len(payload))
    print(f">>> frame flags={flags} len={len(payload)} hdr={hdr.hex()} payload={payload[:200]!r}")
    s.sendall(hdr + payload)


def read_exact(s, n):
    buf = b''
    while len(buf) < n:
        chunk = s.recv(n - len(buf))
        if not chunk:
            raise EOFError(f"EOF after {len(buf)}/{n} bytes: {buf!r}")
        buf += chunk
    return buf


def read_frame(s, timeout=TIMEOUT):
    s.settimeout(timeout)
    hdr = read_exact(s, 12)
    magic, flags, length = hdr[:4], *struct.unpack('>II', hdr[4:12])
    print(f"<<< frame magic={magic!r} flags={flags} len={length} hdr={hdr.hex()}")
    assert magic == MAGIC, magic
    payload = read_exact(s, length) if length else b''
    text = payload.decode('utf-8', 'replace')
    print(f"<<< payload flags={flags} len={len(payload)} text_prefix={text[:200]!r} hexprefix={payload[:60].hex()}")
    return flags, payload


def compact(obj):
    return json.dumps(obj, separators=(',', ':'))


def request(s, obj):
    """Send one JSON command, read its single JSON reply, print it compactly.

    For ui_tree the reply is summarised (node list omitted) so the console
    gets one compact line instead of the whole tree dump; the caller prints
    the node count and samples itself.
    """
    send_frame(s, FLAG_JSON, json.dumps(obj))
    _flags, payload = read_frame(s, timeout=TIMEOUT)
    text = payload.decode('utf-8', 'replace')
    try:
        data = json.loads(text)
    except Exception:
        data = {"raw": text}
    if obj.get("type") == "ui_tree" and isinstance(data, dict):
        summary = {k: v for k, v in data.items() if k != "nodes"}
        print("reply ui_tree: " + compact(summary))
    else:
        print("reply " + str(obj.get("type", "?")) + ": " + compact(data))
    return data


def pick_node(nodes):
    """Prefer a launcher node with text, else any clickable node with text."""
    def text_of(n):
        return (n.get("text") or "").strip()

    def res_of(n):
        return n.get("res") or ""

    for n in nodes:
        if text_of(n) and "launcher" in res_of(n):
            return n
    for n in nodes:
        if text_of(n) and n.get("clickable"):
            return n
    return None


def main(argv):
    if len(argv) != 4:
        print("usage: ui_smoke.py <host> <port> <token>", file=sys.stderr)
        return 1
    host, token = argv[1], argv[3]
    try:
        port = int(argv[2])
    except ValueError:
        print(f"bad port: {argv[2]!r}", file=sys.stderr)
        return 1

    s = None
    try:
        s = socket.create_connection((host, port), timeout=TIMEOUT)
        print(f"connected {host}:{port}")

        # Auth: server authenticate() expects one frame with {"token": ...}
        send_frame(s, FLAG_JSON, json.dumps({"token": token}))
        _f, p = read_frame(s, timeout=TIMEOUT)
        print("AUTH REPLY: " + compact(json.loads(p.decode('utf-8', 'replace'))))
        try:
            auth_ok = json.loads(p.decode('utf-8', 'replace')).get("status") == "ok"
        except Exception:
            auth_ok = False
        if not auth_ok:
            print("auth failed", file=sys.stderr)
            return 1

        # hello
        request(s, {"type": "hello"})

        # ui_capabilities: bail out cleanly when UI control is disabled.
        caps = request(s, {"type": "ui_capabilities"})
        if not isinstance(caps, dict) or caps.get("ui_enabled") is not True:
            msg = caps.get("message") if isinstance(caps, dict) else None
            print("ui control disabled" + (f": {msg}" if msg else "")
                  + " -- enable it on the phone (Settings > Accessibility > "
                    "RemoteTail UI control, then Remote access > Allow remote "
                    "UI control > Apply)")
            return 1

        # ui_tree
        tree = request(s, {"type": "ui_tree", "max_nodes": 800})
        nodes = tree.get("nodes") or [] if isinstance(tree, dict) else []
        count = tree.get("count", len(nodes)) if isinstance(tree, dict) else len(nodes)
        print(f"ui_tree: {count} nodes package={tree.get('package')!r} "
              f"generation={tree.get('generation')!r} truncated={tree.get('truncated')!r}")
        for n in nodes[:15]:
            print(f"  id={n.get('id')} cls={n.get('cls')!r} res={n.get('res')!r} text={n.get('text')!r}")

        node = pick_node(nodes)
        if node is None or node.get("id") is None:
            print("no clickable node with text found to click", file=sys.stderr)
            return 1
        print(f"clicking id={node.get('id')} res={node.get('res')!r} text={node.get('text')!r}")

        click = request(s, {"type": "ui_click", "ref": node.get("id")})
        click_ok = isinstance(click, dict) and click.get("status") == "ok"

        request(s, {"type": "ui_global", "action": "back"})
        request(s, {"type": "ui_wait_idle"})

        return 0 if click_ok else 1
    except Exception as e:
        print(f"ERROR: {e!r}", file=sys.stderr)
        return 1
    finally:
        if s is not None:
            try:
                send_frame(s, FLAG_FIN, b'')
            except Exception:
                pass
            try:
                s.close()
            except Exception:
                pass


if __name__ == '__main__':
    sys.exit(main(sys.argv))
