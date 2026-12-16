# Signaling & NAT traversal — status and setup

This documents the FCM signaling + NAT-traversal work and what still needs
external setup or device testing. The **Rust across all crates compiles**; the
items marked ⚠️ can't be exercised in a headless dev box.

## Server (`server/`)

Endpoints added:
- `POST /devices/register` — now also accepts `fcm_token`, `ipv6`, `supports_ipv6`,
  `platform` (non-clobbering `$set` upsert).
- `POST /devices/state` — partial live update (`ws_open`, `inbound_blocked`,
  `reflexive_ip`, `reflexive_udp_port`).
- `POST /devices/probe` — server dials back to the device's **observed source IP**
  (SSRF-safe) on its advertised tcp/ws ports; records `inbound_blocked`.
- `POST /signal` — relays a typed signal to one of the caller's **own** sibling
  devices via FCM (`from` and `to` both verified against the caller's `user_id`).
- `GET /devices` — `DeviceOut` now exposes `ws_open`, `inbound_blocked`,
  `supports_ipv6`, `ipv6`, `reflexive_ip`, `reflexive_udp_port`. **`fcm_token` is
  never returned** (server secret).

### Server env (FCM)
FCM is optional; if unset, `/signal` returns 503 and everything else works.
- `FCM_SA_JSON` — service-account JSON inline, **or**
- `GOOGLE_APPLICATION_CREDENTIALS` — path to the service-account JSON file
- `FCM_PROJECT_ID` — optional override (defaults to the SA's `project_id`)

Project: `my-domain-c0c36`, sender `744722246836`. ⚠️ **You must drop the
service-account JSON on the server** (kept out of git) — `server/src/fcm.rs`
exchanges it for an OAuth token (cached ~55 min) and calls FCM HTTP v1.

## TURN relay (Cloudflare) — the last resort of the WebRTC rung

When no direct path works, the WebRTC rung can use a relayed candidate from
Cloudflare's TURN service (anycast; screen, audio and data then flow through
Cloudflare). str0m has no TURN of its own, so `mdcore` carries a small client.
Direct paths (LAN QUIC, signaled QUIC, hole punch, WebRTC host/reflexive)
stay preferred: a relayed candidate has the lowest ICE priority.

### Flow
1. The ladder reaches the WebRTC rung (all direct rungs failed). Both
   sides do the same when they build an `Rtc` (`transport/rtc.rs::new_rtc`):
   the initiator for its SDP offer, the responder when the `SdpOffer` signal
   arrives.
2. `turn_credentials(ctx)`: `CoreConfig::turn_credentials` if set (tests),
   else `GET /turn/credentials?node_id=` on our server with the account token
   (`registry::turn_credentials_cached`: remembered a quarter of the
   credential's remaining life, at most 10 min; "none" for 5 min).
3. The server (`apps/server/src/turn.rs`) checks its per-device limit, the
   month-to-date budget, then returns Cloudflare's `iceServers` (minted with
   `POST https://rtc.live.cloudflare.com/v1/turn/keys/$KEY/credentials/generate-ice-servers`
   `{"ttl": 3600}`; one minted credential is shared for a quarter of its life).
4. `nat/turn.rs` allocates a relay on the **same UDP socket** the `Rtc` uses
   (Allocate, 401, then MESSAGE-INTEGRITY with `MD5(user:realm:pass)`), and
   the relayed address goes into the SDP as a `typ relay` candidate.
5. In the socket loop, datagrams from the TURN server are demuxed by source
   address: replies feed the client, Data indications become `Receive{source:
   peer, destination: relayed}` for str0m. str0m's `Transmit` whose source is
   the relayed address goes out as a Send indication. A CreatePermission is
   made for each peer IP the first time we send to it; the client refreshes
   the allocation at half its lifetime and permissions every 4 min, retries
   once on 438 Stale Nonce, and sends Refresh(0) when the link ends.
6. When the server has no TURN, is over budget, or errors: no relayed
   candidate; the ladder is exactly as before (the WebSocket relay rung is
   independent and still works).

With a relay, two devices behind symmetric NATs no longer skip WebRTC (one
relayed side is enough for ICE), so `nat_skip` then only skips the hole punch.

Relays are IPv4 UDP only (Cloudflare issues IPv4 relay addresses and ignores
TCP allocations). The `turns:`/TCP URLs in the answer are not used.

### Server env
| Var | Default | |
|---|---|---|
| `CF_TURN_KEY_ID`, `CF_TURN_API_TOKEN` | – | TURN key id and its API token (secret). Both = TURN on. Never in a client |
| `CF_ACCOUNT_ID`, `CF_ANALYTICS_TOKEN` | – | Read usage. Token needs **Account Analytics** read. Without them TURN is **off** (fail closed; `CF_TURN_MONTHLY_GB=0` explicitly runs uncapped) |
| `CF_TURN_MONTHLY_GB` | 800 | `0` = no cap (needs no analytics). Otherwise refuse new credentials at or over this many GB of egress this (UTC) month |
| `CF_TURN_TTL_S` | 3600 | Credential life |
| `CF_TURN_PER_DEVICE_PER_HOUR` | 30 | Requests per device (account + node id) per hour; over it: 429 |

Usage is read from the GraphQL Analytics API (dataset
`callsTurnUsageAdaptiveGroups`, field `sum { egressBytes }`) at most every 10
minutes. If it can't be read, the last figure is used for up to an hour, then
credentials are refused (503 `turn unavailable`). Only the figure and the
decision are logged, never tokens.

Cloudflare has no hard spending cap for TURN, and a credential past its TTL
disconnects the allocation ("billing stops and the connection is
disconnected after a short delay", Cloudflare TURN FAQ). So a relayed link
lasts at most the TTL; the ladder then falls back, and a new connect fetches
fresh credentials (or is refused once over budget).

### Setting it up on Cloudflare
1. Dashboard, **Realtime**, **TURN Server**, **Create** a TURN key. Copy the
   **Turn Token ID** (`CF_TURN_KEY_ID`) and the **API token**
   (`CF_TURN_API_TOKEN`; shown once).
2. **My Profile, API Tokens, Create Token**, custom, permission
   *Account, Account Analytics, Read* (`CF_ANALYTICS_TOKEN`). The account id
   is in the dashboard URL / account home (`CF_ACCOUNT_ID`).
3. **Notifications**: add a billing/usage alert as a backstop (the server cap
   is the real limit; the alert is the second line).
4. Put the five values in the server's `.env` (never in git or clients; also
   file them under `~/Documents/Work/secrets/<project>/`), restart the
   server. The log says `TURN on: ...` and `TURN usage X GB of 800 GB`.
5. Verify: `curl -H "authorization: Bearer $TOKEN" https://<server>/turn/credentials`
   returns `iceServers`. To see the relay used, force it: run two devices
   with `CoreConfig::turn_only` (relay only) or block UDP between them, and
   watch the TURN analytics (egress rises).

## Core (`mdcore`)

- `signal.rs` — `Signal` enum (`StartWs`/`WsReady`, `PunchOffer`/`Answer`/`Ready`/
  `Failed`, `RelayOffer`/`Answer`, `Bye`) + `Candidate`.
- `registry.rs` — `send_signal`, `update_device_state`, `probe_inbound`,
  `health_ok`; `registry_register` now sends `fcm_token`/`platform`/`supports_ipv6`.
- `engine.rs` — `firewall_check()`, `update_ws_open()`, `send_signal()`,
  `on_signal()` (responder side: `StartWs`→open+`WsReady`, `WsReady`→dial),
  `connect()` (ladder: direct WS → FCM start-WS).
- `nat/stun.rs` — minimal STUN binding client (reflexive address).
- `nat/stunmsg.rs`, `nat/turn.rs` — STUN codec and the TURN client (see "TURN relay").
- `nat/punch.rs` — UDP hole-punch primitive (simultaneous open).
- `platform.rs` — `Platform::fcm_token()` + `platform_kind()`.
- `wire/{frame,mux}.rs` — protocol-v2 binary frame (tested) + channel allocator.
- `services/{av,remotecontrol}.rs` — feature-gated (`av`, `remote-control`)
  `Service` seams.

## Adapters

- Desktop: commands `connect`, `firewall_check`, `update_ws_open`, `on_signal`;
  `platform_kind = "desktop"`. **FCM receive is wired natively** (`src/fcm.rs`,
  crate `fcm_receiver_rs`): registers as a web/Android client to obtain a real
  FCM token, holds a persistent MTalk connection, and feeds data messages into
  `Engine::on_signal`. Token reported via `Platform::fcm_token()` + refresh;
  registration persisted in `<config>/fcm_creds.json`. Needs `MYDOMAIN_FCM_APP_ID`
  + `MYDOMAIN_FCM_VAPID_KEY` (env or `<config>/fcm_config.json`); api_key/project
  default to the public web config. Disabled (logged) if those are unset.
- Android: JNI `nativeSetFcmToken`, `nativeOnSignal`, `nativeConnect`,
  `nativeFirewallCheck`, `nativePollEvents`, `nativeShare*`; settable FCM token;
  `platform_kind = "android"`.

## ⚠️ Pending external setup / device testing

1. **Firebase client side (FCM receive):**
   - Android: a `FirebaseMessagingService` (Kotlin) that obtains the token →
     `nativeSetFcmToken`, and on a data message → `nativeOnSignal(from, payload)`.
     Needs `google-services.json` in the android app.
   - Desktop: **done** — native `fcm_receiver_rs` path (see Adapters above). The
     remaining step is supplying `MYDOMAIN_FCM_APP_ID` + `MYDOMAIN_FCM_VAPID_KEY`
     (create a Web app + Web Push cert pair in the Firebase console) and a live
     cross-device test.
2. **coturn (STUN/TURN host):** deploy coturn with `use-auth-secret`; server mints
   ephemeral creds into `RelayOffer`. The TURN relay client + `connect()` rungs for
   hole-punch/relay are not yet wired into the live data path.
3. **NAT end-to-end:** STUN + punch primitives exist but the full
   gather→offer→punch→promote flow over the engine's UDP socket needs multi-network
   device testing.
4. **Protocol v2 cutover:** frame/mux exist; messaging/clipboard/etc. still use v1.
   Cut over alongside the streaming services (coordinated wire change).
5. **AV / remote control:** `Service` seams + capability traits exist; real media
   (codecs, capture/playback, input injection, screen capture) is platform work.
6. **`core/` submodule + smoke test** both apps (see repo root instructions).
