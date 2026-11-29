package ir.miliconfig.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.HttpsURLConnection;

/**
 * Minimal strict-TLS HTTP/1.1 client that connects to an EXPLICIT resolved IP
 * (PURE, no android imports — JVM-testable).
 *
 * Why it exists: the app must never depend on the system resolver for its own
 * traffic (Iranian networks poison it). Callers resolve the host through
 * {@link DohClient} and hand the winning IP here; this class then:
 *   1. opens TLS to ip:port with SNI = the logical hostname,
 *   2. validates the certificate chain against the default trust store,
 *   3. verifies the logical hostname against the peer certificate,
 *   4. speaks just enough HTTP/1.1 (Connection: close) for JSON APIs and
 *      DoH POSTs — Content-Length, chunked and gzip responses are decoded,
 *      bodies are size-capped.
 *
 * A poisoned/redirected IP can therefore only make the handshake FAIL
 * (certificate mismatch) — it can never serve forged content.
 */
public final class TlsHttp {

    private TlsHttp() {
    }

    /** HTTP response: status code + decoded body. */
    public static final class Resp {
        public final int status;
        public final byte[] body;

        Resp(int status, byte[] body) {
            this.status = status;
            this.body = body;
        }
    }

    /** Hard cap: 8 MB covers every JSON/DoH response the app issues. */
    public static final int MAX_BODY_BYTES = 8 * 1024 * 1024;

    /**
     * One HTTP exchange over TLS to the explicit IP.
     *
     * @param ip              destination IP (already DoH-resolved and IpGuard-checked)
     * @param host            logical hostname (SNI + Host + certificate match)
     * @param port            usually 443
     * @param method          GET / POST
     * @param pathAndQuery    e.g. /api/v1/config?platform=android
     * @param contentType     request body Content-Type (nullable for GET)
     * @param body            request body bytes (nullable)
     * @param accept          Accept header value (nullable)
     * @param connectTimeoutMs TCP connect timeout
     * @param readTimeoutMs    per-read SO timeout
     */
    public static Resp exchange(InetAddress ip, String host, int port,
                                String method, String pathAndQuery,
                                String contentType, byte[] body, String accept,
                                int connectTimeoutMs, int readTimeoutMs) throws IOException {
        SSLSocket s = null;
        try {
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            s = (SSLSocket) f.createSocket();
            s.connect(new InetSocketAddress(ip, port), connectTimeoutMs);
            SSLParameters p = s.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(
                    new javax.net.ssl.SNIHostName(host)));
            s.setSSLParameters(p);
            s.setSoTimeout(readTimeoutMs);
            s.setTcpNoDelay(true);
            s.startHandshake();

            // certificate already chain-validated by the default trust manager
            // during the handshake; now pin the LOGICAL hostname to the peer:
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.getSession())) {
                throw new IOException("hostname verify failed for " + host);
            }

            OutputStream out = s.getOutputStream();
            StringBuilder req = new StringBuilder(256);
            req.append(method.toUpperCase(Locale.ROOT)).append(' ')
                    .append(pathAndQuery.isEmpty() ? "/" : pathAndQuery)
                    .append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append("\r\n");
            req.append("User-Agent: ").append(Constants.USER_AGENT).append("\r\n");
            req.append("Accept: ").append(accept == null ? "*/*" : accept).append("\r\n");
            if (contentType != null) {
                req.append("Content-Type: ").append(contentType).append("\r\n");
            }
            if (body != null && body.length > 0) {
                req.append("Content-Length: ").append(body.length).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            out.write(req.toString().getBytes("ISO-8859-1"));
            if (body != null && body.length > 0) {
                out.write(body);
            }
            out.flush();

            return readResponse(new BufferedInputStream(s.getInputStream(), 8192), maxBody(host));
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignore) {
                }
            }
        }
    }

    /**
     * GET over an ALREADY-ESTABLISHED TLS socket (v1.0.13 — used by the
     * diagnostics "HTTPS inside the tunnel" probe, which hands over the TLS
     * session built on top of the loopback CONNECT tunnel). Closes the socket.
     */
    public static Resp exchangeOver(SSLSocket s, String host, String pathAndQuery,
                                    String accept) throws IOException {
        try {
            OutputStream out = s.getOutputStream();
            String req = "GET " + (pathAndQuery == null || pathAndQuery.isEmpty()
                    ? "/" : pathAndQuery) + " HTTP/1.1\r\n"
                    + "Host: " + host + "\r\n"
                    + "User-Agent: " + Constants.USER_AGENT + "\r\n"
                    + "Accept: " + (accept == null ? "*/*" : accept) + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(req.getBytes("ISO-8859-1"));
            out.flush();
            return readResponse(new BufferedInputStream(s.getInputStream(), 8192),
                    MAX_BODY_BYTES);
        } finally {
            try {
                s.close();
            } catch (Exception ignore) {
            }
        }
    }

    private static int maxBody(String host) {
        // DoH answers are tiny; API JSON is small; keep the hard cap for safety
        return MAX_BODY_BYTES;
    }

    /** Status line + headers + bounded body (Content-Length / chunked / EOF). */
    private static Resp readResponse(InputStream in, int cap) throws IOException {
        String statusLine = readLine(in);
        if (statusLine == null || !statusLine.startsWith("HTTP/")) {
            throw new IOException("bad status line");
        }
        int status;
        try {
            status = Integer.parseInt(statusLine.split(" ")[1].trim());
        } catch (Exception e) {
            throw new IOException("bad status code");
        }
        // tolerate a single 1xx interim response
        if (status >= 100 && status < 200) {
            do {
                statusLine = readLine(in);
            } while (statusLine != null && !statusLine.isEmpty());
            statusLine = readLine(in);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                throw new IOException("bad status line after 1xx");
            }
            status = Integer.parseInt(statusLine.split(" ")[1].trim());
        }

        boolean chunked = false;
        boolean gzip = false;
        long contentLength = -1;
        while (true) {
            String line = readLine(in);
            if (line == null) throw new IOException("unexpected EOF in headers");
            if (line.isEmpty()) break;
            int c = line.indexOf(':');
            if (c <= 0) continue;
            String name = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
            String val = line.substring(c + 1).trim();
            if (name.equals("transfer-encoding") && val.toLowerCase(Locale.ROOT).contains("chunked")) {
                chunked = true;
            } else if (name.equals("content-length")) {
                try {
                    contentLength = Long.parseLong(val);
                } catch (NumberFormatException ignore) {
                }
            } else if (name.equals("content-encoding") && val.toLowerCase(Locale.ROOT).contains("gzip")) {
                gzip = true;
            }
        }

        byte[] raw;
        if (chunked) {
            raw = readChunked(in, cap);
        } else if (contentLength >= 0) {
            if (contentLength > cap) throw new IOException("body too large");
            raw = readExact(in, (int) contentLength);
        } else {
            raw = readUntilEof(in, cap);
        }
        if (gzip) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            try (GZIPInputStream g = new GZIPInputStream(new java.io.ByteArrayInputStream(raw))) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = g.read(buf)) > 0) {
                    if (b.size() + n > cap) throw new IOException("body too large (gunzip)");
                    b.write(buf, 0, n);
                }
            }
            raw = b.toByteArray();
        }
        return new Resp(status, raw);
    }

    /** ISO-8859-1 header line reader (headers are ASCII; body is separate). */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(80);
        int prev = -1;
        int c;
        while ((c = in.read()) >= 0) {
            if (prev == '\r' && c == '\n') {
                byte[] arr = b.toByteArray();
                // strip the trailing CR that belonged to this line ending
                int len = arr.length - 1;
                return new String(arr, 0, Math.max(0, len), "ISO-8859-1");
            }
            b.write(c);
            prev = c;
            if (b.size() > 16384) throw new IOException("header line too long");
        }
        return b.size() == 0 ? null : b.toString("ISO-8859-1");
    }

    private static byte[] readChunked(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) throw new IOException("unexpected EOF in chunk size");
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int size;
            try {
                size = Integer.parseInt(hex, 16);
            } catch (Exception e) {
                throw new IOException("bad chunk size");
            }
            if (size == 0) {
                readLine(in); // trailing CRLF (or trailers until blank)
                break;
            }
            if (out.size() + size > cap) throw new IOException("body too large (chunked)");
            byte[] chunk = readExact(in, size);
            out.write(chunk, 0, chunk.length);
            readLine(in); // CRLF after each chunk
        }
        return out.toByteArray();
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] out = new byte[n];
        int done = 0;
        while (done < n) {
            int r = in.read(out, done, n - done);
            if (r < 0) throw new IOException("unexpected EOF in body");
            done += r;
        }
        return out;
    }

    private static byte[] readUntilEof(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (b.size() + n > cap) throw new IOException("body too large");
            b.write(buf, 0, n);
        }
        return b.toByteArray();
    }

    /** Streamed variant used by verified downloads: GET url-path to a sink.
     *  Returns the SHA-256 of the received bytes (caller compares). */
    public static byte[] shaOfExchange(InetAddress ip, String host, int port,
                                       String pathAndQuery, String accept,
                                       int connectTimeoutMs, int readTimeoutMs,
                                       StreamSink sink) throws IOException {
        java.security.MessageDigest md;
        try {
            md = java.security.MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IOException("no sha-256");
        }
        SSLSocket s = null;
        try {
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            s = (SSLSocket) f.createSocket();
            s.connect(new InetSocketAddress(ip, port), connectTimeoutMs);
            SSLParameters p = s.getSSLParameters();
            p.setServerNames(java.util.Collections.singletonList(
                    new javax.net.ssl.SNIHostName(host)));
            s.setSSLParameters(p);
            s.setSoTimeout(readTimeoutMs);
            s.setTcpNoDelay(true);
            s.startHandshake();
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, s.getSession())) {
                throw new IOException("hostname verify failed for " + host);
            }
            OutputStream out = s.getOutputStream();
            String req = "GET " + pathAndQuery + " HTTP/1.1\r\n"
                    + "Host: " + host + "\r\n"
                    + "User-Agent: " + Constants.USER_AGENT + "\r\n"
                    + "Accept: " + (accept == null ? "*/*" : accept) + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(req.getBytes("ISO-8859-1"));
            out.flush();

            InputStream in = new BufferedInputStream(s.getInputStream(), 16384);
            String statusLine = readLine(in);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                throw new IOException("bad status line");
            }
            int status = Integer.parseInt(statusLine.split(" ")[1].trim());
            long contentLength = -1;
            boolean gzip = false;
            while (true) {
                String line = readLine(in);
                if (line == null) throw new IOException("unexpected EOF in headers");
                if (line.isEmpty()) break;
                int c = line.indexOf(':');
                if (c <= 0) continue;
                String name = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
                String val = line.substring(c + 1).trim();
                if (name.equals("content-length")) {
                    try {
                        contentLength = Long.parseLong(val);
                    } catch (NumberFormatException ignore) {
                    }
                } else if (name.equals("content-encoding") && val.toLowerCase(Locale.ROOT).contains("gzip")) {
                    gzip = true;
                }
            }
            if (status != 200) {
                throw new IOException("HTTP " + status);
            }
            if (gzip || contentLength < 0) {
                // rare for APK; fall back to buffered download
                byte[] all = readUntilEof(in, MAX_BODY_BYTES);
                md.update(all);
                sink.onBytes(all, 0, all.length, all.length, contentLength);
            } else {
                byte[] buf = new byte[16384];
                long done = 0;
                int n;
                while (done < contentLength && (n = in.read(buf, 0,
                        (int) Math.min(buf.length, contentLength - done))) > 0) {
                    md.update(buf, 0, n);
                    sink.onBytes(buf, 0, n, done + n, contentLength);
                    done += n;
                }
                if (done != contentLength) throw new IOException("truncated body");
            }
            return md.digest();
        } finally {
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignore) {
                }
            }
        }
    }

    /** Streaming sink for shaOfExchange (write buf[off..off+len) to storage). */
    public interface StreamSink {
        void onBytes(byte[] buf, int off, int len, long totalDone, long totalOrMinus1);
    }
}
