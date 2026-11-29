package ir.miliconfig.app;

import java.util.ArrayList;
import java.util.List;

/**
 * DNS wire-format codec (PURE, no android imports) — Java port of the proven
 * cafetv DnsPacketWriter/DnsPacketParser logic, scoped to A-record queries.
 *
 * RFC 1035 message layout + RFC 8484 (DoH) usage:
 * - buildQueryA(host, id): one question (type A, class IN), RD flag set.
 * - parseAAnswers(resp): robust, bounds-checked A-record extraction that skips
 *   CNAME records and validates compression pointers (must point strictly
 *   backwards, bounded jumps, no out-of-bounds reads on hostile packets).
 */
public final class DnsMessage {

    public static final int TYPE_A = 1;
    public static final int TYPE_CNAME = 5;
    private static final int CLASS_IN = 1;
    private static final int HEADER_SIZE = 12;

    /** Safety limits (mirrors cafetv DnsWireLimits). */
    private static final int MAX_PACKET_BYTES = 4096;
    private static final int MAX_NAME_JUMPS = 128;
    private static final int MAX_NAME_BYTES = 255;
    private static final int MAX_RECORDS = 512;

    private DnsMessage() {
    }

    /** Parsed A-answer set: IPs, minimum answer TTL, header id and rcode. */
    public static final class AResult {
        public final List<String> ips;
        public final long minTtlSeconds;
        public final int id;
        public final int rcode;

        AResult(List<String> ips, long minTtlSeconds, int id, int rcode) {
            this.ips = ips;
            this.minTtlSeconds = minTtlSeconds;
            this.id = id;
            this.rcode = rcode;
        }
    }

    /**
     * Builds an RFC 1035 A query for host with the given 16-bit transaction id
     * (RD flag set, QDCOUNT=1). Throws IllegalArgumentException on invalid names.
     */
    public static byte[] buildQueryA(String host, int id) {
        if (host == null || host.trim().isEmpty()) {
            throw new IllegalArgumentException("empty domain name");
        }
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        put16(b, id & 0xFFFF);
        put16(b, 0x0100); // flags: QR=0, RD=1
        put16(b, 1);      // QDCOUNT
        put16(b, 0);      // ANCOUNT
        put16(b, 0);      // NSCOUNT
        put16(b, 0);      // ARCOUNT
        writeName(b, host);
        put16(b, TYPE_A);
        put16(b, CLASS_IN);
        return b.toByteArray();
    }

    /**
     * Extracts the 16-bit transaction id of a DNS message (header bytes 0..1).
     * Returns -1 when the buffer is shorter than the header.
     */
    public static int queryId(byte[] msg) {
        if (msg == null || msg.length < HEADER_SIZE) return -1;
        return u16(msg, 0);
    }

    /**
     * Full parse of an A response (robust). Skips CNAME records.
     * - NXDOMAIN (rcode 3) or NOERROR with no answers → empty list, valid result.
     * - other non-zero rcode → empty list carrying the rcode (callers decide).
     * - malformed packet → IllegalArgumentException.
     */
    public static AResult parseA(byte[] resp) {
        if (resp == null || resp.length < HEADER_SIZE) {
            throw new IllegalArgumentException("packet shorter than DNS header");
        }
        if (resp.length > MAX_PACKET_BYTES) {
            throw new IllegalArgumentException("packet exceeds " + MAX_PACKET_BYTES + " bytes");
        }
        int id = u16(resp, 0);
        int flags = u16(resp, 2);
        int qd = u16(resp, 4);
        int an = u16(resp, 6);
        int rcode = flags & 0xF;
        if ((flags & 0x8000) == 0) {
            throw new IllegalArgumentException("QR bit not set: not a response");
        }
        if (qd > 16 || an > MAX_RECORDS) {
            throw new IllegalArgumentException("implausible record counts");
        }

        int off = HEADER_SIZE;
        for (int i = 0; i < qd; i++) {
            off = skipName(resp, off);
            off = need(resp, off, 4);
            off += 4;
        }
        List<String> ips = new ArrayList<>();
        long minTtl = Long.MAX_VALUE;
        for (int i = 0; i < an; i++) {
            off = skipName(resp, off);          // owner name (may be compressed)
            off = need(resp, off, 10);
            int type = u16(resp, off);
            long ttl = u32(resp, off + 4);
            int rdlen = u16(resp, off + 8);
            off += 10;
            if (off + rdlen > resp.length) {
                throw new IllegalArgumentException("truncated rdata");
            }
            if (type == TYPE_A && rdlen == 4) {
                ips.add((resp[off] & 0xff) + "." + (resp[off + 1] & 0xff) + "."
                        + (resp[off + 2] & 0xff) + "." + (resp[off + 3] & 0xff));
                if (ttl < minTtl) minTtl = ttl;
            } // CNAME (type 5) and everything else: skipped, never followed
            off += rdlen;
        }
        if (minTtl == Long.MAX_VALUE) minTtl = 0;
        return new AResult(ips, minTtl, id, rcode);
    }

    /**
     * Spec-form helper: IPv4 answer strings only (CNAME skipped).
     * NXDOMAIN / non-zero rcode → empty list; malformed → IllegalArgumentException.
     */
    public static List<String> parseAAnswers(byte[] resp) {
        return parseA(resp).ips;
    }

    // ---- wire primitives ----

    private static void writeName(java.io.ByteArrayOutputStream b, String name) {
        String[] labels = name.trim().replaceAll("\\.$", "").split("\\.");
        if (labels.length == 0 || (labels.length == 1 && labels[0].isEmpty())) {
            throw new IllegalArgumentException("empty domain name");
        }
        int total = 1; // trailing zero
        for (String label : labels) {
            byte[] l = label.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            if (l.length == 0 || l.length > 63) {
                throw new IllegalArgumentException("invalid label '" + label + "'");
            }
            total += 1 + l.length;
            if (total > MAX_NAME_BYTES) {
                throw new IllegalArgumentException("name exceeds " + MAX_NAME_BYTES + " bytes");
            }
            b.write(l.length & 0x3F);
            b.write(l, 0, l.length);
        }
        b.write(0);
    }

    /**
     * Skips a possibly compressed name. Compression pointers must point strictly
     * backwards and jumps are bounded — hostile packets cannot loop or read OOB.
     * Returns the offset just past the name as it appears in the packet.
     */
    private static int skipName(byte[] m, int start) {
        int off = start;
        int end = -1;
        int jumps = 0;
        while (off < m.length) {
            int len = m[off] & 0xFF;
            if (len == 0) {
                off += 1;
                return end >= 0 ? end : off;
            }
            if ((len & 0xC0) == 0xC0) {
                if (off + 1 >= m.length) {
                    throw new IllegalArgumentException("truncated compression pointer");
                }
                int ptr = ((len & 0x3F) << 8) | (m[off + 1] & 0xFF);
                if (end < 0) end = off + 2;
                if (ptr >= off) {
                    throw new IllegalArgumentException("compression pointer does not point backwards");
                }
                jumps++;
                if (jumps > MAX_NAME_JUMPS) {
                    throw new IllegalArgumentException("too many compression jumps");
                }
                off = ptr;
                continue;
            }
            if ((len & 0xC0) != 0) {
                throw new IllegalArgumentException("invalid label length " + len);
            }
            if (off + 1 + len > m.length) {
                throw new IllegalArgumentException("label runs past packet end");
            }
            off += 1 + len;
        }
        throw new IllegalArgumentException("name runs past packet end");
    }

    private static int need(byte[] m, int off, int count) {
        if (off + count > m.length) {
            throw new IllegalArgumentException("truncated packet: need " + count + " bytes at " + off);
        }
        return off;
    }

    private static int u16(byte[] m, int off) {
        return ((m[off] & 0xFF) << 8) | (m[off + 1] & 0xFF);
    }

    private static long u32(byte[] m, int off) {
        return ((long) (m[off] & 0xFF) << 24) | ((long) (m[off + 1] & 0xFF) << 16)
                | ((long) (m[off + 2] & 0xFF) << 8) | (m[off + 3] & 0xFF);
    }

    private static void put16(java.io.ByteArrayOutputStream b, int v) {
        b.write((v >> 8) & 0xFF);
        b.write(v & 0xFF);
    }
}
