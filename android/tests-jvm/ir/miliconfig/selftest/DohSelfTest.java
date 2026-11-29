package ir.miliconfig.selftest;

import ir.miliconfig.app.DnsMessage;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;

/**
 * JVM self-test: DnsMessage wire format.
 * Builds an A query, crafts a reply with a tiny in-test response builder
 * (CNAME + compression-pointer answers), parses it back, checks IPs, TTL,
 * transaction-id roundtrip sanity and hostile/malformed inputs.
 */
public class DohSelfTest {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        queryShape();
        roundtripParse();
        idSanity();
        cnameSkipped();
        malformedInputs();
        emptyAnswer();

        if (failures > 0) {
            System.out.println("DohSelfTest: " + failures + " FAILURE(S)");
            System.exit(1);
        }
        System.out.println("DohSelfTest: all assertions passed");
    }

    // ---- 1. query shape: header + question wire bytes ----

    private static void queryShape() {
        byte[] q = DnsMessage.buildQueryA("example.test", 0x1234);
        // header: id=0x1234, flags=0x0100 (RD), QDCOUNT=1, rest 0
        check("query id hi", 0x12, q[0] & 0xFF);
        check("query id lo", 0x34, q[1] & 0xFF);
        check("query RD flag", 0x01, q[2] & 0xFF);
        check("query flags lo", 0x00, q[3] & 0xFF);
        check("qdcount hi", 0, q[4]);
        check("qdcount lo", 1, q[5]);
        check("ancount", 0, q[6]);
        // question: 7 "example" 4 "test" 0 type=A class=IN
        int p = 12;
        check("label len example", 7, q[p]);
        byte[] ex = "example".getBytes();
        for (int i = 0; i < 7; i++) {
            check("label char", ex[i], q[p + 1 + i]);
        }
        p += 8;
        check("label len test", 4, q[p]);
        byte[] te = "test".getBytes();
        for (int i = 0; i < 4; i++) {
            check("label char2", te[i], q[p + 1 + i]);
        }
        p += 5;
        check("root zero", 0, q[p]);
        check("type A hi", 0, q[p + 1]);
        check("type A lo", 1, q[p + 2]);
        check("class IN lo", 1, q[p + 4]);
        check("query length", p + 5, q.length);
    }

    // ---- 2. crafted reply (echo id + question, A answers with compression) ----

    private static byte[] reply(int id, String qname, String[][] answers) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int an = answers.length;
        put16(b, id & 0xFFFF);
        put16(b, 0x8180); // QR=1, RD=1, RA=1, rcode=0
        put16(b, 1);
        put16(b, an);
        put16(b, 0);
        put16(b, 0);
        // question (uncompressed at offset 12 → 0xC00C pointers below)
        for (String label : qname.split("\\.")) {
            byte[] l = label.getBytes();
            b.write(l.length);
            b.write(l, 0, l.length);
        }
        b.write(0);
        put16(b, DnsMessage.TYPE_A);
        put16(b, 1);
        for (String[] a : answers) {
            String type = a[0];
            if (type.equals("ptr")) {
                put16(b, 0xC00C); // compressed owner name → question name
            } else {
                b.write(2);           // single label-length byte
                b.write((byte) 'x');
                b.write((byte) 'x');
                b.write(0);           // root terminator
            }
            put16(b, type.equals("cname") ? DnsMessage.TYPE_CNAME : DnsMessage.TYPE_A);
            put16(b, 1);
            put32(b, Long.parseLong(a[1])); // ttl
            if (type.equals("a") || type.equals("ptr")) {
                String[] ip = a[2].split("\\.");
                put16(b, 4);
                for (String oct : ip) b.write(Integer.parseInt(oct));
            } else { // cname → target name (uncompressed)
                ByteArrayOutputStream nd = new ByteArrayOutputStream();
                for (String label : a[2].split("\\.")) {
                    byte[] l = label.getBytes();
                    nd.write(l.length);
                    nd.write(l, 0, l.length);
                }
                nd.write(0);
                byte[] nameBytes = nd.toByteArray();
                put16(b, nameBytes.length);
                b.write(nameBytes, 0, nameBytes.length);
            }
        }
        return b.toByteArray();
    }

    private static void roundtripParse() throws Exception {
        byte[] r = reply(0xABCD, "example.test",
                new String[][]{{"ptr", "300", "93.184.216.34"},
                        {"ptr", "120", "93.184.216.35"}});
        List<String> ips = DnsMessage.parseAAnswers(r);
        check("ips count", 2, ips.size());
        check("ip1", true, ips.contains("93.184.216.34"));
        check("ip2", true, ips.contains("93.184.216.35"));
        DnsMessage.AResult res = DnsMessage.parseA(r);
        check("minTtl", 120L, res.minTtlSeconds);
        check("rcode", 0, res.rcode);
    }

    private static void idSanity() {
        byte[] q = DnsMessage.buildQueryA("example.test", 0xBEEF);
        check("extract query id", 0xBEEF, DnsMessage.queryId(q));
        byte[] r = reply(0xBEEF, "example.test",
                new String[][]{{"ptr", "60", "1.2.3.4"}});
        check("reply echoes id", DnsMessage.queryId(q), DnsMessage.queryId(r));
        // short buffer → -1, never an AIOOBE
        check("short buffer id", -1, DnsMessage.queryId(new byte[]{1, 2, 3}));
    }

    private static void cnameSkipped() throws Exception {
        // CNAME first (owner "xx", target cname.test), then two compressed A answers
        byte[] r = reply(0x0200, "example.test",
                new String[][]{{"cname", "60", "cname.test"},
                        {"ptr", "60", "10.1.2.3"},
                        {"ptr", "60", "10.1.2.4"}});
        List<String> ips = DnsMessage.parseAAnswers(r);
        check("cname not followed", true,
                ips.equals(Arrays.asList("10.1.2.3", "10.1.2.4")));
    }

    private static void malformedInputs() {
        expectThrows("null", () -> DnsMessage.parseAAnswers(null));
        expectThrows("empty", () -> DnsMessage.parseAAnswers(new byte[0]));
        expectThrows("short", () -> DnsMessage.parseAAnswers(new byte[8]));
        // forward compression pointer (loop) → must throw, never hang
        byte[] loop = reply(1, "example.test", new String[][]{{"ptr", "60", "1.1.1.1"}});
        loop[12] = (byte) 0xC0; // corrupt: first name LENGTH byte → pointer to fwd offset
        expectThrows("bad ptr", () -> DnsMessage.parseAAnswers(loop));
        expectThrows("bad host empty", () -> DnsMessage.buildQueryA("", 1));
        expectThrows("bad host label", () -> DnsMessage.buildQueryA("a..b", 1));
        expectThrows("bad host long", () -> DnsMessage.buildQueryA(repeat("a", 64) + ".com", 1));
    }

    private static void emptyAnswer() throws Exception {
        byte[] r = reply(7, "nx.test", new String[][]{});
        check("empty answers", 0, DnsMessage.parseAAnswers(r).size());
    }

    // ---- helpers ----

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }

    interface Thunk {
        void run();
    }

    private static void expectThrows(String name, Thunk t) {
        try {
            t.run();
            fail(name + ": expected IllegalArgumentException, got none");
        } catch (IllegalArgumentException expected) {
            ok(name);
        } catch (Exception other) {
            fail(name + ": expected IllegalArgumentException, got " + other);
        }
    }

    private static void check(String name, Object expected, Object actual) {
        if (!expected.equals(actual)) {
            fail(name + ": expected " + expected + " got " + actual);
        } else {
            ok(name);
        }
    }

    private static void check(String name, long expected, long actual) {
        check(name, (Object) expected, (Object) actual);
    }

    private static void ok(String name) {
        System.out.println("  ok  " + name);
    }

    private static void fail(String msg) {
        failures++;
        System.out.println("  FAIL " + msg);
    }

    private static void put16(ByteArrayOutputStream b, int v) {
        b.write((v >> 8) & 0xFF);
        b.write(v & 0xFF);
    }

    private static void put32(ByteArrayOutputStream b, long v) {
        b.write((int) ((v >> 24) & 0xFF));
        b.write((int) ((v >> 16) & 0xFF));
        b.write((int) ((v >> 8) & 0xFF));
        b.write((int) (v & 0xFF));
    }
}
