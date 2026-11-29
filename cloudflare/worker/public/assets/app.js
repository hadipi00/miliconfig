/* ============================================================
   MiliConfig Pro — صفحه فرود | منطق سمت مرورگر (وانیلا)
   تشخیص پلتفرم، دریافت نسخه‌ها از API، تب دستی، منوی موبایل
   ============================================================ */
(() => {
  'use strict';

  /* ---------- ابزارها ---------- */

  // همه رشته‌های دریافتی از API پیش از درج در HTML escape می‌شوند
  const ESC_MAP = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };
  const esc = (v) => String(v === null || v === undefined ? '' : v).replace(/[&<>"']/g, (c) => ESC_MAP[c]);

  const numFmt = new Intl.NumberFormat('fa-IR', { maximumFractionDigits: 1 });

  const apiBase = () => String(window.MILICONFIG_API_BASE || '').replace(/\/+$/, '');

  // مخزن رسمی گیت‌هاب — منبع مستقل برای دکمه‌های دانلود؛ اگر API سرور در
  // دسترس نبود، نسخه‌ها مستقیم از GitHub Releases خوانده می‌شوند.
  const GH_RELEASES_URL = 'https://api.github.com/repos/hadipi00/miliconfig/releases?per_page=20';

  function ghVersionFromTag(tag) {
    const v = String(tag || '').replace(/^v/i, '').trim();
    return /^\d+\.\d+\.\d+/.test(v) ? v : '';
  }

  function ghAssetMatches(key, name) {
    const n = String(name || '').toLowerCase();
    if (key === 'android') return n.endsWith('.apk');
    if (key === 'installer') return n.endsWith('.exe') && n.indexOf('portable') < 0;
    if (key === 'portable') return n.endsWith('.zip') && n.indexOf('portable') >= 0;
    return false;
  }

  // جدیدترین نسخهٔ هر کانال را از لیست Releases (نوسینی جدید به قدیم) برمی‌دارد
  async function ghLatest(key) {
    const res = await fetch(GH_RELEASES_URL, { headers: { Accept: 'application/vnd.github+json' } });
    if (!res.ok) return null;
    const rels = await res.json();
    if (!Array.isArray(rels)) return null;
    for (const rel of rels) {
      const assets = Array.isArray(rel.assets) ? rel.assets : [];
      for (const a of assets) {
        if (!ghAssetMatches(key, a.name)) continue;
        const url = String(a.browser_download_url || '');
        if (!/^https:\/\//i.test(url)) continue;
        let version = ghVersionFromTag(rel.tag_name);
        if (!version) {
          const m = String(a.name || '').match(/(\d+\.\d+\.\d+)/);
          version = m ? m[1] : '';
        }
        if (!version) continue;
        return { version, fileSize: Number(a.size) || 0, downloadUrl: url };
      }
    }
    return null;
  }

  /* ---------- کانال‌های دانلود ---------- */

  const CHANNELS = {
    android: { platform: 'android', distributionType: 'apk' },
    installer: { platform: 'windows', distributionType: 'installer' },
    portable: { platform: 'windows', distributionType: 'portable' }
  };

  function cardFor(key) {
    return document.getElementById('card-' + key);
  }

  /* ---------- پر کردن کارت‌ها ---------- */

  function fillCard(card, rel) {
    const version = String(rel.version || '');
    const set = (field, value) => {
      const el = card.querySelector('[data-field="' + field + '"]');
      if (el) el.innerHTML = esc(value);
    };
    set('version', version || '—');
    const bytes = Number(rel.fileSize);
    set('size', isFinite(bytes) && bytes > 0 ? numFmt.format(bytes / 1048576) + ' مگابایت' : '—');

    const url = String(rel.downloadUrl || '');
    const btn = card.querySelector('[data-field="btn"]');
    if (btn && /^https?:\/\//i.test(url)) {
      btn.setAttribute('href', url);
      btn.setAttribute('target', '_blank');
      btn.setAttribute('rel', 'noopener');
      btn.classList.remove('disabled');
      btn.removeAttribute('aria-disabled');
      btn.textContent = 'دانلود';
    } else if (btn) {
      btn.removeAttribute('href');
      btn.classList.add('disabled');
      btn.setAttribute('aria-disabled', 'true');
      btn.textContent = 'در دسترس نیست';
    }
  }

  function setUnavailable(card, showRetry) {
    const set = (field, value) => {
      const el = card.querySelector('[data-field="' + field + '"]');
      if (el) el.innerHTML = esc(value);
    };
    set('version', '—');
    set('size', '—');
    const btn = card.querySelector('[data-field="btn"]');
    if (btn) {
      btn.removeAttribute('href');
      btn.classList.add('disabled');
      btn.setAttribute('aria-disabled', 'true');
      btn.textContent = 'در دسترس نیست';
    }
    // دکمه «تلاش دوباره» فقط برای خطای شبکه (نه ۴۰۴)
    const old = card.querySelector('.dl-retry');
    if (old) old.remove();
    if (showRetry) {
      const key = card.getAttribute('data-channel');
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'btn btn-ghost btn-sm dl-retry';
      b.textContent = 'تلاش دوباره';
      b.addEventListener('click', () => {
        b.disabled = true;
        b.textContent = 'در حال تلاش…';
        loadChannel(key);
      });
      card.appendChild(b);
    }
  }

  function setLoading(card) {
    const set = (field, value) => {
      const el = card.querySelector('[data-field="' + field + '"]');
      if (el) el.innerHTML = esc(value);
    };
    set('version', '…');
    set('size', '…');
  }

  async function loadChannel(key) {
    const card = cardFor(key);
    if (!card) return;
    const ch = CHANNELS[key];
    if (!ch) return;
    setLoading(card);
    // منبع اصلی: مخزن رسمی گیت‌هاب (Releases) — مستقل از سرور
    try {
      const rel = await ghLatest(key);
      if (rel) {
        fillCard(card, rel);
        return;
      }
    } catch (e) {
      // گیت‌هاب در دسترس نیست — به API سرور برمی‌گردیم
    }
    const url = apiBase() + '/api/v1/releases/latest?platform=' +
      encodeURIComponent(ch.platform) + '&distributionType=' + encodeURIComponent(ch.distributionType);
    try {
      const res = await fetch(url, { headers: { Accept: 'application/json' } });
      if (res.ok) {
        const rel = await res.json();
        if (rel && rel.version) {
          fillCard(card, rel);
          return;
        }
      }
    } catch (e) {
      // در ادامه پیام «در دسترس نیست» نمایش داده می‌شود
    }
    setUnavailable(card, true);
  }

  function loadReleases() {
    Object.keys(CHANNELS).forEach(loadChannel);
  }

  /* ---------- تشخیص پلتفرم و پیشنهاد نسخه ---------- */

  function applyPlatformDetection() {
    const ua = navigator.userAgent || '';
    const note = document.getElementById('detectNote');
    let picks = [];
    let msg = '';
    if (/Android/i.test(ua)) {
      picks = ['android'];
      msg = 'بر اساس دستگاه شما (اندروید)، نسخه APK پیشنهاد شده است.';
    } else if (/Windows/i.test(ua)) {
      picks = ['installer', 'portable'];
      msg = 'بر اساس دستگاه شما (ویندوز)، نسخه‌های نصب‌کننده و پرتابل پیشنهاد شده‌اند.';
    } else {
      msg = 'پلتفرم دستگاه شما به‌صورت خودکار شناسایی نشد — کانال مورد نظر را از تب‌های بالا انتخاب کنید.';
    }
    picks.forEach((k) => {
      const card = cardFor(k);
      if (!card) return;
      card.classList.add('recommended');
      const tag = card.querySelector('.recommended-tag');
      if (tag) tag.hidden = false;
    });
    if (note) {
      note.textContent = msg;
      note.hidden = false;
    }
  }

  /* ---------- تب‌های دستی پلتفرم ---------- */

  function highlightChannel(key) {
    document.querySelectorAll('.dl-card').forEach((c) => {
      const on = c.getAttribute('data-channel') === key;
      c.classList.toggle('recommended', on);
      const tag = c.querySelector('.recommended-tag');
      if (tag) tag.hidden = !on;
    });
    document.querySelectorAll('#dlTabs button').forEach((b) => {
      b.classList.toggle('active', b.getAttribute('data-tab') === key);
      b.setAttribute('aria-selected', b.getAttribute('data-tab') === key ? 'true' : 'false');
    });
  }

  function setupTabs() {
    const tabs = document.getElementById('dlTabs');
    if (!tabs) return;
    tabs.querySelectorAll('button[data-tab]').forEach((b) => {
      b.addEventListener('click', () => highlightChannel(b.getAttribute('data-tab')));
    });
  }

  /* ---------- منوی موبایل ---------- */

  function setupNav() {
    const toggle = document.getElementById('navToggle');
    const nav = document.getElementById('siteNav');
    if (!toggle || !nav) return;
    toggle.addEventListener('click', () => {
      const open = nav.classList.toggle('open');
      toggle.classList.toggle('open', open);
      toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
    });
    nav.querySelectorAll('a').forEach((a) => {
      a.addEventListener('click', () => {
        nav.classList.remove('open');
        toggle.classList.remove('open');
        toggle.setAttribute('aria-expanded', 'false');
      });
    });
  }

  /* ---------- اسکرول نرم برای لینک‌های داخلی ---------- */

  function setupSmoothScroll() {
    document.querySelectorAll('a[href^="#"]').forEach((a) => {
      a.addEventListener('click', (e) => {
        const href = a.getAttribute('href');
        if (!href || href === '#') return;
        const target = document.querySelector(href);
        if (!target) return;
        e.preventDefault();
        target.scrollIntoView({ behavior: 'smooth', block: 'start' });
        try { history.pushState(null, '', href); } catch (e2) { /* بدون تغییر آدرس هم مشکلی نیست */ }
      });
    });
  }

  /* ---------- باز و بسته شدن نرم سوالات و راهنما ---------- */

  function setupCollapsibles() {
    document.querySelectorAll('details.faq-item, details.guide-item').forEach((d) => {
      d.addEventListener('toggle', () => {
        if (!d.open) return;
        d.classList.add('is-animating');
        setTimeout(() => d.classList.remove('is-animating'), 300);
      });
    });
  }

  /* ---------- شروع ---------- */

  setupNav();
  setupSmoothScroll();
  setupTabs();
  setupCollapsibles();
  applyPlatformDetection();
  loadReleases();
})();
