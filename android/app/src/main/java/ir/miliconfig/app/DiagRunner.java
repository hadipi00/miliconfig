package ir.miliconfig.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Diagnostics runner (android layer) — executes REAL probes on demand and
 * pushes a JSON snapshot into the in-app diagnostics page (offline.html) via
 * window.Diag.push(json). Every displayed value comes from an actual probe —
 * nothing is pre-set or mocked (owner spec §3).
 *
 * Traffic discipline (owner spec §6): the automatic run never calls the
 * worker API — public resolver queries, TCP connects and one TLS handshake
 * only. The API is probed fresh ONLY when the user presses «آزمایش اتصال به
 * سرور». Sensitive data never reaches the page or the report (Diag.sanitize).
 */
final class DiagRunner {

    private final Activity activity;
    private final WebView web;
    private final DohClient doh;
    private final LocalProxy proxy;
    private final String apiBase;
    private final List<Diag.Item> items =
            Collections.synchronizedList(new java.util.ArrayList<>());
    private volatile String webviewError = "";
    private volatile long startedAtMs = 0;

    DiagRunner(Activity activity, WebView web, DohClient doh, LocalProxy proxy, String apiBase) {
        this.activity = activity;
        this.web = web;
        this.doh = doh;
        this.proxy = proxy;
        this.apiBase = apiBase;
    }

    // ---- evidence recorded by MainActivity hooks ----

    void recordWebViewError(String detail) {
        webviewError = detail == null ? "" : detail;
        Diag.put(items, new Diag.Item(Diag.K_WEBVIEW, "بارگذاری WebView",
                Diag.St.FAIL, Diag.sanitize(webviewError), 0));
    }

    void recordWebViewOk() {
        webviewError = "";
        Diag.put(items, new Diag.Item(Diag.K_WEBVIEW, "بارگذاری WebView",
                Diag.St.OK, "", 0));
    }

    /** Startup config-fetch outcome (no extra request — recorded by the pipeline). */
    void recordApiAttempt(boolean ok, long latencyMs) {
        Diag.put(items, new Diag.Item(Diag.K_API, "پاسخ API کانفیگ",
                ok ? Diag.St.OK : Diag.St.FAIL,
                ok ? "GET /api/v1/config" : "دریافت نشد (آزمایش دکمهٔ اتصال سرور)",
                latencyMs));
    }

    // ---- probe suites ----

    /** Full automatic run (offline page just appeared). No worker API calls. */
    void runFull() {
        startedAtMs = System.currentTimeMillis();
        new Thread(() -> {
            try {
                probeInternet();
                probeRouting();
                probeProxyTunnel();
                probeProxyHttps();
                probeSystemDns();
                probeDohProviders();
                probeBakedTcp();
                probeResolveTcpTls(false);
                diagCache();
                classifyAndPush();
            } catch (Throwable t) {
                pushError(t);
            }
        }, "MiliDiag").start();
    }

    /** DNS-focused run (دکمهٔ آزمایش DNS). */
    void runDns() {
        new Thread(() -> {
            try {
                probeSystemDns();
                probeDohProviders();
                probeBakedTcp();
                probeResolveTcpTls(false);
                diagCache();
                classifyAndPush();
            } catch (Throwable t) {
                pushError(t);
            }
        }, "MiliDiagDns").start();
    }

    /** Server-focused run (دکمهٔ آزمایش اتصال به سرور) — one fresh API GET. */
    void runServer() {
        new Thread(() -> {
            try {
                probeResolveTcpTls(true);
                probeProxyTunnel();
                probeProxyHttps();
                probeApi();
                classifyAndPush();
            } catch (Throwable t) {
                pushError(t);
            }
        }, "MiliDiagSrv").start();
    }

    // ---- individual probes ----

    private void probeInternet() {
        long t0 = System.currentTimeMillis();
        try {
            ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
            NetworkCapabilities caps = cm == null ? null
                    : cm.getNetworkCapabilities(cm.getActiveNetwork());
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                String kind = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        ? "وای‌فای" : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                        ? "دیتای موبایل" : "شبکهٔ فعال";
                Diag.put(items, new Diag.Item(Diag.K_INTERNET, "اینترنت دستگاه",
                        Diag.St.OK, kind, System.currentTimeMillis() - t0));
                return;
            }
            Diag.put(items, new Diag.Item(Diag.K_INTERNET, "اینترنت دستگاه",
                    Diag.St.FAIL, "شبکهٔ فعال با دسترسی اینترنت یافت نشد",
                    System.currentTimeMillis() - t0));
        } catch (Throwable t) {
            Diag.put(items, new Diag.Item(Diag.K_INTERNET, "اینترنت دستگاه",
                    Diag.St.FAIL, t.getClass().getSimpleName(),
                    System.currentTimeMillis() - t0));
        }
    }

    private void probeRouting() {
        boolean feature = MiliApp.isProxyFeatureSupported();
        boolean applied = MiliApp.isProxyOverrideApplied();
        int port = MiliApp.proxyPort();
        String detail;
        Diag.St st;
        if (port <= 0) {
            st = Diag.St.FAIL;
            detail = "پراکسی محلی راه نیفتاد";
        } else if (!feature) {
            st = Diag.St.FAIL;
            detail = "WebView این دستگاه از روتینگ پراکسی پشتیبانی نمی‌کند — بارگذاری مستقیم با DNS سیستم";
        } else if (!applied) {
            st = Diag.St.FAIL;
            detail = "اُوراید پراکسی اعمال نشد — WebView از DNS سیستم می‌رود";
        } else {
            st = Diag.St.OK;
            java.util.Map<String, Long> rj = proxy == null ? null : proxy.rejectStats();
            long rej = rj == null ? 0 : sum(rj);
            detail = "مسیر WebView→پراکسی 127.0.0.1:" + port + " فعال"
                    + (rej > 0 ? " — ردشده‌ها: " + rj : "");
            if (proxy != null && !proxy.lastRejectReason.isEmpty()) {
                detail += " (آخرین رد: " + proxy.lastRejectReason
                        + (proxy.lastRejectDetail == null || proxy.lastRejectDetail.isEmpty()
                        ? "" : " — " + proxy.lastRejectDetail) + ")";
            }
        }
        Diag.put(items, new Diag.Item(Diag.K_ROUTING, "مسیر DoH برای WebView",
                st, detail, 0));
    }

    private static long sum(java.util.Map<String, Long> m) {
        long s = 0;
        for (Long v : m.values()) s += v;
        return s;
    }

    private void probeSystemDns() {
        long t0 = System.currentTimeMillis();
        String host = Constants.websiteHost();
        try {
            InetAddress[] ans = InetAddress.getAllByName(host);
            PoisonDetector.Verdict v = PoisonDetector.verdict(ans);
            String ips = PoisonDetector.filter(ans).length + " پاسخ سالم از " + ans.length;
            Diag.St st = v == PoisonDetector.Verdict.OK ? Diag.St.OK
                    : v == PoisonDetector.Verdict.SUSPECT ? Diag.St.SUSPECT : Diag.St.FAIL;
            Diag.put(items, new Diag.Item(Diag.K_SYSTEM_DNS, "DNS سیستم",
                    st, v == PoisonDetector.Verdict.POISONED
                    ? "پاسخ‌های نامعتبر (فضای رزرو/داخلی) — مسمومیت" : ips,
                    System.currentTimeMillis() - t0));
        } catch (Throwable t) {
            Diag.put(items, new Diag.Item(Diag.K_SYSTEM_DNS, "DNS سیستم",
                    Diag.St.FAIL, "پاسخی نگرفت: " + t.getClass().getSimpleName(),
                    System.currentTimeMillis() - t0));
        }
    }

    private void probeDohProviders() {
        DohClient.ProviderProbe[] ps = doh.probeAll(Constants.websiteHost());
        String[] labels = {"آدگارد", "کلادفلر", "گوگل", "کواد9"};
        for (int i = 0; i < ps.length; i++) {
            DohClient.ProviderProbe p = ps[i];
            String label = i < labels.length ? ("DoH " + labels[i]) : ("DoH " + p.provider);
            Diag.put(items, new Diag.Item(Diag.K_DOH_PREFIX + p.provider, label,
                    p.ok ? Diag.St.OK : Diag.St.FAIL,
                    p.ok ? "پاسخ معتبر" : p.error, p.latencyMs));
        }
        if (ps.length > 0 && ps[0].ok) {
            Diag.put(items, new Diag.Item(Diag.K_BOOTSTRAP, "بوت‌استرپ آدگارد (DoT/UDP)",
                    Diag.St.OK, "", 0));
        } else if (ps.length > 0) {
            Diag.put(items, new Diag.Item(Diag.K_BOOTSTRAP, "بوت‌استرپ آدگارد (DoT/UDP)",
                    Diag.St.FAIL, ps[0].error, ps[0].latencyMs));
        }
    }

    private void probeBakedTcp() {
        DohClient.IpProbe[] ps = doh.probeBakedTcp(Constants.websiteHost());
        StringBuilder d = new StringBuilder();
        int ok = 0;
        for (DohClient.IpProbe p : ps) {
            if (d.length() > 0) d.append(" , ");
            d.append(p.ip).append(p.ok ? " ✓" : " ✗(" + p.error + ")");
            if (p.ok) ok++;
        }
        Diag.St st = ps.length == 0 ? Diag.St.SKIP
                : ok == ps.length ? Diag.St.OK : ok > 0 ? Diag.St.SUSPECT : Diag.St.FAIL;
        Diag.put(items, new Diag.Item(Diag.K_BAKED_TCP, "IPهای بیک‌شده (بوت‌استرپ)",
                st, d.length() == 0 ? "برای این دامنه IP بیک نشده" : d.toString(),
                ps.length > 0 ? ps[0].latencyMs : 0));
    }

    /**
     * resolve → tcp → tls chain. When {@code withTls}, also completes a TLS
     * handshake against the worker host (SNI + full certificate validation).
     */
    private void probeResolveTcpTls(boolean withTls) {
        String host = Constants.websiteHost();
        long t0 = System.currentTimeMillis();
        InetAddress[] ips;
        try {
            ips = doh.resolve(host);
            Diag.put(items, new Diag.Item(Diag.K_RESOLVE, "حل نام دامنه (DoH)",
                    Diag.St.OK, ips.length + " IP", System.currentTimeMillis() - t0));
        } catch (Exception e) {
            Diag.put(items, new Diag.Item(Diag.K_RESOLVE, "حل نام دامنه (DoH)",
                    Diag.St.FAIL, Diag.sanitize(e.getMessage()), System.currentTimeMillis() - t0));
            return;
        }

        long t1 = System.currentTimeMillis();
        InetAddress target = null;
        for (InetAddress ip : ips) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, 443), 6000);
                target = ip;
                Diag.put(items, new Diag.Item(Diag.K_TCP, "اتصال TCP به سرور",
                        Diag.St.OK, ip.getHostAddress(), System.currentTimeMillis() - t1));
                break;
            } catch (Exception e) {
                Diag.put(items, new Diag.Item(Diag.K_TCP, "اتصال TCP به سرور",
                        Diag.St.FAIL, ip.getHostAddress() + " — " + e.getClass().getSimpleName(),
                        System.currentTimeMillis() - t1));
            } finally {
                try {
                    s.close();
                } catch (Exception ignore) {
                }
            }
        }
        if (target == null) return;

        if (!withTls) return;
        long t2 = System.currentTimeMillis();
        Socket raw = null;
        SSLSocket sock = null;
        try {
            raw = new Socket();
            raw.connect(new InetSocketAddress(target, 443), 6000);
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            sock = (SSLSocket) f.createSocket(raw, host, 443, true);
            SSLParameters p = sock.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(host)));
            p.setEndpointIdentificationAlgorithm("HTTPS"); // full validation
            sock.setSSLParameters(p);
            sock.startHandshake();
            java.security.cert.Certificate[] chain = sock.getSession().getPeerCertificates();
            String subj = chain != null && chain.length > 0
                    ? chain[0].toString().split("\n")[0] : "";
            Diag.put(items, new Diag.Item(Diag.K_TLS, "دست‌دادن TLS", Diag.St.OK,
                    "", System.currentTimeMillis() - t2));
            Diag.put(items, new Diag.Item(Diag.K_CERT, "اعتبارسنجی گواهی SSL",
                    Diag.St.OK, "زنجیرهٔ معتبر برای " + host, 0));
        } catch (SSLHandshakeException he) {
            String msg = he.getMessage() == null ? "" : he.getMessage();
            boolean certProblem = msg.toLowerCase(Locale.ROOT).contains("certificate")
                    || msg.toLowerCase(Locale.ROOT).contains("trust")
                    || msg.toLowerCase(Locale.ROOT).contains("subject");
            Diag.put(items, new Diag.Item(Diag.K_TLS, "دست‌دادن TLS", Diag.St.FAIL,
                    certProblem ? "با اخطار گواهی شکست خورد" : msg.split("\n")[0],
                    System.currentTimeMillis() - t2));
            Diag.put(items, new Diag.Item(Diag.K_CERT, "اعتبارسنجی گواهی SSL",
                    certProblem ? Diag.St.FAIL : Diag.St.SKIP,
                    certProblem ? "گواهی نامعتبر یا ناهم‌نام — هرگز نادیده گرفته نمی‌شود" : "",
                    0));
        } catch (Exception e) {
            Diag.put(items, new Diag.Item(Diag.K_TLS, "دست‌دادن TLS", Diag.St.FAIL,
                    e.getClass().getSimpleName(), System.currentTimeMillis() - t2));
        } finally {
            if (sock != null) try {
                sock.close();
            } catch (Exception ignore) {
            }
            else if (raw != null) try {
                raw.close();
            } catch (Exception ignore) {
            }
        }
    }

    /** Fresh lightweight worker API probe (button only — not the auto run). */
    private void probeApi() {
        long t0 = System.currentTimeMillis();
        try {
            DohHttp http = new DohHttp(doh);
            DohHttp.Resp r = http.request("GET",
                    apiBase + "/api/v1/config?platform=android&version="
                            + Constants.VERSION_NAME, null, null);
            Diag.St st = r.status >= 200 && r.status < 400 ? Diag.St.OK
                    : r.status == 403 || r.status == 404 || r.status >= 500
                    ? Diag.St.FAIL : Diag.St.SUSPECT;
            Diag.put(items, new Diag.Item(Diag.K_API, "پاسخ API کانفیگ", st,
                    "HTTP " + r.status + " (" + r.body.length + "B)",
                    System.currentTimeMillis() - t0));
        } catch (Exception e) {
            Diag.put(items, new Diag.Item(Diag.K_API, "پاسخ API کانفیگ", Diag.St.FAIL,
                    Diag.sanitize(e.getMessage()), System.currentTimeMillis() - t0));
        }
    }

    private void diagCache() {
        Diag.put(items, new Diag.Item(Diag.K_CACHE, "کش DNS داخلی", Diag.St.OK,
                doh.diagCache(), 0));
    }

    // ---- v1.0.13 tunnel probes (the ring v1.0.12 could not see) ----

    /** TLS session established INSIDE the loopback tunnel (for the HTTPS probe). */
    private SSLSocket tunnelTls;

    /**
     * Real CONNECT through the loopback proxy to the panel host, then a REAL
     * TLS handshake inside the tunnel — the exact WebView path, including the
     * proxy's adaptive first-burst shaping. Splits the failure precisely:
     * proxy refused / CONNECT rejected / tunnel open but handshake killed.
     */
    private void probeProxyTunnel() {
        long t0 = System.currentTimeMillis();
        String label = "تونل CONNECT از طریق پراکسی";
        if (proxy == null || proxy.port() <= 0) {
            Diag.put(items, new Diag.Item(Diag.K_PROXY_TUNNEL, label,
                    Diag.St.SKIP, "پراکسی محلی در دسترس نیست", System.currentTimeMillis() - t0));
            return;
        }
        String host = Constants.websiteHost();
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", proxy.port()), 2000);
            s.setSoTimeout(8000);
            java.io.OutputStream os = s.getOutputStream();
            os.write(("CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host
                    + "\r\n\r\n").getBytes("ISO-8859-1"));
            os.flush();
            String head = readAsciiHead(s.getInputStream());
            String firstLine = head.split("\r\n", 2)[0];
            if (!firstLine.startsWith("HTTP/1.0 200") && !firstLine.startsWith("HTTP/1.1 200")) {
                String extra = proxy.lastRejectDetail == null || proxy.lastRejectDetail.isEmpty()
                        ? "" : " — " + proxy.lastRejectDetail;
                Diag.put(items, new Diag.Item(Diag.K_PROXY_TUNNEL, label,
                        Diag.St.FAIL, "پراکسی CONNECT را رد کرد: " + firstLine + extra,
                        System.currentTimeMillis() - t0));
                return;
            }
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket sock = (SSLSocket) f.createSocket(s, host, 443, true);
            s = null; // ownership moved to the TLS layer
            SSLParameters p = sock.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(host)));
            p.setEndpointIdentificationAlgorithm("HTTPS");
            sock.setSSLParameters(p);
            sock.setSoTimeout(8000);
            sock.startHandshake();
            tunnelTls = sock; // kept open for probeProxyHttps
            Diag.put(items, new Diag.Item(Diag.K_PROXY_TUNNEL, label,
                    Diag.St.OK, "CONNECT 200 + دست‌دادن TLS داخل تونل موفق",
                    System.currentTimeMillis() - t0));
        } catch (SSLHandshakeException he) {
            Diag.put(items, new Diag.Item(Diag.K_PROXY_TUNNEL, label,
                    Diag.St.FAIL,
                    "تونل باز شد اما دست‌دادن TLS داخل تونل قطع شد — الگوی بسته‌شدنِ نخستین burst",
                    System.currentTimeMillis() - t0));
            try {
                if (s != null) s.close();
            } catch (Exception ignore) {
            }
        } catch (Exception e) {
            Diag.put(items, new Diag.Item(Diag.K_PROXY_TUNNEL, label,
                    Diag.St.FAIL, e.getClass().getSimpleName(),
                    System.currentTimeMillis() - t0));
            try {
                if (s != null) s.close();
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * A complete HTTPS GET of the panel THROUGH the tunnel established by
     * {@link #probeProxyTunnel()} — proves end-to-end data flow inside the
     * tunnel (CONNECT + TLS + HTTP response), not just the port being open.
     */
    private void probeProxyHttps() {
        long t0 = System.currentTimeMillis();
        String label = "دریافت HTTPS کامل از داخل تونل";
        SSLSocket sock = tunnelTls;
        tunnelTls = null;
        if (sock == null) {
            Diag.put(items, new Diag.Item(Diag.K_PROXY_HTTPS, label,
                    Diag.St.SKIP, "تونل برقرار نشد — این مرحله اجرا نشد",
                    System.currentTimeMillis() - t0));
            return;
        }
        try {
            TlsHttp.Resp r = TlsHttp.exchangeOver(sock, Constants.websiteHost(),
                    "/panel", "text/html,*/*");
            boolean ok = r.status == 200 && r.body.length > 64;
            Diag.put(items, new Diag.Item(Diag.K_PROXY_HTTPS, label,
                    ok ? Diag.St.OK : Diag.St.FAIL,
                    "HTTP " + r.status + " (" + r.body.length + "B)",
                    System.currentTimeMillis() - t0));
        } catch (Exception e) {
            Diag.put(items, new Diag.Item(Diag.K_PROXY_HTTPS, label,
                    Diag.St.FAIL, e.getClass().getSimpleName(),
                    System.currentTimeMillis() - t0));
        } finally {
            try {
                sock.close();
            } catch (Exception ignore) {
            }
        }
    }

    /** Reads one HTTP head (until CRLFCRLF) from a plain socket stream. */
    private static String readAsciiHead(java.io.InputStream in) throws java.io.IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        int state = 0, count = 0;
        while (count++ < 32768) {
            int c = in.read();
            if (c < 0) break;
            b.write(c);
            if (c == '\r') state = (state == 2) ? 3 : 1;
            else if (c == '\n') state = (state == 3) ? 4 : (state == 1 ? 2 : 0);
            else state = 0;
            if (state == 4) break;
        }
        return b.toString("ISO-8859-1");
    }

    /** Direct-render fallback outcome (v1.0.13). */
    void recordDirectFallback(boolean ok, String detail) {
        Diag.put(items, new Diag.Item(Diag.K_DIRECT_FALLBACK, "بارگذاری جایگزین مستقیم",
                ok ? Diag.St.OK : Diag.St.FAIL, Diag.sanitize(detail), 0));
    }

    // ---- output ----

    private void classifyAndPush() {
        Diag.Cause cause = Diag.classify(items);
        pushToPage(buildJson(items, cause));
    }

    private JSONObject buildJson(List<Diag.Item> its, Diag.Cause cause) {
        try {
            JSONObject o = new JSONObject();
            o.put("v", Constants.VERSION_NAME);
            JSONArray arr = new JSONArray();
            synchronized (its) {
                for (Diag.Item it : its) {
                    JSONObject io = new JSONObject();
                    io.put("key", it.key);
                    io.put("label", it.label);
                    io.put("st", it.status.name().toLowerCase(Locale.ROOT));
                    io.put("fa", it.status.fa);
                    io.put("d", Diag.sanitize(it.detail));
                    io.put("ms", it.latencyMs);
                    arr.put(io);
                }
            }
            o.put("items", arr);
            JSONObject c = new JSONObject();
            c.put("title", cause.title);
            c.put("detail", cause.detail);
            c.put("suggestion", cause.suggestion);
            c.put("confident", cause.confident);
            o.put("cause", c);
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void pushToPage(JSONObject json) {
        String js = "window.Diag && window.Diag.push(" + json + ")";
        WebView w = web;
        if (w == null) return;
        activity.runOnUiThread(() -> {
            try {
                w.evaluateJavascript(js, null);
            } catch (Throwable ignore) {
            }
        });
    }

    private void pushError(Throwable t) {
        Diag.put(items, new Diag.Item("diag", "خودِ تشخیص", Diag.St.FAIL,
                t.getClass().getSimpleName(), 0));
        classifyAndPush();
    }

    /** Sanitized, copy-ready report (کپی گزارش تشخیصی). */
    String reportText() {
        Diag.Cause cause = Diag.classify(items);
        String meta = "زمان: " + new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                .format(new Date()) + " | دستگاه: " + android.os.Build.MODEL
                + " (API " + android.os.Build.VERSION.SDK_INT + ")";
        return Diag.buildReport(Constants.VERSION_NAME, meta, items, cause);
    }

    /** Copy the report to the clipboard; returns a JS-facing result string. */
    String copyReport() {
        try {
            ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
            cm.setPrimaryClip(ClipData.newPlainText("MiliConfig Diag", reportText()));
            return "ok";
        } catch (Throwable t) {
            return "error";
        }
    }
}
