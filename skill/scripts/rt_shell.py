#!/usr/bin/env python3
"""RemoteTail RT01 client: authenticate and run one shell command over Tailscale.

Usage:
    REMOTETAIL_TOKEN=... python3 rt_shell.py <host> <port> "<command>"
    python3 rt_shell.py <host> <port> --token <token> "<command>"

Prefer the env var: it keeps the token out of argv / process listings.

Framing (RT01): magic b"RT01" + flags u32 BE + payload length u32 BE.
  flags: bit0 = JSON frame (1), bit1 = binary frame (2), bit2 = FIN (4)
  The first frame must be a JSON object carrying ONLY the token.
  Reply {"status":"ok","message":"authenticated"} means the handshake is good.
  Shell: JSON {"type":"shell","command":"..."} -> binary output frames + a final
  {"status":"done","exit":"N"} JSON frame.

Hang case (no auth reply for ~60s): the app is in whitelist mode and posted an
Approve/Deny notification; the user must tap it. The agent cannot self-approve.
Only for connecting to the user's own nodes - never against third-party hosts.
"""
import json
import os
import socket
import struct
import sys

MAGIC = b"RT01"
FLAG_JSON, FLAG_BIN, FLAG_FIN = 1, 2, 4


def send_frame(s, flags, payload=b""):
    if isinstance(payload, str):
        payload = payload.encode()
    s.sendall(MAGIC + struct.pack(">II", flags, len(payload)) + payload)


def read_exact(s, n):
    buf = b""
    while len(buf) < n:
        chunk = s.recv(n - len(buf))
        if not chunk:
            raise EOFError("EOF after %d/%d bytes" % (len(buf), n))
        buf += chunk
    return buf


def read_frame(s, timeout=120):
    s.settimeout(timeout)
    hdr = read_exact(s, 12)
    flags, length = struct.unpack(">II", hdr[4:12])
    return flags, (read_exact(s, length) if length else b"")


class RemoteTail:
    def __init__(self, host, port, token, connect_timeout=15, auth_timeout=60):
        self.s = socket.create_connection((host, port), timeout=connect_timeout)
        send_frame(self.s, FLAG_JSON, json.dumps({"token": token}))
        _, auth = read_frame(self.s, auth_timeout)
        self.auth_reply = auth.decode("utf-8", "replace")
        if '"ok"' not in self.auth_reply:
            self.s.close()
            raise RuntimeError("auth failed: " + self.auth_reply)

    def shell(self, cmd, timeout=240):
        """Run one command; returns (stdout_text, exit_code_or_None)."""
        send_frame(self.s, FLAG_JSON, json.dumps({"type": "shell", "command": cmd}))
        out = []
        while True:
            flags, payload = read_frame(self.s, timeout)
            if flags & FLAG_JSON:
                txt = payload.decode("utf-8", "replace")
                if '"done"' in txt:
                    try:
                        return "".join(out), json.loads(txt).get("exit")
                    except Exception:
                        return "".join(out), None
            elif flags & FLAG_FIN:
                return "".join(out), None
            else:
                out.append(payload.decode("utf-8", "replace"))

    def close(self):
        try:
            send_frame(self.s, FLAG_FIN, b"")
        except OSError:
            pass
        try:
            self.s.close()
        except OSError:
            pass


if __name__ == "__main__":
    args = sys.argv[1:]
    token = os.environ.get("REMOTETAIL_TOKEN", "")
    if "--token" in args:
        i = args.index("--token")
        token = args[i + 1]
        del args[i:i + 2]
    if len(args) < 3 or not token:
        sys.stderr.write(__doc__)
        sys.exit(2)
    host, port, cmd = args[0], int(args[1]), args[2]
    rt = RemoteTail(host, port, token)
    try:
        out, code = rt.shell(cmd)
        sys.stdout.write(out)
        sys.stdout.write("\n[exit=%s]\n" % code)
        sys.exit(0 if code in (0, "0", None) else 1)
    finally:
        rt.close()
