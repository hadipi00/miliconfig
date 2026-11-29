// MiliConfig worker — D1 store: schema init, settings (versioned + history),
// rollback support, audit log. Statements in SCHEMA_SQL are copied verbatim
// from cloudflare/migrations/0001_init.sql (kept in sync with that file).

export const SCHEMA_SQL = [
  `CREATE TABLE IF NOT EXISTS users (
  id                INTEGER PRIMARY KEY AUTOINCREMENT,
  anonymous_user_id TEXT NOT NULL UNIQUE,
  created_at        INTEGER NOT NULL,
  last_active_at    INTEGER NOT NULL,
  status            TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','blocked'))
)`,
  `CREATE INDEX IF NOT EXISTS idx_users_last_active ON users (last_active_at)`,

  `CREATE TABLE IF NOT EXISTS installations (
  id                     INTEGER PRIMARY KEY AUTOINCREMENT,
  installation_id        TEXT NOT NULL UNIQUE,
  user_id                INTEGER REFERENCES users(id) ON DELETE SET NULL,
  platform               TEXT NOT NULL CHECK (platform IN ('android','windows')),
  distribution_type      TEXT NOT NULL CHECK (distribution_type IN ('apk','installer','portable')),
  current_version        TEXT,
  device_label           TEXT,
  country                TEXT,
  first_seen_at          INTEGER NOT NULL,
  last_seen_at           INTEGER NOT NULL,
  last_update_check_at   INTEGER,
  status                 TEXT NOT NULL DEFAULT 'active' CHECK (status IN ('active','revoked','blocked')),
  client_key_hash        TEXT,
  notification_token     TEXT,
  notification_permission TEXT NOT NULL DEFAULT 'unknown' CHECK (notification_permission IN ('granted','denied','unknown'))
)`,
  `CREATE INDEX IF NOT EXISTS idx_installs_last_seen ON installations (last_seen_at)`,
  `CREATE INDEX IF NOT EXISTS idx_installs_first_seen ON installations (first_seen_at)`,
  `CREATE INDEX IF NOT EXISTS idx_installs_platform ON installations (platform, distribution_type)`,
  `CREATE INDEX IF NOT EXISTS idx_installs_status ON installations (status)`,

  `CREATE TABLE IF NOT EXISTS application_events (
  id                 INTEGER PRIMARY KEY AUTOINCREMENT,
  event_id           TEXT NOT NULL UNIQUE,
  installation_id    TEXT NOT NULL REFERENCES installations(installation_id) ON DELETE CASCADE,
  event_type         TEXT NOT NULL,
  application_version TEXT,
  metadata           TEXT,
  client_ts          INTEGER,
  created_at         INTEGER NOT NULL
)`,
  `CREATE INDEX IF NOT EXISTS idx_events_install_time ON application_events (installation_id, created_at)`,
  `CREATE INDEX IF NOT EXISTS idx_events_type_time ON application_events (event_type, created_at)`,
  `CREATE INDEX IF NOT EXISTS idx_events_created ON application_events (created_at)`,

  `CREATE TABLE IF NOT EXISTS releases (
  id                 INTEGER PRIMARY KEY AUTOINCREMENT,
  product            TEXT NOT NULL DEFAULT 'miliconfig',
  platform           TEXT NOT NULL CHECK (platform IN ('android','windows')),
  distribution_type  TEXT NOT NULL CHECK (distribution_type IN ('apk','installer','portable')),
  version            TEXT NOT NULL,
  release_notes      TEXT,
  download_url       TEXT,
  file_name          TEXT,
  file_size          INTEGER,
  sha256             TEXT,
  signature          TEXT,
  minimum_version    TEXT,
  mandatory          INTEGER NOT NULL DEFAULT 0,
  status             TEXT NOT NULL DEFAULT 'draft' CHECK (status IN ('draft','published','archived')),
  gitflic_release_id TEXT,
  gitflic_file_uuid  TEXT,
  published_at       INTEGER,
  created_at         INTEGER NOT NULL,
  updated_at         INTEGER NOT NULL,
  UNIQUE (platform, distribution_type, version)
)`,
  `CREATE INDEX IF NOT EXISTS idx_releases_status ON releases (status, platform, distribution_type)`,

  `CREATE TABLE IF NOT EXISTS notifications (
  id                   INTEGER PRIMARY KEY AUTOINCREMENT,
  title                TEXT NOT NULL,
  message              TEXT NOT NULL,
  notification_type    TEXT NOT NULL CHECK (notification_type IN
                        ('general_announcement','new_version','important_update','maintenance','service_interruption','custom')),
  target_platform      TEXT NOT NULL DEFAULT 'all' CHECK (target_platform IN
                        ('all','android','windows','installer','portable')),
  target_version       TEXT NOT NULL DEFAULT 'all',
  target_installations TEXT,
  destination_url      TEXT,
  scheduled_at         INTEGER,
  expires_at           INTEGER,
  priority             TEXT NOT NULL DEFAULT 'normal' CHECK (priority IN ('normal','high')),
  status               TEXT NOT NULL DEFAULT 'draft' CHECK (status IN ('draft','scheduled','active','cancelled','expired')),
  created_by           INTEGER,
  created_at           INTEGER NOT NULL
)`,
  `CREATE INDEX IF NOT EXISTS idx_notifications_status ON notifications (status, scheduled_at)`,

  `CREATE TABLE IF NOT EXISTS notification_deliveries (
  id              INTEGER PRIMARY KEY AUTOINCREMENT,
  notification_id INTEGER NOT NULL REFERENCES notifications(id) ON DELETE CASCADE,
  installation_id TEXT NOT NULL,
  delivery_status TEXT NOT NULL DEFAULT 'pending' CHECK (delivery_status IN ('pending','delivered','failed','read','clicked')),
  delivered_at    INTEGER,
  read_at         INTEGER,
  updated_at      INTEGER NOT NULL,
  UNIQUE (notification_id, installation_id)
)`,
  `CREATE INDEX IF NOT EXISTS idx_deliveries_notif ON notification_deliveries (notification_id, delivery_status)`,

  `CREATE TABLE IF NOT EXISTS application_settings (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  setting_key   TEXT NOT NULL UNIQUE,
  setting_value TEXT NOT NULL,
  version       INTEGER NOT NULL DEFAULT 1,
  updated_at    INTEGER NOT NULL,
  updated_by    TEXT
)`,

  `CREATE TABLE IF NOT EXISTS application_settings_history (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  setting_key TEXT NOT NULL,
  value       TEXT NOT NULL,
  version     INTEGER NOT NULL,
  changed_at  INTEGER NOT NULL,
  changed_by  TEXT,
  note        TEXT
)`,
  `CREATE INDEX IF NOT EXISTS idx_settings_history ON application_settings_history (setting_key, version)`,

  `CREATE TABLE IF NOT EXISTS admin_users (
  id            INTEGER PRIMARY KEY AUTOINCREMENT,
  username      TEXT NOT NULL UNIQUE,
  password_hash TEXT NOT NULL,
  role          TEXT NOT NULL DEFAULT 'admin' CHECK (role IN ('admin','viewer')),
  created_at    INTEGER NOT NULL,
  last_login_at INTEGER
)`,

  `CREATE TABLE IF NOT EXISTS admin_audit_logs (
  id         INTEGER PRIMARY KEY AUTOINCREMENT,
  admin_id   INTEGER,
  admin_name TEXT,
  action     TEXT NOT NULL,
  target     TEXT,
  details    TEXT,
  created_at INTEGER NOT NULL
)`,
  `CREATE INDEX IF NOT EXISTS idx_audit_created ON admin_audit_logs (created_at)`,

  `CREATE TABLE IF NOT EXISTS admin_sessions (
  token      TEXT PRIMARY KEY,
  admin_id   INTEGER NOT NULL,
  username   TEXT NOT NULL,
  role       TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  ip         TEXT
)`,
  `CREATE INDEX IF NOT EXISTS idx_sessions_expiry ON admin_sessions (expires_at)`,

  `CREATE TABLE IF NOT EXISTS login_throttle (
  ip           TEXT PRIMARY KEY,
  fails        INTEGER NOT NULL DEFAULT 0,
  window_start INTEGER NOT NULL
)`,
];

// Default settings seeded on first boot (docs/api.md "Settings keys").
// application_settings rows get version 1 + a matching history row.
// websiteUrl points at the WORKER domain (not pages.dev): the identical landing
// page is bundled in public/ and served by this worker, and workers.dev stays
// reachable where pages.dev is blocked on filtered networks.
export const DEFAULT_SETTINGS = {
  websiteUrl: 'https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev/',
  approvedDomains: ['mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev', 'miliconfigpro-6pp.pages.dev'],
  minVersions: { android: '1.0.0', windows: '1.0.0' },
  updateEnforcement: false,
  maintenanceMode: false,
  updateCheckIntervalMin: 360,
  announcement: null,
  landingUrl: '',
  downloadPageUrl: '',
  gitflicProject: 'mehdisedighinasab/miliconfig',
  githubRepo: '',
  githubBranch: 'main',
  adminPanelOrigins: [],
  retentionDays: 365,
};

export const SETTING_KEYS = Object.keys(DEFAULT_SETTINGS);

export async function ensureSchema(env) {
  for (const sql of SCHEMA_SQL) {
    await env.DB.prepare(sql).run();
  }
}

export async function ensureSeed(env) {
  const now = Date.now();
  for (const key of SETTING_KEYS) {
    const value = JSON.stringify(DEFAULT_SETTINGS[key]);
    const res = await env.DB.prepare(
      `INSERT INTO application_settings (setting_key, setting_value, version, updated_at, updated_by)
       VALUES (?1, ?2, 1, ?3, 'seed') ON CONFLICT(setting_key) DO NOTHING`
    )
      .bind(key, value, now)
      .run();
    // Only write the v1 history row when the setting row was actually created,
    // so repeated cold starts (new isolates) stay idempotent.
    if ((res.meta && res.meta.changes) > 0) {
      await env.DB.prepare(
        `INSERT INTO application_settings_history (setting_key, value, version, changed_at, changed_by, note)
         VALUES (?1, ?2, 1, ?3, 'seed', 'initial seed')`
      )
        .bind(key, value, now)
        .run();
    }
  }
}

let initPromise = null;
export function ensureInit(env) {
  if (!initPromise) {
    initPromise = (async () => {
      await ensureSchema(env);
      await ensureSeed(env);
    })().catch((e) => {
      initPromise = null; // allow a retry on the next request
      throw e;
    });
  }
  return initPromise;
}

// ------------------------------------------------------------- settings CRUD

export async function getSetting(env, key, def = null) {
  const row = await env.DB.prepare('SELECT setting_value FROM application_settings WHERE setting_key = ?1')
    .bind(key)
    .first();
  if (!row) return def;
  try {
    return JSON.parse(row.setting_value);
  } catch {
    return def;
  }
}

// All settings as { key: parsedValue }.
export async function getAllSettings(env) {
  const rows = await env.DB.prepare('SELECT setting_key, setting_value FROM application_settings').all();
  const out = {};
  for (const r of rows.results || []) {
    try {
      out[r.setting_key] = JSON.parse(r.setting_value);
    } catch {
      out[r.setting_key] = null;
    }
  }
  return out;
}

// Writes a new value: bumps version (or creates at 1) and appends a history row.
// Returns the new version number.
export async function setSetting(env, key, value, changedBy = 'admin', note = null) {
  const now = Date.now();
  const jsonValue = JSON.stringify(value);
  const cur = await env.DB.prepare('SELECT version FROM application_settings WHERE setting_key = ?1')
    .bind(key)
    .first();
  let version;
  if (cur) {
    version = Number(cur.version || 0) + 1;
    await env.DB.prepare(
      `UPDATE application_settings
       SET setting_value = ?1, version = ?2, updated_at = ?3, updated_by = ?4
       WHERE setting_key = ?5`
    )
      .bind(jsonValue, version, now, changedBy, key)
      .run();
  } else {
    version = 1;
    await env.DB.prepare(
      `INSERT INTO application_settings (setting_key, setting_value, version, updated_at, updated_by)
       VALUES (?1, ?2, ?3, ?4, ?5)`
    )
      .bind(key, jsonValue, version, now, changedBy)
      .run();
  }
  await env.DB.prepare(
    `INSERT INTO application_settings_history (setting_key, value, version, changed_at, changed_by, note)
     VALUES (?1, ?2, ?3, ?4, ?5, ?6)`
  )
    .bind(key, jsonValue, version, now, changedBy, note)
    .run();
  return version;
}

export async function getSettingHistory(env, key) {
  const rows = await env.DB.prepare(
    `SELECT version, value, changed_at, changed_by, note
     FROM application_settings_history WHERE setting_key = ?1 ORDER BY version DESC`
  )
    .bind(key)
    .all();
  const out = [];
  for (const r of rows.results || []) {
    let value = null;
    try {
      value = JSON.parse(r.value);
    } catch {
      value = null;
    }
    out.push({
      version: r.version,
      value,
      changedAt: r.changed_at,
      changedBy: r.changed_by,
      note: r.note,
    });
  }
  return out;
}

// Copies the stored history value of `version` into the current setting,
// bumps the version and writes a history row with a rollback note.
// Returns {value, version} or null when the version does not exist.
export async function rollbackSetting(env, key, version, changedBy = 'admin') {
  const row = await env.DB.prepare(
    'SELECT value FROM application_settings_history WHERE setting_key = ?1 AND version = ?2'
  )
    .bind(key, version)
    .first();
  if (!row) return null;
  let value;
  try {
    value = JSON.parse(row.value);
  } catch {
    return null;
  }
  const newVersion = await setSetting(env, key, value, changedBy, `rollback to version ${version}`);
  return { value, version: newVersion };
}

// ------------------------------------------------------------------- audit

// Never throws — audit failures must not break the request.
export async function audit(env, adminId, adminName, action, target = null, details = null) {
  try {
    await env.DB.prepare(
      `INSERT INTO admin_audit_logs (admin_id, admin_name, action, target, details, created_at)
       VALUES (?1, ?2, ?3, ?4, ?5, ?6)`
    )
      .bind(
        Number.isFinite(Number(adminId)) ? Number(adminId) : null,
        adminName ? String(adminName).slice(0, 100) : null,
        String(action).slice(0, 100),
        target === undefined || target === null ? null : String(target).slice(0, 200),
        details === undefined || details === null ? null : String(details).slice(0, 2000),
        Date.now()
      )
      .run();
  } catch {
    /* audit must never break requests */
  }
}
