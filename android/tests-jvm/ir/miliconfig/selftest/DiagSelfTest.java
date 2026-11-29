package ir.miliconfig.selftest;

import ir.miliconfig.app.Diag;

import java.util.ArrayList;
import java.util.List;

/**
 * Diag — cause classification must separate DNS / TCP / TLS / cert / HTTP /
 * timeout / WebView causes in the spec's precedence, stay honest when
 * evidence is insufficient, and the report sanitizer must strip every
 * secret-looking value.
 */
public class DiagSelfTest {

    static int fails = 0;

    static void check(boolean cond, String name) {
        if (cond) {
            System.out.println("PASS " + name);
        } else {
            System.out.println("FAIL " + name);
            fails++;
        }
    }

    static Diag.Item it(String key, String label, Diag.St st, String detail) {
        return new Diag.Item(key, label, st, detail, 100);
    }

    static final String L_INTERNET = "اینترنت دستگاه";
    static final String L_RESOLVE = "حل نام دامنه (DoH)";
    static final String L_TCP = "اتصال TCP به سرور";
    static final String L_TLS = "دست‌دادن TLS";
    static final String L_CERT = "اعتبارسنجی گواهی SSL";
    static final String L_API = "پاسخ API کانفیگ";
    static final String L_WEBVIEW = "بارگذاری WebView";
    static final String L_ROUTING = "مسیر DoH برای WebView";

    public static void main(String[] args) {
        // 1) no internet wins everything
        List<Diag.Item> l = new ArrayList<>();
        Diag.put(l, it(Diag.K_INTERNET, L_INTERNET, Diag.St.FAIL, ""));
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.FAIL, "x"));
        check(Diag.classify(l).key.equals("internet"), "cause internet");

        // 2) routing broken + webview failed while resolution machinery is fine
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_INTERNET, L_INTERNET, Diag.St.OK, ""));
        Diag.put(l, it(Diag.K_ROUTING, L_ROUTING, Diag.St.FAIL, "override not applied"));
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.OK, "2 ip"));
        Diag.put(l, it(Diag.K_TCP, L_TCP, Diag.St.OK, "1.2.3.4"));
        Diag.put(l, it(Diag.K_WEBVIEW, L_WEBVIEW, Diag.St.FAIL, "net::ERR_CONNECTION_REFUSED"));
        check(Diag.classify(l).key.equals("routing"), "cause routing");

        // 3) all DoH providers dead → dns_failed (poisoned system DNS noted)
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_INTERNET, L_INTERNET, Diag.St.OK, ""));
        Diag.put(l, it(Diag.K_DOH_PREFIX + "adguard", "DoH آدگارد", Diag.St.FAIL, "DoT failed"));
        Diag.put(l, it(Diag.K_DOH_PREFIX + "cloudflare", "DoH کلادفلر", Diag.St.FAIL, "timeout"));
        Diag.put(l, it(Diag.K_DOH_PREFIX + "google", "DoH گوگل", Diag.St.FAIL, "timeout"));
        Diag.put(l, it(Diag.K_DOH_PREFIX + "quad9", "DoH کواد9", Diag.St.FAIL, "timeout"));
        Diag.put(l, it(Diag.K_SYSTEM_DNS, "DNS سیستم", Diag.St.SUSPECT, "باقات نامعتبر"));
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.FAIL, "system dns poisoned"));
        check(Diag.classify(l).key.equals("dns_failed"), "cause dns_failed");

        // 4) resolution ok, TCP to every IP failed
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_INTERNET, L_INTERNET, Diag.St.OK, ""));
        Diag.put(l, it(Diag.K_DOH_PREFIX + "cloudflare", "DoH کلادفلر", Diag.St.OK, ""));
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.OK, "2 ip"));
        Diag.put(l, it(Diag.K_TCP, L_TCP, Diag.St.FAIL, "1.2.3.4 — ConnectException"));
        check(Diag.classify(l).key.equals("tcp_failed"), "cause tcp_failed");

        // 5) TCP ok, TLS handshake failed (cert not implicated)
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.OK, "1 ip"));
        Diag.put(l, it(Diag.K_TCP, L_TCP, Diag.St.OK, "1.2.3.4"));
        Diag.put(l, it(Diag.K_TLS, L_TLS, Diag.St.FAIL, "handshake alert"));
        check(Diag.classify(l).key.equals("tls_failed"), "cause tls_failed");

        // 6) certificate failure
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_TLS, L_TLS, Diag.St.FAIL, "با اخطار گواهی شکست خورد"));
        Diag.put(l, it(Diag.K_CERT, L_CERT, Diag.St.FAIL, "ناهم‌نام"));
        check(Diag.classify(l).key.equals("cert_failed"), "cause cert_failed");

        // 7) HTTP codes separate
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_API, L_API, Diag.St.FAIL, "HTTP 403"));
        check(Diag.classify(l).key.equals("http_403"), "cause 403");
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_API, L_API, Diag.St.FAIL, "HTTP 404"));
        check(Diag.classify(l).key.equals("http_404"), "cause 404");
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_API, L_API, Diag.St.FAIL, "HTTP 502"));
        check(Diag.classify(l).key.equals("http_5xx"), "cause 5xx");

        // 8) timeout dominance
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.OK, "2 ip"));
        Diag.put(l, it(Diag.K_TCP, L_TCP, Diag.St.OK, "1.2.3.4"));
        Diag.put(l, it(Diag.K_TLS, L_TLS, Diag.St.OK, ""));
        Diag.put(l, it(Diag.K_API, L_API, Diag.St.FAIL, "read timed out"));
        check(Diag.classify(l).key.equals("timeout"), "cause timeout");

        // 9) webview error without network cause
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_INTERNET, L_INTERNET, Diag.St.OK, ""));
        Diag.put(l, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.OK, "1 ip"));
        Diag.put(l, it(Diag.K_WEBVIEW, L_WEBVIEW, Diag.St.FAIL, "renderer crash"));
        check(Diag.classify(l).key.equals("webview_error"), "cause webview");

        // 10) honest unknown
        l = new ArrayList<>();
        Diag.put(l, it(Diag.K_INTERNET, L_INTERNET, Diag.St.OK, ""));
        Diag.Cause c = Diag.classify(l);
        check(c.key.equals("unknown") && !c.confident, "cause unknown honest");

        // sanitizer
        String s = "POST body clientKey=AbCdEf123456 installationId=uuid-1 "
                + "https://api.example.com/v1/x?installationId=999&ok=1 "
                + "deadbeefdeadbeefdeadbeefdeadbeef00 Authorization: Bearer zz-secret-token";
        String clean = Diag.sanitize(s);
        check(!clean.contains("AbCdEf123456"), "sanitize clientKey");
        check(!clean.contains("999"), "sanitize query id");
        check(!clean.contains("deadbeef"), "sanitize hex blob");
        check(!clean.contains("zz-secret-token"), "sanitize bearer");
        check(clean.contains("/v1/x?…"), "sanitize keeps path");

        // report build: labels + cause present, secrets scrubbed
        List<Diag.Item> rep = new ArrayList<>();
        Diag.put(rep, it(Diag.K_INTERNET, L_INTERNET, Diag.St.OK, "وای‌فای"));
        Diag.put(rep, it(Diag.K_RESOLVE, L_RESOLVE, Diag.St.FAIL, "clientKey=TOPSECRET"));
        String report = Diag.buildReport("1.0.12", "زمان: x", rep,
                Diag.classify(rep));
        check(report.contains("اینترنت دستگاه"), "report has labels");
        check(report.contains("علت احتمالی"), "report has cause section");
        check(!report.contains("TOPSECRET"), "report scrubbed");

        if (fails == 0) System.out.println("DiagSelfTest ALL PASS");
        System.exit(fails == 0 ? 0 : 1);
    }
}
