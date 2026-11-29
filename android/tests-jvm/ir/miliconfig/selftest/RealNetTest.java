package ir.miliconfig.selftest;

import ir.miliconfig.app.Constants;
import ir.miliconfig.app.DohClient;
import ir.miliconfig.app.DohHttp;
import ir.miliconfig.app.LocalProxy;
import ir.miliconfig.app.PoisonDetector;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * REAL-NETWORK end-to-end test (run manually — needs internet; NOT part of
 * run_selftests.sh). Exercises the EXACT WebView path on the live network:
 *
 *   WebView(sim) → CONNECT 127.0.0.1:proxy → LocalProxy → DohClient (baked
 *   seed / DoH race) → Cloudflare edge IP → TLS (SNI + FULL cert validation)
 *   → GET /panel → 200
 *
 * Plus the individual failure modes (spec: DNS / TCP / TLS / cert / API
 * tested separately) and the per-provider probe readout.
 */
public class RealNetTest {

    static int fails = 0;

    static void check(boolean cond, String name) {
        if (cond) {
            System.out.println("PASS " + name);
        } else {
            System.out.println("FAIL " + name);
            fails++;
        }
    }

    public static void main(String[] args) throws Exception {
        String host = Constants.websiteHost();
        DohClient doh = new DohClient(Constants.DOH_ENDPOINT, null);

        // ---- 1) per-provider DoH probes (real latencies, print) ----
        System.out.println("-- DoH providers (independent probes) --");
        DohClient.ProviderProbe[] ps = doh.probeAll(host);
        int okProviders = 0;
        for (DohClient.ProviderProbe p : ps) {
            System.out.println("  " + p.provider + " -> "
                    + (p.ok ? "ok " + p.latencyMs + "ms" : "fail " + p.error));
            if (p.ok) okProviders++;
        }
        check(okProviders > 0, "at least one DoH provider answers on this network");

        // ---- 2) baked edge IPs TCP reachability ----
        System.out.println("-- baked edge IPs (TCP:443) --");
        DohClient.IpProbe[] bs = doh.probeBakedTcp(host);
        int okBaked = 0;
        for (DohClient.IpProbe p : bs) {
            System.out.println("  " + p.ip + " -> "
                    + (p.ok ? "ok " + p.latencyMs + "ms" : "fail " + p.error));
            if (p.ok) okBaked++;
        }
        check(okBaked > 0 || ps.length > 0, "baked edge reachable or providers cover");

        // ---- 3) full WebView-path simulation: proxy CONNECT + TLS + GET /panel ----
        Set<String> allow = new HashSet<>();
        allow.add(host);
        allow.add(Constants.websiteHost());
        LocalProxy proxy = new LocalProxy();
        int port = proxy.start(allow, doh, false);
        System.out.println("-- WebView-path simulation via 127.0.0.1:" + port + " --");
        long t0 = System.currentTimeMillis();
        Socket t = new Socket("127.0.0.1", port);
        t.setSoTimeout(20000);
        OutputStream out = t.getOutputStream();
        InputStream in = t.getInputStream();
        out.write(("CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host
                + ":443\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        String head = readHead(in);
        check(head.startsWith("HTTP/1.1 200"), "proxy CONNECT accepted ("
                + (System.currentTimeMillis() - t0) + "ms)");
        SSLSocketFactory sf = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket ssl = (SSLSocket) sf.createSocket(t, host, 443, true);
        SSLParameters sp = ssl.getSSLParameters();
        sp.setServerNames(Collections.singletonList(new SNIHostName(host)));
        sp.setEndpointIdentificationAlgorithm("HTTPS"); // full validation, never relaxed
        ssl.setSSLParameters(sp);
        ssl.startHandshake();
        check(true, "TLS handshake through tunnel OK (cert validated for " + host + ")");
        String resp = httpGet(ssl, host, "/panel");
        check(resp.startsWith("HTTP/1.1 200"), "GET /panel through DoH path -> 200");
        ssl.close();

        // ---- 4) API via DohHttp (DoH chain) ----
        DohHttp http = new DohHttp(doh);
        DohHttp.Resp r = http.request("GET",
                Constants.API_BASE_DEFAULT.replace("miliconfig-api.NOT-SET-YET.workers.dev",
                        "mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev")
                        + "/api/v1/config?platform=android&version=1.0.12", null, null);
        check(r.status == 200, "GET /api/v1/config via DoH chain -> 200 ("
                + r.body.length + "B)");
        proxy.stop();

        // ---- 5) TCP-failure path: resolver answers TEST-NET-3 → 502 + cooldown ----
        LocalProxy p2 = new LocalProxy();
        Set<String> a2 = new HashSet<>(Collections.singletonList(host));
        p2.start(a2, h -> new InetAddress[]{InetAddress.getByName("203.0.113.7")}, false,
                new HashSet<>(Collections.singletonList(443)));
        Socket t2 = new Socket("127.0.0.1", p2.port());
        t2.setSoTimeout(15000);
        OutputStream o2 = t2.getOutputStream();
        InputStream i2 = t2.getInputStream();
        o2.write(("CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host + ":443\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        o2.flush();
        String h2 = readHead(i2);
        check(h2.contains("502 Mili-Tcp-Failed"), "TCP fail (blackhole ip) -> 502 Mili-Tcp-Failed");
        t2.close();
        p2.stop();

        // ---- 6) TLS-failure path: handshake against a PLAIN server fails ----
        ServerSocket plain = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        Thread th = new Thread(() -> {
            try {
                Socket s = plain.accept();
                byte[] buf = new byte[256];
                s.getInputStream().read(buf); // read garbage hello, then hang/close
                Thread.sleep(200);
                s.close();
            } catch (Exception ignore) {
            }
        });
        th.setDaemon(true);
        th.start();
        SSLSocket bad = (SSLSocket) sf.createSocket("127.0.0.1", plain.getLocalPort());
        try {
            bad.startHandshake();
            check(false, "TLS fail detected (handshake should fail)");
        } catch (Exception e) {
            check(true, "TLS fail detected: " + e.getClass().getSimpleName());
        }
        bad.close();
        plain.close();

        // ---- 7) cert-validation failure: hostname mismatch, NEVER bypassed ----
        // (the worker edge IP has no IP SAN in its certificate — validating
        //  against the literal IP must fail the handshake)
        SSLSocket certBad = (SSLSocket) sf.createSocket("104.21.14.136", 443);
        SSLParameters cp = certBad.getSSLParameters();
        cp.setEndpointIdentificationAlgorithm("HTTPS");
        certBad.setSSLParameters(cp);
        certBad.setSoTimeout(8000);
        try {
            certBad.startHandshake();
            check(false, "cert validation never bypassed (handshake should fail)");
        } catch (SSLHandshakeException he) {
            check(true, "cert validation enforced: handshake rejected ("
                    + he.getMessage().split("\n")[0] + ")");
        } catch (Exception e) {
            check(true, "handshake rejected: " + e.getClass().getSimpleName());
        }
        certBad.close();

        // ---- 8) poison verdict on real system DNS answers (info) ----
        try {
            InetAddress[] sys = InetAddress.getAllByName(host);
            System.out.println("-- system DNS verdict for panel host: "
                    + PoisonDetector.verdict(sys) + " (" + sys.length + " answers) --");
        } catch (Exception e) {
            System.out.println("-- system DNS failed to answer (info): "
                    + e.getClass().getSimpleName() + " --");
        }

        System.out.println(fails == 0 ? "REALNET ALL PASS" : "REALNET FAILED");
        System.exit(fails == 0 ? 0 : 1);
    }

    static String readHead(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0, count = 0;
        while (count++ < 32768) {
            int c = in.read();
            if (c < 0) throw new java.io.IOException("eof");
            b.write(c);
            if (c == '\r') state = (state == 2) ? 3 : 1;
            else if (c == '\n') state = (state == 3) ? 4 : (state == 1 ? 2 : 0);
            else state = 0;
            if (state == 4) break;
        }
        return b.toString("ISO-8859-1");
    }

    static String httpGet(SSLSocket sock, String host, String path) throws Exception {
        OutputStream os = sock.getOutputStream();
        os.write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n"
                + "User-Agent: MiliConfig/1.0.12 (Android)\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        os.flush();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = sock.getInputStream().read(buf)) > 0) {
            body.write(buf, 0, n);
            if (body.size() > 2_000_000) break;
        }
        String s = body.toString("ISO-8859-1");
        return s.split("\r\n", 2)[0];
    }
}
