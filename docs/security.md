# MiliConfig — Security

## Backend (Cloudflare Worker)

- **HTTPS only** everywhere; no cleartext in clients (`usesCleartextTraffic=false`, WebView2 https-only
  navigation checks).
- **Admin auth**: username + PBKDF2-SHA256 (100 000 iterations, 16-byte salt, WebCrypto) —
  `pbkdf2$100000$<salt_b64>$<hash_b64>` in `admin_users`. First login migrates
  `ADMIN_INITIAL_PASSWORD` into a hash. Sessions: 256-bit random token, HttpOnly + Secure +
  SameSite=Strict cookie, 12 h expiry, stored server-side (`admin_sessions`), revocable via logout.
- **RBAC**: role `admin` (full) vs `viewer` (read-only) — mutating admin endpoints require `admin`.
- **CSRF**: admin API is same-origin only (no CORS headers) + requires `X-Requested-With: XMLHttpRequest`
  + `Origin` check on mutations.
- **Brute force**: `login_throttle` — 5 failures / 15 min / IP → 429; success resets.
- **Rate limiting**: KV sliding window per IP+route on abuse-sensitive client endpoints
  (`register`, `events/batch`, `notifications/report`); in-memory best-effort fallback if KV unbound.
- **Input validation**: strict enums, semver regex, length caps, JSON size caps (≤100 events/batch,
  ≤256 KB body). Parameterized D1 statements only (no string-built SQL).
- **XSS**: admin SPA ships a strict CSP (`default-src 'self'; script-src 'self'`; no inline handlers);
  server sets `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`.
- **CORS**: client API `*` (no credentials); admin API none.
- **Audit**: every admin mutation → `admin_audit_logs` (actor, action, target, details).
- **Errors**: structured JSON, no stack traces / internals leaked; Worker exceptions caught → 500 generic.
- **No backdoors**: no hidden endpoints, no remote command execution; the Worker only talks to D1/KV and
  the GitFlic API with the secret token.

## Update integrity (spec §8/§13)

- `sha256` recomputed client-side after download; mismatch → abort + `install_failed` report; the
  release never executes. GitFlic's own `hashSha256` (server-side computed) is stored in D1 at sync time.
- Android: APK install only through the user-visible installer dialog (`REQUEST_INSTALL_PACKAGES`
  permission flow) — never silent; signature of the installed package must match the app's signing key
  (Play-protect compliant).
- Portable: staged swap with backup + automatic rollback if the new version fails to start
  (backup restored on next launch).
- Clients verify TLS normally; certificate validation is never disabled.

## WebView & network (spec §3/§4)

- Approved domains only: navigation to non-approved http(s) hosts opens externally; other schemes
  (intent/market/file) blocked or handled by safe handlers.
- **No JavaScript-to-native bridge is exposed to web content at all** (strongest possible restriction;
  the privileged native interfaces are used only by app-internal code).
- DoH proxy: loopback bind only, random port, allowlist per CONNECT target, private/loopback/
  link-local/metadata IP rejection (DNS-rebinding guard), connection cap + timeouts, no TLS
  interception, no root cert installation, stopped on exit. DNS for the DoH endpoint itself bootstraps
  once via the system resolver and is cached (documented in the privacy policy section of the landing
  page FAQ).
- File downloads from the site go through the platform download manager with destination scoping;
  uploads via `onShowFileChooser`/WebView2 file-picker only.

## Secrets handling

`GITFLIC_TOKEN` / `ADMIN_INITIAL_PASSWORD` exist only as Worker secrets / `.dev.vars` (gitignored).
Client binaries contain **no** tokens. Repo `.gitignore` blocks `.dev.vars`, keystores, key material.
