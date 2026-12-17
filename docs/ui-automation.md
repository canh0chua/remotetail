# Remote UI automation over RT01

Tap buttons, read the screen, grant permissions and flip settings on a phone with no human in front of it — over the same RT01 socket as the shell channel. Powered by an accessibility service plus an in-app kill switch; both must be on.

## Enable it on the phone

1. RemoteTail → UI control toggle **on**.
2. Android Settings → Accessibility → **RemoteTail UI control** → on.
3. Keep the screen on, or be ready to wake it. `ui_*` verbs return nothing useful on a locked/off screen; the shell channel still works.

If a call returns `ui control disabled`, the in-app toggle is off. If it returns `accessibility service not enabled`, the Settings toggle is off.

## The core loop

Everything is host-side: dump the foreground tree, find the node by text, tap its bounds center, re-dump to confirm.

```bash
# wake + clear keyguard (no-op-safe if already awake)
python3 skill/scripts/rt_bgcheck.py $RT_HOST 5555 --ensure

# dump the tree / find / tap
python3 skill/scripts/rt_ui.py $RT_HOST 5555 --dump
python3 skill/scripts/rt_ui.py $RT_HOST 5555 --find 'Allow'      # clickable nodes only
python3 skill/scripts/rt_ui.py $RT_HOST 5555 --label 'Notifications'  # all nodes
python3 skill/scripts/rt_ui.py $RT_HOST 5555 --tap 'Allow'
```

Rules that keep you out of trouble:

- Parse dumps on the host, never on-device. RT01 delivers shell output HTML-escaped — `html.unescape` before `ElementTree.fromstring`.
- Search with `clickable` **unset** for discovery (Settings row labels are non-clickable children of the clickable row).
- Tap the **center** of bounds; never hard-tap a guessed coordinate. A tap that changes nothing means stale bounds — re-dump, don't retry.
- Refs are generation-scoped: re-fetch `ui_tree` after every action, never cache refs.
- If a PIN/pattern/password is set, `wm dismiss-keyguard` is a no-op and no app can bypass it. Stop and ask the user.

## Common tasks

**Grant a permission without touching UI** (preferred):
```bash
python3 skill/scripts/rt_perms.py $RT_HOST 5555 list com.example.app
python3 skill/scripts/rt_perms.py $RT_HOST 5555 grant com.example.app android.permission.CAMERA
```
Verify in a *fresh* shell call afterwards; the in-call verify is what hangs on revoke.

**Open a screen directly:**
```bash
rtsh "am start -a android.settings.APPLICATION_DETAILS_SETTINGS -d package:com.example.app"
```

**Screenshot for vision models:**
```bash
python3 skill/scripts/rt_shot.py $RT_HOST 5555 --out /tmp/phone.png
```

**One-liners:** `rt_device.py <host> <port> screen|rows|tap <re>|type <text>|key <KEYCODE>|wake|open <pkg>|perms <pkg>|top`.

## Lock-screen behavior

- Screen off / keyguard up: `ui_*` calls fail or return an empty tree. Run `rt_bgcheck.py --ensure` first. Exit codes: 0 ready · 2 secure lock (stop, ask user) · 3 did not wake · 4 unreadable.
- Swipe/None keyguard: agent may wake itself (`KEYCODE_WAKEUP` → `82` → `wm dismiss-keyguard`).
- PIN/pattern/password: stop and ask. Never attempt to brute-force a PIN pad via `input tap`.
