# 0026 — Android: Retrofit APIs return `ApiResult` through a hand-written CallAdapter, so HTTP errors are values instead of exceptions

**Status**: Accepted (2026-12-04).

## Context

The Android client models every API outcome as a domain type, `ApiResult<out T>` (`Success(value)` /
`Failure(ApiError)`), with `ApiError` = `Unauthorized` (401), `RateLimited(retryAfterSeconds)` (429 + `Retry-After`),
`Unavailable` (503), `NetworkError`, `Other(code)` (the server's `{"error":{"code":...}}`, or `null` when there is
none). Repositories, the Paging source and the token session manager all consume it.

By default, a Retrofit `suspend` function returns the bare body and **throws** on failure: `HttpException` for a non-2xx
status, `IOException` for network errors, `SerializationException` for a 200 with a malformed body. The first version
wrapped every call in a helper:

```kotlin
safeApiCall(errorJson) { api.me() }
```

`safeApiCall` was a top-level function: it caught `HttpException` / `Exception`, rethrew `CancellationException`, and
parsed the error body itself. Because it ran outside Retrofit, it could not use Retrofit's registered converters, so
every class that called an API needed a `Json` instance (`errorJson`) injected just to parse error bodies. By the time
the rooms list and popular rooms were added, there were 6 call sites and 4 constructors carrying `errorJson`.

Constraints:

- A `Paging` `PagingSource.load()` must return `LoadResult.Error`, never throw; a thrown `JsonDecodingException` there
  crashes the app.
- Cancellation must still propagate as `CancellationException`; it must never turn into a `Failure`.
- `POST /logout` answers 204 with no body.
- No new third-party dependency without a clear need.

How Retrofit 3.0.0 runs a `suspend` function (from its sources): it asks the `CallAdapter.Factory` chain for a
`Call<R>` (where `R` is the declared return type), then `await()` calls `enqueue(callback)` and resumes only on
`onResponse` with a 2xx status. A non-2xx status resumes with `HttpException`, and `onFailure` resumes with the
exception. If the callback's `onResponse` itself throws, `OkHttpCall` catches the exception, prints the stack trace, and
does not call `onFailure`. The coroutine is then never resumed.

## Decision

API interfaces declare the result type directly, and a custom `CallAdapter` produces it:

```kotlin
@GET("me")
suspend fun me(): ApiResult<UserResponse>

@POST("logout")
suspend fun logout(@Body request: RefreshRequest): ApiResult<Unit>
```

All code is in `android/data/.../remote/adapter/`:

| Piece | Rule |
|---|---|
| `ApiResultCallAdapterFactory.get()` | Takes over only when the return type is `Call<ApiResult<X>>`; returns `null` otherwise, so other methods use the default adapter. Peels `Call` and `ApiResult` and passes `X` to the converter as the body type. The error-body converter is `retrofit.responseBodyConverter<ErrorResponse>(...)`, the same JSON converter already registered, so no `Json` is injected anywhere else. Registered on both Retrofit instances (API client and token client). |
| `ApiResultCall.enqueue`: non-2xx | `Failure(response.toApiError(errorConverter))` |
| 2xx with a body | `Success(body)` |
| 2xx without a body | `Success(Unit)` only if the declared body type is `Unit`; otherwise `Failure(Other(null))`. The check is the declared type, not `code == 204`: a 204 for an endpoint that promises a body is a contract violation. |
| `onFailure` (network error, or the converter failing on a 2xx body) | `Failure(t.toApiError())` |
| Exception while mapping inside `onResponse` (for example, the error-body converter throwing something other than `SerializationException` / `IOException`) | Caught and turned into `Failure(e.toApiError())`, which logs and returns `Other(null)`. Without this, `OkHttpCall` would swallow the exception and `await()` would hang forever. |
| Delivery | Always `callback.onResponse(this, Response.success(result))`. `await()` therefore always resumes normally, and success or failure is carried inside `ApiResult`. |
| Cancellation | Not mapped. `await()` cancels the call and throws `CancellationException` itself; whatever result is delivered afterwards is ignored. |
| `execute()` | Throws `UnsupportedOperationException`. Only the `suspend` path is used. |
| `clone()` | Wraps `delegate.clone()` in a new `ApiResultCall`, so a cloned call is mapped too. |

`ApiErrorMapping.kt` is the single source for the mapping: `Response.toApiError` (401 / 429 with `Retry-After` / 503 /
other status with the body's error code) and `Throwable.toApiError` (`IOException` → `NetworkError`,
`SerializationException` → `Other(null)`, anything else → logged, `Other(null)`).

Call sites use `ApiResult.map` (added to the domain module) to convert DTOs to models. `safeApiCall` and every
`errorJson` constructor parameter are removed.

One call site keeps extra handling: `AuthRepositoryImpl.login()` used to save the tokens inside the `safeApiCall` block,
so a DataStore write `IOException` became `NetworkError` instead of crashing. That is preserved with a
`try/catch (IOException)` around `save` only.

## Alternatives considered

- **Keep `safeApiCall(errorJson) { ... }`.** Every call site has to wrap the call, and every class needs a `Json`
  only to parse error bodies, because the helper runs outside Retrofit. The wrapper can also be forgotten. A call
  without it compiles and throws at runtime. With the return type declared as `ApiResult`, the compiler enforces it.
- **Third-party adapter (for example, NetworkResponseAdapter).** It solves the same problem, but has its own result
  type, which we would then map to `ApiResult` / `ApiError` at every call site or in another layer. The hand-written
  adapter is three small files (about 190 lines including comments) and produces the domain type directly. It also means one less dependency to track across
  Retrofit major versions.
- **Deliver failures as `Response.error(...)` or via `callback.onFailure`.** `await()` would throw `HttpException`
  or the original exception, which brings back the try/catch at every call site. (Confirmed by mutation: both changes
  make the error-code and network tests fail.)
- **Kotlin `Result<T>` instead of `ApiResult`.** Its failure is any `Throwable`, so callers cannot exhaustively
  `when` over the known error cases (401 / 429 / 503 / network / server code).
- **Decide "empty body is OK" by status code 204.** It would turn a 204 from an endpoint that promises a body into
  `Success` with a missing value; checking the declared `Unit` type rejects it.

## Consequences

- API declarations show the error contract, and callers never need try/catch for HTTP or network errors. Any call
  path returns a `Failure` rather than throwing, and only cancellation throws, so `PagingSource.load()` can no longer
  crash on a malformed body.
- Only `suspend` APIs are supported. A non-`suspend` method returning `Call<ApiResult<X>>` gets the adapter, but
  calling `execute()` on it throws.
- `Response.success(result)` drops the original status code and headers. Nothing reads them today; if a caller ever
  needs a header, it has to be added to `ApiResult` / `ApiError` explicitly.
- `save` in `login()` only catches `IOException`. Other exceptions from DataStore now propagate. The old helper
  caught every `Exception` and turned it into `Other(null)`. This is intentional.
- The adapter relies on Retrofit's internal behavior (`await()` resumes only on 2xx `onResponse`, and `OkHttpCall`
  swallows exceptions thrown by callbacks), verified against the 3.0.0 sources. A Retrofit major upgrade should
  re-run `ApiResultCallTest`.
- Tests: `ApiResultCallTest` (12) covers each status mapping, network failure, malformed JSON, 204 with `Unit` and
  with a non-`Unit` type, cancellation (the call never returns a value), a mapping exception not hanging (with a 5 s
  real-time timeout), and non-`ApiResult` methods being untouched. `AuthRepositoryImplTest` covers the save
  `IOException`. Mutation testing caught each broken variant (Unit branch removed, `Response.error` delivery,
  `onFailure` delivery, mapping try/catch removed, login try/catch removed).
- Not covered by a test: whether `cancel()` is forwarded to the delegate. `await()` throws `CancellationException`
  whether or not the HTTP call is actually aborted, so a mutation that makes `cancel()` a no-op still passes. It is a
  one-line delegation, and we accepted not testing it.
