package ir.miliconfig.app;

/**
 * Build-time constants (PURE, no android imports).
 *
 * NOTE: API_BASE_DEFAULT is replaced at release build time via the build
 * script argument (API_BASE env var — scripts/build_android.sh does the
 * replacement on a temp copy; the committed source keeps the placeholder).
 */
public final class Constants {

    /** Backend base URL — replaced at release build via build script arg. */
    public static final String API_BASE_DEFAULT = "https://miliconfig-api.NOT-SET-YET.workers.dev";

    public static final String VERSION_NAME = "1.0.13";
    public static final int VERSION_CODE = 14;

    /**
     * The one website the app opens in its WebView. The panel is served by the
     * WORKER at /panel (pages.dev is blocked on filtered networks and the old
     * worker account carries deactivation risk — the new worker is canonical).
     */
    public static final String WEBSITE_URL =
            "https://mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev/panel";

    /** The one pinned DoH endpoint (RFC 8484, application/dns-message). */
    public static final String DOH_ENDPOINT = "https://d.adguard-dns.com/dns-query";

    /**
     * v1.0.12 architecture decision: NO DNS relay exists anywhere in the
     * stack — the whole DoH engine is inside the app ({@code DohClient}),
     * independent of this backend. The worker serves ONLY the config API,
     * release management/downloads and the panel.
     */

    /** Shared UA for the pure HTTP clients (TlsHttp/DohHttp/DoH bootstrap). */
    public static final String USER_AGENT = "MiliConfig/" + VERSION_NAME + " (Android)";

    /** Default approved domains (overridden by GET /api/v1/config when reachable). */
    public static final String[] DEFAULT_APPROVED_DOMAINS = {
            "mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev",
            "mili.ewfewfewfewfewfewfe.workers.dev",   // legacy host (config API history)
            "miliconfigpro-6pp.pages.dev"             // legacy host, kept approved during transition
    };

    /**
     * Build-time baked Cloudflare edge IPs for the approved hosts (v1.0.11).
     *
     * On networks where every encrypted resolver is blocked AND the system
     * resolver is poisoned, the v1.0.10 chain had NO trustworthy first
     * bootstrap: AdGuard DoT/UDP was intercepted, direct-IP DoH was blocked,
     * the worker relay was resolved through the poisoned system resolver, so
     * the very first run failed. Seeding the real anycast edge IPs at build
     * time closes that gap — the app reaches the worker with ZERO DNS on the
     * very first run. A stale or manipulated IP can never forge content: the
     * TLS handshake validates the worker certificate against the real
     * hostname and a wrong IP simply fails closed. Captured 2026-11-22 from
     * healthy public resolvers; any successful session refreshes them via the
     * persisted host→IP cache.
     */
    public static String[] edgeIpsFor(String host) {
        String h = host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
        if (h.equals("mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev")) {
            return new String[]{"104.21.14.136", "172.67.203.122"};
        }
        if (h.equals("mili.ewfewfewfewfewfewfe.workers.dev")) {
            return new String[]{"104.21.6.14", "172.67.134.39"};
        }
        if (h.equals("miliconfigpro-6pp.pages.dev")) {
            return new String[]{"172.66.45.39", "172.66.46.217"};
        }
        return null;
    }

    private Constants() {
    }

    /** Host part of WEBSITE_URL. */
    public static String websiteHost() {
        String h = WEBSITE_URL;
        if (h.startsWith("https://")) h = h.substring(8);
        else if (h.startsWith("http://")) h = h.substring(7);
        int slash = h.indexOf('/');
        return (slash >= 0 ? h.substring(0, slash) : h).toLowerCase(java.util.Locale.ROOT);
    }
}
