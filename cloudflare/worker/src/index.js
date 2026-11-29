// MiliConfig worker — entrypoint & router.
//   /panel/*     -> reverse proxy to the owner's Pages panel (UI + its API),
//                   fetched from inside Cloudflare so the client never touches
//                   the filtered pages.dev host
//   /api/*       -> public client API   (CORS *, security headers)
//   /admin/api/* -> admin API           (no public CORS; approved admin-panel
//                   origins — the adminPanelOrigins setting — get credentialed
//                   CORS so the panel can be hosted on GitHub Pages)
//   other paths  -> static assets (public/), JSON 404 fallback when missed
import { ensureInit } from './store.js';
import { handleApi } from './api.js';
import { handleAdminApi, approvedAdminOrigins } from './admin_api.js';
import { isPanelRequest, servePanel } from './panel-proxy.js';

export default {
  async fetch(request, env, ctx) {
    let url;
    try {
      url = new URL(request.url);
    } catch {
      return new Response('Bad request', { status: 400 });
    }
    const path = url.pathname;
    const isApi = path === '/api' || path.startsWith('/api/');
    const isAdminApi = path === '/admin/api' || path.startsWith('/admin/api/');

    try {
      // Panel proxy first: it must not touch D1 or any worker route, and the
      // /panel/* namespace belongs entirely to it — shadowing nothing else.
      if (isPanelRequest(url)) return withSecurity(await servePanel(request), false);

      // /health answers even when D1 is unavailable: it must REPORT the state
      // (worker + DB) instead of dying with an opaque 500 (observed in prod as
      // a transient D1 cold-start failure that 500'd every route, static included).
      if (isApi && (path === '/api/v1/health' || path === '/api/v1/health/')) {
        return withSecurity(await healthWithDb(env), true);
      }

      // v1.0.12 architecture decision: NO DNS relay on the worker. The whole
      // DoH engine lives inside the app (DohClient) and is independent of
      // this backend. The worker serves ONLY the config API, release
      // management/downloads and the panel. (The v1.0.10 relay route was
      // removed — /api/v1/dns-query is gone.)

      // Schema + seed run once per isolate (memoized inside store.ensureInit).
      // ONLY API/admin routes need the DB — static assets must serve even when
      // D1 is down, so ensureInit is skipped for the asset path entirely.
      await ensureInit(env);

      if (isAdminApi) {
        if (request.method === 'OPTIONS') return adminPreflight(request, env, url);
        return withAdminCors(await handleAdminApi(request, env, ctx, url), request, env, url);
      }

      if (isApi) {
        if (request.method === 'OPTIONS') {
          return withSecurity(
            new Response(null, { status: 204, headers: corsHeaders() }),
            true
          );
        }
        return withSecurity(await handleApi(request, env, ctx, url), true);
      }

      // Everything else: static assets; JSON 404 when the asset is missing.
      if (env.ASSETS && typeof env.ASSETS.fetch === 'function') {
        const assetRes = await env.ASSETS.fetch(request);
        if (assetRes.status !== 404) return withSecurity(assetRes, false);
      }
      return withSecurity(
        new Response(JSON.stringify({ error: { code: 'not_found', message: 'Not found' } }), {
          status: 404,
          headers: { 'Content-Type': 'application/json; charset=utf-8' },
        }),
        false
      );
    } catch (e) {
      // Never leak internals or secrets; log a short message only.
      console.error('miliconfig worker error:', String((e && e.message) || e).slice(0, 200));
      return withSecurity(
        new Response(JSON.stringify({ error: { code: 'internal', message: 'Internal server error' } }), {
          status: 500,
          headers: { 'Content-Type': 'application/json; charset=utf-8' },
        }),
        isApi
      );
    }
  },
};

// Health: worker liveness + D1 reachability, no secrets, no internals.
// 200 {ok:true,  db:"ok"}    when everything answers
// 503 {ok:false, db:"error"} when the DB probe fails (worker itself is alive)
async function healthWithDb(env) {
  let db = 'ok';
  try {
    await env.DB.prepare('SELECT 1').first();
  } catch (e) {
    db = 'error';
  }
  return new Response(
    JSON.stringify({ ok: db === 'ok', service: 'miliconfig-api', time: Date.now(), db }),
    {
      status: db === 'ok' ? 200 : 503,
      headers: { 'Content-Type': 'application/json; charset=utf-8' },
    }
  );
}

// RFC 8484 relay function REMOVED (v1.0.12): the app's DoH engine is fully
// in-app and never contacts this backend for DNS (owner architecture spec).

// ---- admin CORS ------------------------------------------------------------
// Same-origin admin requests need nothing; an origin listed in the
// adminPanelOrigins setting gets credentialed CORS (the panel hosted on
// GitHub Pages). Every other origin gets a bare response the browser blocks.
async function adminPreflight(request, env, url) {
  const origin = request.headers.get('Origin');
  if (!origin || origin === url.origin) return new Response(null, { status: 204 });
  const approved = await approvedAdminOrigins(env);
  if (!approved.includes(origin)) return new Response(null, { status: 204 });
  return new Response(null, {
    status: 204,
    headers: {
      'Access-Control-Allow-Origin': origin,
      'Access-Control-Allow-Credentials': 'true',
      'Access-Control-Allow-Methods': 'GET, POST, PUT, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type, X-Requested-With, Authorization',
      'Access-Control-Max-Age': '86400',
      Vary: 'Origin',
    },
  });
}

async function withAdminCors(res, request, env, url) {
  const origin = request.headers.get('Origin');
  if (!origin || origin === url.origin) return res;
  const approved = await approvedAdminOrigins(env);
  if (!approved.includes(origin)) return res;
  const out = new Response(res.body, res);
  out.headers.set('Access-Control-Allow-Origin', origin);
  out.headers.set('Access-Control-Allow-Credentials', 'true');
  out.headers.set('Vary', 'Origin');
  return out;
}

function corsHeaders() {
  return {
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
    'Access-Control-Allow-Headers': 'Content-Type',
    'Access-Control-Max-Age': '86400',
  };
}

// Re-wrap so headers stay mutable, then apply the mandatory security headers.
function withSecurity(res, cors) {
  const out = new Response(res.body, res);
  out.headers.set('X-Content-Type-Options', 'nosniff');
  out.headers.set('Referrer-Policy', 'no-referrer');
  if (cors) {
    const c = corsHeaders();
    for (const [k, v] of Object.entries(c)) out.headers.set(k, v);
  }
  return out;
}
