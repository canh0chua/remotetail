# Using RemoteTail as a drop-in substitute for adb debugging

RemoteTail gives you the two things adb debugging is actually for — a shell on the phone and a way to move files — over your tailnet, with no USB cable, no `adb tcpip 5555`, no wireless-debugging pairing dance, and no 40-second "device offline" stalls. Commands run as uid 2000 (shell) via Shizuku, the same privilege level `adb shell` gets.

What maps 1:1, what doesn't, and how to work the differences.

## Mental model

| adb | RemoteTail |
|---|---|
| `adb shell <cmd>` | `rt_shell.py <host> 5555 "<cmd>"` |
| `adb push` / `adb install` | `push` verb (APK in, auto-`pm install`) |
| `adb logcat` | `logcat -d` over the shell channel (dump, not stream) |
| `adb shell dumpsys ...` | same command, verbatim |
| `adb shell am / pm / wm / input` | unchanged |
| `adb exec-out screencap` | `screencap -p` over shell, base64 back (or `rt_shot.py`) |
| `adb forward`, port forward, JDWP, `run-as` | **not available** |

Privilege is the same (uid 2000). What you lose is the streaming/sync channel and the debugger plumbing; what you gain is reachability from anywhere on the tailnet with one TCP port and one token.

## Setup

```bash
export RT_HOST=100.x.y.z      # phone Tailscale IP (tailscale status)
export RT_PORT=5555
export REMOTETAIL_TOKEN=<token from the app>
alias rtsh='python3 /path/to/remotetail/skill/scripts/rt_shell.py $RT_HOST $RT_PORT'
```

Sanity check:

```bash
rtsh "id"          # uid=2000(shell) ...
rtsh "getprop ro.product.model"
```

If `id` does not print uid 2000, Shizuku is not running or RemoteTail lacks Shizuku permission — fix that on the phone, not from the client.

## Recipes that replace the adb equivalents

**Package state**
```bash
rtsh "pm list packages | grep -i myapp"
rtsh "dumpsys package com.example.app | grep -E 'versionCode|versionName'"
rtsh "pm path com.example.app"
```

**Clear / grant / revoke**
```bash
rtsh "pm clear com.example.app"
rtsh "pm grant com.example.app android.permission.CAMERA"
rtsh "pm revoke com.example.app android.permission.CAMERA"   # may drop the connection; verify in a fresh call
```

**Logs** (dump-and-exit only; there is no live `logcat -f` tail)
```bash
rtsh "logcat -d -t 200 | grep -i mytag"
rtsh "logcat -d -s MyTag:V AndroidRuntime:E"
```

**Start / stop components**
```bash
rtsh "am start -n com.example.app/.MainActivity"
rtsh "am force-stop com.example.app"
rtsh "am broadcast -a android.intent.action.BOOT_COMPLETED"
```

**Screen**
```bash
rtsh "screencap -p /sdcard/cur.png"        # then pull it (see below)
python3 skill/scripts/rt_shot.py $RT_HOST 5555 --out /tmp/phone.png   # one-shot PNG
```

**Files**
```bash
# small text files: just cat them
rtsh "cat /sdcard/Download/log.txt"
# binary out: base64 (watch the 64 MiB frame cap)
rtsh "base64 /sdcard/Download/blob.bin" > blob.b64 && base64 -d blob.b64 > blob.bin
# into the phone: use the push verb (APKs) or base64 over shell for small files
python3 -c "import base64,sys; print(base64.b64encode(open('f.bin','rb').read()).decode())" > f.b64
rtsh "base64 -d > /data/local/tmp/f.bin" < f.b64   # if your shell wrapper supports stdin; otherwise push via RT01
```

In practice, use the RT01 `push` verb (or `push_latest.py`) for anything larger than a few KB; the shell channel is line-oriented text and not a good bulk transport.

**Install an APK** — see [deploy-apk.md](deploy-apk.md); one command replaces `adb install -r`.

## What you give up vs adb

1. **No streaming.** `logcat -f`, `adb track-devices`, screenrecord live, `exec-out` with a pty — none of it. Everything is request/response with a 30–240 s ceiling. Design around `-d` (dump) and polling.
2. **No `run-as`.** No debuggable-app UID switching. `run-as` needs the adb transport; it will not work here.
3. **No JDWP / debugger attach.** No Android Studio attach, no breakpoints over the wire.
4. **No `adb forward` / reverse.** If you were forwarding localhost:8080 to the phone, use the tailnet directly — the phone already has a Tailscale IP.
5. **No interactive stdin.** `rt_shell.py` is one-shot; there is no half-duplex session. Avoid commands that prompt; use `am`/`pm` flags that don't.
6. **Screen-off UI work.** The shell channel works screen-off; `ui_*` verbs need the screen on and keyguard clear. adb has the same constraint for `input`, so no loss there.

## Reliability notes

- **Self-install resets the link.** If RemoteTail updates itself, expect `Connection refused`/`reset` right after; reconnect.
- **`exit=-1` or missing done-frame** = the 30 s server-side timeout or a dropped socket. Shorten the command or split it.
- **Whitelist mode** ignores the token; the phone shows Approve/Deny. If you have USB adb handy you can self-enroll the host (see the ops skill / troubleshooting reference); otherwise the user must tap Approve.
- **Tokens are per-node.** A 401 on one phone tells you nothing about another.
- `exit=-1` from `pm revoke` is often the *expected* failure mode of the command tearing down its own channel — verify state separately.

## Suggested shell alias set

```bash
alias rtsh='python3 ~/selfhost/git/remotetail/skill/scripts/rt_shell.py $RT_HOST $RT_PORT'
alias rtlog='rtsh "logcat -d -t 300"'
alias rtinstall='python3 ~/selfhost/git/remotetail/push_latest.py'
alias rtshot='python3 ~/selfhost/git/remotetail/skill/scripts/rt_shot.py $RT_HOST $RT_PORT --out'
```

Use RemoteTail by default; keep a USB cable as the fallback for first-time setup and for when the app itself is wedged.
