# MiliConfig — Deployment

## 1. Local development (no Cloudflare account needed)

```bash
cd cloudflare/worker
npm install                      # wrangler only (dev dependency)
cp .dev.vars.example .dev.vars   # then fill real values locally (gitignored)
npx wrangler dev --local --port 8787     # local D1 + local KV are provisioned automatically
bash scripts/test_worker.sh              # integration suite against http://127.0.0.1:8787
```

`.dev.vars` keys: `GITFLIC_TOKEN` (GitFlic API token — release sync), `ADMIN_INITIAL_PASSWORD`
(initial admin password; migrated to a PBKDF2 hash in D1 on first login), optional
`GITFLIC_PROJECT` (default `mehdisedighinasab/miliconfig`).

## 2. Cloudflare deployment — EXECUTED (2026-11-20)

The supplied `cfut_…` token turned out to be a valid **API token** (`/user/tokens/verify` → active)
and the full deployment was performed:

- Worker `miliconfig-api` → **https://mili.ewfewfewfewfewfewfe.workers.dev**
- D1 `miliconfig-db` (id `ccc370b6-4d10-4592-924c-f72541f02bd9`, migration applied)
- KV `RATE_LIMIT` (id `88aabf6ba7814ecb930dfd0d09a2df11`)
- Secrets `GITFLIC_TOKEN` / `ADMIN_INITIAL_PASSWORD` set via `wrangler secret put` (stdin)
- Production D1 already synced with the real v1.0.0 release (3 channels, real SHA-256s)

To redeploy after changes: `export CLOUDFLARE_API_TOKEN=… CLOUDFLARE_ACCOUNT_ID=9368e581f5bef2ea3cee51eb6f12632f`
then `bash cloudflare/scripts/deploy.sh`. Original instructions (for a fresh account) follow.

Needed permissions on the API token: **Workers Scripts:Edit**, **D1:Edit**, **KV Storage:Edit**.
`cfut_…` tunnel tokens cannot deploy Workers.

```bash
cd cloudflare/worker
export CLOUDFLARE_API_TOKEN=…    # from Cloudflare dashboard → My Profile → API Tokens
export CLOUDFLARE_ACCOUNT_ID=…   # account id (32 hex)
bash ../scripts/deploy.sh
```

`deploy.sh` performs: `wrangler d1 create miliconfig-db` → `wrangler kv namespace create RATE_LIMIT` →
inject real ids into `wrangler.toml` → `wrangler d1 execute miliconfig-db --remote --file ../migrations/0001_init.sql`
→ `wrangler deploy` → `wrangler secret put GITFLIC_TOKEN` / `ADMIN_INITIAL_PASSWORD` (interactive,
values never passed on a command line). Output: the Workers URL, e.g.
`https://miliconfig-api.<subdomain>.workers.dev` — this is the `API_BASE` used by the clients.

## 3. Landing page (Cloudflare Pages)

Dashboard → Workers & Pages → Create → Pages → Upload assets (or `wrangler pages deploy landing/`).
Set the API base in `landing/assets/config.js` to the Workers URL from step 2. Custom domain optional.

## 4. GitFlic releases

`bash scripts/publish_release.sh <version> <apk> <portable.zip> [installer.zip]`:
1. `git tag v<version>` + push tag.
2. Create release via `POST https://api.gitflic.ru/project/mehdisedighinasab/miliconfig/release`
   (body: `title, description(release notes), tagName, preRelease:false`).
3. Upload artifacts via multipart `POST …/release/{releaseUuid}/file` (field name `files`).
4. Trigger `POST /admin/api/v1/gitflic/sync` so D1 gets the metadata incl. GitFlic-computed `sha256`.

Required token scopes for the release token: `PROJECT_READ`, `PROJECT_WRITE` (already verified working).

## 5. Environment / secret inventory

| Where | Name | Storage |
|---|---|---|
| Worker secret | `GITFLIC_TOKEN` | `wrangler secret put` (never in source/D1/clients) |
| Worker secret | `ADMIN_INITIAL_PASSWORD` | `wrangler secret put` |
| Worker binding | `DB` (D1) | `wrangler.toml` |
| Worker binding | `RATE_LIMIT` (KV) | `wrangler.toml` (optional; graceful fallback) |
| Client builds | `API_BASE_DEFAULT` | build script argument (Android `Constants.java`, Windows `Core/AppConfig.cs`) |

## 6. Backup & recovery

Weekly + pre-release: `wrangler d1 export miliconfig-db --remote --output backup-$(date +%F).sql`.
Recovery: recreate DB, apply `0001_init.sql`, re-import rows (`wrangler d1 execute --file backup.sql`).
D1 exports are the authoritative backup; Worker code is in Git (GitFlic).

## 3. Account migration (2026-11-20, later same day)

The Cloudflare account was replaced. Re-deployment was performed on the new account
(`9368e581f5bef2ea3cee51eb6f12632f`, workers.dev subdomain `ewfewfewfewfewfewfe`):

- Worker renamed per request: **`mili`** → the public URL is now
  `https://mili.ewfewfewfewfewfewfe.workers.dev` (the `mili` subdomain itself is globally taken on
  workers.dev, error 10031, so the worker NAME carries the requested "mili" branding).
- New D1 `miliconfig-db` + new KV `RATE_LIMIT` were created, migration applied, secrets re-set.
- Fresh D1 synced from GitFlic: all three channels at 1.0.0 with real SHA-256s.
- The old worker on the previous account is now orphaned (its token no longer held) — it can be
  deleted from the old Cloudflare dashboard.
- Deploy command: `bash scripts/deploy_cf2.sh` (reads `.secrets/cf_api_token` + `.cache/cf_account_id.txt`).

## 4. Landing page served by the worker (root URL)

Since version `8fa115ba` the worker's root (`/`) serves the full Persian landing page instead of
the plain API placeholder: `cloudflare/worker/public/index.html` is a copy of `landing/index.html`
and `landing/assets/*` is copied to `cloudflare/worker/public/assets/*`. The deployed
`public/assets/config.js` uses a same-origin `MILICONFIG_API_BASE = ""` (works on any URL the
worker is served from); the standalone `landing/assets/config.js` in the repo keeps the absolute
worker URL for local preview. `/admin/` and `/api/v1/*` are unaffected
(`run_worker_first` covers the API routes).
