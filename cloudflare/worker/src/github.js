// MiliConfig worker — GitHub release sync + admin-panel site push.
// The token lives only in the GITHUB_TOKEN secret; it is never logged or
// echoed in responses.
import { SEMVER_RE } from './util.js';
import { getSetting } from './store.js';
import { mapChannel } from './gitflic.js';

const GITHUB_API = 'https://api.github.com';
const UA = 'miliconfig-worker';

export class GithubError extends Error {}

// "owner/repo" -> { owner, name }; anything else -> null.
export function parseRepo(repo) {
  const s = String(repo || '').trim();
  const m = s.match(/^([A-Za-z0-9._-]+)\/([A-Za-z0-9._-]+)$/);
  if (!m) return null;
  return { owner: m[1], name: m[2] };
}

function ghHeaders(env) {
  if (!env.GITHUB_TOKEN) throw new GithubError('missing_token');
  return {
    Authorization: `Bearer ${env.GITHUB_TOKEN}`,
    Accept: 'application/vnd.github+json',
    'X-GitHub-Api-Version': '2022-11-28',
    'User-Agent': UA,
  };
}

// GitHub timestamps may arrive as epoch seconds, epoch ms or ISO strings.
function toEpochMs(v) {
  if (v === undefined || v === null || v === '') return null;
  if (typeof v === 'number' && Number.isFinite(v)) return v > 1e12 ? Math.round(v) : Math.round(v * 1000);
  const s = String(v).trim();
  if (/^\d{10}$/.test(s)) return Number(s) * 1000;
  if (/^\d{12,}$/.test(s)) return Number(s);
  const t = Date.parse(s);
  return Number.isNaN(t) ? null : t;
}

// Channel mapping for GitHub assets: same rules as GitFlic (mapChannel) plus
// the newer Windows layout — the NSIS installer ships as MiliConfig-vN.exe
// (single-file build), so any non-portable .exe maps to the installer channel.
function githubMapChannel(fileName) {
  const n = String(fileName || '').toLowerCase();
  if (n.endsWith('.exe') && !n.includes('portable')) return { platform: 'windows', distributionType: 'installer' };
  return mapChannel(fileName);
}

// Pulls up to 10 releases from the configured GitHub repo and UPSERTs every
// mappable asset into `releases` keyed by UNIQUE(platform, distribution_type,
// version) — same contract as the GitFlic sync (github ids reuse the
// gitflic_release_id / gitflic_file_uuid columns so no schema change is needed).
export async function syncGithubReleases(env) {
  const repo = parseRepo(await getSetting(env, 'githubRepo'));
  if (!repo) throw new GithubError('missing_repo');
  const headers = ghHeaders(env);
  const res = await fetch(
    `${GITHUB_API}/repos/${encodeURIComponent(repo.owner)}/${encodeURIComponent(repo.name)}/releases?per_page=10`,
    { headers }
  );
  if (res.status === 404) throw new GithubError('repo_not_found');
  if (!res.ok) throw new GithubError(`github_http_${res.status}`);
  const data = await res.json().catch(() => null);
  if (!Array.isArray(data)) throw new GithubError('github_bad_payload');

  const now = Date.now();
  const channels = { android: null, installer: null, portable: null };
  let synced = 0;

  for (const rel of data) {
    if (!rel || typeof rel !== 'object') continue;
    const version = String(rel.tag_name || '').replace(/^v/i, '').trim();
    if (!SEMVER_RE.test(version)) continue;
    const releaseId = rel.id !== undefined && rel.id !== null ? String(rel.id) : null;
    if (!releaseId) continue;
    const notes = typeof rel.body === 'string' ? rel.body : '';
    const publishedAt = toEpochMs(rel.published_at !== undefined ? rel.published_at : rel.created_at) || now;

    const files = Array.isArray(rel.assets) ? rel.assets : [];
    for (const f of files) {
      if (!f || typeof f !== 'object') continue;
      if (f.state && f.state !== 'uploaded') continue;
      const name = String(f.name || '');
      const channel = githubMapChannel(name);
      if (!channel) continue;
      const downloadUrl = typeof f.browser_download_url === 'string' ? f.browser_download_url : '';
      if (!downloadUrl) continue;
      // Newer GitHub release assets expose a "digest" field ("sha256:<hex>").
      const digest = typeof f.digest === 'string' && f.digest.startsWith('sha256:') ? f.digest.slice(7).toLowerCase() : null;
      const fileSize = Number(f.size) > 0 ? Math.trunc(Number(f.size)) : null;
      const assetId = f.id !== undefined && f.id !== null ? String(f.id) : name;

      await env.DB.prepare(
        `INSERT INTO releases
           (product, platform, distribution_type, version, release_notes, download_url, file_name,
            file_size, sha256, signature, minimum_version, mandatory, status,
            gitflic_release_id, gitflic_file_uuid, published_at, created_at, updated_at)
         VALUES ('miliconfig', ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'unsigned', NULL, 0, 'published',
                 ?9, ?10, ?11, ?12, ?12)
         ON CONFLICT(platform, distribution_type, version) DO UPDATE SET
           release_notes = excluded.release_notes,
           download_url = excluded.download_url,
           file_name = excluded.file_name,
           file_size = excluded.file_size,
           sha256 = excluded.sha256,
           status = 'published',
           gitflic_release_id = excluded.gitflic_release_id,
           gitflic_file_uuid = excluded.gitflic_file_uuid,
           published_at = excluded.published_at,
           updated_at = excluded.updated_at`
      )
        .bind(
          channel.platform,
          channel.distributionType,
          version,
          notes,
          downloadUrl,
          name,
          fileSize,
          digest,
          releaseId,
          assetId,
          publishedAt,
          now
        )
        .run();
      synced++;
      channels[channel.distributionType] = version;
    }
  }

  return { synced, channels, repo: `${repo.owner}/${repo.name}` };
}

// 'ok' | 'invalid' | 'missing' — verified against GET /user.
// The token value itself is never logged or returned.
export async function githubTokenStatus(env) {
  if (!env.GITHUB_TOKEN) return 'missing';
  try {
    const res = await fetch(`${GITHUB_API}/user`, { headers: ghHeaders(env) });
    return res.ok ? 'ok' : 'invalid';
  } catch {
    return 'invalid';
  }
}

// ---- admin-panel site push -------------------------------------------------
// Pushes the full Pages bundle to the repo's docs/ folder so GitHub Pages
// (branch: main, folder: /docs) serves:
//   /                          -> download landing (public/index.html + assets)
//   /<ADMIN_SITE_PATH>/        -> the admin SPA at a secret unlinked path
// The SPA talks to the worker's admin API cross-origin; the Pages origin must
// be listed in the adminPanelOrigins setting (the session rides the
// Authorization header, so third-party cookie blocking cannot break it).
const ADMIN_SITE_PATH = '/xny7sprpqpjyb5p714iv302r9r49v69ngt1awotp';
const SITE_WORKER_ORIGIN = 'https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev';

const SITE_404 = `<!DOCTYPE html><html dir="rtl" lang="fa"><head><meta charset="utf-8">`
  + `<meta name="viewport" content="width=device-width, initial-scale=1">`
  + `<title>یافت نشد — MiliConfig</title>`
  + `<meta http-equiv="refresh" content="2; url=/miliconfig/">`
  + `</head><body style="font-family:system-ui,sans-serif;max-width:42ch;margin:30vh auto;text-align:center;line-height:1.9">`
  + `<p>صفحهٔ مورد نظر یافت نشد — به صفحهٔ دانلود منتقل می‌شوید…</p>`
  + `<p><a href="/miliconfig/">دانلود MiliConfig</a></p></body></html>\n`;

// asset: null -> contentOverride is pushed as-is (inline-generated files).
const SITE_FILES = [
  { asset: '/index.html', path: 'docs/index.html' },
  { asset: '/assets/style.css', path: 'docs/assets/style.css' },
  { asset: '/assets/app.js', path: 'docs/assets/app.js' },
  // The Pages copy must point its API fallback at the worker origin.
  { asset: '/assets/config.js', path: 'docs/assets/config.js',
    contentOverride: `window.MILICONFIG_API_BASE = "${SITE_WORKER_ORIGIN}";\n` },
  { asset: '/assets/logo-192.png', path: 'docs/assets/logo-192.png' },
  { asset: '/assets/logo.svg', path: 'docs/assets/logo.svg' },
  { asset: null, path: 'docs/404.html', contentOverride: SITE_404 },
  { asset: '/admin/index.html', path: `docs${ADMIN_SITE_PATH}/index.html` },
  { asset: '/admin/admin.js', path: `docs${ADMIN_SITE_PATH}/admin.js` },
  { asset: '/admin/admin.css', path: `docs${ADMIN_SITE_PATH}/admin.css` },
  { asset: null, path: 'docs/.nojekyll', contentOverride: '' },
];

function toBase64(buf) {
  const bytes = new Uint8Array(buf);
  let binary = '';
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

export async function pushSite(env, branch) {
  const repo = parseRepo(await getSetting(env, 'githubRepo'));
  if (!repo) throw new GithubError('missing_repo');
  const br = String(branch || 'main').trim() || 'main';
  const headers = ghHeaders(env);
  const base = `${GITHUB_API}/repos/${encodeURIComponent(repo.owner)}/${encodeURIComponent(repo.name)}/contents/`;
  const pushed = [];

  for (const f of SITE_FILES) {
    let b64;
    if (f.contentOverride !== undefined) {
      b64 = toBase64(new TextEncoder().encode(f.contentOverride));
    } else {
      const assetRes = await env.ASSETS.fetch(new Request(`https://assets.internal${f.asset}`));
      if (!assetRes.ok) throw new GithubError(`asset_missing:${f.asset}`);
      b64 = toBase64(await assetRes.arrayBuffer());
    }

    let sha = null;
    const getRes = await fetch(`${base}${f.path}?ref=${encodeURIComponent(br)}`, { headers });
    if (getRes.status === 200) {
      const j = await getRes.json().catch(() => null);
      if (j && j.sha) sha = j.sha;
    } else if (getRes.status !== 404) {
      throw new GithubError(`github_http_${getRes.status}`);
    }

    const putRes = await fetch(base + f.path, {
      method: 'PUT',
      headers: { ...headers, 'Content-Type': 'application/json' },
      body: JSON.stringify({
        message: `MiliConfig admin panel update (${new Date().toISOString().slice(0, 19)}Z)`,
        content: b64,
        branch: br,
        sha,
      }),
    });
    if (!putRes.ok) throw new GithubError(`push_http_${putRes.status}:${f.path}`);
    pushed.push(f.path);
  }

  return {
    pushed,
    repo: `${repo.owner}/${repo.name}`,
    branch: br,
    pagesHint: `https://${repo.owner}.github.io/${repo.name}/`,
  };
}
