# Security decisions: authentication tokens and transport

This document records **where each credential lives today**, the risks that
follow, and what a migration to HttpOnly-cookie-only authentication would
require. It is descriptive: nothing here changes runtime behaviour.

Every statement is marked **[verified]** (read from the code in this repository)
or **[unverified]** (could not be confirmed from the code or from a running
deployment).

---

## 1. Where each credential lives

| Credential | Storage | Sent as | Lifetime | Created / cleared |
| --- | --- | --- | --- | --- |
| Access token (JWT) | `localStorage.token` **and** `sessionStorage.token` **[verified]** | `Authorization: Bearer …` on every API call **[verified]** | 15 minutes (`app.jwt.expiration-ms`, default `900000`) **[verified]** | `setAuthToken()` in `frontend/src/api/client.js`; cleared by `clearAuthSessionState()` |
| Access token (cookie mirror) | `access_token` cookie (HttpOnly, `Path=/`, `SameSite=Lax`, `Secure` when `app.auth.cookies.secure=true`) **[verified]** | Automatic, cookie fallback in `JwtAuthenticationFilter` **[verified]** | Same as the access token (cookie max-age is derived from `expiration-ms`) **[verified]** | `AuthCookieService.writeAuthCookies()` |
| Refresh token (JWT) | `refresh_token` cookie only — the frontend never writes a refresh token to web storage **[verified]** | Automatic to `POST /api/v1/auth/refresh` | 7 days (`app.jwt.refresh-expiration-ms`, default `604800000`) **[verified]** | `AuthCookieService.writeAuthCookies()` |
| Refresh session | `refresh_token_sessions` table (rotation + reuse detection) **[verified]** | — | — | `AuthService.persistRefreshSession()` |
| Revoked access tokens | `access_token_denylist` table, keyed by JWT id (`jti`) **[verified]** | — | until the token's own expiry | written on logout |

The SPA sends both: the Bearer header (from storage) and — because
`withCredentials: true` is set on the axios instance **[verified]** — the cookies.
`JwtAuthenticationFilter.resolveAccessToken()` prefers the Bearer header and only
falls back to the cookie **[verified]**.

## 2. Risk: the access token is readable by JavaScript

Storing the access token in `localStorage`/`sessionStorage` means **any XSS on
the origin can read it and exfiltrate it**. It is not protected by HttpOnly, and
`clearAuthSessionState()` cannot un-steal a token that has already left the
browser.

The same XSS could also act as the user while the page is open, so storage is not
the *only* exposure — but it is the piece that turns a momentary script injection
into a token reusable from the attacker's own machine for the token's whole
lifetime.

### Existing mitigations **[verified]**

- **Short lifetime.** Access tokens expire after 15 minutes.
- **Refresh rotation with reuse detection.** A refresh token can be rotated once;
  presenting a consumed token revokes the whole session family
  (`RefreshTokenSessionRepository.revokeAllByUserIdAndRevokedFalse`).
- **Denylist.** Logout records the access token's `jti` in `access_token_denylist`;
  the filter rejects denylisted tokens on the next request.
- **Immediate account-disable enforcement.** The filter checks
  `userDetails.isEnabled()` on every request and answers
  `401 ACCOUNT_DISABLED`; refresh is rejected for disabled and soft-deleted
  accounts.
- **Response headers (API).** `SecurityConfig` sets
  `Content-Security-Policy: default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:`,
  `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, and HSTS
  (1 year, includeSubDomains, preload).
- **Response headers (SPA, nginx).** `frontend/nginx.conf` and
  `frontend/nginx.render.conf.template` also emit CSP, HSTS and `X-Frame-Options`
  for the static bundle.
- **Cookie hardening.** Auth cookies are HttpOnly, `Path=/`, `SameSite=Lax` by
  default, and `Secure` in the prod profile (`APP_AUTH_COOKIE_SECURE=true`).
- **Cookie-fallback origin check.** CSRF is disabled globally, so the cookie path
  is gated by an Origin/Referer allowlist check in `JwtAuthenticationFilter`
  (a missing Origin is refused on POST/PUT/PATCH/DELETE).

**Caveat on the CSP [verified]:** `script-src` allows `'unsafe-inline'`. That
substantially weakens the CSP as an XSS mitigation, which makes the
"XSS is unlikely" assumption load-bearing rather than defence-in-depth. Removing
`'unsafe-inline'` needs nonces (SSR) or hashes for the Vite-injected bootstrap,
and external scripts (Razorpay checkout, Sentry) would need explicit allowances.

## 3. What HttpOnly-cookie-only auth would require

Moving the access token into an HttpOnly cookie and deleting the storage copies
would remove the XSS token-theft path. It is not a one-line change:

1. **CSRF protection becomes mandatory.** Today `csrf.disable()` is safe-ish only
   because the primary path is a Bearer token that a cross-site form cannot set.
   With cookie-only auth, every state-changing request needs a synchroniser
   token (double-submit cookie) or strict Origin checking on *all* methods.
2. **SameSite decision.** `Lax` blocks cross-site POSTs but is not a CSRF
   substitute for same-site subdomain attacks; `Strict` breaks returning
   navigation from external links (and the OAuth2 redirect back). `None` +
   `Secure` would require the CSRF token everywhere.
3. **WebSocket handshake.** Chat and notification sockets authenticate by reading
   the `access_token` cookie from the HTTP upgrade request
   (`DirectChatWebSocketHandler`, `NotificationWebSocketHandler`). Browsers cannot
   set an `Authorization` header on a WebSocket upgrade, so the cookie is the only
   mechanism — it must be `SameSite=Lax`-compatible with the SPA origin, and the
   handshake needs the same Origin allowlist check the REST filter now has
   **[unverified: whether the WS handlers perform an Origin check today — not
   traced]**.
4. **Frontend interceptors.** `client.js` would no longer attach a Bearer header,
   and the "token in storage" helpers (`setAuthToken`, `getActiveAuthToken`,
   `persistAuthSession`) would be removed. The 401→refresh→retry interceptor
   still needs to exist, but must avoid looping on `ACCOUNT_DISABLED`.
5. **Cross-origin deployments.** Any setup where the API and SPA are on different
   sites (`app.cors.allowed-origins` with a foreign origin) needs
   `SameSite=None; Secure`, which re-opens CSRF and therefore requires (1).
6. **Mobile/CLI clients.** A cookie-only API cannot be consumed by non-browser
   clients without a cookie jar. The Bearer path would have to be kept for them
   (which is fine — but then the cookie path must not be the only one).

## 4. Recommendation

**Short term (keep the current design):** the access token stays in memory plus
web storage. The 15-minute lifetime, rotation with reuse detection, the denylist
and per-request account-state checks already bound the damage of a stolen token to
15 minutes or to the next disable/logout. Spend effort on the XSS surface instead:
tighten the CSP (`'unsafe-inline'` is the weakest link **[verified]**), keep
dependencies patched, and keep untrusted HTML out of the app.

**Longer term (if XSS risk must be reduced further):** move to HttpOnly cookies
for the browser SPA *with* a CSRF token, keep the Bearer path for non-browser
clients, and keep the cookie fallback gated by the Origin/Referer rule. Do this as
one coherent change: half-migrating (cookie auth without CSRF tokens) would be
strictly worse than today.

**Not recommended:** moving the refresh token into web storage (it is currently
HttpOnly-only **[verified]**) or lengthening the access-token lifetime.

---

## Appendix: verification notes

- The 15-minute/7-day defaults come from `backend/src/main/resources/application.yml`
  (`app.jwt.expiration-ms`, `app.jwt.refresh-expiration-ms`) and can be overridden
  via `JWT_EXPIRATION_MS` / `JWT_REFRESH_EXPIRATION_MS` **[verified]**.
- `APP_AUTH_COOKIE_SECURE` defaults to `true` in the prod profile and `false`
  elsewhere **[verified]**.
- Whether the production deployment actually sets `APP_AUTH_COOKIE_SECURE` is a
  deployment concern; the prod profile default is `true` **[unverified for the
  live Render service]**.
