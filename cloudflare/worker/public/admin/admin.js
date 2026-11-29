/* ============================================================
   MiliConfig — پنل مدیریت (SPA وانیلا، بدون هیچ کتابخانه)
   مسیریابی hash، فراخوانی /admin/api/v1، رندر امن (esc همه‌جا)
   ============================================================ */
(() => {
  'use strict';

  /* ================= ابزارهای پایه ================= */

  const ESC_MAP = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };
  // همه رشته‌های سرور قبل از درج در HTML باید از این عبور کنند
  const esc = (v) => String(v === null || v === undefined ? '' : v).replace(/[&<>"']/g, (c) => ESC_MAP[c]);

  const numFmt = new Intl.NumberFormat('fa-IR');
  const faNum = (v) => {
    const n = Number(v);
    if (v === null || v === undefined || v === '' || !isFinite(n)) return '—';
    return numFmt.format(n);
  };

  const dateFmt = new Intl.DateTimeFormat('fa-IR', { year: 'numeric', month: 'long', day: 'numeric' });
  const clockFmt = new Intl.DateTimeFormat('fa-IR', { hour: '2-digit', minute: '2-digit', second: '2-digit' });
  const faDate = (ms) => {
    if (!ms) return '—';
    const d = new Date(Number(ms));
    return isNaN(d.getTime()) ? '—' : dateFmt.format(d);
  };
  const faDateTime = (ms) => {
    if (!ms) return '—';
    const d = new Date(Number(ms));
    return isNaN(d.getTime()) ? '—' : dateFmt.format(d) + ' — ' + clockFmt.format(d);
  };

  const shortText = (s, n) => {
    const v = String(s === null || s === undefined ? '' : s);
    return v.length > n ? v.slice(0, n - 1) + '…' : v;
  };
  // نمایش کوتاه UUID با حذف بخش میانی
  const shortId = (id) => {
    const s = String(id === null || id === undefined ? '' : id);
    return s.length <= 14 ? s : s.slice(0, 6) + '…' + s.slice(-4);
  };
  const shortSha = (s) => {
    const v = String(s === null || s === undefined ? '' : s);
    return v ? (v.length <= 16 ? v : v.slice(0, 10) + '…' + v.slice(-6)) : '—';
  };

  function humanSize(bytes) {
    const b = Number(bytes);
    if (!isFinite(b) || b < 0) return '—';
    if (b < 1024) return faNum(b) + ' بایت';
    const kb = b / 1024;
    if (kb < 1024) return numFmt.format(Math.round(kb * 10) / 10) + ' کیلوبایت';
    const mb = kb / 1024;
    if (mb < 1024) return numFmt.format(Math.round(mb * 10) / 10) + ' مگابایت';
    return numFmt.format(Math.round((mb / 1024) * 10) / 10) + ' گیگابایت';
  }

  const pct = (v) => {
    const n = Number(v);
    if (v === null || v === undefined || !isFinite(n)) return '—';
    return numFmt.format(Math.round(n * 10) / 10) + '٪';
  };

  function debounce(fn, ms) {
    let t;
    return (...a) => { clearTimeout(t); t = setTimeout(() => fn(...a), ms); };
  }

  /* ================= برچسب‌های فارسی ================= */

  const RANGES = [
    ['today', 'امروز'], ['yesterday', 'دیروز'], ['7d', '۷ روز'], ['30d', '۳۰ روز'],
    ['90d', '۹۰ روز'], ['6m', '۶ ماه'], ['12m', '۱۲ ماه'], ['all', 'همه']
  ];
  const rangeOptionsHTML = (cur) => RANGES.map(([v, l]) =>
    `<option value="${v}"${v === cur ? ' selected' : ''}>${l}</option>`).join('');

  const STATUS_LABELS = {
    active: 'فعال', blocked: 'مسدود', revoked: 'لغو دسترسی',
    draft: 'پیش‌نویس', published: 'منتشرشده', scheduled: 'زمان‌بندی‌شده',
    cancelled: 'لغوشده', expired: 'منقضی', archived: 'آرشیو', failed: 'ناموفق'
  };
  function badge(status) {
    const s = String(status || '');
    const label = STATUS_LABELS[s] || (s || '—');
    let cls = 'neutral';
    if (s === 'active' || s === 'published') cls = 'lime';
    else if (s === 'cancelled' || s === 'revoked' || s === 'expired' || s === 'blocked' || s === 'failed') cls = 'red';
    else if (s === 'archived') cls = 'gray';
    return `<span class="badge ${cls}">${esc(label)}</span>`;
  }

  const PLATFORM_LABELS = { android: 'اندروید', windows: 'ویندوز', all: 'همه' };
  const DIST_LABELS = { apk: 'APK', installer: 'نصب‌کننده', portable: 'پرتابل' };
  const CHANNEL_TITLES = { android: 'تحلیل اندروید', installer: 'تحلیل ویندوز نصبی', portable: 'تحلیل ویندوز پرتابل' };
  const NTYPE_LABELS = {
    general_announcement: 'اطلاعیه عمومی', new_version: 'نسخه جدید', important_update: 'به‌روزرسانی مهم',
    maintenance: 'نگهداری', service_interruption: 'وقفه سرویس', custom: 'سفارشی'
  };
  const PRIORITY_LABELS = { normal: 'عادی', high: 'مهم' };
  const EVENT_LABELS = {
    first_launch: 'اولین اجرا', launch: 'اجرا', session_end: 'پایان نشست',
    version_changed: 'تغییر نسخه', update_check: 'بررسی به‌روزرسانی',
    website_load_ok: 'بارگذاری موفق سایت', website_load_fail: 'خطای بارگذاری سایت',
    notification_received: 'دریافت اعلان', notification_clicked: 'کلیک روی اعلان'
  };
  const DELIV_LABELS = { delivered: 'تحویل‌شده', read: 'خوانده‌شده', clicked: 'کلیک‌شده' };
  const HEALTH_LABELS = { ok: 'سالم', unbound: 'متصل نیست', missing: 'تنظیم نشده', invalid: 'نامعتبر' };

  const SETTING_LABELS = {
    websiteUrl: 'آدرس وب‌سایت', approvedDomains: 'دامنه‌های تاییدشده',
    minVersions: 'حداقل نسخه‌های مجاز', updateEnforcement: 'الزام به‌روزرسانی',
    maintenanceMode: 'حالت نگهداری', updateCheckIntervalMin: 'فاصله بررسی به‌روزرسانی (دقیقه)',
    announcement: 'اعلان داخلی برنامه', doh: 'تنظیمات DNS امن',
    landingUrl: 'آدرس صفحه فرود', downloadPageUrl: 'آدرس صفحه دانلود',
    gitflicProject: 'پروژه GitFlic', retentionDays: 'مدت نگهداری داده‌ها (روز)',
    githubRepo: 'مخزن گیت‌هاب', githubBranch: 'شاخه گیت‌هاب',
    adminPanelOrigins: 'دامنه‌های مجاز پنل ادمین'
  };
  const SETTING_BOOL = new Set(['updateEnforcement', 'maintenanceMode']);
  const SETTING_NUMERIC = new Set(['updateCheckIntervalMin', 'retentionDays']);

  const SPINNER = '<div class="spinner" aria-label="در حال بارگذاری"></div>';
  const EMPTY_MSG = 'موردی یافت نشد';
  const CELL_EMPTY = `<td colspan="10" class="cell-empty">${EMPTY_MSG}</td>`;

  const statCard = (value, label, warn) =>
    `<div class="stat-card${warn ? ' warn' : ''}"><div class="stat-value">${value}</div><div class="stat-label">${esc(label)}</div></div>`;

  /* ================= لایه API ================= */

  // Same-origin when served from the worker; when the panel runs on GitHub
  // Pages (or any other origin) it talks to the worker cross-origin.
  const WORKER_ORIGIN = 'https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev';
  const ADMIN_BASE = (() => {
    try {
      const q = new URLSearchParams(location.search).get('api');
      if (q) {
        const v = q.replace(/\/+$/, '');
        localStorage.setItem('mc_admin_api_base', v);
        return v;
      }
      const stored = localStorage.getItem('mc_admin_api_base');
      if (stored) return stored.replace(/\/+$/, '');
      if (location.hostname.endsWith('.workers.dev')) return '';
      return WORKER_ORIGIN;
    } catch (e) {
      return '';
    }
  })();

  function persianError(code, status, data) {
    const map = {
      invalid_input: 'ورودی نامعتبر است',
      unauthorized: 'احراز هویت لازم است',
      forbidden: 'دسترسی مجاز نیست',
      not_found: 'موردی یافت نشد',
      conflict: 'تداخل در داده‌ها — احتمالاً این مورد قبلا ثبت شده است',
      rate_limited: 'تلاش بیش از حد — کمی بعد تلاش کنید',
      internal: 'خطای داخلی سرور',
      no_release: 'نسخه‌ای یافت نشد',
      github_error: 'خطای همگام‌سازی گیت‌هاب'
    };
    if (code && map[code]) return map[code];
    if (status === 429) return 'تلاش بیش از حد — کمی بعد تلاش کنید';
    if (status >= 500) return 'خطای داخلی سرور';
    const m = data && data.error && data.error.message;
    return m ? String(m) : 'خطای نامشخص';
  }

  async function api(method, path, body) {
    let res;
    const headers = body === undefined
      ? { 'X-Requested-With': 'XMLHttpRequest' }
      : { 'X-Requested-With': 'XMLHttpRequest', 'Content-Type': 'application/json' };
    try {
      // Hosted-panel session: the Authorization header (survives third-party
      // cookie blocking). Same-origin deployments keep using the cookie.
      const t = localStorage.getItem('mc_admin_token');
      if (t) headers.Authorization = 'Bearer ' + t;
      res = await fetch(ADMIN_BASE + '/admin/api/v1' + path, {
        method,
        credentials: 'include',
        headers,
        body: body === undefined ? undefined : JSON.stringify(body)
      });
    } catch (e) {
      toast('خطا در ارتباط با سرور — اتصال را بررسی کنید', 'error');
      const err = new Error('network');
      err.status = 0;
      throw err;
    }
    if (res.status === 401) {
      const wasApp = state.view === 'app';
      state.user = null;
      try { localStorage.removeItem('mc_admin_token'); } catch (e) { /* بی‌اهمیت */ }
      showLogin(wasApp ? 'نشست شما منقضی شده است — دوباره وارد شوید' : undefined);
      const err = new Error('unauthorized');
      err.status = 401;
      err.handled = true;
      throw err;
    }
    let data = null;
    try { data = await res.json(); } catch (e) { /* پاسخ بدون بدنه */ }
    if (!res.ok) {
      const code = data && data.error && data.error.code;
      const err = new Error(persianError(code, res.status, data));
      err.status = res.status;
      err.code = code || '';
      throw err;
    }
    return data;
  }

  /* ================= اعلان شناور (توست) ================= */

  function toast(msg, type, title) {
    const wrap = document.getElementById('toasts');
    if (!wrap) return;
    const el = document.createElement('div');
    el.className = 'toast' + (type === 'error' ? ' error' : '');
    el.innerHTML = (title ? `<div class="toast-title">${esc(title)}</div>` : '') + esc(msg);
    wrap.appendChild(el);
    setTimeout(() => {
      el.style.transition = 'opacity 200ms ease';
      el.style.opacity = '0';
      setTimeout(() => { el.remove(); }, 220);
    }, 4000);
  }

  /* ================= مودال‌ها ================= */

  function openModal(inner, opts) {
    const o = opts || {};
    const bd = document.createElement('div');
    bd.className = 'modal-backdrop';
    bd.innerHTML = `<div class="modal${o.wide ? ' wide' : ''}" role="dialog" aria-modal="true">${inner}</div>`;
    document.body.appendChild(bd);
    const m = bd.querySelector('.modal');
    const onKey = (e) => { if (e.key === 'Escape') close(); };
    function close() {
      document.removeEventListener('keydown', onKey);
      bd.remove();
    }
    document.addEventListener('keydown', onKey);
    // بستن با کلیک روی پس‌زمینه یا دکمه ✕ — با رویداد واگذار‌شده تا پس از جایگزینی محتوا هم کار کند
    bd.addEventListener('click', (e) => {
      if (e.target === bd) close();
      else if (e.target.closest && e.target.closest('.modal-close')) close();
    });
    return { el: m, close };
  }

  function onModalClosed(el, cb) {
    const obs = new MutationObserver(() => {
      if (!document.body.contains(el)) { obs.disconnect(); cb(); }
    });
    obs.observe(document.body, { childList: true });
  }

  function confirmModal(opts) {
    return new Promise((resolve) => {
      const o = opts || {};
      const { el, close } = openModal(`
        <div class="modal-head"><h3>${esc(o.title || 'تایید عملیات')}</h3><button type="button" class="modal-close" aria-label="بستن">✕</button></div>
        <div class="modal-body">${esc(o.message || 'آیا مطمئن هستید؟')}</div>
        <div class="modal-foot">
          <button type="button" class="btn btn-ghost" data-act="no">انصراف</button>
          <button type="button" class="btn ${o.danger === false ? 'btn-primary' : 'btn-danger'}" data-act="yes">${esc(o.confirmText || 'تایید')}</button>
        </div>`);
      let done = false;
      const finish = (v) => { if (done) return; done = true; close(); resolve(v); };
      el.querySelector('[data-act="no"]').addEventListener('click', () => finish(false));
      el.querySelector('[data-act="yes"]').addEventListener('click', () => finish(true));
      onModalClosed(el, () => finish(false));
    });
  }

  function noteModal(title) {
    return new Promise((resolve) => {
      const { el, close } = openModal(`
        <div class="modal-head"><h3>${esc(title)}</h3><button type="button" class="modal-close" aria-label="بستن">✕</button></div>
        <div class="field">
          <label for="note-input">یادداشت تغییر (در تاریخچه ذخیره می‌شود)</label>
          <input class="input" id="note-input" placeholder="مثلاً: همگام با انتشار نسخه جدید">
        </div>
        <div class="modal-foot">
          <button type="button" class="btn btn-ghost" data-act="no">انصراف</button>
          <button type="button" class="btn btn-primary" data-act="yes">ذخیره</button>
        </div>`);
      let done = false;
      const finish = (v) => { if (done) return; done = true; close(); resolve(v); };
      const inp = el.querySelector('#note-input');
      el.querySelector('[data-act="no"]').addEventListener('click', () => finish(null));
      el.querySelector('[data-act="yes"]').addEventListener('click', () => finish(inp.value.trim()));
      onModalClosed(el, () => finish(null));
      inp.focus();
    });
  }

  /* ================= صفحات: کمک‌مرسول‌ها ================= */

  function guarded(container, fn) {
    container.innerHTML = SPINNER;
    return Promise.resolve()
      .then(fn)
      .catch((err) => {
        if (err && err.handled) return;
        container.innerHTML = '';
        const st = document.createElement('div');
        st.className = 'error-state';
        st.innerHTML = `<div class="big">!</div>
          <div>${esc((err && err.message) || 'خطا در دریافت داده‌ها')}</div>
          <div class="mt-12"><button type="button" class="btn btn-ghost">تلاش دوباره</button></div>`;
        st.querySelector('button').addEventListener('click', () => guarded(container, fn));
        container.appendChild(st);
      });
  }

  function paginationHTML(info) {
    const pages = Math.max(1, Math.ceil((info.total || 0) / (info.pageSize || 1)));
    return `<div class="pagination">
      <span>${faNum(info.total || 0)} مورد</span>
      <button type="button" class="btn btn-ghost btn-sm" data-pg="prev" ${info.page <= 1 ? 'disabled' : ''}>قبلی</button>
      <span>صفحه ${faNum(info.page)} از ${faNum(pages)}</span>
      <button type="button" class="btn btn-ghost btn-sm" data-pg="next" ${info.page >= pages ? 'disabled' : ''}>بعدی</button>
    </div>`;
  }

  function bindPagination(rootEl, info, onPage) {
    const wrap = rootEl.querySelector('.pagination');
    if (!wrap) return;
    wrap.querySelectorAll('[data-pg]').forEach((b) => {
      b.addEventListener('click', () => {
        const d = b.getAttribute('data-pg');
        if (d === 'prev' && info.page > 1) onPage(info.page - 1);
        if (d === 'next' && info.page < Math.max(1, Math.ceil((info.total || 0) / (info.pageSize || 1)))) onPage(info.page + 1);
      });
    });
  }

  /* ================= نمودارها (بوم، بدون کتابخانه) ================= */

  const C_GRID = '#263D1B';
  const C_LINE = '#B7E34A';
  const C_AXIS = '#A6B3A2';
  const chartRegistry = new Map();

  function registerChart(canvas, fn) {
    chartRegistry.forEach((f, c) => { if (!document.contains(c)) chartRegistry.delete(c); });
    if (!canvas) return;
    chartRegistry.set(canvas, fn);
    fn();
  }

  window.addEventListener('resize', debounce(() => {
    chartRegistry.forEach((fn, c) => {
      if (document.contains(c)) fn();
      else chartRegistry.delete(c);
    });
  }, 150));

  function setupCanvas(canvas) {
    const rect = canvas.getBoundingClientRect();
    const dpr = window.devicePixelRatio || 1;
    const w = Math.max(10, Math.round(rect.width));
    const h = Math.max(10, Math.round(rect.height));
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
    const ctx = canvas.getContext('2d');
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);
    return { ctx, w, h };
  }

  // برچسب کوتاه تاریخ میلادی «روز/ماه» با ارقام فارسی
  const dLabel = (s) => {
    const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(s || ''));
    if (!m) return String(s || '');
    return numFmt.format(Number(m[3])) + '/' + numFmt.format(Number(m[2]));
  };

  function drawGrid(ctx, pad, iw, ih, maxV, w) {
    ctx.font = '11px Tahoma, sans-serif';
    ctx.textAlign = 'left';
    for (let t = 0; t <= 4; t++) {
      const v = (maxV * t) / 4;
      const y = pad.top + ih - (v / maxV) * ih;
      ctx.strokeStyle = C_GRID;
      ctx.beginPath();
      ctx.moveTo(pad.left, y);
      ctx.lineTo(pad.left + iw, y);
      ctx.stroke();
      ctx.fillStyle = C_AXIS;
      ctx.fillText(faNum(Math.round(v)), 4, y + 4);
    }
  }

  function drawLineChart(canvas, points) {
    if (!canvas) return;
    const { ctx, w, h } = setupCanvas(canvas);
    const pad = { top: 14, left: 46, right: 14, bottom: 26 };
    const iw = w - pad.left - pad.right;
    const ih = h - pad.top - pad.bottom;
    if (!points.length || iw <= 10 || ih <= 10) return;
    const maxV = Math.max(1, ...points.map((p) => p.value));
    drawGrid(ctx, pad, iw, ih, maxV, w);
    const xstep = points.length > 1 ? iw / (points.length - 1) : 0;
    const px = (i) => pad.left + i * xstep;
    const py = (v) => pad.top + ih - (v / maxV) * ih;
    // برچسب محور افقی (حداکثر ۶ مورد)
    ctx.font = '11px Tahoma, sans-serif';
    ctx.fillStyle = C_AXIS;
    ctx.textAlign = 'center';
    const skip = Math.max(1, Math.ceil(points.length / 6));
    points.forEach((p, i) => {
      if (i % skip === 0 || i === points.length - 1) ctx.fillText(p.label, px(i), h - 8);
    });
    // پرکننده ملایم زیر خط
    ctx.beginPath();
    points.forEach((p, i) => { const x = px(i), y = py(p.value); if (i) ctx.lineTo(x, y); else ctx.moveTo(x, y); });
    ctx.lineTo(px(points.length - 1), pad.top + ih);
    ctx.lineTo(px(0), pad.top + ih);
    ctx.closePath();
    ctx.fillStyle = 'rgba(183, 227, 74, 0.08)';
    ctx.fill();
    // خط اصلی
    ctx.beginPath();
    points.forEach((p, i) => { const x = px(i), y = py(p.value); if (i) ctx.lineTo(x, y); else ctx.moveTo(x, y); });
    ctx.strokeStyle = C_LINE;
    ctx.lineWidth = 2;
    ctx.stroke();
    // نقاط
    if (points.length <= 60) {
      ctx.fillStyle = C_LINE;
      points.forEach((p, i) => {
        ctx.beginPath();
        ctx.arc(px(i), py(p.value), 2.5, 0, Math.PI * 2);
        ctx.fill();
      });
    }
  }

  function drawBarChart(canvas, items) {
    if (!canvas) return;
    const { ctx, w, h } = setupCanvas(canvas);
    const pad = { top: 18, left: 46, right: 14, bottom: 28 };
    const iw = w - pad.left - pad.right;
    const ih = h - pad.top - pad.bottom;
    if (!items.length || iw <= 10 || ih <= 10) return;
    const maxV = Math.max(1, ...items.map((i) => i.value));
    drawGrid(ctx, pad, iw, ih, maxV, w);
    const slot = iw / items.length;
    const bw = Math.max(4, Math.min(48, slot * 0.55));
    ctx.font = '11px Tahoma, sans-serif';
    items.forEach((it, i) => {
      const cx = pad.left + slot * i + slot / 2;
      const bh = Math.max(2, (it.value / maxV) * ih);
      const y = pad.top + ih - bh;
      ctx.fillStyle = C_LINE;
      ctx.fillRect(cx - bw / 2, y, bw, bh);
      ctx.fillStyle = C_AXIS;
      ctx.textAlign = 'center';
      const lbl = String(it.label || '');
      ctx.fillText(lbl.length > 9 ? lbl.slice(0, 8) + '…' : lbl, cx, h - 8);
      ctx.fillText(faNum(it.value), cx, y - 4);
    });
  }

  function drawHBarChart(canvas, items) {
    if (!canvas) return;
    const { ctx, w, h } = setupCanvas(canvas);
    if (!items.length || w <= 10) return;
    const padL = 74, padR = 48, padT = 8, padB = 8;
    const iw = Math.max(10, w - padL - padR);
    const ih = h - padT - padB;
    const maxV = Math.max(1, ...items.map((i) => Number(i.value) || 0));
    const rowH = Math.min(34, ih / items.length);
    const bh = Math.max(4, Math.min(16, rowH * 0.55));
    ctx.font = '11px Tahoma, sans-serif';
    items.forEach((it, idx) => {
      const y = padT + rowH * idx + (rowH - bh) / 2;
      ctx.fillStyle = C_AXIS;
      ctx.textAlign = 'left';
      const lbl = String(it.label || '');
      ctx.fillText(lbl.length > 9 ? lbl.slice(0, 8) + '…' : lbl, 4, y + bh / 2 + 4);
      ctx.fillStyle = 'rgba(38, 61, 27, 0.6)';
      ctx.fillRect(padL, y, iw, bh);
      const bwv = Math.max(3, ((Number(it.value) || 0) / maxV) * iw);
      ctx.fillStyle = C_LINE;
      ctx.fillRect(padL, y, bwv, bh);
      ctx.fillStyle = C_AXIS;
      ctx.textAlign = 'left';
      ctx.fillText(faNum(it.value), padL + iw + 6, y + bh / 2 + 4);
    });
  }

  /* ================= وضعیت سراسری و مسیریابی ================= */

  const state = { view: 'boot', user: null };
  let currentContent = null;
  let githubLastResult = null;

  const overviewState = { range: '7d' };
  const usersState = { query: '', status: '', page: 1, pageSize: 20 };
  const instState = { query: '', platform: '', distributionType: '', version: '', status: '', lastSeenWithin: '', page: 1, pageSize: 20 };
  const analyticsState = {};
  const returningState = { range: '30d' };
  const releasesState = { page: 1 };
  const notifState = { page: 1 };
  const auditState = { page: 1, action: '' };
  let gitflicLastResult = null;

  const NAV = [
    { section: 'داشبورد' },
    { route: 'overview', label: 'نمای کلی' },
    { route: 'users', label: 'کاربران' },
    { route: 'installations', label: 'نصب‌ها' },
    { section: 'تحلیل‌ها' },
    { route: 'analytics/android', label: 'تحلیل اندروید' },
    { route: 'analytics/installer', label: 'تحلیل ویندوز نصبی' },
    { route: 'analytics/portable', label: 'تحلیل ویندوز پرتابل' },
    { route: 'returning', label: 'کاربران بازگشتی' },
    { section: 'انتشار و اعلان' },
    { route: 'versions', label: 'مدیریت نسخه‌ها' },
    { route: 'releases', label: 'مدیریت نسخه‌های انتشار' },
    { route: 'notifications', label: 'اعلان‌ها' },
    { section: 'پیکربندی' },
    { route: 'settings', label: 'تنظیمات برنامه' },
    { route: 'landing', label: 'تنظیمات صفحه فرود' },
    { route: 'gitflic', label: 'GitFlic / گیت‌هاب' },
    { route: 'password', label: 'تغییر رمز عبور' },
    { section: 'سیستم' },
    { route: 'audit', label: 'گزارش‌های حسابرسی' },
    { route: 'health', label: 'سلامت سیستم' }
  ];

  /* ================= صفحه ورود ================= */

  function showLogin(notice) {
    if (state.view === 'login') return;
    state.view = 'login';
    state.user = null;
    document.title = 'ورود — MiliConfig';
    const app = document.getElementById('app');
    app.innerHTML = `
      <div class="login-wrap">
        <form class="login-card" id="loginForm" novalidate>
          <span class="brand-dot login-dot"></span>
          <div class="login-title">MiliConfig</div>
          <div class="login-sub">پنل مدیریت — ورود مدیر سیستم</div>
          <div class="field">
            <label for="lg-user">نام کاربری</label>
            <input class="input" id="lg-user" name="username" autocomplete="username" required>
          </div>
          <div class="field">
            <label for="lg-pass">رمز عبور</label>
            <input class="input" type="password" id="lg-pass" name="password" autocomplete="current-password" required>
          </div>
          <button type="submit" class="btn btn-primary btn-block" id="loginBtn">ورود</button>
        </form>
      </div>
      <div class="toasts" id="toasts"></div>`;
    if (notice) {
      const form = document.getElementById('loginForm');
      const div = document.createElement('div');
      div.className = 'login-error';
      div.textContent = notice; // متن سرست؛ XSS امن
      form.insertBefore(div, form.querySelector('.field'));
    }
    document.getElementById('loginForm').addEventListener('submit', async (e) => {
      e.preventDefault();
      const u = document.getElementById('lg-user');
      const p = document.getElementById('lg-pass');
      const btn = document.getElementById('loginBtn');
      const username = u.value.trim();
      const password = p.value;
      if (!username || !password) {
        toast('نام کاربری و رمز عبور را وارد کنید', 'error');
        return;
      }
      btn.disabled = true;
      btn.textContent = 'در حال ورود…';
      try {
        // اعتبارنامه‌ها فقط در همین فراخوانی استفاده و بلافاصله پاک می‌شوند
        const lr = await api('POST', '/auth/login', { username, password });
        // پنل میزبان (پیج گیت‌هاب): توکن نشست برای Authorization ذخیره می‌شود
        try {
          if (lr && lr.token) localStorage.setItem('mc_admin_token', lr.token);
          else localStorage.removeItem('mc_admin_token');
        } catch (e2) { /* حافظه محلی در دسترس نیست */ }
      } catch (err) {
        btn.disabled = false;
        btn.textContent = 'ورود';
        if (err.status === 401) showLoginError('نام کاربری یا رمز عبور نادرست است');
        else if (err.status === 429) showLoginError('تلاش بیش از حد — ۱۵ دقیقه بعد تلاش کنید');
        else if (!err.handled) showLoginError(err.message || 'خطا در ورود');
        return;
      }
      p.value = '';
      u.value = '';
      try {
        const me = await api('GET', '/auth/me');
        state.user = (me && me.username) || 'admin';
      } catch (e2) {
        state.user = 'admin';
      }
      document.title = 'MiliConfig — پنل مدیریت';
      renderShell();
      toast('خوش آمدید، ' + state.user);
    });
  }

  function showLoginError(msg) {
    const form = document.getElementById('loginForm');
    if (!form) return;
    const old = form.querySelector('.login-error');
    if (old) old.remove();
    const div = document.createElement('div');
    div.className = 'login-error';
    div.textContent = msg;
    form.insertBefore(div, form.querySelector('.field'));
  }

  /* ================= پوسته برنامه (شل) ================= */

  function renderShell() {
    state.view = 'app';
    const app = document.getElementById('app');
    app.innerHTML = `
      <div class="shell">
        <aside class="sidebar" id="sidebar">
          <div class="sidebar-brand">
            <span class="brand-dot"></span>
            <div>
              <div class="brand-name">MiliConfig</div>
              <div class="brand-sub">پنل مدیریت</div>
            </div>
          </div>
          <nav class="nav" id="nav" aria-label="ناوبری اصلی">
            ${NAV.map((item) => item.section
              ? `<div class="nav-section">${esc(item.section)}</div>`
              : `<a class="nav-item" href="#/${item.route}" data-route="${item.route}">${esc(item.label)}</a>`
            ).join('')}
          </nav>
          <div class="sidebar-foot">MiliConfig Admin</div>
        </aside>
        <div class="sidebar-backdrop" id="sidebarBackdrop"></div>
        <div class="main">
          <header class="header">
            <button type="button" class="hamburger" id="hamburger" aria-label="باز و بسته کردن منو">☰</button>
            <div class="header-title" id="pageTitle"></div>
            <div class="header-user">
              <span>مدیر: <span class="username">${esc(state.user)}</span></span>
              <button type="button" class="btn btn-ghost btn-sm" id="logoutBtn">خروج</button>
            </div>
          </header>
          <div class="content" id="content"></div>
        </div>
      </div>
      <div class="toasts" id="toasts"></div>`;

    const sb = document.getElementById('sidebar');
    const bd = document.getElementById('sidebarBackdrop');
    document.getElementById('hamburger').addEventListener('click', () => {
      sb.classList.toggle('open');
      bd.classList.toggle('show', sb.classList.contains('open'));
    });
    bd.addEventListener('click', closeDrawer);

    document.getElementById('logoutBtn').addEventListener('click', async () => {
      try { await api('POST', '/auth/logout'); } catch (e) { /* خروج محلی در هر صورت */ }
      try { localStorage.removeItem('mc_admin_token'); } catch (e) { /* بی‌اهمیت */ }
      state.user = null;
      showLogin();
      toast('با موفقیت خارج شدید');
    });

    if (!location.hash || location.hash === '#' || location.hash === '#/') location.hash = '#/overview';
    handleRoute();
  }

  function closeDrawer() {
    const sb = document.getElementById('sidebar');
    const bd = document.getElementById('sidebarBackdrop');
    if (sb) sb.classList.remove('open');
    if (bd) bd.classList.remove('show');
  }

  const ROUTES = {
    overview: { title: 'نمای کلی', render: (c) => guarded(c, () => renderOverview(c)) },
    users: { title: 'کاربران', render: (c) => guarded(c, () => renderUsers(c)) },
    installations: { title: 'نصب‌ها', render: (c) => guarded(c, () => renderInstallations(c)) },
    returning: { title: 'کاربران بازگشتی', render: (c) => guarded(c, () => renderReturning(c)) },
    versions: { title: 'مدیریت نسخه‌ها', render: (c) => guarded(c, () => renderVersions(c)) },
    releases: { title: 'مدیریت نسخه‌های انتشار', render: (c) => guarded(c, () => renderReleases(c)) },
    notifications: { title: 'اعلان‌ها', render: (c) => guarded(c, () => renderNotifications(c)) },
    settings: { title: 'تنظیمات برنامه', render: (c) => guarded(c, () => renderSettings(c)) },
    landing: { title: 'تنظیمات صفحه فرود', render: (c) => guarded(c, () => renderLanding(c)) },
    gitflic: { title: 'یکپارچگی GitFlic / گیت‌هاب', render: (c) => guarded(c, () => renderGitflic(c)) },
    password: { title: 'تغییر رمز عبور', render: (c) => guarded(c, () => renderPassword(c)) },
    audit: { title: 'گزارش‌های حسابرسی', render: (c) => guarded(c, () => renderAudit(c)) },
    health: { title: 'سلامت سیستم', render: (c) => guarded(c, () => renderHealth(c)) }
  };

  function setRoute(routeKey, title, render) {
    currentContent = document.getElementById('content');
    document.getElementById('pageTitle').textContent = title;
    document.title = title + ' — MiliConfig';
    document.querySelectorAll('#nav .nav-item').forEach((a) => {
      a.classList.toggle('active', a.getAttribute('data-route') === routeKey);
    });
    closeDrawer();
    const content = currentContent;
    content.innerHTML = '';
    Promise.resolve()
      .then(() => render(content))
      .catch((err) => {
        if (err && err.handled) return;
        content.innerHTML = '';
        const st = document.createElement('div');
        st.className = 'error-state';
        st.innerHTML = `<div class="big">!</div>
          <div>${esc((err && err.message) || 'خطا در دریافت داده‌ها')}</div>
          <div class="mt-12"><button type="button" class="btn btn-ghost">تلاش دوباره</button></div>`;
        st.querySelector('button').addEventListener('click', () => {
          content.innerHTML = '';
          Promise.resolve().then(() => render(content)).catch(() => { /* در catch داخلی مدیریت می‌شود */ });
        });
        content.appendChild(st);
      });
  }

  function handleRoute() {
    if (state.view !== 'app') return;
    const parts = location.hash.replace(/^#\/?/, '').split('/').filter(Boolean);
    const key = parts[0] || 'overview';
    if (key === 'analytics') {
      const ch = parts[1];
      if (!CHANNEL_TITLES[ch]) { location.hash = '#/analytics/android'; return; }
      setRoute('analytics/' + ch, CHANNEL_TITLES[ch], (c) => guarded(c, () => renderAnalytics(c, ch)));
      return;
    }
    const r = ROUTES[key];
    if (!r) { location.hash = '#/overview'; return; }
    setRoute(key, r.title, r.render);
  }

  window.addEventListener('hashchange', handleRoute);

  /* ================= صفحه: نمای کلی ================= */

  async function renderOverview(container) {
    const range = overviewState.range;
    const o = await api('GET', '/stats/overview?range=' + encodeURIComponent(range));
    const d = o || {};
    const np = d.byPlatform || {};
    const ns = d.notificationStats || {};
    const latest = d.latestReleases || [];
    const versions = (d.activeVersions || []).map((v) => ({ label: v.version, value: Number(v.count) || 0 }));
    container.innerHTML = `
      <div class="page-head">
        <div class="field narrow">
          <label for="ov-range">بازه زمانی</label>
          <select class="input" id="ov-range">${rangeOptionsHTML(range)}</select>
        </div>
      </div>
      <div class="grid grid-5">
        ${statCard(faNum(d.installationsTotal), 'نصب‌ها')}
        ${statCard(faNum(d.usersTotal), 'کاربران یکتا')}
        ${statCard(faNum(d.dau), 'فعال روزانه (DAU)')}
        ${statCard(faNum(d.wau), 'فعال هفتگی (WAU)')}
        ${statCard(faNum(d.mau), 'فعال ماهانه (MAU)')}
      </div>
      <div class="grid grid-4">
        ${statCard(faNum(d.newUsers), 'کاربران جدید')}
        ${statCard(faNum(d.returningUsers), 'کاربران بازگشتی')}
        ${statCard(faNum(d.launchesTotal), 'مجموع اجراها')}
        ${statCard(faNum(d.outdatedCount), 'نصب‌های قدیمی', true)}
      </div>
      <div class="card">
        <div class="card-title">نصب‌ها بر اساس پلتفرم</div>
        <div class="grid grid-3 card-grid">
          ${statCard(faNum(np.android), 'اندروید')}
          ${statCard(faNum(np.windowsInstaller), 'ویندوز نصب‌کننده')}
          ${statCard(faNum(np.windowsPortable), 'ویندوز پرتابل')}
        </div>
      </div>
      <div class="card">
        <div class="card-title">نسخه‌های فعال</div>
        ${versions.length
          ? '<div class="chart-box short"><canvas id="ov-versions" aria-label="نمودار نسخه‌های فعال"></canvas></div>'
          : `<div class="empty-state">${EMPTY_MSG}</div>`}
      </div>
      <div class="card">
        <div class="card-title">آمار اعلان‌ها</div>
        <div class="grid grid-3 card-grid">
          ${statCard(faNum(ns.sent), 'ارسال‌شده')}
          ${statCard(faNum(ns.delivered), 'تحویل‌شده')}
          ${statCard(faNum(ns.read), 'خوانده‌شده')}
        </div>
      </div>
      <div class="card">
        <div class="card-title">آخرین نسخه‌های منتشرشده</div>
        <div class="table-wrap">
          <table class="tbl">
            <thead><tr><th>نسخه</th><th>پلتفرم</th><th>نوع توزیع</th><th>تاریخ انتشار</th></tr></thead>
            <tbody>${latest.length ? latest.map((r) => `
              <tr>
                <td class="mono">${esc(r.version)}</td>
                <td>${esc(PLATFORM_LABELS[r.platform] || r.platform || '—')}</td>
                <td>${esc(DIST_LABELS[r.distributionType] || r.distributionType || '—')}</td>
                <td>${faDate(r.publishedAt)}</td>
              </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
          </table>
        </div>
      </div>`;
    document.getElementById('ov-range').addEventListener('change', (e) => {
      overviewState.range = e.target.value;
      guarded(container, () => renderOverview(container));
    });
    if (versions.length) {
      registerChart(document.getElementById('ov-versions'), () => drawHBarChart(document.getElementById('ov-versions'), versions));
    }
  }

  /* ================= صفحه: کاربران ================= */

  async function renderUsers(container) {
    const q = usersState;
    const params = new URLSearchParams();
    if (q.query) params.set('query', q.query);
    if (q.status) params.set('status', q.status);
    params.set('page', String(q.page));
    params.set('pageSize', String(q.pageSize));
    const d = await api('GET', '/users?' + params.toString());
    const items = d.items || [];
    const info = { page: d.page || q.page, pageSize: d.pageSize || q.pageSize, total: d.total || 0 };
    container.innerHTML = `
      <div class="filters">
        <div class="field">
          <label for="u-q">جستجو (شناسه کاربر یا شناسه ناشناس)</label>
          <input class="input" id="u-q" placeholder="مثلاً 3f2a…">
        </div>
        <div class="field narrow">
          <label for="u-status">وضعیت</label>
          <select class="input" id="u-status">
            <option value="">همه</option>
            <option value="active">فعال</option>
            <option value="blocked">مسدود</option>
          </select>
        </div>
        <div class="field narrow">
          <label>&nbsp;</label>
          <button type="button" class="btn btn-primary" id="u-apply">اعمال فیلتر</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>شناسه</th><th>شناسه ناشناس</th><th>تاریخ عضویت</th><th>آخرین فعالیت</th><th>وضعیت</th><th>نصب‌ها</th><th>عملیات</th></tr></thead>
          <tbody>${items.length ? items.map((u) => `
            <tr>
              <td class="mono" title="${esc(u.id)}">${esc(shortId(u.id))}</td>
              <td class="mono" title="${esc(u.anonymousUserId)}">${esc(shortId(u.anonymousUserId))}</td>
              <td>${faDate(u.createdAt)}</td>
              <td>${faDateTime(u.lastActiveAt)}</td>
              <td>${badge(u.status)}</td>
              <td>${faNum(u.installationsCount)}</td>
              <td><button type="button" class="btn btn-sm ${u.status === 'blocked' ? 'btn-ghost' : 'btn-danger'}" data-block="${esc(u.id)}">${u.status === 'blocked' ? 'رفع مسدودی' : 'مسدودسازی'}</button></td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>
      ${paginationHTML(info)}`;
    document.getElementById('u-q').value = q.query;
    document.getElementById('u-status').value = q.status;
    document.getElementById('u-apply').addEventListener('click', () => {
      q.query = document.getElementById('u-q').value.trim();
      q.status = document.getElementById('u-status').value;
      q.page = 1;
      guarded(container, () => renderUsers(container));
    });
    document.getElementById('u-q').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') document.getElementById('u-apply').click();
    });
    bindPagination(container, info, (p) => { q.page = p; guarded(container, () => renderUsers(container)); });
    container.querySelectorAll('[data-block]').forEach((b) => {
      b.addEventListener('click', async (e) => {
        e.stopPropagation();
        const id = b.getAttribute('data-block');
        const target = items.find((x) => String(x.id) === id);
        const blocking = !target || target.status !== 'blocked';
        const ok = await confirmModal({
          title: blocking ? 'مسدودسازی کاربر' : 'رفع مسدودی کاربر',
          message: blocking
            ? 'کاربر مسدودشده امکان استفاده از سرویس را نخواهد داشت. ادامه می‌دهید؟'
            : 'دسترسی کاربر بازگردانده می‌شود. ادامه می‌دهید؟',
          confirmText: blocking ? 'مسدودسازی' : 'رفع مسدودی'
        });
        if (!ok) return;
        try {
          await api('POST', '/users/' + encodeURIComponent(id) + '/status', { status: blocking ? 'blocked' : 'active' });
          toast(blocking ? 'کاربر مسدود شد' : 'مسدودی کاربر برداشته شد');
          guarded(container, () => renderUsers(container));
        } catch (err) {
          if (!err.handled) toast(err.message || 'عملیات ناموفق بود', 'error');
        }
      });
    });
  }

  /* ================= صفحه: نصب‌ها ================= */

  async function renderInstallations(container) {
    const q = instState;
    const params = new URLSearchParams();
    if (q.query) params.set('query', q.query);
    if (q.platform) params.set('platform', q.platform);
    if (q.distributionType) params.set('distributionType', q.distributionType);
    if (q.version) params.set('version', q.version);
    if (q.status) params.set('status', q.status);
    if (q.lastSeenWithin) params.set('lastSeenWithin', q.lastSeenWithin);
    params.set('page', String(q.page));
    params.set('pageSize', String(q.pageSize));
    const d = await api('GET', '/installations?' + params.toString());
    const items = d.items || [];
    const info = { page: d.page || q.page, pageSize: d.pageSize || q.pageSize, total: d.total || 0 };
    container.innerHTML = `
      <div class="filters">
        <div class="field">
          <label for="i-q">جستجو</label>
          <input class="input" id="i-q" placeholder="شناسه نصب یا کاربر…">
        </div>
        <div class="field narrow">
          <label for="i-platform">پلتفرم</label>
          <select class="input" id="i-platform">
            <option value="">همه</option>
            <option value="android">اندروید</option>
            <option value="windows">ویندوز</option>
          </select>
        </div>
        <div class="field narrow">
          <label for="i-dist">نوع توزیع</label>
          <select class="input" id="i-dist">
            <option value="">همه</option>
            <option value="apk">APK</option>
            <option value="installer">نصب‌کننده</option>
            <option value="portable">پرتابل</option>
          </select>
        </div>
        <div class="field narrow">
          <label for="i-version">نسخه</label>
          <input class="input" id="i-version" placeholder="مثلاً 1.2.0">
        </div>
        <div class="field narrow">
          <label for="i-status">وضعیت</label>
          <select class="input" id="i-status">
            <option value="">همه</option>
            <option value="active">فعال</option>
            <option value="revoked">لغو دسترسی</option>
          </select>
        </div>
        <div class="field narrow">
          <label for="i-lastseen">آخرین بازدید</label>
          <select class="input" id="i-lastseen">
            <option value="">همه</option>
            <option value="1h">ساعت اخیر</option>
            <option value="24h">۲۴ ساعت اخیر</option>
            <option value="7d">۷ روز اخیر</option>
            <option value="30d">۳۰ روز اخیر</option>
          </select>
        </div>
        <div class="field narrow">
          <label>&nbsp;</label>
          <button type="button" class="btn btn-primary" id="i-apply">اعمال فیلتر</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>شناسه نصب</th><th>پلتفرم</th><th>نوع توزیع</th><th>نسخه</th><th>وضعیت</th><th>برچسب دستگاه</th><th>آخرین بازدید</th><th>جزئیات</th></tr></thead>
          <tbody>${items.length ? items.map((it) => `
            <tr class="clickable" data-detail="${esc(it.id)}">
              <td class="mono" title="${esc(it.id)}">${esc(shortId(it.id))}</td>
              <td>${esc(PLATFORM_LABELS[it.platform] || it.platform || '—')}</td>
              <td>${esc(DIST_LABELS[it.distributionType] || it.distributionType || '—')}</td>
              <td class="mono">${esc(it.appVersion || it.currentVersion || '—')}</td>
              <td>${badge(it.status)}</td>
              <td>${esc(it.deviceLabel || '—')}</td>
              <td>${faDateTime(it.lastSeenAt || it.lastSeen)}</td>
              <td><button type="button" class="btn btn-ghost btn-sm" data-detail="${esc(it.id)}">مشاهده</button></td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>
      ${paginationHTML(info)}`;
    document.getElementById('i-q').value = q.query;
    document.getElementById('i-platform').value = q.platform;
    document.getElementById('i-dist').value = q.distributionType;
    document.getElementById('i-version').value = q.version;
    document.getElementById('i-status').value = q.status;
    document.getElementById('i-lastseen').value = q.lastSeenWithin;
    document.getElementById('i-apply').addEventListener('click', () => {
      q.query = document.getElementById('i-q').value.trim();
      q.platform = document.getElementById('i-platform').value;
      q.distributionType = document.getElementById('i-dist').value;
      q.version = document.getElementById('i-version').value.trim();
      q.status = document.getElementById('i-status').value;
      q.lastSeenWithin = document.getElementById('i-lastseen').value;
      q.page = 1;
      guarded(container, () => renderInstallations(container));
    });
    document.getElementById('i-q').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') document.getElementById('i-apply').click();
    });
    bindPagination(container, info, (p) => { q.page = p; guarded(container, () => renderInstallations(container)); });
    container.querySelectorAll('[data-detail]').forEach((elx) => {
      elx.addEventListener('click', (e) => {
        e.stopPropagation();
        openInstallationModal(elx.getAttribute('data-detail'), container);
      });
    });
  }

  async function openInstallationModal(id, container) {
    const md = openModal(`<div class="spinner"></div>`, { wide: true });
    let d;
    try {
      d = await api('GET', '/installations/' + encodeURIComponent(id));
    } catch (err) {
      md.close();
      if (!err.handled) toast(err.message || 'خطا در دریافت جزئیات', 'error');
      return;
    }
    const inst = d.installation || {};
    const user = d.user || {};
    const events = d.events || [];
    const deliveries = d.deliveries || [];
    md.el.innerHTML = `
      <div class="modal-head"><h3>جزئیات نصب</h3><button type="button" class="modal-close" aria-label="بستن">✕</button></div>
      <dl class="kv">
        <dt>شناسه نصب</dt><dd class="mono">${esc(inst.id || id)}</dd>
        <dt>پلتفرم</dt><dd>${esc(PLATFORM_LABELS[inst.platform] || inst.platform || '—')}</dd>
        <dt>نوع توزیع</dt><dd>${esc(DIST_LABELS[inst.distributionType] || inst.distributionType || '—')}</dd>
        <dt>نسخه فعلی</dt><dd class="mono">${esc(inst.appVersion || inst.currentVersion || '—')}</dd>
        <dt>وضعیت</dt><dd>${badge(inst.status)}</dd>
        <dt>برچسب دستگاه</dt><dd>${esc(inst.deviceLabel || '—')}</dd>
        <dt>تاریخ ایجاد</dt><dd>${faDateTime(inst.createdAt)}</dd>
        <dt>آخرین بازدید</dt><dd>${faDateTime(inst.lastSeenAt || inst.lastSeen)}</dd>
      </dl>
      <hr class="divider">
      <h3>کاربر مرتبط</h3>
      <dl class="kv">
        <dt>شناسه</dt><dd class="mono">${esc(user.id || '—')}</dd>
        <dt>شناسه ناشناس</dt><dd class="mono">${esc(user.anonymousUserId || '—')}</dd>
        <dt>وضعیت</dt><dd>${badge(user.status)}</dd>
        <dt>تعداد نصب‌ها</dt><dd>${faNum(user.installationsCount)}</dd>
      </dl>
      <hr class="divider">
      <div class="btn-row">
        <button type="button" class="btn btn-primary btn-sm" data-inst-act="active" ${inst.status === 'active' ? 'disabled' : ''}>فعال‌سازی</button>
        <button type="button" class="btn btn-danger btn-sm" data-inst-act="revoked" ${inst.status === 'revoked' ? 'disabled' : ''}>لغو دسترسی</button>
      </div>
      <hr class="divider">
      <h3>رویدادها (آخرین ${faNum(events.length)} مورد)</h3>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>رویداد</th><th>نسخه</th><th>زمان</th></tr></thead>
          <tbody>${events.length ? events.map((ev) => `
            <tr>
              <td>${esc(EVENT_LABELS[ev.type] || ev.type || '—')}</td>
              <td class="mono">${esc(ev.version || '—')}</td>
              <td>${faDateTime(ev.ts || ev.createdAt)}</td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>
      <h3 class="mt-12">تحویل اعلان‌ها</h3>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>شناسه اعلان</th><th>وضعیت</th><th>زمان</th></tr></thead>
          <tbody>${deliveries.length ? deliveries.map((dv) => `
            <tr>
              <td>${faNum(dv.notificationId)}</td>
              <td>${esc(DELIV_LABELS[dv.status] || dv.status || '—')}</td>
              <td>${faDateTime(dv.updatedAt || dv.createdAt)}</td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>`;
    md.el.querySelectorAll('[data-inst-act]').forEach((b) => {
      b.addEventListener('click', async () => {
        const st = b.getAttribute('data-inst-act');
        const ok = await confirmModal({
          title: st === 'active' ? 'فعال‌سازی نصب' : 'لغو دسترسی نصب',
          message: st === 'active'
            ? 'دسترسی این نصب به سرور بازیابی می‌شود. ادامه می‌دهید؟'
            : 'این نصب دیگر نمی‌تواند با سرور ارتباط بگیرد (heartbeat با خطای ۴۰۳ رد می‌شود). ادامه می‌دهید؟',
          confirmText: st === 'active' ? 'فعال‌سازی' : 'لغو دسترسی'
        });
        if (!ok) return;
        try {
          await api('POST', '/installations/' + encodeURIComponent(id) + '/status', { status: st });
          toast(st === 'active' ? 'نصب فعال شد' : 'دسترسی نصب لغو شد');
          md.close();
          if (container) guarded(container, () => renderInstallations(container));
        } catch (err) {
          if (!err.handled) toast(err.message || 'عملیات ناموفق بود', 'error');
        }
      });
    });
  }

  /* ================= صفحه: تحلیل کانال‌ها ================= */

  async function renderAnalytics(container, ch) {
    const st = analyticsState[ch] || (analyticsState[ch] = { range: '30d' });
    const d = await api('GET', '/analytics/' + ch + '?range=' + encodeURIComponent(st.range));
    const ret = d.retention || {};
    const dau = (d.dauSeries || []).map((p) => ({ label: dLabel(p.date), value: Number(p.count) || 0 }));
    const neu = (d.newSeries || []).map((p) => ({ label: dLabel(p.date), value: Number(p.count) || 0 }));
    const ver = (d.versionDistribution || []).map((p) => ({ label: p.version, value: Number(p.count) || 0 }));
    container.innerHTML = `
      <div class="page-head">
        <div class="field narrow">
          <label for="an-range">بازه زمانی</label>
          <select class="input" id="an-range">${rangeOptionsHTML(st.range)}</select>
        </div>
      </div>
      <div class="grid grid-3">
        ${statCard(ret.d1 == null ? '—' : pct(ret.d1), 'ماندگاری روز ۱ (D1)')}
        ${statCard(ret.d7 == null ? '—' : pct(ret.d7), 'ماندگاری روز ۷ (D7)')}
        ${statCard(ret.d30 == null ? '—' : pct(ret.d30), 'ماندگاری روز ۳۰ (D30)')}
      </div>
      <div class="grid grid-3">
        ${statCard(faNum(d.launchesTotal), 'مجموع اجراها')}
        ${statCard(faNum(d.updateChecks), 'بررسی‌های به‌روزرسانی')}
        ${statCard(faNum(d.updateDownloads), 'دانلودهای به‌روزرسانی')}
      </div>
      <div class="card">
        <div class="card-title">کاربران فعال روزانه</div>
        ${dau.length
          ? '<div class="chart-box"><canvas id="an-dau" aria-label="نمودار کاربران فعال روزانه"></canvas></div>'
          : `<div class="empty-state">${EMPTY_MSG}</div>`}
      </div>
      <div class="card">
        <div class="card-title">کاربران جدید</div>
        ${neu.length
          ? '<div class="chart-box"><canvas id="an-new" aria-label="نمودار کاربران جدید"></canvas></div>'
          : `<div class="empty-state">${EMPTY_MSG}</div>`}
      </div>
      <div class="card">
        <div class="card-title">توزیع نسخه‌ها</div>
        ${ver.length
          ? '<div class="chart-box"><canvas id="an-ver" aria-label="نمودار توزیع نسخه‌ها"></canvas></div>'
          : `<div class="empty-state">${EMPTY_MSG}</div>`}
      </div>`;
    document.getElementById('an-range').addEventListener('change', (e) => {
      st.range = e.target.value;
      guarded(container, () => renderAnalytics(container, ch));
    });
    if (dau.length) registerChart(document.getElementById('an-dau'), () => drawLineChart(document.getElementById('an-dau'), dau));
    if (neu.length) registerChart(document.getElementById('an-new'), () => drawLineChart(document.getElementById('an-new'), neu));
    if (ver.length) registerChart(document.getElementById('an-ver'), () => drawBarChart(document.getElementById('an-ver'), ver));
  }

  /* ================= صفحه: کاربران بازگشتی ================= */

  async function renderReturning(container) {
    const range = returningState.range;
    const results = await Promise.all([
      api('GET', '/stats/overview?range=' + encodeURIComponent(range)),
      api('GET', '/users?page=1&pageSize=100')
    ]);
    const ov = results[0] || {};
    const usersRes = results[1] || {};
    const allItems = usersRes.items || [];
    const items = allItems
      .filter((u) => Number(u.installationsCount) > 1)
      .sort((a, b) => (Number(b.lastActiveAt) || 0) - (Number(a.lastActiveAt) || 0));
    const truncated = (Number(usersRes.total) || 0) > 100 || allItems.length >= 100;
    container.innerHTML = `
      <div class="page-head">
        <div class="field narrow">
          <label for="rt-range">بازه زمانی آمار</label>
          <select class="input" id="rt-range">${rangeOptionsHTML(range)}</select>
        </div>
      </div>
      <div class="grid grid-4">
        ${statCard(faNum(ov.newUsers), 'کاربران جدید')}
        ${statCard(faNum(ov.returningUsers), 'کاربران بازگشتی')}
        ${statCard(faNum(ov.usersTotal), 'کل کاربران یکتا')}
        ${statCard(faNum(items.length), 'کاربران با بیش از یک نصب')}
      </div>
      ${truncated ? `<div class="card note-box">فهرست زیر از میان ۱۰۰ کاربر اخیر استخراج شده است و ممکن است کامل نباشد. برای بررسی دقیق‌تر از صفحه «کاربران» با جستجو استفاده کنید.</div>` : ''}
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>شناسه</th><th>شناسه ناشناس</th><th>تعداد نصب‌ها</th><th>آخرین فعالیت</th><th>وضعیت</th></tr></thead>
          <tbody>${items.length ? items.map((u) => `
            <tr>
              <td class="mono" title="${esc(u.id)}">${esc(shortId(u.id))}</td>
              <td class="mono" title="${esc(u.anonymousUserId)}">${esc(shortId(u.anonymousUserId))}</td>
              <td>${faNum(u.installationsCount)}</td>
              <td>${faDateTime(u.lastActiveAt)}</td>
              <td>${badge(u.status)}</td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>`;
    document.getElementById('rt-range').addEventListener('change', (e) => {
      returningState.range = e.target.value;
      guarded(container, () => renderReturning(container));
    });
  }

  /* ================= صفحه: مدیریت نسخه‌ها ================= */

  async function renderVersions(container) {
    const results = await Promise.all([
      api('GET', '/stats/overview?range=all'),
      api('GET', '/settings')
    ]);
    const ov = results[0] || {};
    const settingsRes = results[1] || {};
    const settings = settingsRes.settings || {};
    const minEntry = settings.minVersions;
    const minVal = minEntry ? (minEntry.value || {}) : {};
    const versions = (ov.activeVersions || []).map((v) => ({ label: v.version, value: Number(v.count) || 0 }));
    container.innerHTML = `
      <div class="grid grid-3">
        ${statCard(faNum(ov.installationsTotal), 'کل نصب‌ها')}
        ${statCard(faNum(ov.outdatedCount), 'نصب‌های قدیمی', true)}
        ${statCard(faNum(versions.length), 'تعداد نسخه‌های فعال')}
      </div>
      <div class="card">
        <div class="card-title">توزیع نسخه‌های فعال</div>
        ${versions.length
          ? '<div class="chart-box"><canvas id="vr-chart" aria-label="نمودار نسخه‌های فعال"></canvas></div>'
          : `<div class="empty-state">${EMPTY_MSG}</div>`}
      </div>
      <div class="card">
        <div class="card-title">حداقل نسخه‌های مجاز (از تنظیمات)</div>
        <div class="chip-row">
          <span class="chip">اندروید: <b class="mono">${esc(minVal.android || '—')}</b></span>
          <span class="chip">ویندوز: <b class="mono">${esc(minVal.windows || '—')}</b></span>
        </div>
        <div class="hint mt-8">این مقادیر از کلید «minVersions» در تنظیمات برنامه خوانده می‌شود و کلاینت‌ها برای اجبار به‌روزرسانی استفاده می‌کنند.</div>
        <div class="btn-row mt-12">
          <button type="button" class="btn btn-ghost btn-sm" data-go="#/settings">ویرایش تنظیمات</button>
          <button type="button" class="btn btn-ghost btn-sm" data-go="#/releases">مدیریت نسخه‌های انتشار</button>
          <button type="button" class="btn btn-ghost btn-sm" data-go="#/notifications">اعلان‌ها</button>
        </div>
      </div>`;
    document.querySelectorAll('[data-go]').forEach((b) => {
      b.addEventListener('click', () => { location.hash = b.getAttribute('data-go'); });
    });
    if (versions.length) registerChart(document.getElementById('vr-chart'), () => drawBarChart(document.getElementById('vr-chart'), versions));
  }

  /* ================= صفحه: مدیریت نسخه‌های انتشار ================= */

  function releaseActionButtons(r) {
    const btns = [];
    if (r.status === 'draft') btns.push(`<button type="button" class="btn btn-primary btn-sm" data-rel-act="publish" data-rel-id="${esc(r.id)}">انتشار</button>`);
    if (r.status !== 'archived') btns.push(`<button type="button" class="btn btn-ghost btn-sm" data-rel-act="archive" data-rel-id="${esc(r.id)}">آرشیو</button>`);
    btns.push(`<button type="button" class="btn btn-ghost btn-sm" data-rel-act="mandatory" data-rel-id="${esc(r.id)}">${r.mandatory ? 'اختیاری شود' : 'اجباری شود'}</button>`);
    return btns.join(' ');
  }

  async function renderReleases(container) {
    const d = await api('GET', '/releases?page=' + String(releasesState.page));
    const items = d.items || [];
    const info = { page: d.page || releasesState.page, pageSize: items.length || 10, total: d.total || 0 };
    container.innerHTML = `
      <div class="page-head">
        <div class="actions">
          <button type="button" class="btn btn-ghost" id="rl-sync">همگام‌سازی از GitFlic</button>
          <button type="button" class="btn btn-primary" id="rl-manual">ثبت دستی</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>نسخه</th><th>پلتفرم</th><th>نوع توزیع</th><th>نام فایل</th><th>حجم</th><th>SHA-256</th><th>وضعیت</th><th>اجبار</th><th>تاریخ انتشار</th><th>عملیات</th></tr></thead>
          <tbody>${items.length ? items.map((r) => `
            <tr>
              <td class="mono">${esc(r.version)}</td>
              <td>${esc(PLATFORM_LABELS[r.platform] || r.platform || '—')}</td>
              <td>${esc(DIST_LABELS[r.distributionType] || r.distributionType || '—')}</td>
              <td class="mono">${esc(r.fileName || r.file_name || '—')}</td>
              <td>${humanSize(r.fileSize !== undefined ? r.fileSize : r.file_size)}</td>
              <td class="mono" title="${esc(r.sha256 || '')}">${esc(shortSha(r.sha256))}</td>
              <td>${badge(r.status)}</td>
              <td>${r.mandatory ? '<span class="badge lime">اجباری</span>' : '<span class="badge neutral">اختیاری</span>'}</td>
              <td>${faDate(r.publishedAt)}</td>
              <td><div class="btn-row">${releaseActionButtons(r)}</div></td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>
      ${paginationHTML(info)}`;
    bindPagination(container, info, (p) => { releasesState.page = p; guarded(container, () => renderReleases(container)); });
    document.getElementById('rl-sync').addEventListener('click', async (e) => {
      const btn = e.currentTarget;
      btn.disabled = true;
      btn.textContent = 'در حال همگام‌سازی…';
      try {
        const r = await api('POST', '/gitflic/sync');
        const chs = (r && r.channels) || {};
        gitflicLastResult = { synced: r && r.synced, channels: chs };
        const parts = [];
        if (chs.android !== undefined) parts.push('اندروید: ' + chs.android);
        if (chs.installer !== undefined) parts.push('نصب‌کننده: ' + chs.installer);
        if (chs.portable !== undefined) parts.push('پرتابل: ' + chs.portable);
        toast((parts.length ? parts.join(' | ') : 'بدون جزئیات') + ' — تعداد: ' + faNum(r && r.synced), 'success', 'همگام‌سازی انجام شد');
        guarded(container, () => renderReleases(container));
      } catch (err) {
        if (!err.handled) toast(err.message || 'همگام‌سازی ناموفق بود', 'error');
        btn.disabled = false;
        btn.textContent = 'همگام‌سازی از GitFlic';
      }
    });
    document.getElementById('rl-manual').addEventListener('click', () => openManualReleaseModal(container));
    container.querySelectorAll('[data-rel-act]').forEach((b) => {
      b.addEventListener('click', async (e) => {
        e.stopPropagation();
        const id = b.getAttribute('data-rel-id');
        const act = b.getAttribute('data-rel-act');
        const rel = items.find((x) => String(x.id) === String(id));
        let body;
        let title;
        let message;
        let confirmText;
        if (act === 'publish') {
          body = { status: 'published' };
          title = 'انتشار نسخه';
          message = 'نسخه «' + (rel ? rel.version : '') + '» برای همه کلاینت‌های این کانال قابل دریافت می‌شود. ادامه می‌دهید؟';
          confirmText = 'انتشار';
        } else if (act === 'archive') {
          body = { status: 'archived' };
          title = 'آرشیو نسخه';
          message = 'نسخه آرشیو می‌شود و در بررسی‌های به‌روزرسانی ارائه نمی‌گردد. ادامه می‌دهید؟';
          confirmText = 'آرشیو';
        } else {
          const nv = !(rel && rel.mandatory);
          body = { mandatory: nv };
          title = nv ? 'اجباری کردن نسخه' : 'اختیاری کردن نسخه';
          message = nv
            ? 'کلاینت‌ها پیش از ادامه کار باید این نسخه را نصب کنند. ادامه می‌دهید؟'
            : 'این نسخه از حالت اجباری خارج می‌شود. ادامه می‌دهید؟';
          confirmText = nv ? 'اجباری شود' : 'اختیاری شود';
        }
        const ok = await confirmModal({ title, message, confirmText });
        if (!ok) return;
        try {
          await api('PUT', '/releases/' + encodeURIComponent(id), body);
          toast('تغییرات با موفقیت ذخیره شد');
          guarded(container, () => renderReleases(container));
        } catch (err) {
          if (!err.handled) toast(err.message || 'عملیات ناموفق بود', 'error');
        }
      });
    });
  }

  function openManualReleaseModal(container) {
    const { el, close } = openModal(`
      <div class="modal-head"><h3>ثبت دستی نسخه</h3><button type="button" class="modal-close" aria-label="بستن">✕</button></div>
      <form id="rl-form" novalidate>
        <div class="form-row">
          <div class="field">
            <label for="rl-platform">پلتفرم</label>
            <select class="input" id="rl-platform">
              <option value="android">اندروید</option>
              <option value="windows">ویندوز</option>
            </select>
          </div>
          <div class="field">
            <label for="rl-dist">نوع توزیع</label>
            <select class="input" id="rl-dist">
              <option value="apk">APK</option>
              <option value="installer">نصب‌کننده</option>
              <option value="portable">پرتابل</option>
            </select>
          </div>
        </div>
        <div class="form-row">
          <div class="field">
            <label for="rl-version">نسخه (مثلاً 1.2.0)</label>
            <input class="input" id="rl-version" placeholder="1.2.0">
          </div>
          <div class="field">
            <label for="rl-min">حداقل نسخه مجاز</label>
            <input class="input" id="rl-min" placeholder="1.0.0">
          </div>
        </div>
        <div class="field">
          <label for="rl-url">آدرس دانلود (URL رسمی GitFlic)</label>
          <input class="input mono" id="rl-url" dir="ltr" placeholder="https://gitflic.ru/…">
        </div>
        <div class="form-row">
          <div class="field">
            <label for="rl-file">نام فایل</label>
            <input class="input mono" id="rl-file" dir="ltr" placeholder="MiliConfig-1.2.0.apk">
          </div>
          <div class="field">
            <label for="rl-size">حجم فایل (بایت)</label>
            <input class="input" id="rl-size" type="number" min="0" placeholder="12345678">
          </div>
        </div>
        <div class="field">
          <label for="rl-sha">SHA-256</label>
          <input class="input mono" id="rl-sha" dir="ltr" placeholder="هش ۶۴ کاراکتری">
        </div>
        <div class="field">
          <label for="rl-notes">خلاصه تغییرات</label>
          <textarea class="input" id="rl-notes" rows="4"></textarea>
        </div>
        <div class="form-row">
          <div class="field">
            <label for="rl-status">وضعیت</label>
            <select class="input" id="rl-status">
              <option value="draft">پیش‌نویس</option>
              <option value="published">منتشرشده</option>
            </select>
          </div>
          <div class="field">
            <label for="rl-mandatory">اجبار به‌روزرسانی</label>
            <select class="input" id="rl-mandatory">
              <option value="false">اختیاری</option>
              <option value="true">اجباری</option>
            </select>
          </div>
        </div>
        <div class="modal-foot">
          <button type="button" class="btn btn-ghost" id="rl-cancel">انصراف</button>
          <button type="submit" class="btn btn-primary" id="rl-submit">ثبت نسخه</button>
        </div>
      </form>`, { wide: true });
    const closeFn = close;
    el.querySelector('#rl-cancel').addEventListener('click', closeFn);
    el.querySelector('#rl-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      const val = (id) => el.querySelector('#' + id).value;
      const payload = {
        platform: val('rl-platform'),
        distributionType: val('rl-dist'),
        version: val('rl-version').trim(),
        releaseNotes: val('rl-notes'),
        downloadUrl: val('rl-url').trim(),
        fileName: val('rl-file').trim(),
        fileSize: Number(val('rl-size')) || 0,
        sha256: val('rl-sha').trim(),
        minimumVersion: val('rl-min').trim(),
        mandatory: val('rl-mandatory') === 'true',
        status: val('rl-status')
      };
      if (!payload.version || !payload.platform || !payload.distributionType) {
        toast('نسخه، پلتفرم و نوع توزیع الزامی است', 'error');
        return;
      }
      const btn = el.querySelector('#rl-submit');
      btn.disabled = true;
      btn.textContent = 'در حال ثبت…';
      try {
        await api('POST', '/releases', payload);
        toast('نسخه با موفقیت ثبت شد');
        closeFn();
        releasesState.page = 1;
        if (container) guarded(container, () => renderReleases(container));
      } catch (err) {
        btn.disabled = false;
        btn.textContent = 'ثبت نسخه';
        if (!err.handled) toast(err.message || 'ثبت نسخه ناموفق بود', 'error');
      }
    });
  }

  /* ================= صفحه: اعلان‌ها ================= */

  async function renderNotifications(container) {
    const d = await api('GET', '/notifications?page=' + String(notifState.page));
    const items = d.items || d.notifications || [];
    const info = { page: d.page || notifState.page, pageSize: items.length || 10, total: d.total || 0 };
    container.innerHTML = `
      <div class="page-head">
        <div class="actions">
          <button type="button" class="btn btn-primary" id="nt-new">اعلان جدید</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>عنوان</th><th>نوع</th><th>پلتفرم هدف</th><th>نسخه هدف</th><th>اولویت</th><th>وضعیت</th><th>زمان‌بندی</th><th>انقضا</th><th>ایجاد</th><th>عملیات</th></tr></thead>
          <tbody>${items.length ? items.map((n) => {
            const type = n.notificationType || n.type;
            const cancellable = n.status === 'scheduled' || n.status === 'active';
            return `
            <tr>
              <td>${esc(shortText(n.title, 40))}</td>
              <td>${esc(NTYPE_LABELS[type] || type || '—')}</td>
              <td>${esc(PLATFORM_LABELS[n.targetPlatform] || n.targetPlatform || '—')}</td>
              <td class="mono">${esc(n.targetVersion || '—')}</td>
              <td>${esc(PRIORITY_LABELS[n.priority] || n.priority || '—')}</td>
              <td>${badge(n.status)}</td>
              <td>${faDateTime(n.scheduledAt)}</td>
              <td>${faDateTime(n.expiresAt)}</td>
              <td>${faDateTime(n.createdAt)}</td>
              <td>${cancellable ? `<button type="button" class="btn btn-danger btn-sm" data-nt-cancel="${esc(n.id)}">لغو</button>` : '—'}</td>
            </tr>`;
          }).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>
      ${paginationHTML(info)}`;
    bindPagination(container, info, (p) => { notifState.page = p; guarded(container, () => renderNotifications(container)); });
    document.getElementById('nt-new').addEventListener('click', () => openNotificationModal(container));
    container.querySelectorAll('[data-nt-cancel]').forEach((b) => {
      b.addEventListener('click', async () => {
        const id = b.getAttribute('data-nt-cancel');
        const ok = await confirmModal({
          title: 'لغو اعلان',
          message: 'این اعلان لغو می‌شود و به کاربران جدید نمایش داده نمی‌شود. ادامه می‌دهید؟',
          confirmText: 'لغو اعلان'
        });
        if (!ok) return;
        try {
          await api('POST', '/notifications/' + encodeURIComponent(id) + '/cancel');
          toast('اعلان لغو شد');
          guarded(container, () => renderNotifications(container));
        } catch (err) {
          if (!err.handled) toast(err.message || 'عملیات ناموفق بود', 'error');
        }
      });
    });
  }

  function openNotificationModal(container) {
    const { el, close } = openModal(`
      <div class="modal-head"><h3>ایجاد اعلان</h3><button type="button" class="modal-close" aria-label="بستن">✕</button></div>
      <form id="nt-form" novalidate>
        <div class="field">
          <label for="nt-title">عنوان</label>
          <input class="input" id="nt-title">
        </div>
        <div class="field">
          <label for="nt-message">متن اعلان</label>
          <textarea class="input" id="nt-message" rows="4"></textarea>
        </div>
        <div class="form-row">
          <div class="field">
            <label for="nt-type">نوع اعلان</label>
            <select class="input" id="nt-type">
              <option value="general_announcement">اطلاعیه عمومی</option>
              <option value="new_version">نسخه جدید</option>
              <option value="important_update">به‌روزرسانی مهم</option>
              <option value="maintenance">نگهداری</option>
              <option value="service_interruption">وقفه سرویس</option>
              <option value="custom">سفارشی</option>
            </select>
          </div>
          <div class="field">
            <label for="nt-platform">پلتفرم هدف</label>
            <select class="input" id="nt-platform">
              <option value="all">همه پلتفرم‌ها</option>
              <option value="android">اندروید</option>
              <option value="windows">ویندوز</option>
              <option value="installer">ویندوز نصب‌کننده</option>
              <option value="portable">ویندوز پرتابل</option>
            </select>
          </div>
        </div>
        <div class="form-row">
          <div class="field">
            <label for="nt-version">نسخه هدف</label>
            <input class="input mono" id="nt-version" dir="ltr" value="all">
            <div class="hint">«all» برای همه نسخه‌ها یا نسخه دقیق یا پیشوند ‎&lt;=x.y.z</div>
          </div>
          <div class="field">
            <label for="nt-priority">اولویت</label>
            <select class="input" id="nt-priority">
              <option value="normal">عادی</option>
              <option value="high">مهم</option>
            </select>
          </div>
        </div>
        <div class="field">
          <label for="nt-url">آدرس مقصد (اختیاری)</label>
          <input class="input mono" id="nt-url" dir="ltr" placeholder="https://…">
        </div>
        <div class="form-row">
          <div class="field">
            <label for="nt-scheduled">زمان‌بندی ارسال (اختیاری)</label>
            <input class="input" id="nt-scheduled" type="datetime-local">
          </div>
          <div class="field">
            <label for="nt-expires">زمان انقضا (اختیاری)</label>
            <input class="input" id="nt-expires" type="datetime-local">
          </div>
        </div>
        <div class="modal-foot">
          <button type="button" class="btn btn-ghost" id="nt-cancel">انصراف</button>
          <button type="submit" class="btn btn-primary" id="nt-submit">ایجاد اعلان</button>
        </div>
      </form>`, { wide: true });
    el.querySelector('#nt-cancel').addEventListener('click', close);
    el.querySelector('#nt-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      const val = (id) => el.querySelector('#' + id).value;
      const payload = {
        title: val('nt-title').trim(),
        message: val('nt-message').trim(),
        notificationType: val('nt-type'),
        targetPlatform: val('nt-platform'),
        targetVersion: val('nt-version').trim() || 'all',
        priority: val('nt-priority')
      };
      const url = val('nt-url').trim();
      if (url) payload.destinationUrl = url;
      const sch = val('nt-scheduled');
      const exp = val('nt-expires');
      if (sch) payload.scheduledAt = new Date(sch).getTime();
      if (exp) payload.expiresAt = new Date(exp).getTime();
      if (!payload.title || !payload.message) {
        toast('عنوان و متن اعلان الزامی است', 'error');
        return;
      }
      const btn = el.querySelector('#nt-submit');
      btn.disabled = true;
      btn.textContent = 'در حال ارسال…';
      try {
        await api('POST', '/notifications', payload);
        toast('اعلان با موفقیت ایجاد شد');
        close();
        notifState.page = 1;
        if (container) guarded(container, () => renderNotifications(container));
      } catch (err) {
        btn.disabled = false;
        btn.textContent = 'ایجاد اعلان';
        if (!err.handled) toast(err.message || 'ایجاد اعلان ناموفق بود', 'error');
      }
    });
  }

  /* ================= صفحه: تنظیمات برنامه ================= */

  function settingValueSummary(v) {
    if (v === null || v === undefined) return '—';
    const s = typeof v === 'object' ? JSON.stringify(v) : String(v);
    return shortText(s, 90);
  }

  async function renderSettings(container) {
    const d = await api('GET', '/settings');
    const settings = d.settings || {};
    const keys = (d.keys && d.keys.length ? d.keys : Object.keys(settings)).slice().sort();
    container.innerHTML = keys.map((k) => {
      const entry = settings[k] || {};
      const val = entry.value;
      const label = SETTING_LABELS[k] || k;
      // null و اشیاء/آرایه‌ها با ویرایشگر JSON مدیریت می‌شوند
      const isObj = val === null || typeof val === 'object';
      let editor;
      if (isObj) {
        editor = `
          <textarea class="input json-editor" data-key="${esc(k)}" rows="6" dir="ltr" spellcheck="false">${esc(JSON.stringify(val, null, 2))}</textarea>
          <div class="hint">مقدار باید JSON معتبر باشد؛ در صورت نامعتبر بودن، ذخیره انجام نمی‌شود.</div>`;
      } else if (SETTING_BOOL.has(k)) {
        editor = `
          <select class="input scalar-editor" data-key="${esc(k)}">
            <option value="true"${val === true ? ' selected' : ''}>فعال</option>
            <option value="false"${val !== true ? ' selected' : ''}>غیرفعال</option>
          </select>`;
      } else {
        editor = `
          <input class="input scalar-editor" data-key="${esc(k)}" type="${SETTING_NUMERIC.has(k) ? 'number' : 'text'}" value="${esc(val === null || val === undefined ? '' : String(val))}">`;
      }
      return `
      <div class="card" data-card="${esc(k)}">
        <div class="card-title">
          <span>${esc(label)} <span class="mono small muted">(${esc(k)})</span></span>
          <span class="chip">نسخه: ${faNum(entry.version)}</span>
        </div>
        ${editor}
        <div class="btn-row mt-12">
          <button type="button" class="btn btn-primary btn-sm" data-save="${esc(k)}">ذخیره</button>
          <button type="button" class="btn btn-ghost btn-sm" data-history="${esc(k)}">تاریخچه</button>
        </div>
      </div>`;
    }).join('');
    // اعتبارسنجی زنده JSON
    container.querySelectorAll('.json-editor').forEach((ta) => {
      ta.addEventListener('input', () => {
        try {
          JSON.parse(ta.value);
          ta.classList.remove('invalid');
        } catch (e) {
          ta.classList.add('invalid');
        }
      });
    });
    container.querySelectorAll('[data-save]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        const k = btn.getAttribute('data-save');
        const card = container.querySelector('[data-card="' + k + '"]');
        const ta = card.querySelector('.json-editor');
        let value;
        if (ta) {
          try {
            value = JSON.parse(ta.value);
            ta.classList.remove('invalid');
          } catch (e) {
            ta.classList.add('invalid');
            toast('مقدار JSON نامعتبر است — ذخیره انجام نشد', 'error');
            return;
          }
        } else {
          const inp = card.querySelector('.scalar-editor');
          if (inp.tagName === 'SELECT') value = inp.value === 'true';
          else if (SETTING_NUMERIC.has(k)) value = Number(inp.value) || 0;
          else value = inp.value.trim();
        }
        const note = await noteModal('ذخیره تنظیم «' + (SETTING_LABELS[k] || k) + '»');
        if (note === null) return;
        try {
          await api('PUT', '/settings/' + encodeURIComponent(k), { value, note });
          toast('تنظیمات با موفقیت ذخیره شد');
          guarded(container, () => renderSettings(container));
        } catch (err) {
          if (!err.handled) toast(err.message || 'ذخیره ناموفق بود', 'error');
        }
      });
    });
    container.querySelectorAll('[data-history]').forEach((btn) => {
      btn.addEventListener('click', () => openHistoryModal(btn.getAttribute('data-history'), container));
    });
  }

  async function openHistoryModal(key, container) {
    const md = openModal(`<div class="spinner"></div>`, { wide: true });
    let list;
    try {
      const h = await api('GET', '/settings/' + encodeURIComponent(key) + '/history');
      list = Array.isArray(h) ? h : (h.items || []);
    } catch (err) {
      md.close();
      if (!err.handled) toast(err.message || 'خطا در دریافت تاریخچه', 'error');
      return;
    }
    md.el.innerHTML = `
      <div class="modal-head"><h3>تاریخچه تنظیم «${esc(SETTING_LABELS[key] || key)}»</h3><button type="button" class="modal-close" aria-label="بستن">✕</button></div>
      ${list.length ? list.map((v) => `
        <div class="history-item">
          <div class="history-head">
            <span class="chip">نسخه ${faNum(v.version)}</span>
            <span class="small muted">${faDateTime(v.changedAt)} — ${esc(v.changedBy || '—')}</span>
          </div>
          <div class="mono small value-summary">${esc(settingValueSummary(v.value))}</div>
          ${v.note ? `<div class="hint">یادداشت: ${esc(v.note)}</div>` : ''}
          <div class="btn-row mt-8">
            <button type="button" class="btn btn-ghost btn-sm" data-rollback="${esc(v.version)}">بازگردانی به این نسخه</button>
          </div>
        </div>`).join('') : `<div class="empty-state">${EMPTY_MSG}</div>`}`;
    md.el.querySelectorAll('[data-rollback]').forEach((b) => {
      b.addEventListener('click', async () => {
        const version = Number(b.getAttribute('data-rollback'));
        const ok = await confirmModal({
          title: 'بازگردانی تنظیم',
          message: 'مقدار تنظیم به نسخه شماره ' + faNum(version) + ' بازگردانده می‌شود. ادامه می‌دهید؟',
          confirmText: 'بازگردانی'
        });
        if (!ok) return;
        try {
          await api('POST', '/settings/' + encodeURIComponent(key) + '/rollback', { version });
          toast('بازگردانی انجام شد');
          md.close();
          if (container) guarded(container, () => renderSettings(container));
        } catch (err) {
          if (!err.handled) toast(err.message || 'بازگردانی ناموفق بود', 'error');
        }
      });
    });
  }

  /* ================= صفحه: تنظیمات صفحه فرود ================= */

  async function renderLanding(container) {
    const d = await api('GET', '/settings');
    const S = d.settings || {};
    const get = (k) => (S[k] ? S[k].value : '');
    const domains = get('approvedDomains');
    container.innerHTML = `
      <div class="card">
        <div class="card-title">لینک‌ها و دامنه‌های صفحه فرود</div>
        <div class="field">
          <label for="ld-website">آدرس وب‌سایت (websiteUrl)</label>
          <input class="input mono" id="ld-website" dir="ltr" value="${esc(get('websiteUrl'))}">
          <div class="hint">آدرس سایتی که داخل WebView کلاینت‌ها باز می‌شود.</div>
        </div>
        <div class="field">
          <label for="ld-landing">آدرس صفحه فرود (landingUrl)</label>
          <input class="input mono" id="ld-landing" dir="ltr" value="${esc(get('landingUrl'))}">
        </div>
        <div class="field">
          <label for="ld-download">آدرس صفحه دانلود (downloadPageUrl)</label>
          <input class="input mono" id="ld-download" dir="ltr" value="${esc(get('downloadPageUrl'))}">
        </div>
        <div class="field">
          <label for="ld-domains">دامنه‌های تاییدشده (approvedDomains) — آرایه JSON</label>
          <textarea class="input json-editor" id="ld-domains" rows="5" dir="ltr" spellcheck="false">${esc(JSON.stringify(Array.isArray(domains) ? domains : [], null, 2))}</textarea>
          <div class="hint">نمونه: ["miliconfigpro-6pp.pages.dev"] — فقط دامنه‌های این فهرست از DNS امن (DoH) عبور می‌کنند؛ سایر دامنه‌ها مسیر عادی را می‌روند.</div>
        </div>
        <div class="btn-row mt-12">
          <button type="button" class="btn btn-primary" id="ld-save">ذخیره تغییرات</button>
        </div>
        <div class="hint mt-8">کلاینت‌ها این مقادیر را از مسیر <span class="mono">/api/v1/config</span> دریافت می‌کنند.</div>
      </div>`;
    container.querySelector('#ld-domains').addEventListener('input', (e) => {
      try {
        const v = JSON.parse(e.target.value);
        e.target.classList.toggle('invalid', !Array.isArray(v));
      } catch (err) {
        e.target.classList.add('invalid');
      }
    });
    document.getElementById('ld-save').addEventListener('click', async () => {
      const ta = document.getElementById('ld-domains');
      let domainsValue;
      try {
        domainsValue = JSON.parse(ta.value);
        if (!Array.isArray(domainsValue)) throw new Error('not array');
        ta.classList.remove('invalid');
      } catch (err) {
        ta.classList.add('invalid');
        toast('مقدار دامنه‌ها باید آرایه JSON معتبر باشد — مثلاً ["miliconfigpro-6pp.pages.dev"]', 'error');
        return;
      }
      const note = await noteModal('ذخیره تنظیمات صفحه فرود');
      if (note === null) return;
      try {
        await Promise.all([
          api('PUT', '/settings/websiteUrl', { value: document.getElementById('ld-website').value.trim(), note }),
          api('PUT', '/settings/landingUrl', { value: document.getElementById('ld-landing').value.trim(), note }),
          api('PUT', '/settings/downloadPageUrl', { value: document.getElementById('ld-download').value.trim(), note }),
          api('PUT', '/settings/approvedDomains', { value: domainsValue, note })
        ]);
        toast('تنظیمات صفحه فرود ذخیره شد');
        guarded(container, () => renderLanding(container));
      } catch (err) {
        if (!err.handled) toast(err.message || 'ذخیره ناموفق بود', 'error');
      }
    });
  }

  /* ================= صفحه: یکپارچگی GitFlic ================= */

  async function renderGitflic(container) {
    const d = await api('GET', '/settings');
    const S = d.settings || {};
    const cur = S.gitflicProject ? S.gitflicProject.value : '';
    const ghRepo = S.githubRepo ? S.githubRepo.value : '';
    const linkPath = String(cur || '').split('/').map((p) => encodeURIComponent(p)).join('/');
    container.innerHTML = `
      <div class="card">
        <div class="card-title">پروژه GitFlic</div>
        <div class="field">
          <label for="gf-project">مسیر پروژه (owner/alias)</label>
          <input class="input mono" id="gf-project" dir="ltr" value="${esc(cur)}" placeholder="owner/alias">
          <div class="hint">Worker با استفاده از توکن سروری، نسخه‌ها و فایل‌های انتشار را از این پروژه GitFlic همگام می‌کند؛ توکن هرگز به کلاینت‌ها داده نمی‌شود.</div>
        </div>
        <div class="btn-row mt-12">
          <button type="button" class="btn btn-primary" id="gf-save">ذخیره</button>
          <button type="button" class="btn btn-ghost" id="gf-sync">همگام‌سازی نسخه‌ها</button>
          ${cur ? `<a class="btn btn-ghost" href="https://gitflic.ru/project/${esc(linkPath)}" target="_blank" rel="noopener noreferrer">مشاهده در GitFlic</a>` : ''}
        </div>
        <div id="gf-result" class="mt-12">${gitflicResultHTML()}</div>
      </div>

      <div class="card mt-12">
        <div class="card-title">گیت‌هاب — همگام‌سازی انتشار و استقرار پنل ادمین</div>
        <div class="field">
          <label for="gh-repo">مخزن گیت‌هاب (owner/repo)</label>
          <input class="input mono" id="gh-repo" dir="ltr" value="${esc(ghRepo)}" placeholder="username/miliconfig">
          <div class="hint">توکن گیت‌هاب فقط به‌صورت Secret سمت Worker (GITHUB_TOKEN) نگه‌داری می‌شود و در پایگاه‌داده یا پاسخ‌ها هرگز نمی‌آید. برای ساخت توکن: GitHub → Settings → Developer settings → Fine-grained tokens؛ دسترسی Contents: Read and write روی همین مخزن.</div>
        </div>
        <div class="btn-row mt-12">
          <button type="button" class="btn btn-primary" id="gh-save">ذخیره مخزن</button>
          <button type="button" class="btn btn-ghost" id="gh-sync">همگام‌سازی نسخه‌ها از گیت‌هاب</button>
          <button type="button" class="btn btn-ghost" id="gh-push">انتشار پنل ادمین در docs/</button>
          ${ghRepo ? `<a class="btn btn-ghost" href="https://github.com/${esc(ghRepo)}" target="_blank" rel="noopener noreferrer">مشاهده در گیت‌هاب</a>` : ''}
        </div>
        <div class="hint mt-8">
          «انتشار پنل ادمین» فایل‌های پنل را در پوشه docs/ مخزن می‌گذارد؛ پس از فعال‌کردن GitHub Pages (شاخه main، پوشه /docs)،
          پنل روی <span class="mono" dir="ltr">https://USERNAME.github.io/REPO/</span> بالا می‌آید. سپس همین آدرس را در
          «تنظیمات برنامه → دامنه‌های مجاز پنل ادمین (adminPanelOrigins)» به‌صورت
          <span class="mono" dir="ltr">["https://USERNAME.github.io"]</span> ذخیره کنید تا از همان پیج، اعلان‌ها، نصب‌ها،
          تغییر رمز و همه‌چیز کنترل شود (ورود با همان نام کاربری/رمز ادمین).
        </div>
        <div id="gh-result" class="mt-12">${githubResultHTML()}</div>
      </div>`;
    document.getElementById('gf-save').addEventListener('click', async () => {
      const value = document.getElementById('gf-project').value.trim();
      if (!/^[^/]+\/[^/]+$/.test(value)) {
        toast('قالب صحیح: owner/alias — مثلاً mehdisedighinasab/miliconfig', 'error');
        return;
      }
      const note = await noteModal('ذخیره پروژه GitFlic');
      if (note === null) return;
      try {
        await api('PUT', '/settings/gitflicProject', { value, note });
        toast('پروژه GitFlic ذخیره شد');
        guarded(container, () => renderGitflic(container));
      } catch (err) {
        if (!err.handled) toast(err.message || 'ذخیره ناموفق بود', 'error');
      }
    });
    document.getElementById('gf-sync').addEventListener('click', async (e) => {
      const btn = e.currentTarget;
      btn.disabled = true;
      btn.textContent = 'در حال همگام‌سازی…';
      try {
        const r = await api('POST', '/gitflic/sync');
        gitflicLastResult = { synced: r && r.synced, channels: (r && r.channels) || {} };
        document.getElementById('gf-result').innerHTML = gitflicResultHTML();
        toast('همگام‌سازی انجام شد — ' + faNum(r && r.synced) + ' نسخه همگام شد');
      } catch (err) {
        if (!err.handled) toast(err.message || 'همگام‌سازی ناموفق بود', 'error');
      }
      btn.disabled = false;
      btn.textContent = 'همگام‌سازی نسخه‌ها';
    });

    document.getElementById('gh-save').addEventListener('click', async () => {
      const value = document.getElementById('gh-repo').value.trim();
      if (!/^[\w.-]+\/[\w.-]+$/.test(value)) {
        toast('قالب صحیح: username/repo — مثلاً mehdisedighinasab/miliconfig', 'error');
        return;
      }
      const note = await noteModal('ذخیره مخزن گیت‌هاب');
      if (note === null) return;
      try {
        await api('PUT', '/settings/githubRepo', { value, note });
        toast('مخزن گیت‌هاب ذخیره شد');
        guarded(container, () => renderGitflic(container));
      } catch (err) {
        if (!err.handled) toast(err.message || 'ذخیره ناموفق بود', 'error');
      }
    });

    document.getElementById('gh-sync').addEventListener('click', async (e) => {
      const btn = e.currentTarget;
      btn.disabled = true;
      btn.textContent = 'در حال همگام‌سازی…';
      try {
        const r = await api('POST', '/github/sync');
        githubLastResult = { kind: 'sync', synced: r && r.synced, channels: (r && r.channels) || {}, repo: r && r.detail };
        document.getElementById('gh-result').innerHTML = githubResultHTML();
        toast('همگام‌سازی گیت‌هاب انجام شد — ' + faNum(r && r.synced) + ' نسخه همگام شد');
      } catch (err) {
        if (!err.handled) toast(err.message || 'همگام‌سازی ناموفق بود', 'error');
      }
      btn.disabled = false;
      btn.textContent = 'همگام‌سازی نسخه‌ها از گیت‌هاب';
    });

    document.getElementById('gh-push').addEventListener('click', async (e) => {
      const btn = e.currentTarget;
      btn.disabled = true;
      btn.textContent = 'در حال انتشار…';
      try {
        const r = await api('POST', '/github/push-site');
        githubLastResult = { kind: 'push', files: (r && r.pushed) || [], repo: r && r.repo, branch: r && r.branch, pagesHint: r && r.pagesHint };
        document.getElementById('gh-result').innerHTML = githubResultHTML();
        toast('پنل ادمین در شاخه docs/ مخزن منتشر شد');
      } catch (err) {
        if (!err.handled) toast(err.message || 'انتشار ناموفق بود — توکن با دسترسی Contents: Read and write لازم است', 'error');
      }
      btn.disabled = false;
      btn.textContent = 'انتشار پنل ادمین در docs/';
    });
  }

  function githubResultHTML() {
    if (!githubLastResult) {
      return '<div class="hint">هنوز عملیاتی روی گیت‌هاب در این نشست انجام نشده است. توکن باید به‌صورت Secret با نام GITHUB_TOKEN روی Worker ست شده باشد.</div>';
    }
    const r = githubLastResult;
    if (r.kind === 'sync') {
      const chs = r.channels || {};
      const chip = (label, v) => `<span class="chip">${label}: <b class="mono">${esc(v === undefined || v === null ? '—' : v)}</b></span>`;
      return `
        <div class="card-title">آخرین نتیجه همگام‌سازی گیت‌هاب (${esc(r.repo || '')})</div>
        <div class="chip-row">
          <span class="chip">تعداد همگام‌شده: <b>${faNum(r.synced)}</b></span>
          ${chip('اندروید', chs.android)}
          ${chip('نصب‌کننده', chs.installer)}
          ${chip('پرتابل', chs.portable)}
        </div>`;
    }
    return `
      <div class="card-title">آخرین انتشار پنل ادمین (${esc(r.repo || '')} — شاخه ${esc(r.branch || 'main')})</div>
      <div class="chip-row">
        ${((r.files) || []).map((f) => `<span class="chip mono" dir="ltr">${esc(f)}</span>`).join('')}
      </div>
      ${r.pagesHint ? `<div class="hint mt-8">پس از فعال‌سازی GitHub Pages (main /docs)، پنل اینجا در دسترس است: <a href="${esc(r.pagesHint)}" target="_blank" rel="noopener noreferrer" class="mono" dir="ltr">${esc(r.pagesHint)}</a> — و آدرس آن را در adminPanelOrigins ذخیره کنید.</div>` : ''}`;
  }

  function gitflicResultHTML() {
    if (!gitflicLastResult) {
      return '<div class="hint">هنوز همگام‌سازی‌ای در این نشست انجام نشده است. پس از همگام‌سازی، نسخه هر کانال اینجا نمایش داده می‌شود.</div>';
    }
    const chs = gitflicLastResult.channels || {};
    const chip = (label, v) => `<span class="chip">${label}: <b class="mono">${esc(v === undefined || v === null ? '—' : v)}</b></span>`;
    return `
      <div class="card-title">آخرین نتیجه همگام‌سازی</div>
      <div class="chip-row">
        <span class="chip">تعداد همگام‌شده: <b>${faNum(gitflicLastResult.synced)}</b></span>
        ${chip('اندروید', chs.android)}
        ${chip('نصب‌کننده', chs.installer)}
        ${chip('پرتابل', chs.portable)}
      </div>`;
  }

  /* ================= صفحه: تغییر رمز عبور ================= */

  async function renderPassword(container) {
    container.innerHTML = `
      <div class="card" style="max-width:480px">
        <div class="card-title">تغییر رمز عبور مدیر</div>
        <div class="field">
          <label for="pw-cur">رمز فعلی</label>
          <input class="input" type="password" id="pw-cur" autocomplete="current-password">
        </div>
        <div class="field">
          <label for="pw-new">رمز جدید (حداقل ۸ نویسه)</label>
          <input class="input" type="password" id="pw-new" autocomplete="new-password">
        </div>
        <div class="field">
          <label for="pw-new2">تکرار رمز جدید</label>
          <input class="input" type="password" id="pw-new2" autocomplete="new-password">
        </div>
        <div class="btn-row mt-12">
          <button type="button" class="btn btn-primary" id="pw-save">تغییر رمز</button>
        </div>
        <div class="hint mt-8">پس از تغییر، همهٔ نشست‌های دیگر بی‌اعتبار می‌شوند و همین نشست معلق می‌ماند. عملیات در گزارش حسابرسی ثبت می‌شود.</div>
      </div>`;
    document.getElementById('pw-save').addEventListener('click', async (e) => {
      const cur = document.getElementById('pw-cur').value;
      const n1 = document.getElementById('pw-new').value;
      const n2 = document.getElementById('pw-new2').value;
      if (!cur || !n1) { toast('رمز فعلی و رمز جدید را وارد کنید', 'error'); return; }
      if (n1.length < 8) { toast('رمز جدید باید حداقل ۸ نویسه باشد', 'error'); return; }
      if (n1 !== n2) { toast('تکرار رمز جدید مطابقت ندارد', 'error'); return; }
      const btn = e.currentTarget;
      btn.disabled = true;
      btn.textContent = 'در حال تغییر…';
      try {
        await api('POST', '/auth/password', { currentPassword: cur, newPassword: n1 });
        document.getElementById('pw-cur').value = '';
        document.getElementById('pw-new').value = '';
        document.getElementById('pw-new2').value = '';
        toast('رمز عبور با موفقیت تغییر کرد');
      } catch (err) {
        if (!err.handled) toast(err.message || 'تغییر رمز ناموفق بود', 'error');
      }
      btn.disabled = false;
      btn.textContent = 'تغییر رمز';
    });
  }

  /* ================= صفحه: گزارش‌های حسابرسی ================= */

  async function renderAudit(container) {
    const params = new URLSearchParams();
    params.set('page', String(auditState.page));
    if (auditState.action) params.set('action', auditState.action);
    const d = await api('GET', '/audit-logs?' + params.toString());
    const items = d.items || [];
    const info = { page: d.page || auditState.page, pageSize: items.length || 10, total: d.total || 0 };
    container.innerHTML = `
      <div class="filters">
        <div class="field">
          <label for="au-action">فیلتر عملیات (مثلاً settings.update یا releases.publish)</label>
          <input class="input mono" id="au-action" dir="ltr" value="${esc(auditState.action)}">
        </div>
        <div class="field narrow">
          <label>&nbsp;</label>
          <button type="button" class="btn btn-primary" id="au-apply">اعمال فیلتر</button>
        </div>
      </div>
      <div class="table-wrap">
        <table class="tbl">
          <thead><tr><th>زمان</th><th>مدیر</th><th>عملیات</th><th>هدف</th><th>جزئیات</th></tr></thead>
          <tbody>${items.length ? items.map((a) => `
            <tr>
              <td>${faDateTime(a.createdAt)}</td>
              <td class="mono" title="${esc(a.adminId)}">${esc(shortId(a.adminId))}</td>
              <td class="mono">${esc(a.action)}</td>
              <td class="mono">${esc(shortText(a.target, 40))}</td>
              <td title="${esc(a.details || '')}">${esc(shortText(a.details, 80))}</td>
            </tr>`).join('') : `<tr>${CELL_EMPTY}</tr>`}</tbody>
        </table>
      </div>
      ${paginationHTML(info)}`;
    document.getElementById('au-apply').addEventListener('click', () => {
      auditState.action = document.getElementById('au-action').value.trim();
      auditState.page = 1;
      guarded(container, () => renderAudit(container));
    });
    document.getElementById('au-action').addEventListener('keydown', (e) => {
      if (e.key === 'Enter') document.getElementById('au-apply').click();
    });
    bindPagination(container, info, (p) => { auditState.page = p; guarded(container, () => renderAudit(container)); });
  }

  /* ================= صفحه: سلامت سیستم ================= */

  function healthDot(v) {
    if (v === 'ok') return '<span class="dot ok"></span>';
    if (v === 'unbound' || v === 'missing') return '<span class="dot warn"></span>';
    return '<span class="dot bad"></span>';
  }

  async function renderHealth(container) {
    const d = await api('GET', '/system/health');
    const db = d.db || '';
    const kv = d.kv || '';
    const gt = d.gitflicToken || '';
    const ght = d.githubToken || '';
    const label = (v) => HEALTH_LABELS[v] || v || '—';
    container.innerHTML = `
      <div class="page-head">
        <div class="actions">
          <button type="button" class="btn btn-primary" id="h-refresh">بروزرسانی</button>
        </div>
      </div>
      <div class="grid grid-3">
        <div class="stat-card">
          <div class="stat-value">${healthDot(db)}${esc(label(db))}</div>
          <div class="stat-label">پایگاه داده (D1)</div>
        </div>
        <div class="stat-card">
          <div class="stat-value">${healthDot(kv)}${esc(label(kv))}</div>
          <div class="stat-label">فضای KV (محدودسازی نرخ)</div>
        </div>
        <div class="stat-card">
          <div class="stat-value">${healthDot(gt)}${esc(label(gt))}</div>
          <div class="stat-label">توکن GitFlic (سروری)</div>
        </div>
        <div class="stat-card">
          <div class="stat-value">${healthDot(ght)}${esc(label(ght))}</div>
          <div class="stat-label">توکن گیت‌هاب (سروری)</div>
        </div>
      </div>
      <div class="card">
        <div class="card-title">زمان سرور</div>
        <div>${faDateTime(d.time)}</div>
        <div class="hint mt-8">«متصل نیست» برای KV یعنی متغیر RATE_LIMIT تنظیم نشده و محدودسازی نرخ به‌صورت درون‌حافظه‌ای انجام می‌شود؛ «تنظیم نشده/نامعتبر» برای توکن یعنی همگام‌سازی GitFlic کار نخواهد کرد.</div>
      </div>`;
    document.getElementById('h-refresh').addEventListener('click', () => guarded(container, () => renderHealth(container)));
  }

  /* ================= راه‌اندازی ================= */

  async function boot() {
    try {
      const me = await api('GET', '/auth/me');
      state.user = (me && me.username) || 'admin';
      renderShell();
    } catch (err) {
      // ۴۰۱ در api() صفحه ورود را نشان داده؛ سایر خطاها هم به صفحه ورود می‌روند
      if (!err || err.status !== 401) showLogin('اتصال به سرور برقرار نشد — دوباره وارد شوید');
    }
  }

  boot();
})();
