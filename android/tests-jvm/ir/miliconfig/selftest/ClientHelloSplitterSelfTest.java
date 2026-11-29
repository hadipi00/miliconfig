package ir.miliconfig.selftest;

import ir.miliconfig.app.ClientHelloSplitter;


import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * JVM self-test for ClientHelloSplitter (SNI-aware fragmentation math).
 *
 * Builds realistic TLS 1.2 ClientHello records with and without the
 * server_name extension and asserts the split lands mid-hostname, that the
 * two fragments reassemble to the exact original bytes, and that malformed
 * input is never fragmented into garbage (and never throws).
 */
public class ClientHelloSplitterSelfTest {

    private static int failures = 0;

    public static void main(String[] args) {
        String host = "miliconfigpro-6pp.pages.dev";

        // ---- case 1: realistic ClientHello WITH SNI → split inside hostname ----
        byte[] ch = ClientHelloBuilder.build(host, true, 0);
        int split = ClientHelloSplitter.splitPoint(ch, ch.length);
        int nameStart = ch.length - host.length(); // hostname occupies the tail (SNI ext is last)
        check("split lands after hostname start", true, split > nameStart && split < ch.length);
        check("split is strictly mid-hostname", true,
                split >= nameStart + 1 && split <= ch.length - 1);
        byte[][] parts = split(ch, split);
        check("fragments reassemble exactly", true,
                Arrays.equals(ch, join(parts[0], parts[1])));

        // ---- case 2: ClientHello WITHOUT SNI → header split (5), still valid ----
        byte[] chNoSni = ClientHelloBuilder.build("example.test", false, 0);
        int split2 = ClientHelloSplitter.splitPoint(chNoSni, chNoSni.length);
        check("no-SNI → header split=5", 5, split2);
        byte[][] parts2 = split(chNoSni, split2);
        check("no-SNI fragments reassemble exactly", true,
                Arrays.equals(chNoSni, join(parts2[0], parts2[1])));

        // ---- case 3: plain (non-TLS) data → no fragmentation ----
        byte[] plain = "ping-from-client".getBytes(StandardCharsets.US_ASCII);
        check("non-TLS burst → 0", 0, ClientHelloSplitter.splitPoint(plain, plain.length));

        // ---- case 4: tiny burst → 0 ----
        byte[] tiny = {0x16};
        check("too small → 0", 0, ClientHelloSplitter.splitPoint(tiny, tiny.length));

        // ---- case 5: truncated ClientHello → 0 or 5, never throws ----
        byte[] cut = Arrays.copyOf(ch, 10);
        int split5 = ClientHelloSplitter.splitPoint(cut, cut.length);
        check("truncated → 0 or 5", true, split5 == 0 || split5 == 5);

        // ---- case 6: garbage behind 0x16 → 0 or 5, never throws ----
        byte[] garbage = new byte[40];
        garbage[0] = 0x16;
        for (int i = 1; i < garbage.length; i++) garbage[i] = (byte) (i * 7);
        int split6 = ClientHelloSplitter.splitPoint(garbage, garbage.length);
        check("garbage → 0 or 5", true, split6 == 0 || split6 == 5);

        // ---- case 7: Chrome-like size (~400B, padded extension before SNI) ----
        byte[] big = ClientHelloBuilder.build(host, true, 320);
        check("big record len sanity", true, big.length > 400);
        int bigNameStart = big.length - host.length();
        int split7 = ClientHelloSplitter.splitPoint(big, big.length);
        check("big record splits mid-hostname", true,
                split7 > bigNameStart && split7 < big.length);

        if (failures > 0) {
            System.out.println("ClientHelloSplitterSelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("ClientHelloSplitterSelfTest: all assertions passed");
    }

    // ---- helpers ----

    private static byte[][] split(byte[] d, int at) {
        byte[] a = Arrays.copyOfRange(d, 0, at);
        byte[] b = Arrays.copyOfRange(d, at, d.length);
        return new byte[][]{a, b};
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void check(String name, Object expected, Object actual) {
        if (expected == null ? actual == null : expected.equals(actual)) {
            System.out.println("  ok  " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name + ": expected " + expected + " got " + actual);
        }
    }

    private static void check(String name, boolean expected, boolean actual) {
        check(name, (Object) expected, (Object) actual);
    }
}
