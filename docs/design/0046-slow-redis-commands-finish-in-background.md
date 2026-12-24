# 0046 — When Redis is slow, the caller leaves at its deadline but the command finishes in the background

**Status**: Accepted (2026-12-23).

## Context

Sending a message uses Redis three times: two rate limit checks (at most 200 ms each) and the broadcast `PUBLISH` (at
most 500 ms). These deadlines keep a slow Redis from holding up the user.

Once every Redis command was measured, a test with a proxy that delayed each Redis reply by 300 ms showed that no
message was broadcast at all, although 300 ms is well below the 500 ms limit. All 12 POSTs returned 201 and took 910 ms on
average (200 + 200 + 500), and viewers received 0 of 12.

The cause is what happens to the connection:

1. The rate limit check gives up after 200 ms. A reply is still on its way on that connection, so go-redis can't reuse
   it and closes it.
2. `PUBLISH` needs a new connection. Its handshake takes extra round trips, each also 300 ms late, and the 500 ms are gone
   before the command is sent. This step is inferred; the 39 extra `HELLO` commands in the metrics support it.
3. That timeout closes a connection too, so the next message starts from the same place.

So the threshold is the shortest deadline, not the longest: broadcasts were fine at +150 ms and almost all lost from
+250 ms.

## Decision

The rate limit check and the message `PUBLISH` run through `finishInBackground`:

| Rule | Reason |
|---|---|
| The caller waits until its own deadline, then gets `ctx.Err()`. Same limits as before (200 ms, 500 ms) | The user never waits longer because of this change |
| The command runs in its own goroutine with a context that the caller can't cancel | The late reply is read, so the connection can be reused |
| The command gets at most 1 s, equal to `ReadTimeout` | After `ReadTimeout`, go-redis sends the command again on another connection. With 2 s and Redis 1.3 s slow, `PUBLISH` was sent twice and the rate limit counted twice |
| If the caller has already left, the command isn't sent | Nobody wants the result |
| A panic is recovered, logged with its stack trace and returned as an error | The HTTP recovery middleware can't catch a panic in another goroutine; it would end the process. A single command leaves no state behind, so there is no reason to restart ([0023](0023-goroutine-panic-policy.md)) |

There is no limit on the number of background commands. When Redis stops answering, it settles at the arrival rate × 1 s.

## Alternatives considered

Messages received out of 8, one run per cell, with a local proxy adding the delay to every reply:

| Option | +150 ms | +250 ms | +300 ms | +450 ms | 1.2 s stall, then +300 ms |
|---|---|---|---|---|---|
| Before | 8 | 1 | 1 | 0 | 0 |
| Separate connections for `PUBLISH` | 8 | 8 | 8 | 8 | **0** |
| Fewer handshake commands | 8 | 8 | 8 | 8 | 8, but all counted as failed |
| 1 s deadline for `PUBLISH` | 8 | 8 | 8 | 8, but all counted as failed | 8 |
| **Finish in the background** | 8 | 8 | 8 | 8 | 8 |

- **Separate connections.** One timeout of `PUBLISH` itself puts it back in the same loop.
- **Fewer handshake commands, or a longer deadline.** Messages arrive, but connections are still thrown away, and
  successful broadcasts are counted as errors, which would make the alerts in [0047](0047-push-metrics-and-ratio-alerts.md) wrong.
  A longer deadline also makes the user wait longer.
- **`MinIdleConns`.** No effect: go-redis only opens the TCP connection ahead of time and does the handshake when the
  first command uses it.
- **A 2 s background limit.** It delivers almost everything at +700 ms, where 1 s delivers 0 or 1 of 8. But it sends commands
  twice, and after a 10 s stall it wrongly rejected 23 requests with 429 in the first 2 s, against 6 with 1 s and 0
  before the change: rate limit commands sent during the stall are all counted when Redis comes back.

## Consequences

- With the shipped code, every message is delivered up to +450 ms, and after the 1.2 s stall.
- From about +700 ms broadcasts are still lost. Clients catch up when they get a `resync`
  ([0018](0018-redis-restart-best-effort-resync.md)).
- Over 200 ms the rate limiter still gives up, and each rule passes or rejects as decided in
  [0022](0022-auth-limiter-fails-closed.md).
- A broadcast can be reported as failed although it was delivered later. The only cost is an unnecessary refetch.
- For these commands the metrics record how long the command took, not how long the caller waited.
- In a 10 s stall at 20 messages per second, goroutines stayed at about 122 (61 before the change), and sending worked
  again as soon as Redis did, except for the few 429s above.
- If `REDIS_URL` sets a `read_timeout` below 1 s, commands can be sent twice again.
- All numbers come from one laptop with simulated delay. How often the production Redis is this slow is not known yet.
