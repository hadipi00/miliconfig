package ir.miliconfig.selftest;

import ir.miliconfig.app.PoisonDetector;

import java.net.InetAddress;

/**
 * PoisonDetector — bogus (reserved/private/non-routable) system-DNS answers
 * must be flagged, real public IPs must pass, verdicts must be exact.
 */
public class PoisonDetectorSelfTest {

    static int fails = 0;

    static void check(boolean cond, String name) {
        if (cond) {
            System.out.println("PASS " + name);
        } else {
            System.out.println("FAIL " + name);
            fails++;
        }
    }

    static InetAddress ip(String s) throws Exception {
        return InetAddress.getByName(s); // literal — no lookup
    }

    public static void main(String[] args) throws Exception {
        // real public answers must be clean
        check(!PoisonDetector.isBogus(ip("104.21.14.136")), "public-cf-edge clean");
        check(!PoisonDetector.isBogus(ip("1.2.3.4")), "public-1 clean");
        check(!PoisonDetector.isBogus(ip("172.67.203.122")), "public-cf2 clean");
        check(!PoisonDetector.isBogus(ip("8.8.8.8")), "public-dns clean");

        // bogons: private / loopback / CGNAT / TEST-NETs / reserved / ULA
        check(PoisonDetector.isBogus(ip("10.10.34.36")), "private-10 bogus");
        check(PoisonDetector.isBogus(ip("192.168.1.1")), "private-192 bogus");
        check(PoisonDetector.isBogus(ip("127.0.0.1")), "loopback bogus");
        check(PoisonDetector.isBogus(ip("169.254.1.2")), "linklocal bogus");
        check(PoisonDetector.isBogus(ip("100.64.1.1")), "cgnat bogus");
        check(PoisonDetector.isBogus(ip("192.0.2.9")), "testnet1 bogus");
        check(PoisonDetector.isBogus(ip("198.51.100.7")), "testnet2 bogus");
        check(PoisonDetector.isBogus(ip("203.0.113.5")), "testnet3 bogus");
        check(PoisonDetector.isBogus(ip("240.0.0.1")), "reserved-240 bogus");
        check(PoisonDetector.isBogus(ip("0.0.0.1")), "this-network bogus");
        check(PoisonDetector.isBogus(ip("fc00::1")), "ula-v6 bogus");

        // verdicts
        check(PoisonDetector.verdict(new InetAddress[]{ip("8.8.8.8")})
                == PoisonDetector.Verdict.OK, "verdict ok");
        check(PoisonDetector.verdict(new InetAddress[]{ip("10.0.0.2")})
                == PoisonDetector.Verdict.POISONED, "verdict all-bogus poisoned");
        check(PoisonDetector.verdict(new InetAddress[]{})
                == PoisonDetector.Verdict.POISONED, "verdict empty poisoned");
        check(PoisonDetector.verdict(new InetAddress[]{ip("8.8.8.8"), ip("10.0.0.2")})
                == PoisonDetector.Verdict.SUSPECT, "verdict mixed suspect");

        // filter keeps only routable answers
        InetAddress[] f = PoisonDetector.filter(new InetAddress[]{
                ip("8.8.8.8"), ip("10.0.0.2"), ip("1.1.1.1")});
        check(f.length == 2, "filter keeps 2 of 3");

        if (fails == 0) System.out.println("PoisonDetectorSelfTest ALL PASS");
        System.exit(fails == 0 ? 0 : 1);
    }
}
