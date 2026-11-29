# MiliConfig — Testing report

Only **actually executed** tests are recorded here (spec §18: never claim tests passed without
executing them). Executed on 2026-11-20 in the Linux sandbox (`/home/z/my-project/MiliConfig`).

## Phase 0 — inspection & architecture

| Check | Result |
|---|---|
| GitFlic API auth (`GET /user/me`, `Authorization: token …`) | PASS — HTTP 200, account `mehdisedighinasab` |
| GitFlic project create (`POST /project`) | PASS — `miliconfig` created (id `e9c360b7-…`) |
| Git push auth (`http.extraHeader=Authorization: token …`) | PASS (verified by real pushes) |
| Target website reachability | PASS — `https://miliconfigpro-6pp.pages.dev/` HTTP 200 |
| Toolchain bootstrap (JDK17 / Android SDK 34 / Gradle 8.7 / .NET 8 / NSIS 3.11) | PASS |
| Logo asset | PLACEHOLDER — no shield logo was supplied; `assets/logo.svg` + generated PNG/ICO use the exact brand palette until the real logo arrives |

## Phase 4 + 5 — backend (Worker + D1) & admin dashboard — executed

`wrangler dev --local` (real Worker runtime + local D1) + `scripts/test_worker.sh` (54 assertions over
the whole contract):

- **Run 1: 51/54.** Found a real bug: `/admin/api/v1/analytics/:channel` → D1 error "wrong number of
  parameter bindings" (unbound `?1/?2` in `versionDistribution`, `admin_api.js`).
- Fix applied → **fresh-database re-run: 54/54 PASSED (0 skipped)**, covering: health; register/re-register
  (clientKey rotation); heartbeat auth (401 wrong key / 403 revoked); config; releases latest/check
  semantics; releases report; idempotent event batches (accepted=2 → duplicates=2); notification
  create/target/report; admin login (403 without X-Requested-With, session cookie, me, logout), login
  throttle (6th bad login → 429), settings GET/PUT with version bump + history + rollback, audit logs,
  system health, users/installations lists + detail, GitFlic sync against the **real** GitFlic API.

## Phase 1 + 3 — Android — executed

JVM self-tests (`android/tests-jvm`, pure-Java cores, JDK 17): **DohSelfTest, IpGuardSelfTest,
ProxySelfTest (real loopback CONNECT tunnel: allowlist pass + 403 non-allowlisted + 403 private-IP +
502 resolver-failure), SemverSelfTest, ChecksumSelfTest — ALL PASS.**

APK build (`scripts/build_android.sh`, manual aapt2+javac+d8+zipalign+apksigner pipeline):

| Artifact | Value |
|---|---|
| `release-out/MiliConfig-1.0.0-debug.apk` | 386 181 bytes |
| SHA-256 | `fe0e5d992553970d8a52847439b0593ffcf4bfcc8261cc5061a4f2609653a640` |
| `apksigner verify` | Verification successful (CN=MiliConfig, O=MiliConfig, C=IR) |
| `aapt dump badging` | `ir.miliconfig.app`, versionName 1.0.0, minSdk 26, targetSdk 34 |

## Phase 2 + 3 — Windows — executed

- `MiliConfig.SelfTest` on Linux: **63/63 PASSED** (semver, IP guard incl. CGNAT/metadata,
  DNS wire roundtrip, domain matcher, settings persistence, **real loopback CONNECT proxy tunnel**,
  **real HTTP download + SHA-256 mismatch abort**).
- `dotnet publish -r win-x64 --self-contained -p:EnableWindowsTargeting=true`: **succeeded, 0 warnings**.
- **NSIS installer built on Linux** (NSIS 3.11 via .deb extraction): `MiliConfig-1.0.0-installer.exe`
  51 858 316 bytes (LZMA, 29.1 % ratio) — installer zip SHA-256
  `8872e39e0efd017b423669791aa09c2ce572d256e5d8128de06a208b6d2c33bf`.
- Portable: `MiliConfig-1.0.0-portable.zip` — 71 573 331 bytes, SHA-256
  `efd71044459afc0ec1590568dac1de153dcfbab13a89343d463ab3d3e084d78d`.
- NSIS path-resolution fix documented: build from a root-level copy of the `.nsi`
  (POSIX makensis resolves relative paths against the script directory).

## Phase 6 + 8 — end-to-end release flow — executed (real GitFlic, all 3 channels)

1. Source committed & pushed to `mehdisedighinasab/miliconfig` (master + tag `v1.0.0`).
2. Release created via official API; artifacts uploaded (multipart → HTTP 200): **APK (386 KB),
   portable zip (71.5 MB), installer zip (51.8 MB)** — release uuid `e306946a-…`.
3. `POST /admin/api/v1/gitflic/sync` → `{"ok":true,"synced":3,"channels":{"apk":"1.0.0","installer":"1.0.0","portable":"1.0.0"}}`.
4. `GET /api/v1/releases/latest` per channel returns **v1.0.0 with GitFlic-computed SHA-256 identical
   to local computation** for all three artifacts.
5. `GET /api/v1/releases/check?…version=0.9.9` → `updateAvailable:true, latest:1.0.0`.

## Cloudflare production deployment — executed

The supplied `cfut_…` token **is a valid Cloudflare API token** (`/user/tokens/verify` → `active`),
account `2383073090cac7881ce614ce42f47146`:

- `wrangler d1 create miliconfig-db` → id `ccc370b6-4d10-4592-924c-f72541f02bd9` (migration applied).
- KV namespace `RATE_LIMIT` created (`88aabf6ba7814ecb930dfd0d09a2df11`).
- `wrangler deploy` → worker `mili` at
  **https://mili.ewfewfewfewfewfewfe.workers.dev** (assets + D1 + KV bindings).
- Secrets `GITFLIC_TOKEN`, `ADMIN_INITIAL_PASSWORD` set via `wrangler secret put` (stdin, never CLI).
- Production D1 synced: all three release channels live with real SHA-256s (verified via
  `releases/latest` above, HTTP 200).
- Transient note: immediately after first deploy the workers.dev route returned `error 1042` /
  `10007` — resolved after redeploy with `workers_dev = true` (route propagation).

## Admin dashboard & landing — executed in a real browser (headless Chromium)

- `https://…workers.dev/admin/` — Persian RTL login rendered; real login with the seeded admin
  credentials **succeeded** (session cookie), sidebar with all 15 routes, overview/releases/analytics/
  health pages rendered against production D1. Screenshots: `download/MiliConfig/ui-screenshots/`.
- Landing page (local static server, `config.js` pointing at the production API): Persian RTL hero +
  features rendered, platform-detection message shown, download cards wired to the live API.
- Verifications: CSP meta present, no inline handlers, no eval; `/admin/api/v1/*` 403 without
  `X-Requested-With`; session cookie HttpOnly/SameSite=Strict.

## Known limits / not yet verified

- No Android emulator / Windows runtime in this sandbox: client **runtime** behavior (splash
  animation, WebView proxy on-device, toast UI, self-update swap) is compile- + self-test-verified
  only; on-device checklist remains.
- FCM: not configured (no Firebase credentials) → in-app polling notifications implemented and
  tested at API level; FCM enablement documented as optional.
- Release signing keys delivered in `download/MiliConfig/release-keys/` (must sign every future APK).
- Worker observability/logpush not enabled (optional, via dashboard).

### Direct worker downloads (executed 2026-11-20)

- `HEAD /api/v1/releases/download?…` → 200 with `content-length` matching the release size and
  `content-disposition: attachment; filename="MiliConfig-1.0.0-debug.apk"`.
- Full GET downloads through the worker verified byte-for-byte against the D1 SHA-256 values:
  apk 386 181 B ✓, installer 51 825 584 B ✓, portable 71 573 331 B ✓.
- `latest`/`check` hand out the worker download URL; landing buttons verified live to point at
  `https://mili.ewfewfewfewfewfewfe.workers.dev/api/v1/releases/download?…`.
