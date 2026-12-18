6d. **Silent auth with an open TCP port has a second cause: deep doze.** In doze the phone keeps accepting TCP into the kernel backlog while the app's accept thread is frozen, so correctly-framed auths from an ALREADY-whitelisted peer go silent, byte-identical to the whitelist-prompt signature (Pixel 11 Pro 2026-12-18). With adb to the phone, verify instead of waiting on approval: `dumpsys deviceidle | grep mState=` (IDLE = deep doze), `dumpsys deviceidle whitelist | grep remotetail` (entry present = not whitelist-pending), `ip addr show tun0` (absent = Tailscale VPN off), and `logcat -d | grep RemoteTail` (no client lines = the app never saw the probes). Mitigate with `adb shell dumpsys deviceidle whitelist +<pkg>` (runtime-only) or in-app keep-awake (partial wakelock blocks deep doze); durable fix is battery Unrestricted. v0.38 ships DozeWatch: the listening notification gains `[doze: auth may stall]` and the main screen shows a tappable banner (one tap to the system battery-exemption dialog) whenever the server is listening + keep-awake off + no exemption.

---
name: remotetail-ops
description: "Drive an Android phone over Tailscale via RemoteTail: shell, push/install APKs, and UI automation over the RT01 protocol."
version: 1.4.0
author: Hermes Agent
license: GPL-3.0-or-later
tags: [remotetail, android, tailscale, adb, shell]
---

# RemoteTail ops

RemoteTail turns an Android phone into a private, token-authenticated shell host on a Tailscale tailnet. This skill is how an agent drives one: connect, authenticate, run shell commands, push/install APKs, and (optionally) tap through the UI. Everything is host-side; the phone only runs the app and Shizuku/Porter.

Source of truth for the app is this repo (`skill/` — do not edit an installed copy directly; re-run the install step below).

## Install this skill

```bash
mkdir -p "${HERMES_SKILLS_DIR:-$HOME/.hermes/skills}/remotetail-ops"
cp -R skill/. "${HERMES_SKILLS_DIR:-$HOME/.hermes/skills}/remotetail-ops/"
```

`references/nodes.yaml` is gitignored and holds live node tokens; copy it separately and never commit it.

## Connection priority (standing rule)

1. **RemoteTail first.** If you know the device runs RemoteTail (check `references/nodes.yaml`), connect over RT01 and drive it there.
2. **Start RemoteTail via USB adb** if the server is down: bring the device up over adb, start/enable RemoteTail (app toggle or quick-settings tile; user approves any in-app prompt), then connect over RT01.
3. **USB adb only** if RemoteTail cannot be started at all — and say why.

Never reach for adb before step 1; that defeats the point. `nc -vz <host> 5555` plus an RT01 auth round-trip is the reachability check — not `adb connect`.

## Connecting

Roaming rule: **Wi-Fi first, Tailscale fallback.** Never hand-pick; use `scripts/rt_connect.py`.

Example: `python3 scripts/rt_connect.py "S10e"` prints the chosen path to stderr and runs `id` as a smoke test.

1. Read `references/nodes.yaml`. Keys per node: `name`, `host` (Tailscale IP), `port` (default 5555), `token`, `notes`, optional `wifi_hosts` (list of LAN IPv4 strings, e.g. `[192.168.4.29]`) and `wifi_seen` (ISO date of last successful LAN verification). Credentials live there, in `RT_TOKEN`/`RT_HOST`, or nowhere — never go hunting through other config files, and never print a token. If the token is missing, stop and ask the user; two identical failed lookups means stop, not look harder.
2. `rt_connect.connect_with_fallback(query)` tries, in order: each entry in `wifi_hosts` (1.5 s TCP connect + RT01 auth), then `host` (Tailscale, full timeouts). First success wins; on total failure it raises — report the last error, do not keep guessing addresses.
3. On the Tailscale path, the helper sends `{"type":"hello"}`; if the phone replies with an `addresses` block it re-probes each LAN candidate from this host and rewrites `wifi_hosts`/`wifi_seen` in nodes.yaml atomically. Old APKs without `addresses` fall back to `ip -4 -o addr show` over the shell channel. `wifi_hosts` is refreshed on every Tailscale connect, so the list self-heals after DHCP changes.
4. LAN path requires the phone's bind scope to be LAN or ALL (RemoteTail settings → scope). Scope=Tailscale refuses LAN clients at connect time; the helper will just fall back to Tailscale. LAN peers are also subject to whitelist mode — off-tailnet peers may get an Approve/Deny prompt.
5. RT01 handshake: send `{"token":"<token>"}` as the first frame; expect `{"status":"ok","message":"authenticated"}`. Details: `references/protocol.md`.
6. Hang (no reply ≥ ~5 s) after the auth frame → whitelist mode; the user must tap Approve/Deny. You cannot self-approve over the network — report and wait. Exception: USB-debugging whitelist-add (below).
7. Tailnet peers in `100.64.0.0/10` may be auto-allowed if the user enabled that sub-option; treat any tailnet peer as approved only then. LAN peers still prompt.

## USB-debugging whitelist-add

When whitelist mode is on and you are on a USB-debugging host with the device attached, you may add this host to the whitelist over adb instead of waiting for the user to tap Allow. This uses the same trust level as the USB-fallback shell path.

```bash
# Add (replace <serial> and <host-ip> with the adb serial and THIS host's LAN/Tailscale IP as the phone sees it)
adb -s <serial> shell am broadcast -n com.remotetail.debug/com.remotetail.remoteserver.WhitelistShellReceiver \
  -a com.remotetail.WHITELIST_ADD --es peer <host-ip>
# Remove
adb -s <serial> shell am broadcast -n com.remotetail.debug/com.remotetail.remoteserver.WhitelistShellReceiver \
  -a com.remotetail.WHITELIST_REMOVE --es peer <host-ip>
```

Notes:
- Release builds use package `com.remotetail` (drop `.debug`).
- The receiver is `android:exported="true" android:permission="android.permission.DUMP"` — only uid 2000 (adb/shell) and other DUMP-holders can fire it, not arbitrary apps.
- `android:exported="false"` cannot work for adb broadcasts (shell is a different uid); `android.permission.DUMP` is the least-privilege gate that still lets shell through.
- Verify with `RT_TOKEN=... python3 scripts/rt_shell.py <phone-ip> 5555 "echo ok"`; on success the whitelist entry persists in the app prefs.

`scripts/rt_connect.py` CLI: `python3 scripts/rt_connect.py <node-name-or-host>` — smoke-tests `id` and prints `[remotetail] via wifi <ip>` or `via tailscale <ip> (wifi unreachable: <reason>)` on stderr. Import it from your own scripts; do not hand-roll the probe loop.

## Core recipes

- **One shell command:** `python3 scripts/rt_shell.py <host> <port> "<cmd>"` with `RT_TOKEN` in env. It exits non-zero on auth failure.
- **Push & install an APK:** read `references/push-and-install.md` first (empty `path`, one binary frame, verify by md5 + `dumpsys package`).
- **UI automation (taps, permissions, reading the screen):** read `references/ui-automation.md`. Use `scripts/rt_ui.py`; never hand-roll framing.
- **Screen/lock check before UI work:** `scripts/rt_bgcheck.py` (`--ensure` wakes and clears an insecure keyguard; see "Background & lock-screen behavior" below).
- **Troubleshooting:** `references/troubleshooting.md` — refused connections, hangs, resets after self-install, token mismatches, lock-screen dead ends.
- **Protocol details:** `references/protocol.md` — framing, verbs, whitelist semantics.

## Always-on rules

- Verify `authenticated` before any shell command; check `exit=` on every command; never claim success unverified.
- After editing the `scripts/` helpers, `python3 -c "import ast; ast.parse(open(f).read())"` before burning a device session.
- Wake/unlock before any UI work; if a PIN pad appears, stop and ask the user.
- Never print or commit tokens; `references/nodes.yaml` stays gitignored.
- The shell on the phone has no Python; parse dumps on the host.
- Same no-progress check twice → stop and surface the blocker.

## Remote UI control (`ui_*` verbs)

Optional, gated by two switches: the in-app UI-control toggle and the Android accessibility service (`Settings > Accessibility > RemoteTail UI control`). Either off → every `ui_*` call returns `ui control disabled` / `accessibility service not enabled`. Keep the kill switch in mind before debugging "the UI verbs don't work". Generation-scoped refs go stale after each `ui_tree`; re-fetch rather than cache. Full verb list and ref semantics: `references/protocol.md` and `references/ui-automation.md`.

## Background & lock-screen behavior

RemoteTail keeps working with the app backgrounded. Two separate questions:

1. **Shell channel** — always available backgrounded and with the screen off: `pm`, `am`, `input`, `wm`, `dumpsys` all run as uid 2000.
2. **UI channel** (`ui_*` verbs) — needs the screen ON and the keyguard CLEAR. `getRootInActiveWindow()` returns null on a locked/off screen; keep-awake's PARTIAL_WAKE_LOCK does not turn the screen on.

Before any `ui_*` call, run `python3 skill/scripts/rt_bgcheck.py <host> <port> --ensure` (or just call `rt_ui.dump_ui()`, which now does it internally). Exit codes: 0 ready; 2 = secure lock shown → stop and ask the user; 3 = did not wake; 4 = state unreadable.

If **no secure lock is set** (Swipe or None), the agent can unlock on its own: `input keyevent KEYCODE_WAKEUP` → `input keyevent 82` → `wm dismiss-keyguard`. Verified on Pixel 11 Pro (see references/ui-automation.md). If a PIN/pattern/password IS set, `wm dismiss-keyguard` is a no-op — no app can bypass it; stop and ask the user.

## Registering a new node

"reg client <name> <token> <host>" → append/update `references/nodes.yaml` (never commit it), re-run the install step, then verify with `id` over RT01 and record the outcome in the entry's `notes:`. There is no server-side registry beyond whitelist mode.
