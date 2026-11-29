# MiliConfig — Architecture (Phase 0)

## 1. Overview

Three independent client shells (Android, Windows Installer, Windows Portable) open the existing website
`https://miliconfigpro-6pp.pages.dev/` in a native WebView and talk to one centralized **Cloudflare Worker**
backend (`/api/v1/*`) which stores everything in **Cloudflare D1**. Administrators use a private SPA at
`/admin/` (served by the same Worker). Releases are published on **GitFlic**; the Worker synchronizes
release metadata into D1, clients check updates through the API and download artifacts directly from
GitFlic public release URLs (no tokens in clients).

```
Android (Java/WebView) ─┐
Windows Installer (WPF) ─┼──▶ Cloudflare Worker  ──▶ D1 (installations, users, events,
Windows Portable  (WPF) ─┘         │  ▲                    releases, notifications, settings,
        │  update download         │  │ sync              audit, admin sessions)
        └──────────────────────────┘  │
                                 api.gitflic.ru (release metadata; token = Worker secret)
```

## 2. Technology choices and reasons

| Decision | Choice | Reason |
|---|---|---|
| Android language | **Java** (Gradle project, Android-Studio compatible) | Kotlin is preferred per spec, but the only reproducible on-Linux build pipeline (no Android Studio/Gradle daemon) proven in this environment (user's `jasaz` project) is Java + manual toolchain (`aapt2 + javac + d8 + apksigner`). Sources compile identically under Gradle in Android Studio. Migration path to Kotlin is mechanical. |
| WebView proxy API (Android) | `androidx.webkit` `ProxyController` (`setProxyOverride`) | The only official WebView API for per-app proxy rules; vendored AARs (`webkit-1.11.0`, `core-1.1.0`, `annotation-1.2.0`) from Google Maven, same as the proven jasaz pipeline. |
| Windows stack | **C# .NET 8 WPF** (spec-preferred) split as `MiliConfig.Core` (plain `net8.0` classlib — Linux-runnable for self-tests), `MiliConfig.App` (WPF shell) and `MiliConfig.SelfTest` (console, runs on Linux) | Keeps the cross-compile (`dotnet publish -r win-x64 -p:EnableWindowsTargeting=true`) verifiable on Linux and the Core logic unit-testable; `Core/ Proxy/ Updater/ Notifications/` live inside Core per spec §17. |
| Windows installer | NSIS (`.nsi` script) | Proven in jasaz; produces standard installer with shortcuts + uninstaller. Portable edition is a zip of the same publish output — one core, two channels (spec §2). |
| Backend | Cloudflare Worker ES modules, **no build step** | Directly runnable by `wrangler dev --local` for real integration tests without any Cloudflare account; deployment needs only `wrangler deploy`. |
| Admin UI | Vanilla JS SPA served via Workers Static Assets | No framework/npm build on the serving path; CSP-safe; same-origin calls to `/admin/api/v1`. |
| Notifications | Pull-based (in-app polling) + Windows Toast + Android NotificationManager; **FCM integration documented as optional** (disabled until Firebase credentials exist) | Spec §7: "Do not assume that notifications work without valid Firebase credentials." Polling works with zero credentials and is testable end-to-end now. |
| DoH endpoint | `https://d.adguard-dns.com/dns-query` (RFC 8484, `application/dns-message`) | Spec §4 requirement. |

## 3. DoH networking subsystem (spec §4)

Scope: **only** traffic to the approved website domains inside the app WebView. No device-wide DNS, no VPN,
no TLS interception, no root certificates.

```
WebView ── CONNECT host:443 ──▶ Local loopback proxy (127.0.0.1, random port)
                                   1. allowlist check (host must be an approved domain)
                                   2. DoH resolve via AdGuard endpoint (cached, TTL)
                                   3. IP guard: reject private/loopback/link-local/metadata IPs
                                      (DNS-rebinding protection)
                                   4. blind TCP tunnel to resolved IP:443 (end-to-end TLS intact)
```

- **Android**: `ProxyConfig` rules route only approved domains to `PROXY 127.0.0.1:port` (no DIRECT fallback
  for those domains → no DNS leak), all other domains `DIRECT`. Bootstrap: the DoH endpoint's own IP is
  resolved once via the system resolver and cached (documented in the privacy policy).
- **Windows**: `CoreWebView2EnvironmentOptions.AdditionalBrowserArguments` `--proxy-server=http://127.0.0.1:port`
  for the WebView2 environment; the proxy itself enforces the allowlist for every CONNECT target.
- Failure handling: DoH unavailable → site load fails → professional retry/offline screen (no silent
  fallback to system DNS for approved domains → no leak). Proxy lifecycle: started after splash
  initialization, stopped on app exit. Limits: connection cap, per-connection timeout, resolution cache.

## 4. Update system (spec §8)

Release channels: `android` (platform=android, distribution=apk), `windows-installer`, `windows-portable`.

1. Admin (or `scripts/publish_release.sh`) creates a GitFlic release and uploads artifacts
   (`MiliConfig-<version>.apk`, `MiliConfig-<version>-portable.zip`, `MiliConfig-<version>-installer.zip`
   — GitFlic requires the `.exe` installer to be wrapped in a zip, same as jasaz).
2. `POST /admin/api/v1/gitflic/sync` pulls `/project/{owner}/{alias}/release/latest` (+ list) via
   `Authorization: token $GITFLIC_TOKEN` (Worker secret), maps artifacts by filename to channels, and
   upserts rows into the `releases` table **including the GitFlic-provided `hashSha256`**.
3. Clients call `GET /api/v1/releases/check`; on update they download the official GitFlic URL,
   verify SHA-256 (recomputed locally, never trusted from the response alone), then:
   - Android: user-consented package install flow (`REQUEST_INSTALL_PACKAGES`), app data preserved.
   - Installer channel: runs the installer (NSIS `/S`) which replaces the app and preserves
     `%APPDATA%\MiliConfig`.
   - Portable: self-update — download zip → verify → extract to staging → spawn self with
     `--apply-update` → wait for parent exit → swap files (backup kept) → restart; settings live in
     `%APPDATA%\MiliConfig`, outside the replaceable directory (spec §8).
   - Never executes an unverified update (checksum mismatch → abort + report `install_failed`).
   - "install_verified" is only reported when verifiable (Android: package manager confirms;
     portable: staged swap completed; installer: installer exit code 0). Spec §6D compliance.

## 5. Identity & privacy model (spec §6B/C)

- `installation_id`: random UUID generated per install (stable per device-installation).
- `user_id`: random anonymous UUID stable across installations of the same person — links installs to a
  person **without any PII**. Unique users ≠ installations; analytics distinguish them (§6C).
- No IMEI/MAC/serial; optional device label only if the user sets it (≤64 chars, free text).
- Events carry idempotency keys (`event_id` UUID) and may be queued offline then batch-synced.

## 6. Backend structure (cloudflare/worker)

| File | Role |
|---|---|
| `src/index.js` | router, security headers, CORS, rate limiting entry, assets fallback |
| `src/store.js` | D1 schema ensure (mirrors migrations), settings get/set with version history, audit helper |
| `src/api.js` | public client endpoints (`/api/v1/*`) |
| `src/admin_api.js` | admin endpoints (`/admin/api/v1/*`), PBKDF2 auth, sessions, RBAC |
| `src/gitflic.js` | GitFlic release sync client (token from secret) |
| `src/util.js` | JSON replies, semver compare, validation, rate limiter |
| `public/` | static assets (admin SPA under `public/admin/`, info page at root) |

`wrangler.toml` binds `DB` (D1) and optional `RATE_LIMIT` (KV); secrets `GITFLIC_TOKEN`,
`ADMIN_INITIAL_PASSWORD` are set via `wrangler secret put` / `.dev.vars` (never in source).

## 7. Deployment flow

`cloudflare/scripts/deploy.sh`: create D1 + KV → apply migrations → inject real ids into `wrangler.toml` →
`wrangler deploy` → `wrangler secret put`. Landing page deploys separately to Cloudflare Pages
(`landing/`). See `docs/deployment.md`.

## 8. Phase plan (spec §15) → mapping

Phase 0 = this document + schema + API contract. Phase 1 = `android/`. Phase 2 = `windows/`.
Phase 3 = DoH code inside both clients + self-tests. Phase 4 = `cloudflare/`. Phase 5 = admin SPA.
Phase 6 = release sync + updaters. Phase 7 = notification flows. Phase 8 = `landing/`.
Phase 9 = `scripts/test_worker.sh` + builds + `docs/testing.md` report.
