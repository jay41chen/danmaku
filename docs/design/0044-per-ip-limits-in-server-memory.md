# 0044 — Each server limits connections and requests per IP in its own memory, and tells rejected WebSockets why

**Status**: Accepted (2026-12-23).

## Context

One client could use up a server in three ways:

- **Connections.** A server accepts 100 WebSockets (`WS_MAX_CLIENTS`), and no login is needed to open one. A single
  machine could hold all of them.
- **Requests.** Only register, login, refresh and posting a message had a rate limit. Everything else, including the
  history query, was unlimited.
- **A full server did not say so.** It upgraded the connection and then closed the TCP socket without a close frame.
  Clients saw close code 1006, the same as a broken network, which makes problems slower to diagnose.

The client IP used below is the one from [0043](0043-client-ip-trust-and-ipv6-prefix.md).

## Decision

| Topic | Rule |
|---|---|
| Rejecting a WebSocket | Finish the upgrade, send a close frame, wait for the client's close frame, then close. The wait is 2 s in total, not an idle timeout, so a client that keeps sending cannot extend it. |
| Server full | Close code `1013` (Try Again Later). The limit stays at 100 per server. |
| Too many connections from one IP | 10 per IP per server (`WS_MAX_CLIENTS_PER_IP`), close code `1008`. Checked before "server full", because it describes this client. |
| Too many requests from one IP | Token bucket: 20 per second, bursts of 100 (`API_RATE_PER_IP`, `API_BURST_PER_IP`). Over it: 429 with `Retry-After`. |
| Which requests count | All except `/healthcheck`: a 429 there could make the platform restart the server. `/ws` counts too and gets its 429 before the upgrade. CORS preflights are answered earlier and cost nothing. |
| Where the counts live | In each server's memory. IPv6 is counted per /64. |
| Existing Redis limits | Unchanged. They count per account or per attempt and must hold across servers. |

**Why memory and not Redis.** These limits protect one process: its 100 slots, its CPU. A shared counter of *open*
connections also has a failure mode that a rate limit doesn't: when a server is killed, nobody decrements it, and the
user stays locked out by connections that no longer exist. Fixing that needs heartbeats and expiry. In memory, the
count disappears together with the connections. For requests, Redis would add a round trip to every call.

**Token bucket.** Tokens are refilled from the elapsed time when a request arrives, so there are no timers. Tokens are
fractional: at 20 per second, 10 ms adds 0.2, and a request needs a whole one. The clock is read after taking the lock,
so time does not go backwards between two calls; if it did, the bucket treats it as no time passed. Every minute,
buckets that are full again are deleted, since a full bucket is the same as a new one.

**Clients** needed changes, because reads could not return 429 before:

| Client | On 429 |
|---|---|
| Web and Android, history; Android, room details; web, own role | Retry a limited number of times after `Retry-After` plus a random 0–1 s. The header is rounded up to whole seconds, so without the random part everyone behind one IP would retry together. |
| Web, token refresh | If every attempt in the 10 s round got a 429, keep the refresh token and try again 30 s later: a 429 means the token was not used. After a timeout, network error or 5xx the session is still cleared, because the server may have rotated the token. After a 429, no further attempt starts with less than 3 s left, because our own abort would look like a timeout. |
| Sending a message | Never retried automatically. |

Verified on a local server: with a limit of 1 connection, Chrome through nginx was rejected 100 times and got `1013`
every time; the 11th connection from one IP got `1008`, and after `kill -9` and a restart the IP could open 10 again;
of 200 simultaneous requests about 100 passed, and exactly 20 passed one second later.

## Follow-up: closing a connection that floods frames (2026-12-29)

The limits above count connections and requests, not what is sent on an open WebSocket. Each connection already had its
own limit of 5 frames per second, and frames above it were dropped, but every dropped frame wrote a log line and the
connection stayed open. In a local test, 10 guest connections sending `ping` nonstop produced 3.3 million log lines
(513 MB) in under 30 s.

Now the 6th frame within one second closes the connection with `1008` (`too many messages`) and one log line. The same
test: all 10 connections closed, 8.5 KB of log in total. Reconnecting costs an HTTP request, which the per-IP limit
covers.

The limit can be this strict because clients send almost nothing on the WebSocket: `auth`, `join`, `leave`, and a `ping`
every 25 s. Chat messages are sent with `POST` and have their own per-user limit; frames sent by the server are not
counted. If a real client ever hits it, it reconnects, which is better than a silently lost `join`.

Not chosen: only logging less, which leaves the connection open and still reading; and a higher limit for closing (such
as 50), because nothing legitimate lies between the two.

## Alternatives considered

- **Reject with an HTTP status before the upgrade.** Cheapest, but the WebSocket standard makes browsers report every
  failed handshake as 1006, so web clients could not tell the reasons apart. The web client also loads history after
  the socket opens, so users on a full server would see no messages. The request limit does reject `/ws` before the
  upgrade: its purpose is to do as little work as possible.
- **Send the close frame and close immediately.** The client received `1013` in every test, but nginx logged
  `Connection reset by peer`, because closing a socket with unread data sends a TCP reset. Waiting removed those lines.
- **Count connections in Redis.** An exact total across servers, at the price of heartbeats, expiry and a decision for
  when Redis is down. Right for a product rule such as "3 devices per account", not for protecting a machine.
- **Fixed window.** Simplest, but allows twice the limit around a window boundary.
- **Sliding window log.** Exact, but stores every request time per IP.
- **Leaky bucket.** Smooths traffic by queueing or refusing bursts; opening a page is a legitimate burst.
- **`golang.org/x/time/rate`.** The same algorithm. Written by hand because this project is for learning; the core is
  about 20 lines.

## Consequences

- With N servers, one IP gets up to N times each limit.
- People who share an IP (an office, a carrier's NAT, one IPv6 /64) share the limits. Both are configurable.
- If `CLIENT_IP_HEADER` is wrong, everyone shares one bucket: a server then accepts 10 WebSockets and 20 requests per
  second in total. Check `client_ip` in the access log after every platform change.
- Load tests must raise the limits, since all their traffic comes from one IP.
- A rejected connection can stay for up to 2 s, and the number of such connections at one time has no limit of its own.
  The request limit bounds how fast one IP can create them.
- A browser that is refused by the request limit on `/ws` still sees only 1006.
- The client changes were tested against simulated servers, not yet in a real browser or on a device.
