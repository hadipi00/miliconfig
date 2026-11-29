# MiliConfig

Cross-platform application ecosystem: native WebView shells (Android / Windows Installer / Windows Portable) that open **https://miliconfigpro-6pp.pages.dev/** inside the app, backed by a **Cloudflare Worker + D1** administration platform, with **GitHub** (hadipi00/miliconfig) as the source-repository and release-distribution platform.

> نسخه فارسی خلاصه: میلی‌کانفیگ یک اکوسیستم چندپلتفرمی است؛ اپلیکیشن‌ها پوسته‌ی WebView بومی برای سایت miliconfigpro هستند، بک‌اند روی Cloudflare Worker + D1 اجرا می‌شود، آمار/اعلان/تنظیمات از پنل مدیریت کنترل می‌شود و انتشار نسخه‌ها از طریق گیت‌هاب (hadipi00/miliconfig) انجام می‌شود.

## Repository layout

```
MiliConfig/
├── android/                  Android app (Java, WebView shell, DoH proxy, updater)
│   ├── app/src/main/         sources, resources, manifest
│   ├── libs/                 vendored androidx.webkit + core + annotation
│   └── (Gradle project files — opens in Android Studio)
├── windows/                  Windows app (C# .NET 8 WPF + WebView2)
│   ├── MiliConfig.App/       single WPF project (Core/Proxy/Updater/Notifications folders)
│   ├── installer/            NSIS installer script
│   └── portable/             portable packaging notes
├── cloudflare/
│   ├── worker/               Worker (ES modules, no build step) + admin SPA in public/
│   ├── migrations/           D1 SQL migrations
│   └── scripts/              deploy / test helpers
├── landing/                  public landing page + download center (Cloudflare Pages)
├── scripts/                  build & test scripts (runnable on Linux CI)
├── releases/                 release notes per version
└── docs/                     architecture / api / database / deployment / security / testing
```

## Components

| Component | Tech | Where it runs |
|---|---|---|
| Android shell | Java + Android WebView + androidx.webkit ProxyController | APK from GitHub releases |
| Windows shell | C# .NET 8 WPF + WebView2 (single project) | NSIS installer / portable zip from GitHub releases |
| Backend API + admin | Cloudflare Worker (JS ES modules) + D1 + optional KV | `wrangler deploy` |
| Admin dashboard | Vanilla JS SPA served by the Worker at `/admin/` | browser |
| Landing page | Static site on Cloudflare Pages | public |

## Quick start (local development)

```bash
# backend (local D1, no Cloudflare account needed)
cd cloudflare/worker && npm install && npx wrangler dev --local --port 8787
# in another terminal
bash scripts/test_worker.sh          # full API integration test suite

# android debug APK (no Android Studio needed)
bash scripts/build_android.sh

# windows portable + installer (cross-compiled on Linux)
bash scripts/build_windows.sh
```

See `docs/deployment.md` for real Cloudflare deployment and `docs/api.md` for the API contract.

## Status

See `docs/testing.md` for the phase-by-phase test report (only executed results are recorded there).
