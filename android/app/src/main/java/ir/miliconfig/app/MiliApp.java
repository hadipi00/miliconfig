package ir.miliconfig.app;

import android.app.Application;
import android.content.Context;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

/**
 * Application shell — owns the APP-WIDE network routing (v1.0.12 fix).
 *
 * WHY the init moved here: androidx.webkit applies setProxyOverride to the
 * WebView routing layer asynchronously and the official contract says to
 * "wait for the listener before loading a page". In v1.0.9–1.0.11 the WebView
 * was created in MainActivity.onCreate BEFORE the override was set, the empty
 * listener was never awaited, and the first (and every) page load silently
 * rode the SYSTEM resolver — the app's DoH engine never saw WebView traffic
 * on tampered-DNS networks. Now the loopback proxy starts and the override is
 * applied HERE, before any WebView instance exists; MainActivity waits for
 * the applied-listener (bounded) before the very first loadUrl.
 *
 * Everything stays best-effort: if the device WebView is too old for
 * PROXY_OVERRIDE, the app records that fact (diagnostics screen) and the site
 * loads directly — never blocks startup.
 */
public class MiliApp extends Application {

    private static final String TAG = "MiliApp";

    private static DohClient doh;
    private static LocalProxy proxy;
    private static int proxyPort = -1;
    private static volatile boolean proxyFeatureSupported = false;
    private static volatile boolean proxyOverrideApplied = false;
    private static final CountDownLatch overrideLatch = new CountDownLatch(1);

    @Override
    public void onCreate() {
        super.onCreate();
        // pure networking classes log through PLog (no android import there)
        PLog.sink = new PLog.Sink() {
            @Override
            public void info(String t, String m) {
                android.util.Log.i(t, m);
            }

            @Override
            public void warn(String t, String m) {
                android.util.Log.w(t, m);
            }
        };

        // (1) the shared DoH engine — fully in-app, NO relay endpoint
        doh = new DohClient(Constants.DOH_ENDPOINT, persistSink(this));

        // (2) the loopback CONNECT proxy (WebView traffic gateway)
        proxy = new LocalProxy();
        try {
            proxyPort = proxy.start(defaultAllowlist(), doh, false); // IpGuard FULL
        } catch (Throwable t) {
            proxyPort = -1;
            PLog.w(TAG, "local proxy start failed");
        }

        // (3) point WebView routing at it BEFORE any WebView exists
        applyProxyOverride();
    }

    /** Default allowlist (Constants defaults + the site itself). */
    public static Set<String> defaultAllowlist() {
        Set<String> s = new HashSet<>();
        java.util.Collections.addAll(s, Constants.DEFAULT_APPROVED_DOMAINS);
        s.add(Constants.websiteHost());
        return s;
    }

    /**
     * Apply the WebView proxy override (all WebView traffic → 127.0.0.1:port).
     * Safe to call again: the applied-listener latch resolves once.
     * ProxyConfig rule format is "[scheme://]host[:port]" — a proxy ADDRESS
     * (no bypass rules: the proxy's own allowlist gates every CONNECT).
     */
    public static void applyProxyOverride() {
        if (proxyPort <= 0) {
            proxyFeatureSupported = false;
            overrideLatch.countDown();
            return;
        }
        try {
            proxyFeatureSupported = WebViewFeature.isFeatureSupported(
                    WebViewFeature.PROXY_OVERRIDE);
        } catch (Throwable t) {
            proxyFeatureSupported = false;
        }
        if (!proxyFeatureSupported) {
            PLog.w(TAG, "PROXY_OVERRIDE unsupported on this WebView — routing stays direct");
            overrideLatch.countDown();
            return;
        }
        try {
            ProxyConfig cfg = new ProxyConfig.Builder()
                    .addProxyRule("127.0.0.1:" + proxyPort)
                    .build();
            ProxyController.getInstance().setProxyOverride(cfg, Runnable::run, () -> {
                proxyOverrideApplied = true;
                overrideLatch.countDown();
                PLog.i(TAG, "WebView routing applied (127.0.0.1:" + proxyPort + ")");
            });
        } catch (Throwable t) {
            proxyOverrideApplied = false;
            overrideLatch.countDown();
            PLog.w(TAG, "proxy override apply failed");
        }
    }

    /** Bounded wait for the override-applied listener (before first page load). */
    public static void awaitProxyOverride(long ms) {
        try {
            overrideLatch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static DohClient appDoh() {
        return doh;
    }

    public static LocalProxy appProxy() {
        return proxy;
    }

    public static int proxyPort() {
        return proxyPort;
    }

    public static boolean isProxyFeatureSupported() {
        return proxyFeatureSupported;
    }

    public static boolean isProxyOverrideApplied() {
        return proxyOverrideApplied;
    }

    /** SharedPreferences-backed host→IP cache (survives restarts). */
    private static DohClient.Persist persistSink(Context c) {
        return new DohClient.Persist() {
            @Override
            public String load() {
                try {
                    return c.getSharedPreferences("miliconfig", Context.MODE_PRIVATE)
                            .getString("doh_ip_cache", "");
                } catch (Exception e) {
                    return "";
                }
            }

            @Override
            public void save(String serialized) {
                try {
                    c.getSharedPreferences("miliconfig", Context.MODE_PRIVATE)
                            .edit().putString("doh_ip_cache", serialized).apply();
                } catch (Exception ignore) {
                }
            }
        };
    }
}
