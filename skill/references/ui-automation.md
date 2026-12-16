# Driving the on-device UI over RT01

The agent taps through permission prompts, Settings rows, and system dialogs on phones that have no Python and no UI automation available. Everything is host-side: dump the foreground window, find the row by text, tap its bounds center, re-dump to confirm the screen changed.

## Scripts (all in `scripts/`, stdlib only)

| Script | Use |
|---|---|
| `rt_shell.py <host> <port> "<cmd>"` | Auth + one shell command. Base layer; every other script wraps its RT01 client. |
| `rt_ui.py` | `RTUI` layer + CLI: `--dump`, `--find <re>` (clickable only), `--label <re>` (all nodes), `--tap <re>`. Class methods: `dump_ui`, `find`, `wait_for`, `tap`, `tap_bounds`, `swipe`, `back`, `home`, `open_app_details`, `open_permissions`, `grant_permission`, `get_focused_app`, `get_display_metrics`. |
| `rt_perms.py <host> <port> list\|grant\|revoke\|ui-rows <pkg> <perm-or-label>` | Permission state and pm-path changes. |
| `rt_device.py <host> <port> <action>` | One-liners: `screen [out.png]`, `rows`, `tap <re>`, `type <text>`, `key <KEYCODE>`, `wake`, `open <pkg>`, `details <pkg>`, `perms <pkg>`, `top`. Fastest path for inspect-then-tap. |
| `rt_shot.py <host> <port> --out screen.png` | `screencap` → base64 → RT01 → decoded PNG for `vision_analyze`. |

After editing any script, parse it before spending a device session:
`python3 -c "import ast; ast.parse(open(f).read())"` — a phone session is expensive (the device re-locks, an install kills the server), so a typo must not be discovered by burning one.

## Core loop

1. Open the screen: `am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:<pkg>` (app settings) or `am start -n <pkg>/<activity>`; `sleep 2`.
2. Wake + unlock first if there is any chance the screen is locked (see the lock pitfalls in SKILL.md).
3. `uiautomator dump /sdcard/rt-ui.xml >/dev/null 2>&1; cat /sdcard/rt-ui.xml`, or let `rt_ui.py` do it.
4. Parse on the HOST. RT01 delivers the shell payload HTML-escaped (`<?xml ...`), so `html.unescape` before `ElementTree.fromstring`.
5. Search with `clickable` UNSET for discovery — Settings row labels are non-clickable children of the clickable row.
6. Tap the CENTER of the bounds (`input tap <cx> <cy>`) and re-dump. A tap that changes nothing means the bounds were stale; re-dump and re-tap, never retry the same coordinates.
7. Loop dump → find → tap → re-dump until the last dump shows the wanted state (e.g. `checked="true"`), then report that dump as evidence.

## Grant a permission

1. `rt_perms.py <host> <port> list <pkg>` — record the BEFORE state.
2. Prefer the pm path: `rt_perms.py <host> <port> grant <pkg> android.permission.<NAME>`. It works while the phone is locked and needs no UI. Verify in a FRESH shell call afterwards (`list` again or `dumpsys package`), because the in-call verify is what hangs on revoke.
3. Only if there is no pm path (or the user asked for the UI): `rt_device.py <host> <port> details <pkg>` → read `rows` for coordinates → `input tap <cx> <cy>` → `rows` again for the next screen → `screen /tmp/x.png` + `vision_analyze`.
4. Compare BEFORE and AFTER `dumpsys package | grep granted=` lines. A permission that was already `granted=true` proves nothing about your action — state that explicitly instead of claiming success.
5. `dumpsys package` prints the requested-permissions block twice (install + runtime sections); grep the `granted=` line, never the bare permission name.

## Revoke is the destructive half

`pm revoke` tears down the app's IO and usually kills the running server: expect either `Connection refused` on the next call or a hang for the full shell timeout while the in-call `dumpsys` never gets a reply frame.

1. Issue the revoke.
2. Do NOT verify inside the same call. Reconnect (the user may have to re-enable the server in the app) and verify in a separate session.
3. Until that separate verify has run, report "revoke issued, server dropped, needs re-enable" — not "revoke done".

## Verified evidence (kept so future sessions trust the path)

- Fold 8: auth, 30 KB dump, `--label` row enumeration, `tap_bounds` opening app details, and a valid 1248x1972 PNG that `vision_analyze` read correctly (home screen with app icons).
- Pixel 11 Pro (Android 17): `wake` (KEYCODE_WAKEUP + `input keyevent 82` + `wm dismiss-keyguard`) took it from the lock screen (fingerpad icon, `Fingerprint sensor` row) into a foreground app; `details com.remotetail.debug` listed App Info rows with `Permissions` around y≈1422-1496; `input tap` on that row opened the Permissions screen; a further tap opened the Notifications sub-screen; the toggle `resource-id="android:id/switch_widget"` reported `checkable="true" checked="false"` and `clickable="false"`. Final state confirmed by screenshot (`vision_analyze`: switch on) and `dumpsys package` `granted=true`.
- Pixel 11 Pro: `rt_perms.py grant ... android.permission.READ_EXTERNAL_STORAGE` → `grant ok`, then `granted=false` → `granted=true` in a fresh `list`.
- Known One UI difference: the Fold 8 app-details page shows notification rows inline and exposes NO `Permissions` row, so `open_permissions()` returns False there. Pixel exposes the row. Treat a False return as "check the actual row set", not as "flow broken".

`vision_analyze` mis-identifies devices (it once called a Pixel lock screen an iPhone). Use it to read SCREEN CONTENT, never to identify which phone you are on — that comes from `getprop ro.product.model`.
