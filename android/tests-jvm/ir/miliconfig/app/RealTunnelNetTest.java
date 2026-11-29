package ir.miliconfig.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * REAL-network test (v1.0.13): the FULL WebView path against the live worker —
 * DohClient (baked IPs) → LocalProxy CONNECT → TLS handshake INSIDE the tunnel
 * (exactly what the WebView does, including the adaptive first-burst shaping)
 * → complete HTTPS GET of /panel through the tunnel.
 *
 * PASS criteria: CONNECT 200 + TLS handshake inside the tunnel + HTTP 200 with
 * a real HTML body. This is the exact ring that failed (-6) on the user's
 * device in v1.0.12.
 */
public final class RealTunnelNetTest {

    public static void main(String[] args) throws Exception {
        String host = Constants.websiteHost(); // mili.sacs…workers.dev
        System.out.println("target: https://" + host + "/panel");

        DohClient doh = new DohClient(Constants.DOH_ENDPOINT, null);
        LocalProxy proxy = new LocalProxy();
        int port = proxy.start(new HashSet<>(Collections.singletonList(host)), doh, false);
        System.out.println("loopback proxy on 127.0.0.1:" + port);

        int failures = 0;

        // ---- 1) resolve through the app engine (must hit the baked cache) ----
        InetAddress[] ips = doh.resolve(host);
        System.out.println("resolve: " + ips.length + " ip(s) " + Arrays.toString(ips));
        if (ips.length == 0) {
            System.out.println("FAIL resolve");
            System.exit(1);
        }

        // ---- 2) CONNECT through the loopback proxy ----
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        s.setSoTimeout(10000);
        OutputStream os = s.getOutputStream();
        os.write(("CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host + "\r\n\r\n")
                .getBytes("ISO-8859-1"));
        os.flush();
        String head = readAsciiHead(s.getInputStream());
        System.out.println("proxy answer: " + head.split("\r\n", 2)[0]);
        if (!head.startsWith("HTTP/1.1 200") && !head.startsWith("HTTP/1.0 200")) {
            System.out.println("FAIL connect (tunnel refused)");
            System.exit(1);
        }

        // ---- 3) TLS handshake INSIDE the tunnel (WebView-exact) ----
        SSLSocket tls = null;
        try {
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            tls = (SSLSocket) f.createSocket(s, host, 443, true);
            SSLParameters p = tls.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(host)));
            p.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(p);
            tls.setSoTimeout(10000);
            long t0 = System.currentTimeMillis();
            tls.startHandshake();
            System.out.println("tls-in-tunnel: OK (" + (System.currentTimeMillis() - t0) + "ms"
                    + ", protocol=" + tls.getSession().getProtocol() + ")");
        } catch (SSLHandshakeException he) {
            System.out.println("FAIL tls-in-tunnel: " + he.getMessage());
            System.exit(1);
        }

        // ---- 4) full HTTPS GET of /panel THROUGH the tunnel ----
        try {
            TlsHttp.Resp r = TlsHttp.exchangeOver(tls, host, "/panel", "text/html,*/*");
            String ct = r.status == 200 && r.body.length > 64 ? "real body" : "bad body";
            boolean ok = r.status == 200 && r.body.length > 64
                    && new String(r.body, 0, Math.min(64, r.body.length), "UTF-8").contains("<");
            System.out.println("https-in-tunnel: HTTP " + r.status + " " + r.body.length
                    + "B → " + (ok ? "OK (html)" : ct));
            if (!ok) failures++;
        } catch (Exception e) {
            System.out.println("FAIL https-in-tunnel: " + e);
            failures++;
        }

        // ---- 5) second tunnel on the same proxy (shape-memory path) ----
        try {
            Socket s2 = new Socket();
            s2.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            s2.setSoTimeout(10000);
            OutputStream o2 = s2.getOutputStream();
            o2.write(("CONNECT " + host + ":443 HTTP/1.1\r\nHost: " + host + "\r\n\r\n")
                    .getBytes("ISO-8859-1"));
            o2.flush();
            String h2 = readAsciiHead(s2.getInputStream());
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket t2 = (SSLSocket) f.createSocket(s2, host, 443, true);
            SSLParameters p2 = t2.getSSLParameters();
            p2.setServerNames(Collections.singletonList(new SNIHostName(host)));
            p2.setEndpointIdentificationAlgorithm("HTTPS");
            t2.setSSLParameters(p2);
            t2.setSoTimeout(10000);
            t2.startHandshake();
            TlsHttp.Resp r2 = TlsHttp.exchangeOver(t2, host,
                    "/api/v1/health", "application/json");
            System.out.println("second tunnel: HTTP " + r2.status + " "
                    + new String(r2.body, 0, Math.min(80, r2.body.length), "UTF-8"));
            if (r2.status != 200) failures++;
        } catch (Exception e) {
            System.out.println("FAIL second tunnel: " + e);
            failures++;
        }

        proxy.stop();
        System.out.println(failures == 0
                ? "REAL TUNNEL TEST PASS — the full WebView path works end-to-end"
                : "REAL TUNNEL TEST FAILED (" + failures + ")");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static String readAsciiHead(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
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
}
