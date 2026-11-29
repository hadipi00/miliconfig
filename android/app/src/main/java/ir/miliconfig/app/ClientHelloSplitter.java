package ir.miliconfig.app;

/**
 * TLS ClientHello fragmentation helper — PURE byte math, no I/O (JVM-testable).
 *
 * Purpose: on networks where the ISP's DPI (deep packet inspection) filters TLS
 * by reading the plaintext SNI hostname inside the ClientHello (DNS itself is
 * already fine after DoH), the connection is reset before it completes. Splitting
 * the first client burst into two TCP segments with a short delay — with the
 * split landing INSIDE the server-name — defeats single-segment SNI matching, so
 * the handshake passes without a VPN. This is transport-level packet shaping
 * only: the TLS stream is not modified, decrypted or reordered (both halves go
 * in order; the server reassembles the identical bytes), and nothing user-visible
 * changes. Same technique family as GoodbyeDPI-style tools.
 *
 * splitPoint(data, len) returns:
 *   &gt;0 — split at this offset (lands mid-hostname when the SNI parses;
 *          falls back to just after the 5-byte record header otherwise)
 *    0 — do not fragment (not a TLS record / too small / malformed)
 */
public final class ClientHelloSplitter {

    private ClientHelloSplitter() {
    }

    public static int splitPoint(byte[] d, int len) {
        if (d == null || len < 6 || d[0] != 0x16) return 0; // not a TLS handshake record
        try {
            int p = 5;                          // record header: type(1) ver(2) len(2)
            if (d[p] != 0x01) return 5;         // not a ClientHello → split after header
            p += 4;                             // handshake header: type(1) len(3)
            p += 2;                             // legacy client version
            p += 32;                            // random
            int sidLen = u8(d, p); p += 1 + sidLen;
            int csLen = u16(d, p); p += 2 + csLen;
            int cpLen = u8(d, p); p += 1 + cpLen;
            int extTotal = u16(d, p); p += 2;
            int extEnd = Math.min(p + extTotal, len);
            while (p + 4 <= extEnd) {
                int type = u16(d, p);
                int elen = u16(d, p + 2);
                int body = p + 4;
                if (type == 0x0000) {           // server_name extension
                    // list_len(2) entry_type(1) name_len(2) name...
                    int nameLen = u16(d, body + 3);
                    int nameStart = body + 5;
                    if (nameLen > 1 && nameStart + nameLen <= len) {
                        return nameStart + Math.max(1, nameLen / 2); // mid-hostname
                    }
                    return 5;
                }
                p = body + elen;
            }
            return 5; // SNI not reachable in this burst → record-header split
        } catch (RuntimeException e) {
            return 0; // malformed beyond repair — never touch the stream
        }
    }

    private static int u8(byte[] d, int p) {
        return d[p] & 0xFF;
    }

    private static int u16(byte[] d, int p) {
        return ((d[p] & 0xFF) << 8) | (d[p + 1] & 0xFF);
    }
}
