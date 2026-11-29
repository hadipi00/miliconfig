package ir.miliconfig.selftest;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Test-scope builder for realistic TLS 1.2 ClientHello records used by the
 * splitter and proxy self-tests.
 */
public final class ClientHelloBuilder {

    private ClientHelloBuilder() {
    }

    /** SNI-last record: the hostname occupies the tail of the record. */
    public static byte[] build(String sniHost) {
        return build(sniHost, true, 0);
    }

    /**
     * Record header + handshake header + version/random/session/ciphers/compression
     * + extensions: optional padding ext (padLen bytes), a small dummy ext, then the
     * optional server_name (SNI) extension last.
     */
    public static byte[] build(String sniHost, boolean withSniExtension, int padLen) {
        byte[] host = sniHost.getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream hs = new ByteArrayOutputStream(); // handshake body
        hs.write(0x03); hs.write(0x03);                          // client version TLS 1.2
        for (int i = 0; i < 32; i++) hs.write(0x30 + (i & 0x0F)); // random
        hs.write(0x00);                                          // session id len 0
        hs.write(0x00); hs.write(0x04);                          // cipher suites: 4 bytes
        hs.write(0x13); hs.write(0x01); hs.write(0x13); hs.write(0x02);
        hs.write(0x01); hs.write(0x00);                          // compression: 1 method, null

        ByteArrayOutputStream ext = new ByteArrayOutputStream();
        if (padLen > 0) {                                        // padding extension (type 21)
            ext.write(0x00); ext.write(0x15);
            ext.write((padLen >> 8) & 0xFF); ext.write(padLen & 0xFF);
            for (int i = 0; i < padLen; i++) ext.write(0x00);
        }
        // dummy extension (ec_point_formats) before SNI
        ext.write(0x00); ext.write(0x0B); ext.write(0x00); ext.write(0x02);
        ext.write(0x01); ext.write(0x00);
        if (withSniExtension) {
            int listLen = 1 + 2 + host.length;                   // entry_type + name_len + name
            int bodyLen = 2 + listLen;                           // list_len prefix
            ext.write(0x00); ext.write(0x00);                    // extension type: server_name
            ext.write((bodyLen >> 8) & 0xFF); ext.write(bodyLen & 0xFF);
            ext.write((listLen >> 8) & 0xFF); ext.write(listLen & 0xFF);
            ext.write(0x00);                                     // host_name entry type
            ext.write((host.length >> 8) & 0xFF); ext.write(host.length & 0xFF);
            for (byte b : host) ext.write(b);
        }
        byte[] extBytes = ext.toByteArray();
        hs.write((extBytes.length >> 8) & 0xFF); hs.write(extBytes.length & 0xFF);
        for (byte b : extBytes) hs.write(b);

        byte[] hsBytes = hs.toByteArray();
        ByteArrayOutputStream rec = new ByteArrayOutputStream();
        rec.write(0x16); rec.write(0x03); rec.write(0x01);       // handshake record, TLS 1.0 legacy
        rec.write((hsBytes.length >> 8) & 0xFF); rec.write(hsBytes.length & 0xFF);
        rec.write(0x01);                                          // ClientHello
        rec.write((hsBytes.length >> 16) & 0xFF);
        rec.write((hsBytes.length >> 8) & 0xFF);
        rec.write(hsBytes.length & 0xFF);
        for (byte b : hsBytes) rec.write(b);
        return rec.toByteArray();
    }
}
