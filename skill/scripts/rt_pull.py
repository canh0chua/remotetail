#!/usr/bin/env python3
"""RemoteTail RT01 client: pull a file from an Android device.

Usage:
    REMOTETAIL_TOKEN=... python3 rt_pull.py <host> <port> <remote_path> <out_file>
    python3 rt_pull.py <host> <port> --token <token> <remote_path> <out_file>

Framing (RT01): magic b"RT01" + flags u32 BE + payload length u32 BE.
  flags: bit0 = JSON frame (1), bit1 = binary frame (2), bit2 = FIN (4)
  The first frame must be a JSON object carrying ONLY the token.
  Reply {"status":"ok","message":"authenticated"} means the handshake is good.
  Pull: JSON {"type":"pull","path":"..."} -> binary output frames + a final
  {"status":"done","exit":"N"} JSON frame. Binary frames are written to out_file
  verbatim.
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

    def pull(self, path, out_file, timeout=600):
        send_frame(self.s, FLAG_JSON, json.dumps({"type": "pull", "path": path}))
        n = 0
        with open(out_file, "wb") as out:
            while True:
                flags, payload = read_frame(self.s, timeout)
                if flags & FLAG_JSON:
                    txt = payload.decode("utf-8", "replace")
                    if '"done"' in txt:
                        try:
                            code = json.loads(txt).get("exit")
                        except Exception:
                            code = None
                        return n, code
                    if '"error"' in txt:
                        raise RuntimeError("server error: " + txt)
                elif flags & FLAG_BIN:
                    out.write(payload)
                    n += len(payload)
                elif flags & FLAG_FIN:
                    return n, None
                else:
                    out.write(payload)
                    n += len(payload)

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
    if len(args) < 4 or not token:
        sys.stderr.write(__doc__)
        sys.exit(2)
    host, port, path, out_file = args[0], int(args[1]), args[2], args[3]
    rt = RemoteTail(host, port, token)
    try:
        n, code = rt.pull(path, out_file)
        print("wrote %d bytes to %s (exit=%s)" % (n, out_file, code), file=sys.stderr)
        sys.exit(0 if code in (0, "0", None) else 1)
    finally:
        rt.close()
