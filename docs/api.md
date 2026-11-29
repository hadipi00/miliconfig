# MiliConfig — API Contract v1 (single source of truth)

All bodies are JSON, all timestamps are **epoch milliseconds**. Versions are `MAJOR.MINOR.PATCH`.
Errors: `{"error": {"code": "...", "message": "..."}}` with proper HTTP status
(400 invalid_input, 401 unauthorized, 403 forbidden, 404 not_found, 409 conflict, 429 rate_limited, 500 internal).

Client endpoints require a valid `(installationId, clientKey)` pair — `clientKey` is returned by
`register`, stored hashed (SHA-256) server-side. **Never expose `clientKey` in logs.**

## Public client API — `/api/v1`

### GET /api/v1/health
→ `200 {"ok":true,"service":"miliconfig-api","time":<ms>}`

### POST /api/v1/installations/register
Request:
```json
{"installationId":"uuid4","userId":"uuid4","platform":"android|windows",
 "distributionType":"apk|installer|portable","appVersion":"1.0.0",
 "deviceLabel":"optional ≤64 chars","notificationPermission":"granted|denied|unknown"}
```
→ `201 {"ok":true,"clientKey":"<64 hex>","serverTime":ms}`
Re-registration with the same `installationId` → `200` (rotates `clientKey`, updates fields).
Creates/updates the `users` row for `userId` too.

### POST /api/v1/installations/heartbeat
`{"installationId","clientKey","appVersion"}` →
`200 {"ok":true,"maintenanceMode":false,"forceUpdate":false,"minVersion":"1.0.0","latestVersion":"2.0.0"}`
Updates `last_seen_at`, `current_version`, `last_update_check_at`. Revoked installation → `403`.

### GET /api/v1/config?platform=android&version=1.0.0
→ `200` (subset of admin settings, safe for clients):
```json
{"websiteUrl":"https://miliconfigpro-6pp.pages.dev/","approvedDomains":["miliconfigpro-6pp.pages.dev"],
 "minVersions":{"android":"1.0.0","windows":"1.0.0"},"updateEnforcement":false,"maintenanceMode":false,
 "updateCheckIntervalMin":360,"announcement":null,
 "landingUrl":"https://…/","downloadPageUrl":"https://…/"}
```

### GET /api/v1/releases/latest?platform=windows&distributionType=installer
→ `200 {"version":"2.0.0","releaseNotes":"…","downloadUrl":"https://gitflic.ru/…","fileName":"…",
        "fileSize":123456,"sha256":"…","signature":"unsigned","minimumVersion":"1.0.0",
        "mandatory":false,"releaseId":7,"publishedAt":ms}` or `404 {"error":{"code":"no_release"}}`

### GET /api/v1/releases/check?platform=&distributionType=&version=
→ `200 {"updateAvailable":bool,"currentVersion":"1.0.0", ...same release fields as above or null}`

### POST /api/v1/releases/report
`{"installationId","clientKey","releaseId":7,"platform","distributionType","version","event":
  "download_started|download_completed|install_verified|install_failed|startup_ok","detail":"optional"}`
→ `200 {"ok":true}` (appends `application_events` rows of type `update_*`)

### GET /api/v1/notifications?installationId=&clientKey=&platform=android
→ `200 {"notifications":[{"id":3,"title":"…","message":"…","type":"general|new_version|important_update|maintenance|outage|custom","destinationUrl":"https://…","priority":"normal|high","createdAt":ms}]}`
(targets: platform match or `all`; target_version `all`/exact/`<=x.y.z` prefixes; not expired; status `active`)

### POST /api/v1/notifications/report
`{"installationId","clientKey","notificationId":3,"status":"delivered|read|clicked"}` → `200 {"ok":true}`
(upserts `notification_deliveries`)

### POST /api/v1/events/batch
```json
{"installationId":"…","clientKey":"…","events":[
  {"eventId":"uuid4","type":"first_launch|launch|session_end|version_changed|update_check|website_load_ok|website_load_fail|notification_received|notification_clicked",
   "version":"1.0.0","ts":ms,"metadata":{}}]}
```
→ `200 {"ok":true,"accepted":n,"duplicates":m}` (idempotent via unique `event_id`; max 100 events/request)

## Admin API — `/admin/api/v1` (session cookie, same-origin only)

Auth: `POST /auth/login {"username","password"}` → `200 {"ok":true,"role":"admin"}` + HttpOnly `Secure`
`SameSite=Strict` cookie `mc_admin_session` (256-bit token, 12 h). 5 failed attempts / 15 min / IP → 429.
All admin requests must send header `X-Requested-With: XMLHttpRequest` (CSRF defense) — the SPA does.
`POST /auth/logout`; `GET /auth/me → {"username","role"}`.

- `GET /stats/overview?range=today|yesterday|7d|30d|90d|6m|12m|all`
  → `{installationsTotal,usersTotal,byPlatform:{android,windowsInstaller,windowsPortable},
      dau,wau,mau,newUsers,returningUsers,launchesTotal,
      activeVersions:[{version,count}],outdatedCount,latestReleases:[{version,platform,distributionType,publishedAt}],
      notificationStats:{sent,delivered,read},health:{db:"ok"}}`
- `GET /users?query=&status=&page=&pageSize=` → `{total,page,pageSize,items:[{id,anonymousUserId,createdAt,lastActiveAt,status,installationsCount}]}`
- `POST /users/:id/status {"status":"active|blocked"}`
- `GET /installations?query=&platform=&distributionType=&version=&status=&page=&pageSize=` → `{total,page,pageSize,items:[…]}`
- `GET /installations/:id` → `{installation, user, events:[latest 100], deliveries:[…]}`
- `POST /installations/:id/status {"status":"active|revoked"}`
- `GET /analytics/:channel?range=` (`channel` = `android|installer|portable`)
  → `{dauSeries:[{date:"YYYY-MM-DD",count}],newSeries:[…],versionDistribution:[{version,count}],
      retention:{d1,d7,d30},launchesTotal,updateChecks,updateDownloads}`
- `GET /releases?page=` → `{total,items:[…]}`; `POST /releases {platform,distributionType,version,releaseNotes,downloadUrl,fileName,fileSize,sha256,minimumVersion,mandatory,status}` (manual registration fallback, spec §9)
- `PUT /releases/:id {"status":"draft|published|archived","mandatory"?:bool}`
- `POST /gitflic/sync` → `{ok:true,synced:n,channels:{android:"2.0.0",installer:"2.0.0",portable:"2.0.0"},detail}`
- `GET /notifications?page=` → list; `POST /notifications {title,message,notificationType,targetPlatform,targetVersion,destinationUrl,scheduledAt?,expiresAt?,priority}` → `{ok,id}`
- `POST /notifications/:id/cancel`
- `GET /settings` → `{settings:{key:{value,version}},keys:[…]}`; `PUT /settings/:key {"value":{},"note":""}` (bumps version, writes history)
- `GET /settings/:key/history` → `[{version,value,changedAt,changedBy,note}]`
- `POST /settings/:key/rollback {"version":n}`
- `GET /audit-logs?page=&action=` → `{total,items:[{id,adminId,action,target,details,createdAt}]}`
- `GET /system/health` → `{db:"ok",kv:"ok|unbound",gitflicToken:"ok|missing|invalid",time}`

## Settings keys (`application_settings`, JSON values)

`websiteUrl`, `approvedDomains` `[…]`, `minVersions` `{android,windows}`, `updateEnforcement` bool,
`maintenanceMode` bool, `updateCheckIntervalMin` int, `announcement` `{title,message}|null`,
`landingUrl`, `downloadPageUrl`, `gitflicProject` `"owner/alias"`,
`retentionDays` int.

## CORS & security headers

Client API: `Access-Control-Allow-Origin: *` (no credentials, JSON only), methods GET/POST.
Admin API: **no CORS headers** (same-origin only) + `X-Requested-With` check.
Every response: `X-Content-Type-Options: nosniff`, `Content-Security-Policy` on HTML from assets,
`Referrer-Policy: no-referrer`. Rate limits: `events/batch` ≤60/min/IP, register ≤10/min/IP
(KV sliding window; in-memory best-effort fallback when KV unbound).

## Conventions for all MiliConfig components

- API base URL is **configuration**, never hardcoded per environment: Android/Windows read it from
  local settings seeded with a build-time default (`API_BASE_DEFAULT`); landing page reads
  `landing/assets/config.js`.
- Clients never receive or send GitFlic tokens; release downloads use public GitFlic URLs.

## Direct downloads through the worker (`/api/v1/releases/download`)

Since 2026-11-20 the worker serves release files itself:

- `GET /api/v1/releases/download?platform=…&distributionType=…` (HEAD supported) streams the
  latest published file for the channel with `Content-Disposition: attachment` and a proper
  `Content-Type` (apk/zip/exe). The bytes are fetched server-side from the GitFlic release API
  using the `GITFLIC_TOKEN` secret and piped through without buffering — the token never leaves
  the worker.
- `latest` / `check` responses now return this worker URL in `downloadUrl`; the upstream link is
  kept in the extra `sourceUrl` field. The landing buttons and the Windows/Android updaters
  therefore download directly from the worker without any client-side change.
- Errors: `404 no_release` / `no_file`, `502 upstream_error`, `429 rate_limited` (30/min/IP).
