# Design Decisions

Short decision records (ADR style): the problem, what was decided, what else was considered, and the
trade-offs that were accepted. Most of them started as a bug found by a review, a failing test, or a
fault-injection experiment.

| # | Decision | Topics |
|---|---|---|
| [0001](0001-per-room-pubsub.md) | Per-room Pub/Sub with lazy subscribe and debounce | horizontal scaling, fan-out, timer races, join/subscribe ordering |
| [0002](0002-reconciliation-loop.md) | Reconciliation loop: a stuck Redis must not freeze the server | no I/O under locks, desired vs actual, state machines, blast radius |
| [0003](0003-slow-client-outbox.md) | Slow clients must not stall broadcast: per-connection outbox | backpressure, slow-consumer isolation, goroutine ownership |
| [0004](0004-refresh-token-revocation.md) | "Revoke all sessions" must take effect immediately | refresh-token rotation, TOCTOU, row locks, `now()` vs `clock_timestamp()` |
| [0005](0005-expand-contract-migration.md) | Zero-downtime schema change: expand / contract | rolling deploys, migrations, composite indexes |
| [0006](0006-input-validation.md) | Text input validation: reject, don't rewrite | Unicode, PRECIS (RFC 8264), layered defense |
| [0007](0007-metrics-cardinality.md) | Metric labels must not be chosen by the client | Prometheus cardinality, middleware ordering, wiring tests |
| [0008](0008-cursor-pagination.md) | Room list: cursor pagination with an opaque, strictly parsed token | keyset pagination, tiebreakers, partial indexes, parse don't validate |
| [0009](0009-consumer-side-interfaces.md) | Consumer-side interfaces, domain errors in `model`, one package per backend | interface segregation, dependency direction, composition root, compile-time checks |
| [0010](0010-room-presence.md) | Cross-server viewer count: one writer reconciling connections into Redis | presence, TTL vs explicit cleanup, desired vs actual, failure semantics |
| [0011](0011-message-delivery-recovery.md) | Message delivery recovery: catch up on reconnect, detect a deaf Pub/Sub connection | half-open connections, watchdogs, shared-cache TTL, cache stampede, retry storms |
| [0012](0012-room-moderation.md) | Room moderation: structured errors, hierarchical roles, read-time shadow bans | error contracts, information leaks through codes, one-to-many schema, fail-closed authorization, check ordering |
| [0013](0013-use-case-layer.md) | A use case layer between handlers and stores | clean architecture, what stays in the transport layer, ordering vs pairing rules, characterization tests, when to extract |
| [0014](0014-load-baseline-keep-sync-writes.md) | Load baseline: keep synchronous writes, the cost is fan-out | measure before building, coordinated omission, fan-out cost, shared kernel buffers, test-rig limits |
| [0015](0015-popular-rooms-ranking.md) | Popular rooms: a ranking that borrows presence as its heartbeat | derived data, one source of truth for liveness, lazy cleanup, consistency without atomicity, why not paginate a moving ranking |
| [0016](0016-minimal-ci.md) | Minimal CI where missing test variables fail instead of skipping, and a runtime image without the toolchain | skip vs fail, test caching, test-order dependencies, fresh environments, multi-stage builds, distroless, static linking, build context |
| [0017](0017-stuck-clients-fault-env.md) | Clients that stop reading: a separate fault environment, and which mechanism evicts them | slow consumers, pong timeout vs outbox, kernel TCP memory, test-rig artifacts, blocked syscalls and threads, isolated experiment environments |
| [0018](0018-redis-restart-best-effort-resync.md) | Redis restarts: best-effort delivery, and a resync when go-redis reconnects by itself | silent loss, delivery guarantees follow product semantics, end-to-end argument, sequence gaps vs cursors, commit order vs id order, thundering herd and jitter, request coalescing |
| [0019](0019-server-kill-fast-connect-failover.md) | Killing a server: nginx has to give up on connects quickly, and clients retry history fetches | connect hang vs refusal, timeouts shorter than the caller's, passive health checks, safe retries before a request is sent, idempotent reads, defense in depth |
| [0020](0020-redis-blackhole-gray-failure.md) | One server loses Redis silently: a gray failure that health checks can't see | gray failure, blackhole vs refusal, fail open needs a timeout, connection-pool fail-fast, fan-out through a shared broker, watchdog blind spots, deferred `resync` as a dirty flag (take under lock, I/O outside), library defaults as a safety net vs per-call budgets, why a no-deadline call's hang depends on pool state |
| [0021](0021-resync-get-spike-and-pool-size.md) | The history GET spike after Redis recovers: coalesce resyncs, size the pool, and know the test machine | measure before fixing, coalescing duplicate signals, jitter vs fixed delay, connection-pool sizing (Little's law, U shape), pre-registered criteria, ruling out hypotheses, test-machine limits (P/E cores), fail-open limiter under overload |
| [0022](0022-auth-limiter-fails-closed.md) | Login and register rate limits fail closed; refresh and messages still fail open | fail open vs fail closed per rule, overload as an attack lever, feedback loops (bcrypt under overload), 429 vs 503, don't invent a `Retry-After` |
| [0023](0023-goroutine-panic-policy.md) | A panic is handled per goroutine kind: clean up and log, close one connection, or restart a worker or crash, depending on whether its state survives a restart | recover is per goroutine, defer registration order, half-dead vs crashed, let it crash and restart intensity, restartable state (reconciliation), poison messages in Pub/Sub, committed responses, sync-first APIs |
| [0024](0024-websocket-graceful-shutdown.md) | On shutdown, send WebSocket clients 1001 Going Away and wait for the close handshake, bounded by the shutdown deadline | hijacked connections and `Shutdown`, the close handshake and `wasClean`, waiting on a WaitGroup with a deadline, paired Add/Done, counting before the hijack, write deadlines within a budget |
| [0025](0025-android-auth-refresh-and-session-navigation.md) | Android auth: token refresh in two OkHttp interceptors with one single-flight lock, and session-driven navigation through a nested login graph | single-flight refresh vs rotation theft detection, non-reentrant locks, blocking at a sync boundary, dispatcher slot starvation, cancellation as an exception, ViewModel scope follows its owner, state-driven idempotent navigation |
| [0026](0026-android-apiresult-call-adapter.md) | Android: Retrofit APIs return `ApiResult` through a hand-written CallAdapter, so HTTP errors are values instead of exceptions | errors as values vs exceptions, Retrofit CallAdapter and how `await()` resumes, library extension points vs hand-rolled helpers, exceptions swallowed by callbacks turn into hangs, declared type vs status code (204), cancellation is not an error |

Each fix was checked with **mutation testing**: deliberately break the code and confirm a test fails.
