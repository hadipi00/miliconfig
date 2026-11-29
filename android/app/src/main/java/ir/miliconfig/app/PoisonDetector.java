package ir.miliconfig.app;

import java.net.Inet6Address;
import java.net.InetAddress;

/**
 * System-DNS answer sanity checks (PURE, no android imports; JVM-testable).
 *
 * The system resolver is the LAST resort of the DoH chain (used only when
 * every encrypted resolver failed). Its answers on a tampered network are the
 * classic poisoning vector: block pages on private / bogon space instead of
 * the real server. The end-to-end TLS verification keeps a poisoned answer
 * harmless (it can never forge content), but connecting to a bogus IP wastes
 * seconds and hides the real cause behind a confusing TLS error. This class
 * flags obviously bogus answers FIRST so the chain can fail fast and the
 * diagnostics screen can report "system DNS looks poisoned" honestly.
 *
 * Deliberately generic (no operator-specific block-page IPs hard-coded):
 * an answer is bogus when it points into non-routable / reserved space for
 * a public hostname that should never resolve there.
 */
public final class PoisonDetector {

    /** Verdict of one system-resolver answer set. */
    public enum Verdict {
        OK("ok"),                     // every answer is routable public space
        SUSPECT("suspect"),           // some answers bogus (filtered out)
        POISONED("poisoned");         // every answer bogus — resolution unusable

        public final String key;

        Verdict(String key) {
            this.key = key;
        }
    }

    private PoisonDetector() {
    }

    /**
     * True when the address can never be the real server of a public
     * website: loopback / private / link-local / CGNAT / reserved ranges.
     */
    public static boolean isBogus(InetAddress a) {
        if (a == null) return true;
        if (a.isLoopbackAddress() || a.isAnyLocalAddress()
                || a.isLinkLocalAddress() || a.isSiteLocalAddress()
                || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (a instanceof Inet6Address) {
            // unique-local fc00::/7 (not covered by isSiteLocalAddress)
            return (b[0] & 0xFE) == 0xFC;
        }
        if (b.length != 4) return true; // unexpected address family
        int o1 = b[0] & 0xFF, o2 = b[1] & 0xFF;
        if (o1 == 0) return true;                    // 0.0.0.0/8 ("this network")
        if (o1 == 100 && o2 >= 64 && o2 <= 127) return true; // 100.64/10 CGNAT
        if (o1 == 192 && o2 == 0) return true;       // 192.0.0/24 + 192.0.2/24 TEST-NET-1
        if (o1 == 198 && (o2 == 18 || o2 == 19)) return true;    // benchmarking
        if (o1 == 198 && o2 == 51) return true;      // 198.51.100/24 TEST-NET-2
        if (o1 == 203 && o2 == 0) return true;       // 203.0.113/24 TEST-NET-3
        if (o1 >= 240) return true;                  // 240/4 reserved + broadcast
        return false;
    }

    /** Count of bogus answers in the set. */
    public static int countBogus(InetAddress[] answers) {
        if (answers == null) return 0;
        int n = 0;
        for (InetAddress a : answers) {
            if (isBogus(a)) n++;
        }
        return n;
    }

    /**
     * Verdict for a system-resolver answer set of a PUBLIC host:
     * all bogus → POISONED; some bogus → SUSPECT; none → OK.
     * Empty input counts as POISONED (nothing usable).
     */
    public static Verdict verdict(InetAddress[] answers) {
        if (answers == null || answers.length == 0) return Verdict.POISONED;
        int bogus = countBogus(answers);
        if (bogus == answers.length) return Verdict.POISONED;
        return bogus > 0 ? Verdict.SUSPECT : Verdict.OK;
    }

    /** Answers with bogus entries removed (empty result when all bogus). */
    public static InetAddress[] filter(InetAddress[] answers) {
        if (answers == null || answers.length == 0) return new InetAddress[0];
        java.util.List<InetAddress> out = new java.util.ArrayList<>();
        for (InetAddress a : answers) {
            if (!isBogus(a)) out.add(a);
        }
        return out.toArray(new InetAddress[0]);
    }
}
