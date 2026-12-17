# Day-to-day device admin over the tailnet

Unattended or across-the-room admin for phones you own: battery, storage, packages, permissions, screenshots, keep-awake. All over RT01; no USB.

## Health snapshot

```bash
rtsh "dumpsys battery | grep -E 'level|status|health|plugged'"
rtsh "df -h /data /sdcard"
rtsh "cat /proc/meminfo | head -3"
rtsh "settings get global stay_on_while_plugged_in"
rtsh "dumpsys deviceidle | grep -E 'mState|mLightIdle'"
```

## Keep-awake for unattended devices

The app has a keep-awake toggle (PARTIAL_WAKE_LOCK) — note it keeps the CPU awake, **not** the screen. It does nothing for `ui_*` calls on a locked device. For a kiosk-style setup also set `stay_on_while_plugged_in` (1=AC, 2=USB, 4=wireless; 7 = all):

```bash
rtsh "settings put global stay_on_while_plugged_in 7"
rtsh "svc power stayon true"
```

## Packages & permissions

```bash
rtsh "pm list packages -3"                      # third-party only
rtsh "pm list packages -d"                      # disabled
rtsh "pm disable-user --user 0 com.example.bloat"
rtsh "pm enable com.example.bloat"
rtsh "dumpsys package com.example.app | grep granted="
```

`dumpsys package` prints the permission block twice (install + runtime sections); grep `granted=` lines, never bare names.

## Network & connectivity checks

```bash
rtsh "ip -4 -o addr show"        # what the phone thinks its LAN IP is (feeds nodes.yaml wifi_hosts)
rtsh "ip route"
rtsh "ping -c 2 100.100.100.100" # tailnet MagicDNS endpoint, if configured
```

## Screenshots & evidence

```bash
python3 skill/scripts/rt_shot.py $RT_HOST 5555 --out /tmp/phone.png
```

`screencap -p` printing "Multiple displays were found" on multi-display devices is benign; the PNG is written, then pulled.

## Reboots and power

```bash
rtsh "reboot"            # full reboot; RemoteTail comes back if the app is set to start on boot
rtsh "reboot -p"         # power off (if permitted)
```

After a reboot you must wait for boot + Shizuku + RemoteTail to come up; poll `nc -vz $RT_HOST 5555` rather than assuming. Shizuku itself does not survive a reboot unless started by wireless debugging, root, or a start-on-boot mechanism — after a power cycle you may need to re-activate Shizuku on the device before RemoteTail's shell channel works.

## Notifications & alerting

RemoteTail raises high-priority notifications for auth failures, scope rejections and connection caps. Check them with:

```bash
rtsh "dumpsys notification --noredact | grep -A2 -i remotetail"
```

## Hygiene

- Rotate the token in RemoteTail → Remote access settings if a host is lost; update `nodes.yaml`.
- Whitelist mode: Approve persists per peer; a lost/stolen host should be removed from the whitelist on the phone.
- `allowBackup=false` is already set; the token lives in private app storage.
