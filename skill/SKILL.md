---
name: remotetail-ops
description: "Drive an Android phone over Tailscale via RemoteTail: shell, push/install APKs, and UI automation over the RT01 protocol."
version: 1.5.2
author: Hermes Agent
license: GPL-3.0-or-later
tags: [remotetail, android, tailscale, adb, shell]
---

# RemoteTail ops

RemoteTail turns an Android phone into a private, token-authenticated shell host on a Tailscale tailnet. This skill is how an agent drives one: connect, authenticate, run shell commands, push/install APKs, and (optionally) tap through the UI. Everything is host-side; the phone only runs the app and Shizuku/Porter.

Source of truth for the app is this repo (`skill/` — do not edit an installed copy directly; re-run the install step below).

**Release-publishing rule**

The full release flow (v0.39, 2026-12-19):
1. `sed -i '' 's/versionCode <N>/versionCode <N+1>/' app/build.gradle` and `sed -i '' 's/versionName "v0.<prev>"/versionName "v0.<new>"/'`; confirm both with `grep -n versionCode app/build.gradle`.
2. Build (`JAVA_HOME=/usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ./gradlew :app:assembleDebug -q`); note `app/build/outputs/apk/debug/app-debug.apk` md5.
3. Commit the bump (and any pending UI/code work), `git push origin main`.
4. `git tag vX.Y && git push origin vX.Y`. Tag push triggers Android CI (.github/workflows/android.yml) which publishes the release with app-debug.apk attached; no signed release APK is produced (SIGNING_CERT_P12 unset). CI can leave a stale 'draft' release from a rewound tag behind — delete it with `gh release delete <tag> --yes` before pushing a recreated tag.
5. Poll `gh release list` (~90 s) and confirm the tag is `Latest` and not a draft, then `gh release view vX.Y` to confirm `draft=false`, `asset: app-debug.apk`, and the published timestamp.
6. Install the fresh APK on every reachable phone (adb for adb-reachable devices; `push_apk.py` RT01 self-install for RT01-only devices) and verify `dumpsys package <pkg> | grep -E 'versionCode|versionName|lastUpdateTime'` shows the new build on each, plus a smoke `echo <node>-ok` / `s9-ok` over the RT01 shell channel.

After a force-with-lease push of a tag rewrite, poll `gh release list` and confirm the tag is `Latest` and not a draft before declaring the release done.

**Rewriting history on a published tag (e.g. "remove this commit"):** if the user wants a commit removed from published history, confirm the target (revert vs. rewrite) and what should be kept before acting. For a true removal: rebase `main` so the two commits are gone, keep the post-commits, re-tag the kept HEAD (`git tag -f v0.38 <new-head>`), delete the remote tag (`git push origin :refs/tags/v0.38`), force-push `main` and the re-created tag (`git push --force-with-lease origin main <tag>`), delete the stale draft release left by the old CI run (`gh release delete <tag> --yes`), and re-push the tag so it triggers a clean CI run that publishes a fresh `Latest` release. Confirm the release is `Latest` and not a draft before reporting done. macOS `sed` needs `sed -i ''` (empty suffix) for in-place edits and `git rebase` needs `GIT_SEQUENCE_EDITOR` pointed at a helper script (or `GIT_SEQUENCE_EDITOR='sed -i "s/^pick <sha> /drop <sha> /"'` with the macOS `''` flag) — the plain `git rebase -i` fails with `Terminal is dumb, but EDITOR unset`.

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

**Standing rule (user correction 2026-12-21):** Always probe both Wi-Fi (`wifi_hosts` from `nodes.yaml`) AND Tailscale (`host`) before declaring a node down. A Tailscale peer showing "offline, last seen …" describes the tailnet control plane only — the same phone can be fully reachable on LAN. Conversely, a node whose LAN auth times out (whitelist-prompt signature) may accept the tailnet path fine. Probe BOTH paths and pick the working one before giving up or rewriting nodes.yaml.

Example: `python3 scripts/rt_connect.py "S10e"` prints the chosen path to stderr and runs `id` as a smoke test.

1. Read `references/nodes.yaml`. Keys per node: `name`, `host` (Tailscale IP), `port` (default 5555), `token`, `notes`, optional `wifi_hosts` (list of LAN IPv4 strings, e.g. `[192.168.4.29]`) and `wifi_seen` (ISO date of last successful LAN verification). Credentials live there, in `RT_TOKEN`/`RT_HOST`, or nowhere — never go hunting through other config files, and never print a token. If the token is missing, stop and ask the user; two identical failed lookups means stop, not look harder. `notes:` lines record past probe results, not current state — never treat a stale "unreachable" note as evidence; re-probe. After a successful LAN connect, write that address into `wifi_hosts` (+ refresh `wifi_seen`) so the next session starts LAN-first.
2. `rt_connect.connect_with_fallback(query)` tries, in order: each entry in `wifi_hosts` (1.5 s TCP connect + RT01 auth), then `host` (Tailscale, full timeouts). First success wins; on total failure it raises — report the last error, do not keep guessing addresses. Before declaring a node down after that raise, escalate once: manual TCP connect (3-5 s timeout) to each KNOWN LAN candidate in `wifi_hosts` — the 1.5 s probe can time out on a waking phone that accepts a 5 s one, and ICMP ping to a phone proves nothing (often dropped). The 1.5 s LAN probe can time out on a waking phone that accepts a 5 s one; ICMP ping to a phone proves nothing (often dropped); and a Tailscale peer showing "offline, last seen …" describes the tailnet path only — the same phone can be fully reachable on LAN; conversely a node whose LAN auth times out (whitelist-prompt signature) may accept the tailnet path fine — probe BOTH paths and pick the working one before giving up or before rewriting nodes.yaml.
2b. **Unknown LAN address:** when a node has no usable `wifi_hosts` and its tailnet peer is offline, scan the LAN /24 for TCP :5555 listeners (threaded connect, ~1.2 s timeout) to surface candidate servers. A scan only proves TCP-open; identify a candidate with a real helper auth round-trip (temporarily add it to that node's `wifi_hosts`, then `rt_connect.py <name>`) before writing it into nodes.yaml.
2c. **Known wifi_host goes silent mid-session:** the node's entry lists an address from a previous successful connect; the phone has probably moved (DHCP lease renewal, sleep, network rejoin). Do NOT declare the node down - the address is stale, not the node. Re-scan the /24 for :5555 listeners, authenticate each surviving candidate with the node's token, identify the device by `getprop ro.product.model` (the S9 at .177 answering with no whoop packages is NOT the S10e, even if nodes.yaml says .40). If the candidate that matches the node's identity is at a different IP, update `wifi_hosts`/`wifi_seen` and refresh the `notes:` line; if no candidate matches the identity, report the node as unreachable-on-LAN and fall back to Tailscale (which may also be offline). A scan probe is only a hint; identity comes from token-auth + getprop.
3. On the Tailscale path, the helper sends `{"type":"hello"}`; if the phone replies with an `addresses` block it re-probes each LAN candidate from this host and rewrites `wifi_hosts`/`wifi_seen` in nodes.yaml atomically. Old APKs without `addresses` fall back to `ip -4 -o addr show` over the shell channel. `wifi_hosts` is refreshed on every Tailscale connect, so the list self-heals after DHCP changes.
4. LAN path requires the phone's bind scope to be LAN or ALL (RemoteTail settings → scope). Scope=Tailscale refuses LAN clients at connect time; the helper will just fall back to Tailscale. LAN peers are also subject to whitelist mode — off-tailnet peers may get an Approve/Deny prompt.
5. RT01 handshake: send `{"token":"<token>"}` as the first frame; expect `{"status":"ok","message":"authenticated"}`. Details: `references/protocol.md`.
6. Hang (no reply ≥ ~5 s) after a correctly-framed auth frame → whitelist mode; the user must tap Approve/Deny. You cannot self-approve over the network — report and wait. CRITICAL: raw newline-terminated `{"token":...}` over a plain socket is NOT an RT01 frame — it gets silence from ANY server, including a perfectly healthy one. The trap wears a convincing disguise: an inline python probe (`socket.create_connection` + `json.dumps({'token':...}) + '\\n'`) feels framed but carries no RT01 magic/length header, so a battery of such probes burns 10+ minutes and misdiagnoses an up server as dozing or whitelist-blocked. Never judge reachability or the whitelist by any hand-rolled socket probe: use `rt_shell.py`/`rt_connect.py`/the `RemoteTail` class, which speak real framing. A helper auth that succeeds right after N silent hand-rolled probes means the phone was fine all along and the probes were the fault. Exception: USB-debugging whitelist-add (below). Note that TCP-connect-succeeds + auth silence is this signature, not a network fault — don't loop probes; check prefs or ask the user to approve.
6c. Doze revival is real: a node that timed out on every attempt (tailnet + LAN) for an hour can answer the very next RT01 auth with no user action (doze wake, re-association). Between give-up decisions, re-run the actual RT01 auth round-trip at least once — a TCP-only probe cannot see a server that came up seconds earlier, and "offline, last seen" describes the tailnet control plane, not the phone's current reachability. Keep retry cadence patient (tens of seconds, several rounds over at least 5 minutes) before declaring a node down; TCP can connect instantly while every framed auth stays silent for minutes until the dozing server wakes — that signature means keep looping the auth round-trip, not that the server is hung. On a long-unreachable node ask the user to open the Tailscale app once — that reliably revives the tunnel.
6d. **Silent auth with an open TCP port has a second cause: deep doze.** In doze the phone keeps accepting TCP into the kernel backlog while the app's accept thread is frozen, so correctly-framed auths from an ALREADY-whitelisted peer go silent, byte-identical to the whitelist-prompt signature (Pixel 11 Pro 2026-12-18). With adb to the phone, verify instead of waiting on approval: `dumpsys deviceidle | grep mState=` (IDLE/QUICK_DOZE_DELAY = doze), `dumpsys deviceidle whitelist | grep remotetail` (entry present = not whitelist-pending), `ip addr show tun0` (absent = Tailscale VPN off, so the tailnet path is dead regardless of everything else), `ss -ltn` for the :5555 listener, and `logcat -d | grep RemoteTail` (no client lines for your probes = the app never saw them, not that it rejected them). Mitigate with `adb shell dumpsys deviceidle whitelist +com.remotetail.debug` plus `+com.tailscale.ipn` (the tunnel must survive doze too); framed auths then answer in seconds and keep answering through forced deep IDLE. The exemption is runtime-only (cleared at reboot); the durable fixes are Settings → Apps → RemoteTail → Battery → Unrestricted, in-app keep-awake (a partial wakelock blocks deep doze), or v0.38+ DozeWatch (the listening notification gains `[doze: auth may stall]` and the main screen shows a tappable banner that opens the system battery-exemption dialog whenever the server is listening + keep-awake off + no exemption). Doze can also clear on its own (item 6c maintenance window), so a late success does not prove which intervention worked — report 'consistent with doze', not 'proven'. When recommending the durable fix, default to the battery-optimization exemption over keep-awake: a held wakelock blocks CPU deep sleep continuously, while the exemption only removes the doze freeze (battery ranking in references/keep-awake-and-lock.md).
6e. **Map a LAN address to a device before acting on it; a port-5555 answerer is not a node identity.** A user-supplied IP is an assertion, not a lookup result: bind it to a node only after confirming which phone owns it (on-device `ip addr show wlan0` over any working transport, ARP, or a successful RT01 auth against that node's token). Two nodes on one /24 both serve :5555, and a sweep or a user recollection can surface the wrong phone's server; diagnosing node X through node Y's server wastes the session and can write wrong facts into nodes.yaml. When the working transport dies mid-session (adb-tls mDNS serials rotate; the RT01 socket usually persists), finish the remaining phone-side checks over whichever path still answers before concluding anything.

6a. **TCP, not ping:** LAN reachability is judged by a TCP connect to :5555 plus an RT01 auth round-trip. ICMP ping to a phone is routinely dropped or absent and has produced false `blocked_device_offline` reports (Fold 8 2026-12-16: ping failed while TCP+auth succeeded). Probe sockets with a threaded 5 s timeout, not `nc -vz` under a short shell timeout (that hits the 30 s tool timeout). The correct env var is `REMOTETAIL_TOKEN` (not `RT_TOKEN`).
6b. If the user gives a brand-new address for a node (Wi-Fi or tailnet), verify before writing it into `references/nodes.yaml`: ARP/tailscale-whois to confirm it belongs to that device, and one TCP probe. Do not overwrite a working entry with an unverified guess.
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
- Verify with `REMOTETAIL_TOKEN=... python3 scripts/rt_shell.py <phone-ip> 5555 "echo ok"`; success = the entry persists in the app prefs, not merely a zero exit.
- The broadcast calling argument must be `peer`, never a bare host: `am broadcast ... --es peer <host-ip>`; an empty/missing `--es peer` fails with `IllegalArgumentException: Argument expected after "peer"`. Two calls in one shell are fine, but read the local LAN IP first (see below).
- Check the whitelist state before/after in prefs, not by watching the UI: `adb -s <serial> shell run-as com.remotetail.debug cat shared_prefs/com.remotetail.debug_preferences.xml | grep -i whitelist`. `checked="true"` on the switch is not proof; the prefs file is.
- Pending-unblock recipe (peer already prompted, approval window still open): start the RT01 client in the background with its output redirected to a file, wait ~6 s, broadcast `WHITELIST_ADD` with the peer, then read the file — a successful unblock shows the command's output and `exit=0` instead of the 30 s `not approved by user` error. Foreground shells refuse trailing `&`, so the client must be launched as a background task.
- The host's LAN address is not `ipconfig getifaddr en0` on this Mac (en0 is empty; the active interface is often en1) — `ipconfig getifaddr en1` / `ifconfig | grep 'inet '` and pick the address inside the phone's subnet (e.g. `192.168.4.x`).
- Toggling the whitelist switch on screen: the Switch node's bounds are the inner `[108,603][972,747]` region (~y=675), not the parent row `[60,555][1020,807]` (~y=462) — tapping the parent row does nothing and repeated identical taps look like the toggle is broken. Tap the node's own bounds; `input tap` on the parent is the usual cause of "the switch never flips".

`scripts/rt_connect.py` CLI: `python3 scripts/rt_connect.py <node-name-or-host>` — smoke-tests `id` and prints `[remotetail] via wifi <ip>` or `via tailscale <ip> (wifi unreachable: <reason>)` on stderr. Import it from your own scripts; do not hand-roll the probe loop.

## User-facing how-to docs

The repo ships task-oriented guides in `docs/` (adb-substitute, deploy-apk, ui-automation, device-admin; index `docs/README.md`). They are for humans, not agents — keep them consistent with this skill when scripts or env vars change. Any example placed in them must obey this skill's hard rules (no pipes in RT01 shell commands — filter output on the host; `REMOTETAIL_TOKEN` not `RT_TOKEN`). If a doc and this skill disagree, this skill wins and the doc is wrong.

## Core recipes

- **One shell command:** `python3 scripts/rt_shell.py <host> <port> "<cmd>"` with `REMOTETAIL_TOKEN` in env (an `RT_TOKEN=` export fails with the usage banner). It exits non-zero on auth failure.
- **Large shell outputs are not capped at 2.5 KB:** measured on 2026-12-19 — 200k-line `seq` streams fine; the client dies only around ~1M lines (`EOF after 0/7 bytes`, server closes the socket). The real failure modes are (a) framing fragility when payload bytes contain `RT01` (nested-magic mis-frame, e.g. `pm list packages whoop` returning SecurityException noise) and (b) line-based transport which cannot carry binary. Prefer narrow commands (`pm path <pkg>`, `wm size`) anyway; chunked base64 helpers (push path) remain the only known-working binary-pull path today.
- **Pull a large file off the phone:** use the `pull` verb + `scripts/rt_pull.py`. `REMOTETAIL_TOKEN=<token> python3 scripts/rt_pull.py <host> <port> <remote_path> <out_file>` sends `{"type":"pull","path":"<abs path>"}` and writes binary frames verbatim; the server streams `cat <path>` through the raw binary shell channel (`IShellBinaryCallback` / `ShizukuRunner.execBinary` / uid-2000 Shizuku) which does NOT HTML-escape or line-split, so binary survives intact. Final JSON frame is `{"status":"done","exit":"N"}`; nonzero exit means the path is unreadable. Requires the RemoteTail build that ships the `pull` verb (v0.40+ dev build, not the published v0.39 release). Do NOT base64 over shell (it HTML-escapes and desyncs on large files). If a pull dies mid-stream, do NOT assume it's the size cap — check whether the payload contained nested `RT01` magic bytes. Fallbacks when the phone is on an older build: adb transport (USB or wireless debugging the user toggles — adbd is not startable from the uid-2000 shell); chunked base64 via the push-verb pattern (stage_install_apk.py pattern, ~100 KB base64 per command frame, md5-verify after decode) for small-to-medium files; narrow metadata commands (`pm path`, `stat -c '%s'`, `md5sum`, `dumpsys package <pkg> | grep -E ...`) for lookup.
- **Push a large APK to install (non-RemoteTail app):** the `push` verb installs into the RemoteTail app itself — it cannot install a different package. Smoke-test the route first (`rt_connect.py <node>`): staging to a dead host fails on the ~60 s connect timeout with a raw socket.timeout traceback and uploads nothing. Run `REMOTETAIL_TOKEN=... python3 scripts/stage_install_apk.py --apk <path> --host <ip>`: it streams base64 in 100 KB command frames to `/data/local/tmp/<name>.b64` (single-frame RT01 shell command per chunk; 200 KB command frames fail with rc 1 — stay at 100 KB), decodes, verifies md5, and `pm install -r -d` from the shell uid. Manual equivalent: (1) base64-encode locally; (2) append chunks via `printf '%s' '<chunk>' >> /data/local/tmp/<name>.b64`; (3) `base64 -d`; (4) verify `md5sum` matches local; (5) `pm install -r -d /data/local/tmp/<name>.apk` from the shell uid. Chunk size: 100 KB base64 (~75 KB binary) balances RT01 frame limits and command latency; expect ~2-3 chunks/second on LAN. Do not use pipes in RT01 shell commands — they desync framing (`EOFError: EOF after N/<nonsense-total>`).
- **Push & install an APK:** read `references/push-and-install.md` first (empty `path`, one binary frame, verify by md5 + `dumpsys package`). `scripts/push_apk.py` automates push + verify + Downloads delivery; its rc 3 right after the push is the self-install success signature, not a failure.
- **Pull a file (e.g. an installed APK from a phone whose adb is unavailable):** `REMOTETAIL_TOKEN=<token> python3 scripts/rt_pull.py <host> <port> <remote_path> <out_file>` — see the pull bullet above. Pairs with `pm path <pkg>` for locating the file. Before relying on `pull`, confirm the build actually ships it (`dumpsys package <pkg> | grep -E 'versionCode|versionName'` — pull verb needs the v0.40+ dev build, NOT the published v0.39). An older install replies `unknown request type: "pull"`; then either upgrade (adb / manual) or fall back to chunked base64 over the shell channel. `push_apk.py` can die with `ERROR: push connection dropped: EOF after 0/12 bytes` before any frame goes out — do NOT trust that as a clean install; verify the target build with `dumpsys package` after the push instead of trusting the script's exit code.
- **Screenshot:** `python3 scripts/rt_shot.py <host> <port> --out /tmp/shot.png` (port is a required positional, unlike older `rt_shell.py`-only usage). A ~14 KB near-black PNG is a lock screen, not app content — re-wake and re-shoot before concluding anything from the image.
- **UI automation (taps, permissions, reading the screen):** read `references/ui-automation.md`. Use `scripts/rt_ui.py`; never hand-roll framing.
- **Screen/lock check before UI work:** `scripts/rt_bgcheck.py` (`--ensure` wakes and clears an insecure keyguard; see "Background & lock-screen behavior" below).
- **Troubleshooting:** `references/troubleshooting.md` — refused connections, hangs, resets after self-install, token mismatches, lock-screen dead ends.
- **Protocol details:** `references/protocol.md` — framing, verbs, whitelist semantics.

## Always-on rules

- Verify `authenticated` before any shell command; check `exit=` on every command; never claim success unverified.
- After editing the `scripts/` helpers, `python3 -c "import ast; ast.parse(open(f).read())"` before burning a device session.
- Wake/unlock before any UI work; if a PIN pad appears, stop and ask the user.
- Never print or commit tokens; `references/nodes.yaml` stays gitignored.
- The shell on the phone has no Python; parse dumps on the host. Size the command's expected output before running it: `stat -c '%s'`, `md5sum`, `pm path <pkg>`, `dumpsys package <pkg> | grep -E ...` are safe. Large text output streams until ~1M lines, but never pipe a large binary into stdout — `base64 <file>` for MB-scale files desyncs framing; use `rt_pull.py` (pull verb) or, on older builds, adb. For real binary pulls (APKs) use `rt_pull.py`, not base64 over shell.
- No pipes in shell commands (`cmd | grep x`): the pipe output desyncs the RT01 framing mid-stream (`EOFError: EOF after N/<nonsense-total>`); run the plain command and filter the output on the host.
- Same no-progress check twice → stop and surface the blocker. Same rule applies to toolchain churn: after the harness flags an identical-cycle (repeated same-arguments sed/python edits no-oping), stop looping and use read_file+patch with a distinct target, then verify by re-reading. Do not keep re-running the same shell mutation to chase a state you have not confirmed.
- Do not hand-roll RT01 socket probes (`json.dumps({'token':...}) + '\\n'`) to test reachability — no magic/length header means the server stays silent; `rt_shell.py`/`rt_connect.py` are the only valid probes.
- Fold 8: the screen re-locks / drops to black between wakes even after `wm dismiss-keyguard`; a bare swipe only clears the scrim once before re-locking. For screenshots keep the wake+dismiss+capture in ONE command, re-shoot after every re-wake, and verify the PNG is not a ~14 KB uniform-black frame before trusting it. If it keeps re-locking, prefer the S10e (USB adb) for UI QA.
- Shell output can desync framing when payload contains nested `RT01` bytes (e.g. `pm list packages` emitting noise containing the magic). `sys.stdout` content that matches `RT01` as a literal is what breaks the reader — not raw length. Keep commands narrow and filter on the host; never trust a large dump as a single RT01 shell command.
- **Logcat self-amplification (RT01):** Every `logcat -d` command sent via RT01 is logged by `RemoteEventLog.post()` → `Log.i("RemoteTail", message)`. The next `logcat -d` captures that previous command echo (HTML-escaped `&lt;`/`&amp;lt;`), creating geometric growth: each query's output nests the previous query's command again (`&amp;amp;lt;`, `&amp;amp;amp;lt;`, etc.). A 50k-line dump produces a single massive line of nested escapes that overwhelms the server's 4-client cap and 30s read timeout, triggering `ConnectionResetError` and killing the server process. **Do NOT run `logcat -d` via RT01 while diagnosing crashes.** Use `adb logcat` directly or redirect to `/sdcard/*.txt` first, then `cat` the file.
- Relaunching an app over RT01: prefer `am start -n <pkg>/<activity>` over `monkey -p <pkg> -c android.intent.category.LAUNCHER 1` — monkey output desynced framing with `EOFError: EOF after <small>/<huge>` on at least one session, while `am start` returned cleanly. Use monkey only when the activity name is unknown.
- Screenshots are not authoritative about which app is on screen: `dumpsys window | grep mCurrentFocus` (or `dumpsys activity activities | grep topResumedActivity`) reports PodsMate/an app even when the screenshot shows the lock screen or a black frame. Cross-check the PNG against `mCurrentFocus` before trusting a visual verdict; if they disagree, treat the screenshot as unverifiable and prefer the shell path. Black/uniform ~14 KB PNGs are lock-screen captures, not app content.

**Activity-log refactor pattern** — pinned latest-line card + newest-first RecyclerView + New-lines chip: `references/ui-activity-log.md`.

**README content vs commit messages (user preference):** the agent/AI-driven story may stay in README body content (intro, agent sections), but must not appear as a commit message or PR description — 'README: sell the AI-agent-drives-phone story' is not an acceptable commit message even when the README retains the agent angle. Commit messages describe what changed (docs, CI, UI refactor); marketing language lives in README content only.

### 2026-12-19 — Fold 8 / RAZR 2026: LAN-first re-probe rule

When `push_apk.py` reports `ERROR: connect/auth failed: timed out`, do NOT surface as a node-down report — tailnet-path timeouts on a phone that still answers on LAN are the common case (Fold 8 2026-12-19: Tailscale timeout at 06:54, RT01 auth + shell live on LAN .171 at 07:00). Re-probe with the `wifi_hosts` entry from `nodes.yaml` before declaring anything. The `push_apk.py` exit code is not a success marker: both success (EOF/Connection reset after `stored`) and failure (timeout) print `ERROR: ...` and exit 0.

### 2026-12-21 — Split APK session install via RemoteTail (Delta fix8/fix9)

For installing split APKs (base + config splits) over RemoteTail shell:

1. **Sign base + all splits with same keystore** in correct order: `jarsigner` → `zipalign -p 4` → `apksigner sign` (wrong order strips v2 signature)
2. **Stage all files to `/data/local/tmp/`** using `stage_install_apk.py --no-install`
3. **Create pm install session** → get session ID
4. **Write base + each split with exact byte sizes** using `cat <file> | pm install-write -S <exact_size> <sid> <split_name>`
   - Split names must match declared names: `base`, `split_arm64`, `split_en`, `split_es`, `split_xxhdpi`
   - Byte size must be exact (use `stat -c '%s' <file>` on host)
   - DO NOT use `pm install -r -d` on base-only → `INSTALL_FAILED_MISSING_SPLIT`
5. **Commit session** → `pm install-commit <sid>`
6. **Verify**: `pm path <pkg>`, `dumpsys package <pkg>`, `am start`, `sleep 8`, `pidof <pkg>`, `logcat -d -b crash -t 5`

**Delta-specific working values:**
- Base: 7,014,229 bytes
- Splits: arm64=807,589, en=49,492, es=20,820, xxhdpi=62,823
- Keystore: `dist/delta.keystore`, alias `delta`, pass `deltapass`
- Fold 8 wifi: `192.168.4.171:5555` (preferred over Tailscale)
- Successful sessions: `1125875001` (fix8), `1672469188` (fix9)

**Key rule:** Pair a freshly built base with the ORIGINAL signed splits (resources/native libs unchanged by smali edits); never rebuild/re-sign splits unless the base rebuild changes resources.

### 2026-12-21 — Android 10 (API 29) install workaround for sdcardfs permission errors

On Samsung devices running Android 10 (e.g., S10e SM-G970U, S9 SM-G960U), `pm install` from `/sdcard/Download/` or app-cache paths (`/storage/emulated/0/Android/data/<pkg>/cache/`) fails with:
```
System server has no access to read file context u:object_r:sdcardfs:s0
Error: Unable to open file
```

**Workaround:** Copy the APK to `/data/local/tmp/`, chmod 644, then install from there:
```bash
adb shell "cp /sdcard/Download/app.apk /data/local/tmp/app.apk && chmod 644 /data/local/tmp/app.apk && pm install -r /data/local/tmp/app.apk"
```

This also applies when installing via RemoteTail shell: stage to app-cache, `cp` to `/data/local/tmp/`, then `pm install -r`.

**Root cause:** Android 10's `sdcardfs` / `fuse` filesystem prevents `system_server` from reading files in app-specific directories or `/sdcard/Download` when installed via shell uid. `/data/local/tmp/` is world-readable and works.

**Note:** `adb install -r` works directly from host because adbd handles the transfer; the restriction only applies to `pm install` invoked from a shell on the device.

---

## Whoosy Air deployment via RT01 client

Whoosy Air (`com.whoosy.air`) is deployed through the client script at
`~/selfhost/git/remotail/scripts/install_and_launch.py` (in the `remotail`
repo — NOT under `~/.hermes/skills/remotetail-ops/scripts/`). It is invoked:

```bash
python3 ~/selfhost/git/remotail/scripts/install_and_launch.py <host> <port> <token>
```

Behavior: connects over RT01, authenticates with the token (flag JSON frame),
uninstalls `com.whoosy.air`, checks `/sdcard/Download/app-debug.apk` exists,
installs via `pm install -r`, launches `com.whoosy.air/.app.MainActivity`,
then verifies the process is alive and dumps recent logcat.

Prerequisites on the phone:
- The remotetail server app must be installed and listening (`ss -ltn :5555`).
- The APK must already be at `/sdcard/Download/app-debug.apk` on the device
  (push it via adb first if there is no RT01 server yet:
  `adb -s <serial> push <apk> /sdcard/Download/app-debug.apk`).
- The token is positional arg 3 — there is no `--token` flag.

If no remotetail server is reachable on any device, fall back to direct ADB:
```bash
adb -s <serial> push app/build/outputs/apk/debug/app-debug.apk /sdcard/Download/app-debug.apk
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> shell am start -n com.whoosy.air/.app.MainActivity
adb -s <serial> shell pm path com.whoosy.air
adb -s <serial> shell ps -A | grep whoosy
```

Do NOT reference `push_latest.py` — it does not exist in either repo.

---

When the user explicitly asks for adb (e.g. to pull a large binary off the phone) instead of RT01:

- RT01 gained a `pull` verb (raw binary frame channel) in the v0.40+ dev build; on builds without it, adb over WiFi is the clean remote file-pull path. `rt_pull.py` is the client; it is binary-clean end to end (no base64). For small files on older builds, chunked base64 through the shell channel works but is slow and lossy.
- adbd cannot be enabled from the RT01 shell (uid 2000): `setprop service.adb.tcp.port` fails (root-only), `ctl.restart adbd` fails, `settings put global adb_tcp_port` writes the setting but does not restart adbd. `adb connect` then stays `offline`.
- Enabling adb over WiFi is a user-side UI action: Developer options → Wireless debugging (the phone spawns adb on 5555). Ask the user to toggle it, or use USB for the pull.
- Detection is `ss -ltn` for the adbd listener, then `adb connect <ip>:5555`. Do not loop `adb connect` or hand-rolled probes once the UI path is pending.

Two copies of the helper scripts exist: `skill/scripts/` in the repo and `scripts/` in the installed skill directory (~/.hermes/skills/remotetail-ops/scripts/). The installed copies are what the agent invokes; repo copies are the source of truth. When changing a helper in the repo, mirror the change into the installed scripts (or re-run the install step) or the next session will keep using the stale one.

**Remote UI control (`ui_*` verbs)**

Optional, gated by two switches: the in-app UI-control toggle and the Android accessibility service (`Settings > Accessibility > RemoteTail UI control`). Either off → every `ui_*` call returns `ui control disabled` / `accessibility service not enabled`. Keep the kill switch in mind before debugging "the UI verbs don't work". Generation-scoped refs go stale after each `ui_tree`; re-fetch rather than cache. Full verb list and ref semantics: `references/protocol.md` and `references/ui-automation.md`.

## Background & lock-screen behavior

RemoteTail keeps working with the app backgrounded. Two separate questions:

1. **Shell channel** — always available backgrounded and with the screen off: `pm`, `am`, `input`, `wm`, `dumpsys` all run as uid 2000.
2. **UI channel** (`ui_*` verbs) — needs the screen ON and the keyguard CLEAR. `getRootInActiveWindow()` returns null on a locked/off screen; keep-awake's PARTIAL_WAKE_LOCK does not turn the screen on.

Before any `ui_*` call, run `python3 skill/scripts/rt_bgcheck.py <host> <port> --ensure` (or just call `rt_ui.dump_ui()`, which now does it internally). Exit codes: 0 ready; 2 = secure lock shown → stop and ask the user; 3 = did not wake; 4 = state unreadable.

If **no secure lock is set** (Swipe or None), the agent can unlock on its own: `input keyevent KEYCODE_WAKEUP` → `input keyevent 82` → `wm dismiss-keyguard`. Verified on Pixel 11 Pro (see references/ui-automation.md). If a PIN/pattern/password IS set, `wm dismiss-keyguard` is a no-op — no app can bypass it; stop and ask the user.

## Crash capture on RemoteTail-only devices (Fold 8)

When a device is only reachable via RemoteTail RT01 (no adb), crash capture requires a specific sequence:

1. **Clear logcat first** — RT01 `logcat -d` returns the full buffer including old crashes. Run `logcat -c` before the repro.
2. **Force-stop the app** — `am force-stop <pkg>` ensures a clean launch; `pidof <pkg>` returning the SAME PID after `pm install -r` means the process was NOT restarted.
3. **Launch and wait** — `am start -n <pkg>/<activity>` then `sleep 8-10` to let the crash occur.
4. **Read crash buffer specifically** — `logcat -d -b crash -t 20` for recent crash entries.
5. **Read all buffers with grep** — `logcat -b all -d | grep -i -E '<pkg>|AndroidRuntime|VerifyError'` to catch crashes not in the crash buffer.
6. **Write full logcat to file, then cat it** — `logcat -d 2>&1 > /data/local/tmp/crash.log && cat /data/local/tmp/crash.log` captures more than direct output (RT01 framing truncates large responses).
7. **Check tombstones** — `ls -la /data/tombstones/` then `cat /data/tombstones/tombstone_* 2>/dev/null | head -200` for native crash details.
8. **Use logcat -v threadtime** — `logcat -b main -d -v threadtime | grep -B 5 -A 80 'FATAL EXCEPTION'` includes thread IDs and timestamps.

**Pitfall:** RT01 `logcat -b all -d` responses are often truncated/echoed back through RemoteTail's own log lines, making crash extraction unreliable. The raw shell output mixes the command echo with actual logcat output.

**Pitfall:** Unrelated app crashes (e.g., `com.whoosy.air` Room database missing) pollute logcat. Always filter to the target package.

**Pitfall:** The crash buffer (`logcat -b crash`) may show only `--------- beginning of crash` with no frames, while the FATAL EXCEPTION line appears in the main buffer. Always check both.

**Pitfall (logcat self-amplification — FIXED 2026-12-21):** Every `logcat -d` command sent via RT01 was logged by `RemoteEventLog.post()` → `Log.i("RemoteTail", message)`. The next `logcat -d` captured that previous command echo (HTML-escaped `&lt;`/`&amp;lt;`), creating geometric growth: each query's output nested the previous query's command again (`&amp;amp;lt;`, `&amp;amp;amp;lt;`, etc.). A 50k-line dump produced a single massive line of nested escapes that overwhelmed the server's 4-client cap and 30s read timeout, triggering `ConnectionResetError` on the 5th+ connection and killing the server process.

**Fix applied (2026-12-21):** Removed `Log.i("RemoteTail", message)` from `RemoteEventLog.post()` in `app/src/main/java/com/remotetail/remoteserver/RemoteEventLog.java`. The in-memory ring buffer (500 events) and main-thread listeners remain; only the Android logcat write was removed.

**Do NOT run `logcat -d` via RT01 while diagnosing crashes.** Use `adb logcat` directly (bypasses RT01) or redirect to `/sdcard/*.txt` first, then `cat` the file.

For reliable large logcat dumps over RT01: redirect to file (`logcat ... > /sdcard/x.txt; wc -l /sdcard/x.txt`) then `cat` the file — avoids pipe/buffer limits and framing desync.

**Workaround for Fold 8:** Since `adb connect` fails (`No route to host`) and `rt_shell_once.py` times out, use hand-rolled RT01 Python scripts (MAGIC `b'RT01'`, `FLAG_JSON=1`, `FLAG_FIN=4`, `struct.pack('>II', flags, len(payload))`) for reliable shell access. The RT01 scripts in `~/selfhost/git/remotetail/fold8_*.py` work where standard tools don't.

**Key rule:** After installing a new APK via RemoteTail, you MUST `am force-stop` before `am start` to actually test the new code — `pm install -r` does not restart the process.

**RT01 framing guard:** When reading frames, skip payloads > 10 MB (bogus length from stream desync): `if length > 10000000: return flags, b''` — prevents `EOFError('EOF after 361/822083586 bytes')` from corrupt RT01 headers.

## Fleet push / merge workflow

Branch layout: this repo keeps a single `main` branch — `master` was fast-forwarded into `main` and deleted; do not recreate it. If a stale branch reappears, ff-merge it into `main`, then `git branch -D` it only after confirming `git log <branch>..main` is empty. If they diverge, stop and ask.

Tailnet phone IPs are NOT stable across sessions — the user's "try 100.x.y.172" guesses were not tailnet nodes (`tailscale whois` → `peer not found`, and probes hung). Check `tailscale status` for `offline, last seen …` first, and use the live address from `tailscale status` rather than a user-guessed one; if the user gives a new address, verify with `whois`/`nc` before rewriting `nodes.yaml`. Tailscale-down phones are reachable over ADB but RT01-over-tailnet will fail.

### Tailscale offline recovery (Fold 8 / any tailnet device)

When `tailscale status` shows a device as `offline, last seen <time>`:
1. **RT01 over Tailscale will not work** — the tunnel is down, so the `:5555` listener on the tailnet IP is unreachable.
2. **Check LAN reachability first** — if the device is on the same Wi-Fi, it may still answer on its LAN IP (`wifi_hosts` in `nodes.yaml`). Probe `nc -vz <lan-ip> 5555` + RT01 auth before declaring the node down.
3. **Recovery:** Wake the device, unlock it, and **open the Tailscale app** on the phone. This reliably revives the tunnel. The device will transition to `idle` or `active` in `tailscale status`, and RT01 over `100.x.y.z:5555` will work again.
4. **Do not loop RT01 auth against a dead tailnet IP** — it only burns time. If LAN also fails, the device is asleep/offline; wait or ask the user to wake it.

**Pitfall:** A device showing "offline, last seen 2h ago" in `tailscale status` describes the tailnet control plane only — the same phone can be fully reachable on LAN. Conversely, a node whose LAN auth times out (whitelist-prompt signature) may accept the tailnet path fine. Probe BOTH paths and pick the working one before giving up or rewriting `nodes.yaml`.

## Battery cost: keep-awake vs battery-optimization exemption

When recommending how to keep RT01 answering through doze, rank the options by cost instead of reaching for keep-awake as "strongest":

- PARTIAL_WAKE_LOCK (keep-awake ON) blocks deep doze AND blocks CPU deep-sleep states whenever it is held - the most expensive option, running day and night with or without clients.
- The battery-optimization exemption (DozeWatch banner to the system dialog, or `dumpsys deviceidle whitelist +<pkg>`) is the cheap option: it only removes the doze freeze. With no client connected the server thread parks in `accept()` - no CPU, no wakeups, no radio; idle cost single-digit mA, busy cost just the work asked of it. A user-granted exemption also survives reboot (the adb grant is runtime-only).
- Exempting the network dependency (`+com.tailscale.ipn`) is usually the bigger battery line item, not RemoteTail itself: the tunnel runs keepalive wakeups around the clock. Trim battery by revoking that first and accepting the tailnet path needs a manual Tailscale app open after long doze.
- DozeWatch detection (v0.38+) is ~zero cost by itself: two cheap calls at service start plus the existing 1 s UI tick; it adds no wakelocks, timers, or network activity.

Default recommendation order: exemption (cheap, durable) first, keep-awake only when instant reachability matters more than battery. Answer "any battery effect?" questions with this ranking, not with reassurance.

## Registering a new node

"reg client <name> <token> <host>" → append/update `references/nodes.yaml` (never commit it), re-run the install step, then verify with `id` over RT01 and record the outcome in the entry's `notes:`. There is no server-side registry beyond whitelist mode.

Unreachable-as-you-add-it is a normal state: a node can be ARP host-down / no TCP answer at add time and answer seconds-to-minutes later (asleep or waking). Registering with an unreachable host is fine: write the node with a placeholder label and a `notes:` line recording the add-time probe result, then re-probe once later, and UPDATE the entry (rename to the real device class from a successful `getprop ro.product.model`, refresh `notes:` with the model/result) before anyone relies on it. Do not trust a host name guess for a device you have never talked to: the entry name/model is an unverified assertion until a successful RT01 round-trip proves it.