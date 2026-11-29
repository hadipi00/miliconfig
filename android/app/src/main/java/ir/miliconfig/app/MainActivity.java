package ir.miliconfig.app;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * MiliConfig — native WebView shell.
 *
 * Startup pipeline (background thread, real splash stages):
 *   1 settings  2 config fetch  3 version check + events + heartbeat
 *   4 register + notifications — then the website loads.
 *
 * Routing (v1.0.12): the loopback CONNECT proxy + the WebView proxy override
 * are applied in MiliApp.onCreate BEFORE any WebView exists, and the first
 * loadUrl waits (bounded) for the override-applied listener — the androidx.webkit
 * contract the previous versions raced. WebView traffic therefore really rides
 * the in-app DoH engine now (no relay, no system DNS on the happy path). When
 * the override cannot apply (very old WebView), the site loads directly and
 * the in-app diagnostics screen reports it honestly.
 */
public class MainActivity extends Activity {

    public static final String TAG = "MiliConfig";

    private static final int REQ_NOTIF_PERMISSION = 100;
    private static final int REQ_FILE_CHOOSER = 101;

    private WebView web;
    private SplashView splash;
    private FrameLayout root;

    private Settings settings;
    private Api api;
    private LocalProxy proxy;     // app-wide proxy (MiliApp owns the lifecycle)
    private DohClient doh;        // app-wide DoH engine (MiliApp owns the lifecycle)
    private DiagRunner diagRunner;
    private int proxyPort = -1;
    private boolean proxyApplied = false;

    // server config (falls back to Constants defaults when unreachable)
    private volatile String cfgWebsiteUrl = Constants.WEBSITE_URL;
    private volatile Set<String> cfgApprovedDomains = defaultDomains();
    private volatile long cfgUpdateCheckIntervalMin = 360;

    private volatile boolean mainError = false;
    private volatile boolean siteOkLogged = false; // website_load_ok once per session
    private volatile boolean fallbackTried = false; // one direct-render attempt per session
    private volatile boolean initDone = false;
    private volatile boolean cfgReachable = false; // API answered at least once this session
    private long lastUpdateCheck = 0;
    private android.webkit.ValueCallback<Uri[]> filePathCallback;

    /** Server-driven config snapshot. */
    private static Set<String> defaultDomains() {
        Set<String> s = new HashSet<>();
        Collections.addAll(s, Constants.DEFAULT_APPROVED_DOMAINS);
        s.add(Constants.websiteHost());
        return s;
    }

    /** Accessors used by Notify/Updater helpers. */
    public Api api() {
        return api;
    }

    public Settings settings() {
        return settings;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        settings = new Settings(this);
        api = new Api(this, settings);
        // routing singletons were set up in MiliApp.onCreate — BEFORE this
        // WebView was created, so the WebView actually routes through DoH
        proxy = MiliApp.appProxy();
        doh = MiliApp.appDoh();
        proxyPort = MiliApp.proxyPort();
        proxyApplied = MiliApp.isProxyOverrideApplied();

        buildUi();
        requestNotificationPermissionIfNeeded();
        Notify.ensureChannels(this);

        new Thread(this::initPipeline, "MiliInit").start();
    }

    // ---- UI ----

    private void buildUi() {
        web = buildWebView();
        diagRunner = new DiagRunner(this, web, doh, proxy, settings.apiBase());
        splash = new SplashView(this);
        splash.setStage(1, getString(R.string.stage_init));
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(splash, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    /** Recreate the WebView AFTER a late proxy-override apply (the override
     *  only takes hold for WebViews created once it is applied). */
    private void swapWebView() {
        try {
            if (root == null || web == null) return;
            root.removeView(web);
            web.destroy();
            web = buildWebView();
            diagRunner = new DiagRunner(this, web, doh, proxy, settings.apiBase());
            root.addView(web, 0, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            PLog.i(TAG, "WebView recreated after proxy override applied");
        } catch (Throwable t) {
            PLog.w(TAG, "webview swap failed");
        }
    }

    private WebView buildWebView() {
        WebView w = new WebView(this);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true); // target=_blank handled by onCreateWindow
        s.setAllowFileAccess(false); // assets via file:///android_asset only
        s.setAllowContentAccess(false);
        // safe browsing on (default on for targetSdk 34, set explicitly for clarity)
        try {
            @SuppressWarnings("deprecation")
            boolean safeBrowsingSupported = WebViewFeature.isFeatureSupported(
                    WebViewFeature.START_SAFE_BROWSING);
            if (safeBrowsingSupported) androidx.webkit.WebViewCompat.startSafeBrowsing(this, null);
        } catch (Throwable ignore) {
        }
        CookieManager.getInstance().setAcceptCookie(true); // sessions persist

        w.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (!request.isForMainFrame()) return false; // subresources ride the proxy
                Uri u = request.getUrl();
                String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                String host = u.getHost() == null ? "" : u.getHost();
                if (WebLinks.isHttpLike(scheme)) {
                    if (WebLinks.isApproved(host, cfgApprovedDomains)) return false; // inside
                    // foreign http(s) → the user's browser, never inside the shell
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, u)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (Exception ignore) {
                    }
                    return true;
                }
                // non-http schemes (intent:/tel:/mailto:/…): ignore safely — no OS hop
                if (scheme.equals("about") || scheme.equals("javascript")
                        || scheme.equals("data") || scheme.equals("blob")
                        || scheme.equals("file")) {
                    return false;
                }
                return true; // consumed and dropped
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (!request.isForMainFrame()) return;
                String url = request.getUrl() == null ? "" : request.getUrl().toString();
                if (url.startsWith("file:")) return; // our offline page itself
                mainError = true;
                String desc = error == null ? "" : String.valueOf(error.getDescription());
                diagRunner.recordWebViewError("کد " + (error == null ? 0 : error.getErrorCode())
                        + (desc.isEmpty() ? "" : " — " + desc));
                enqueueLoadEvent("website_load_fail", url,
                        String.valueOf(error == null ? 0 : error.getErrorCode()));
                // v1.0.13: try the app-level direct render before the offline page
                tryDirectRender(url);
            }

            @Override
            public void onReceivedSslError(WebView view,
                                           android.webkit.SslErrorHandler handler,
                                           android.net.http.SslError error) {
                // NEVER proceed on a broken TLS chain — cancel unconditionally.
                handler.cancel();
                mainError = true;
                diagRunner.recordWebViewError("گواهی SSL نامعتبر (رد شد)");
                enqueueLoadEvent("website_load_fail",
                        error == null ? "" : error.getUrl(), "ssl");
                showOffline();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && url.startsWith("http") && !mainError
                        && WebLinks.isApproved(WebLinks.hostOf(url), cfgApprovedDomains)) {
                    diagRunner.recordWebViewOk();
                    if (!siteOkLogged) {
                        siteOkLogged = true;
                        enqueueLoadEvent("website_load_ok", url, "");
                    }
                }
                // site (or offline page) painted → fade the splash out
                if (splash != null && splash.isShowing()) {
                    splash.finishProgress();
                    splash.animateOut(() -> {
                    });
                }
            }
        });

        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                // nudge the splash bar with REAL load progress (capped < 100)
                if (splash != null && splash.isShowing()) splash.nudgeFromLoad(newProgress);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                                          boolean isUserGesture,
                                          android.os.Message resultMsg) {
                // new-window / target=_blank navigations → the user's browser
                String url = null;
                try {
                    WebView.HitTestResult hit = view.getHitTestResult();
                    if (hit != null && hit.getExtra() != null) url = hit.getExtra();
                    if (url == null || url.isEmpty()) url = view.getUrl();
                } catch (Throwable ignore) {
                }
                if (url == null || !url.startsWith("http")) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return true; // consumed — no in-app window
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public boolean onShowFileChooser(WebView view,
                                             android.webkit.ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                filePathCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    if (params.getAcceptTypes() != null && params.getAcceptTypes().length > 0
                            && params.getAcceptTypes()[0] != null
                            && !params.getAcceptTypes()[0].trim().isEmpty()) {
                        i.setType(params.getAcceptTypes()[0]);
                    }
                    startActivityForResult(
                            Intent.createChooser(i, getString(R.string.app_name)),
                            REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });

        w.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            enqueueDownload(url, guessFileName(url, contentDisposition, mimeType));
        });
        w.addJavascriptInterface(new Bridge(), "MiliBridge");
        return w;
    }

    /** JS bridge for the bundled offline/error diagnostics pages (v1.0.12). */
    private class Bridge {
        @android.webkit.JavascriptInterface
        public void retry() {
            runOnUiThread(() -> {
                mainError = false;
                fallbackTried = false; // a fresh attempt may use the direct render again
                splash.setStage(4, getString(R.string.stage_loading));
                web.loadUrl(cfgWebsiteUrl); // re-request the SITE (not the error page)
            });
        }

        /** App version for the diagnostics pages. */
        @android.webkit.JavascriptInterface
        public String version() {
            return Constants.VERSION_NAME;
        }

        /** Full probe suite (auto-run + بررسی مجدد) — pushes results async. */
        @android.webkit.JavascriptInterface
        public void runDiag() {
            diagRunner.runFull();
        }

        /** DNS-focused probes (آزمایش DNS). */
        @android.webkit.JavascriptInterface
        public void runDnsTest() {
            diagRunner.runDns();
        }

        /** Server-focused probes incl. one fresh API request (آزمایش اتصال به سرور). */
        @android.webkit.JavascriptInterface
        public void runServerTest() {
            diagRunner.runServer();
        }

        /** Copy the sanitized diagnostic report; returns "ok"/"error" to JS. */
        @android.webkit.JavascriptInterface
        public String copyReport() {
            return diagRunner.copyReport();
        }

        /** Short legacy line for error.html (DoH race outcome). */
        @android.webkit.JavascriptInterface
        public String diag() {
            String st = DohClient.raceStatus();
            return st.isEmpty() ? "" : "DoH: " + st;
        }
    }

    private static String guessFileName(String url, String contentDisposition, String mime) {
        if (contentDisposition != null) {
            int i = contentDisposition.indexOf("filename=");
            if (i >= 0) {
                String f = contentDisposition.substring(i + 9).replace("\"", "").split(";")[0].trim();
                if (!f.isEmpty()) return f;
            }
        }
        if (url != null) {
            int q = url.indexOf('?');
            String u = q >= 0 ? url.substring(0, q) : url;
            int i = u.lastIndexOf('/');
            if (i >= 0 && i < u.length() - 1) return u.substring(i + 1);
        }
        return "download";
    }

    /** Site downloads → DownloadManager under Downloads/MiliConfig/. */
    private void enqueueDownload(String url, String fileName) {
        try {
            DownloadManager dm = getSystemService(DownloadManager.class);
            DownloadManager.Request r = new DownloadManager.Request(Uri.parse(url));
            r.setTitle(fileName);
            r.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            r.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    "MiliConfig/" + fileName);
            dm.enqueue(r);
            Toast.makeText(this, getString(R.string.site_download_toast),
                    Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            PLog.w(TAG, "download enqueue failed");
        }
    }

    // ---- startup pipeline (background thread; stage callbacks on UI thread) ----

    private void stage(int n, int resId) {
        runOnUiThread(() -> splash.setStage(n, getString(resId)));
    }

    private void initPipeline() {
        // (1) settings load — identity ids materialize on first access
        stage(1, R.string.stage_init);
        long[] firstAt = new long[1];
        boolean firstLaunch = settings.firstLaunchAtIfFirst(firstAt);

        // (2) fetch server config (website URL, approved domains, update cadence);
        //     the API itself rides the in-app DoH chain (v1.0.12: NO relay —
        //     independent of the backend, per the owner architecture spec)
        stage(2, R.string.stage_connection);
        if (doh == null) { // paranoid: MiliApp.onCreate guarantees this is set
            doh = MiliApp.appDoh();
        }
        Api.setDoh(doh);
        long cfgT0 = System.currentTimeMillis();
        loadConfig();
        diagRunner.recordApiAttempt(cfgReachable, System.currentTimeMillis() - cfgT0);
        setupRouting(); // allowlist refresh + late-override recovery (best-effort)

        // (3) version check + events + heartbeat
        stage(3, R.string.stage_version);
        enqueueSessionEvents(firstLaunch);
        if (cfgReachable && settings.clientKey().isEmpty()) {
            api.register(Notify.permissionState(this, settings)); // best-effort, enables auth
        }
        Updater.reconcileInstalledVersion(this);
        if (cfgReachable) {
            try {
                JSONObject check = api.releasesCheck("android", "apk", Constants.VERSION_NAME);
                Updater.handleCheck(this, check);
            } catch (Throwable t) {
                PLog.w(TAG, "update check failed");
            }
            api.flushEvents();          // launch events (+ anything queued offline)
            try {
                api.heartbeat();
                api.flushEvents();      // after heartbeat (spec)
            } catch (Throwable t) {
                PLog.w(TAG, "heartbeat failed");
            }
        } else {
            // API unreachable: events stay queued; auth + checks retry below
            api.flushEvents();
        }

        // (4) register (async retry when the first attempt failed — next launch
        //     picks it up; non-blocking) + notifications poll
        stage(4, R.string.stage_loading);
        if (!cfgReachable || settings.clientKey().isEmpty()) {
            new Thread(() -> {
                api.register(Notify.permissionState(MainActivity.this, settings));
                api.flushEvents();
                api.heartbeat();
            }, "MiliRegister").start();
        }
        Notify.pollAndShow(this);

        // ---- proceed: load the website (routing already best-effort applied) ----
        // androidx.webkit contract: WAIT for the proxy-override listener before
        // the first page load — this is the v1.0.9–1.0.11 bug (load raced the
        // async override → WebView rode the system resolver on poisoned DNS).
        if (proxyApplied || (MiliApp.proxyPort() > 0 && MiliApp.isProxyFeatureSupported())) {
            MiliApp.awaitProxyOverride(2500);
            proxyApplied = MiliApp.isProxyOverrideApplied();
        }
        initDone = true;
        runOnUiThread(() -> web.loadUrl(cfgWebsiteUrl));
    }

    /**
     * Refresh the shared proxy allowlist (server config may extend it) and,
     * if the override was applied only AFTER the WebView existed, recreate the
     * WebView so it actually picks the routing up. Every failure is swallowed.
     */
    private void setupRouting() {
        if (proxy != null) {
            Set<String> allowlist = new HashSet<>(cfgApprovedDomains);
            allowlist.add(Constants.websiteHost());
            proxy.setAllowlist(allowlist);
        }
        if (proxyApplied || proxyPort <= 0) return;
        // late-apply path: normally MiliApp already applied it pre-WebView
        try {
            if (MiliApp.proxyPort() > 0 && MiliApp.isProxyFeatureSupported()) {
                MiliApp.applyProxyOverride();
                MiliApp.awaitProxyOverride(2000);
                if (MiliApp.isProxyOverrideApplied()) {
                    proxyApplied = true;
                    proxyPort = MiliApp.proxyPort();
                    swapWebView(); // old instance predates the override
                }
            }
        } catch (Throwable t) {
            PLog.w(TAG, "late proxy override failed");
        }
    }

    private void enqueueSessionEvents(boolean firstLaunch) {
        if (firstLaunch) {
            api.enqueueEvent("first_launch", new JSONObject());
        }
        api.enqueueEvent("launch", new JSONObject());
    }

    /** GET /api/v1/config — on failure keep the Constants defaults. */
    private void loadConfig() {
        try {
            JSONObject cfg = api.getConfig("android", Constants.VERSION_NAME);
            if (cfg != null && cfg.has("websiteUrl")) {
                cfgReachable = true;
                cfgWebsiteUrl = guardPanelUrl(cfg.optString("websiteUrl", Constants.WEBSITE_URL));
                JSONArray doms = cfg.optJSONArray("approvedDomains");
                Set<String> set = new HashSet<>();
                if (doms != null) {
                    for (int i = 0; i < doms.length(); i++) {
                        String d = doms.optString(i, "").trim().toLowerCase(Locale.ROOT);
                        if (!d.isEmpty()) set.add(d);
                    }
                }
                if (!set.isEmpty()) {
                    set.add(Constants.websiteHost()); // the site itself is always approved
                    cfgApprovedDomains = set;
                }
                cfgUpdateCheckIntervalMin = cfg.optLong("updateCheckIntervalMin", 360);
            }
        } catch (Throwable t) {
            PLog.w(TAG, "config fetch failed — using defaults");
        }
    }

    /**
     * v1.0.13 URL guard: the WebView panel URL is ALWAYS the baked canonical
     * worker /panel address. A server-config websiteUrl pointing anywhere else
     * (e.g. the legacy SNI-filtered pages.dev host, or a bad admin row) is
     * replaced — a wrong server value can no longer break the WebView.
     */
    private static String guardPanelUrl(String url) {
        if (url != null && !url.isEmpty()
                && Constants.websiteHost().equals(WebLinks.hostOf(url))) {
            return url;
        }
        PLog.w(TAG, "config websiteUrl rejected (non-canonical host) — baked panel URL used");
        return Constants.WEBSITE_URL;
    }

    /**
     * v1.0.13 final fallback (owner plan): when the WebView main frame dies
     * (net::ERR_CONNECTION_CLOSED / TUNNEL / timeout …), fetch the page with
     * the app's own strict-TLS client over the baked/DoH-resolved IP — the
     * exact path the diagnostics prove works when the tunnel is broken — and
     * render it with loadDataWithBaseURL. Subresources still ride the proxy,
     * so the page shell and login work even when the tunnel misbehaves.
     */
    private void tryDirectRender(String url) {
        if (fallbackTried) {
            showOffline();
            return;
        }
        fallbackTried = true;
        final String target = (url == null || url.isEmpty()) ? cfgWebsiteUrl : url;
        new Thread(() -> {
            try {
                String host = WebLinks.hostOf(target);
                if (!WebLinks.isApproved(host, cfgApprovedDomains) || doh == null) {
                    throw new java.io.IOException("host not approved");
                }
                java.net.InetAddress[] ips = doh.resolve(host);
                java.io.IOException last = null;
                for (java.net.InetAddress ip : ips) {
                    try {
                        TlsHttp.Resp r = TlsHttp.exchange(ip, host, 443, "GET",
                                pathOf(target), null, null,
                                "text/html,application/xhtml+xml,*/*", 6000, 8000);
                        if (r.status == 200 && r.body.length > 64) {
                            final String html = new String(r.body, "UTF-8");
                            diagRunner.recordDirectFallback(true,
                                    "HTTP 200 — " + r.body.length + " بایت (رندر مستقیم)");
                            runOnUiThread(() -> {
                                mainError = false;
                                web.loadDataWithBaseURL(target, html, "text/html", "utf-8", null);
                            });
                            enqueueLoadEvent("website_load_ok", target, "direct-fallback");
                            return;
                        }
                        last = new java.io.IOException("HTTP " + r.status);
                    } catch (java.io.IOException e) {
                        last = e;
                    }
                }
                throw last != null ? last : new java.io.IOException("no usable ip");
            } catch (Throwable t) {
                diagRunner.recordDirectFallback(false, t.getClass().getSimpleName());
                runOnUiThread(this::showOffline);
            }
        }, "MiliDirectRender").start();
    }

    /** Path+query part of a URL string ("/" when unparseable). */
    private static String pathOf(String url) {
        try {
            java.net.URI u = java.net.URI.create(url.trim());
            String p = u.getRawPath();
            if (p == null || p.isEmpty()) p = "/";
            String q = u.getRawQuery();
            return q == null ? p : p + "?" + q;
        } catch (Exception e) {
            return "/";
        }
    }

    private void showOffline() {
        try {
            // baseURL = current site → relative assets resolve; retry uses MiliBridge
            web.loadDataWithBaseURL(cfgWebsiteUrl,
                    readAsset("offline.html"), "text/html", "utf-8", null);
        } catch (Exception e) {
            web.loadUrl("file:///android_asset/offline.html");
        }
        // the page IS the diagnostics screen — feed it REAL probe results
        try {
            diagRunner.runFull();
        } catch (Throwable ignore) {
        }
    }

    private String readAsset(String name) throws Exception {
        java.io.InputStream in = getAssets().open(name);
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return new String(b.toByteArray(), "UTF-8");
    }

    private void enqueueLoadEvent(String type, String url, String code) {
        JSONObject meta = new JSONObject();
        try {
            meta.put("url", url);
            if (code != null && !code.isEmpty()) meta.put("code", code);
        } catch (Exception ignore) {
        }
        api.enqueueEvent(type, meta);
    }

    // ---- permissions ----

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (settings.notifAskedOnce()) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return;
        settings.markNotifAsked();
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQ_NOTIF_PERMISSION);
    }

    // ---- results ----

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(
                        WebChromeClient.FileChooserParams.parseResult(resultCode, data));
                filePathCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // notification clicked → report (best effort per spec)
        Intent i = getIntent();
        if (i != null && i.hasExtra(Notify.EXTRA_NOTIF_ID)) {
            long id = i.getLongExtra(Notify.EXTRA_NOTIF_ID, -1);
            setIntent(new Intent()); // report once
            if (id > 0) Notify.reportClicked(this, id);
        }
        if (!initDone) return;
        Updater.continuePendingInstall(this);
        // periodic update check, throttled by the server-provided interval
        long now = System.currentTimeMillis();
        long interval = Math.max(15, cfgUpdateCheckIntervalMin) * 60_000L;
        if (now - lastUpdateCheck > interval) {
            lastUpdateCheck = now;
            new Thread(() -> {
                JSONObject check = api.releasesCheck("android", "apk", Constants.VERSION_NAME);
                Updater.handleCheck(this, check);
                api.flushEvents();
            }, "MiliUpdateCheck").start();
        }
    }

    // ---- navigation ----

    @Override
    public void onBackPressed() {
        if (splash != null && splash.isShowing()) return; // ignore during splash
        if (web != null && web.canGoBack()) {
            web.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        PLog.sink = null;
        if (proxyApplied) {
            try {
                ProxyController.getInstance().clearProxyOverride(Runnable::run, () -> {
                });
            } catch (Throwable ignore) {
            }
        }
        if (proxy != null) proxy.stop();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
