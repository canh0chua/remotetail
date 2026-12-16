# Pushing & installing an APK

Goal: get a built APK onto the phone and have it installed. RemoteTail's own `push` verb already stores **and** installs.

1. Build the APK and record its absolute path, size, and md5. Never guess the artifact path — `ls -l` it first.
2. Confirm which build variant you are shipping. Debug (`com.remotetail.debug`) and release (`com.remotetail`) are differently signed; `pm install -r` across signature mismatch fails, and same-versionCode reinstalls are silent no-ops. Bump `versionCode` before any build you intend to verify on-device.
3. Connect and authenticate (see `protocol.md`).
4. Send `{"type":"push","path":""}` — empty path, not a destination. The server stores to its app cache; do NOT use `/data/local/tmp/...` (EACCES for the app uid, silent drop).
5. Send the **entire** APK as a single binary frame. Chunking into multiple RT01 binary frames desynchronizes the stream (truncated file, INSTALL_PARSE_FAILED_NOT_APK). A send loop on the TCP socket is fine.
6. Server replies `{"status":"stored"}` then runs `pm install -r -d -S <size>` itself. A connection reset right after `stored` usually means the *running server app* was replaced — not a network failure.
7. Verify in a fresh session: file md5 of the staged copy, then `dumpsys package <pkg> | grep -E 'versionCode|versionName'`.

## Copying into Downloads

If the user wants the APK as a file, copy from the app cache via the RT01 shell:
`cp /storage/emulated/0/Android/data/com.remotetail.debug/cache/remotetail-upload.apk /sdcard/Download/<name>.apk` then `md5sum` it on-device and compare with the local file. Do not `pm install` from `/sdcard/Download` on newer builds ("no access to read file context"); stage to `/data/local/tmp/` via shell instead if a manual install is required.

`push_latest.py` in the repo automates the happy path (push with empty path + explicit copy/install fallback). Read `push_latest.py --help` / its docstring before running; pass the APK path as argv, host/port/token via env (`RT_HOST`, `RT_PORT`, `RT_TOKEN`) or `skill/references/nodes.yaml`.

## Failure matrix

| Symptom | Cause | Fix |
|---|---|---|
| connection refused on :5555 | server stopped / app replaced | start the app or quick tile; verify with `nc -vz <host> 5555` |
| hang after auth frame | whitelist notification pending | user must tap Approve/Deny; do not retry |
| `stored` then EOF, no install log | self-install resetting the link | reconnect and check `dumpsys package` |
| truncated ~64 KiB file | multi-frame payload | resend as one binary frame |
| install fails signature | debug vs release mismatch | uninstall first or match build variant |
| EACCES / nothing on device | `/data/local/tmp` target used | use empty `path` (app cache) |
