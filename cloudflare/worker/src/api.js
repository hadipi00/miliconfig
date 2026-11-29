// MiliConfig worker — public client API (/api/v1/*).
// CORS headers + OPTIONS are applied by index.js for every /api/* response.
import {
  json,
  apiError,
  semverCompare,
  semverLess,
  SEMVER_RE,
  isUuid,
  readJsonBody,
  randomHex,
  sha256Hex,
  timingSafeEqual,
  rateLimit,
  toInt,
} from './util.js';
import { getAllSettings } from './store.js';
import { parseProject } from './gitflic.js';

const PLATFORMS = ['android', 'windows'];
const DISTRIBUTIONS = ['apk', 'installer', 'portable'];
const NOTIFICATION_PERMISSIONS = ['granted', 'denied', 'unknown'];
const RELEASE_EVENTS = ['download_started', 'download_completed', 'install_verified', 'install_failed', 'startup_ok'];
const EVENT_TYPES = [
  'first_launch',
  'launch',
  'session_end',
  'version_changed',
  'update_check',
  'website_load_ok',
  'website_load_fail',
  'notification_received',
  'notification_clicked',
];
const KEY_HEX_RE = /^[0-9a-f]{64}$/;

export async function handleApi(request, env, ctx, url) {
  let p = url.pathname;
  if (p === '/api/v1' || p.startsWith('/api/v1/')) {
    p = p.slice('/api/v1'.length) || '/';
  } else {
    return apiError(404, 'not_found', 'Unknown API path');
  }
  p = p.replace(/\/+$/, '') || '/';
  const method = request.method;

  // NOTE: GET /health is handled in index.js (healthWithDb) so it can report
  // D1 state even when ensureInit/schema setup is failing.

  if (p === '/installations/register' && method === 'POST') return handleRegister(request, env);
  if (p === '/installations/heartbeat' && method === 'POST') return handleHeartbeat(request, env);
  if (p === '/config' && method === 'GET') return handleConfig(request, env, url);
  if (p === '/releases/latest' && method === 'GET') return handleLatest(request, env, url);
  if (p === '/releases/check' && method === 'GET') return handleCheck(request, env, url);
  if (p === '/releases/download' && (method === 'GET' || method === 'HEAD')) return handleDownload(request, env, url);
  if (p === '/releases/report' && method === 'POST') return handleReleaseReport(request, env);
  if (p === '/notifications' && method === 'GET') return handleNotifications(request, env, url);
  if (p === '/notifications/report' && method === 'POST') return handleNotificationReport(request, env);
  if (p === '/events/batch' && method === 'POST') return handleEventsBatch(request, env);

  return apiError(404, 'not_found', 'Unknown API endpoint');
}

// --------------------------------------------------------------- register

async function handleRegister(request, env) {
  const rl = await rateLimit(env, request, 'register', 10, 60 * 1000);
  if (!rl.ok) return apiError(429, 'rate_limited', 'Too many registrations from this IP; try again shortly');

  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const installationId = String(body.installationId || '');
  const userId = String(body.userId || '');
  const platform = String(body.platform || '');
  const distributionType = String(body.distributionType || '');
  const appVersion = String(body.appVersion || '');

  if (!isUuid(installationId)) return apiError(400, 'invalid_input', 'installationId must be a UUID');
  if (!isUuid(userId)) return apiError(400, 'invalid_input', 'userId must be a UUID');
  if (!PLATFORMS.includes(platform)) return apiError(400, 'invalid_input', 'platform must be android or windows');
  if (!DISTRIBUTIONS.includes(distributionType)) {
    return apiError(400, 'invalid_input', 'distributionType must be apk, installer or portable');
  }
  if (!SEMVER_RE.test(appVersion)) return apiError(400, 'invalid_input', 'appVersion must be MAJOR.MINOR.PATCH');

  let deviceLabel = null;
  if (body.deviceLabel !== undefined && body.deviceLabel !== null) {
    deviceLabel = String(body.deviceLabel);
    if (deviceLabel.length > 64) return apiError(400, 'invalid_input', 'deviceLabel must be at most 64 characters');
    if (deviceLabel === '') deviceLabel = null;
  }
  let notificationPermission = 'unknown';
  if (body.notificationPermission !== undefined && body.notificationPermission !== null) {
    notificationPermission = String(body.notificationPermission);
    if (!NOTIFICATION_PERMISSIONS.includes(notificationPermission)) {
      return apiError(400, 'invalid_input', 'notificationPermission must be granted, denied or unknown');
    }
  }

  const now = Date.now();
  // Upsert the user row (insert when new, else bump last_active_at).
  await env.DB.prepare(
    `INSERT INTO users (anonymous_user_id, created_at, last_active_at)
     VALUES (?1, ?2, ?2)
     ON CONFLICT(anonymous_user_id) DO UPDATE SET last_active_at = excluded.last_active_at`
  )
    .bind(userId, now)
    .run();
  const userRow = await env.DB.prepare('SELECT id FROM users WHERE anonymous_user_id = ?1').bind(userId).first();

  // Always rotate the client key; only its SHA-256 hash is stored.
  const clientKey = randomHex(32);
  const keyHash = await sha256Hex(clientKey);

  const existing = await env.DB.prepare('SELECT id, status FROM installations WHERE installation_id = ?1')
    .bind(installationId)
    .first();

  if (!existing) {
    await env.DB.prepare(
      `INSERT INTO installations
         (installation_id, user_id, platform, distribution_type, current_version, device_label,
          first_seen_at, last_seen_at, last_update_check_at, status, client_key_hash, notification_permission)
       VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?7, ?7, 'active', ?8, ?9)`
    )
      .bind(
        installationId,
        userRow ? userRow.id : null,
        platform,
        distributionType,
        appVersion,
        deviceLabel,
        now,
        keyHash,
        notificationPermission
      )
      .run();
    return json({ ok: true, clientKey, serverTime: now }, 201);
  }

  if (existing.status === 'blocked') {
    return apiError(403, 'forbidden', 'Installation is blocked');
  }
  await env.DB.prepare(
    `UPDATE installations
     SET user_id = ?2, platform = ?3, distribution_type = ?4, current_version = ?5, device_label = ?6,
         last_seen_at = ?7, last_update_check_at = ?7, client_key_hash = ?8,
         notification_permission = ?9, status = 'active'
     WHERE installation_id = ?1`
  )
    .bind(
      installationId,
      userRow ? userRow.id : null,
      platform,
      distributionType,
      appVersion,
      deviceLabel,
      now,
      keyHash,
      notificationPermission
    )
    .run();
  return json({ ok: true, clientKey, serverTime: now }, 200);
}

// ------------------------------------------------------------------- auth

// Loads the installation and verifies the client key.
// unknown -> 404, revoked/blocked -> 403, bad key -> 401.
async function authenticateInstallation(env, installationId, clientKey) {
  if (!isUuid(installationId)) {
    return { error: apiError(400, 'invalid_input', 'installationId must be a UUID') };
  }
  if (!KEY_HEX_RE.test(String(clientKey || ''))) {
    return { error: apiError(401, 'unauthorized', 'Invalid clientKey') };
  }
  const row = await env.DB.prepare('SELECT * FROM installations WHERE installation_id = ?1')
    .bind(installationId)
    .first();
  if (!row) return { error: apiError(404, 'not_found', 'Unknown installation') };
  if (row.status === 'revoked' || row.status === 'blocked') {
    return { error: apiError(403, 'forbidden', `Installation is ${row.status}`) };
  }
  const hash = await sha256Hex(String(clientKey));
  if (!row.client_key_hash || !timingSafeEqual(hash, row.client_key_hash)) {
    return { error: apiError(401, 'unauthorized', 'Invalid clientKey') };
  }
  return { installation: row };
}

// --------------------------------------------------------------- heartbeat

async function handleHeartbeat(request, env) {
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const auth = await authenticateInstallation(env, String(body.installationId || ''), String(body.clientKey || ''));
  if (auth.error) return auth.error;
  const inst = auth.installation;

  let version = inst.current_version;
  if (body.appVersion !== undefined && body.appVersion !== null && body.appVersion !== '') {
    const v = String(body.appVersion);
    if (!SEMVER_RE.test(v)) return apiError(400, 'invalid_input', 'appVersion must be MAJOR.MINOR.PATCH');
    version = v;
  }

  const now = Date.now();
  await env.DB.prepare(
    'UPDATE installations SET last_seen_at = ?1, current_version = ?2, last_update_check_at = ?1 WHERE installation_id = ?3'
  )
    .bind(now, version, inst.installation_id)
    .run();

  const settings = await getAllSettings(env);
  const minVersions = settings.minVersions && typeof settings.minVersions === 'object' ? settings.minVersions : {};
  const minVersion = minVersions[inst.platform] || null;
  const updateEnforcement = settings.updateEnforcement === true;
  const forceUpdate =
    updateEnforcement && !!minVersion && !!version && SEMVER_RE.test(version) && semverLess(version, minVersion);

  const latest = await env.DB.prepare(
    `SELECT version FROM releases
     WHERE platform = ?1 AND distribution_type = ?2 AND status = 'published'
     ORDER BY published_at DESC LIMIT 1`
  )
    .bind(inst.platform, inst.distribution_type)
    .first();

  return json({
    ok: true,
    maintenanceMode: settings.maintenanceMode === true,
    forceUpdate,
    minVersion,
    latestVersion: latest ? latest.version : null,
  });
}

// ------------------------------------------------------------------ config

function activeAnnouncement(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null;
  if (typeof value.title !== 'string' || !value.title) return null;
  if (value.enabled === false) return null;
  const expiresAt = Number(value.expiresAt);
  if (Number.isFinite(expiresAt) && expiresAt > 0 && expiresAt <= Date.now()) return null;
  return { title: value.title, message: String(value.message || '') };
}

async function handleConfig(request, env, url) {
  const platform = url.searchParams.get('platform');
  if (platform !== null && platform !== '' && !PLATFORMS.includes(platform)) {
    return apiError(400, 'invalid_input', 'platform must be android or windows');
  }
  const version = url.searchParams.get('version');
  if (version !== null && version !== '' && !SEMVER_RE.test(version)) {
    return apiError(400, 'invalid_input', 'version must be MAJOR.MINOR.PATCH');
  }
  const s = await getAllSettings(env);
  const minVersions = s.minVersions && typeof s.minVersions === 'object' ? s.minVersions : {};
  // v1.0.13: the panel URL is ALWAYS this worker's own /panel route — the
  // client must never be pointed at the SNI-filtered pages.dev host again,
  // even if a stale settings row still holds it. The worker host itself is
  // likewise always present in approvedDomains.
  const panelUrl = `${url.protocol}//${url.host}/panel`;
  const websiteUrl = typeof s.websiteUrl === 'string' && s.websiteUrl.startsWith(panelUrl)
    ? s.websiteUrl : panelUrl;
  const domains = Array.isArray(s.approvedDomains)
    ? s.approvedDomains.filter(d => typeof d === 'string' && d.trim())
    : [];
  if (!domains.includes(url.host)) domains.unshift(url.host);
  return json({
    websiteUrl,
    approvedDomains: domains,
    minVersions: {
      android: typeof minVersions.android === 'string' ? minVersions.android : '1.0.0',
      windows: typeof minVersions.windows === 'string' ? minVersions.windows : '1.0.0',
    },
    updateEnforcement: s.updateEnforcement === true,
    maintenanceMode: s.maintenanceMode === true,
    updateCheckIntervalMin: Number(s.updateCheckIntervalMin) > 0 ? Number(s.updateCheckIntervalMin) : 360,
    announcement: activeAnnouncement(s.announcement),
    landingUrl: typeof s.landingUrl === 'string' ? s.landingUrl : '',
    downloadPageUrl: typeof s.downloadPageUrl === 'string' ? s.downloadPageUrl : '',
  });
}

// ---------------------------------------------------------------- releases

// baseUrl (the request origin) lets the payload hand out the worker's own
// direct download endpoint; sourceUrl keeps the upstream GitFlic link for
// transparency. Clients (landing buttons, app updaters) therefore download
// straight from the worker instead of gitflic.ru.
function releasePayload(row, baseUrl) {
  const base = String(baseUrl || '').replace(/\/+$/, '');
  const selfUrl = base
    ? `${base}/api/v1/releases/download?platform=${encodeURIComponent(row.platform)}&distributionType=${encodeURIComponent(row.distribution_type)}`
    : '';
  return {
    version: row.version,
    releaseNotes: row.release_notes == null ? '' : row.release_notes,
    downloadUrl: selfUrl || (row.download_url == null ? '' : row.download_url),
    sourceUrl: row.download_url == null ? '' : row.download_url,
    fileName: row.file_name == null ? '' : row.file_name,
    fileSize: row.file_size == null ? 0 : row.file_size,
    sha256: row.sha256 == null ? '' : row.sha256,
    signature: row.signature == null ? 'unsigned' : row.signature,
    minimumVersion: row.minimum_version == null ? null : row.minimum_version,
    mandatory: row.mandatory === 1,
    releaseId: row.id,
    publishedAt: row.published_at,
  };
}

async function latestPublishedRelease(env, platform, distributionType) {
  return env.DB.prepare(
    `SELECT * FROM releases
     WHERE platform = ?1 AND distribution_type = ?2 AND status = 'published'
     ORDER BY published_at DESC LIMIT 1`
  )
    .bind(platform, distributionType)
    .first();
}

async function handleLatest(request, env, url) {
  const platform = url.searchParams.get('platform') || '';
  const distributionType = url.searchParams.get('distributionType') || '';
  if (!PLATFORMS.includes(platform)) return apiError(400, 'invalid_input', 'platform query parameter required (android|windows)');
  if (!DISTRIBUTIONS.includes(distributionType)) {
    return apiError(400, 'invalid_input', 'distributionType query parameter required (apk|installer|portable)');
  }
  const row = await latestPublishedRelease(env, platform, distributionType);
  if (!row) return apiError(404, 'no_release', 'No published release for this channel');
  return json(releasePayload(row, url.origin));
}

async function handleCheck(request, env, url) {
  const platform = url.searchParams.get('platform') || '';
  const distributionType = url.searchParams.get('distributionType') || '';
  const version = url.searchParams.get('version') || '';
  if (!PLATFORMS.includes(platform)) return apiError(400, 'invalid_input', 'platform query parameter required (android|windows)');
  if (!DISTRIBUTIONS.includes(distributionType)) {
    return apiError(400, 'invalid_input', 'distributionType query parameter required (apk|installer|portable)');
  }
  if (!SEMVER_RE.test(version)) return apiError(400, 'invalid_input', 'version query parameter must be MAJOR.MINOR.PATCH');

  const row = await latestPublishedRelease(env, platform, distributionType);
  const updateAvailable = !!row && semverLess(version, row.version);
  const out = { updateAvailable, currentVersion: version };
  if (row && updateAvailable) Object.assign(out, releasePayload(row, url.origin));
  return json(out);
}

// -------------------------------------------------------- releases/download

// Streams the release file straight from the worker: the bytes are fetched
// from the GitFlic API (token-authenticated server-side, never exposed) and
// piped to the client without buffering the whole file in memory.
async function handleDownload(request, env, url) {
  const rl = await rateLimit(env, request, 'download', 30, 60 * 1000);
  if (!rl.ok) return apiError(429, 'rate_limited', 'Too many downloads from this IP; try again shortly');

  const platform = url.searchParams.get('platform') || '';
  const distributionType = url.searchParams.get('distributionType') || '';
  if (!PLATFORMS.includes(platform)) return apiError(400, 'invalid_input', 'platform query parameter required (android|windows)');
  if (!DISTRIBUTIONS.includes(distributionType)) {
    return apiError(400, 'invalid_input', 'distributionType query parameter required (apk|installer|portable)');
  }

  const row = await latestPublishedRelease(env, platform, distributionType);
  if (!row) return apiError(404, 'no_release', 'No published release for this channel');
  const hasGitflicIds = row.gitflic_release_id && row.gitflic_file_uuid;
  if (!hasGitflicIds && !row.download_url) {
    return apiError(404, 'no_file', 'This release has no downloadable file');
  }

  // Prefer the token-authenticated API endpoint; fall back to the stored
  // web URL for manually created releases (works when the project is public).
  let upstreamUrl = String(row.download_url || '');
  if (hasGitflicIds) {
    const settings = await getAllSettings(env);
    const { owner, alias } = parseProject(settings.gitflicProject);
    upstreamUrl = `https://api.gitflic.ru/project/${encodeURIComponent(owner)}/${encodeURIComponent(alias)}` +
      `/release/${encodeURIComponent(String(row.gitflic_release_id))}/file/${encodeURIComponent(String(row.gitflic_file_uuid))}`;
  }

  const reqHeaders = { Accept: 'application/octet-stream' };
  if (hasGitflicIds && env.GITFLIC_TOKEN) reqHeaders.Authorization = 'token ' + env.GITFLIC_TOKEN;
  // GitHub-synced rows reuse the gitflic id columns (github.js), so the
  // gitflic upstream URL may 404 for them — the stored download_url (the
  // GitHub browser_download_url) is the reliable path there.
  let upstream = null;
  try {
    upstream = await fetch(upstreamUrl, { headers: reqHeaders, redirect: 'follow' });
  } catch (e) {
    upstream = null;
  }
  if (!upstream || !upstream.ok) {
    const altUrl = String(row.download_url || '');
    if (altUrl && altUrl !== upstreamUrl) {
      try {
        upstream = await fetch(altUrl, { headers: { Accept: 'application/octet-stream' }, redirect: 'follow' });
      } catch (e) {
        upstream = null;
      }
    }
  }
  if (!upstream || !upstream.ok) {
    const code = upstream ? upstream.status : 0;
    return apiError(502, 'upstream_error', 'Could not reach the release storage' + (code ? ' (HTTP ' + code + ')' : ''));
  }

  const fileName = String(row.file_name || 'MiliConfig-download').replace(/[^\x20-\x7E]/g, '_');
  const lower = fileName.toLowerCase();
  const contentType = lower.endsWith('.apk')
    ? 'application/vnd.android.package-archive'
    : lower.endsWith('.exe')
      ? 'application/vnd.microsoft.portable-executable'
      : lower.endsWith('.zip')
        ? 'application/zip'
        : 'application/octet-stream';
  const headers = new Headers();
  headers.set('Content-Type', contentType);
  headers.set('Content-Disposition', 'attachment; filename="' + fileName + '"');
  const len = upstream.headers.get('content-length');
  if (len) headers.set('Content-Length', len);
  headers.set('Cache-Control', 'public, max-age=300');

  if (request.method === 'HEAD') return new Response(null, { status: 200, headers });
  return new Response(upstream.body, { status: 200, headers });
}

// ---------------------------------------------------------- releases/report

async function handleReleaseReport(request, env) {
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const auth = await authenticateInstallation(env, String(body.installationId || ''), String(body.clientKey || ''));
  if (auth.error) return auth.error;

  const event = String(body.event || '');
  if (!RELEASE_EVENTS.includes(event)) {
    return apiError(400, 'invalid_input', 'event must be one of ' + RELEASE_EVENTS.join(', '));
  }
  const releaseId = Number(body.releaseId);
  if (!Number.isInteger(releaseId) || releaseId < 1) {
    return apiError(400, 'invalid_input', 'releaseId must be a positive integer');
  }
  let version = null;
  if (body.version !== undefined && body.version !== null && body.version !== '') {
    version = String(body.version);
    if (!SEMVER_RE.test(version)) return apiError(400, 'invalid_input', 'version must be MAJOR.MINOR.PATCH');
  }
  const detail = body.detail === undefined || body.detail === null ? null : String(body.detail).slice(0, 500);

  await env.DB.prepare(
    `INSERT INTO application_events (event_id, installation_id, event_type, application_version, metadata, client_ts, created_at)
     VALUES (?1, ?2, ?3, ?4, ?5, NULL, ?6)`
  )
    .bind(
      crypto.randomUUID(),
      auth.installation.installation_id,
      'update_' + event,
      version,
      JSON.stringify({ releaseId, event, detail }),
      Date.now()
    )
    .run();
  return json({ ok: true });
}

// ------------------------------------------------------------ notifications

function targetVersionMatches(targetVersion, currentVersion) {
  if (!targetVersion || targetVersion === 'all') return true;
  if (!currentVersion) return false;
  if (String(targetVersion).startsWith('<=') || String(targetVersion).startsWith('=<')) {
    const bound = String(targetVersion).slice(2).trim();
    if (!SEMVER_RE.test(bound) || !SEMVER_RE.test(currentVersion)) return false;
    return semverCompare(currentVersion, bound) <= 0;
  }
  return String(targetVersion) === String(currentVersion);
}

async function handleNotifications(request, env, url) {
  const q = url.searchParams;
  const auth = await authenticateInstallation(env, q.get('installationId') || '', q.get('clientKey') || '');
  if (auth.error) return auth.error;
  const inst = auth.installation;
  const now = Date.now();

  const rows = (
    await env.DB.prepare(
      `SELECT id, title, message, notification_type, destination_url, priority, target_version, created_at
       FROM notifications
       WHERE (status = 'active' OR (status = 'scheduled' AND scheduled_at IS NOT NULL AND scheduled_at <= ?1))
         AND (scheduled_at IS NULL OR scheduled_at <= ?2)
         AND (expires_at IS NULL OR expires_at > ?3)
         AND (target_platform = 'all' OR target_platform = ?4 OR target_platform = ?5)
       ORDER BY created_at DESC LIMIT 20`
    )
      .bind(now, now, now, inst.platform, inst.distribution_type)
      .all()
  ).results;

  const notifications = [];
  for (const r of rows) {
    if (!targetVersionMatches(r.target_version, inst.current_version)) continue;
    notifications.push({
      id: r.id,
      title: r.title,
      message: r.message,
      type: r.notification_type,
      destinationUrl: r.destination_url == null ? null : r.destination_url,
      priority: r.priority,
      createdAt: r.created_at,
    });
  }
  return json({ notifications });
}

async function handleNotificationReport(request, env) {
  const rl = await rateLimit(env, request, 'notif-report', 60, 60 * 1000);
  if (!rl.ok) return apiError(429, 'rate_limited', 'Too many reports from this IP; try again shortly');

  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const auth = await authenticateInstallation(env, String(body.installationId || ''), String(body.clientKey || ''));
  if (auth.error) return auth.error;

  const notificationId = toInt(body.notificationId, 0);
  if (!notificationId || notificationId < 1) {
    return apiError(400, 'invalid_input', 'notificationId must be a positive integer');
  }
  const status = String(body.status || '');
  if (!['delivered', 'read', 'clicked'].includes(status)) {
    return apiError(400, 'invalid_input', 'status must be delivered, read or clicked');
  }
  const exists = await env.DB.prepare('SELECT id FROM notifications WHERE id = ?1').bind(notificationId).first();
  if (!exists) return apiError(404, 'not_found', 'Unknown notification');

  const now = Date.now();
  const deliveredAt = status === 'delivered' ? now : null;
  const readAt = status === 'read' || status === 'clicked' ? now : null;
  await env.DB.prepare(
    `INSERT INTO notification_deliveries (notification_id, installation_id, delivery_status, delivered_at, read_at, updated_at)
     VALUES (?1, ?2, ?3, ?4, ?5, ?6)
     ON CONFLICT(notification_id, installation_id) DO UPDATE SET
       delivery_status = excluded.delivery_status,
       delivered_at = COALESCE(notification_deliveries.delivered_at, excluded.delivered_at),
       read_at = COALESCE(notification_deliveries.read_at, excluded.read_at),
       updated_at = excluded.updated_at`
  )
    .bind(notificationId, auth.installation.installation_id, status, deliveredAt, readAt, now)
    .run();
  return json({ ok: true });
}

// -------------------------------------------------------------- events/batch

async function handleEventsBatch(request, env) {
  const rl = await rateLimit(env, request, 'events', 60, 60 * 1000);
  if (!rl.ok) return apiError(429, 'rate_limited', 'Too many batches from this IP; try again shortly');

  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const auth = await authenticateInstallation(env, String(body.installationId || ''), String(body.clientKey || ''));
  if (auth.error) return auth.error;

  const events = body.events;
  if (!Array.isArray(events) || events.length === 0) {
    return apiError(400, 'invalid_input', 'events array is required');
  }
  if (events.length > 100) return apiError(400, 'invalid_input', 'A batch may contain at most 100 events');

  const allowed = new Set(EVENT_TYPES);
  const prepared = [];
  for (const ev of events) {
    if (!ev || typeof ev !== 'object') return apiError(400, 'invalid_input', 'Each event must be an object');
    const eventId = String(ev.eventId === undefined || ev.eventId === null ? '' : ev.eventId);
    if (!eventId || eventId.length > 64) {
      return apiError(400, 'invalid_input', 'Each event needs an eventId (string, at most 64 chars)');
    }
    const type = String(ev.type === undefined || ev.type === null ? '' : ev.type);
    if (!allowed.has(type)) return apiError(400, 'invalid_input', `Unknown event type: ${type}`);
    let version = null;
    if (ev.version !== undefined && ev.version !== null && ev.version !== '') {
      version = String(ev.version);
      if (!SEMVER_RE.test(version)) return apiError(400, 'invalid_input', 'event version must be MAJOR.MINOR.PATCH');
    }
    let clientTs = null;
    if (ev.ts !== undefined && ev.ts !== null) {
      clientTs = Number(ev.ts);
      if (!Number.isFinite(clientTs) || clientTs < 0) return apiError(400, 'invalid_input', 'event ts must be epoch ms');
      clientTs = Math.trunc(clientTs);
    }
    let metadata = null;
    if (ev.metadata !== undefined && ev.metadata !== null) {
      metadata = JSON.stringify(ev.metadata);
      if (metadata.length > 8192) return apiError(400, 'invalid_input', 'event metadata too large');
    }
    prepared.push({ eventId, type, version, clientTs, metadata });
  }

  let accepted = 0;
  let duplicates = 0;
  const now = Date.now();
  for (const e of prepared) {
    const res = await env.DB.prepare(
      `INSERT OR IGNORE INTO application_events
         (event_id, installation_id, event_type, application_version, metadata, client_ts, created_at)
       VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)`
    )
      .bind(e.eventId, auth.installation.installation_id, e.type, e.version, e.metadata, e.clientTs, now)
      .run();
    if ((res.meta && res.meta.changes) > 0) accepted++;
    else duplicates++;
  }

  await env.DB.prepare(
    'UPDATE users SET last_active_at = ?1 WHERE id = (SELECT user_id FROM installations WHERE installation_id = ?2)'
  )
    .bind(now, auth.installation.installation_id)
    .run();

  return json({ ok: true, accepted, duplicates });
}
