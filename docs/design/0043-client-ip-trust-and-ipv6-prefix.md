# 0043 — The client IP header is trusted because no path bypasses the proxy; IPv6 rate limits key on the /64; access logs keep the full IP

**Status**: Accepted (2026-12-22).

## Context

The register, login and refresh rate limits count per client IP. Behind a proxy, `RemoteAddr` is the proxy, so the
server reads the client IP from the header named by `CLIENT_IP_HEADER`. Three gaps remained:

- **The header can be forged by anyone who skips the proxy.** The server believes the header whenever the setting is
  present. Docker Compose published both servers on all interfaces, so a machine on the same network could connect
  directly and send any `X-Real-IP`. A new value per request avoids the limit; a victim's address uses up the
  victim's quota and locks them out of login.
- **IPv6 needs no forging.** The rate limit key was the full address. An IPv6 subscriber usually controls at least a
  /64, so they can use a new, real address for every request.
- **Allowed requests did not show their IP.** Only the "rate limited" log line had `client_ip`. When the header
  setting was verified on the hosting platform, the IP the server used for each allowed request had to be inferred
  from the counters.

## Decision

| Topic | Rule |
|---|---|
| When a header is trustworthy | Two conditions together: the proxy **overwrites** the header, and there is **no path around** the proxy. |
| Docker Compose | `server-1` and `server-2` publish on `127.0.0.1` only, so other machines must go through nginx, which sets `X-Real-IP` from `$remote_addr`. Postgres and Redis are bound the same way: anyone who can reach Redis can delete the counters. So are Loki, Grafana and Prometheus, because the logs now contain full client IPs. nginx is the only service published on all interfaces. |
| Production | No code change. The platform's proxy is the only public entry, and a forged header was tested when it was deployed. |
| Rate limit key | `ipRateLimitKey` in the auth use case: IPv4 is the full address, IPv6 is its /64 prefix. IPv4-mapped IPv6 (`::ffff:a.b.c.d`) is unmapped first, otherwise all such addresses collapse to `::/64` and share one quota. An unparsable value is used as is, so it is still counted. The login refund uses the same key as the charge. |
| Access log | Every "http request" line has `client_ip`, the full address. |
| Where it is computed | A `ClientIP` middleware computes it once and stores it in the request context. The access log and the auth handlers read it from there. It sits outside `HttpMetrics`, because it copies the request and `HttpMetrics` must see the same `*Request` as the mux to read the route pattern. |
| Middleware missing | The auth handlers return 500. An empty IP would put every user in one bucket. |
| Header set but unusable | Only the auth handlers count `client_ip_fallback_total` and log the one-time warning. The middleware sees every request, and platform health checks may not carry the header, which would bury the signal. |

An IP address is generally treated as personal data. The full address is kept because retention is short in
production (the hosting plan keeps logs for 7 days) and because it has to match the rate limiter's own log line. Moving to
a host or a log store with longer retention should reopen this.

Verified on a local server against real Redis, with 20 failed logins from one IPv6 address: another address in the
same /64 got 429, an address in a different /64 was not limited, and each access log line had the full address.

## Alternatives considered

- **Check `RemoteAddr` against a list of trusted proxies** (Gin's `SetTrustedProxies`). It would not help in any
  current environment: the production proxy's address range is not known, and the Compose gap is closed by the port
  binding. Trusting the whole Docker subnet may also not separate nginx from the host's own connections, which can
  arrive from the gateway address in that subnet (not tested). Add it when running our own proxy in production.
- **Use `RemoteAddr` only.** Everyone behind the proxy would share one quota, so 20 failed logins by one person would
  lock out everyone.
- **Remove the Compose server ports.** Loses direct access to a single server for debugging. The cost of keeping
  them is that a process on the same machine can still bypass nginx.
- **A shorter IPv6 prefix (/56 or /48).** Harder to get around, but a /48 can cover 256 households with a /56 each,
  and one of them could lock out the rest.
- **Reduce the address in `httpx.ClientIP`.** One place to change, but logs would lose the full address.
- **Mask the IP in the access log.** Still shows concentrated traffic, but mixes up to 256 IPv4 addresses, so a
  request can't be matched to a rate limit decision or to a user who reports their IP.
- **Compute the IP in the logging middleware and again in the auth handlers.** Smaller change, but two computations
  that must agree. A planned limit on all endpoints will need the IP outside auth as well.

## Consequences

- A holder of a /56 still gets 256 quotas. The per-username login limit does not depend on the IP and still applies.
- Users who share a /64 share a quota, as IPv4 users behind one NAT already do.
- `client_ip` helps investigation but does not identify a person: addresses are shared, and an attacker can change
  them.
- If `CLIENT_IP_HEADER` is wrong, the access log shows the proxy's address on every line, which makes the mistake
  easy to see.
- It is not confirmed whether production receives IPv6 clients at all. If it does not, the /64 rule has no effect there yet.
- Existing local containers keep the old port bindings until they are recreated.
