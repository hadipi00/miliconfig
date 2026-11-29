package ir.miliconfig.app;

import java.util.Locale;
import java.util.Set;

/**
 * Allowlist / URL helpers (PURE, no android imports) — the single source of
 * the "approved domain" matcher used by both LocalProxy (CONNECT targets) and
 * MainActivity (WebView navigation policy).
 */
public final class WebLinks {

    private WebLinks() {
    }

    /** Lowercased host of a URL string, or null when unparseable. */
    public static String hostOf(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            java.net.URI u = java.net.URI.create(url.trim());
            String h = u.getHost();
            return h == null ? null : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * True when host is an exact allowlist entry or a subdomain of one
     * ("a.b.approved.com" matches "approved.com" via endsWith(".approved.com")).
     * Subdomain match checks label boundaries so "evilapproved.com" never passes.
     */
    public static boolean isApproved(String host, Set<String> approvedDomains) {
        if (host == null || host.isEmpty() || approvedDomains == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        for (String d : approvedDomains) {
            if (d == null || d.isEmpty()) continue;
            String dom = d.trim().toLowerCase(Locale.ROOT);
            if (h.equals(dom) || h.endsWith("." + dom)) return true;
        }
        return false;
    }

    /** True for http/https schemes. */
    public static boolean isHttpLike(String scheme) {
        if (scheme == null) return false;
        String s = scheme.toLowerCase(Locale.ROOT);
        return s.equals("http") || s.equals("https");
    }
}
