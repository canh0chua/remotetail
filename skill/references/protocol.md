# RT01 protocol reference

RemoteTail's wire protocol, RT01, is a minimal length-prefixed framing over TCP.

## Framing

| field | size | notes |
|---|---|---|
| magic | 4 B | `RT01` |
| flags | 4 B BE | bit0 = JSON, bit1 = binary, bit2 = FIN |
| length | 4 B BE | payload bytes, max 64 MiB |

A connection is authenticated by its first frame: `{"token":"<token>"}`. The server replies `{"status":"ok","message":"authenticated"}` or drops/errors. Read the header with a fixed 12-byte read, then exactly `length` payload bytes.

## Verbs

Send a JSON frame with `"type"`:

- `shell` — `{"type":"shell","command":"<cmd>"}` → binary output frames, then `{"status":"done","exit":"N"}`.
- `push` — `{"type":"push","path":""}` then **one** binary frame with the whole file.
- `pull` — `{"type":"pull","path":"<abs path>"}`. Server streams `cat <path>` as binary frames through the same binary shell channel, ending with a JSON `{"status":"done","exit":"N"}`. The client writes binary frames verbatim; do NOT base64 over shell (it HTML-escapes and desyncs on large files).
- `hello` — `{"type":"hello"}` → `{"status":"ok","message":"hello","capabilities":{"ui":<bool>,"keep_awake":<bool>}}` (plus optional `"addresses":{"tailscale":<ip-or-null>,"lan":[<ip>,...]}` and `"scope":<0|1|2>` on builds that include the roaming change: 0=tailscale, 1=all, 2=lan). `capabilities.ui` reflects the in-app UI-control toggle only; the accessibility service can still be off (see error strings in `ui-control.md`). The `addresses` block is what the agent uses to populate `wifi_hosts` in nodes.yaml; agents must tolerate its absence (older APKs) and fall back to `ip -4 -o addr show` over the shell channel. `scope` tells the agent whether LAN clients can even connect (0 = Tailscale-only, LAN probes will be refused).
- `keep_awake` — toggle wake lock.
- `ui_*` — accessibility node-tree verbs (`ui_capabilities`, `ui_tree`, `ui_click`, `ui_action`, `ui_set_text`, `ui_tap`, `ui_swipe`, `ui_global`, `ui_wait_idle`, `ui_launch`). See `ui-automation.md`.

## Whitelist mode

When whitelist mode is on, token auth is bypassed: every non-whitelisted peer gets an Approve/Deny notification. Approve persists the peer. No auto-approve except the optional auto-allow-Tailscale toggle (`100.64.0.0/10`). The agent can never self-approve; it must surface the prompt and wait.

## Error strings worth recognizing

- `{"status":"error","message":"authentication failed"}` — token mismatch.
- `{"status":"error","message":"ui control disabled"}` — in-app toggle off.
- `{"status":"error","message":"accessibility service not enabled"}` — Settings toggle off.
- `{"status":"error","message":"stale ref; re-fetch ui_tree"}` — generation-scoped ref expired.
- connection hang with no reply after auth → whitelist prompt pending.
