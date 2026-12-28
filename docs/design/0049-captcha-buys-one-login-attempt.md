# 0049 — When an account's login quota is used up, a solved captcha buys one more attempt

**Status**: Accepted (2026-12-28).

## Context

Login allows 10 attempts per account in 15 minutes ([ADR 0022](0022-auth-limiter-fails-closed.md)). The limit protects
the password, but anyone who knows a username can use up those 10 attempts with junk passwords. The real owner is then
locked out for 15 minutes, and the attacker can repeat it for free.

A captcha can tell the owner from a script, but it must not remove the limit: solving captchas is cheap enough that an
unlimited number of attempts per account would make guessing possible again.

## Decision

| Situation | Answer of `/login` |
|---|---|
| Quota left | As before. A captcha token is ignored and nothing is sent to Cloudflare |
| Quota used up, no token or an invalid one | `429 captcha_required` with the site key and `Retry-After` |
| Quota used up, valid token | One password attempt, at most 10 of these per account in 15 minutes |
| Those 10 used up as well | `429 rate_limited` |
| Cloudflare does not answer within 3 seconds | `429 rate_limited` and one WARN, the same as without this feature |
| Successful login | Both counters are cleared |

- **Provider**: Cloudflare Turnstile. Most people do not have to solve anything, and the free plan has no limit on
  verifications.
- **`Retry-After` on `captcha_required`** is the time until login works again *without* a captcha. Old clients only look
  at the status and this header, so they keep saying "try again later".
- **Optional**: the feature is off unless both the site key and the secret are set. Setting only one stops the server at
  startup. Clients get the site key from the response, so they need no configuration of their own.
- **Privacy**: the user's IP address is not sent to Cloudflare. Tokens and the secret never appear in logs or errors.

### Clients

Both clients resend the login once with the token, using the username and password from the moment the button was
pressed. If the answer is `captcha_required` again, they show an error instead of starting over.

Turnstile has no native Android SDK, so the app runs it in a WebView:

- **The page is part of the app** and is loaded under the web client's domain, because Turnstile checks the domain. An
  outage of the website does not affect login in the app.
- **The page talks to the app through `addWebMessageListener`**, which only accepts messages from that domain.
- **The page is loaded when the login screen opens**, and WebView is started with `startUpWebView`. On an emulator this
  cut the longest freeze of the screen from 1.0–1.4 s to about 0.15 s.
- **The site key is handed to the page only after the page reports that it has loaded.** After a rotation the WebView is
  new while the pending login is not, and a call made too early is lost without an error.

## Alternatives considered

- **A solved captcha resets the quota.** One captcha would buy 10 attempts instead of one.
- **A captcha on top of the limit without a cap of its own.** Equal to no limit for anyone who can solve captchas.
- **A captcha for every login.** Simple, but every user pays for an attack on a few accounts, and login would depend on
  Cloudflare all the time.
- **Device cookies (OWASP).** A device that logged in before gets its own quota, with no third party. It does not help on
  a new device, and it adds another credential to store and revoke.
- **reCAPTCHA.** 10,000 free assessments per month, and on mobile only a score, so the server would have to choose a
  threshold.
- **Let the login through when Cloudflare is down.** Blocking requests to Cloudflare would then remove the limit.
- **Load the verification page from the website (Android).** No app release needed to change it, but a website outage
  would break login in the app.
- **`addJavascriptInterface` (Android).** No new dependency, but every frame in the page can call it, including
  Cloudflare's.

## Consequences

- An account still has a hard cap: 20 password attempts per 15 minutes instead of 10.
- An attacker who solves captchas can still lock an account out. It now takes 10 solved captchas every 15 minutes.
- An attack from many IP addresses that tries each account once stays below every limit. Rejecting leaked passwords at
  registration ([ADR 0048](0048-leaked-password-check-fails-open.md)) lowers that risk but does not remove it.
- Someone who needs the captcha waits a few seconds: on an emulator Turnstile's own check took 3–5 s.
- The web client's content security policy has to allow Cloudflare. The development server does not apply the policy, so
  only a production build shows when this is missing.
- The Android app now depends on `androidx.webkit`. If WebView is missing or too old, normal login still works, but the
  captcha cannot be completed.
- Local tests use Cloudflare's test keys. The real site key was tried on an emulator, where it always asked for a click;
  how often real phones have to click is not known yet.
