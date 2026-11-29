package ir.miliconfig.selftest;

import ir.miliconfig.app.LocalProxy;

import java.io.IOException;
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

/**
 * JVM self-test: LocalProxy CONNECT behavior end-to-end on the loopback.
 *
 * A local echo target plays the "remote": the CONNECT port check is
 * injectable, so the tests use 127.0.0.1:8443 instead of privileged :443.
 * The resolver is a fake lambda (no network DNS involved).
 */
public class ProxySelfTest {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        // echo target (the "remote" server)
        ServerSocket echo = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        int echoPort = echo.getLocalPort();
        Thread echoThread = new Thread(() -> echoLoop(echo), "EchoTarget");
        echoThread.setDaemon(true);
        echoThread.start();

        Set<String> allow = new HashSet<>(Arrays.asList("example.test", "resolvefail.test"));
        Set<Integer> ports = new HashSet<>(Collections.singletonList(echoPort));

        // ---- case 1: allowlisted host + fake resolver (127.0.0.1) + lax IpGuard ----
        LocalProxy proxy = new LocalProxy();
        int proxyPort = proxy.start(allow,
                host -> host.equals("example.test")
                        ? new InetAddress[]{InetAddress.getByName("127.0.0.1")}
                        : new InetAddress[0], // resolvefail.test → empty (DoH failure)
                true, ports); // allowPrivateForTest=true ONLY for this loopback test

        String hello = tunnelExchange(proxyPort, "example.test", echoPort, "ping-from-client");
        check("tunnel echo roundtrip", "ping-from-client", hello);

        // ---- case 2: non-allowlisted host → 403 ----
        int code2 = connectStatus(proxyPort, "evil.test", echoPort);
        check("non-allowlisted host rejected", 403, code2);

        // ---- case 3: allowlisted host, wrong port → 403 ----
        int code3 = connectStatus(proxyPort, "example.test", 12345);
        check("wrong port rejected", 403, code3);

        // ---- case 4: non-CONNECT request → 403 ----
        int code4 = plainGet(proxyPort);
        check("plain GET rejected", 403, code4);

        // ---- case 5: strict IpGuard — resolver returns a private IP → 403 ----
        LocalProxy strictProxy = new LocalProxy();
        int strictPort = strictProxy.start(allow,
                host -> new InetAddress[]{InetAddress.getByName("192.168.1.5")},
                false, ports); // allowPrivateForTest=false (production behavior)
        int code5 = connectStatus(strictPort, "example.test", echoPort);
        check("private IP rejected by IpGuard", 403, code5);
        strictProxy.stop();

        // ---- case 6: allowlisted host whose resolution fails → 502 (no system-DNS fallback) ----
        int code6 = connectStatus(proxyPort, "resolvefail.test", echoPort);
        check("resolver failure → 502", 502, code6);

        // counters sanity (5 connections hit the first proxy: cases 1,2,3,4,6)
        check("accepted >= 5", true, proxy.getAcceptedCount() >= 5);
        check("rejected >= 4", true, proxy.getRejectedCount() >= 4);
        check("tunneled == 1", 1L, proxy.getTunneledCount());

        // ---- case 7: TLS-like burst roundtrips intact through the fragmentation pump ----
        byte[] tlsBurst = ClientHelloBuilder.build("miliconfigpro-6pp.pages.dev");
        byte[] echoed = tunnelExchangeBytes(proxyPort, "example.test", echoPort, tlsBurst);
        check("TLS-like burst roundtrip exact", true, Arrays.equals(tlsBurst, echoed));

        proxy.stop();
        echo.close();

        // after stop: the server socket must refuse new connections
        int code7 = connectStatus(proxyPort, "example.test", echoPort);
        check("after stop: connection refused", -1, code7);

        if (failures > 0) {
            System.out.println("ProxySelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("ProxySelfTest: all assertions passed");
    }

    // ---- helpers ----

    /** CONNECT → 200 → write payload → read it back from the echo target. */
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
            if (!status.startsWith("HTTP/1.1 200")) {
                fail("expected 200, got: " + status);
                return null;
            }
            drainToBlankLine(in); // headers of "200 Connection established" end with CRLFCRLF
            // echo target receives the payload and sends it back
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

    /** CONNECT → 200 → write payload → read it back from the echo target (binary, ordered). */
    private static byte[] tunnelExchangeBytes(int proxyPort, String host, int port,
                                              byte[] payload) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), proxyPort), 3000);
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = readStatusLine(in);
            if (!status.startsWith("HTTP/1.1 200")) {
                fail("expected 200, got: " + status);
                return new byte[0];
            }
            drainToBlankLine(in);
            out.write(payload);
            out.flush();
            byte[] buf = new byte[payload.length];
            int got = 0;
            while (got < buf.length) {
                int n = in.read(buf, got, buf.length - got);
                if (n < 0) break;
                got += n;
            }
            return Arrays.copyOf(buf, got);
        }
    }

    /** Returns the HTTP status code of the CONNECT response, or -1 on refusal. */
    private static int connectStatus(int proxyPort, String host, int port) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), proxyPort), 3000);
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write(("CONNECT " + host + ":" + port + " HTTP/1.1\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = readStatusLine(in);
            return Integer.parseInt(status.split(" ")[1]);
        } catch (java.net.ConnectException | java.net.SocketTimeoutException refused) {
            return -1; // server gone — connection refused
        }
    }

    private static int plainGet(int proxyPort) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), proxyPort), 3000);
            s.setSoTimeout(5000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            out.write("GET / HTTP/1.1\r\nHost: example.test\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = readStatusLine(in);
            return Integer.parseInt(status.split(" ")[1]);
        }
    }

    /** Reads just the first status line of the proxy response. */
    private static String readStatusLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        int prev = -1, c;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') break;
            if (prev >= 0) line.append((char) prev);
            prev = c;
        }
        if (prev >= 0 && prev != '\r') line.append((char) prev);
        return line.toString();
    }

    /** Consumes response header lines until the blank CRLFCRLF terminator. */
    private static void drainToBlankLine(InputStream in) throws IOException {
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

    /** Accepts connections; echoes every byte back until EOF. */
    private static void echoLoop(ServerSocket server) {
        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException e) {
                return; // closed
            }
        }
    }

    private static void check(String name, Object expected, Object actual) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            System.out.println("  ok  " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name + ": expected " + expected + " got " + actual);
        }
    }

    private static void check(String name, long expected, long actual) {
        check(name, (Object) expected, (Object) actual);
    }

    private static void fail(String msg) {
        failures++;
        System.out.println("  FAIL " + msg);
    }
}
