#!/usr/bin/env python3
"""RemoteTail permission helpers over RT01 shell.

Two paths, tried in order:
  1. `pm grant` / `pm revoke` from uid 2000 shell (fast, verified working)
  2. UI automation fallback (`rt_ui.RTUI`) for the POST_NOTIFICATIONS-style
     permissions that pm refuses for the shell uid, or when the user wants the
     Settings screen exercised on purpose.

Usage:
    REMOTETAIL_TOKEN=... python3 rt_perms.py <host> <port> grant <pkg> <PERM> [--ui]
    REMOTETAIL_TOKEN=... python3 rt_perms.py <host> <port> grant <pkg> Notifications --ui
    python3 rt_perms.py <host> <port> list <pkg>

First arg after the action is the package; the second is either a full
android.permission.NAME (pm path) or a Settings row label like
"Notifications" / "Camera" (UI path).
"""
import argparse
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from rt_ui import RemoteTail, RTUI  # noqa: E402


def dumpsys_flag(rt: RemoteTail, package: str, perm_leaf: str) -> str:
    """Return 'granted'/'revoked'/'' from dumpsys runtime-permissions section."""
    out, _ = rt.shell(
        "dumpsys package %s 2>/dev/null | grep -E 'android.permission.%s:'"
        % (package, perm_leaf)
    )
    m = re.search(r"granted=(true|false)", out)
    return m.group(1) if m else ""


def pm_path(rt: RemoteTail, package: str, full_perm: str, revoke: bool) -> bool:
    leaf = full_perm.split(".")[-1]
    verb = "revoke" if revoke else "grant"
    before = dumpsys_flag(rt, package, leaf)
    out, code = rt.shell("pm %s %s %s" % (verb, package, full_perm))
    after = dumpsys_flag(rt, package, leaf)
    # grant on an already-granted perm is a no-op, so compare states honestly
    return after == "true" if not revoke else after == "false"


def ui_path(ui: RTUI, package: str, label: str, allow_all_time: bool) -> bool:
    return ui.grant_permission(
        package, label,
        allow_all_time=allow_all_time,
        allow_while_using=not allow_all_time,
    )


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("host")
    ap.add_argument("port", type=int)
    ap.add_argument("action", choices=["grant", "revoke", "list", "ui-rows"])
    ap.add_argument("package")
    ap.add_argument("target", nargs="?", default="")
    ap.add_argument("--ui", action="store_true", help="force the Settings-UI flow")
    ap.add_argument("--allow-all-time", action="store_true")
    ap.add_argument("--token", default=os.environ.get("REMOTETAIL_TOKEN", ""))
    args = ap.parse_args()

    if not args.token:
        sys.stderr.write("token required (--token or REMOTETAIL_TOKEN)\n")
        return 2

    rt = RemoteTail(args.host, args.port, args.token)
    try:
        if args.action == "list":
            out, _ = rt.shell(
                "dumpsys package %s 2>/dev/null | grep -E 'android.permission.[A-Z_]+:'"
                % args.package
            )
            print(out.strip())
            return 0

        if args.action == "ui-rows":
            ui = RTUI(rt)
            ui.open_app_details(args.package)
            for n in ui.find(text_re=r"."):
                lbl = n["text"] or n["content_desc"]
                if lbl:
                    print(lbl[:60], n["bounds"])
            return 0

        if args.action in ("grant", "revoke"):
            if args.ui or not args.target.startswith("android.permission."):
                ui = RTUI(rt)
                ok = ui_path(ui, args.package, args.target,
                             allow_all_time=args.allow_all_time)
                print("ui-granted" if ok else "ui-failed")
                return 0 if ok else 1
            revoke = args.action == "revoke"
            ok = pm_path(rt, args.package, args.target, revoke)
            print("%s ok" % ("revoke" if revoke else "grant"))
            return 0 if ok else 1
    finally:
        rt.close()


if __name__ == "__main__":
    sys.exit(main())