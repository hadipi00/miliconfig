package ir.miliconfig.selftest;

import ir.miliconfig.app.Semver;

/**
 * JVM self-test: Semver.compare (10 comparison cases) + isSemver validity.
 */
public class SemverSelfTest {

    private static int failures = 0;

    public static void main(String[] args) {
        // ---- 10 comparison cases ----
        cmp("1.0.0 < 2.0.0", -1, "1.0.0", "2.0.0");
        cmp("2.0.0 > 1.0.0", 1, "2.0.0", "1.0.0");
        cmp("1.0.0 == 1.0.0", 0, "1.0.0", "1.0.0");
        cmp("1.2.3 < 1.10.0", -1, "1.2.3", "1.10.0");   // numeric, not lexicographic
        cmp("1.0.1 > 1.0.0-rc.1", 1, "1.0.1", "1.0.0-rc.1");
        cmp("prerelease < release", -1, "1.0.0-beta", "1.0.0");
        cmp("v-prefix equal", 0, "v1.2.3", "1.2.3");
        cmp("major beats patch", 1, "2.0.0", "1.9.9");
        cmp("minor beats patch", 1, "1.2.0", "1.1.9");
        cmp("build suffix equal", 0, "1.0.0+build5", "1.0.0");

        // ---- invalid inputs ----
        invalid("1.0");
        invalid("1.0.x");
        invalid("a.b.c");
        invalid("");
        invalid(null);
        invalid("1.0.0.0.0");
        invalid("01.2.3");        // leading zero
        invalid("1.2.3 beta");    // space
        valid("1.2.3-beta.1+build5");
        valid("v2.10.255");

        if (failures > 0) {
            System.out.println("SemverSelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("SemverSelfTest: all assertions passed");
    }

    private static void cmp(String name, int expected, String a, String b) {
        int actual = Semver.compare(a, b);
        // normalize to sign
        int sign = Integer.compare(actual, 0);
        if (sign != expected) {
            failures++;
            System.out.println("  FAIL " + name + ": expected " + expected + " got " + actual);
        } else {
            System.out.println("  ok  " + name);
        }
    }

    private static void invalid(String s) {
        if (Semver.isSemver(s)) {
            failures++;
            System.out.println("  FAIL isSemver('" + s + "') should be false");
        } else {
            System.out.println("  ok  invalid rejected: '" + s + "'");
        }
    }

    private static void valid(String s) {
        if (!Semver.isSemver(s)) {
            failures++;
            System.out.println("  FAIL isSemver('" + s + "') should be true");
        } else {
            System.out.println("  ok  valid accepted: '" + s + "'");
        }
    }
}
