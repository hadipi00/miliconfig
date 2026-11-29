package ir.miliconfig.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * DNS-over-HTTPS client (RFC 8484) — PURE, no android imports (JVM-testable).
 *
 * v1.0.12 architecture decision (owner spec): ALL DoH lives in this class,
 * fully INSIDE the app — there is NO DNS relay on the backend and no external
 * helper service. The engine is independent of the MiliConfig backend; the
 * worker only serves config/releases/panel. POSTs real wire-format A queries
 * (application/dns-message) to independent public providers:
 *
 *   1. pinned AdGuard endpoint (bootstraps via DoT/UDP to its own IPs)
 *   2. Cloudflare direct-IP (1.1.1.1/1.0.0.1)
 *   3. Google direct-IP (8.8.8.8/8.8.4.4)
 *   4. Quad9 direct-IP (9.9.9.9/149.112.112.112)
 *
 * Direct-IP endpoints need NO DNS at all (certificate validated against the
 * hostname via SNI). Healthy endpoints are RACED in parallel (~4s budget);
 * the first valid answer wins; failed endpoints cool down 5 minutes — the
 * rest keep trying WITHOUT waiting for a full timeout.
 *
 * BOOTSTRAP: build-time baked Cloudflare edge IPs ({@link Constants#edgeIpsFor})
 * seed approved hosts so the FIRST run needs zero DNS. A stale/blocked baked
 * IP cannot forge content (TLS validates the certificate against the real
 * hostname and fails closed) — and since v1.0.12 it does not stick either:
 * {@link #reportConnectFailure} evicts the dead answer and puts the IP on a
 * cooldown so the next resolve races the providers for a fresh one.
 *
 * LAST RESORT ONLY — when every encrypted resolver is unreachable — the
 * system resolver answers, and ONLY after {@link PoisonDetector} vetting: a
 * fully bogus answer set is treated as a poisoned system DNS and rejected
 * (fails fast with a clear cause instead of a confusing TLS error). Integrity
 * is still guaranteed end-to-end by certificate verification.
 */
public final class DohClient implements LocalProxy.HostResolver {

    public static final String TAG = "MiliDoH";

    /** Raised when the endpoint is unreachable or the answer is invalid. */
    public static class DohException extends IOException {
        public DohException(String message) {
            super(message);
        }
    }

    /** Bootstrap-only plain-UDP DNS servers for the DoH endpoint hostname. */
    static final String[] BOOTSTRAP_SERVERS = {"94.140.14.14", "94.140.15.15"};

    private static final long MAX_TTL_SECONDS = 300;
    private static final long MIN_TTL_SECONDS = 30;   // storm floor
    private static final long NEG_TTL_SECONDS = 30;
    private static final long SYSTEM_TTL_SECONDS = 60; // last-resort system answers
    private static final long COOL_MS = 5 * 60_000L;   // endpoint cool-down after failure
    private static final int HTTP_TIMEOUT_MS = 4000;
    private static final int UDP_TIMEOUT_MS = 1500;
    private static final int MAX_RESPONSE_BYTES = 65536;
    /**
     * v1.0.13 resolve budget: the WHOLE live-DoH phase (bootstrap + race) is
     * capped at ~4s so a CONNECT never hangs for tens of seconds (the field
     * report showed a 28s AdGuard loop). Cache/baked answers return in ~0ms —
     * this budget only bounds the miss path.
     */
    private static final int RACE_DEADLINE_MS = 4000;
    /** Hard cap for the whole AdGuard DoT/UDP bootstrap (all servers combined). */
    private static final int BOOTSTRAP_BUDGET_MS = 4000;
    /** A working bootstrap (DoT/UDP) answer is reused for hours — one paid resolve. */
    private static final long BOOTSTRAP_CACHE_TTL_MS = 6 * 3600_000L;
    /** Cooldown of an IP whose TCP connection failed (dead/blocked edge IP). */
    private static final long IP_FAIL_COOL_MS = 10 * 60_000L;
    /** Minimum gap between two cache evictions of the same host (failure storm). */
    private static final long EVICT_GAP_MS = 3000;

    /**
     * One DoH provider: endpoint URL + how to reach it. Endpoints with pinned
     * directIps need NO DNS at all (the certificate is validated against the
     * hostname via SNI); the pinned AdGuard endpoint bootstraps instead.
     */
    private static final class Endpoint {
        final String url;
        final String host;
        final String path;
        final String[] directIps;        // null → bootstrap via bootstrapServers
        final String[] bootstrapServers;
        volatile InetAddress cachedIp;   // bootstrap result (AdGuard only)
        volatile long cachedIpExpireAt;
        volatile long coolUntil;

        Endpoint(String url, String[] directIps, String[] bootstrapServers) throws DohException {
            this.url = url;
            this.directIps = directIps;
            this.bootstrapServers = bootstrapServers;
            String h = url;
            if (h.startsWith("https://")) h = h.substring(8);
            else if (h.startsWith("http://")) h = h.substring(7);
            int slash = h.indexOf('/');
            this.path = slash >= 0 ? h.substring(slash) : "/dns-query";
            if (slash >= 0) h = h.substring(0, slash);
            int colon = h.lastIndexOf(':');
            if (colon > 0 && h.substring(colon + 1).matches("\\d+")) h = h.substring(0, colon);
            if (h.isEmpty()) throw new DohException("endpoint has no host");
            this.host = h.toLowerCase(Locale.ROOT);
        }
    }

    /** Direct-IP endpoints (raced in parallel). */
    private static final String CF_DOH_URL = "https://cloudflare-dns.com/dns-query";
    private static final String[] CF_DOH_IPS = {"1.1.1.1", "1.0.0.1"};
    private static final String GG_DOH_URL = "https://dns.google/dns-query";
    private static final String[] GG_DOH_IPS = {"8.8.8.8", "8.8.4.4"};
    private static final String QUAD_DOH_URL = "https://dns.quad9.net/dns-query";
    private static final String[] QUAD_DOH_IPS = {"9.9.9.9", "149.112.112.112"};

    private final Endpoint primary;          // pinned endpoint (owner policy)
    private final Endpoint[] endpoints;      // [primary, cloudflare, google, quad9]

    private static class CacheEntry {
        final InetAddress[] ips;
        final long expireAt;
        final boolean negative;
        final String source;   // baked | persist | doh | system (diagnostics)

        CacheEntry(InetAddress[] ips, long expireAt, boolean negative, String source) {
            this.ips = ips;
            this.expireAt = expireAt;
            this.negative = negative;
            this.source = source;
        }
    }

    private final String endpoint;
    private final Persist persist;  // host→IP cache sink (survives restarts) — nullable
    private final ConcurrentHashMap<String, CacheEntry> cache = new ConcurrentHashMap<>();

    /** Per-IP TCP-failure cooldown (ip → failUntilMillis). */
    private static final ConcurrentHashMap<String, Long> ipFailUntil = new ConcurrentHashMap<>();
    /** Per-host last cache eviction (failure-storm throttle). */
    private final ConcurrentHashMap<String, Long> lastEvictAt = new ConcurrentHashMap<>();

    public DohClient() {
        this(Constants.DOH_ENDPOINT, null);
    }

    /** Endpoint override (tests / owner-configured endpoint). */
    public DohClient(String endpoint) {
        this(endpoint, null);
    }

    /**
     * v1.0.12 chain: configured primary + Cloudflare/Google/Quad9 direct-IP +
     * persistent host→IP cache + baked edge seeds. NO relay endpoint — the
     * engine is fully self-contained inside the app (owner architecture spec).
     */
    public DohClient(String endpoint, Persist persist) {
        this.endpoint = (endpoint == null || endpoint.isEmpty())
                ? Constants.DOH_ENDPOINT : endpoint;
        this.persist = persist;
        Endpoint p;
        try {
            p = new Endpoint(this.endpoint, null, BOOTSTRAP_SERVERS);
        } catch (DohException e) {
            throw new IllegalArgumentException("bad DoH endpoint: " + this.endpoint, e);
        }
        this.primary = p;
        try {
            this.endpoints = new Endpoint[]{
                    p,
                    new Endpoint(CF_DOH_URL, CF_DOH_IPS, null),
                    new Endpoint(GG_DOH_URL, GG_DOH_IPS, null),
                    new Endpoint(QUAD_DOH_URL, QUAD_DOH_IPS, null)
            };
        } catch (DohException e) {
            throw new IllegalStateException("fallback endpoint parse failed", e);
        }
        seedFromPersist();
        seedBaked(); // DNS-free first-run bootstrap for approved hosts
    }

    /** Optional persistence sink (host→IP cache survives restarts). PURE. */
    public interface Persist {
        String load();

        void save(String serialized);
    }

    /**
     * Resolve host (IPv4) through the DoH chain (pinned AdGuard → Cloudflare →
     * Google → Quad9), with cache and dead-IP filtering. LAST RESORT only —
     * when every encrypted resolver is unreachable — the system resolver
     * answers, AFTER {@link PoisonDetector} vetting; the subsequent
     * connection's certificate verification keeps a bad answer harmless
     * (TLS fails against a wrong IP, never fake content).
     */
    public InetAddress[] resolve(String host) throws DohException {
        if (host == null || host.trim().isEmpty()) throw new DohException("empty host");
        String h = host.trim().toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
        long now = System.currentTimeMillis();

        CacheEntry e = cache.get(h);
        if (e != null && e.expireAt > now) {
            InetAddress[] usable = filterCooldown(e.ips);
            if (usable.length > 0) {
                PLog.i(TAG, h + " cache=hit");
                return usable;
            }
            // every cached IP is on the failure cooldown → force re-resolution
            cache.remove(h);
            PLog.i(TAG, h + " cache expired by ip-failure cooldown");
        }

        try {
            return cacheAnswer(h, query(h), now);
        } catch (DohException de) {
            return systemLastResort(h, systemResolve(h), de, now);
        }
    }

    /**
     * System-resolver LAST RESORT with {@link PoisonDetector} vetting
     * (package-private so self-tests can feed synthetic answer sets without
     * touching the network). All-bogus answers are treated as a poisoned
     * system DNS and REJECTED (fail fast, precise cause); bogus entries in a
     * mixed set are filtered out.
     */
    InetAddress[] systemLastResort(String h, InetAddress[] sys, DohException de,
                                   long now) throws DohException {
        String v = PoisonDetector.verdict(sys).key;
        systemDnsStatus = v + (sys.length > 0 ? " (" + sys.length + " ips)" : " (no answers)");
        if (PoisonDetector.verdict(sys) == PoisonDetector.Verdict.POISONED) {
            // fail FAST with a precise cause instead of a confusing TLS error
            PLog.w(TAG, h + " system dns poisoned — answers rejected: " + sys.length);
            throw new DohException("system dns poisoned (" + sys.length + " bogus answers)");
        }
        InetAddress[] clean = PoisonDetector.filter(sys);
        if (clean.length > 0) {
            cache.put(h, new CacheEntry(clean, now + SYSTEM_TTL_SECONDS * 1000L, false, "system"));
            savePersist();
            if ("suspect".equals(v)) {
                PLog.w(TAG, h + " system dns suspect — bogus answers filtered");
            } else {
                PLog.w(TAG, h + " DoH chain failed — system resolver last resort ("
                        + clean.length + " ips)");
            }
            return clean;
        }
        throw de;
    }

    /** Cache + return a successful query result. */
    private InetAddress[] cacheAnswer(String h, QResult qr, long now) {
        InetAddress[] ips = qr.ips;
        long ttl;
        boolean negative = false;
        if (ips.length == 0) {
            // valid but empty answer (e.g. NXDOMAIN): short negative cache
            ttl = NEG_TTL_SECONDS;
            negative = true;
        } else {
            ttl = Math.max(MIN_TTL_SECONDS, Math.min(qr.ttlSeconds, MAX_TTL_SECONDS));
        }
        cache.put(h, new CacheEntry(ips, now + ttl * 1000L, negative, "doh"));
        savePersist();
        PLog.i(TAG, h + " cache=miss ips=" + ips.length + (negative ? " (negative)" : ""));
        return ips;
    }

    /** IPs that are not currently on the TCP-failure cooldown. */
    private static InetAddress[] filterCooldown(InetAddress[] ips) {
        long now = System.currentTimeMillis();
        List<InetAddress> out = new ArrayList<>();
        for (InetAddress a : ips) {
            Long until = ipFailUntil.get(a.getHostAddress());
            if (until == null || until <= now) out.add(a);
        }
        return out.toArray(new InetAddress[0]);
    }

    /** System resolver, filtered to routable addresses (PoisonDetector re-checks later). */
    private static InetAddress[] systemResolve(String host) {
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            List<InetAddress> out = new ArrayList<>();
            for (InetAddress a : all) {
                if (!a.isLoopbackAddress() && !a.isLinkLocalAddress()
                        && !a.isSiteLocalAddress() && !a.isAnyLocalAddress()
                        && !a.isMulticastAddress()) {
                    out.add(a);
                }
            }
            return out.toArray(new InetAddress[0]);
        } catch (Exception e) {
            return new InetAddress[0];
        }
    }

    // ---- failure feedback (v1.0.12: a dead cached IP never sticks) ----

    /**
     * Connect-phase failure feedback from the transports (LocalProxy/DohHttp).
     * {@code ip != null}: that IP failed TCP → it lands on a cooldown and is
     * skipped by the next resolve ({@link #filterCooldown}); the cached
     * answer itself stays (a remaining usable IP is still fine).
     * {@code ip == null}: the caller exhausted every candidate → the cached
     * answer is evicted (throttled per host) so the next resolve races the
     * DoH providers for a FRESH answer instead of retrying dead IPs.
     */
    public void reportConnectFailure(String host, InetAddress ip) {
        long now = System.currentTimeMillis();
        if (ip != null) {
            ipFailUntil.put(ip.getHostAddress(), now + IP_FAIL_COOL_MS);
            PLog.w(TAG, "ip failure cooldown: " + ip.getHostAddress());
            return;
        }
        if (host == null) return;
        String h = host.trim().toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
        if (cache.containsKey(h)
                && now - lastEvictAt.getOrDefault(h, 0L) >= EVICT_GAP_MS) {
            lastEvictAt.put(h, now);
            cache.remove(h);
            savePersist();
            PLog.w(TAG, h + " cached answer evicted after connect failures");
        }
    }

    /** True while {@code ip} is on the TCP-failure cooldown (diagnostics). */
    public static boolean ipOnCooldown(String ip) {
        Long until = ipFailUntil.get(ip);
        return until != null && until > System.currentTimeMillis();
    }

    // ---- diagnostics probes (run ONLY on demand from the diagnostics screen) ----

    /** Result of one DoH provider probe. */
    public static final class ProviderProbe {
        public final String provider;
        public final boolean ok;
        public final long latencyMs;
        public final String error;

        ProviderProbe(String provider, boolean ok, long latencyMs, String error) {
            this.provider = provider;
            this.ok = ok;
            this.latencyMs = latencyMs;
            this.error = error == null ? "" : error;
        }
    }

    /** Result of one baked/bootstrap IP TCP probe. */
    public static final class IpProbe {
        public final String ip;
        public final boolean ok;
        public final long latencyMs;
        public final String error;

        IpProbe(String ip, boolean ok, long latencyMs, String error) {
            this.ip = ip;
            this.ok = ok;
            this.latencyMs = latencyMs;
            this.error = error == null ? "" : error;
        }
    }

    /**
     * One independent query per DoH provider for {@code host} — NOT the race:
     * every provider is tested alone (real latency + real error) so the
     * diagnostics screen can show which providers work on this network.
     * On-demand only; each probe is a single small DNS query.
     */
    public ProviderProbe[] probeAll(String host) {
        List<ProviderProbe> out = new ArrayList<>();
        byte[] msg;
        try {
            msg = DnsMessage.buildQueryA(host, ThreadLocalRandom.current().nextInt(0x10000));
        } catch (Exception e) {
            return out.toArray(new ProviderProbe[0]);
        }
        for (Endpoint ep : endpoints) {
            long t0 = System.currentTimeMillis();
            try {
                byte[] resp = postTo(ep, msg);
                DnsMessage.AResult r = DnsMessage.parseA(resp);
                boolean valid = r.rcode == 0 && !r.ips.isEmpty();
                out.add(new ProviderProbe(ep.host, valid,
                        System.currentTimeMillis() - t0,
                        valid ? "" : "rcode=" + r.rcode + " answers=" + r.ips.size()));
            } catch (Exception e) {
                out.add(new ProviderProbe(ep.host, false,
                        System.currentTimeMillis() - t0,
                        e.getClass().getSimpleName()));
            }
        }
        return out.toArray(new ProviderProbe[0]);
    }

    /** TCP:443 reachability of the build-time baked edge IPs for {@code host}. */
    public IpProbe[] probeBakedTcp(String host) {
        InetAddress[] baked = bakedIps(host);
        List<IpProbe> out = new ArrayList<>();
        if (baked == null || baked.length == 0) return out.toArray(new IpProbe[0]);
        for (InetAddress ip : baked) {
            long t0 = System.currentTimeMillis();
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, 443), 3000);
                out.add(new IpProbe(ip.getHostAddress(), true,
                        System.currentTimeMillis() - t0, ""));
            } catch (Exception e) {
                out.add(new IpProbe(ip.getHostAddress(), false,
                        System.currentTimeMillis() - t0, e.getClass().getSimpleName()));
            } finally {
                try {
                    s.close();
                } catch (IOException ignore) {
                }
            }
        }
        return out.toArray(new IpProbe[0]);
    }

    /** One-line snapshot of the DNS cache for diagnostics (bounded). */
    public String diagCache() {
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder(256);
        int count = 0;
        for (ConcurrentHashMap.Entry<String, CacheEntry> en : cache.entrySet()) {
            if (count++ >= 8) {
                sb.append(" …");
                break;
            }
            CacheEntry c = en.getValue();
            long mins = Math.max(0, (c.expireAt - now) / 60000L);
            if (sb.length() > 0) sb.append(" | ");
            sb.append(en.getKey()).append("=")
                    .append(c.negative ? "neg" : String.valueOf(c.ips.length) + "ip")
                    .append("/").append(c.source)
                    .append("/").append(mins).append("m");
        }
        return sb.length() == 0 ? "خالی" : sb.toString();
    }

    // ---- race machinery (unchanged semantics; relay removed) ----

    private static final class QResult {
        final InetAddress[] ips;
        final long ttlSeconds;

        QResult(InetAddress[] ips, long ttlSeconds) {
            this.ips = ips;
            this.ttlSeconds = ttlSeconds;
        }
    }

    private QResult query(String host) throws DohException {
        int queryId = ThreadLocalRandom.current().nextInt(0x10000);
        byte[] q = DnsMessage.buildQueryA(host, queryId);
        byte[] resp = post(q);
        DnsMessage.AResult r;
        try {
            r = DnsMessage.parseA(resp);
        } catch (IllegalArgumentException iae) {
            throw new DohException("malformed DoH answer: " + iae.getMessage());
        }
        if (r.id != (queryId & 0xFFFF)) {
            throw new DohException("transaction id mismatch (" + r.id + " != " + queryId + ")");
        }
        if (r.rcode == 3) {
            return new QResult(new InetAddress[0], MIN_TTL_SECONDS); // NXDOMAIN: valid negative answer
        }
        if (r.rcode != 0) {
            throw new DohException("DNS rcode " + r.rcode);
        }
        InetAddress[] out = new InetAddress[r.ips.size()];
        try {
            for (int i = 0; i < r.ips.size(); i++) {
                out[i] = InetAddress.getByName(r.ips.get(i)); // literal — no DNS lookup
            }
        } catch (IOException ioe) {
            throw new DohException("bad address in answer");
        }
        long ttl = r.minTtlSeconds > 0 ? r.minTtlSeconds : MIN_TTL_SECONDS;
        return new QResult(out, ttl);
    }

    /**
     * POST the DNS message to the first reachable endpoint in the chain.
     * Healthy endpoints are RACED in parallel (bounded by
     * {@link #RACE_DEADLINE_MS}) — a network that blocks some providers no
     * longer pays per-dead-endpoint timeouts before the system last-resort.
     * Failures cool their endpoint down for COOL_MS.
     */
    private byte[] post(byte[] msg) throws DohException {
        long now = System.currentTimeMillis();
        List<Endpoint> live = new ArrayList<>();
        for (Endpoint ep : endpoints) {
            if (now < ep.coolUntil) continue;
            live.add(ep);
        }
        if (live.isEmpty()) {
            raceStatus = "all-cooldown";
            throw new DohException("no DoH endpoint available (cooldown)");
        }
        if (live.size() == 1) { // fast path
            try {
                byte[] r = attempt(live.get(0), msg);
                raceStatus = live.get(0).host + ":ok";
                return r;
            } catch (DohException de) {
                raceStatus = live.get(0).host + ":fail";
                throw de;
            }
        }

        long deadline = now + RACE_DEADLINE_MS;
        List<Future<byte[]>> futures = new ArrayList<>(live.size());
        for (final Endpoint ep : live) {
            futures.add(RACE_EXEC.submit(() -> attempt(ep, msg)));
        }
        DohException last = null;
        StringBuilder st = new StringBuilder();
        try {
            for (int i = 0; i < futures.size(); i++) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) break;
                try {
                    byte[] r = futures.get(i).get(rem, TimeUnit.MILLISECONDS);
                    if (st.length() > 0) st.append(' ');
                    st.append(live.get(i).host).append(":ok");
                    raceStatus = st.toString();
                    return r;
                } catch (TimeoutException te) {
                    continue; // this endpoint too slow — give the next one a shot
                } catch (ExecutionException ee) {
                    live.get(i).coolUntil = System.currentTimeMillis() + COOL_MS;
                    if (st.length() > 0) st.append(' ');
                    st.append(live.get(i).host).append(":fail");
                    raceStatus = st.toString();
                    Throwable c = ee.getCause();
                    if (c instanceof DohException) {
                        last = (DohException) c;
                    } else {
                        last = new DohException(live.get(i).host + " failed: "
                                + (c == null ? "error" : c.getClass().getSimpleName()));
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            for (Future<byte[]> f : futures) {
                f.cancel(true);
            }
        }
        if (st.length() == 0) st.append("deadline-exhausted");
        raceStatus = st.toString();
        throw last != null ? last : new DohException("no DoH endpoint answered in time");
    }

    private static final ExecutorService RACE_EXEC = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "MiliDoH-Race");
        t.setDaemon(true);
        return t;
    });

    /** Last DoH race outcome (diagnostics; e.g. "1.1.1.1:fail 8.8.8.8:ok"). */
    private static volatile String raceStatus = "";
    /** Last system-resolver fallback verdict (diagnostics; PoisonDetector). */
    private static volatile String systemDnsStatus = "";

    /** Diagnostics: outcome of the most recent DoH race / fallback. */
    public static String raceStatus() {
        return raceStatus;
    }

    /** Diagnostics: verdict of the most recent system-resolver fallback. */
    public static String systemDnsStatus() {
        return systemDnsStatus;
    }

    /** One endpoint attempt inside the race (benches the endpoint on failure). */
    private byte[] attempt(Endpoint ep, byte[] msg) throws DohException {
        try {
            byte[] resp = postTo(ep, msg);
            ep.coolUntil = 0;
            return resp;
        } catch (DohException de) {
            throw de;
        } catch (IOException ioe) {
            throw new DohException(ep.host + " failed: " + ioe.getClass().getSimpleName());
        }
    }

    /** One endpoint attempt: connect (pinned IP or bootstrap), verify TLS, POST. */
    private byte[] postTo(Endpoint ep, byte[] msg) throws DohException, IOException {
        InetAddress[] addrs;
        if (ep.directIps != null) {
            addrs = literalIps(ep.directIps);
        } else {
            addrs = new InetAddress[]{endpointAddress(ep)};
        }
        IOException last = null;
        for (InetAddress ip : addrs) {
            Socket raw = null;
            SSLSocket sock = null;
            try {
                raw = new Socket();
                raw.connect(new InetSocketAddress(ip, 443), HTTP_TIMEOUT_MS);
                raw.setTcpNoDelay(true);
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                sock = (SSLSocket) f.createSocket(raw, ep.host, 443, true);
                sock.setSoTimeout(HTTP_TIMEOUT_MS);
                SSLParameters p = sock.getSSLParameters();
                p.setServerNames(Collections.singletonList(new SNIHostName(ep.host)));
                // strict RFC 2818 hostname + chain validation inside the handshake
                // (same mechanism HttpsURLConnection uses; never relaxed)
                p.setEndpointIdentificationAlgorithm("HTTPS");
                sock.setSSLParameters(p);
                sock.startHandshake();
                byte[] resp = httpPost(sock, ep.host, ep.path, msg);
                if (ep.directIps == null) { // remember the working bootstrap IP
                    ep.cachedIp = ip;
                    ep.cachedIpExpireAt =
                            System.currentTimeMillis() + BOOTSTRAP_CACHE_TTL_MS;
                }
                return resp;
            } catch (IOException ioe) {
                last = ioe; // try the next pinned IP (if any)
            } finally {
                if (sock != null) {
                    try {
                        sock.close();
                    } catch (IOException ignore) {
                    }
                } else if (raw != null) {
                    try {
                        raw.close();
                    } catch (IOException ignore) {
                    }
                }
            }
        }
        if (last != null) throw last;
        throw new DohException(ep.host + ": no address");
    }

    private static InetAddress[] literalIps(String[] ips) throws DohException {
        InetAddress[] out = new InetAddress[ips.length];
        try {
            for (int i = 0; i < ips.length; i++) {
                out[i] = InetAddress.getByName(ips[i]); // literal — no DNS lookup
            }
        } catch (IOException ioe) {
            throw new DohException("bad pinned address");
        }
        return out;
    }

    /** Endpoint IP: cached bootstrap result, else bootstrap-resolve (AdGuard only). */
    private InetAddress endpointAddress(Endpoint ep) throws DohException {
        InetAddress ip = ep.cachedIp;
        if (ip != null && System.currentTimeMillis() < ep.cachedIpExpireAt) return ip;
        synchronized (ep) {
            ip = ep.cachedIp;
            if (ip != null && System.currentTimeMillis() < ep.cachedIpExpireAt) return ip;
            try {
                ip = bootstrapResolve(ep.bootstrapServers, ep.host);
            } catch (DohException de) {
                // v1.0.13: a failed bootstrap cools the endpoint down so the
                // race skips it — no more paying the multi-second DoT/UDP loop
                // on every resolve (the field report showed 24-28s AdGuard
                // hangs). Direct-IP endpoints keep the chain alive.
                ep.coolUntil = System.currentTimeMillis() + COOL_MS;
                throw de;
            }
            ep.cachedIp = ip;
            ep.cachedIpExpireAt =
                    System.currentTimeMillis() + BOOTSTRAP_CACHE_TTL_MS;
            return ip;
        }
    }

    /** Canonical AdGuard DoT hostname (cert *.adguard-dns.com covers it). */
    static final String BOOTSTRAP_DOT_NAME = "dns.adguard-dns.com";
    private static final int DOT_TIMEOUT_MS = 2000;

    /**
     * Resolve {@code host} against the bootstrap servers ONLY — the system
     * resolver is never consulted.
     *
     * Order: 1) DoT (TLS:853, encrypted — immune to plaintext-UDP53 hijacking),
     * 2) plain UDP:53 fallback (for networks that block 853). A poisoned UDP
     * answer can never yield a fake DoH result: the subsequent DoH connection
     * validates the endpoint certificate against the endpoint hostname, so a
     * wrong bootstrap IP simply fails closed.
     */
    private InetAddress bootstrapResolve(String[] servers, String host) throws DohException {
        long deadline = System.currentTimeMillis() + BOOTSTRAP_BUDGET_MS;
        DohException last = null;
        for (String server : servers) {
            if (System.currentTimeMillis() >= deadline) break; // v1.0.13 budget
            try {
                return dotResolve(server, host);
            } catch (DohException de) {
                last = de;
            }
        }
        for (String server : servers) {
            if (System.currentTimeMillis() >= deadline) break; // v1.0.13 budget
            try {
                return udpResolve(server, host);
            } catch (DohException de) {
                last = de;
            }
        }
        throw last != null ? last : new DohException("bootstrap failed");
    }

    /** Encrypted bootstrap: DNS-over-TLS (wire query with 2-byte length prefix). */
    private InetAddress dotResolve(String server, String host) throws DohException {
        Socket raw = null;
        SSLSocket sock = null;
        try {
            int id = ThreadLocalRandom.current().nextInt(0x10000);
            byte[] q = DnsMessage.buildQueryA(host, id);
            raw = new Socket();
            raw.connect(new InetSocketAddress(server, 853), DOT_TIMEOUT_MS);
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            sock = (SSLSocket) f.createSocket(raw, BOOTSTRAP_DOT_NAME, 853, true);
            sock.setSoTimeout(DOT_TIMEOUT_MS);
            SSLParameters p = sock.getSSLParameters();
            p.setServerNames(Collections.singletonList(new SNIHostName(BOOTSTRAP_DOT_NAME)));
            p.setEndpointIdentificationAlgorithm("HTTPS"); // strict cert + hostname
            sock.setSSLParameters(p);
            sock.startHandshake();
            OutputStream os = sock.getOutputStream();
            os.write(new byte[]{(byte) (q.length >> 8), (byte) q.length});
            os.write(q);
            os.flush();
            InputStream in = sock.getInputStream();
            int hi = in.read(), lo = in.read();
            if (hi < 0 || lo < 0) throw new DohException("DoT closed before length");
            int len = ((hi & 0xFF) << 8) | (lo & 0xFF);
            if (len <= 0) throw new DohException("DoT bad length");
            byte[] buf = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(buf, off, len - off);
                if (n < 0) throw new DohException("DoT answer truncated");
                off += n;
            }
            DnsMessage.AResult r = DnsMessage.parseA(buf);
            if (r.id != (id & 0xFFFF)) throw new DohException("DoT transaction id mismatch");
            if (r.rcode != 0 || r.ips.isEmpty()) {
                throw new DohException("DoT rcode=" + r.rcode);
            }
            PLog.i(TAG, "bootstrap(DoT) " + host + " via " + server + " -> " + r.ips.get(0));
            return InetAddress.getByName(r.ips.get(0)); // literal — no lookup
        } catch (DohException de) {
            throw de;
        } catch (IOException ioe) {
            throw new DohException("DoT " + server + " failed: "
                    + ioe.getClass().getSimpleName());
        } finally {
            if (sock != null) {
                try {
                    sock.close();
                } catch (IOException ignore) {
                }
            } else if (raw != null) {
                try {
                    raw.close();
                } catch (IOException ignore) {
                }
            }
        }
    }

    /** Plain-UDP bootstrap fallback (answer verified later via DoH TLS cert). */
    private InetAddress udpResolve(String server, String host) throws DohException {
        DatagramSocket s = null;
        try {
            int id = ThreadLocalRandom.current().nextInt(0x10000);
            byte[] q = DnsMessage.buildQueryA(host, id);
            s = new DatagramSocket();
            s.setSoTimeout(UDP_TIMEOUT_MS);
            s.connect(new InetSocketAddress(server, 53));
            s.send(new DatagramPacket(q, q.length));
            byte[] buf = new byte[4096];
            DatagramPacket dp = new DatagramPacket(buf, buf.length);
            s.receive(dp);
            DnsMessage.AResult r = DnsMessage.parseA(
                    Arrays.copyOf(dp.getData(), dp.getLength()));
            if (r.id == (id & 0xFFFF) && r.rcode == 0 && !r.ips.isEmpty()) {
                PLog.i(TAG, "bootstrap(UDP) " + host + " via " + server + " -> " + r.ips.get(0));
                return InetAddress.getByName(r.ips.get(0)); // literal — no lookup
            }
            throw new DohException("bootstrap answer invalid from " + server);
        } catch (DohException de) {
            throw de;
        } catch (IOException ioe) {
            throw new DohException("bootstrap " + server + " failed: "
                    + ioe.getClass().getSimpleName());
        } finally {
            if (s != null) s.close();
        }
    }

    /** Minimal HTTP/1.1 POST over the established TLS socket; returns the body. */
    private byte[] httpPost(SSLSocket sock, String host, String path, byte[] msg)
            throws DohException, IOException {
        OutputStream os = sock.getOutputStream();
        String head = "POST " + path + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Content-Type: application/dns-message\r\n"
                + "Accept: application/dns-message\r\n"
                + "User-Agent: MiliConfig/" + Constants.VERSION_NAME + " (Android)\r\n"
                + "Content-Length: " + msg.length + "\r\n"
                + "Connection: close\r\n\r\n";
        os.write(head.getBytes(StandardCharsets.ISO_8859_1));
        os.write(msg);
        os.flush();

        InputStream in = sock.getInputStream();
        // headers (bounded, byte-wise like LocalProxy.readHead)
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        int state = 0, count = 0;
        while (count++ < 32768) {
            int c = in.read();
            if (c < 0) throw new DohException("endpoint closed before headers");
            hb.write(c);
            if (c == '\r') state = (state == 2) ? 3 : 1;
            else if (c == '\n') state = (state == 3) ? 4 : (state == 1 ? 2 : 0);
            else state = 0;
            if (state == 4) break;
        }
        String headers = hb.toString("ISO-8859-1");
        String statusLine = headers.split("\r\n", 2)[0];
        int sp = statusLine.indexOf(' ');
        int code = 0;
        try {
            code = Integer.parseInt(statusLine.substring(sp + 1, sp + 4));
        } catch (RuntimeException e) {
            throw new DohException("bad endpoint status line");
        }
        if (code != 200) throw new DohException("DoH endpoint returned HTTP " + code);

        int contentLength = -1;
        for (String line : headers.split("\r\n")) {
            int ci = line.indexOf(':');
            if (ci > 0 && line.substring(0, ci).trim().equalsIgnoreCase("Content-Length")) {
                try {
                    contentLength = Integer.parseInt(line.substring(ci + 1).trim());
                } catch (NumberFormatException ignore) {
                }
            }
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (contentLength >= 0) {
            if (contentLength > MAX_RESPONSE_BYTES) throw new DohException("DoH response too large");
            byte[] tmp = new byte[4096];
            while (body.size() < contentLength) {
                int want = Math.min(tmp.length, contentLength - body.size());
                int n = in.read(tmp, 0, want);
                if (n < 0) throw new DohException("DoH response truncated");
                body.write(tmp, 0, n);
            }
        } else {
            // Connection: close → read until EOF
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) > 0) {
                if (body.size() + n > MAX_RESPONSE_BYTES) throw new DohException("DoH response too large");
                body.write(tmp, 0, n);
            }
        }
        return body.toByteArray();
    }

    // ---- persistent host→IP cache (no JSON dependency) ----
    // Line format: host|expireAtMillis|neg(0|1)|ip1,ip2,...  (≤64 newest hosts)

    /** TTL of the build-time baked edge seeds (anycast edges are stable). */
    private static final long BAKED_TTL_SECONDS = 24 * 3600L;

    /**
     * First-run DNS-free bootstrap. Approved hosts start from the build-time
     * baked Cloudflare edge IPs ({@link Constants#edgeIpsFor}) — on a network
     * where every encrypted resolver is blocked AND the system resolver is
     * poisoned, this is the only path that works BEFORE the first successful
     * session. Persisted answers from real sessions always win; a stale baked
     * IP fails the caller's TCP connect and lands on the cooldown via
     * {@link #reportConnectFailure} — it can never stick for 24h (v1.0.11 bug)
     * and can never forge content (TLS validates the hostname end-to-end).
     */
    private void seedBaked() {
        long now = System.currentTimeMillis();
        for (String h : Constants.DEFAULT_APPROVED_DOMAINS) {
            CacheEntry cur = cache.get(h);
            if (cur != null && cur.expireAt > now) continue;
            InetAddress[] ips = bakedIps(h);
            if (ips == null) continue;
            InetAddress[] usable = filterCooldown(ips);
            if (usable.length == 0) continue; // every baked IP on failure cooldown
            cache.put(h, new CacheEntry(usable, now + BAKED_TTL_SECONDS * 1000L, false, "baked"));
        }
    }

    /** Literal baked IPs for a host, or null (never a DNS lookup). */
    private static InetAddress[] bakedIps(String h) {
        String[] raw = Constants.edgeIpsFor(h);
        if (raw == null || raw.length == 0) return null;
        try {
            return literalIps(raw);
        } catch (DohException de) {
            return null;
        }
    }

    private void seedFromPersist() {
        if (persist == null) return;
        try {
            String raw = persist.load();
            if (raw == null || raw.isEmpty()) return;
            long now = System.currentTimeMillis();
            for (String line : raw.split("\n")) {
                String[] f = line.split("\\|", 4);
                if (f.length != 4 || f[0].isEmpty()) continue;
                long exp;
                try {
                    exp = Long.parseLong(f[1]);
                } catch (NumberFormatException nfe) {
                    continue;
                }
                if (exp <= now) continue;
                boolean neg = "1".equals(f[2]);
                List<InetAddress> ips = new ArrayList<>();
                if (!neg) {
                    for (String ip : f[3].split(",")) {
                        if (ip.isEmpty()) continue;
                        try {
                            ips.add(InetAddress.getByName(ip)); // literal — no lookup
                        } catch (IOException ignore) {
                        }
                    }
                    if (ips.isEmpty()) continue;
                }
                cache.put(f[0], new CacheEntry(ips.toArray(new InetAddress[0]), exp, neg, "persist"));
            }
            PLog.i(TAG, "persisted IP cache seeded (" + cache.size() + " hosts)");
        } catch (Exception ignore) {
        }
    }

    private void savePersist() {
        if (persist == null) return;
        try {
            StringBuilder sb = new StringBuilder(512);
            int count = 0;
            for (ConcurrentHashMap.Entry<String, CacheEntry> en : cache.entrySet()) {
                if (count++ >= 64) break;
                CacheEntry c = en.getValue();
                sb.append(en.getKey()).append('|').append(c.expireAt).append('|')
                        .append(c.negative ? '1' : '0').append('|');
                if (!c.negative) {
                    for (int i = 0; i < c.ips.length; i++) {
                        if (i > 0) sb.append(',');
                        sb.append(c.ips[i].getHostAddress());
                    }
                }
                sb.append('\n');
            }
            persist.save(sb.toString());
        } catch (Exception ignore) {
        }
    }

    /** Cache size (diagnostics). */
    public int cacheSize() {
        return cache.size();
    }

    /** True when a (non-expired) cached answer exists (diagnostics/tests). */
    public boolean hasCachedAnswer(String host) {
        CacheEntry e = cache.get(host == null ? "" : host.trim()
                .toLowerCase(Locale.ROOT).replaceAll("\\.$", ""));
        return e != null && e.expireAt > System.currentTimeMillis();
    }

    /** Debug helper. */
    @Override
    public String toString() {
        return "DohClient{" + endpoint
                + ", cached=" + Arrays.toString(cache.keySet().toArray()) + "}";
    }
}
