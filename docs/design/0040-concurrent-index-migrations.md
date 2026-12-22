# 0040 — New indexes on large, write-heavy tables are built with `CREATE INDEX CONCURRENTLY`, one statement per migration file

**Status**: Accepted (2026-12-22).

## Context

Migrations run automatically when the server starts (`pgstore.RunMigration`, golang-migrate v4.20.1 with the pgx/v5
driver). Every index so far was created with a plain `CREATE INDEX`, which is fine while tables are small. M12 will
add an index on `messages`, the table that grows with every danmaku and is written to constantly.

A plain `CREATE INDEX` takes a `SHARE` lock on the table. Reads (`ACCESS SHARE`) are not affected, but writes
(`ROW EXCLUSIVE`) wait until the build finishes, and the build time grows with the table. `CREATE INDEX CONCURRENTLY`
takes `SHARE UPDATE EXCLUSIVE`, which does not conflict with writes. In exchange it scans the table twice, waits for
transactions already in flight, cannot run inside a transaction block, and leaves an `INVALID` index behind if it
fails.

Measured on the local test database (Postgres 17, about 2 million rows in `messages`, MacBook Air M1; relative numbers
only):

| Build | Build time | An `INSERT` issued during the build | A `SELECT` issued during the build |
|---|---|---|---|
| `CREATE INDEX` | 3.65 s | Waited 3.12 s (`wait_event_type=Lock`, `relation`), finished with the build | 0.11 s |
| `CREATE INDEX CONCURRENTLY` | 4.15 s | 0.11 s | 0.11 s |

How golang-migrate runs a file matters, because `CONCURRENTLY` must not end up in a transaction:

- The pgx/v5 driver is configured with `MultiStatementEnabled = false` (the default). `Run` reads the whole file and
  calls `ExecContext` once, without adding `BEGIN`. With no arguments, pgx sends it as one simple-protocol query.
  Writing the version uses a separate transaction.
- Postgres runs a simple query that contains several statements as one implicit transaction.

Measured with the same driver configuration against the test database, using a separate migrations table:

| Migration file | Result |
|---|---|
| One `CREATE INDEX CONCURRENTLY` statement | Built in 3.71 s; version clean |
| Two `CREATE INDEX CONCURRENTLY` statements | Failed at once with `CREATE INDEX CONCURRENTLY cannot run inside a transaction block` (SQLSTATE 25001); neither index exists; version marked dirty |
| `BEGIN;` + one `CREATE INDEX CONCURRENTLY` (psql) | Same error; no index |

A failed `CONCURRENTLY` build, forced with a `UNIQUE` index over duplicate values, left the index in the catalog with
`indisvalid = false` and `indisready = false`. Running the same statement again failed with
`relation ... already exists`. Adding `IF NOT EXISTS` printed a `NOTICE`, reported success, and left the index
invalid. `DROP INDEX CONCURRENTLY` followed by the original statement produced a valid index.

## Decision

**1. Which indexes use `CONCURRENTLY`.** Only a new index on a table that is both large and written to constantly.
Both conditions are needed: the blocking time scales with table size, and the lock only blocks writers.

| Table | Large | Written constantly | Index build |
|---|---|---|---|
| `messages` | Yes | Yes (every danmaku) | `CONCURRENTLY` |
| `rooms`, `users` | No | Occasionally | Plain, inside `BEGIN` / `COMMIT` |
| `refresh_tokens`, `idempotency_keys` | Medium | Yes | Decide by the table's size at the time |

Existing migrations are not changed.

**2. How the migration file is written.**

- Exactly one statement, `CREATE INDEX CONCURRENTLY ...;`, with no `BEGIN` / `COMMIT` and nothing else in the file.
  Two indexes need two migrations.
- No `IF NOT EXISTS` in the up file: it would silently accept an invalid index left by an earlier failure.
- The down file is `DROP INDEX CONCURRENTLY IF EXISTS ...;`, also a single statement.
- `server/migrations/concurrent_index_test.go` rejects any embedded migration that contains both `CONCURRENTLY` and
  `IF NOT EXISTS`. It does not count statements: a multi-statement `CONCURRENTLY` file already fails the existing
  integration tests, which run the real migrations against a clean test database (locally, in the pre-push hook and in
  CI) and get SQLSTATE 25001. `IF NOT EXISTS` passes on a clean database and only misbehaves on a rerun after a failed
  build, so nothing else would catch it.

**3. Recovering from a failed build.** A failed `CONCURRENTLY` migration leaves two things: an invalid index in
`pg_index` and a dirty version in `schema_migrations`. The table data is not affected. A plain migration leaves only
the dirty version, because the implicit transaction rolls it back. Recovery, in this order:

1. Fix the cause (for example duplicate data, or a file with more than one statement). The failed version was never
   recorded as applied, so its file may be corrected before redeploying.
2. Return the schema to version N-1: `DROP INDEX CONCURRENTLY <name>;` for the invalid index. Nothing is needed for a
   plain migration.
3. Rewrite the version, the equivalent of `migrate force N-1` (the project has no migrate CLI):
   `UPDATE schema_migrations SET version = N-1, dirty = false;`. This changes only the record; it does not run the
   down file and does not touch the schema.
4. Restart the server; `m.Up()` runs version N again.

Setting the version to N instead of N-1 would mark the failed migration as done and the index would never be built.
Rewriting the version before step 2 would make the rerun fail with `already exists`.

The procedure and the measurements are documented in the zh-TW README's migration section.

## Alternatives considered

- **Always use a plain `CREATE INDEX`.** Simplest, and atomic. Writes to `messages` stop for the whole build, which
  grows with the table; danmaku would stall during a deploy.
- **Always use `CONCURRENTLY`.** One rule for every index, but small tables gain nothing and pay the costs: slower
  builds, no rollback, an invalid index to clean up on failure, and one file per index.
- **golang-migrate's `x-multi-statement` option.** It splits the file and sends statements one by one, so several
  `CONCURRENTLY` statements could share a file. It applies to every migration, though, and would remove the implicit
  transaction that makes the existing unwrapped migrations atomic.
- **`IF NOT EXISTS` to make reruns idempotent.** A rerun after a failure reports success while keeping the invalid
  index; queries never use it, and if it is `indisready` writes still maintain it.

## Consequences

- During a `CONCURRENTLY` build, writes continue. The build is slower (4.15 s vs 3.65 s in the measurement above) and
  also waits for transactions already running when it starts, so a long transaction delays the deploy.
- A failed build needs a manual cleanup. Server startup fails until the dirty version is fixed.
- An index that fails during the second scan can stay `indisready = true` with `indisvalid = false`: maintained on
  every write but never used. Checking `pg_index` for `NOT indisvalid` after such a deploy is manual; nothing alerts
  on it.
- The `IF NOT EXISTS` check is a plain substring match on the whole file, comments included; a comment mentioning both
  words fails the test, which is loud and acceptable.
- Not verified on the production database (Neon); the measurements are local and relative.
