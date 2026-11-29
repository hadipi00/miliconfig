# MiliConfig — Database (Cloudflare D1 / SQLite)

Authoritative schema: `cloudflare/migrations/0001_init.sql` (plain SQL, applied with
`wrangler d1 execute --file`). The Worker also runs the same statements idempotently on cold start
(`store.js ensureSchema`) so a fresh environment never serves 500s before migrations are applied.

Conventions: UTC epoch-ms integers for all timestamps; UUIDs as TEXT; JSON payloads as TEXT;
`CHECK` constraints for enums; FKs with `ON DELETE CASCADE` where a child row is meaningless alone.

## Tables (spec §11 names preserved exactly)

| Table | Purpose | Key constraints |
|---|---|---|
| `users` | one anonymous person (`anonymous_user_id` UUID) | unique `anonymous_user_id` |
| `installations` | one app installation (device) | unique `installation_id`; `user_id` FK→users; `client_key_hash` SHA-256; status `active/revoked/blocked`; `notification_permission` |
| `application_events` | telemetry, idempotent | unique `event_id`; FK installation; indexes `(installation_id,created_at)`, `(event_type,created_at)`, `created_at` |
| `releases` | release metadata per channel | unique `(platform,distribution_type,version)`; `sha256`, `download_url`, `mandatory`, `status draft/published/archived`; `gitflic_release_id`,`gitflic_file_uuid` |
| `notifications` | admin notifications + scheduling | type/platform enums; status `draft/scheduled/active/cancelled/expired`; `target_version` (`all`/exact/`<=x.y.z`) |
| `notification_deliveries` | per-installation delivery/read tracking | unique `(notification_id,installation_id)`; FK cascade |
| `application_settings` | current value per key + version counter | unique `setting_key` |
| `application_settings_history` | every change (`version`,`value`,`changed_by`,`note`) → rollback support | indexed `(setting_key,version)` |
| `admin_users` | dashboard operators | unique `username`; PBKDF2 hash; role `admin/viewer` |
| `admin_audit_logs` | every admin action | indexed `created_at` |
| `admin_sessions` | session tokens | unique token; `expires_at` |
| `login_throttle` | login brute-force protection | per-IP fail counter window |

## Derived analytics — no aggregation tables

DAU/WAU/MAU, new/returning, retention D1/D7/D30, version distribution are computed by SQL
`COUNT(DISTINCT …)` / `GROUP BY` over `application_events` + `installations` using the indexes above.
At the intended scale (single product) this stays well inside D1 limits and cannot drift from raw data
(spec §6A: "Charts must use real database information; never display fabricated statistics").

## Migration & backup strategy

- `wrangler d1 execute DB --file migrations/0001_init.sql --remote` (deploy.sh automates).
- Future schema changes = new migration file `0002_*.sql`, never edit applied ones.
- Backup: `wrangler d1 export DB --remote --output backup-YYYYMMDD.sql` (documented in
  deployment.md; recommend weekly + before each release sync).
- Secrets/tokens are **never** stored in D1 (spec §11): GitFlic token = Worker secret; client keys are
  stored only as SHA-256 hashes; admin passwords only as PBKDF2-SHA256 hashes
  (`pbkdf2$<iterations>$<salt_b64>$<hash_b64>`).
