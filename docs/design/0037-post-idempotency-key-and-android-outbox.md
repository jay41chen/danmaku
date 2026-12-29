# 0037 — Posting a message is idempotent: the server dedupes by (user, Idempotency-Key) in the same transaction, and Android keeps unsent messages in an outbox that owns the key

**Status**: Accepted (2026-12-16). Server and Android first; the web client followed on 2026-12-18 (see "Web client").
Android classes split on 2026-12-29 (see "Android: outbox and deliverer").

## Context

A send can reach the server, be stored and broadcast, and then lose its response. The client cannot tell this
apart from a request that never arrived, so any retry posts the message twice. On Android this happened in two
ways:

- **OkHttp retries on its own.** With the default `retryOnConnectionFailure = true`,
  `RetryAndFollowUpInterceptor.recover()` retries a request whose body is not one-shot even after the body was
  sent, e.g. when the connection resets while reading the response. Retrofit bodies are not one-shot. A 408 is
  retried too. A read timeout after the request was sent is **not** retried (`e is SocketTimeoutException &&
  !requestSendStarted`). Read from OkHttp master; the 5.4.0 tag was not compared line by line.
- **The user retries by hand.** After a timeout the app showed an error and kept the text in the input box; pressing
  send again created a second message.

The server had no way to recognise a repeated send, and the rate limiter would also reject quick retries with 429.

## Decision

### Server

| Part | Decision |
|---|---|
| Header | `POST /rooms/{public_id}/messages` accepts an optional `Idempotency-Key`. Only a canonical UUID is accepted; anything else is `400 invalid_idempotency_key`. Without the header the endpoint behaves as before. CORS allows the header. |
| Scope | Keys are unique per `(user_id, key)`. A buggy or malicious client can only collide with its own keys and never receives another user's message. This also makes it safe to show the key to everyone in the room (see WS below). |
| Storage | A separate table `idempotency_keys(user_id, key UUID, message_id, created_at)`, PK `(user_id, key)`, FKs to `users` and `messages` with `ON DELETE CASCADE`, index on `created_at` (migration 000015). |
| Write | `CreateMessageWithKey` inserts the message, then `INSERT … ON CONFLICT DO NOTHING` into `idempotency_keys`, in **one transaction**. If the key insert affects 0 rows, the transaction is rolled back and the original message is looked up and returned with `replayed = true`. A concurrent request with the same key waits on the unique index until the first transaction commits or rolls back, so no "in progress" state or extra lock is needed. The first insert returns the real `banned` flag so shadow-banned messages are still not broadcast. |
| Order in the use case | Validate content → if a key is given, look it up; found → return the original immediately (no rate limit, no broadcast) → rate limit → create (with or without key) → broadcast only if not replayed and not banned. Sequential retries are never 429'd; concurrent retries that all miss the lookup are still deduped by the transaction. |
| Same key, different content | Returns the original message (201), not 422. The client never reuses a key for different content, and returning the original keeps the client simple. |
| Response | A replay returns `201` with the same body as the first time. |
| Retention | Each server runs a cleanup worker under `supervise.Restart`: every hour delete keys older than 24 hours (30 s timeout per delete). It logs once at start and then only when it deleted rows. Concurrent deletes from several servers are safe (row locks); they only duplicate work. |
| Broadcast | `model.Message` has `IdempotencyKey string \`json:"idempotency_key,omitempty"\``. A message created with a key carries it in the WS `message` frame and the POST body; messages without a key are unchanged. History `GET` does not read the key table, so it never carries the key. |

### Android

| Part | Decision |
|---|---|
| Where the key lives | In a data-layer **outbox**, not in an interceptor (it cannot tell a manual resend from a new message) and not in UI state (the key is not a screen concept). |
| Outbox | `PendingSend(key, publicId, content, ownerUserId, status = Sending \| Failed(error))`. `PendingSendLocalDataSource` has `observe`, `add`, `get`, `updateStatus`, `markSendingIfFailed`, `remove`, shaped so a Room DAO can replace the current `@Singleton` in-memory implementation (`MutableStateFlow` + `update {}`). The key comes from an injected `IdempotencyKeyGenerator` (UUID). |
| Send | Pressing send creates the record (status `Sending`) and clears the input. `send` then runs `scope.launch { deliver(key) }` on the existing `@ApplicationScope` and returns, so leaving the room does not cancel the POST. |
| Deliver | A plain suspend function: POST with the record's key. Success → emit `Sent` to `localSends` **then** remove the record (a one-frame duplicate is better than a one-frame gap). Failure → mark `Failed` with the mapped error. |
| Failed rows | Shown in the message list with the error text, **Resend** (same key) and **Delete**. The network error text now asks the user to resend instead of "it may have been sent, check first". |
| Resend | `retry` calls `markSendingIfFailed(key)`, which checks and changes the status in one atomic step and returns whether it changed; only then does it launch `deliver`. Today `retry` runs on the main thread and the in-memory store never suspends, so a check-then-update could not race; the atomic form is for a store that suspends (Room: one `UPDATE … WHERE status = 'failed'`, rows affected == 1). |
| One at a time | The send button is disabled while this room has a `Sending` record; resend is ignored while another record is sending. Failed records do not block. |
| Owner | Records store the account that pressed send. `deliver` attaches `AccountTag(ownerUserId)` through Retrofit `@Tag`, so the access-token interceptor uses the owner's token even after an account switch. If the owner's account was removed, the request goes out without a token, gets 401, and the record ends `Failed`. `pendingSends(publicId, userId)` returns only the current user's records (guest → empty); the ViewModel passes the current user id in, and follows user changes with `map(id) → distinctUntilChanged → flatMapLatest`. The repository does not observe the account repository. |
| Matching broadcasts | `Message.idempotencyKey` is parsed from WS frames and POST bodies. A pending row whose key matches a loaded message is hidden, so a broadcast that arrives before the POST response does not show twice. |

## Alternatives considered

- **Key column on `messages`.** Simpler lookup and no cleanup worker, but the key is only useful for minutes after a
  send and would be stored forever on every message. Considered again when history needed the key (below); the
  separate table still fits because both uses of the key last only as long as a pending record does.
- **Insert the key first ("processing" row), update it with the message id after.** A Stripe-style generic design.
  It needs a nullable `message_id`, an extra `UPDATE` on every send and a way to handle a crash between the two
  steps; the single transaction gets the same guarantee from the unique index.
- **422 for the same key with different content** (as in the IETF Idempotency-Key draft). Our client never does
  this, so the extra error path buys nothing.
- **Key lookup after the rate limit.** Retries of a message that was already stored would be rejected with 429.
- **Global key scope (key alone unique).** One client's bad keys could collide with another user's and return
  their message.
- **Turn off `retryOnConnectionFailure`.** Removes OkHttp's silent retries but not manual ones, and gives up
  OkHttp's recovery from stale pooled connections for every request.
- **Generate the key in an OkHttp interceptor.** Covers OkHttp's own retries only; a manual resend is a new call and
  would get a new key.
- **Keep the key in `RoomUiState` next to the input text.** Works for manual resends but ties a data concern to the
  screen, and the user would have to keep the text unchanged to resend safely.
- **Persist the outbox in Room and resend with WorkManager** (the official offline-first "queued writes" approach).
  Survives process death and can retry automatically, but needs two new dependencies and about twice the scope.
  The interface is ready for it (Backlog).
- **Run the send in `viewModelScope`.** Leaving the room would cancel the POST and leave the record stuck in
  `Sending` forever, which would also block sending in that room.
- **Several sends in flight.** Better UX, but needs ordering and several simultaneous failures to be handled
  (Backlog).
- **Guess which pending row a broadcast belongs to** (same user, same content, close in time). Can be wrong; the key
  is exact.
- **Carry the key in history too.** Needs `LEFT JOIN idempotency_keys` and an index on `message_id` for every room
  join and resync, for a rare case (Backlog).
- **Clear the outbox on account switch / logout** instead of tagging the owner. The repository would have to observe
  the account state, which this project avoids (no repository depends on another).

## Consequences

- Verified with curl against a local server: the same key three times returns 201 three times with one stored
  message; the same key never gets 429; different keys still hit the burst limit; an invalid key is 400.
- Verified on an emulator: offline send → failed row → resend → one message; delete leaves nothing; leaving the room
  while a send is in flight (server paused) → the message appears once on return, no stuck row; a second send is
  blocked while one is in flight. The WS frame carrying `idempotency_key` was checked only by JSON-encoding and
  parsing tests, not end to end.
- Mutation tests: removing `ON CONFLICT`, committing on conflict, removing the `Failed` check in `retry`, swapping
  emit/remove, running delivery in the caller's scope, `flatMapMerge` instead of `flatMapLatest`, and dropping
  `distinctUntilChanged` each turn a test red.
- Known limits:
  - If the server stored the message, the response was lost and the broadcast was also missed, a later history
    reload shows the message plus a failed row until the user resends (history has no key).
  - If the broadcast arrives but the POST then fails, that record is hidden and stays in memory until the process
    ends.
  - The outbox is lost on process death; records of a removed account stay in memory.
  - A few milliseconds pass between pressing send and the record appearing, during which the button is still
    enabled.
  - `@ApplicationScope` has no `CoroutineExceptionHandler`. `deliver` cannot throw today because every network
    error becomes `ApiResult.Failure`; a Room store would need a try/catch that marks the record `Failed`.
  - A request the client cancels is still logged as a 500 on the server (existing Backlog item).

## Web client (2026-12-18)

The web composer sends the header too. It has no outbox: a failed message stays in the input box, so the
input is the pending record.

- The composer remembers the last unsuccessful attempt as `{content, key}`. Pressing send again with the
  same (trimmed) content reuses the key; different content gets a new key. A success clears it; any
  failure keeps it.
- No automatic resend, same as Android. The timeout and network-error texts now say that pressing send
  again without editing the text will not duplicate the message.
- The key is `crypto.randomUUID()`, which exists only in secure contexts (HTTPS or localhost). Plain-HTTP
  development (for example a LAN IP) falls back to a v4 UUID built from `crypto.getRandomValues`.
- `apiFetch` already resends once after a 401 token refresh with the same headers, so that path reuses the
  key without extra code.
- The remembered attempt lives in the component, so leaving the room or reloading after a failure
  forgets it; a resend then gets a new key and may duplicate.

## Android: outbox and deliverer (2026-12-29)

The sending code lived inside `MessageRepositoryImpl`, next to history and WebSocket handling. It is now two
data-layer classes, and the repository only delegates to the first. The Android table above keeps the old names.

| Class | Does | Needs |
|---|---|---|
| `MessageOutbox` | The user's actions: `send`, `resend`, `discard`, `pendingSends`. Its KDoc has the table of record states. | store, key generator, deliverer |
| `MessageDeliverer` (`@Singleton`) | `launchDeliver(key)`: starts the POST in the application scope and returns at once, then updates the record and emits to `sentMessages`. | API, store, application scope |

- **The deliverer picks the scope.** `deliver` was a suspend function and each caller had to launch it in the
  application scope. `resend` could forget to, and a cancelled screen would leave the record on `Sending`.
- **`markFailed(key, error)` replaces `updateStatus(key, status)`.** With `add`, `markSendingIfFailed` and `remove`,
  the store only offers the transitions that are allowed. Check-then-update in `resend` can no longer be written.
- **`sentMessages` drops the oldest event when its buffer (16) is full**; before, the emitter waited. A stuck
  collector could keep records on `Sending`. A dropped event is normally covered by the broadcast. It is not
  covered while the socket is down, or for a shadow-banned author, whose messages are not broadcast: that message
  is missing from the list until history is fetched again. 16 is headroom, not a measured number.

Not chosen:

- **A use case instead of a data-layer class.** It knows about HTTP, DTOs and the key, and coordinates mutable data.
- **A full state machine** (`(state, event) → state + effects`). There are two states, and the check-and-set has to
  happen inside the store anyway.
- **Keeping both parts in one class.** It was small enough, but the two parts share only the store, and split, the
  rule for each POST result can be tested without going through `send`.

A process killed during a POST loses the record, because the store is in memory. With a persistent store the record
would stay on `Sending`, so the app would have to recover such records at startup; the key makes sending again safe.
