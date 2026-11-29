package ir.miliconfig.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Minimal HTTPS client over DoH-resolved sockets (PURE, no android imports;
 * JVM-testable). Gives the JSON API the same tamper-proof name resolution the
 * WebView already has through the loopback proxy: the host is resolved via the
 * {@link DohClient} chain (pinned AdGuard → Cloudflare → Google direct-IP),
 * then TLS is opened DIRECTLY to the resolved IP with SNI = real hostname and
 * strict platform certificate verification — a poisoned DNS answer can only
 * break the handshake, never produce fake content.
 *
 * Scope: small JSON request/response (worker API). No gzip (Accept-Encoding:
 * identity), no cookies, no redirects, bounded body (4 MB), Connection: close.
 */
public final class DohHttp {

    public static final String TAG = "MiliDoHHttp";

    /** Result: HTTP status + body bytes. */
    public static final class Resp {
        public final int status;
        public final byte[] body;

        Resp(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }

    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_HEAD_BYTES = 32768;

    private final DohClient doh;

    public DohHttp(DohClient doh) {
        this.doh = doh;
    }

    /**
     * HTTPS request with DoH-first name resolution. Throws IOException when
     * resolution or every candidate IP fails — the caller falls back to the
     * plain system transport.
     */
    public Resp request(String method, String urlStr, byte[] body, String contentType)
            throws IOException {
        if (urlStr == null || !urlStr.startsWith("https://")) {
            throw new IOException("https URLs only");
        }
        String rest = urlStr.substring(8);
        int slash = rest.indexOf('/');
        String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
        String path = slash >= 0 ? rest.substring(slash) : "/";
        String host = hostPort;
        int port = 443;
        int c = hostPort.lastIndexOf(':');
        if (c > 0 && hostPort.substring(c + 1).matches("\\d+")) {
            host = hostPort.substring(0, c);
            port = Integer.parseInt(hostPort.substring(c + 1));
        }
        if (host.isEmpty()) throw new IOException("URL has no host");

        InetAddress[] ips = doh.resolve(host); // DoH chain — same as WebView traffic
        IOException last = null;
        for (InetAddress ip : ips) {
            if (ip.isLoopbackAddress() || ip.isLinkLocalAddress()
                    || ip.isSiteLocalAddress() || ip.isAnyLocalAddress()
                    || ip.isMulticastAddress()) {
                continue;
            }
            Socket raw = null;
            SSLSocket sock = null;
            try {
                raw = new Socket();
                try {
                    raw.connect(new InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
                } catch (IOException ce) {
                    // connect-phase failure → dead/blocked IP: cooldown + evict
                    doh.reportConnectFailure(host, ip);
                    throw ce;
                }
                raw.setTcpNoDelay(true);
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                sock = (SSLSocket) f.createSocket(raw, host, port, true);
                sock.setSoTimeout(READ_TIMEOUT_MS);
                SSLParameters p = sock.getSSLParameters();
                p.setServerNames(Collections.singletonList(new SNIHostName(host)));
                // strict RFC 2818 hostname + chain validation; never relaxed
                p.setEndpointIdentificationAlgorithm("HTTPS");
                sock.setSSLParameters(p);
                sock.startHandshake();
                return exchange(sock, host, path, method, body, contentType);
            } catch (IOException ioe) {
                last = ioe; // next resolved IP
            } finally {
                if (sock != null) {
                    try {
                        sock.close();
                    } catch (IOException ignore) {
                    }
                } else if (raw != null) {
                    try {
                        raw.close();
                    } catch (IOException ignore) {
                    }
                }
            }
        }
        throw last != null ? last : new IOException("no routable address for " + host);
    }

    /**
     * Streams a (possibly large) GET to the sink over the DoH chain and returns
     * the raw SHA-256 of the received bytes (caller verifies against the
     * expected value). Every resolved IP is tried; strict TLS with SNI and
     * hostname verification applies. Used by verified APK updates so they work
     * even when the system DNS is poisoned.
     */
    public byte[] downloadSha(String urlStr, TlsHttp.StreamSink sink) throws IOException {
        if (urlStr == null || !urlStr.startsWith("https://")) {
            throw new IOException("https URLs only");
        }
        String rest = urlStr.substring(8);
        int slash = rest.indexOf('/');
        String hostPort = slash >= 0 ? rest.substring(0, slash) : rest;
        String path = slash >= 0 ? rest.substring(slash) : "/";
        String host = hostPort;
        int port = 443;
        int c = hostPort.lastIndexOf(':');
        if (c > 0 && hostPort.substring(c + 1).matches("\\d+")) {
            host = hostPort.substring(0, c);
            port = Integer.parseInt(hostPort.substring(c + 1));
        }
        if (host.isEmpty()) throw new IOException("URL has no host");

        InetAddress[] ips = doh.resolve(host);
        IOException last = null;
        for (InetAddress ip : ips) {
            if (ip.isLoopbackAddress() || ip.isLinkLocalAddress()
                    || ip.isSiteLocalAddress() || ip.isAnyLocalAddress()
                    || ip.isMulticastAddress()) {
                continue;
            }
            try {
                return TlsHttp.shaOfExchange(ip, host, port, path,
                        "application/octet-stream", CONNECT_TIMEOUT_MS,
                        READ_TIMEOUT_MS, sink);
            } catch (IOException ioe) {
                // connect-phase failures inside the helper → verify with a
                // quick TCP probe, then cooldown + evict the dead IP
                if (tcpProbeFails(ip, port)) doh.reportConnectFailure(host, ip);
                last = ioe;
            }
        }
        throw last != null ? last : new IOException("no routable address for " + host);
    }

    /** Quick TCP reachability probe (failure feedback for the download path). */
    private static boolean tcpProbeFails(InetAddress ip, int port) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), 2000);
            return false;
        } catch (IOException e) {
            return true;
        } finally {
            try {
                s.close();
            } catch (IOException ignore) {
            }
        }
    }

    /** HTTP/1.1 request/response over the established TLS socket. */
    private static Resp exchange(SSLSocket sock, String host, String path,
                                 String method, byte[] body, String contentType)
            throws IOException {
        OutputStream os = sock.getOutputStream();
        StringBuilder head = new StringBuilder();
        head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(host).append("\r\n");
        head.append("User-Agent: MiliConfig/").append(Constants.VERSION_NAME).append(" (Android)\r\n");
        head.append("Accept: application/json\r\n");
        head.append("Accept-Encoding: identity\r\n"); // no gzip → plain body parsing
        if (body != null && body.length > 0) {
            head.append("Content-Type: ").append(contentType == null
                    ? "application/octet-stream" : contentType).append("\r\n");
            head.append("Content-Length: ").append(body.length).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");
        os.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body != null && body.length > 0) os.write(body);
        os.flush();

        InputStream in = sock.getInputStream();
        // headers (bounded, byte-wise CRLFCRLF scan — same style as LocalProxy.readHead)
        ByteArrayOutputStream hb = new ByteArrayOutputStream();
        int state = 0, count = 0;
        while (count++ < MAX_HEAD_BYTES) {
            int ch = in.read();
            if (ch < 0) throw new IOException("closed before headers");
            hb.write(ch);
            if (ch == '\r') state = (state == 2) ? 3 : 1;
            else if (ch == '\n') state = (state == 3) ? 4 : (state == 1 ? 2 : 0);
            else state = 0;
            if (state == 4) break;
        }
        String headers = hb.toString("ISO-8859-1");
        String statusLine = headers.split("\r\n", 2)[0];
        int sp = statusLine.indexOf(' ');
        int status = 0;
        try {
            status = Integer.parseInt(statusLine.substring(sp + 1, sp + 4));
        } catch (RuntimeException e) {
            throw new IOException("bad status line");
        }

        boolean chunked = false;
        int contentLength = -1;
        for (String line : headers.split("\r\n")) {
            int ci = line.indexOf(':');
            if (ci <= 0) continue;
            String name = line.substring(0, ci).trim().toLowerCase(Locale.ROOT);
            String val = line.substring(ci + 1).trim();
            if (name.equals("content-length")) {
                try {
                    contentLength = Integer.parseInt(val);
                } catch (NumberFormatException ignore) {
                }
            } else if (name.equals("transfer-encoding")
                    && val.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            }
        }

        byte[] respBody;
        if (chunked) {
            respBody = readChunked(in);
        } else if (contentLength >= 0) {
            if (contentLength > MAX_BODY_BYTES) throw new IOException("response too large");
            byte[] tmp = new byte[contentLength];
            int off = 0;
            while (off < contentLength) {
                int n = in.read(tmp, off, contentLength - off);
                if (n < 0) throw new IOException("body truncated");
                off += n;
            }
            respBody = tmp;
        } else {
            ByteArrayOutputStream bb = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bb.size() + n > MAX_BODY_BYTES) throw new IOException("response too large");
                bb.write(buf, 0, n);
            }
            respBody = bb.toByteArray();
        }
        return new Resp(status, respBody);
    }

    /** Minimal chunked transfer decoder (size line, chunk, CRLF, …, 0). */
    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream bb = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            int semi = sizeLine.indexOf(';');
            int size;
            try {
                size = Integer.parseInt((semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim(), 16);
            } catch (RuntimeException e) {
                throw new IOException("bad chunk size");
            }
            if (size == 0) break;
            if (size < 0 || bb.size() + size > MAX_BODY_BYTES) throw new IOException("response too large");
            byte[] chunk = new byte[size];
            int off = 0;
            while (off < size) {
                int n = in.read(chunk, off, size - off);
                if (n < 0) throw new IOException("chunk truncated");
                off += n;
            }
            bb.write(chunk, 0, size);
            int c1 = in.read(); // \r
            int c2 = in.read(); // \n
            if (c1 < 0 || c2 < 0) throw new IOException("bad chunk terminator");
        }
        return bb.toByteArray();
    }

    /** Reads one CRLF-terminated line (headers/size lines only). */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0;
        while (state < 2) {
            int c = in.read();
            if (c < 0) throw new IOException("eof inside line");
            if (c == '\r') {
                if (state == 0) state = 1;
            } else if (c == '\n') {
                if (state == 1) state = 2;
            } else {
                if (state == 1) state = 0;
                b.write(c);
            }
        }
        return b.toString("ISO-8859-1");
    }
}
