# RemoteTail

RemoteTail turns an Android phone into a private, token-authenticated shell host on your tailnet. Install it on the phone, flip the switch, and any machine on your Tailscale network can open an authenticated TCP socket, run shell commands as the shell/Shizuku uid, push and install APKs, stream output, and drive the device UI — no USB cable, no wireless debugging, no public exposure.

It is built for people who administer Android devices they own or manage and want one small, auditable channel to do it from anywhere Tailscale reaches — including older phones without native ADB-over-Wi-Fi.

**Task-oriented walkthroughs** live in [`docs/`](docs/README.md): using RemoteTail as an adb-debugging substitute, deploying an APK, driving the on-device UI, and day-to-day device admin over the tailnet.

<p align="center">
  <img src="docs/screenshots/dashboard.jpg" alt="RemoteTail dashboard: server switch, keep-awake, bind addresses, and live activity log" width="320">
</p>

## What it is

```
┌──────────────┐        Tailscale tailnet         ┌─────────────────────┐
│  your host   │ ───── RT01 over TCP :5555 ─────► │  phone running      │
│  (laptop /   │ ◄── framed JSON / binary ─────── │  RemoteTail         │
│   server)    │     token-authenticated          │  + Shizuku / Porter │
└──────────────┘                                  └─────────────────────┘
```

- **Transport** — a small framed protocol (`RT01`) over a raw TCP socket, reachable over Tailscale by default. JSON frames for control, binary frames for payloads, 12-byte header (`magic + flags + length`).
- **Auth** — first frame carries a token; the phone compares it in constant time and answers or drops. Optional whitelist mode with Approve/Deny prompts for anyone off-tailnet.
- **Privilege** — commands run through Shizuku/Porter, i.e. with shell-level (uid 2000) rights, not as a normal app. No root required.
- **UI control (optional)** — a dedicated accessibility service exposes the node tree and taps/gestures over the same socket, behind its own kill switch.

## Feature tour

- Authenticated remote shell with streamed output and exit-code reporting
- APK push + install in one round trip (store-then-install)
- Single-screen dashboard: server switch, scope selector, uptime, connected peers, live activity log
- Three bind scopes: Tailscale only, LAN, or all interfaces (all-interfaces is for testing; Tailscale is the sane default)
- Whitelist mode with per-peer approve/deny, plus an auto-allow toggle for `100.64.0.0/10` tailnet peers
- Keep-awake, battery-optimization handling, quick-settings tile, persistent notification with Stop/Cycle-scope actions
- Remote UI control over accessibility: read the node tree, tap/type/swipe, back/home/recents, app launch — all behind a second explicit opt-in
- Suspicious-access alerts pushed as high-priority notifications (bad tokens, rejected scope, connection caps)
- Deterministic build: plain Gradle, no network secrets in the repo

## Requirements

- Android 10+ (minSdk 24-ish; built against API 37)
- [Shizuku](https://shizuku.rikka.app/) running on the device (or a Porter-class substitute)
- Tailscale on both ends, or another network path you trust
- A debug/release keystore if you want to build release yourself

## Build & install

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 17)
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

Release builds read `app/signing_cert.p12` plus `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` from the environment; no signing material is committed. Debug builds are the default for local work.

### Releases

Tagged releases (`v*`) are built automatically by [GitHub Actions](.github/workflows/android.yml) and published on [GitHub Releases](../../releases):

- Every `v*` tag gets an installable **debug-signed APK** attached — no setup required.
- If the repo has signing secrets configured (`SIGNING_CERT_P12` base64-encoded keystore, `SIGNING_CERT_PASSWORD`, `SIGNING_KEY_ALIAS`), the **signed release APK** is attached too; without them CI still runs tests and simply skips signing.

To cut a release: bump `versionCode`/`versionName` in `app/build.gradle`, then `git tag v0.x && git push origin main --tags`.

First run:

1. Grant Shizuku access when prompted.
2. Open RemoteTail, tap the server switch.
3. Copy the token shown on first launch (or regenerate it from Remote access settings).
4. Point your client at `100.<x>.<y>.<z>:5555` with the token.

## Wire protocol in one paragraph

`RT01` frames: 4-byte magic, then big-endian u32 flags (bit0 JSON, bit1 binary, bit2 FIN), then big-endian u32 payload length. First frame is `{"token":"..."}`. Server replies `{"status":"ok","message":"authenticated"}`. Then `shell`, `push`, `keep_awake`, `hello`, and `ui_*` verbs apply; shell output streams as binary frames terminated by `{"status":"done","exit":"N"}`. Full framing and verb reference: [`skill/references/protocol.md`](skill/references/protocol.md).

## For agents

This repo ships a ready-made agent skill at `skill/` (source of truth). Install into Hermes (or adapt the paths for any other agent runtime) with:

```bash
mkdir -p "${HERMES_SKILLS_DIR:-$HOME/.hermes/skills}/remotetail-ops"
cp -R skill/. "${HERMES_SKILLS_DIR:-$HOME/.hermes/skills}/remotetail-ops/"
```

The skill documents the connection policy (RemoteTail first, adb only as fallback), the RT01 client helpers in `skill/scripts/`, the push/install flow, the UI-automation loop, and the failure modes that actually bite. Start at [`skill/SKILL.md`](skill/SKILL.md); deep dives live in [`skill/references/`](skill/references/). Device registry lives in the gitignored `skill/references/nodes.yaml` (see `nodes.example.yaml`).

## Repository layout

```
app/                     the Android app (Kotlin/Java, Material 3 "Delta" dark theme)
skill/                   agent skill: RT01 client scripts, runbooks, references
docs/                    how-to guides + screenshots (docs/screenshots/)
rt_client.py             standalone RT01 client (env/argv credentials)
push_latest.py           build-verify-push helper for the debug APK
```

## Security notes

- The token is a bearer credential. Treat the phone's Tailnet ACLs and the token like root on the phone — because with UI control enabled, they effectively are.
- `allowBackup=false`; tokens live in private app storage.
- Auth failures are rate-limited and surfaced as notifications; the server does not log token values.
- UI control requires *both* the in-app switch and the accessibility service; either off and `ui_*` verbs return `ui control disabled` / `accessibility service not enabled`.

## License

GPL-3.0-or-later. See [LICENSE.md](LICENSE.md).
