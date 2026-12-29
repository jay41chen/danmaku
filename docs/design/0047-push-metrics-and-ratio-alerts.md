# 0047 — Production servers push their metrics, and Redis alerts use a ratio instead of p99

**Status**: Accepted (2026-12-24).

## Context

Locally, Prometheus scrapes each server's `METRICS_PORT`. In production nothing could read the metrics: the free
hosting plan exposes a single public port and accepts no private traffic, and `/metrics` was moved off the public port on
purpose. Scraping through a load balancer would also reach only one server each time.

There was no alerting either. The original plan was to alert when p99 exceeded 250 ms or errors exceeded 1%. Two facts
made those numbers wrong:

- The rate limiter gives up on Redis after 200 ms ([0046](0046-slow-redis-commands-finish-in-background.md)), so an
  alert at 250 ms comes after the damage.
- A server without users sends about 20 Redis commands in 5 minutes, mostly a heartbeat every 15 s. One slow command is
  5% of them and decides p99 alone.

## Decision

### Push

When `OTEL_EXPORTER_OTLP_ENDPOINT` is set, each server sends its metrics to Grafana Cloud over OTLP every 60 s. The
OpenTelemetry bridge reads the existing Prometheus registry, so no metric was rewritten, and names and buckets are the
same in both places. `/metrics` still works locally.

- **Every process is its own `instance`**, a random id per start. Counters restart from 0 with the process, and two
  servers overlap during a deploy.
- **The first push happens at startup**, in the background. `increase()` needs an earlier value: a counter first seen as 1
  looks as if nothing had happened. For the same reason each worker's panic counter is created at 0.
- **On shutdown the metrics are pushed once more.** The last 3 s of the 10 s shutdown limit are kept for it,
  otherwise clients that never answer would use up its time ([0024](0024-websocket-graceful-shutdown.md)).
- **A failed push is only logged.** Chat doesn't depend on it.
- **A malformed endpoint stops the server at startup**, because the library would silently push to `localhost`.

### Alerts

The rules are in `config/alert-rules.yml`, used by the local Prometheus and imported into Grafana Cloud. Each server is
judged on its own; in a sum, healthy servers would hide a broken one.

| Alert | Fires when, over 5 minutes | Why |
|---|---|---|
| `RedisSlow` | more than 10% of commands took over 100 ms | normal is 1–3 ms; 100 ms leaves room before the limiter's 200 ms, and is an exact histogram bucket |
| `RedisFailing` | more than 10% of commands failed | same traffic argument as above |
| `PubSubDeaf` | it happened once | normally 0 |
| `WorkerPanic` | it happened once | normally 0 |

At 10%, an idle server needs 3 bad commands, about 45 s of a broken Redis. One or two hiccups don't fire.

No notification is sent; the alerts only show their state in Grafana. "No data" counts as normal, because the free plan
puts an idle server to sleep. A server that is down is left to the hosting platform's own notifications.

## Alternatives considered

- **Pull from outside through the public port.** It would publish internal numbers or need its own authentication, and
  would reach a random server.
- **Our own Prometheus in production.** One more service to run and store data for, on a plan where it can't reach the
  servers privately anyway.
- **Rewrite the metrics with the OpenTelemetry API.** More change for the same numbers.
- **p99.** The usual choice with a lot of traffic. Here one hiccup at night would fire it.
- **50%.** Takes about 2.5 minutes when everything is slow, and may never fire when only part of the commands are.
- **50 ms or 250 ms.** Too close to normal jitter, and too late.
- **Alert on missing data.** Fires every time the server goes to sleep.
- **An external probe of `/health`.** It would keep the server awake all month, about 744 of the 750 free hours that the
  whole account shares.

## Consequences

- Tested locally with three idle servers: with Redis 150 ms slow, or stopped, the alert fired after 48 s and cleared
  about 4 min 50 s after recovery. The healthy server never fired. This needs rules evaluated every 15 s; with the
  1 minute default it took 123 s.
- In production it takes longer, about 2–4 minutes: pushes and evaluations are 60 s apart. This is an estimate; no fault was
  caused in production.
- When Redis is stopped, `RedisSlow` fires together with `RedisFailing`. Look at `RedisFailing` first.
- `PubSubDeaf` and `WorkerPanic` were checked with rule unit tests and by pushing test values, not by causing the faults.
- Not caught:
  - a server that is down, or stuck while the platform still considers it healthy
  - a panic that ends the process at once: there is no time to push it, so it is only in the log
- The first push can, very rarely, read the metrics before a worker's 0 exists (0 of 4,500 tries when idle, 6 of 1,000
  with the CPU fully loaded). A panic in the first minute would then not fire.
- Changing the rules file means importing it into Grafana again. No Go test notices if the rule's bucket no longer
  exists under that name.
