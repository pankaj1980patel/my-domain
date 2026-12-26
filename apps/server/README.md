# my-domain · server (registry)

An authenticated **device registry** for the [my-domain](https://github.com/pankaj1980patel/my-domain)
messenger. Users log in, register their devices, and look up their **other** devices' endpoints
(IP + TCP/UDP ports) — so clients connect directly without relying on LAN discovery.

- `POST /auth/register` / `POST /auth/login` → JWT.
- A device `POST /devices/register`s its identity on login and on **network change** (no polling).
- Peers `GET /devices` to obtain the user's other devices.
- Messaging stays peer-to-peer and **end-to-end encrypted** — the server only stores endpoints, never
  message content or encryption keys.

Backed by **MongoDB**. Config comes from `.env` (never committed).

## Run

```bash
cp .env.example .env     # fill in MONGO_URI, MONGO_DB, JWT_SECRET
cargo run                # listens on http://127.0.0.1:8080 (PORT / BIND to override)
```

## API

| Method | Path | Auth | Body / Query |
|--------|------|------|--------------|
| POST | `/auth/register` | — | `{username,password,invite?}` → `{token,username}` (`invite` when `REGISTRATION=invite`; 403 when closed) |
| POST | `/auth/login` | — | `{username,password}` → `{token,username}` |
| POST | `/auth/verify` | — | `{username,password}` → 200/401 (confirm password for a settings change) |
| POST | `/auth/logout` | JWT | → 204; this session's token stops working (its relay socket is closed, its device leaves the registry) |
| POST | `/auth/logout_all` | JWT | → 204; every session of the account stops working |
| POST | `/auth/password` | JWT | `{password,new_password}` → `{token,username}`; signs out every session, the caller gets a new token; a wrong current password is 403 (401 = this session is signed out) |
| GET  | `/auth/sessions` | JWT | → `[{id,name,node_id,created,last_seen,current}]`, this session first (times in seconds since the epoch) |
| POST | `/auth/sessions/revoke` | JWT | `{id}` → `{signed_out_all}`; signs out that session (404 if the account has none such) |
| GET  | `/admin/limits` | `ADMIN_TOKEN` | limiter counts only (no addresses, names or ids); 404 when `ADMIN_TOKEN` is unset |
| POST | `/admin/invites` | `ADMIN_TOKEN` | `{uses?:1, days?:7}` → `{code}` (shown once; only a hash is stored) |
| POST | `/devices/register` | JWT | `{node_id,name,ip?,tcp_port,udp_port}` — upsert (also the network-change update) |
| GET  | `/devices` | JWT | `?exclude=<node_id>` → this user's devices |
| POST | `/devices/unregister` | JWT | `{node_id}` |
| GET  | `/turn/credentials` | JWT | `?node_id=` → `{iceServers:[{urls,username,credential}], ttl}` (Cloudflare TURN for the WebRTC fallback); 404 not set up, 503 over the monthly cap or usage unreadable, 429 too many from one device. Clients treat any non-200 as "no TURN" |
| GET  | `/health` | — | liveness + Mongo ping |

```bash
TOKEN=$(curl -s -X POST localhost:8080/auth/register -H 'content-type: application/json' \
  -d '{"username":"alice","password":"correct horse"}' | jq -r .token)
curl -X POST localhost:8080/devices/register -H "authorization: Bearer $TOKEN" \
  -H 'content-type: application/json' \
  -d '{"node_id":"abc","name":"laptop","ip":"192.168.0.10","tcp_port":51011,"udp_port":60539}'
curl localhost:8080/devices -H "authorization: Bearer $TOKEN"
```

## Config (`.env`)

| Var | Purpose |
|-----|---------|
| `MONGO_URI` | MongoDB connection string (Atlas SRV URI) |
| `MONGO_DB`  | Database name (default `device_registry`) |
| `JWT_SECRET`| HS256 signing secret (`openssl rand -base64 48`); under 32 bytes is warned about |
| `STRICT_SECRETS` | `1` refuses to start with a `JWT_SECRET` under 32 bytes (default off: warn only) |
| `REGISTRATION` | `open` (default), `invite` (sign-up needs a code from `/admin/invites`) or `closed`; an unknown value is `closed` |
| `ADMIN_TOKEN` | Turns on `/admin/*` (at least 32 bytes, `openssl rand -hex 32`); unset or shorter: off |
| `PORT`      | HTTP port (default 8080) |
| `BIND`      | Listen address (default `127.0.0.1`; Caddy fronts it in production) |
| `AUTH_PER_MIN_PER_CLIENT` | `/auth/login`, `/auth/verify`, `/auth/password` requests per minute per client address (default 20, burst 10) |
| `CF_TURN_KEY_ID`, `CF_TURN_API_TOKEN` | Cloudflare TURN key (both set = TURN on). Server only; never in a client |
| `CF_ACCOUNT_ID`, `CF_ANALYTICS_TOKEN` | Read month-to-date TURN egress (token: Account Analytics read). TURN stays **off** without them, unless `CF_TURN_MONTHLY_GB=0` (explicitly no cap) |
| `CF_TURN_MONTHLY_GB` | Monthly egress cap (default 800; the free tier is 1000); `0` runs without a cap |
| `CF_TURN_TTL_S` | Credential life in seconds (default 3600) |
| `CF_TURN_PER_DEVICE_PER_HOUR` | Credential requests per device per hour (default 30) |
| `CF_TURN_API_BASE`, `CF_GRAPHQL_URL` | Cloudflare endpoints (tests only) |

Setup guide and the full flow: `docs/SIGNALING.md`, section "TURN relay".

## Sessions

Tokens last 7 days and carry a session id and the account's token version. `/auth/logout` revokes
that session id; `/auth/logout_all` and a password change raise the version, which signs out every
session. Every authenticated request (HTTP, relay, pairing) checks both against the account record,
cached for 30 s (changes made through this server apply at once). Tokens issued before this change
have no session id and count as version 0: they keep working until the account's first
`logout_all`/password change, and `/auth/logout` with one signs out every session. An account keeps
at most 64 revoked session ids (each until its token expires); a logout past that signs out every
session instead.

The account record also lists its sessions (`sessions`: id, first and last seen, expiry, and the device
that registered with it) for `GET /auth/sessions`. A session is added the first time its token is used;
"last seen" is written at most every 10 minutes (and when a new device registers with it). At most 50
are listed, the least recently seen dropped first (that doesn't sign it out; `logout_all` still does);
expired ones are dropped as new ones come, and a logout or `logout_all` removes them.

## Limits

Over a rate limit the answer is `429` with `Retry-After` (seconds); an oversized body is `413`, an
oversized field `400` naming it. Short (per-minute) limits live in memory; every map drops idle entries
and holds at most 100k keys. What must outlive a restart is also written to MongoDB (`md_limits`,
expiring through a TTL index on `expires`) and read back at startup: pairing lockouts with their strike
count, the daily push count per account and the daily sign-up count per address. Those records hold the
address (or IPv6 /64) or account id they count, and nothing else, until they expire (a day at most; an
hour after a lockout). Defaults suit a handful of devices per account; raise them in `.env` (positive
numbers only, anything else keeps the default) and restart.

| Var | Default | What |
|-----|---------|------|
| `REGISTER_PER_MIN_PER_CLIENT` | 3 | Sign-up tries per address (IPv6 /64) a minute |
| `REGISTER_PER_MIN` | 30 | Sign-up tries a minute server-wide (bursts of half) |
| `REGISTER_PER_DAY_PER_CLIENT` | 5 | Accounts made per address a day (kept across restarts) |
| `MAX_DEVICES_PER_ACCOUNT` | 32 | Devices one account may register (a new one past it gets `409`) |
| `SIGNALS_PER_MIN` | 600 | `/signal` + `/signal/selfping` requests per account a minute (bursts of a fifth) |
| `PUSH_PER_MIN` | 60 | FCM pushes per account a minute (bursts of half) |
| `PUSH_PER_TARGET_PER_MIN` | 30 | FCM pushes to one device a minute (bursts of a third) |
| `PUSH_PER_DAY` | 5000 | FCM pushes per account a day |
| `PUSH_MAX_BYTES` | 3584 | Largest push payload (FCM's own cap is 4 KB) |
| `PUSH_DEDUPE_SECS` | 10 | The same push again within this is answered ok but not sent |
| `PAIR_FAILS_PER_CLIENT` | 10 | Wrong pairing claims per address (IPv6 /64) a minute before a lockout of 1 min, doubling per lockout up to 1 h |
| `PAIR_FAILS_GLOBAL` | 120 | Wrong codes a minute server-wide past which each address's allowance halves (soft; nobody is blocked by it) |
| `PAIR_CODE_LOCK_AFTER` | 1000 | Wrong codes tried while a pairing is live before its 6-digit code stops working (the QR still works) |
| `RELAY_BYTES_PER_SEC` | 4 MiB | Relay bandwidth per account (senders over it are slowed, not dropped) |
| `RELAY_BYTES_PER_DAY` | 20 GiB | Relay volume per account in 24 h; past it, slowed to 256 KiB/s (counted in memory) |

Also fixed: the relay queues at most 16 MiB per device, 32 MiB per account and 256 MiB in all, and
holds at most 128 sockets that haven't signed in (16 per address). Chosen pairing codes: 5 a minute per
account, 10 per address; past 120 a minute server-wide only an account's first is taken.

Signing out (`logout`, a revoked session, `logout_all`, a password change) removes the signed-out
devices, and their FCM tokens, from the registry; they are back when they sign in and register.

Fixed caps: request bodies 4 KiB on `/auth/*`, 8 KiB on `/pair/*`, 16 KiB on `/devices/*`, 32 KiB on
`/signal` (its `data` at most 16 KiB); device fields as in `devices.rs` (`MAX_*`). `JWT_SECRET` should be
at least 32 bytes (a shorter one is warned about at startup, refused with `STRICT_SECRETS=1`). See
`docs/SECURITY-REVIEW-2026-11.md` (M18, M20, M21, M22, L23, L24).

## Notes

- Collections are namespaced **`md_users`** / **`md_devices`** so this server never collides with other
  apps sharing the same database.
- Devices are **per-user**: you only ever see/update your own devices.
- No heartbeat TTL — entries persist until overwritten or unregistered (clients don't poll).
- Passwords are Argon2id-hashed; the **encryption key** for E2EE lives only on the clients and is never
  sent here. In production the client↔server hop should be HTTPS (the Atlas hop already is TLS).
