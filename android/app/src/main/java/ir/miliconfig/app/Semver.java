package ir.miliconfig.app;

import java.util.Locale;

/**
 * Minimal semantic-version utilities (PURE, no android imports).
 * Accepts MAJOR.MINOR.PATCH with an optional leading "v"/"V" and an optional
 * prerelease/build suffix ("1.2.3-beta.1+build5"). Numeric parts only.
 */
public final class Semver {

    private Semver() {
    }

    /** True when s is a parseable MAJOR.MINOR.PATCH version. */
    public static boolean isSemver(String s) {
        return parse(s) != null;
    }

    /**
     * Compares a vs b (both must be semver). Returns -1, 0 or 1.
     * A prerelease sorts BEFORE its release (1.2.3-beta < 1.2.3), per SemVer 2.0.0.
     * Throws IllegalArgumentException when either input is not a semver.
     */
    public static int compare(String a, String b) {
        long[] pa = parse(a);
        long[] pb = parse(b);
        if (pa == null) throw new IllegalArgumentException("not a semver: " + a);
        if (pb == null) throw new IllegalArgumentException("not a semver: " + b);
        for (int i = 0; i < 3; i++) {
            if (pa[i] != pb[i]) return pa[i] < pb[i] ? -1 : 1;
        }
        boolean preA = pa[3] != 0; // 1 when the version carries a prerelease
        boolean preB = pb[3] != 0;
        if (preA == preB) return 0;
        return preA ? -1 : 1;
    }

    /**
     * Parse "MAJOR.MINOR.PATCH[-pre][+build]".
     * Returns {major, minor, patch, hasPrerelease} or null when invalid.
     */
    static long[] parse(String s) {
        if (s == null) return null;
        String t = s.trim().toLowerCase(Locale.ROOT);
        if (t.startsWith("v")) t = t.substring(1);
        int plus = t.indexOf('+');
        if (plus >= 0) t = t.substring(0, plus);
        String pre = null;
        int dash = t.indexOf('-');
        if (dash >= 0) {
            pre = t.substring(dash + 1);
            t = t.substring(0, dash);
            if (pre.isEmpty()) return null;
            for (char c : pre.toCharArray()) {
                if (!isCoreChar(c) && c != '.' && c != '-') return null;
            }
        }
        String[] parts = t.split("\\.");
        if (parts.length != 3) return null;
        long[] out = new long[4];
        for (int i = 0; i < 3; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 10) return null;
            long v = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') return null;
                if (j == 0 && p.length() > 1 && c == '0') return null; // no leading zeros
                v = v * 10 + (c - '0');
            }
            out[i] = v;
        }
        out[3] = pre != null ? 1 : 0;
        return out;
    }

    private static boolean isCoreChar(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z');
    }
}
