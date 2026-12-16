#!/usr/bin/env python3
"""Screen/lock-state helper for RemoteTail.

UID 2000 shell can read display/keyguard state and can dismiss an
unsecured keyguard. A secure lock (PIN/pattern/password) cannot be
bypassed by any app; the best we can do is report it and stop.

Usage:
    python3 rt_bgcheck.py <host> <port> [--token T] [--ensure] [--json]

Exit codes: 0 = screen on and unlocked (or unlocked by --ensure)
            2 = screen on but secure lock shown (user must unlock)
            3 = screen off and could not wake
            4 = state undetermined (dumpsys output unrecognized)
"""
import argparse
import json
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

SCREEN_ON_RES = [
    re.compile(r"state\s*=\s*ON", re.I),
    re.compile(r"mWakefulness\s*=\s*Awake", re.I),
    re.compile(r"mScreenOn\s*=\s*true", re.I),
    re.compile(r"mScreenState\s*=\s*ON", re.I),
]
LOCK_RES = [
    re.compile(r"(?:isShowingLockscreen|mShowingLockscreen|mKeyguardShowing|isKeyguardShowing|mShowing)\s*[=:]\s*(?:true|1)", re.I),
    re.compile(r"Keyguard.*showing", re.I),
]


def _make_client(host, port, token):
    from rt_ui import RemoteTail  # lazy: rt_bgcheck is also imported by rt_ui
    return RemoteTail(host, port, token)


def screen_state(rt):
    """Return dict(screen_on, locked, raw). Values None when unparseable."""
    power, _ = rt.shell("dumpsys power 2>/dev/null | grep -iE 'state|wakefulness|screenon' | head -20")
    win, _ = rt.shell("dumpsys window policy 2>/dev/null | grep -iE 'lockscreen|keyguard' | head -20")
    screen_on = None
    for pat in SCREEN_ON_RES:
        if pat.search(power):
            screen_on = True
            break
    if screen_on is None and re.search(r"state\s*=\s*OFF|mWakefulness\s*=\s*(Asleep|Dozing)", power, re.I):
        screen_on = False
    locked = None
    for pat in LOCK_RES:
        if pat.search(win):
            locked = True
            break
    if locked is None:
        locked = False if re.search(r"(lockscreen|keyguard)", win, re.I) else None
    return {"screen_on": screen_on, "locked": locked, "power_raw": power.strip(), "window_raw": win.strip()}


def ensure_screen_on(rt, settle=1.0):
    """Wake and clear an insecure keyguard. Returns (ok: bool, state: dict)."""
    st = screen_state(rt)
    if st["screen_on"] is True and st["locked"] is False:
        return True, st
    rt.shell("input keyevent KEYCODE_WAKEUP")
    time.sleep(0.5)
    rt.shell("input keyevent 82")  # KEYCODE_MENU: nudge keyguard
    time.sleep(0.5)
    rt.shell("wm dismiss-keyguard 2>/dev/null")
    time.sleep(settle)
    st = screen_state(rt)
    if st["screen_on"] is False:
        return False, st
    if st["locked"] is True:
        return False, st  # secure lock: stop, ask the user
    return True, st


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("host")
    ap.add_argument("port", type=int)
    ap.add_argument("--token", default=os.environ.get("REMOTETAIL_TOKEN", ""))
    ap.add_argument("--ensure", action="store_true", help="wake + dismiss insecure keyguard")
    args = ap.parse_args()
    if not args.token:
        sys.stderr.write("token required (--token or REMOTETAIL_TOKEN)\n")
        return 4
    rt = _make_client(args.host, args.port, args.token)
    try:
        if args.ensure:
            ok, st = ensure_screen_on(rt)
        else:
            st, ok = screen_state(rt), None
        print(json.dumps(st, indent=2))
        if args.ensure:
            if ok:
                print("screen ready")
                return 0
            print("secure lock shown" if st.get("locked") else "screen did not wake")
            return 2 if st.get("locked") else 3
        return 0
    finally:
        rt.close()


if __name__ == "__main__":
    sys.exit(main())
