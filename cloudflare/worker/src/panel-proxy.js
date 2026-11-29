// Panel reverse proxy — serves the owner's Cloudflare Pages panel (miliconfig
// pro) from inside the worker. The app/WebView only ever talks to this worker
// domain; the worker→Pages fetch runs inside Cloudflare's network and never
// crosses the filtered path, so the blocked pages.dev host is never contacted
// by the client. UI, same-origin API calls, redirects and session cookies all
// pass through /panel/*.
export const PANEL_PREFIX = '/panel';
const UPSTREAM = 'https://miliconfigpro-6pp.pages.dev';

export function isPanelRequest(url) {
  return url.pathname === PANEL_PREFIX || url.pathname.startsWith(PANEL_PREFIX + '/');
}

function upstreamUrl(url) {
  const p = url.pathname === PANEL_PREFIX ? '/' : url.pathname.slice(PANEL_PREFIX.length);
  return new URL(p + url.search, UPSTREAM).toString();
}

// Hop-by-hop / identity headers that must not be forwarded upstream.
const HOP = new Set([
  'host', 'cf-connecting-ip', 'cf-ipcountry', 'cf-ray', 'cf-visitor',
  'x-forwarded-proto', 'x-forwarded-for', 'x-real-ip', 'cdn-loop', 'cf-worker',
  'accept-encoding', 'content-length', 'content-encoding',
  'connection', 'keep-alive', 'transfer-encoding', 'upgrade',
]);

// Injected into every HTML page: rewrites same-origin fetch/XHR/EventSource/
// history calls to the /panel namespace so the SPA's own API traffic stays on
// the worker origin (the worker's real /api/v1/* backend is never shadowed
// because panel calls are always prefixed).
const BOOTSTRAP = `<script>(function(){
var P='${PANEL_PREFIX}';
function same(u){return typeof u==='string'&&u.charAt(0)==='/'&&u.charAt(1)!=='/'&&u.indexOf(P+'/')!==0&&u!==P;}
var of=window.fetch;
window.fetch=function(i,n){try{
  if(typeof i==='string'){
    if(same(i))i=P+i;
    else if(i.indexOf(location.origin+'/')===0){
      var a=location.origin.length;
      if(i.charAt(a)!=='/'||i.indexOf(location.origin+P)!==0)i=location.origin+P+i.slice(a);
    }
  } else if(i&&i.url){
    var u=new URL(i.url,location.href);
    if(u.origin===location.origin&&u.pathname.indexOf(P+'/')!==0&&u.pathname!==P)
      i=new Request(location.origin+P+u.pathname+u.search,i);
  } else if(i&&i.href){
    var v=new URL(i.href,location.href);
    if(v.origin===location.origin&&(same(v.pathname)))i=P+v.pathname+v.search;
  }
}catch(e){} return of.call(window,i,n);};
var xo=XMLHttpRequest.prototype.open;
XMLHttpRequest.prototype.open=function(m,u){
  try{
    if(typeof u==='string'){ if(same(u))u=P+u; }
    else if(u&&u.href){ var w=new URL(u.href,location.href); if(w.origin===location.origin&&same(w.pathname))u=P+w.pathname+w.search; }
  }catch(e){}
  var a=[].slice.call(arguments); a[1]=u; return xo.apply(this,a);
};
if(window.EventSource){ var oe=EventSource;
  window.EventSource=function(u,c){ try{ if(typeof u==='string'&&same(u))u=P+u; }catch(e){} return new oe(u,c); };
  window.EventSource.prototype=oe.prototype; }
['pushState','replaceState'].forEach(function(m){ var o=history[m];
  history[m]=function(s,t,u){ try{ if(typeof u==='string'&&same(u))u=P+u; }catch(e){} return o.call(history,s,t,u); }; });
})();</script>`;

function rewriteHtml(html) {
  // Absolute-path attributes inside the document -> /panel namespace.
  html = html.replace(/(\s(?:src|href|poster|action)\s*=\s*["'])\/(?!\/)/gi, `$1${PANEL_PREFIX}/`);
  const inject = `<base href="${PANEL_PREFIX}/">` + BOOTSTRAP;
  html = /<head[^>]*>/i.test(html)
    ? html.replace(/<head[^>]*>/i, (m) => m + inject)
    : inject + html;
  return html;
}

export async function servePanel(request) {
  const url = new URL(request.url);
  const headers = new Headers();
  for (const [k, v] of request.headers) if (!HOP.has(k.toLowerCase())) headers.set(k, v);
  headers.set('referer', UPSTREAM + '/');

  const init = { method: request.method, headers, redirect: 'manual' };
  if (!['GET', 'HEAD'].includes(request.method)) init.body = await request.arrayBuffer();

  const resp = await fetch(upstreamUrl(url), init);

  // Redirects stay inside the /panel namespace when they point upstream.
  if (resp.status >= 300 && resp.status < 400) {
    const loc = resp.headers.get('location');
    if (loc) {
      let nl;
      try {
        const u = new URL(loc, UPSTREAM);
        nl = u.origin === UPSTREAM ? PANEL_PREFIX + u.pathname + u.search : loc;
      } catch {
        nl = loc.startsWith('/') ? PANEL_PREFIX + loc : loc;
      }
      const h = new Headers(resp.headers);
      h.set('location', nl);
      return new Response(null, { status: resp.status, headers: h });
    }
  }

  const out = new Headers();
  for (const [k, v] of resp.headers) {
    const lk = k.toLowerCase();
    if (['set-cookie', 'content-security-policy', 'content-security-policy-report-only',
         'x-frame-options', 'content-length'].includes(lk)) continue;
    out.set(k, v);
  }
  // Session cookies: drop any Domain attribute so they bind to the worker origin.
  const cookies = resp.headers.getSetCookie ? resp.headers.getSetCookie() : [];
  for (const c of cookies) out.append('set-cookie', c.replace(/;\s*domain=[^;]+/i, ''));

  const ct = resp.headers.get('content-type') || '';
  if (ct.includes('text/html')) {
    return new Response(rewriteHtml(await resp.text()), { status: resp.status, headers: out });
  }
  if (ct.includes('text/css')) {
    const css = (await resp.text()).replace(/url\(\s*(['"]?)\/(?!\/)/g, `url($1${PANEL_PREFIX}/`);
    return new Response(css, { status: resp.status, headers: out });
  }
  return new Response(resp.body, { status: resp.status, headers: out });
}
