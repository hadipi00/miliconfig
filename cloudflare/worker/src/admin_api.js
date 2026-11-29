// MiliConfig worker — admin API (/admin/api/v1/*).
// Security model (docs/security.md):
//   - every request must carry X-Requested-With: XMLHttpRequest (CSRF)
//   - POST/PUT must carry an Origin header whose host equals the request host,
//     OR an origin explicitly approved for the hosted admin panel
//     (the adminPanelOrigins setting — e.g. the GitHub Pages panel copy)
//   - session: cookie mc_admin_session (256-bit token, 12h, HttpOnly+Secure;
//     SameSite=Strict same-origin, SameSite=None for approved cross-origin
//     panel logins) or Authorization: Bearer <token> for the hosted panel
//     (immune to third-party cookie blocking)
//   - PBKDF2-SHA256 password hashes (100000 iters, 16-byte salt)
//   - role admin (full) vs viewer (read-only); every mutation is audited
import { json, apiError, readJsonBody, randomHex, timingSafeEqual, getClientIp, toInt, likeEscape, semverLess } from './util.js';
import {
  audit,
  getAllSettings,
  setSetting,
  getSetting,
  getSettingHistory,
  rollbackSetting,
  SETTING_KEYS,
} from './store.js';
import { syncReleases, tokenStatus } from './gitflic.js';
import { syncGithubReleases, githubTokenStatus, pushSite, GithubError } from './github.js';

const SESSION_MS = 12 * 60 * 60 * 1000;
const COOKIE_NAME = 'mc_admin_session';
const THROTTLE_MAX_FAILS = 5;
const THROTTLE_WINDOW_MS = 15 * 60 * 1000;
const PBKDF2_ITERATIONS = 100000;
const PLATFORMS = ['android', 'windows'];
const DISTRIBUTIONS = ['apk', 'installer', 'portable'];
const RELEASE_STATUSES = ['draft', 'published', 'archived'];
const NOTIFICATION_TYPES = [
  'general_announcement',
  'new_version',
  'important_update',
  'maintenance',
  'service_interruption',
  'custom'];
const TARGET_PLATFORMS = ['all', 'android', 'windows', 'installer', 'portable'];
const PRIORITIES = ['normal', 'high'];
const DAY_MS = 24 * 60 * 60 * 1000;

// ------------------------------------------------------------ web crypto pbkdf2

const b64encode = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf)));
const b64decode = (s) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));

async function pbkdf2Bits(password, saltBytes, iterations) {
  const keyMaterial = await crypto.subtle.importKey('raw', new TextEncoder().encode(password), 'PBKDF2', false, [
    'deriveBits',
  ]);
  return crypto.subtle.deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: saltBytes, iterations }, keyMaterial, 256);
}

async function hashPassword(password) {
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const bits = await pbkdf2Bits(password, salt, PBKDF2_ITERATIONS);
  return `pbkdf2$${PBKDF2_ITERATIONS}$${b64encode(salt.buffer)}$${b64encode(bits)}`;
}

async function verifyPassword(password, stored) {
  try {
    const parts = String(stored).split('$');
    if (parts.length !== 4 || parts[0] !== 'pbkdf2') return false;
    const iterations = parseInt(parts[1], 10);
    if (!Number.isFinite(iterations) || iterations < 1 || iterations > 10000000) return false;
    const salt = b64decode(parts[2]);
    const bits = await pbkdf2Bits(password, salt, iterations);
    return timingSafeEqual(b64encode(bits), parts[3]);
  } catch {
    return false;
  }
}

// ------------------------------------------------------------------ sessions

function getCookie(request, name) {
  const header = request.headers.get('Cookie') || '';
  for (const part of header.split(';')) {
    const idx = part.indexOf('=');
    if (idx === -1) continue;
    if (part.slice(0, idx).trim() === name) return part.slice(idx + 1).trim();
  }
  return null;
}

async function requireAuth(request, env) {
  let token = getCookie(request, COOKIE_NAME);
  if (!token) {
    // Hosted admin panel (GitHub Pages): Authorization header instead of the
    // third-party cookie — the session token was returned by the login call.
    const m = (request.headers.get('Authorization') || '').match(/^Bearer\s+([0-9a-f]{64})$/i);
    if (m) token = m[1];
  }
  if (!token || !/^[0-9a-f]{64}$/.test(token)) {
    return { error: apiError(401, 'unauthorized', 'Authentication required') };
  }
  const row = await env.DB.prepare('SELECT token, admin_id, username, role, expires_at FROM admin_sessions WHERE token = ?1')
    .bind(token)
    .first();
  if (!row) return { error: apiError(401, 'unauthorized', 'Invalid session') };
  if (Number(row.expires_at) <= Date.now()) {
    await env.DB.prepare('DELETE FROM admin_sessions WHERE token = ?1').bind(token).run();
    return { error: apiError(401, 'unauthorized', 'Session expired') };
  }
  return { admin: { adminId: row.admin_id, username: row.username, role: row.role, token: row.token } };
}

function requireAdminRole(admin) {
  if (admin.role !== 'admin') return apiError(403, 'forbidden', 'Admin role required for mutations');
  return null;
}

function isLocalHttp(url) {
  return url.protocol === 'http:' && (url.hostname === '127.0.0.1' || url.hostname === 'localhost');
}

function sessionCookie(token, url, maxAgeSeconds, crossOrigin) {
  const ss = crossOrigin ? 'None' : 'Strict';
  let c = `${COOKIE_NAME}=${token}; HttpOnly; SameSite=${ss}; Path=/; Max-Age=${maxAgeSeconds}`;
  if (!isLocalHttp(url)) c += '; Secure';
  return c;
}

// Origins explicitly approved to host the admin panel and call this API
// cross-origin (adminPanelOrigins setting). Only https origins count.
export async function approvedAdminOrigins(env) {
  try {
    const list = await getSetting(env, 'adminPanelOrigins');
    if (!Array.isArray(list)) return [];
    return list
      .filter((o) => typeof o === 'string' && /^https:\/\/[a-zA-Z0-9.-]+(:\d+)?$/.test(o))
      .map((o) => o.replace(/\/+$/, ''));
  } catch {
    return [];
  }
}

// True when the request Origin is an approved cross-origin admin panel —
// such logins get SameSite=None cookie AND the token in the response body.
async function isApprovedPanelOrigin(request, env, url) {
  const origin = request.headers.get('Origin');
  if (!origin) return false;
  try {
    if (new URL(origin).host === url.host) return false;
  } catch {
    return false;
  }
  return (await approvedAdminOrigins(env)).includes(origin);
}

// ------------------------------------------------------------- login throttle

async function throttleAllows(env, ip) {
  const row = await env.DB.prepare('SELECT fails, window_start FROM login_throttle WHERE ip = ?1').bind(ip).first();
  if (!row) return true;
  if (Date.now() - Number(row.window_start) >= THROTTLE_WINDOW_MS) return true;
  return Number(row.fails) < THROTTLE_MAX_FAILS;
}

async function recordLoginFail(env, ip) {
  const now = Date.now();
  const row = await env.DB.prepare('SELECT fails, window_start FROM login_throttle WHERE ip = ?1').bind(ip).first();
  if (!row || now - Number(row.window_start) >= THROTTLE_WINDOW_MS) {
    await env.DB.prepare(
      `INSERT INTO login_throttle (ip, fails, window_start) VALUES (?1, 1, ?2)
       ON CONFLICT(ip) DO UPDATE SET fails = 1, window_start = excluded.window_start`
    )
      .bind(ip, now)
      .run();
  } else {
    await env.DB.prepare('UPDATE login_throttle SET fails = fails + 1 WHERE ip = ?1').bind(ip).run();
  }
}

// -------------------------------------------------------------------- login

async function bootstrapAdmin(env) {
  const count = await env.DB.prepare('SELECT COUNT(*) AS n FROM admin_users').first();
  if (count && Number(count.n) > 0) return;
  const initial = env.ADMIN_INITIAL_PASSWORD;
  if (!initial) return;
  const hash = await hashPassword(String(initial));
  await env.DB.prepare(
    `INSERT INTO admin_users (username, password_hash, role, created_at) VALUES ('admin', ?1, 'admin', ?2)
     ON CONFLICT(username) DO NOTHING`
  )
    .bind(hash, Date.now())
    .run();
}

async function handleLogin(request, env, url, ip) {
  if (!(await throttleAllows(env, ip))) {
    return apiError(429, 'rate_limited', 'Too many failed logins; wait 15 minutes');
  }
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');
  const username = String(body.username || '').trim().slice(0, 100);
  const password = typeof body.password === 'string' ? body.password : '';
  if (!username || !password) return apiError(400, 'invalid_input', 'username and password are required');

  await bootstrapAdmin(env);
  const user = await env.DB.prepare('SELECT id, username, password_hash, role FROM admin_users WHERE username = ?1')
    .bind(username)
    .first();
  const ok = user ? await verifyPassword(password, user.password_hash) : false;
  if (!ok) {
    await recordLoginFail(env, ip);
    await audit(env, user ? user.id : null, username, 'login_failed', 'auth', `ip=${ip}`);
    return apiError(401, 'unauthorized', 'Invalid username or password');
  }

  const now = Date.now();
  const token = randomHex(32);
  await env.DB.prepare(
    `INSERT INTO admin_sessions (token, admin_id, username, role, created_at, expires_at, ip)
     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)`
  )
    .bind(token, user.id, user.username, user.role, now, now + SESSION_MS, ip)
    .run();
  await env.DB.prepare('UPDATE admin_users SET last_login_at = ?1 WHERE id = ?2').bind(now, user.id).run();
  await env.DB.prepare('DELETE FROM login_throttle WHERE ip = ?1').bind(ip).run();
  await audit(env, user.id, user.username, 'login', 'auth', `ip=${ip}`);

  // Approved cross-origin panel (e.g. GitHub Pages): SameSite=None cookie AND
  // the token in the body so the panel can use the Authorization header.
  const crossOrigin = await isApprovedPanelOrigin(request, env, url);
  return json(
    crossOrigin ? { ok: true, role: user.role, token } : { ok: true, role: user.role },
    200,
    { 'Set-Cookie': sessionCookie(token, url, SESSION_MS / 1000, crossOrigin) }
  );
}

async function handleLogout(request, env, url) {
  const token = getCookie(request, COOKIE_NAME);
  if (token) {
    const row = await env.DB.prepare('SELECT admin_id, username FROM admin_sessions WHERE token = ?1').bind(token).first();
    await env.DB.prepare('DELETE FROM admin_sessions WHERE token = ?1').bind(token).run();
    if (row) await audit(env, row.admin_id, row.username, 'logout', 'auth', null);
  }
  return json({ ok: true }, 200, { 'Set-Cookie': sessionCookie('', url, 0) });
}

// ------------------------------------------------------------------ helpers

// range=today|yesterday|7d|30d|90d|6m|12m|all -> {since,until} epoch ms.
function rangeToWindow(range) {
  const now = Date.now();
  const utcMidnight = Math.floor(now / DAY_MS) * DAY_MS;
  switch (range) {
    case 'today':
      return { since: utcMidnight, until: now };
    case 'yesterday':
      return { since: utcMidnight - DAY_MS, until: utcMidnight };
    case '30d':
      return { since: now - 30 * DAY_MS, until: now };
    case '90d':
      return { since: now - 90 * DAY_MS, until: now };
    case '6m':
      return { since: now - 182 * DAY_MS, until: now };
    case '12m':
      return { since: now - 365 * DAY_MS, until: now };
    case 'all':
      return { since: 0, until: now };
    case '7d':
    default:
      return { since: now - 7 * DAY_MS, until: now };
  }
}

function pagination(url, defaultSize = 20) {
  let page = toInt(url.searchParams.get('page'), 1);
  if (!page || page < 1) page = 1;
  let pageSize = toInt(url.searchParams.get('pageSize'), defaultSize);
  if (!pageSize || pageSize < 1) pageSize = defaultSize;
  if (pageSize > 100) pageSize = 100;
  return { page, pageSize, offset: (page - 1) * pageSize };
}

const first = async (env, sql, ...binds) => env.DB.prepare(sql).bind(...binds).first();
const rows = async (env, sql, ...binds) => (await env.DB.prepare(sql).bind(...binds).all()).results || [];

// ------------------------------------------------------------------- stats

async function handleStats(env, url) {
  const range = url.searchParams.get('range') || '7d';
  const validRanges = ['today', 'yesterday', '7d', '30d', '90d', '6m', '12m', 'all'];
  if (!validRanges.includes(range)) return apiError(400, 'invalid_input', 'Unknown range');
  const { since, until } = rangeToWindow(range);
  const now = Date.now();

  const installationsTotal = (await first(env, 'SELECT COUNT(*) AS n FROM installations')).n;
  const usersTotal = (await first(env, 'SELECT COUNT(*) AS n FROM users')).n;

  const byPlatformRows = await rows(
    env,
    'SELECT platform, distribution_type, COUNT(*) AS n FROM installations GROUP BY platform, distribution_type'
  );
  const byPlatform = { android: 0, windowsInstaller: 0, windowsPortable: 0 };
  for (const r of byPlatformRows) {
    if (r.platform === 'android') byPlatform.android += r.n;
    else if (r.distribution_type === 'installer') byPlatform.windowsInstaller += r.n;
    else if (r.distribution_type === 'portable') byPlatform.windowsPortable += r.n;
  }

  const dau = (await first(env, 'SELECT COUNT(DISTINCT installation_id) AS n FROM application_events WHERE created_at >= ?1', now - DAY_MS)).n;
  const wau = (await first(env, 'SELECT COUNT(DISTINCT installation_id) AS n FROM application_events WHERE created_at >= ?1', now - 7 * DAY_MS)).n;
  const mau = (await first(env, 'SELECT COUNT(DISTINCT installation_id) AS n FROM application_events WHERE created_at >= ?1', now - 30 * DAY_MS)).n;

  const newUsers = (await first(env, 'SELECT COUNT(*) AS n FROM users WHERE created_at >= ?1 AND created_at <= ?2', since, until)).n;
  const returningUsers = (
    await first(
      env,
      `SELECT COUNT(DISTINCT e.installation_id) AS n
       FROM application_events e
       INNER JOIN installations i ON i.installation_id = e.installation_id
       INNER JOIN users u ON u.id = i.user_id
       WHERE e.created_at >= ?1 AND e.created_at <= ?2 AND u.created_at < ?1`,
      since,
      until
    )
  ).n;
  const launchesTotal = (
    await first(env, 'SELECT COUNT(*) AS n FROM application_events WHERE event_type = ?1 AND created_at >= ?2 AND created_at <= ?3', 'launch', since, until)
  ).n;

  const activeVersions = (
    await rows(
      env,
      `SELECT current_version AS version, COUNT(*) AS count FROM installations
       WHERE status = 'active' AND current_version IS NOT NULL
       GROUP BY current_version ORDER BY count DESC LIMIT 10`
    )
  ).map((r) => ({ version: r.version, count: r.count }));

  // outdatedCount computed in JS (semver compare vs minVersions per platform).
  const settings = await getAllSettings(env);
  const minVersions = settings.minVersions && typeof settings.minVersions === 'object' ? settings.minVersions : {};
  const outdatedRows = await rows(
    env,
    `SELECT platform, current_version, COUNT(*) AS n FROM installations
     WHERE status = 'active' AND current_version IS NOT NULL
     GROUP BY platform, current_version`
  );
  let outdatedCount = 0;
  for (const r of outdatedRows) {
    const min = minVersions[r.platform];
    if (min && semverLessSafe(r.current_version, min)) outdatedCount += r.n;
  }

  const latestReleases = (
    await rows(
      env,
      `SELECT version, platform, distribution_type, published_at FROM releases
       WHERE status = 'published' ORDER BY published_at DESC LIMIT 5`
    )
  ).map((r) => ({ version: r.version, platform: r.platform, distributionType: r.distribution_type, publishedAt: r.published_at }));

  const sent = (await first(env, "SELECT COUNT(*) AS n FROM notifications WHERE status IN ('active','scheduled')")).n;
  const delivered = (await first(env, "SELECT COUNT(*) AS n FROM notification_deliveries WHERE delivery_status = 'delivered'")).n;
  const read = (await first(env, "SELECT COUNT(*) AS n FROM notification_deliveries WHERE delivery_status = 'read'")).n;

  return json({
    installationsTotal,
    usersTotal,
    byPlatform,
    dau,
    wau,
    mau,
    newUsers,
    returningUsers,
    launchesTotal,
    activeVersions,
    outdatedCount,
    latestReleases,
    notificationStats: { sent, delivered, read },
    health: { db: 'ok' },
  });
}

function semverLessSafe(a, b) {
  try {
    return semverLess(String(a), String(b));
  } catch {
    return false;
  }
}

// -------------------------------------------------------------------- users

async function handleUsersList(env, url) {
  const { page, pageSize, offset } = pagination(url);
  const query = url.searchParams.get('query');
  const status = url.searchParams.get('status');
  if (status !== null && status !== '' && !['active', 'blocked'].includes(status)) {
    return apiError(400, 'invalid_input', 'status must be active or blocked');
  }
  const pattern = query ? `%${likeEscape(query)}%` : null;
  const where = `WHERE (?1 IS NULL OR u.anonymous_user_id LIKE ?1 ESCAPE '\\')
                 AND (?2 IS NULL OR u.status = ?2)`;

  const total = (await first(env, `SELECT COUNT(*) AS n FROM users u ${where}`, pattern, status || null)).n;
  const items = (
    await rows(
      env,
      `SELECT u.id, u.anonymous_user_id, u.created_at, u.last_active_at, u.status,
              (SELECT COUNT(*) FROM installations i WHERE i.user_id = u.id) AS installations_count
       FROM users u ${where}
       ORDER BY u.created_at DESC LIMIT ?3 OFFSET ?4`,
      pattern,
      status || null,
      pageSize,
      offset
    )
  ).map((r) => ({
    id: r.id,
    anonymousUserId: r.anonymous_user_id,
    createdAt: r.created_at,
    lastActiveAt: r.last_active_at,
    status: r.status,
    installationsCount: r.installations_count,
  }));
  return json({ total, page, pageSize, items });
}

async function handleUserStatus(request, env, admin, id) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');
  const status = String(body.status || '');
  if (!['active', 'blocked'].includes(status)) return apiError(400, 'invalid_input', 'status must be active or blocked');
  const res = await env.DB.prepare('UPDATE users SET status = ?1 WHERE id = ?2').bind(status, id).run();
  if (!res.meta || res.meta.changes === 0) return apiError(404, 'not_found', 'Unknown user');
  await audit(env, admin.adminId, admin.username, 'user_status', `user:${id}`, `status=${status}`);
  return json({ ok: true });
}

// ------------------------------------------------------------- installations

function installationRow(r) {
  return {
    id: r.id,
    installationId: r.installation_id,
    userId: r.user_id,
    platform: r.platform,
    distributionType: r.distribution_type,
    currentVersion: r.current_version,
    deviceLabel: r.device_label,
    country: r.country,
    firstSeenAt: r.first_seen_at,
    lastSeenAt: r.last_seen_at,
    lastUpdateCheckAt: r.last_update_check_at,
    status: r.status,
    notificationPermission: r.notification_permission,
  };
}

const INSTALLATION_FILTERS = `WHERE (?1 IS NULL OR installation_id LIKE ?1 ESCAPE '\\'
                                    OR device_label LIKE ?1 ESCAPE '\\')
             AND (?2 IS NULL OR platform = ?2)
             AND (?3 IS NULL OR distribution_type = ?3)
             AND (?4 IS NULL OR current_version = ?4)
             AND (?5 IS NULL OR status = ?5)
             AND (?6 IS NULL OR last_seen_at >= ?6)`;

async function handleInstallationsList(env, url) {
  const { page, pageSize, offset } = pagination(url);
  const q = url.searchParams;
  const query = q.get('query');
  const platform = q.get('platform');
  const distributionType = q.get('distributionType');
  const version = q.get('version');
  const status = q.get('status');
  const lastSeenWithin = q.get('lastSeenWithin');
  if (platform && !PLATFORMS.includes(platform)) return apiError(400, 'invalid_input', 'Unknown platform');
  if (distributionType && !DISTRIBUTIONS.includes(distributionType)) return apiError(400, 'invalid_input', 'Unknown distributionType');
  if (status && !['active', 'revoked', 'blocked'].includes(status)) return apiError(400, 'invalid_input', 'Unknown status');
  let lastSeenSince = null;
  if (lastSeenWithin) {
    const days = { '1d': 1, '7d': 7, '30d': 30 }[lastSeenWithin];
    if (!days) return apiError(400, 'invalid_input', 'lastSeenWithin must be 1d, 7d or 30d');
    lastSeenSince = Date.now() - days * DAY_MS;
  }
  const pattern = query ? `%${likeEscape(query)}%` : null;
  const binds = [pattern, platform || null, distributionType || null, version || null, status || null, lastSeenSince];

  const total = (await first(env, `SELECT COUNT(*) AS n FROM installations ${INSTALLATION_FILTERS}`, ...binds)).n;
  const items = (
    await rows(
      env,
      `SELECT * FROM installations ${INSTALLATION_FILTERS} ORDER BY last_seen_at DESC LIMIT ?7 OFFSET ?8`,
      ...binds,
      pageSize,
      offset
    )
  ).map(installationRow);
  return json({ total, page, pageSize, items });
}

async function handleInstallationDetail(env, idParam) {
  let row = null;
  if (/^\d+$/.test(idParam)) {
    row = await first(env, 'SELECT * FROM installations WHERE id = ?1', Number(idParam));
  }
  if (!row) row = await first(env, 'SELECT * FROM installations WHERE installation_id = ?1', idParam);
  if (!row) return apiError(404, 'not_found', 'Unknown installation');

  const user = row.user_id
    ? await first(env, 'SELECT id, anonymous_user_id, created_at, last_active_at, status FROM users WHERE id = ?1', row.user_id)
    : null;
  const events = (
    await rows(
      env,
      `SELECT event_id, event_type, application_version, metadata, client_ts, created_at
       FROM application_events WHERE installation_id = ?1 ORDER BY created_at DESC LIMIT 100`,
      row.installation_id
    )
  ).map((e) => {
    let metadata = null;
    try {
      metadata = e.metadata ? JSON.parse(e.metadata) : null;
    } catch {
      metadata = null;
    }
    return {
      eventId: e.event_id,
      eventType: e.event_type,
      applicationVersion: e.application_version,
      metadata,
      clientTs: e.client_ts,
      createdAt: e.created_at,
    };
  });
  const deliveries = (
    await rows(
      env,
      `SELECT notification_id, delivery_status, delivered_at, read_at, updated_at
       FROM notification_deliveries WHERE installation_id = ?1 ORDER BY updated_at DESC LIMIT 100`,
      row.installation_id
    )
  ).map((d) => ({
    notificationId: d.notification_id,
    deliveryStatus: d.delivery_status,
    deliveredAt: d.delivered_at,
    readAt: d.read_at,
    updatedAt: d.updated_at,
  }));

  return json({
    installation: installationRow(row),
    user: user
      ? {
          id: user.id,
          anonymousUserId: user.anonymous_user_id,
          createdAt: user.created_at,
          lastActiveAt: user.last_active_at,
          status: user.status,
        }
      : null,
    events,
    deliveries,
  });
}

async function handleInstallationStatus(request, env, admin, idParam) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');
  const status = String(body.status || '');
  if (!['active', 'revoked'].includes(status)) return apiError(400, 'invalid_input', 'status must be active or revoked');

  let row = null;
  if (/^\d+$/.test(idParam)) row = await first(env, 'SELECT id, installation_id FROM installations WHERE id = ?1', Number(idParam));
  if (!row) row = await first(env, 'SELECT id, installation_id FROM installations WHERE installation_id = ?1', idParam);
  if (!row) return apiError(404, 'not_found', 'Unknown installation');

  await env.DB.prepare('UPDATE installations SET status = ?1 WHERE id = ?2').bind(status, row.id).run();
  await audit(env, admin.adminId, admin.username, 'installation_status', `installation:${row.installation_id}`, `status=${status}`);
  return json({ ok: true });
}

// ---------------------------------------------------------------- analytics

const CHANNEL_MAP = {
  android: ['android', 'apk'],
  installer: ['windows', 'installer'],
  portable: ['windows', 'portable'],
};

async function handleAnalytics(env, url, channel) {
  const chan = CHANNEL_MAP[channel];
  if (!chan) return apiError(404, 'not_found', 'Unknown channel (android|installer|portable)');
  const [platform, distributionType] = chan;
  const range = url.searchParams.get('range') || '7d';
  const validRanges = ['today', 'yesterday', '7d', '30d', '90d', '6m', '12m', 'all'];
  if (!validRanges.includes(range)) return apiError(400, 'invalid_input', 'Unknown range');
  const { since, until } = rangeToWindow(range);
  const now = Date.now();

  const daily = async (sql, ...binds) =>
    rows(env, sql, ...binds).then((rs) => rs.map((r) => ({ date: r.day, count: r.count })));

  const dauSeries = await daily(
    `SELECT strftime('%Y-%m-%d', e.created_at/1000, 'unixepoch') AS day,
            COUNT(DISTINCT e.installation_id) AS count
     FROM application_events e
     INNER JOIN installations i ON i.installation_id = e.installation_id
     WHERE e.event_type IN ('launch','first_launch')
       AND i.platform = ?1 AND i.distribution_type = ?2
       AND e.created_at >= ?3 AND e.created_at <= ?4
     GROUP BY day ORDER BY day ASC`,
    platform,
    distributionType,
    since,
    until
  );
  const newSeries = await daily(
    `SELECT strftime('%Y-%m-%d', first_seen_at/1000, 'unixepoch') AS day, COUNT(*) AS count
     FROM installations
     WHERE platform = ?1 AND distribution_type = ?2 AND first_seen_at >= ?3 AND first_seen_at <= ?4
     GROUP BY day ORDER BY day ASC`,
    platform,
    distributionType,
    since,
    until
  );
  const versionDistribution = (
    await rows(
      env,
      `SELECT current_version AS version, COUNT(*) AS count FROM installations
       WHERE platform = ?1 AND distribution_type = ?2 AND current_version IS NOT NULL
       GROUP BY current_version ORDER BY count DESC`,
      platform,
      distributionType
    )
  ).map((r) => ({ version: r.version, count: r.count }));

  // Retention D1/D7/D30: cohort first seen [now-(N+1)d, now-Nd); retained when
  // any event happened at/after first_seen + N days. null when cohort empty.
  const retention = {};
  for (const n of [1, 7, 30]) {
    const winStart = now - (n + 1) * DAY_MS;
    const winEnd = now - n * DAY_MS;
    const r = await first(
      env,
      `SELECT COUNT(*) AS cohort,
              COALESCE(SUM(CASE WHEN EXISTS (
                 SELECT 1 FROM application_events e
                 WHERE e.installation_id = installations.installation_id
                   AND e.created_at >= installations.first_seen_at + ?1
              ) THEN 1 ELSE 0 END), 0) AS retained
       FROM installations
       WHERE platform = ?2 AND distribution_type = ?3 AND first_seen_at >= ?4 AND first_seen_at < ?5`,
      n * DAY_MS,
      platform,
      distributionType,
      winStart,
      winEnd
    );
    const cohort = r ? Number(r.cohort) : 0;
    const retained = r ? Number(r.retained) : 0;
    retention[`d${n}`] = cohort > 0 ? Math.round((100 * retained) / cohort) : null;
  }

  const countEvents = async (eventType) => {
    const r = await first(
      env,
      `SELECT COUNT(*) AS n FROM application_events e
       INNER JOIN installations i ON i.installation_id = e.installation_id
       WHERE e.event_type = ?1 AND i.platform = ?2 AND i.distribution_type = ?3
         AND e.created_at >= ?4 AND e.created_at <= ?5`,
      eventType,
      platform,
      distributionType,
      since,
      until
    );
    return r ? r.n : 0;
  };
  const launchesTotal = await countEvents('launch');
  const updateChecks = await countEvents('update_check');
  const updateDownloads = await countEvents('update_download_started');

  return json({
    dauSeries,
    newSeries,
    versionDistribution,
    retention,
    launchesTotal,
    updateChecks,
    updateDownloads,
  });
}

// ----------------------------------------------------------------- releases

function releaseRow(r) {
  return {
    id: r.id,
    platform: r.platform,
    distributionType: r.distribution_type,
    version: r.version,
    releaseNotes: r.release_notes,
    downloadUrl: r.download_url,
    fileName: r.file_name,
    fileSize: r.file_size,
    sha256: r.sha256,
    signature: r.signature,
    minimumVersion: r.minimum_version,
    mandatory: r.mandatory === 1,
    status: r.status,
    gitflicReleaseId: r.gitflic_release_id,
    gitflicFileUuid: r.gitflic_file_uuid,
    publishedAt: r.published_at,
    createdAt: r.created_at,
    updatedAt: r.updated_at,
  };
}

async function handleReleasesList(env, url) {
  const { page, pageSize, offset } = pagination(url);
  const total = (await first(env, 'SELECT COUNT(*) AS n FROM releases')).n;
  const items = (await rows(env, 'SELECT * FROM releases ORDER BY created_at DESC LIMIT ?1 OFFSET ?2', pageSize, offset)).map(releaseRow);
  return json({ total, page, pageSize, items });
}

const SHA256_RE = /^[0-9a-f]{64}$/i;

async function handleReleaseCreate(request, env, admin) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const platform = String(body.platform || '');
  const distributionType = String(body.distributionType || '');
  const version = String(body.version || '');
  if (!PLATFORMS.includes(platform)) return apiError(400, 'invalid_input', 'platform must be android or windows');
  if (!DISTRIBUTIONS.includes(distributionType)) return apiError(400, 'invalid_input', 'distributionType must be apk, installer or portable');
  if (!/^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.test(version)) return apiError(400, 'invalid_input', 'version must be MAJOR.MINOR.PATCH');

  const status = body.status === undefined ? 'draft' : String(body.status);
  if (!RELEASE_STATUSES.includes(status)) return apiError(400, 'invalid_input', 'status must be draft, published or archived');
  const mandatory = body.mandatory === true ? 1 : 0;
  const notes = body.releaseNotes === undefined || body.releaseNotes === null ? null : String(body.releaseNotes).slice(0, 5000);
  const downloadUrl = body.downloadUrl === undefined || body.downloadUrl === null ? null : String(body.downloadUrl).slice(0, 1000);
  const fileName = body.fileName === undefined || body.fileName === null ? null : String(body.fileName).slice(0, 200);
  const fileSize = body.fileSize === undefined || body.fileSize === null ? null : toInt(body.fileSize, null);
  if (body.fileSize !== undefined && body.fileSize !== null && fileSize === null) {
    return apiError(400, 'invalid_input', 'fileSize must be an integer');
  }
  let sha256 = body.sha256 === undefined || body.sha256 === null || body.sha256 === '' ? null : String(body.sha256);
  if (sha256 && !SHA256_RE.test(sha256)) return apiError(400, 'invalid_input', 'sha256 must be 64 hex characters');
  let minimumVersion = null;
  if (body.minimumVersion !== undefined && body.minimumVersion !== null && body.minimumVersion !== '') {
    minimumVersion = String(body.minimumVersion);
    if (!/^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.test(minimumVersion)) {
      return apiError(400, 'invalid_input', 'minimumVersion must be MAJOR.MINOR.PATCH');
    }
  }
  const now = Date.now();
  try {
    const res = await env.DB.prepare(
      `INSERT INTO releases (product, platform, distribution_type, version, release_notes, download_url, file_name,
         file_size, sha256, signature, minimum_version, mandatory, status, published_at, created_at, updated_at)
       VALUES ('miliconfig', ?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, 'unsigned', ?9, ?10, ?11, ?12, ?13, ?13)`
    )
      .bind(
        platform,
        distributionType,
        version,
        notes,
        downloadUrl,
        fileName,
        fileSize,
        sha256,
        minimumVersion,
        mandatory,
        status,
        status === 'published' ? now : null,
        now
      )
      .run();
    await audit(env, admin.adminId, admin.username, 'release_create', `release:${platform}/${distributionType}/${version}`, `status=${status}`);
    return json({ ok: true, id: res.meta ? res.meta.last_row_id : null }, 201);
  } catch (e) {
    if (String((e && e.message) || e).includes('UNIQUE')) {
      return apiError(409, 'conflict', 'A release with this platform, distributionType and version already exists');
    }
    throw e;
  }
}

async function handleReleaseUpdate(request, env, admin, id) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');
  const row = await first(env, 'SELECT * FROM releases WHERE id = ?1', id);
  if (!row) return apiError(404, 'not_found', 'Unknown release');

  const status = body.status === undefined ? row.status : String(body.status);
  if (!RELEASE_STATUSES.includes(status)) return apiError(400, 'invalid_input', 'status must be draft, published or archived');
  const mandatory = body.mandatory === undefined ? row.mandatory : body.mandatory === true ? 1 : 0;
  const now = Date.now();
  await env.DB.prepare(
    `UPDATE releases SET status = ?1, mandatory = ?2,
       published_at = CASE WHEN ?1 = 'published' THEN COALESCE(published_at, ?3) ELSE published_at END,
       updated_at = ?3
     WHERE id = ?4`
  )
    .bind(status, mandatory, now, id)
    .run();
  await audit(env, admin.adminId, admin.username, 'release_update', `release:${id}`, `status=${status} mandatory=${mandatory === 1}`);
  return json({ ok: true });
}

// ---------------------------------------------------------------- gitflic

async function handleGitflicSync(env, admin) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  try {
    const result = await syncReleases(env);
    await audit(env, admin.adminId, admin.username, 'gitflic_sync', result.project, `synced=${result.synced}`);
    return json({ ok: true, synced: result.synced, channels: result.channels, detail: result.project });
  } catch (e) {
    const code = String((e && e.message) || e).slice(0, 80);
    return json({ error: { code: 'gitflic_error', message: code } }, 502);
  }
}

async function handleGithubSync(env, admin) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  try {
    const result = await syncGithubReleases(env);
    await audit(env, admin.adminId, admin.username, 'github_sync', result.repo, `synced=${result.synced}`);
    return json({ ok: true, synced: result.synced, channels: result.channels, detail: result.repo });
  } catch (e) {
    const code = String((e && e.message) || e).slice(0, 80);
    return json({ error: { code: 'github_error', message: code } }, 502);
  }
}

async function handleGithubPushSite(request, env, admin) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  let branch = null;
  try {
    const body = await readJsonBody(request);
    if (body && typeof body.branch === 'string' && body.branch.trim()) branch = body.branch.trim();
  } catch {
    // no body — fall back to the githubBranch setting
  }
  if (!branch) {
    try {
      branch = (await getSetting(env, 'githubBranch')) || 'main';
    } catch {
      branch = 'main';
    }
  }
  try {
    const result = await pushSite(env, branch);
    await audit(env, admin.adminId, admin.username, 'github_push_site', result.repo, `branch=${result.branch} files=${result.pushed.length}`);
    return json({ ok: true, ...result });
  } catch (e) {
    const code = String((e && e.message) || e).slice(0, 120);
    return json({ error: { code: 'github_error', message: code } }, 502);
  }
}

// ------------------------------------------------------- change own password

async function handlePasswordChange(request, env, admin) {
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');
  const current = typeof body.currentPassword === 'string' ? body.currentPassword : '';
  const next = typeof body.newPassword === 'string' ? body.newPassword : '';
  if (!current || !next) return apiError(400, 'invalid_input', 'currentPassword and newPassword are required');
  if (next.length < 8 || next.length > 200) {
    return apiError(400, 'invalid_input', 'newPassword must be 8..200 characters');
  }
  const row = await env.DB.prepare('SELECT password_hash FROM admin_users WHERE id = ?1').bind(admin.adminId).first();
  if (!row) return apiError(401, 'unauthorized', 'Session invalid');
  if (!(await verifyPassword(current, row.password_hash))) {
    await audit(env, admin.adminId, admin.username, 'password_change_failed', 'auth', 'wrong current password');
    return apiError(400, 'invalid_input', 'Current password is incorrect');
  }
  const hash = await hashPassword(next);
  await env.DB.prepare('UPDATE admin_users SET password_hash = ?1 WHERE id = ?2').bind(hash, admin.adminId).run();
  // Every other session dies; the current one (cookie or bearer) stays valid.
  await env.DB.prepare('DELETE FROM admin_sessions WHERE admin_id = ?1 AND token != ?2')
    .bind(admin.adminId, admin.token)
    .run();
  await audit(env, admin.adminId, admin.username, 'password_change', 'auth', '');
  return json({ ok: true });
}

// ------------------------------------------------------------- notifications

function notificationRow(r) {
  return {
    id: r.id,
    title: r.title,
    message: r.message,
    notificationType: r.notification_type,
    targetPlatform: r.target_platform,
    targetVersion: r.target_version,
    destinationUrl: r.destination_url,
    scheduledAt: r.scheduled_at,
    expiresAt: r.expires_at,
    priority: r.priority,
    status: r.status,
    createdAt: r.created_at,
  };
}

function validTargetVersion(tv) {
  if (tv === 'all') return true;
  if (tv.startsWith('<=') || tv.startsWith('=<')) {
    return /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.test(tv.slice(2).trim());
  }
  return /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/.test(tv);
}

async function handleNotificationsList(env, url) {
  const { page, pageSize, offset } = pagination(url);
  const total = (await first(env, 'SELECT COUNT(*) AS n FROM notifications')).n;
  const items = (
    await rows(env, 'SELECT * FROM notifications ORDER BY created_at DESC LIMIT ?1 OFFSET ?2', pageSize, offset)
  ).map(notificationRow);
  return json({ total, page, pageSize, items });
}

async function handleNotificationCreate(request, env, admin) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');

  const title = String(body.title || '').trim().slice(0, 200);
  const message = String(body.message || '').trim().slice(0, 2000);
  if (!title || !message) return apiError(400, 'invalid_input', 'title and message are required');
  const notificationType = String(body.notificationType || 'general_announcement');
  if (!NOTIFICATION_TYPES.includes(notificationType)) {
    return apiError(400, 'invalid_input', 'Unknown notificationType');
  }
  const targetPlatform = body.targetPlatform === undefined ? 'all' : String(body.targetPlatform);
  if (!TARGET_PLATFORMS.includes(targetPlatform)) return apiError(400, 'invalid_input', 'Unknown targetPlatform');
  const targetVersion = body.targetVersion === undefined || body.targetVersion === '' ? 'all' : String(body.targetVersion);
  if (!validTargetVersion(targetVersion)) {
    return apiError(400, 'invalid_input', 'targetVersion must be "all", a semver or "<=semver"');
  }
  let destinationUrl = null;
  if (body.destinationUrl !== undefined && body.destinationUrl !== null && body.destinationUrl !== '') {
    destinationUrl = String(body.destinationUrl);
    if (!/^https?:\/\//i.test(destinationUrl)) return apiError(400, 'invalid_input', 'destinationUrl must be an http(s) URL');
  }
  const priority = body.priority === undefined ? 'normal' : String(body.priority);
  if (!PRIORITIES.includes(priority)) return apiError(400, 'invalid_input', 'priority must be normal or high');
  let scheduledAt = null;
  if (body.scheduledAt !== undefined && body.scheduledAt !== null && body.scheduledAt !== '') {
    scheduledAt = toInt(body.scheduledAt, null);
    if (scheduledAt === null || scheduledAt < 0) return apiError(400, 'invalid_input', 'scheduledAt must be epoch ms');
  }
  let expiresAt = null;
  if (body.expiresAt !== undefined && body.expiresAt !== null && body.expiresAt !== '') {
    expiresAt = toInt(body.expiresAt, null);
    if (expiresAt === null || expiresAt < 0) return apiError(400, 'invalid_input', 'expiresAt must be epoch ms');
  }
  const status = scheduledAt ? 'scheduled' : 'active';
  const res = await env.DB.prepare(
    `INSERT INTO notifications (title, message, notification_type, target_platform, target_version,
       destination_url, scheduled_at, expires_at, priority, status, created_by, created_at)
     VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12)`
  )
    .bind(
      title,
      message,
      notificationType,
      targetPlatform,
      targetVersion,
      destinationUrl,
      scheduledAt,
      expiresAt,
      priority,
      status,
      admin.adminId,
      Date.now()
    )
    .run();
  await audit(env, admin.adminId, admin.username, 'notification_create', `notification:${res.meta ? res.meta.last_row_id : '?'}`, `type=${notificationType} platform=${targetPlatform}`);
  return json({ ok: true, id: res.meta ? res.meta.last_row_id : null });
}

async function handleNotificationCancel(env, admin, id) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  const res = await env.DB.prepare("UPDATE notifications SET status = 'cancelled' WHERE id = ?1 AND status != 'cancelled'")
    .bind(id)
    .run();
  if (!res.meta || res.meta.changes === 0) return apiError(404, 'not_found', 'Unknown or already cancelled notification');
  await audit(env, admin.adminId, admin.username, 'notification_cancel', `notification:${id}`, null);
  return json({ ok: true });
}

// ----------------------------------------------------------------- settings

const SETTING_VALIDATORS = {
  websiteUrl: (v) => typeof v === 'string',
  approvedDomains: (v) => Array.isArray(v) && v.every((d) => typeof d === 'string'),
  minVersions: (v) =>
    v && typeof v === 'object' && !Array.isArray(v) &&
    typeof v.android === 'string' && typeof v.windows === 'string',
  updateEnforcement: (v) => typeof v === 'boolean',
  maintenanceMode: (v) => typeof v === 'boolean',
  updateCheckIntervalMin: (v) => Number.isInteger(v) && v >= 1,
  announcement: (v) => v === null || (v && typeof v === 'object' && !Array.isArray(v) && typeof v.title === 'string' && typeof v.message === 'string'),
  doh: (v) => v && typeof v === 'object' && !Array.isArray(v) && typeof v.enabled === 'boolean' && typeof v.endpoint === 'string',
  landingUrl: (v) => typeof v === 'string',
  downloadPageUrl: (v) => typeof v === 'string',
  gitflicProject: (v) => typeof v === 'string' && v.includes('/'),
  githubRepo: (v) => typeof v === 'string' && (v === '' || /^[\w.-]+\/[\w.-]+$/.test(v)),
  githubBranch: (v) => typeof v === 'string' && /^[A-Za-z0-9._/-]{1,100}$/.test(v),
  adminPanelOrigins: (v) =>
    Array.isArray(v) && v.every((o) => typeof o === 'string' && /^https:\/\/[a-zA-Z0-9.-]+(:\d+)?$/.test(o)),
  retentionDays: (v) => Number.isInteger(v) && v >= 1,
};

async function handleSettingsGet(env) {
  const all = await getAllSettings(env);
  const versions = await rows(env, 'SELECT setting_key, version FROM application_settings');
  const settings = {};
  const keys = [];
  for (const key of SETTING_KEYS) {
    keys.push(key);
    if (key in all) {
      const v = versions.find((r) => r.setting_key === key);
      settings[key] = { value: all[key], version: v ? v.version : 1 };
    }
  }
  return json({ settings, keys });
}

async function handleSettingPut(request, env, admin, key) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  if (!SETTING_KEYS.includes(key)) return apiError(404, 'not_found', 'Unknown setting key');
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object' || !('value' in body)) {
    return apiError(400, 'invalid_input', 'Body must be {"value":...}');
  }
  const value = body.value;
  const validator = SETTING_VALIDATORS[key];
  if (!validator(value)) return apiError(400, 'invalid_input', `Invalid value for setting ${key}`);
  const note = body.note === undefined || body.note === null ? null : String(body.note).slice(0, 500);
  const version = await setSetting(env, key, value, admin.username, note);
  await audit(env, admin.adminId, admin.username, 'settings_update', `setting:${key}`, `version=${version}`);
  return json({ ok: true, key, version });
}

async function handleSettingHistory(env, key) {
  if (!SETTING_KEYS.includes(key)) return apiError(404, 'not_found', 'Unknown setting key');
  const history = await getSettingHistory(env, key);
  return json(history);
}

async function handleSettingRollback(request, env, admin, key) {
  const roleErr = requireAdminRole(admin);
  if (roleErr) return roleErr;
  if (!SETTING_KEYS.includes(key)) return apiError(404, 'not_found', 'Unknown setting key');
  const body = await readJsonBody(request);
  if (!body || typeof body !== 'object') return apiError(400, 'invalid_input', 'Invalid JSON body');
  const version = toInt(body.version, null);
  if (!version || version < 1) return apiError(400, 'invalid_input', 'version must be a positive integer');
  const result = await rollbackSetting(env, key, version, admin.username);
  if (!result) return apiError(404, 'not_found', 'No history entry with that version');
  await audit(env, admin.adminId, admin.username, 'settings_rollback', `setting:${key}`, `to_version=${version}`);
  return json({ ok: true, key, version: result.version, value: result.value });
}

// --------------------------------------------------------------- audit logs

async function handleAuditLogs(env, url) {
  const { page, pageSize, offset } = pagination(url);
  const action = url.searchParams.get('action');
  const total = (await first(env, 'SELECT COUNT(*) AS n FROM admin_audit_logs WHERE (?1 IS NULL OR action = ?1)', action || null)).n;
  const items = (
    await rows(
      env,
      `SELECT id, admin_id, admin_name, action, target, details, created_at FROM admin_audit_logs
       WHERE (?1 IS NULL OR action = ?1)
       ORDER BY created_at DESC LIMIT ?2 OFFSET ?3`,
      action || null,
      pageSize,
      offset
    )
  ).map((r) => ({
    id: r.id,
    adminId: r.admin_id,
    adminName: r.admin_name,
    action: r.action,
    target: r.target,
    details: r.details,
    createdAt: r.created_at,
  }));
  return json({ total, page, pageSize, items });
}

// ------------------------------------------------------------- system health

async function handleSystemHealth(env) {
  let db = 'error';
  try {
    await env.DB.prepare('SELECT 1 AS x').first();
    db = 'ok';
  } catch {
    db = 'error';
  }
  let kv = 'unbound';
  const kvBinding = env.RATE_LIMIT;
  if (kvBinding && typeof kvBinding.get === 'function') {
    try {
      const probeKey = `health:${Date.now()}`;
      await kvBinding.put(probeKey, '1', { expirationTtl: 60 });
      const v = await kvBinding.get(probeKey);
      await kvBinding.delete(probeKey);
      kv = v === '1' ? 'ok' : 'error';
    } catch {
      kv = 'error';
    }
  }
  let gitflicToken = 'missing';
  try {
    gitflicToken = await tokenStatus(env);
  } catch {
    gitflicToken = 'invalid';
  }
  let githubToken = 'missing';
  try {
    githubToken = await githubTokenStatus(env);
  } catch {
    githubToken = 'invalid';
  }
  return json({ db, kv, gitflicToken, githubToken, time: Date.now() });
}

// -------------------------------------------------------------------- router

export async function handleAdminApi(request, env, ctx, url) {
  let p = url.pathname;
  if (p === '/admin/api/v1' || p.startsWith('/admin/api/v1/')) {
    p = p.slice('/admin/api/v1'.length) || '/';
  } else {
    return apiError(404, 'not_found', 'Unknown admin API path');
  }
  p = p.replace(/\/+$/, '') || '/';
  const method = request.method;

  // CSRF defense 1: custom header on every admin API request.
  if (request.headers.get('X-Requested-With') !== 'XMLHttpRequest') {
    return apiError(403, 'forbidden', 'X-Requested-With: XMLHttpRequest header is required');
  }
  // CSRF defense 2: same-origin Origin header on mutations — or an origin the
  // owner approved for the hosted admin panel (adminPanelOrigins).
  if (method === 'POST' || method === 'PUT') {
    const origin = request.headers.get('Origin');
    if (!origin) return apiError(403, 'forbidden', 'Origin header is required');
    let ok = false;
    try {
      ok = new URL(origin).host === url.host;
    } catch {
      ok = false;
    }
    if (!ok) ok = (await approvedAdminOrigins(env)).includes(origin);
    if (!ok) return apiError(403, 'forbidden', 'Cross-origin requests are not allowed');
  }

  const ip = getClientIp(request);

  if (p === '/auth/login' && method === 'POST') return handleLogin(request, env, url, ip);

  const auth = await requireAuth(request, env);
  if (auth.error) return auth.error;
  const admin = auth.admin;

  if (p === '/auth/logout' && method === 'POST') return handleLogout(request, env, url);
  if (p === '/auth/me' && method === 'GET') return json({ username: admin.username, role: admin.role });
  if (p === '/auth/password' && method === 'POST') return handlePasswordChange(request, env, admin);

  if (p === '/stats/overview' && method === 'GET') return handleStats(env, url);

  if (p === '/users' && method === 'GET') return handleUsersList(env, url);
  const userStatus = p.match(/^\/users\/(\d+)\/status$/);
  if (userStatus && method === 'POST') return handleUserStatus(request, env, admin, Number(userStatus[1]));

  if (p === '/installations' && method === 'GET') return handleInstallationsList(env, url);
  const instStatus = p.match(/^\/installations\/([A-Za-z0-9-]+)\/status$/);
  if (instStatus && method === 'POST') return handleInstallationStatus(request, env, admin, instStatus[1]);
  const instDetail = p.match(/^\/installations\/([A-Za-z0-9-]+)$/);
  if (instDetail && method === 'GET') return handleInstallationDetail(env, instDetail[1]);

  if (p === '/analytics' || p.startsWith('/analytics/')) {
    const channel = p === '/analytics' ? '' : p.slice('/analytics/'.length);
    if (method === 'GET') return handleAnalytics(env, url, channel);
  }

  if (p === '/releases' && method === 'GET') return handleReleasesList(env, url);
  if (p === '/releases' && method === 'POST') return handleReleaseCreate(request, env, admin);
  const releasePut = p.match(/^\/releases\/(\d+)$/);
  if (releasePut && method === 'PUT') return handleReleaseUpdate(request, env, admin, Number(releasePut[1]));

  if (p === '/gitflic/sync' && method === 'POST') return handleGitflicSync(env, admin);

  if (p === '/github/sync' && method === 'POST') return handleGithubSync(env, admin);
  if (p === '/github/push-site' && method === 'POST') return handleGithubPushSite(request, env, admin);

  if (p === '/notifications' && method === 'GET') return handleNotificationsList(env, url);
  if (p === '/notifications' && method === 'POST') return handleNotificationCreate(request, env, admin);
  const notifCancel = p.match(/^\/notifications\/(\d+)\/cancel$/);
  if (notifCancel && method === 'POST') return handleNotificationCancel(env, admin, Number(notifCancel[1]));

  if (p === '/settings' && method === 'GET') return handleSettingsGet(env);
  if (p.startsWith('/settings/')) {
    const rest = p.slice('/settings/'.length);
    if (rest === '' || rest.includes('/')) {
      const roll = rest.match(/^([^/]+)\/rollback$/);
      if (roll && method === 'POST') return handleSettingRollback(request, env, admin, roll[1]);
      const hist = rest.match(/^([^/]+)\/history$/);
      if (hist && method === 'GET') return handleSettingHistory(env, hist[1]);
      return apiError(404, 'not_found', 'Unknown settings path');
    }
    if (method === 'PUT') return handleSettingPut(request, env, admin, rest);
    if (method === 'GET') return handleSettingHistory(env, rest);
  }

  if (p === '/audit-logs' && method === 'GET') return handleAuditLogs(env, url);
  if (p === '/system/health' && method === 'GET') return handleSystemHealth(env);

  return apiError(404, 'not_found', 'Unknown admin API endpoint');
}
