package ir.miliconfig.app;

import java.net.InetAddress;

/**
 * DohClient failure-feedback + poison-rejection (JVM, NO network).
 * Lives in ir.miliconfig.app for the package-private systemLastResort hook.
 */
public class DohFailFeedbackSelfTest {

    static int fails = 0;

    static void check(boolean cond, String name) {
        if (cond) {
            System.out.println("PASS " + name);
        } else {
            System.out.println("FAIL " + name);
            fails++;
        }
    }

    public static void main(String[] args) throws Exception {
        DohClient c = new DohClient(); // no persist sink; baked seeds only — no network

        String legacy = "mili.ewfewfewfewfewfewfe.workers.dev";
        String[] baked = Constants.edgeIpsFor(legacy);
        check(baked != null && baked.length == 2, "baked ips exist for legacy host");
        check(c.hasCachedAnswer(legacy), "baked seed present");

        InetAddress ip1 = InetAddress.getByName(baked[0]);
        InetAddress ip2 = InetAddress.getByName(baked[1]);

        // per-IP failure feedback: cooldown the dead IP, keep the cached answer
        c.reportConnectFailure(legacy, ip1);
        check(DohClient.ipOnCooldown(baked[0]), "failed ip cooled down");
        check(!DohClient.ipOnCooldown(baked[1]), "healthy ip untouched");
        check(c.hasCachedAnswer(legacy), "entry alive while a usable ip remains");

        // exhausting every candidate (ip == null) evicts the dead answer
        c.reportConnectFailure(legacy, ip2);
        check(DohClient.ipOnCooldown(baked[1]), "second failed ip cooled down");
        c.reportConnectFailure(legacy, null);
        check(!c.hasCachedAnswer(legacy), "entry evicted when all candidates fail");

        // an unrelated ip failure must NOT evict another host's entry
        String panel = "mili.sacscsacscascsacsacscvfvdsvdsv.workers.dev";
        check(c.hasCachedAnswer(panel), "panel baked seed present");
        c.reportConnectFailure(panel, InetAddress.getByName("203.0.113.9"));
        check(c.hasCachedAnswer(panel), "per-ip failure keeps entry");
        c.reportConnectFailure(panel, InetAddress.getByName("203.0.113.9"));
        check(c.hasCachedAnswer(panel), "null-evict of unknown host is a no-op on others");

        // system last resort: all-bogus answers rejected as poisoned
        InetAddress[] bogus = {InetAddress.getByName("10.10.34.36"),
                InetAddress.getByName("192.168.5.5")};
        try {
            c.systemLastResort("x.example.com", bogus,
                    new DohClient.DohException("chain failed"),
                    System.currentTimeMillis());
            check(false, "poisoned system answers rejected");
        } catch (DohClient.DohException de) {
            check(de.getMessage().contains("poisoned"), "poisoned system answers rejected");
        }

        // mixed answers filtered, clean answer kept
        InetAddress[] mixed = {InetAddress.getByName("104.21.6.14"),
                InetAddress.getByName("10.0.0.9")};
        InetAddress[] out = c.systemLastResort("y.example.com", mixed,
                new DohClient.DohException("chain failed"), System.currentTimeMillis());
        check(out.length == 1 && out[0].getHostAddress().equals("104.21.6.14"),
                "mixed system answers filtered");

        // clean answers pass through and land in the cache as source=system
        InetAddress[] clean = {InetAddress.getByName("172.67.134.39")};
        InetAddress[] out2 = c.systemLastResort("z.example.com", clean,
                new DohClient.DohException("chain failed"), System.currentTimeMillis());
        check(out2.length == 1, "clean system answers accepted");
        check(c.diagCache().contains("z.example.com=1ip/system"), "system source recorded");

        if (fails == 0) System.out.println("DohFailFeedbackSelfTest ALL PASS");
        System.exit(fails == 0 ? 0 : 1);
    }
}
