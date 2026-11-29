package ir.miliconfig.selftest;

import ir.miliconfig.app.LocalProxy;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * JVM self-test: network cut → recovery semantics of LocalProxy (the exact
 * "قطع/وصل اینترنت" scenario). A mutable fake resolver plays the network:
 *
 *   phase DOWN   — resolver throws (radio off / airplane mode / DoH dead)
 *                  → CONNECT must answer 502 and NEVER touch a system resolver
 *   phase UP     — resolver answers again (network back)
 *                  → CONNECT tunnels immediately, with no app restart
 *
 * Two down/up cycles run to prove repeatable recovery.
 */
public class ProxyRecoverySelfTest {

    private static int failures = 0;

    private static void check(String label, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        System.out.println((ok ? "  ok  " : "  FAIL ") + label
                + (ok ? "" : "  (expected=" + expected + " actual=" + actual + ")"));
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        ServerSocket echo = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        int echoPort = echo.getLocalPort();
        Thread t = new Thread(() -> echoLoop(echo), "EchoTarget");
        t.setDaemon(true);
        t.start();

        AtomicBoolean networkUp = new AtomicBoolean(false);
        AtomicInteger resolveCalls = new AtomicInteger();

        Set<String> allow = new HashSet<>(Arrays.asList("example.test"));
        Set<Integer> ports = new HashSet<>(Collections.singletonList(echoPort));

        LocalProxy proxy = new LocalProxy();
        int proxyPort = proxy.start(allow, host -> {
            resolveCalls.incrementAndGet();
            if (!networkUp.get()) {
                throw new java.io.IOException("simulated: network down / DoH unreachable");
            }
            return new InetAddress[]{InetAddress.getByName("127.0.0.1")};
        }, true, ports);

        // cycle 1
        int c1 = connectStatus(proxyPort, "example.test", echoPort);
        check("cycle1 DOWN → 502 (fail closed, no leak)", 502, c1);
        long rejectedBefore = proxy.getRejectedCount();

        networkUp.set(true); // "network reconnected"
        String hello = tunnelExchange(proxyPort, "example.test", echoPort, "after-recovery-1");
        check("cycle1 UP → tunnel roundtrip", "after-recovery-1", hello);

        // cycle 2 (network drops again, comes back again)
        networkUp.set(false);
        int c2 = connectStatus(proxyPort, "example.test", echoPort);
        check("cycle2 DOWN → 502 again", 502, c2);

        networkUp.set(true);
        String hello2 = tunnelExchange(proxyPort, "example.test", echoPort, "after-recovery-2");
        check("cycle2 UP → tunnel roundtrip", "after-recovery-2", hello2);

        // during the UP phase every resolution went through the injected DoH path
        // (no system-resolver call is possible in this harness: resolve() is the
        // ONLY name path in LocalProxy by design — verified in ProxySelfTest case 6)
        check("resolver invoked on every CONNECT", true, resolveCalls.get() >= 4);
        check("rejected counter grew", true, proxy.getRejectedCount() > rejectedBefore);

        proxy.stop();
        echo.close();

        if (failures > 0) {
            System.out.println("ProxyRecoverySelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("ProxyRecoverySelfTest: all assertions passed");
    }

    // ---- helpers (minimal copies of ProxySelfTest utilities) ----

    private static int connectStatus(int proxyPort, String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), proxyPort), 3000);
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            out.write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = readStatusLine(s.getInputStream());
            if (status == null) return -1;
            String[] parts = status.split(" ");
            return parts.length > 1 ? Integer.parseInt(parts[1]) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static String tunnelExchange(int proxyPort, String host, int port,
                                         String payload) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), proxyPort), 3000);
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = readStatusLine(in);
            if (status == null || !status.startsWith("HTTP/1.1 200")) {
                fail("expected 200, got: " + status);
                return null;
            }
            drainToBlankLine(in);
            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.flush();
            byte[] buf = new byte[payload.length()];
            int got = 0;
            while (got < buf.length) {
                int n = in.read(buf, got, buf.length - got);
                if (n < 0) break;
                got += n;
            }
            return new String(buf, 0, got, StandardCharsets.UTF_8);
        }
    }

    private static String readStatusLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int prev = -1;
        int c;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') break;
            if (c != '\r' && c != '\n') sb.append((char) c);
            prev = c;
            if (sb.length() > 200) break;
        }
        String line = sb.toString();
        return line.isEmpty() ? null : line;
    }

    private static void drainToBlankLine(InputStream in) throws Exception {
        StringBuilder line = new StringBuilder();
        int prev = -1, c;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') {
                if (line.length() == 0) return; // blank line → headers done
                line.setLength(0);
                prev = -1;
                continue;
            }
            if (prev >= 0) line.append((char) prev);
            prev = c;
        }
    }

    private static void fail(String msg) {
        System.out.println("  FAIL " + msg);
        failures++;
    }

    private static void echoLoop(ServerSocket server) {
        while (true) {
            try (Socket s = server.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (Exception e) {
                // connection closed — keep accepting
            }
        }
    }
}
