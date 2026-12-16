#!/usr/bin/env python3
"""RemoteTail screenshot helper: screencap on device -> PNG on the Mac.

uiautomator blind taps need visual confirmation. This pulls the current
screen as a real PNG so it can be handed to vision_analyze.

Usage:
    python3 rt_shot.py <host> <port> --out /tmp/screen.png
"""
import argparse
import base64
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rt_ui import RemoteTail  # noqa: E402


def capture(rt, path):
    """screencap on device, base64 through RT01, decode on the host."""
    # -p writes a PNG; multiple-display devices need no id for the default screen
    out, code = rt.shell(
        "screencap -p /sdcard/rt_shot.png >/dev/null 2>&1; "
        "base64 /sdcard/rt_shot.png; rm -f /sdcard/rt_shot.png",
        timeout=120,
    )
    if code not in ("0", None):
        raise RuntimeError("screencap/base64 failed exit=%s: %s" % (code, out[:200]))

    # pick out just the base64 payload (drop shell noise/blank lines)
    lines = [ln.strip() for ln in out.splitlines() if re_valid(ln)]
    payload = "".join(lines)
    if not payload:
        raise RuntimeError("empty screenshot payload: " + repr(out[:200]))

    data = base64.b64decode(payload + "=" * (-len(payload) % 4))
    with open(path, "wb") as fh:
        fh.write(data)
    return len(data)


def re_valid(line):
    import re
    return line and re.fullmatch(r"[A-Za-z0-9+/=]+", line) is not None


def main():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("host")
    ap.add_argument("port", type=int)
    ap.add_argument("--token", default=os.environ.get("REMOTETAIL_TOKEN", ""))
    ap.add_argument("--out", default="/tmp/remotetail-screen.png")
    args = ap.parse_args()

    rt = RemoteTail(args.host, args.port, args.token)
    try:
        n = capture(rt, args.out)
        print("wrote %s (%d bytes)" % (args.out, n))
    finally:
        rt.close()


if __name__ == "__main__":
    main()