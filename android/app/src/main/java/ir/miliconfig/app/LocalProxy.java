package ir.miliconfig.app;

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
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-app loopback HTTP CONNECT proxy for THIS app's WebView traffic only —
 * it never touches system-wide network settings and needs no permissions
 * (PURE, no android imports; JVM-testable).
 *
 * The WebView is pointed at 127.0.0.1:<port> via androidx.webkit ProxyConfig.
 * For every CONNECT the proxy:
 *   1. allowlist check  — host must be an approved domain (exact or subdomain)
 *   2. port check       — CONNECT :443 only
 *   3. DoH resolve      — ONLY via the pinned DoH client (owner policy); there
 *                         is NO system-resolver fallback (a tampered network's
 *                         system DNS is exactly what DoH must avoid)
 *   4. IpGuard check    — reject loopback/private/link-local/metadata IPs
 *                         (DNS-rebinding protection); 169.254.169.254 dies here
 *   5. TCP tunnel       — end-to-end TLS stays intact, nothing is decrypted;
 *                         the FIRST client burst (the TLS ClientHello) is sent
 *                         ADAPTIVELY (v1.0.13): first as ONE segment — the shape
 *                         the app's own TLS proves works on the live network —
 *                         and only when the server side closes/silences before
 *                         any server byte arrives (the DPI-kill signature) the
 *                         same burst is transparently REPLAYED on a fresh remote
 *                         in the fragmented SNI-split shape
 *                         ({@link ClientHelloSplitter}; transport shaping only).
 *                         The winning shape is remembered per host.
 *
 * Failure handling: any policy violation answers 403 and the WebView shows the
 * offline page; DoH resolution or TCP failures answer 502 (fail closed — no
 * plaintext-DNS leak, ever); a handshake killed in BOTH shapes closes the
 * tunnel (WebView main-frame error → the app's direct-render fallback).
 *
 * Logs counts/categories only, never hosts or content (privacy).
 */
public final class LocalProxy {

    public static final String TAG = "MiliProxy";

    /** Resolver abstraction so tests can inject a fake (lambda) resolver. */
    public interface HostResolver {
        InetAddress[] resolve(String host) throws Exception;

        /**
         * Connect-phase failure feedback (v1.0.12): every candidate IP failed
         * TCP. The real resolver uses this to evict dead cached answers and
         * cooldown the IPs; fake resolvers may ignore it (default no-op).
         */
        default void onConnectFailure(String host, InetAddress failedIp) {
        }
    }

    /** Failure categories (counted; no host content logged). */
    private static final String R_NOT_CONNECT = "not_connect";
    private static final String R_ALLOWLIST = "allowlist";
    private static final String R_PORT = "port";
    private static final String R_CAP = "capacity";
    private static final String R_RESOLVE = "doh_failed";
    private static final String R_GUARD = "ip_guard";
    private static final String R_CONNECT = "tcp_failed";
    /** Handshake killed in BOTH first-burst shapes (v1.0.13). */
    private static final String R_HELLO_KILL = "hello_killed";

    private static final int MAX_CONCURRENT = 32;
    private static final int POOL_SIZE = 16;
    private static final int IDLE_TIMEOUT_MS = 30_000;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int BUF_SIZE = 8 * 1024;
    /** Delay between the two ClientHello fragments (DPI must see them as separate bursts). */
    private static final int HELLO_DELAY_MS = 50;
    /**
     * Waits for the first server bytes after the first burst (the TLS
     * ServerHello arrives in well under this on a healthy path; a close or
     * silence inside the window is the DPI-kill signature that triggers the
     * alternate shape replay).
     */
    private static final int FIRST_SERVER_WAIT_MS = 3000;
    /** Quiet window that ends the first client burst (fragmented-burst capture). */
    private static final int HELLO_QUIET_MS = 250;

    private final Set<Integer> defaultPorts;
    private final AtomicBoolean stopped = new AtomicBoolean(true);
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong acceptedCount = new AtomicLong();
    private final AtomicLong rejectedCount = new AtomicLong();
    private final AtomicLong tunneledCount = new AtomicLong();
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>
            rejectReasons = new ConcurrentHashMap<>();

    private volatile ServerSocket server;
    private volatile ExecutorService pool;
    private volatile Set<String> allowlist = Collections.emptySet();
    private volatile Set<Integer> allowedPorts = Collections.singleton(443);
    private volatile HostResolver resolver;
    private volatile IpGuard ipGuard = new IpGuard();

    public LocalProxy() {
        this.defaultPorts = new HashSet<>(Collections.singletonList(443));
    }

    /** Test/diagnostics hook: allow a different CONNECT port set (self-tests use 8443). */
    public LocalProxy(Set<Integer> allowedPorts) {
        this.defaultPorts = new HashSet<>(allowedPorts);
    }

    /**
     * Production entry: start with a DoH resolver; returns the bound port.
     * allowPrivateForTest must be false in production (IpGuard full checks).
     */
    public synchronized int start(Set<String> allowlist, DohClient doh,
                                  boolean allowPrivateForTest) throws IOException {
        return start(allowlist, doh, allowPrivateForTest, defaultPorts);
    }

    /** Test entry: injectable resolver + allowed ports (JVM self-tests). */
    public synchronized int start(Set<String> allowlist, HostResolver resolver,
                                  boolean allowPrivateForTest, Set<Integer> ports) throws IOException {
        if (server != null && !server.isClosed()) return server.getLocalPort();
        this.allowlist = normalize(allowlist);
        this.resolver = resolver;
        this.ipGuard = new IpGuard(allowPrivateForTest);
        this.allowedPorts = Collections.unmodifiableSet(new HashSet<>(ports));
        Set<Integer> portsFinal = this.allowedPorts;

        ServerSocket ss = new ServerSocket(0, 256, InetAddress.getByName("127.0.0.1"));
        server = ss;
        stopped.set(false);
        pool = Executors.newFixedThreadPool(POOL_SIZE, r -> {
            Thread t = new Thread(r, "MiliProxy");
            t.setDaemon(true);
            return t;
        });
        Thread acceptor = new Thread(() -> {
            while (!stopped.get()) {
                try {
                    Socket c = ss.accept();
                    acceptedCount.incrementAndGet();
                    openSockets.add(c);
                    pool.execute(() -> handle(c));
                } catch (Exception e) {
                    if (!stopped.get()) PLog.w(TAG, "accept stopped: " + e.getClass().getSimpleName());
                }
            }
        }, "MiliProxy-Accept");
        acceptor.setDaemon(true);
        acceptor.start();
        PLog.i(TAG, "loopback proxy on 127.0.0.1:" + ss.getLocalPort()
                + " ports=" + portsFinal + " allowlist=" + this.allowlist.size() + " domains");
        return ss.getLocalPort();
    }

    /** Stop: closes server socket, pool and every tracked open socket. */
    public synchronized void stop() {
        stopped.set(true);
        try {
            if (server != null) server.close();
        } catch (Exception ignore) {
        }
        ExecutorService p = pool;
        if (p != null) p.shutdownNow();
        for (Socket s : openSockets) {
            try {
                s.close();
            } catch (Exception ignore) {
            }
        }
        openSockets.clear();
        server = null;
        pool = null;
        PLog.i(TAG, "stopped accepted=" + acceptedCount.get()
                + " rejected=" + rejectedCount.get() + " tunneled=" + tunneledCount.get());
    }

    public long getAcceptedCount() {
        return acceptedCount.get();
    }

    public long getRejectedCount() {
        return rejectedCount.get();
    }

    public long getTunneledCount() {
        return tunneledCount.get();
    }

    /** Live allowlist update (server config arrives after the proxy started). */
    public synchronized void setAllowlist(Set<String> allowlist) {
        this.allowlist = normalize(allowlist);
    }

    /** Bound port (diagnostics; -1 when not started). */
    public int port() {
        return server == null || server.isClosed() ? -1 : server.getLocalPort();
    }

    /** Rejected-connection counts per reason (diagnostics; e.g. doh_failed=3). */
    public java.util.Map<String, Long> rejectStats() {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        for (ConcurrentHashMap.Entry<String, java.util.concurrent.atomic.AtomicLong> en
                : rejectReasons.entrySet()) {
            out.put(en.getKey(), en.getValue().get());
        }
        return out;
    }

    /** Most recent rejection reason (diagnostics). */
    public volatile String lastRejectReason = "";

    /**
     * Precise reason of the most recent failure (diagnostics, v1.0.13):
     * e.g. "resolve: ConnectException", "tcp: 104.x.x.x ETIMEDOUT",
     * "plain: closed before any server byte".
     */
    public volatile String lastRejectDetail = "";

    /**
     * First-burst shape per host that LAST WORKED (v1.0.13, in-memory):
     * true = fragmented (ClientHelloSplitter), false = one segment.
     */
    private static final ConcurrentHashMap<String, Boolean> helloModes = new ConcurrentHashMap<>();

    private static boolean helloModeFor(String host) {
        Boolean m = helloModes.get(host);
        return m != null && m;
    }

    private static void rememberHelloMode(String host, boolean fragmented) {
        helloModes.put(host, fragmented);
    }

    /** Test hook: clears the per-host shape memory. */
    public static void resetHelloModes() {
        helloModes.clear();
    }

    // ---- per-connection handling ----

    private void handle(Socket client) {
        Socket remote = null;
        boolean tunnelOk = false;
        try {
            client.setTcpNoDelay(true);
            client.setSoTimeout(IDLE_TIMEOUT_MS);
            if (inFlight.incrementAndGet() > MAX_CONCURRENT) {
                reject(client, R_CAP, "HTTP/1.1 503 Service Unavailable\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            byte[] head = readHead(client.getInputStream());
            if (head == null) {
                reject(client, R_NOT_CONNECT, null);
                return;
            }
            String[] lines = new String(head, StandardCharsets.ISO_8859_1).split("\r\n");
            String[] sl = lines[0].split(" ");
            if (sl.length < 3 || !"CONNECT".equalsIgnoreCase(sl[0])) {
                // CONNECT-only proxy: no plain-HTTP forwarding, no content parsing
                reject(client, R_NOT_CONNECT, "HTTP/1.1 403 Forbidden\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            String target = sl[1];
            int c = target.lastIndexOf(':');
            String host = c > 0 ? target.substring(0, c) : target;
            int port = c > 0 ? parsePort(target.substring(c + 1)) : -1;
            host = normalizeHost(host);
            if (host.isEmpty() || port <= 0) {
                reject(client, R_NOT_CONNECT, "HTTP/1.1 403 Forbidden\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            if (!WebLinks.isApproved(host, allowlist)) {
                reject(client, R_ALLOWLIST, "HTTP/1.1 403 Forbidden\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            if (!portsFinalContains(port)) {
                reject(client, R_PORT, "HTTP/1.1 403 Forbidden\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return;
            }
            remote = openRemote(client, host, port);
            if (remote == null) return; // response already written (502/403)
            writeSimple(client, "HTTP/1.1 200 Connection established\r\n\r\n");
            byte[] burst = readFirstBurst(client); // first client burst (usually the TLS ClientHello)
            tunnelOk = supervisedTunnel(client, remote, host, port, burst);
        } catch (Throwable t) {
            PLog.w(TAG, "connection error: " + t.getClass().getSimpleName());
        } finally {
            if (tunnelOk) tunneledCount.incrementAndGet();
            inFlight.decrementAndGet();
            openSockets.remove(client);
            closeQuietly(client);
            closeQuietly(remote);
        }
    }

    /**
     * Resolve (pinned DoH ONLY — no system-DNS fallback) + IpGuard + TCP connect (10s).
     * v1.0.12: when EVERY candidate IP fails TCP, the resolver is told
     * ({@code onConnectFailure} → dead cached answers evicted, IPs cooled
     * down) and ONE fresh resolution round is tried before answering 502.
     */
    private Socket openRemote(Socket client, String host, int port) {
        Socket s = openRemoteOnce(client, host, port);
        if (s != null) return s;
        // all candidates failed → refresh the resolution, one retry round
        try {
            resolver.onConnectFailure(host, null);
        } catch (Throwable ignore) {
        }
        return openRemoteOnce(client, host, port);
    }

    /** One resolve → IpGuard → TCP-connect round (helper for openRemote). */
    private Socket openRemoteOnce(Socket client, String host, int port) {
        InetAddress[] ips;
        try {
            // resolve ONLY via the pinned DoH resolver. A silent fallback to the
            // system resolver is deliberately NOT taken: on tampered networks it
            // returns poisoned addresses (the very problem DoH exists to avoid)
            // and leaks plaintext DNS. Failure answers 502 → offline page.
            ips = resolver.resolve(host);
        } catch (Throwable t) {
            lastRejectDetail = "resolve: " + t.getClass().getSimpleName();
            reject(client, R_RESOLVE, "HTTP/1.1 502 Mili-DoH-Failed\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n");
            return null;
        }
        if (ips == null || ips.length == 0) {
            lastRejectDetail = "resolve: empty answer";
            reject(client, R_RESOLVE, "HTTP/1.1 502 Mili-DoH-Failed\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n");
            return null;
        }
        for (InetAddress ip : ips) {
            if (ipGuard.isForbidden(ip)) {
                // DNS-rebinding / SSRF guard: never tunnel to internal space
                lastRejectDetail = "ip_guard (private/metadata ip)";
                reject(client, R_GUARD, "HTTP/1.1 403 Forbidden\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n");
                return null;
            }
        }
        IOException last = null;
        for (InetAddress ip : ips) {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
                s.setTcpNoDelay(true);
                s.setSoTimeout(IDLE_TIMEOUT_MS);
                openSockets.add(s);
                return s;
            } catch (IOException e) {
                last = e;
                lastRejectDetail = "tcp: " + ip.getHostAddress() + " " + e.getClass().getSimpleName();
                try {
                    s.close();
                } catch (Exception ignore) {
                }
            }
        }
        if (last != null) {
            reject(client, R_CONNECT, "HTTP/1.1 502 Mili-Tcp-Failed\r\n"
                    + "Content-Length: 0\r\nConnection: close\r\n\r\n");
        }
        return null;
    }

    /**
     * v1.0.13 — ADAPTIVE first-burst shaping (root-cause fix for the v1.0.12
     * net::ERR_CONNECTION_CLOSED field reports).
     *
     * v1.0.12 ALWAYS fragmented the tunnel's first burst (the TLS ClientHello
     * split inside the SNI). On networks that do NOT filter the SNI but DO
     * treat TLS fragmentation as circumvention, that mandatory split killed the
     * handshake while the app's own unfragmented TLS (TlsHttp) to the very same
     * host worked — exactly the diagnostic signature seen in the field (direct
     * TLS green, WebView -6).
     *
     * Now the first burst goes out UNFRAGMENTED (one segment); a short
     * supervisor waits for the first server bytes. Only when the server side
     * closes/silences BEFORE any server byte arrives (the DPI-kill signature)
     * is the same burst transparently REPLAYED on a fresh remote connection in
     * the fragmented shape — the WebView never notices the retry: it is still
     * waiting for its ServerHello. The winning shape is remembered per host, so
     * an SNI-filtering network starts fragmented from the first burst while a
     * fragmentation-hostile network never pays the retry again.
     *
     * Returns true when the tunnel reached the pass-through stage (caller counts
     * it as tunneled); false when every shape was killed (both sockets close →
     * WebView main-frame error → the app's direct-render fallback).
     */
    private boolean supervisedTunnel(Socket client, Socket remote, String host, int port,
                                     byte[] burst) {
        if (burst == null || burst.length == 0) {
            runRelay(client, remote, null); // nothing (yet) to shape — blind pass-through
            return true;
        }
        int split = ClientHelloSplitter.splitPoint(burst, burst.length);
        boolean rememberedSplit = helloModeFor(host);
        java.util.List<Boolean> shapes = new java.util.ArrayList<>(2);
        if (rememberedSplit && split > 0) {
            shapes.add(Boolean.TRUE);
            shapes.add(Boolean.FALSE);
        } else if (rememberedSplit) {
            shapes.add(Boolean.FALSE); // remembered split, but this burst cannot split
        } else {
            shapes.add(Boolean.FALSE);
            if (split > 0) shapes.add(Boolean.TRUE);
        }
        String kill = "";
        Socket cur = remote;
        for (int i = 0; i < shapes.size(); i++) {
            boolean frag = shapes.get(i);
            if (i > 0) {
                closeQuietly(cur);
                openSockets.remove(cur);
                cur = openRemoteOnce(client, host, port); // fresh resolve + connect
                if (cur == null) return false; // reply already written by the round itself
            }
            try {
                writeBurst(cur, burst, frag);
            } catch (IOException we) {
                kill = "write-failed (" + we.getClass().getSimpleName() + ")";
                continue;
            }
            byte[] first = waitFirstServerBytes(cur);
            if (first != null) {
                rememberHelloMode(host, frag);
                runRelay(client, cur, first);
                return true;
            }
            kill = (frag ? "split" : "plain") + ": closed before any server byte";
        }
        lastRejectReason = R_HELLO_KILL;
        lastRejectDetail = kill;
        rejectedCount.incrementAndGet();
        rejectReasons.computeIfAbsent(R_HELLO_KILL,
                k -> new java.util.concurrent.atomic.AtomicLong()).incrementAndGet();
        PLog.w(TAG, "tunnel killed in every shape — " + kill);
        return false; // finally in handle() closes both sides → WebView error → direct-render fallback
    }

    /**
     * Reads the first client burst (usually the whole TLS ClientHello). A short
     * quiet window catches fragmented bursts without stalling the common
     * single-write case (WebView sends the ClientHello in one write).
     */
    private byte[] readFirstBurst(Socket client) {
        try {
            InputStream in = client.getInputStream();
            byte[] buf = new byte[BUF_SIZE];
            int n = in.read(buf); // blocks (idle timeout) — same wait the old pump had
            if (n <= 0) return null;
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream(n * 2);
            b.write(buf, 0, n);
            client.setSoTimeout(HELLO_QUIET_MS);
            try {
                while (b.size() < 65536) {
                    int m = in.read(buf); // SocketTimeoutException → quiet: burst complete
                    if (m <= 0) break;
                    b.write(buf, 0, m);
                }
            } catch (java.net.SocketTimeoutException quiet) {
                // burst complete
            }
            client.setSoTimeout(IDLE_TIMEOUT_MS);
            return b.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** Writes the first client burst in the requested shape (frag = split inside
     *  the SNI hostname into two TCP segments, {@link ClientHelloSplitter}). */
    private static void writeBurst(Socket remote, byte[] burst, boolean frag) throws IOException {
        OutputStream out = remote.getOutputStream();
        if (frag) {
            int split = ClientHelloSplitter.splitPoint(burst, burst.length);
            if (split > 0) {
                out.write(burst, 0, split);
                out.flush();
                try {
                    Thread.sleep(HELLO_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted during hello split");
                }
                out.write(burst, split, burst.length - split);
                out.flush();
                PLog.i(TAG, "clienthello split replayed=" + split + "/" + burst.length);
                return;
            }
        }
        out.write(burst, 0, burst.length);
        out.flush();
    }

    /**
     * Waits up to {@link #FIRST_SERVER_WAIT_MS} for the first server→client
     * bytes. EOF/reset/silence (no server byte) → null: the tunnel was killed
     * before the TLS handshake could answer — the DPI-kill signature.
     */
    private static byte[] waitFirstServerBytes(Socket remote) {
        try {
            remote.setSoTimeout(FIRST_SERVER_WAIT_MS);
            byte[] buf = new byte[BUF_SIZE];
            int n = remote.getInputStream().read(buf);
            if (n > 0) return Arrays.copyOf(buf, n);
        } catch (Exception ignore) {
            // timeout (silent drop) or reset — both mean "no server byte arrived"
        }
        return null;
    }

    /** Pass-through relay; pending server bytes (captured by the supervisor)
     *  are flushed to the client first. Blocks the caller until the tunnel
     *  ends (remote→client pump), same threading model as before. */
    private void runRelay(Socket client, Socket remote, byte[] pending) {
        if (pending != null && pending.length > 0) {
            try {
                OutputStream co = client.getOutputStream();
                co.write(pending, 0, pending.length);
                co.flush();
            } catch (Exception e) {
                closeQuietly(client);
                closeQuietly(remote);
                return;
            }
        }
        Thread up = new Thread(() -> pump(client, remote), "MiliProxy-Up");
        up.setDaemon(true);
        up.start();
        pump(remote, client);
    }

    private void pump(Socket from, Socket to) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            byte[] buf = new byte[BUF_SIZE];
            int n;
            while (!stopped.get() && (n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Exception ignore) {
            // idle timeout or broken pipe — the tunnel is done
        } finally {
            closeQuietly(from); // breaks the peer's pump too
            closeQuietly(to);
        }
    }

    /** Reads the request head byte-by-byte up to CRLFCRLF (bounded). */
    private byte[] readHead(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        int state = 0, count = 0;
        while (count++ < 32768) {
            int c = in.read();
            if (c < 0) return null;
            b.write(c);
            if (c == '\r') state = (state == 2) ? 3 : 1;
            else if (c == '\n') state = (state == 3) ? 4 : (state == 1 ? 2 : 0);
            else state = 0;
            if (state == 4) return b.toByteArray();
        }
        return null;
    }

    /** Reject: counts, logs the category only (no host content), replies, closes. */
    private Socket reject(Socket maybeClient, String category, String reply) {
        rejectedCount.incrementAndGet();
        rejectReasons.computeIfAbsent(category, k -> new java.util.concurrent.atomic.AtomicLong())
                .incrementAndGet();
        lastRejectReason = category;
        PLog.w(TAG, "rejected reason=" + category + " total=" + rejectedCount.get());
        if (maybeClient != null && reply != null) {
            writeSimple(maybeClient, reply);
            closeQuietly(maybeClient);
            openSockets.remove(maybeClient);
        }
        return null;
    }

    private boolean portsFinalContains(int port) {
        return allowedPorts.contains(port);
    }

    private static int parsePort(String s) {
        try {
            int p = Integer.parseInt(s.trim());
            return (p > 0 && p <= 65535) ? p : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    private static String normalizeHost(String host) {
        String h = host.trim().toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
        // strip IPv6 CONNECT brackets if ever present (approved hosts are names)
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h;
    }

    private static Set<String> normalize(Set<String> domains) {
        Set<String> out = new HashSet<>();
        if (domains != null) {
            for (String d : domains) {
                if (d != null && !d.trim().isEmpty()) {
                    out.add(d.trim().toLowerCase(Locale.ROOT).replaceAll("\\.$", ""));
                }
            }
        }
        return out;
    }

    private static void writeSimple(Socket s, String resp) {
        try {
            OutputStream o = s.getOutputStream();
            o.write(resp.getBytes(StandardCharsets.ISO_8859_1));
            o.flush();
        } catch (Exception ignore) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Exception ignore) {
        }
    }
}
