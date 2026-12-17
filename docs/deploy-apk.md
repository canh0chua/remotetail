# Deploying an APK to a remote phone with RemoteTail

One push does both store and install: RemoteTail's `push` verb accepts the APK as a single binary frame, stages it in the app cache, then runs `pm install -r -d` itself.

## Prerequisites

- RT01 connectivity working (see [adb-substitute.md](adb-substitute.md)).
- The APK built. Debug and release builds have different signatures; `pm install -r` across a signature mismatch fails, and same-versionCode reinstalls are silent no-ops. Bump `versionCode` before any build you intend to verify on-device.
- APK size comfortably under the 64 MiB frame cap.

## The fast path

```bash
export RT_HOST=100.x.y.z RT_PORT=5555 REMOTETAIL_TOKEN=<token>
ls -l app/build/outputs/apk/debug/app-debug.apk   # confirm path, never guess it
md5 -q app/build/outputs/apk/debug/app-debug.apk  # macOS; md5sum on Linux
python3 push_latest.py app/build/outputs/apk/debug/app-debug.apk
```

`push_latest.py` sends `push` with an empty `path` (server stores into its own cache), waits for `stored`, then verifies via `dumpsys package <pkg> | grep -E 'versionCode|versionName'`.

## Manual flow (if you want to see the frames)

1. `{"type":"push","path":""}` — empty path, not a destination. Any other path is validated and rejected if unwritable; `/data/local/tmp/...` fails with EACCES because the app uid cannot write it.
2. Send the **entire** APK as **one** binary frame. Chunking into multiple frames desynchronizes the stream → truncated file → `INSTALL_PARSE_FAILED_NOT_APK`.
3. Server replies `{"status":"stored","path":"..."}` then runs `pm install -r -d -S <size>` itself.
4. A connection reset right after `stored` usually means the *running RemoteTail app* was replaced (self-install) — not a network failure. Reconnect and verify.

## Verify

```bash
rtsh "dumpsys package com.example.app | grep -E 'versionCode|versionName'"
rtsh "md5sum /storage/emulated/0/Android/data/com.remotetail.debug/cache/remotetail-upload.apk"
```

Compare the md5 with your local file. If it matches but the version didn't change, you forgot to bump `versionCode`.

## Copy the APK into Downloads (optional)

```bash
rtsh "cp /storage/emulated/0/Android/data/com.remotetail.debug/cache/remotetail-upload.apk /sdcard/Download/myapp.apk"
rtsh "md5sum /sdcard/Download/myapp.apk"
```

Do not `pm install` from `/sdcard/Download` on newer builds ("no access to read file context"); if a manual install is required, stage to `/data/local/tmp` via the shell instead.

## Failure matrix

| Symptom | Cause | Fix |
|---|---|---|
| connection refused on :5555 | server stopped / app replaced | start the app or quick tile; verify with `nc -vz <host> 5555` |
| hang after auth frame | whitelist notification pending | user taps Approve/Deny; do not retry |
| `stored` then EOF, no install log | self-install resetting the link | reconnect and check `dumpsys package` |
| truncated ~64 KiB file | multi-frame payload | resend as one binary frame |
| install fails signature | debug vs release mismatch | uninstall first or match build variant |
| EACCES / nothing on device | `/data/local/tmp` target used | use empty `path` (app cache) |
