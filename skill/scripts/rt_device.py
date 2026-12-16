#!/usr/bin/env python3
"""Convenience CLI over rt_ui.RTUI: small, common device-control one-liners.

Usage:
    python3 rt_device.py <host> <port> screen [out.png]
    python3 rt_device.py <host> <port> rows
    python3 rt_device.py <host> <port> tap <text-regex>
    python3 rt_device.py <host> <port> type <text>
    python3 rt_device.py <host> <port> key <KEYCODE_BACK|HOME|...>
    python3 rt_device.py <host> <port> wake
    python3 rt_device.py <host> <port> open <package>
    python3 rt_device.py <host> <port> details <package>
    python3 rt_device.py <host> <port> perms <package>
    python3 rt_device.py <host> <port> top
"""
import argparse
import json
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rt_ui import RemoteTail, RTUI  # noqa: E402


def rows(ui):
    ui.dump_ui(force=True)
    seen = set()
    for n in ui.find(text_re=r""):
        lbl = n["text"] or n["content_desc"] or n["resource_id"]
        if not lbl:
            continue
        key = (lbl, n["bounds"])
        if key in seen:
            continue
        seen.add(key)
        mark = "*" if n["clickable"] else ("=" if n["checked"] else " ")
        print("%s %-34s %s" % (mark, lbl[:34], n["bounds"]))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("host")
    ap.add_argument("port", type=int)
    ap.add_argument("cmd")
    ap.add_argument("arg", nargs="?", default="")
    ap.add_argument("--token", default=os.environ.get("REMOTETAIL_TOKEN", ""))
    args = ap.parse_args()
    if not args.token:
        sys.stderr.write("token required (--token or REMOTETAIL_TOKEN)\n")
        return 2

    rt = RemoteTail(args.host, args.port, args.token)
    try:
        ui = RTUI(rt)
        if args.cmd == "screen":
            out = args.arg or "/tmp/rt-screen.png"
            sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
            import rt_shot
            n = rt_shot.capture(rt, out)
            print("wrote %s (%d bytes)" % (out, n))
        elif args.cmd == "rows":
            rows(ui)
        elif args.cmd == "tap":
            ok = ui.tap(text_re=args.arg)
            print("tapped" if ok else "no-match")
            return 0 if ok else 1
        elif args.cmd == "type":
            ui.rt.shell("input text %s" % re.sub(r"\s+", "%s", args.arg))
            print("typed")
        elif args.cmd == "key":
            ui.rt.shell("input keyevent " + args.arg)
            print("key " + args.arg)
        elif args.cmd == "wake":
            import rt_bgcheck
            ok, st = rt_bgcheck.ensure_screen_on(rt)
            print("wake: %s" % ("ok" if ok else ("secure-lock" if st.get("locked") else "failed")))
            print(json.dumps(st))
            return 0 if ok else 2
        elif args.cmd == "open":
            ui.rt.shell("am start -n %s 2>&1 | tail -1" % args.arg)
            time.sleep(2)
            print("top: " + (ui.get_focused_app() or "unknown"))
        elif args.cmd == "details":
            ui.open_app_details(args.arg)
            rows(ui)
        elif args.cmd == "perms":
            if ui.open_permissions(args.arg):
                rows(ui)
            else:
                print("no Permissions row")
        elif args.cmd == "top":
            print(ui.get_focused_app() or "unknown")
        else:
            sys.stderr.write("unknown cmd %r\n" % args.cmd)
            return 2
    finally:
        rt.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
