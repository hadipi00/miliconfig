// MiliConfig worker — GitFlic release sync.
// The token lives only in the GITFLIC_TOKEN secret; it is never logged or
// echoed in responses.
import { SEMVER_RE } from './util.js';
import { getSetting } from './store.js';

const GITFLIC_API = 'https://api.gitflic.ru';
const DEFAULT_PROJECT = 'mehdisedighinasab/miliconfig';

export class GitflicError extends Error {}

export function parseProject(project) {
  const s = String(project || DEFAULT_PROJECT).trim() || DEFAULT_PROJECT;
  const slash = s.indexOf('/');
  if (slash < 1 || slash === s.length - 1) return { owner: s, alias: 'miliconfig' };
  return { owner: s.slice(0, slash), alias: s.slice(slash + 1) };
}

// GitFlic timestamps may arrive as epoch seconds, epoch ms or ISO strings.
function toEpochMs(v) {
  if (v === undefined || v === null || v === '') return null;
  if (typeof v === 'number' && Number.isFinite(v)) return v > 1e12 ? Math.round(v) : Math.round(v * 1000);
  const s = String(v).trim();
  if (/^\d{10}$/.test(s)) return Number(s) * 1000;
  if (/^\d{12,}$/.test(s)) return Number(s);
  const t = Date.parse(s);
  return Number.isNaN(t) ? null : t;
}

// Channel mapping by lowercase file name.
//   *.apk                                  -> android / apk
//   *portable*.zip                         -> windows / portable
//   *(setup|installer)*.zip                -> windows / installer
//   anything else is skipped (not distributed through these channels)
export function mapChannel(fileName) {
  const n = String(fileName || '').toLowerCase();
  if (n.endsWith('.apk')) return { platform: 'android', distributionType: 'apk' };
  if (n.includes('portable') && n.endsWith('.zip')) return { platform: 'windows', distributionType: 'portable' };
  if ((n.includes('setup') || n.includes('installer')) && n.endsWith('.zip')) {
    return { platform: 'windows', distributionType: 'installer' };
  }
  return null;
}

function gitflicHeaders(env) {
  if (!env.GITFLIC_TOKEN) throw new GitflicError('missing_token');
  return { Authorization: `token ${env.GITFLIC_TOKEN}`, Accept: 'application/json' };
}

// Pulls up to 10 releases from GitFlic and UPSERTs every mappable attachment
// into `releases` keyed by UNIQUE(platform, distribution_type, version).
// Metadata (notes, url, size, sha256, status, gitflic ids, published_at) is
// refreshed; existing mandatory/minimum_version/status-draft fields the admin
// set manually are preserved (mandatory + minimum_version are not in the
// update set; status is forced to 'published' as this is the live metadata).
export async function syncReleases(env) {
  const headers = gitflicHeaders(env);
  const project = await getSetting(env, 'gitflicProject');
  const { owner, alias } = parseProject(project);

  const res = await fetch(`${GITFLIC_API}/project/${encodeURIComponent(owner)}/${encodeURIComponent(alias)}/release?pageSize=10`, {
    headers,
  });
  if (!res.ok) throw new GitflicError(`gitflic_http_${res.status}`);
  const data = await res.json().catch(() => null);
  if (!data) throw new GitflicError('gitflic_bad_payload');

  const releases = Array.isArray(data)
    ? data
    : data._embedded && Array.isArray(data._embedded.releaseTagModelList)
      ? data._embedded.releaseTagModelList
      : [];

  const now = Date.now();
  const channels = { android: null, installer: null, portable: null };
  let synced = 0;

  for (const rel of Array.isArray(releases) ? releases : []) {
    if (!rel || typeof rel !== 'object') continue;
    const version = String(rel.tagName || '').replace(/^v/i, '').trim();
    if (!SEMVER_RE.test(version)) continue;
    const releaseId = rel.id !== undefined && rel.id !== null ? String(rel.id) : rel.uuid ? String(rel.uuid) : null;
    if (!releaseId) continue;
    const notes = typeof rel.description === 'string' ? rel.description : '';
    const publishedAt = toEpochMs(rel.createdAt !== undefined ? rel.createdAt : rel.publishedAt) || now;

    const files = Array.isArray(rel.attachmentFiles) ? rel.attachmentFiles : [];
    for (const f of files) {
      if (!f || typeof f !== 'object') continue;
      const name = String(f.name || f.fileName || '');
      const fileUuid = f.uuid || f.fileUuid || f.id || null;
      const channel = mapChannel(name);
      if (!channel || !fileUuid) continue;
      const downloadUrl = `https://gitflic.ru/project/${owner}/${alias}/release/${releaseId}/file/${fileUuid}`;
      const sha256 = f.hashSha256 ? String(f.hashSha256) : null;
      const fileSize = Number(f.size) > 0 ? Math.trunc(Number(f.size)) : null;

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
          sha256,
          releaseId,
          String(fileUuid),
          publishedAt,
          now
        )
        .run();
      synced++;
      channels[channel.distributionType] = version;
    }
  }

  return { synced, channels, project: `${owner}/${alias}` };
}

// 'ok' | 'invalid' | 'missing' — verified against GET /user/me.
// The token value itself is never logged or returned.
export async function tokenStatus(env) {
  if (!env.GITFLIC_TOKEN) return 'missing';
  try {
    const res = await fetch(`${GITFLIC_API}/user/me`, {
      headers: gitflicHeaders(env),
    });
    return res.ok ? 'ok' : 'invalid';
  } catch {
    return 'invalid';
  }
}
