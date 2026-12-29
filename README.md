# Danmaku

English · [繁體中文](README.zh-TW.md)

Real-time *danmaku* (bullet comments) for live rooms: messages typed by viewers fly across everyone's
screen in real time. A Go backend built to scale horizontally, a React web client and a native Android
client (Kotlin, Jetpack Compose).

**Live demo**: <https://jay41chen.github.io/danmaku/> (the backend is on a free tier that sleeps when idle, so the first visit can take 30–60 s to wake it).

**Android APK**: [latest release](https://github.com/jay41chen/danmaku/releases/latest) on GitHub Releases (Android 8.0+).

![Android (left) and web (right) in the same room: a message sent from each side appears in both lists and flies across both danmaku bands](docs/media/demo.gif)

**Shadow ban**: a banned user's messages are hidden from everyone else, but they still see their own, even after leaving and re-entering the room ([ADR 0039](docs/design/0039-history-get-optional-auth.md)).

![Android (left) is banned in the room and web (right) is another user: the Android message flies only on Android, is still there after re-entering the room, and never appears on the web side](docs/media/shadow-ban.gif)

I built this to learn backend engineering after years of mobile development (Kotlin / Flutter). The focus
is on the parts tutorials skip: what breaks when there is more than one server, when Redis stalls, when a
client is slow, or when old and new code run at the same time. The non-trivial decisions are written up in
[`docs/design/`](docs/design/README.md).

## Features

- **Rooms** with owners, addressed by an unguessable public id; soft delete; per-user room quota
- **Real-time broadcast** over WebSocket across multiple servers (Redis Pub/Sub, one channel per room)
- **Accounts**: register / login, JWT access tokens, rotating refresh tokens with theft detection
- Anonymous viewers can watch; logging in over the open WebSocket upgrades the connection
- **Recovery**: clients catch up on the latest messages after reconnecting; a server that stops receiving from Redis detects it and recovers by itself
- **Viewer count** per room across servers: several tabs count as one person; viewers on a dead server
  expire on their own. The home page lists the most-watched rooms first
- **Abuse protection**: rate limits per user, per IP and per username (login); timing-safe login against
  account enumeration; Unicode-aware input validation
- **Operability**: structured JSON logs with request IDs (also across WebSocket), Prometheus metrics
  and alerts, panic recovery, graceful shutdown, migrations applied on startup
- **Web client**: room list with the most-watched rooms, live messages with a flying danmaku layer,
  moderation for owners and moderators (ban, appoint moderators), a wake-up screen while the free host starts
- **Android client**: guest browsing, login with automatic token refresh, several signed-in accounts with switching, room list and room creation, a room
  page with history (scroll up for older messages), sending and live messages; the connection is open only in the foreground, reconnects
  with backoff and catches up on missed messages

## Design highlights

A few examples per area. All of them, with the problem and the decision, are in the
[design summary](docs/design/summary.md); each links to a full write-up.

### Live delivery and Redis

- A Redis connection can look fine and deliver nothing; the server notices and reconnects by itself in about 40 s ([0011](docs/design/0011-message-delivery-recovery.md))
- One phone on a slow network used to hold up everyone's messages for up to 10 s; now only that phone is disconnected ([0003](docs/design/0003-slow-client-outbox.md))
- When a server dies, its viewers are on another one within a second and get the messages they missed ([0019](docs/design/0019-server-kill-fast-connect-failover.md))

### Login, moderation and rate limits

- After a refresh token was stolen, "log out everywhere" had a gap the thief could keep using ([0004](docs/design/0004-refresh-token-revocation.md))
- A login limit can be used to lock someone else out, so once it is used up a captcha buys one more try ([0049](docs/design/0049-captcha-buys-one-login-attempt.md))
- One IP can't take all the connections of a server ([0044](docs/design/0044-per-ip-limits-in-server-memory.md))

### Database and API

- A message that is sent again is still stored only once ([0037](docs/design/0037-post-idempotency-key-and-android-outbox.md))
- Message history is paged by id ([0041](docs/design/0041-history-id-cursor.md))
- Indexes are added without blocking writes ([0040](docs/design/0040-concurrent-index-migrations.md))

### Architecture, testing and operations

- When a background job panics: which ones can be restarted, and which ones should take the whole server down ([0023](docs/design/0023-goroutine-panic-policy.md))
- The free host doesn't let anyone read the metrics, so the server pushes them out; in a local test the alert fired 48 s after Redis broke ([0047](docs/design/0047-push-metrics-and-ratio-alerts.md))
- CI runs the tests against real Postgres and Redis ([0016](docs/design/0016-minimal-ci.md))

### Android

- Several requests hit an expired token at once, and it is refreshed only once ([0025](docs/design/0025-android-auth-refresh-and-session-navigation.md))
- After switching accounts, a request from A never uses B's token ([0033](docs/design/0033-android-multi-account.md))
- The message list stays correct when events arrive out of order or the connection drops ([0032](docs/design/0032-android-room-message-catch-up.md))

## Architecture

```mermaid
flowchart LR
    sender["Web / Android"] -- "POST /rooms/{id}/messages" --> A["Server A"]
    A -- INSERT --> pg[("PostgreSQL")]
    A -- "PUBLISH room:{id}" --> ps[["Redis Pub/Sub<br/>one channel per room"]]
    ps -- "only servers with viewers<br/>in that room subscribe" --> B["Server B"]
    B -- "WebSocket<br/>join room · receive messages" --> viewer["Web / Android"]
```

- A load balancer sits in front: Nginx (`least_conn`) locally, the host's in production. The servers keep no
  state that can't be rebuilt (tokens are checked with a shared secret, refresh tokens live in PostgreSQL,
  per-action rate-limit counters and fan-out in Redis), so **no sticky sessions** are needed. The general per-IP
  request and connection limits are counted in each server's memory ([0044](docs/design/0044-per-ip-limits-in-server-memory.md)).
- Messages are written through HTTP; the WebSocket is used only for receiving, joining rooms and auth.
- Verified with two local servers behind Nginx and with 2 replicas on Railway. Production now runs one
  instance on Render's free tier.

Each server subscribes only to rooms that have viewers on it: `SUBSCRIBE` when the first viewer joins, and
`UNSUBSCRIBE` only **30 seconds** after the last one leaves (if someone comes back in that window, no new
subscribe is needed, so a quiet room flickering between 0 and 1 viewers doesn't keep sending commands). So
when debugging with `redis-cli PUBSUB CHANNELS 'room:*'`, a channel stays for about 30 seconds after its
room empties; that is not a subscription leak.

### Inside the server

How a request flows (arrows are **calls**):

```mermaid
flowchart TD
    req(["HTTP request / WebSocket frame"]) --> handler
    handler["<b>handler</b><br/>decode · client IP · status code · WebSocket connections"]
    handler -- "calls roleUseCase, authUseCase, …<br/><i>interfaces declared in handler</i>" --> usecase
    usecase["<b>usecase</b><br/>rules: 400 before 429 · rate-limit rules · timing protection"]
    usecase -- "calls roomStore, authLimiter, …<br/><i>interfaces declared in usecase</i>" --> stores
    usecase -- "calls roomNotifier, messageNotifier<br/><i>interfaces declared in usecase</i>" --> notifier
    usecase -- "calls leakedPasswordChecker, captchaVerifier<br/><i>interfaces declared in usecase</i>" --> external
    stores["<b>pgstore / redisstore</b><br/>SQL · Redis"]
    external["<b>hibp / turnstile</b><br/>leaked passwords · captcha (outside services)"]
    notifier["<b>handler.RoomNotifier</b><br/>WebSocket message format · PUBLISH"]
```

The same packages mapped onto Clean Architecture's rings. Here arrows mean **"knows about"**: which
side has to know the other's contract. They all point inward. That is why the storage, below the use
cases in the first diagram, sits *outside* them here: the use case defines what it needs, and storage
plugs into it. In Go only `usecase → model` is an actual import; the other arrows are satisfied through
interfaces (last bullet below).

```mermaid
flowchart LR
    subgraph FD["Frameworks & drivers (I/O)"]
        libs["net/http · gorilla/websocket · pgx · go-redis"]
        subgraph IA["Interface adapters"]
            handler["<b>handler + ws</b><br/>HTTP / WebSocket in"]
            notifier["<b>handler.RoomNotifier</b><br/>broadcast out"]
            stores["<b>pgstore / redisstore</b><br/>storage out"]
            external["<b>hibp / turnstile</b><br/>outside services out"]
            subgraph UC["Use cases"]
                usecase["<b>usecase</b>"]
                subgraph EN["Entities"]
                    model["<b>model</b>"]
                end
            end
        end
    end
    handler -- calls --> usecase
    notifier -. "implements a port of" .-> usecase
    stores -. "implements ports of" .-> usecase
    external -. "implements ports of" .-> usecase
    usecase -- uses --> model
```

- **Entities: `model`.** Data types, domain errors (`ErrRoomNotFound`, …) and small rules
  (`ValidPublicID`). Imports only the standard library.
- **Use cases: `usecase`.** Business rules, one struct per domain (rooms, roles, messages, auth), with
  no HTTP, SQL or WebSocket format. Each use case declares its **ports**, the interfaces for what it
  needs from outside (`roomStore`, `authLimiter`, `roomNotifier`, …). It also uses pure helper packages
  with no I/O: `auth` (bcrypt, JWT), `textrule`, `ratelimit`. See [ADR 0013](docs/design/0013-use-case-layer.md).
- **Interface adapters.** *In*: `handler` (with its HTTP helpers `httpx` and `middleware`) turns HTTP / WebSocket into use case calls and results into
  responses; it also owns WebSocket connection state (the Hub in `ws`, per-room subscriptions), which is
  transport work, not business rules. *Out*: `pgstore`, `redisstore`, `handler.RoomNotifier`, `hibp`
  (Have I Been Pwned) and `turnstile` (Cloudflare's captcha check) implement the use cases' ports. Transport-side needs of the handler itself (`wsPubSub`, `healthChecker`, …) are
  small interfaces that the stores satisfy directly.
- **Frameworks & drivers.** Only the adapters touch the I/O libraries (net/http, gorilla/websocket,
  pgx, go-redis). Metrics are the exception: `internal/prometheus` is a process-global facade that any
  layer may call.
- **`cmd/server`** (`main.go`) sits outside the rings: the composition root, the only code that sees
  every concrete type and the only place that knows the backends are Postgres and Redis.
- In most languages an adapter has to import the use case to implement its port. Go interfaces are
  satisfied implicitly, so neither `handler` nor the stores import `usecase` (outside tests). See
  [ADR 0009](docs/design/0009-consumer-side-interfaces.md).
- Other packages: `config`, `logging`, `randx`, `supervise` (a panicking background worker is restarted or ends the process).

### Web client

- The logic lives in plain TypeScript modules with no React: a session state machine
  (`auth/session.ts`: login, refresh, logout), the WebSocket connection (`realtime/connection.ts`: keeps the
  socket's identity and room in line with the session, retries a `join` that gets no answer, fetches history
  after `join_ok` / `resync` with retries) and small stores for messages, room status and the viewer's role.
  Which lane a danmaku flies in is a pure function (`realtime/danmaku.ts`).
- Components read the stores through `useSyncExternalStore` and call the modules; they keep no connection
  state of their own.
- `api/client.ts` wraps `fetch`: adds the access token, refreshes and retries once on `401`, and gives each
  attempt a 10 s timeout.
- Tabs share one stored session: logging out or switching accounts in one tab carries over to the others.
- When login answers `captcha_required`, the form runs Turnstile and resends the login once with the token.

### Android client

Arrows mean "depends on"; Hilt wires `:data`'s implementations into `:domain`'s interfaces.

```mermaid
flowchart LR
    subgraph app[":app (start-up + wiring)"]
        boot["DanmakuApp · MainActivity<br/>Hilt modules"]
    end
    subgraph uimod[":ui"]
        ui["Compose screens<br/>Navigation 3 + nav reducer"]
        vm["ViewModels<br/>UI state as StateFlow"]
    end
    subgraph domain[":domain (plain Kotlin)"]
        uc["use cases"]
        port["repository interfaces · models"]
    end
    subgraph data[":data"]
        repo["repositories"]
        net["Retrofit + OkHttp<br/>ApiResult adapter · token refresh"]
        rt["RealtimeManager<br/>one shared WebSocket"]
        ds["DataStore<br/>tokens"]
    end
    boot --> ui
    boot --> data
    ui --> vm --> uc --> port
    repo -. implements .-> port
    repo --> net
    repo --> rt
    repo --> ds
```

- **`:ui`** holds every screen and ViewModel and depends only on `:domain`, so the compiler stops the UI from
  reaching `:data`. **`:app`** only starts the app and wires it: it also depends on `:data` because Hilt has to
  see the implementations.
- **`:lint`** holds the project's own Android Lint rules (a use case has a single public `execute` and is never
  `run`, a ViewModel is entered only through `onIntent`, `@Serializable` classes in `:data` stay
  `internal`/`private`); `./gradlew lint` runs them, and so do the pre-push hook and CI.
- **`:domain`** has the models, repository interfaces and one use case per action, with no Android
  dependency. ViewModels only call use cases. A repository never injects another one: when a feature needs
  two (the room's messages need the viewer's id), a use case combines them and passes values down.
- **`:data`** turns every API outcome into an `ApiResult` inside Retrofit ([0026](docs/design/0026-android-apiresult-call-adapter.md))
  and refreshes tokens in OkHttp interceptors ([0025](docs/design/0025-android-auth-refresh-and-session-navigation.md)).
- **State flows from the stored session.** The current user, navigation and the realtime connection all
  follow it ([0027](docs/design/0027-android-navigation3-and-nav-reducer.md),
  [0028](docs/design/0028-android-realtime-manager.md), [0029](docs/design/0029-android-guest-mode-and-current-user.md)).
  The socket is open only while a screen collects it and the app is in the foreground ([0031](docs/design/0031-android-realtime-connection-lifetime.md)).
- **The room's message list** comes from a pure reducer over events (history, own sends, realtime messages,
  `user_hidden`), so the order they arrive in doesn't matter ([0030](docs/design/0030-android-room-message-pipeline.md),
  [0032](docs/design/0032-android-room-message-catch-up.md)).
- **Sending a message** goes through an outbox in `:data`: `MessageOutbox` accepts it and keeps its state, and
  `MessageDeliverer` posts it with its `Idempotency-Key` ([0037](docs/design/0037-post-idempotency-key-and-android-outbox.md)).
- **The login captcha** is a page bundled in the app and run in a WebView, so it doesn't depend on the website being up
  ([0049](docs/design/0049-captcha-buys-one-login-attempt.md)).

## How it was built

I built this to learn backend engineering and to practice writing core logic by hand. The architecture and design
decisions are mine. AI (Claude Code) did the rest, such as tests, moving code around, the web client and CI/CD.

**TL;DR: the hand-written parts I'd most like you to read**

- [`room_subscriptions_worker.go`](server/internal/redisstore/room_subscriptions_worker.go): the reconciliation loop for room subscriptions: a stuck Redis can't freeze the server
- [`client.go`](server/internal/ws/client.go): an outbox per connection, so a slow client can't hold up the others
- [`token_bucket.go`](server/internal/ratelimit/token_bucket.go): rate limit per IP (token bucket)
- [`idempotency.go`](server/internal/pgstore/idempotency.go): the transaction that stores a resent message only once
- [`finish_in_background.go`](server/internal/redisstore/finish_in_background.go): lets a slow Redis command finish in the background
- [`TokenSessionManager.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/interceptor/TokenSessionManager.kt): refreshes an expired token once for many requests
- [`realtime/`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/realtime/): the WebSocket as a Flow, and back into the room after a reconnect
- [`MessageOutbox.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/repository/MessageOutbox.kt): sending messages and resending failed ones

<details>
<summary>Other parts whose core I wrote by hand</summary>

**Server (Go)**

- [`pubsub_watchdog.go`](server/internal/redisstore/pubsub_watchdog.go): notices a Redis connection that delivers nothing and rebuilds it
- [`CloseAll`](server/internal/ws/hub.go): tells every WebSocket about a shutdown and waits for them
- [`token.go`](server/internal/auth/token.go): issuing and checking JWTs
- [`ws_presence.go`](server/internal/handler/ws_presence.go): viewer count across servers
- [`hibp/`](server/internal/hibp/): leaked-password check
- [`requireCaptcha`](server/internal/usecase/auth.go): the captcha step once the login limit is used up
- [`metrics_hook.go`](server/internal/redisstore/metrics_hook.go): time and errors of every Redis command
- [`auth.go`](server/internal/middleware/auth.go): middleware for required and optional login
- [`supervise.go`](server/internal/supervise/supervise.go), [`recovery.go`](server/internal/middleware/recovery.go): what happens after a panic
- [`metrics.go`](server/internal/middleware/metrics.go): HTTP metrics with a bounded set of labels
- [`room.go`](server/internal/pgstore/room.go), [`page_token.go`](server/internal/handler/page_token.go): creating rooms and paging through the room list
- [`text_validation.go`](server/internal/textrule/text_validation.go): input validation that understands Unicode
- [`WriteError`](server/internal/httpx/httpx.go): one format for HTTP errors
- [`room_role.go`](server/internal/model/room_role.go), [`room_role.go`](server/internal/usecase/room_role.go): who may ban whom, and reading roles
- [`cleanup.go`](server/internal/usecase/cleanup.go): deleting expired rows on a schedule

**Android (Kotlin)**

- [`MessageListReducer.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/repository/MessageListReducer.kt): the message list reducer
- [`RoomReducer.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/room/RoomReducer.kt): state of the room screen (MVI)
- [`NavReducer.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/navigation/NavReducer.kt): navigation rules
- [`AccountList.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/local/AccountList.kt): switching accounts
- [`ApiResultCall.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/adapter/ApiResultCall.kt): turns every API outcome into an `ApiResult`
- [`danmakuX`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/room/DanmakuLanes.kt): the flying danmaku
- [`MessageListScroll.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/room/MessageListScroll.kt): auto-scroll and loading older messages
- [`LoginViewModel.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/login/LoginViewModel.kt), [`CaptchaWebView.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/login/captcha/CaptchaWebView.kt): the captcha in the app
- [`CreateRoomViewModel.kt`](android/ui/src/main/java/io/github/jay41chen/danmaku/ui/createroom/CreateRoomViewModel.kt), [`RoomListPagingDataSource.kt`](android/data/src/main/java/io/github/jay41chen/danmaku/data/remote/RoomListPagingDataSource.kt): creating a room and the room list

</details>

I wrote the core logic of the parts listed here; AI did the scaffolding and tests around them and some later changes.

How changes are made:

- Every change goes through design → implementation → independent review. Fixes are checked with
  **mutation testing**: deliberately break the code and confirm some test fails.
- Integration tests run against real PostgreSQL and Redis, with `-race`, locally before each push and in
  GitHub Actions on a fresh database without the test cache, where a missing test variable fails instead
  of skipping.
- Failure modes were reproduced locally before being fixed: pausing Redis (`CLIENT PAUSE`), dropping
  packets or delaying replies through a proxy, killing the Pub/Sub connection, and clients that never read.
- The Android client's logic is covered by JVM unit tests (fakes, `kotlinx-coroutines-test`, MockWebServer);
  each feature is also checked end to end on an emulator against a running server.

## Tech stack

- **Backend**: Go (`net/http`, gorilla/websocket, pgx, go-redis), golang-migrate, JWT (HS256), bcrypt
- **Frontend**: React + TypeScript + Vite
- **Android**: Kotlin, Coroutines + Flow, Jetpack Compose, Hilt, Retrofit + OkHttp, kotlinx.serialization, DataStore, Navigation 3, Paging 3
- **Data**: PostgreSQL 17, Redis 7 (Pub/Sub, rate limiting)
- **Infra**: Docker Compose, Nginx; Render free tier (backend) + Neon (PostgreSQL) + GitHub Pages (web); GitHub Actions (server and Android CI, web deploy, signed APKs)
- **Observability**: slog JSON logs; Prometheus + Grafana, Promtail + Loki (local); OpenTelemetry (OTLP) push to
  Grafana Cloud (production)

## Status and roadmap

Started 2026-10-08.

- **Server**: the first round of milestones (M1–M10) was finished on 2026-11-24, and it has run on Render's free
  tier since 2026-12-01. The second round (data and API, security, and reliability) was finished on 2026-12-29:
  - Done: index migrations that don't block writes, message history paged by id, a client IP that can't be forged,
    per-IP request and connection limits, metrics and alerts for Redis and the background workers,
    account security (logout across tabs, leaked-password check, a captcha instead of a lockout),
    `499` for requests the client gave up on, waiting for dependencies at startup, a clean shutdown.
- **Web**: built alongside the server milestones. Backlog: remove a banned user's messages when the
  `user_hidden` frame was missed (the Android rule), and a test runner.
- **Android**: the features above are done, and signed APKs are on GitHub Releases. Backlog: an outbox that survives
  a restart, and sending several messages at the same time.

Dates and details are in [ROADMAP.md](ROADMAP.md#現況) (in Chinese).

## Getting started

Prerequisites: Go 1.27+, Node.js 18+, Docker.

### Multi-instance (Docker Compose)

```bash
docker compose up --build
```

This starts PostgreSQL, Redis, two Go servers, Nginx, Loki + Promtail + Grafana and Prometheus.

| Service | URL |
|---|---|
| Nginx (entry point) | `http://localhost:5390` |
| Server-1 / Server-2 (direct) | `http://localhost:5388` / `http://localhost:5389` |
| Grafana | `http://localhost:5392` (admin / admin) |
| Prometheus | `http://localhost:5393` |

```bash
cd client
VITE_WS_URL=ws://localhost:5390/ws VITE_API_URL=http://localhost:5390 npm run dev
```

### Single server

```bash
docker run -d --name danmaku-db -p 127.0.0.1:3192:5432 -e POSTGRES_USER=danmaku -e POSTGRES_PASSWORD=danmaku -e POSTGRES_DB=danmaku -v danmaku_pgdata:/var/lib/postgresql/data postgres:17
docker run -d --name danmaku-redis -p 127.0.0.1:2907:6379 --tmpfs /data redis:7 --save ""

cd server && JWT_SECRET="$(openssl rand -base64 48)" go run ./cmd/server   # migrations run on startup
cd client && npm install && npm run dev                                    # http://localhost:5173/danmaku/
```

`JWT_SECRET` is required (at least 32 bytes). See [Environment Variables](README.zh-TW.md#environment-variables).

### Git hooks

Run once per clone. Pre-commit checks `gofmt`, `go vet`, the server's import rules (`brew install golangci-lint`, rules in `server/.golangci.yml`) and the client lint; pre-push runs the server tests, the
client build and the Android lint, each only if its folder (`server/`, `client/`, `android/`) changed. Tests use a separate database and a gitignored
`server/.env.test` (copied from `.env.test.example`), so set those up too:

```bash
git config core.hooksPath .githooks
docker exec danmaku-db createdb -U danmaku danmaku_test
cp server/.env.test.example server/.env.test
```

Run tests with `server/test.sh`: it loads `.env.test` and runs `go test -race -p 1` (default `./...`; any arguments
pass through, e.g. `server/test.sh ./internal/pgstore -run X -count=1`). Plain `go test` without these variables
skips the integration tests.

### Load test tool

`server/cmd/loadtest` checks locally whether writes are the first bottleneck. The baseline (writes are not; see
[ADR 0014](docs/design/0014-load-baseline-keep-sync-writes.md)) is from one Mac and is for comparisons, not capacity.
On this Mac 250 k frames/s was fine; at 500 k every connection on the machine stalled. It only accepts localhost, the `danmaku_test` database and Redis db 15,
sends at a fixed rate with latency timed from the scheduled send, and marks a step invalid when the machine is busy.
Usage is in the [Chinese README](README.zh-TW.md).

## API overview

| Method | Path | Auth | |
|---|---|---|---|
| `POST` | `/register`, `/login` | | `/login` returns an access token + a refresh token |
| `POST` | `/refresh`, `/logout` | | rotate / revoke a refresh token |
| `GET` | `/me` | ✓ | current user |
| `POST` | `/rooms` | ✓ | create a room |
| `GET` | `/rooms/{public_id}` | | room info |
| `GET` | `/rooms` | | list rooms, newest first (cursor pagination: `limit`, `page_token`); `?sort=viewers` returns the most-watched rooms with `viewer_count`, no pagination (`page_token` → `400`), `503` if the ranking can't be read |
| `GET` | `/me/rooms` | ✓ | list my rooms (same pagination) |
| `GET` | `/rooms/{public_id}/me` | ✓ | my role in this room |
| `GET` | `/rooms/{public_id}/roles` | ✓ | moderators and bans, for the owner and moderators (same pagination) |
| `PUT`, `DELETE` | `/rooms/{public_id}/roles/{user_id}` | ✓ | make a moderator or ban (`{"role": ...}`); remove |
| `GET` | `/rooms/{public_id}/messages` | | latest messages |
| `POST` | `/rooms/{public_id}/messages` | ✓ | post a message (rate limited; optional `Idempotency-Key` makes retries safe) |
| `GET` | `/ws` | | WebSocket: `join` / `leave` / `auth` / `ping` frames; receives `message` |
| `GET` | `/healthcheck` | | health |
| `GET` | `/metrics` (on `METRICS_PORT` only) | | Prometheus; not served on the public API port |

HTTP errors return `{"error": {"code": "...", "message": "..."}}` with `Cache-Control: no-store`. The exception is
the mux's built-in plain-text `404` and `405` for an unknown path or wrong method.

Full reference (status codes, WebSocket protocol and error codes, migrations, deployment, environment
variables) is in the [Chinese README](README.zh-TW.md#api).
