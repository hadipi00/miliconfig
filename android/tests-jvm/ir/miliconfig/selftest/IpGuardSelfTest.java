package ir.miliconfig.selftest;

import ir.miliconfig.app.IpGuard;

import java.net.InetAddress;

/**
 * JVM self-test: IpGuard boundary behavior (loopback, private, CGNAT,
 * benchmark, metadata, multicast, unique-local, IPv4-mapped IPv6).
 */
public class IpGuardSelfTest {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        IpGuard strict = new IpGuard();            // production: allowPrivateForTest=false
        IpGuard lax = new IpGuard(true);           // tests only

        // FORBIDDEN under the strict guard
        forbidden(strict, "127.0.0.1", "loopback v4");
        forbidden(strict, "127.9.9.9", "loopback range");
        forbidden(strict, "0.0.0.0", "any-local");
        forbidden(strict, "10.0.0.7", "10/8");
        forbidden(strict, "172.16.5.4", "172.16/12");
        forbidden(strict, "192.168.1.5", "192.168/16");
        forbidden(strict, "169.254.169.254", "cloud metadata");
        forbidden(strict, "100.64.0.1", "CGNAT lo");
        forbidden(strict, "100.127.255.255", "CGNAT hi");
        forbidden(strict, "198.18.0.1", "benchmark lo");
        forbidden(strict, "198.19.255.255", "benchmark hi");
        forbidden(strict, "224.0.0.1", "multicast");
        forbidden(strict, "::1", "loopback v6");
        forbidden(strict, "fe80::1", "link-local v6");
        forbidden(strict, "fc00::1", "unique-local fc");
        forbidden(strict, "fd12:3456::1", "unique-local fd");
        forbidden(strict, "ff02::1", "multicast v6");
        // literal helper: private literal forbidden; hostname-form fails closed
        check("literal private forbidden", true,
                strict.isForbiddenLiteral("192.168.1.5"));
        check("literal public allowed", false, strict.isForbiddenLiteral("9.9.9.9"));
        check("literal hostname fails closed", true,
                strict.isForbiddenLiteral("example.test"));

        // ALLOWED (public internet space)
        allowed(strict, "93.184.216.34", "public v4");
        allowed(strict, "1.1.1.1", "public v4 2");
        allowed(strict, "2606:2800:220:1:248:1893:25c8:1946", "public v6");

        // lax guard (tests only): loopback/private allowed, wildcard+multicast never
        allowed(lax, "127.0.0.1", "lax loopback");
        allowed(lax, "192.168.1.5", "lax private");
        forbidden(lax, "0.0.0.0", "lax any-local still forbidden");
        forbidden(lax, "224.0.0.1", "lax multicast still forbidden");

        if (failures > 0) {
            System.out.println("IpGuardSelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("IpGuardSelfTest: all assertions passed");
    }

    private static void forbidden(IpGuard g, String ip, String name) throws Exception {
        forbidden(g, ip, name, true);
    }

    private static void forbidden(IpGuard g, String ip, String name,
                                  boolean requireLiteral) throws Exception {
        InetAddress a = InetAddress.getByName(ip);
        boolean lit = requireLiteral ? g.isForbiddenLiteral(ip) : g.isForbidden(a);
        check(name + " (inet)", true, g.isForbidden(a));
        if (requireLiteral) check(name + " (literal)", true, lit);
    }

    private static void allowed(IpGuard g, String ip, String name) throws Exception {
        check(name + " (inet)", false, g.isForbidden(InetAddress.getByName(ip)));
    }

    private static void check(String name, boolean expected, boolean actual) {
        if (expected != actual) {
            failures++;
            System.out.println("  FAIL " + name + ": expected " + expected + " got " + actual);
        } else {
            System.out.println("  ok  " + name);
        }
    }
}
