# 0042 — A request the client abandoned is recorded as 499 with an INFO log, and the rate limiter does not count it as a limiter error

**Status**: Accepted (2026-12-22). Amended 2026-12-29: the popular-rooms list follows the same rule.

## Context

When a client gives up on a request, Go's `net/http` cancels `r.Context()`. Whatever the handler was waiting on
(a Postgres query, a Redis call) then returns an error wrapping `context.Canceled`. Every handler treated that like
any other failure: an ERROR log line and a 500. The access log recorded 500 at ERROR, and Prometheus recorded
`status_code="500"`.

It happens in normal use. The Android client switches rooms on the same socket and gets `join_ok` about 50 ms later,
so `collectLatest` cancels the in-flight history GET; in one E2E pass it happened in one of two runs. Nobody sees the
500, because the client is already gone, but it inflates ERROR logs and the 5xx count. A future 5xx-ratio alert
would page on it.

The rate limiter had the same problem one layer down. `ratelimit.Check` asks Redis with the request context. A
cancel during that call counted as `rate_limiter_errors_total` with an ERROR "rate limiter failed", so a healthy
Redis looked broken. For fail-closed rules (login, register) it also turned into a 503.

## Decision

| Rule | Behavior |
|---|---|
| What counts as "canceled by the client" | `model.CanceledByClient(ctx, err)`: the request context is done **and** `errors.Is(err, context.Canceled)`. Both are required. |
| Handlers | Every "unexpected error → ERROR + 500 `internal_error`" site in HTTP handlers (17) calls `httpx.WriteUnexpectedError(w, r, logger, msg, err)`. Canceled by the client: INFO log with `reason=client canceled`, status 499 `client_closed_request`. Otherwise: unchanged, ERROR + 500. |
| Status code | 499, nginx's "Client Closed Request". It is a log-only code: the client never receives it. |
| Access log and metrics | Unchanged. `StatusCodeRecorder` sees 499, so the metric is labeled 499, and the existing `>= 400 → WARN` rule logs it at WARN. 499 stays visible as its own status: many 499s usually mean the server is slow. |
| Rate limiter | When `Allow` fails and the request was canceled by the client (judged on the request ctx, not the 200 ms `allowCtx`), `Check` does not count `rate_limiter_errors_total` and does not log ERROR. It returns an error wrapping `context.Canceled` for fail-open and fail-closed rules alike. The handler's generic branch turns it into 499. |
| Message post | If the burst check returns an error, `Post` returns it without asking the sustain rule. An error carries no allow/deny answer, so there is no `Retry-After` to compare. |

Not changed: WebSocket, presence and resync logging, which have no HTTP request; the health check; the middleware.

Verified on a local server against the test database: one connection held `LOCK TABLE messages`, then a POST was
sent with `curl --max-time 1`. When curl gave up, the server logged INFO "create message failed … client canceled"
and an access-log line with status 499 at WARN. After the lock was released, the message was not in the table, and
there were no ERROR lines. A pgstore test confirms that pgx returns an error matching `context.Canceled` when the
context is canceled.

## Alternatives considered

- **Only `errors.Is(err, context.Canceled)`.** A context canceled by our own code (a `WithCancel` child) would be
  blamed on the client while the client is still waiting. No request path does that today, but nothing would stop it.
- **Only `r.Context().Err() != nil`.** If the client leaves at the same moment a real database error happens, the real
  error is hidden as a 499. Requiring both conditions accepts a few false 500s (a driver error that doesn't wrap
  `Canceled` when the client leaves) over hiding real failures.
- **Only the middleware.** It sees the final status but not the error, so it can't apply either condition. It also
  can't tell whether the client left before or after a successful 200. The handler's own ERROR line and the rate
  limiter's counter would stay.
- **408.** Older grpc-gateway maps `Canceled` to 408, but 408 means the server timed out waiting for the client,
  which is the opposite. Google's `google.rpc.Code.CANCELLED` and ASP.NET Core both use 499.
- **INFO in the access log too.** Would need a special case in `determineLogLevel`. WARN keeps the middleware
  unchanged, and the handler's own line is already INFO.
- **Rate limiter keeps fail-open / fail-closed on cancel.** A login canceled during the limiter check would still be
  a 503.

## Consequences

- 5xx counts and ERROR logs no longer include abandoned requests. They now show up as status 499 (WARN) in the
  access log and metrics.
- `ratelimit.Check` returns a non-nil error in a second case, client cancel, in addition to fail-closed rules.
  Callers must not treat every error as "limiter unavailable"; handlers that check `ErrRateLimiterUnavailable` first
  already do.
- A driver or Redis error that does not wrap `context.Canceled` when the client leaves is still a 500. The pgx path
  is covered by a test, and go-redis by the measurement in the amendment.
- The 499 body is written to a closed connection; the write error is ignored, as before.

## Amendment (2026-12-29): the popular-rooms list

`GET /rooms?sort=viewers` was left out at first. `ListPopularRooms` wrapped every ranking error in
`ErrViewerRankingUnavailable`, so a client that left while Redis was slow was logged as a Redis outage: ERROR and 503.

The use case now checks `model.CanceledByClient` before wrapping, on the request ctx. The ranking's own 500 ms ctx can't
be used, because the use case has already canceled it by then. The handler is unchanged and answers 499.

Measured on a local server with a proxy that stopped forwarding Redis traffic, and `curl --max-time 0.15`, three times
each:

| | Log | Status |
|---|---|---|
| Before | ERROR "viewer ranking unavailable" | 503 |
| After | INFO "list popular rooms failed", `reason=client canceled` | 499 |
| After, client still waiting | ERROR "viewer ranking unavailable" | 503, unchanged |

go-redis does not return when the client leaves. It waits for the 500 ms deadline and then returns `context.Canceled`, so
an abandoned request still holds its Redis connection for up to 500 ms.
