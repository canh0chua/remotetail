# RemoteTail how-to guides

Practical, task-oriented guides for common RemoteTail use cases. If you are new, start with the [README](../README.md) for install and first-run, then pick a scenario below.

- [Using RemoteTail as a drop-in substitute for adb debugging](adb-substitute.md) — run shell commands, read logs, inspect packages, push/install APKs on a phone from anywhere on the tailnet, with no USB cable and no wireless-debugging pairing.
- [Deploying an APK to a remote phone](deploy-apk.md) — build → push → install → verify in one flow.
- [Remote UI automation](ui-automation.md) — tap buttons, read the screen, grant permissions and flip settings on a device with no human in front of it.
- [Day-to-day device admin over the tailnet](device-admin.md) — battery, storage, packages, permissions, screenshots, keep-awake for unattended devices.

## Common setup (all guides)

1. RemoteTail installed on the phone, Shizuku running, server switch on.
2. Phone reachable on the tailnet (`tailscale status` shows it) or on your LAN with bind scope = LAN/ALL.
3. The token from the app's Remote access settings.
4. A host-side copy of the client scripts in [`skill/scripts/`](../skill/scripts) (or `rt_client.py` at the repo root).

Every example below uses the one-shot shell wrapper:

```bash
export RT_HOST=100.x.y.z      # phone's Tailscale IP (or LAN IP)
export RT_PORT=5555
export REMOTETAIL_TOKEN=<token>
python3 skill/scripts/rt_shell.py "$RT_HOST" "$RT_PORT" "id"
```

`rt_client.py` at the repo root is a raw protocol demo instead — it takes only
`[host] [port] [token]` and runs a fixed auth → hello → shell → push sequence,
useful for verifying the framing layer. For ad-hoc commands, use `rt_shell.py`.

Never commit tokens. `skill/references/nodes.yaml` (gitignored) is the canonical place to keep per-node credentials.
