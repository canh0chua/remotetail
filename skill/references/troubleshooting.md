# Troubleshooting & field notes

## Connectivity

- Tailnet IPs are not stable across sessions; resolve live: `tailscale status | grep <name>` then `nc -vz <ip> 5555`. Update `nodes.yaml` when they change.
- `adb connect ip:5555` reporting `offline` says nothing about the RT01 server. Test `nc -vz <host> 5555` and an RT01 auth round-trip instead.
- `Connection refused` right after a self-install means the app was replaced; the server is down until the user toggles it on again. Ask, don't re-probe endlessly.
- `Connection reset by peer` after `stored` = server self-install, not a network fault.

## Auth

- Token mismatch → `authentication failed`. Tokens are per-node; never try one node's token on another node. If a node's token is a placeholder, stop and ask the user.
- Whitelist mode ignores the token entirely; approval is per-connection and persisted on Approve.
- Hang ≥5 s after the auth frame = waiting on Approve/Deny. If you have USB adb to the phone, self-enroll instead of waiting: `adb -s <serial> shell am broadcast -n com.remotetail.debug/com.remotetail.remoteserver.WhitelistShellReceiver -a com.remotetail.WHITELIST_ADD --es peer <this-host-ip>`; remove with `WHITELIST_REMOVE`. Release builds use package `com.remotetail`. The receiver is `android:exported="true" android:permission="android.permission.DUMP"` — shell-only (uid 2000 + DUMP), not reachable from ordinary apps.
- Two identical read-only checks with the same outcome = stop and surface the blocker. Do not loop.

## Shell behaviour

- `exit=-1` or missing done-frame → 30s timeout or dropped socket.
- The shell has no `python3`, usually no `curl`/`wget`. Use `toybox` where present, or push files over RT01.
- `pm grant/revoke` from uid 2000 works and needs no UI; revoke can drop the connection — verify in a separate session.
- `dumpsys package` prints the permission block twice; grep `granted=` lines, not bare names. Taking the first match reads stale data.

## UI automation

- Full details in `ui-automation.md`. Headlines: parse dumps on the host (never on-device), search with `clickable` unset, tap bounds centers, re-dump after every tap, never hard-tap a guessed coordinate.
- Locked screen: everything silently no-ops. Wake + unlock first; confirm via `dumpsys activity activities | grep mResumedActivity`. If a PIN pad appears, stop and ask.
- `dumpsys window | grep mCurrentFocus` can lie; prefer `mResumedActivity`.
- `screencap -p` printing "Multiple displays were found" is benign.

## Locked screen / black screen

Symptoms: empty `ui_tree` / empty uiautomator dump, "accessibility service not enabled" while the accessibility toggle is actually ON, taps / `input` / `am start` silently doing nothing, or a dump that only shows lockscreen text (incl. `element:lockscreen` / a PIN pad).

Fix: run `python3 skill/scripts/rt_bgcheck.py <host> <port> --ensure` first (or just call `rt_ui.dump_ui()`, which now does it internally). Exit codes: 0 ready; 2 = secure lock shown; 3 = did not wake; 4 = state unreadable. If no secure lock is set (Swipe or None), `--ensure` wakes (`KEYCODE_WAKEUP` → `82` → `wm dismiss-keyguard`) and clears the keyguard.

Rule: a secure lock (PIN/pattern/password) = stop and ask the user. `wm dismiss-keyguard` is a no-op under a secure lock — no app can bypass it; do not attempt to guess or brute-force a PIN pad via `input tap`.

## Security

- Never print tokens; keep them in `nodes.yaml` / env vars only.
- Logs, PR bodies, and commit messages must not contain tokens or full host lists from `nodes.yaml`.

## LAN / Wi-Fi path

- LAN probe fails but Wi-Fi is up: check the phone's RemoteTail scope. Scope=Tailscale refuses LAN clients at connect time — the agent will fall back to Tailscale by design. Switch scope to LAN or ALL in the app, then re-run via `wifi_hosts`.
- `wifi_hosts` keeps going stale: the phone roams across networks; each Tailscale connect re-probes and rewrites the list, so ensure at least one Tailscale connection happens occasionally (or seed the list manually and set `wifi_seen`).
- Mac/host on a different subnet or routed via Tailscale exit node: `route get <phone-lan-ip>`; if it pins to tailscale0, the LAN probe cannot reach the phone even on "the same" Wi-Fi. Use the Tailscale path or fix routing.
- AP isolation / client isolation on the Wi-Fi blocks peer-to-peer traffic; no client-side workaround — use Tailscale.
