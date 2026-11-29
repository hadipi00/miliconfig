package ir.miliconfig.app;

import ir.miliconfig.selftest.ClientHelloBuilder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * JVM self-test for the v1.0.13 ADAPTIVE first-burst shaping in LocalProxy.
 *
 * Two synthetic "DPI" targets play the remote server:
 *  - PlainKill: closes the connection immediately when the first burst arrives
 *    in ONE segment (the v1.0.12-mandatory shape), answers when it arrives in
 *    TWO segments (split) → the proxy must transparently retry fragmented.
 *  - SplitKill: the exact opposite (the field-reported network: fragmentation
 *    hostile) → the proxy must serve plain-first with NO retry.
 *
 * Segment counting on the target side: the split shape writes two segments
 * 50ms apart, so a short window read returns one chunk for plain and two for
 * split (TCP_NODELAY is on at both ends).
 */
public class ProxyHelloShapingSelfTest {

    private static int failures = 0;

    private static void check(String name, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        System.out.println((ok ? "PASS " : "FAIL ") + name
                + (ok ? "" : " — expected=" + expected + " actual=" + actual));
        if (!ok) failures++;
    }

    /** Target behavior: kill one shape, serve the other with a fixed reply. */
    interface ShapePolicy {
        boolean acceptSingleSegment();
    }

    public static void main(String[] args) throws Exception {
        LocalProxy.resetHelloModes();
        byte[] hello = ClientHelloBuilder.build("panel.example.test");

        // ---- case 1: plain killed, split served → transparent replay ----
        ServerSocket s1 = target(new byte[]{ 'H', 'E', 'L', 'L', 'O' }, false, true);
        String r1 = runProxy("plainkill.test", s1.getLocalPort(), hello);
        check("plain-kill → split replay delivers reply", "HELLO", r1);

        // the host's shape memory must now be "split": a fresh connection also works
        String r1b = runProxy("plainkill.test", s1.getLocalPort(), hello);
        check("shape memory (split) — second connection works", "HELLO", r1b);

        // ---- case 2: split killed, plain served (field-reported signature) ----
        LocalProxy.resetHelloModes();
        ServerSocket s2 = target(new byte[]{ 'O', 'K', '2' }, true, false);
        long t2 = System.currentTimeMillis();
        String r2 = runProxy("splitkill.test", s2.getLocalPort(), hello);
        check("split-kill → plain-first delivers reply without retry", "OK2", r2);
        check("plain-first needed no retry round (<1.5s)",
                true, System.currentTimeMillis() - t2 < 1500);

        // ---- case 3: both shapes killed → tunnel closes, no reply ----
        LocalProxy.resetHelloModes();
        ServerSocket s3 = target(new byte[0], false, false);
        String r3 = runProxy("killall.test", s3.getLocalPort(), hello);
        check("both shapes killed → no reply (closed)", null, r3);

        System.out.println(failures == 0 ? "ALL SHAPING TESTS PASS" : "SHAPING TESTS FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * Starts a synthetic DPI target: for every accepted connection it reads the
     * first burst segments inside a window and applies the policy:
     * accepts single-segment (plain) and/or two-segment (split) bursts; killed
     * shapes are closed without any reply; accepted shapes get {@code reply}.
     */
    private static ServerSocket target(byte[] reply, boolean acceptPlain,
                                       boolean acceptSplit) throws Exception {
        ServerSocket ss = new ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"));
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Socket c = ss.accept();
                    serve(c, reply, acceptPlain, acceptSplit);
                } catch (Exception e) {
                    return;
                }
            }
        }, "DpiTarget");
        t.setDaemon(true);
        t.start();
        return ss;
    }

    private static void serve(Socket c, byte[] reply, boolean acceptPlain,
                              boolean acceptSplit) {
        try {
            c.setSoTimeout(2000);
            InputStream in = c.getInputStream();
            ByteArrayOutputStream burst = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n = in.read(buf); // first segment (blocks up to 2s)
            if (n <= 0) {
                c.close();
                return;
            }
            burst.write(buf, 0, n);
            int segments = 1;
            // short window for the second fragment of a split burst
            c.setSoTimeout(300);
            try {
                int m = in.read(buf);
                if (m > 0) {
                    segments = 2;
                    burst.write(buf, 0, m);
                }
            } catch (SocketTimeoutException quiet) {
                // no second fragment → single-segment (plain) shape
            }
            boolean accepted = segments == 1 ? acceptPlain : acceptSplit;
            if (accepted && burst.size() > 0) {
                OutputStream out = c.getOutputStream();
                out.write(reply);
                out.flush();
            }
            Thread.sleep(150); // let the peer observe the outcome before close
            c.close();
        } catch (Exception ignore) {
            try {
                c.close();
            } catch (Exception ignore2) {
            }
        }
    }

    /** Starts a LocalProxy for one host→port, sends CONNECT + hello, reads reply. */
    private static String runProxy(String host, int targetPort, byte[] hello) throws Exception {
        Set<String> allow = new HashSet<>(Collections.singletonList(host));
        Set<Integer> ports = new HashSet<>(Collections.singletonList(targetPort));
        LocalProxy proxy = new LocalProxy();
        int port = proxy.start(allow,
                h -> {
                    try {
                        return new InetAddress[]{InetAddress.getByName("127.0.0.1")};
                    } catch (Exception e) {
                        return new InetAddress[0];
                    }
                },
                true, ports); // loopback test only
        try (Socket c = new Socket()) {
            c.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            c.setTcpNoDelay(true);
            c.setSoTimeout(8000);
            OutputStream os = c.getOutputStream();
            os.write(("CONNECT " + host + ":" + targetPort
                    + " HTTP/1.1\r\nHost: " + host + "\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            os.flush();
            // read the 200 head
            String head = readAsciiHead(c.getInputStream());
            if (!head.startsWith("HTTP/1.1 200") && !head.startsWith("HTTP/1.0 200")) {
                return "connect-rejected";
            }
            os.write(hello);
            os.flush();
            // read whatever the target answered (or nothing when killed)
            byte[] buf = new byte[4096];
            int n;
            try {
                n = c.getInputStream().read(buf);
            } catch (SocketTimeoutException te) {
                n = -1;
            } catch (IOException closed) {
                n = -1;
            }
            if (n <= 0) return null;
            return new String(Arrays.copyOf(buf, n),
                    java.nio.charset.StandardCharsets.ISO_8859_1);
        } finally {
            proxy.stop();
        }
    }

    private static String readAsciiHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0, count = 0;
        while (count++ < 32768) {
            int x = in.read();
            if (x < 0) break;
            b.write(x);
            if (x == '\r') state = (state == 2) ? 3 : 1;
            else if (x == '\n') state = (state == 3) ? 4 : (state == 1 ? 2 : 0);
            else state = 0;
            if (state == 4) break;
        }
        return b.toString("ISO-8859-1");
    }
}
