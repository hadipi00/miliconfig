package ir.miliconfig.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Diagnostics core (PURE, no android imports; JVM-testable).
 *
 * Holds REAL probe results ({@link Item}), classifies the probable failure
 * cause ({@link #classify}) in a fixed precedence order — DNS before TCP
 * before TLS before HTTP before WebView — and builds a sanitized copyable
 * report ({@link #buildReport}). Classification NEVER invents a cause: when
 * the evidence is insufficient it says so honestly ("علت دقیق مشخص نشد")
 * and lists the raw evidence instead (spec §4).
 *
 * Sensitive data never enters the report: the sanitizer strips tokens, keys,
 * identifiers, query strings and long secret-looking blobs (spec §5).
 */
public final class Diag {

    /** Probe status. */
    public enum St {
        OK("موفق"), FAIL("ناموفق"), SUSPECT("مشکوک"),
        SKIP("انجام نشد"), PENDING("در حال بررسی");

        public final String fa;

        St(String fa) {
            this.fa = fa;
        }
    }

    /** One real probe outcome. */
    public static final class Item {
        public final String key;      // stable key (classifier + json)
        public final String label;    // Persian display label
        public St status;
        public String detail;         // evidence (already sanitized by the runner)
        public long latencyMs;

        public Item(String key, String label, St status, String detail, long latencyMs) {
            this.key = key;
            this.label = label;
            this.status = status;
            this.detail = detail == null ? "" : detail;
            this.latencyMs = latencyMs;
        }

        public Item copy() {
            return new Item(key, label, status, detail, latencyMs);
        }
    }

    /** Classified cause + suggestion (both Persian, shown to the user). */
    public static final class Cause {
        public final String key;
        public final String title;
        public final String detail;
        public final String suggestion;
        public final boolean confident; // false → "علت دقیق مشخص نشد"

        Cause(String key, String title, String detail, String suggestion, boolean confident) {
            this.key = key;
            this.title = title;
            this.detail = detail;
            this.suggestion = suggestion;
            this.confident = confident;
        }
    }

    /** Evidence keys (contract between the runner and the classifier). */
    public static final String K_INTERNET = "internet";
    public static final String K_SYSTEM_DNS = "dns_system";
    public static final String K_DOH_PREFIX = "doh_";       // doh_adguard, doh_cloudflare, …
    public static final String K_BOOTSTRAP = "bootstrap";   // AdGuard DoT/UDP bootstrap
    public static final String K_BAKED_TCP = "baked_tcp";   // baked edge IPs TCP:443
    public static final String K_RESOLVE = "resolve";       // final resolve outcome
    public static final String K_TCP = "tcp";
    public static final String K_TLS = "tls";
    public static final String K_CERT = "cert";
    public static final String K_API = "api";
    public static final String K_WEBVIEW = "webview";
    public static final String K_ROUTING = "routing";       // WebView→DoH proxy path
    public static final String K_PROXY_TUNNEL = "proxy_tunnel";   // CONNECT + TLS inside the tunnel (v1.0.13)
    public static final String K_PROXY_HTTPS = "proxy_https";     // full HTTPS fetch inside the tunnel (v1.0.13)
    public static final String K_DIRECT_FALLBACK = "direct_fallback"; // app-level direct render (v1.0.13)
    public static final String K_CACHE = "cache";

    private Diag() {
    }

    // ---- probe registry helpers ----

    /** Replace or append an item by key. */
    public static void put(List<Item> items, Item it) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).key.equals(it.key)) {
                items.set(i, it);
                return;
            }
        }
        items.add(it);
    }

    public static Item get(List<Item> items, String key) {
        for (Item it : items) {
            if (it.key.equals(key)) return it;
        }
        return null;
    }

    /** All items with a key prefix (doh_*). */
    public static List<Item> prefixed(List<Item> items, String prefix) {
        List<Item> out = new ArrayList<>();
        for (Item it : items) {
            if (it.key.startsWith(prefix)) out.add(it);
        }
        return out;
    }

    private static boolean isFail(Item it) {
        return it != null && it.status == St.FAIL;
    }

    private static boolean isOk(Item it) {
        return it != null && it.status == St.OK;
    }

    private static boolean mentionsTimeout(Item it) {
        if (it == null || it.status != St.FAIL) return false;
        String d = it.detail.toLowerCase(Locale.ROOT);
        return d.contains("timeout") || d.contains("timed out") || d.contains("deadline");
    }

    // ---- cause classification (spec §4 — precedence: DNS → TCP → TLS → cert → HTTP → timeout → WebView) ----

    /**
     * Classifies the recorded evidence. Never fabricates: without enough
     * evidence it returns the honest unknown cause (confident == false).
     */
    public static Cause classify(List<Item> items) {
        Item net = get(items, K_INTERNET);
        Item sys = get(items, K_SYSTEM_DNS);
        Item res = get(items, K_RESOLVE);
        Item tcp = get(items, K_TCP);
        Item tls = get(items, K_TLS);
        Item cert = get(items, K_CERT);
        Item api = get(items, K_API);
        Item web = get(items, K_WEBVIEW);
        Item routing = get(items, K_ROUTING);
        List<Item> doh = prefixed(items, K_DOH_PREFIX);
        List<Item> baked = prefixed(items, K_BAKED_TCP);

        boolean anyDohOk = false, anyDohFail = false;
        for (Item d : doh) {
            if (d.status == St.OK) anyDohOk = true;
            if (d.status == St.FAIL) anyDohFail = true;
        }
        boolean resolveOk = isOk(res) || (res == null && anyDohOk);
        boolean resolveFail = isFail(res); // no evidence ≠ failed — stay honest

        // 1) no device internet — everything else is meaningless
        if (isFail(net)) {
            return new Cause("internet",
                    "اینترنت دستگاه در دسترس نیست",
                    "اتصال اینترنت دستگاه قطع یا محدود است؛ هیچ مرحلهٔ شبکه‌ای اجرا نشده است.",
                    "وای‌فای یا دیتای موبایل را روشن کنید و دوباره تلاش کنید. اگر روی دیتای موبایل هستید، بررسی کنید حالت «صرفه‌جویی داده» فعال نباشد.",
                    true);
        }

        // 2) WebView bypassed the DoH path (routing broken) — the page load
        //    failed while the underlying resolution machinery may be fine
        if (isFail(routing) && isFail(web) && !resolveFail) {
            String d = routing.detail.isEmpty() ? "" : " (" + routing.detail + ")";
            return new Cause("routing",
                    "مسیر DoH برای WebView اعمال نشده است",
                    "درخواست‌های WebView از موتور DoH داخلی عبور نکرده و مستقیماً با DNS سیستم ارسال شده‌اند" + d + ".",
                    "اپلیکیشن را کامل ببندید و دوباره باز کنید تا مسیر روتینگ از ابتدا برقرار شود. اگر تکرار شد، گزارش تشخیصی را برای توسعه‌دهنده بفرستید.",
                    true);
        }

        // 3) DNS resolution failed (all providers) — possibly poisoned system DNS
        if (resolveFail) {
            String poison = sys != null && sys.status == St.SUSPECT
                    ? " DNS سیستم هم مشکوک به مسمومیت است." : "";
            return new Cause("dns_failed",
                    "حل نام دامنه (DNS) شکست خورد",
                    "هیچ‌یک از ارائه‌دهندگان DoH پاسخ معتبر ندادند." + poison,
                    "اتصال اینترنت را بررسی کنید. اگر اینترنت برقرار است، اپراتور شما رزولورهای رمزنگاری‌شده را مسدود کرده است؛ گزارش تشخیصی را برای توسعه‌دهنده بفرستید.",
                    true);
        }

        // 4) resolution OK, TCP to every IP failed — operator IP-block territory
        if (isOk(res) && isFail(tcp)) {
            boolean bakedTried = !baked.isEmpty();
            return new Cause("tcp_failed",
                    "اتصال TCP به سرور برقرار نشد",
                    "نام دامنه حل شد اما اتصال TCP به " + (bakedTried ? "IPهای سرور" : "سرور")
                            + " در هر تلاش شکست خورد؛ احتمال مسدودسازی IP توسط اپراتور بالاست.",
                    "به اینترنت دیگری وصل شوید (مثلاً وای‌فای به‌جای دیتا) و دوباره تلاش کنید. اگر با اینترنت دیگر وصل شد، مشکل مسدودسازی اپراتور فعلی است.",
                    true);
        }

        // 5) TLS handshake failed (cert still fine) — classic SNI filtering
        if (isOk(res) && (isOk(tcp) || tcp == null) && isFail(tls) && !isFail(cert)) {
            return new Cause("tls_failed",
                    "دست‌دادن TLS شکست خورد",
                    "اتصال TCP برقرار شد اما پیش از تکمیل ارتباط امن قطع شد؛ الگوی معمول فیلترینگ بر اساس SNI است.",
                    "گزارش تشخیصی را برای توسعه‌دهنده بفرستید؛ در این حالت شبکه، نام دامنه را در کانال رمزنشده می‌بیند و بسته می‌کند.",
                    true);
        }

        // 6) certificate validation failed — MITM or clock skew, never bypassed
        if (isFail(cert)) {
            return new Cause("cert_failed",
                    "اعتبارسنجی گواهی SSL ناموفق بود",
                    "گواهی سرور معتبر نیست یا با نام دامنه تطبیق ندارد" + (tls != null && tls.status == St.SUSPECT
                            ? " (دست‌دادن TLS با اخطار شکست خورده)" : "") + ". اپلیکیشن به‌هیچ‌عنوان گواهی نامعتبر را نمی‌پذیرد.",
                    "تاریخ و ساعت دستگاه را روی «خودکار» بگذارید و دوباره تلاش کنید. اگر درست نشد، گزارش را برای توسعه‌دهنده بفرستید — این نشانهٔ دخالت در کانال است.",
                    true);
        }

        // 7) API answered — HTTP level causes
        if (api != null && api.status == St.FAIL && api.detail != null) {
            String d = api.detail.toLowerCase(Locale.ROOT);
            if (d.contains("http 403")) {
                return new Cause("http_403",
                        "سرور درخواست را رد کرد (HTTP 403)",
                        "اتصال شبکه کامل است اما سرور دسترسی را رد کرده است.",
                        "اپلیکیشن را ببندید و بعد از چند دقیقه دوباره باز کنید؛ اگر تکرار شد، گزارش تشخیصی را بفرستید.",
                        true);
            }
            if (d.contains("http 404")) {
                return new Cause("http_404",
                        "مسیر موردنظر روی سرور نیست (HTTP 404)",
                        "اتصال برقرار است اما مسیر درخواستی وجود ندارد — معمولاً ناسازگاری نسخهٔ اپ با سرور.",
                        "به‌روزرسانی اپلیکیشن را بررسی کنید و گزارش تشخیصی را برای توسعه‌دهنده بفرستید.",
                        true);
            }
            if (d.contains("http 5")) {
                return new Cause("http_5xx",
                        "خطای سمت سرور (HTTP 5xx)",
                        "اتصال برقرار است اما خود سرور با خطا پاسخ داده است.",
                        "چند دقیقه بعد دوباره تلاش کنید؛ اگر ادامه داشت، گزارش تشخیصی را بفرستید.",
                        true);
            }
        }

        // 8) timeouts dominate
        if (mentionsTimeout(tcp) || mentionsTimeout(tls) || mentionsTimeout(api)
                || mentionsTimeout(res)) {
            return new Cause("timeout",
                    "پاسخی در زمان تعیین‌شده دریافت نشد",
                    "اتصال تا مرحلهٔ پیش‌رفته راه افتاده اما پاسخ در مهلت مقرر نرسیده است؛ شبکهٔ فعلی بسیار کند یا آشفته است.",
                    "به اینترنت پایدارتر وصل شوید و دوباره تلاش کنید.",
                    true);
        }

        // 8.5) tunnel-level evidence (v1.0.13 probes) — the ring the previous
        //      diagnostics could not see: the WebView failure with a HEALTHY
        //      direct TLS path means the loopback tunnel itself is being killed
        Item tun = get(items, K_PROXY_TUNNEL);
        Item tunHttps = get(items, K_PROXY_HTTPS);
        if (isFail(tun) && tun.detail != null
                && tun.detail.contains("دست‌دادن TLS داخل تونل قطع شد")) {
            boolean directTlsOk = tls == null || isOk(tls);
            return new Cause("tunnel_killed",
                    "تونل امن داخلی اپ قطع شد (شکل نخستین بستهٔ TLS)",
                    "CONNECT از طریق پراکسی محلی باز شد اما دست‌دادن TLS داخل تونل بسته شد؛"
                            + (directTlsOk
                            ? " در همان لحظه دست‌دادن TLS مستقیم به سرور سالم بوده — یعنی شبکهٔ اپراتور شکل خاص نخستین burst رمزنگاری را می‌بندد، نه خود دامنه را. "
                            : " ")
                            + "نسخهٔ جدید با شکل‌دهی تطبیقی (اول یک‌تکه، سپس تکه‌تکه) این حالت را خودکار دور می‌زند.",
                    "اپلیکیشن را به آخرین نسخه به‌روزرسانی کنید و دوباره تلاش کنید؛ اگر تکرار شد، گزارش تشخیصی را برای توسعه‌دهنده بفرستید.",
                    true);
        }
        if (isOk(tun) && isFail(tunHttps)) {
            return new Cause("tunnel_http",
                    "تونل باز است اما پاسخ HTTP داخل تونل کامل نرسید",
                    "دست‌دادن TLS داخل تونل موفق بود اما دریافت کامل صفحه شکست خورد ("
                            + tunHttps.detail + ").",
                    "چند لحظه بعد دکمهٔ «بررسی مجدد» را بزنید؛ اگر تکرار شد، گزارش تشخیصی را بفرستید.",
                    true);
        }

        // 9) WebView-level failure without a network-level cause
        if (isFail(web)) {
            return new Cause("webview_error",
                    "خطا در بارگذاری داخل WebView",
                    "مراحل شبکه‌ای خطای روشنی نداشتند اما خود WebView بارگذاری را شکست خورد"
                            + (web.detail.isEmpty() ? "." : " (" + web.detail + ")."),
                    "اپلیکیشن را کامل ببندید و دوباره باز کنید؛ اگر تکرار شد، گزارش تشخیصی را برای توسعه‌دهنده بفرستید.",
                    true);
        }

        // 10) honest fallback
        return new Cause("unknown",
                "علت دقیق مشخص نشد",
                "شواهد ثبت‌شده علت قطعی را نشان نمی‌دهند؛ جزئیات فنی را در گزارش ببینید.",
                "دکمهٔ «کپی گزارش تشخیصی» را بزنید و گزارش را برای توسعه‌دهنده بفرستید تا با شواهد واقعی بررسی شود.",
                false);
    }

    // ---- report building (spec §3/§5) ----

    /** One-line text of an item for the report/status list. */
    public static String line(Item it) {
        String lat = it.latencyMs > 0 ? " [" + it.latencyMs + "ms]" : "";
        String det = it.detail.isEmpty() ? "" : " — " + it.detail;
        return it.label + ": " + it.status.fa + det + lat;
    }

    /**
     * Builds the full sanitized report text (Persian, copy-ready).
     * {@code meta} is plain context lines (version, time, device, network
     * class) — put NOTHING sensitive there; it is sanitized anyway.
     */
    public static String buildReport(String version, String meta,
                                     List<Item> items, Cause cause) {
        StringBuilder sb = new StringBuilder(2048);
        sb.append("MiliConfig v").append(version).append(" — گزارش تشخیصی\n");
        if (meta != null && !meta.isEmpty()) sb.append(meta).append('\n');
        sb.append("\n-- وضعیت مراحل --\n");
        for (Item it : items) {
            sb.append(line(it)).append('\n');
        }
        sb.append("\n-- علت احتمالی --\n").append(cause.title).append('\n');
        if (!cause.detail.isEmpty()) sb.append(cause.detail).append('\n');
        sb.append("\n-- پیشنهاد --\n").append(cause.suggestion).append('\n');
        if (!cause.confident) sb.append("(تشخیص قطعی نبود؛ شواهد بالا را بفرستید)\n");
        return sanitize(sb.toString());
    }

    // ---- sanitizer (spec §5 — no tokens/keys/ids/config content) ----

    /**
     * Removes sensitive data from a report line/string: named secrets
     * (clientKey, token, …), URL query strings and long secret-looking
     * blobs. Idempotent.
     */
    public static String sanitize(String s) {
        if (s == null) return "";
        String out = s;
        // URL query strings (ids ride in queries: ?installationId=…&clientKey=…)
        out = out.replaceAll("(\\?|&)[A-Za-z0-9_.-]+=[^\\s'\"<>]*", "$1…");
        // bearer scheme (BEFORE named secrets — the value never survives)
        out = out.replaceAll("(?i)bearer\\s+[^\\s,;\"{}]+", "Bearer [حذف شد]");
        // named secrets: key/token/password/secret/auth + value
        out = out.replaceAll(
                "(?i)(clientKey|installationId|userId|token|password|passwd|secret|authorization|cookie|apiKey|access[-_]?key)(\\s*[:=]\\s*)(\"[^\"]*\"|[^\\s,;\"{}\\]]+)",
                "$1$2[حذف شد]");
        // long hex / base64 blobs (keys, hashes of secrets)
        out = out.replaceAll("[A-Fa-f0-9]{32,}", "[حذف شد]");
        out = out.replaceAll("[A-Za-z0-9+/]{40,}={0,2}", "[حذف شد]");
        return out;
    }
}
