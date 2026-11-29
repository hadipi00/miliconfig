// MiliConfig worker — shared utilities.
// NOTE: semver helpers and validators must stay importable in plain Node
// (no Worker-runtime globals at import time or inside those functions).

export const SEMVER_RE = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;
export const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

// ---------------------------------------------------------------- responses

export function json(data, status = 200, headers = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8', ...headers },
  });
}

// Structured error per docs/api.md: {"error":{"code","message"}}
export function apiError(status, code, message) {
  return json({ error: { code, message: message || code } }, status);
}

// ------------------------------------------------------------------ semver

// Compare two "x.y.z" version strings. Returns -1 (a<b), 0 (a==b) or 1 (a>b).
// Invalid input parses as 0.0.0. Pure function — safe in plain Node.
export function semverCompare(a, b) {
  const pa = parseSemver(a);
  const pb = parseSemver(b);
  for (let i = 0; i < 3; i++) {
    if (pa[i] !== pb[i]) return pa[i] < pb[i] ? -1 : 1;
  }
  return 0;
}

export function semverLess(a, b) {
  return semverCompare(a, b) < 0;
}

function parseSemver(v) {
  const m = SEMVER_RE.exec(String(v || '').trim());
  return m ? [Number(m[1]), Number(m[2]), Number(m[3])] : [0, 0, 0];
}

// ---------------------------------------------------------------- validators

export function isUuid(v) {
  return UUID_RE.test(String(v || ''));
}

export function isEnum(v, allowed) {
  return allowed.includes(String(v));
}

// ------------------------------------------------------------ request body

// Reads and parses a JSON body with a hard size cap. Returns null when the
// body is missing, oversized, unreadable or not valid JSON.
export async function readJsonBody(request, maxBytes = 256 * 1024) {
  const declared = Number(request.headers.get('content-length') || 0);
  if (Number.isFinite(declared) && declared > maxBytes) return null;
  let text;
  try {
    text = await request.text();
  } catch {
    return null;
  }
  try {
    if (new TextEncoder().encode(text).length > maxBytes) return null;
  } catch {
    if (text.length > maxBytes) return null;
  }
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

// ------------------------------------------------------------------ client ip

// CF-Connecting-IP first, then X-Forwarded-For's first hop, then 'unknown'.
export function getClientIp(request) {
  const cf = request.headers.get('CF-Connecting-IP');
  if (cf) return cf.slice(0, 45);
  const xff = request.headers.get('X-Forwarded-For');
  if (xff) return xff.split(',')[0].trim().slice(0, 45);
  return 'unknown';
}

// ------------------------------------------------------------------ crypto

export function randomHex(nBytes) {
  const bytes = new Uint8Array(nBytes);
  crypto.getRandomValues(bytes);
  let out = '';
  for (const b of bytes) out += b.toString(16).padStart(2, '0');
  return out;
}

export async function sha256Hex(text) {
  const data = new TextEncoder().encode(String(text));
  const digest = await crypto.subtle.digest('SHA-256', data);
  const bytes = new Uint8Array(digest);
  let out = '';
  for (const b of bytes) out += b.toString(16).padStart(2, '0');
  return out;
}

// Constant-time string comparison (equal length required to match).
export function timingSafeEqual(a, b) {
  const x = String(a || '');
  const y = String(b || '');
  if (x.length !== y.length) return false;
  let diff = 0;
  for (let i = 0; i < x.length; i++) diff |= x.charCodeAt(i) ^ y.charCodeAt(i);
  return diff === 0;
}

// ------------------------------------------------------------- rate limiting

// KV sliding window per key. Returns {ok:true} or {ok:false,retryAfterMs}.
// Best-effort in-memory fallback (per isolate) when RATE_LIMIT is unbound.
const memoryWindows = new Map(); // key -> number[] (timestamps)

export async function rateLimit(env, request, name, limit, windowMs) {
  const ip = getClientIp(request);
  const key = `rl:${name}:${ip}`;
  const now = Date.now();

  const kv = env && env.RATE_LIMIT;
  if (kv && typeof kv.get === 'function') {
    try {
      let stamps = [];
      const raw = await kv.get(key);
      if (raw) {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) stamps = parsed;
      }
      stamps = stamps.filter((t) => typeof t === 'number' && now - t < windowMs);
      if (stamps.length >= limit) {
        return { ok: false, retryAfterMs: windowMs };
      }
      stamps.push(now);
      await kv.put(key, JSON.stringify(stamps), {
        expirationTtl: Math.max(60, Math.ceil(windowMs / 1000) + 60),
      });
      return { ok: true };
    } catch {
      // KV failure — fall through to the in-memory limiter.
    }
  }

  // In-memory sliding window fallback.
  let stamps = memoryWindows.get(key) || [];
  stamps = stamps.filter((t) => now - t < windowMs);
  if (memoryWindows.size > 10000) memoryWindows.clear(); // crude safety valve
  if (stamps.length >= limit) {
    memoryWindows.set(key, stamps);
    return { ok: false, retryAfterMs: windowMs };
  }
  stamps.push(now);
  memoryWindows.set(key, stamps);
  return { ok: true };
}

// ---------------------------------------------------------------- misc

export function toInt(v, def) {
  const n = Number(v);
  return Number.isFinite(n) ? Math.trunc(n) : def;
}

// Escape user input for use inside a SQL LIKE pattern (paired with ESCAPE '\').
export function likeEscape(s) {
  return String(s || '').replace(/([%_\\])/g, '\\$1');
}
