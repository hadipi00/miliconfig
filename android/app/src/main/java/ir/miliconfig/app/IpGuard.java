package ir.miliconfig.app;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Locale;

/**
 * SSRF / DNS-rebinding guard (PURE, no android imports).
 *
 * Every IP the DoH resolver hands to the local proxy is checked here before a
 * tunnel is opened: private, loopback, link-local (incl. the cloud metadata
 * address 169.254.169.254), CGNAT, benchmark and unique-local ranges are
 * rejected — an approved-domain name must never resolve to "internal" space.
 *
 * The allowPrivateForTest constructor flag exists ONLY for the JVM self-tests
 * (the echo-target runs on 127.0.0.1); production code always uses false.
 */
public final class IpGuard {

    private final boolean allowPrivateForTest;

    /** Production guard: all private/internal ranges forbidden. */
    public IpGuard() {
        this(false);
    }

    /** allowPrivateForTest=true relaxes private ranges for self-tests ONLY. */
    public IpGuard(boolean allowPrivateForTest) {
        this.allowPrivateForTest = allowPrivateForTest;
    }

    /** True when the address must NOT be tunneled to. */
    public boolean isForbidden(InetAddress a) {
        if (a == null) return true;
        if (a.isAnyLocalAddress()) return true;          // 0.0.0.0 / :: — wildcard, never a destination
        if (a.isMulticastAddress()) return true;          // 224/4, ff00::/8
        if (allowPrivateForTest) return false;            // tests only: loopback/private allowed

        if (a.isLoopbackAddress()) return true;           // 127/8, ::1
        if (a.isLinkLocalAddress()) return true;          // 169.254/16 (incl. 169.254.169.254), fe80::/10
        if (a.isSiteLocalAddress()) return true;          // 10/8, 172.16/12, 192.168/16, fec0::/10

        if (a instanceof Inet4Address) {
            byte[] b = a.getAddress();
            // CGNAT 100.64/10
            if ((b[0] & 0xFF) == 100 && (b[1] & 0xFF) >= 64 && (b[1] & 0xFF) <= 127) return true;
            // Benchmark 198.18/15
            if ((b[0] & 0xFF) == 198 && (b[1] & 0xFF) >= 18 && (b[1] & 0xFF) <= 19) return true;
            return false;
        }
        if (a instanceof Inet6Address) {
            byte[] b = a.getAddress();
            // IPv6 unique-local fc00::/7 (fc00..fdff)
            if ((b[0] & 0xFE) == 0xFC) return true;
            // IPv4-mapped IPv6 (::ffff:0:0/96) — re-check the embedded IPv4
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (b[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && b[10] == (byte) 0xff && b[11] == (byte) 0xff) {
                try {
                    InetAddress v4 = InetAddress.getByAddress(
                            new byte[]{b[12], b[13], b[14], b[15]});
                    return isForbidden(v4);
                } catch (Exception ignore) {
                    return true;
                }
            }
            return false;
        }
        return true; // unknown address family: fail closed
    }

    /** Literal-IP convenience check — never performs a DNS lookup. */
    public boolean isForbiddenLiteral(String ip) {
        if (ip == null || ip.isEmpty()) return true;
        String t = ip.trim().toLowerCase(Locale.ROOT);
        // literal-looking only: hex digits, dots, colons (no hostnames!)
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || c == '.' || c == ':' || c == '%';
            if (!ok) return true; // anything else is not a literal: fail closed
        }
        try {
            return isForbidden(InetAddress.getByName(t)); // literal → no DNS involved
        } catch (Exception e) {
            return true;
        }
    }
}
