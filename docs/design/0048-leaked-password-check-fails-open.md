# 0048 — Registration rejects passwords found in breach data, and lets the user through when the lookup fails

**Status**: Accepted (2026-12-28).

## Context

Registration checked the password length (8–72 bytes) and an embedded list of about 2,000 common passwords. Passwords
such as `P@ssw0rd2024` passed, although Have I Been Pwned (HIBP) has counted that one more than 21,000 times in leaked
data. Attackers try leaked passwords first, and NIST SP 800-63B requires comparing new passwords against a blocklist.

HIBP offers a free range API: send the first 5 hex characters of the password's SHA-1 hash and receive every known hash
with that prefix. This makes registration depend on a third-party service that can be slow or down.

## Decision

| Rule | Value |
|---|---|
| What leaves the server | The first 5 characters of the SHA-1 hash. The remaining 35 are compared locally |
| Position | After the local checks (no network needed), before bcrypt (no hashing for a password that will be rejected) |
| Time limit | 1 second for the whole lookup, including reading the body |
| Password found | `400 password_too_common`, the same code as the embedded list |
| Lookup failed | Registration continues (fail open) and one WARN is logged |
| Client disconnected | Registration stops and is logged as `499` ([ADR 0042](0042-client-canceled-requests-499.md)) |

"Lookup failed" covers a timeout, a connection error, any status other than 200, a body that breaks off, and a 200 whose
body has no valid line. A normal response has about 1,900 lines, so a body without any means that nothing was checked.

The lookup client only reports what happened; the use case decides what a failure means. The password, its hash and the
prefix never appear in errors or logs. Go's HTTP errors include the request URL, so the client removes it.

### Why this fails open when the register rate limit fails closed

[ADR 0022](0022-auth-limiter-fails-closed.md) blocks registration when the limiter is down. The two rules differ because
the failures differ:

- **What is lost.** Without the limiter, one IP is held back only by the general request limit
  ([ADR 0044](0044-per-ip-limits-in-server-memory.md), 20 per second), far too loose for an endpoint that runs bcrypt.
  Without HIBP, the length rule and the embedded list still reject the most common passwords.
- **Who can cause it.** An attacker can overload this server and switch its limiter off. Making HIBP fail gains an
  attacker nothing: it only lets people choose a weak password for their own account.
- **Who depends on whom.** Redis is part of this system. An outage at HIBP should not stop registration here.

## Alternatives considered

- **Fail closed.** No leaked password gets through, but every HIBP outage stops all registrations.
- **Only the embedded list.** No network dependency, but it misses most leaked passwords.
- **Download the full HIBP data set.** No runtime dependency, but it is a very large file that must be stored and kept up to date.
- **A separate error code for leaked passwords.** A more exact message, but the user has to do the same thing either way:
  choose another password. It can be added later.
- **Return "not leaked" from the client when the lookup fails.** Simpler for the caller, but it hides the difference
  between "checked and safe" and "not checked", so nothing could be logged.
- **HIBP's `Add-Padding` header.** Hides the response size from someone watching the encrypted traffic. That person could
  at most learn the prefix, which matches many hashes. If it is added later, rows with a count of 0 must be ignored.

## Consequences

- Registration takes longer: about 40–70 ms per lookup from a development machine, and at most 1 second. Not yet measured
  in production.
- While HIBP is unreachable, leaked passwords that are not in the embedded list are accepted. The WARN
  `leaked password check failed, fail open` is the only sign; there is no metric or alert.
- Only new registrations are checked. Existing accounts are not, and there is no password change yet; when one is added
  it needs the same check.
- Unit tests use a fake. The real service was checked once by hand on a local server: a leaked password, a random
  password, an unreachable service, a service that never answers, and a client that disconnects.
