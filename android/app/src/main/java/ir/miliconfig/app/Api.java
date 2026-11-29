package ir.miliconfig.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * JSON client for the MiliConfig Worker API (docs/api.md — single source of
 * truth). All endpoints are /api/v1/* on the configured API base.
 *
 * Auth: every protected call carries (installationId, clientKey) in the JSON
 * body. clientKey comes from register() and is stored locally; it is NEVER
 * logged.
 *
 * Offline queue: usage events are persisted locally (JSONArray in prefs, each
 * with eventId=UUID / ts / version / type / metadata) and flushed in batches
 * of ≤50 on launch and after every heartbeat; on failure the remainder stays
 * queued for the next launch.
 */
public final class Api {

    public static final String TAG = "MiliApi";

    /** Download progress callback (bytes downloaded; totalOrMinus1 < 0 when unknown). */
    public interface ProgressCb {
        void onProgress(long bytes, long totalOrMinus1);
    }

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_QUEUED_EVENTS = 300;
    private static final int MAX_BATCH = 50;

    private final Context ctx;
    private final Settings settings;

    /** Shared DoH chain + transport for API traffic (system-DNS fallback kept). */
    private static volatile DohHttp dohHttp;

    private static DohHttp dohHttp() {
        DohHttp d = dohHttp;
        if (d == null) {
            synchronized (Api.class) {
                if (dohHttp == null) dohHttp = new DohHttp(new DohClient());
                d = dohHttp;
            }
        }
        return d;
    }

    /** Inject the shared chain client (MiliApp owns the engine + persistence). */
    public static void setDoh(DohClient c) {
        dohHttp = new DohHttp(c);
    }

    public Api(Context c, Settings s) {
        ctx = c.getApplicationContext();
        settings = s;
    }

    // ---- endpoints (docs/api.md §"Public client API") ----

    /** POST /api/v1/installations/register — stores the returned clientKey. */
    public JSONObject register(String notificationPermission) {
        try {
            JSONObject body = new JSONObject();
            body.put("installationId", settings.installationId());
            body.put("userId", settings.userId());
            body.put("platform", "android");
            body.put("distributionType", "apk");
            body.put("appVersion", Constants.VERSION_NAME);
            body.put("deviceLabel", settings.deviceLabel());
            body.put("notificationPermission", notificationPermission);
            JSONObject resp = post("/api/v1/installations/register", body);
            if (resp != null && resp.optBoolean("ok", false)
                    && resp.optString("clientKey", "").length() > 0) {
                settings.setClientKey(resp.optString("clientKey"));
                return resp;
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    /** POST /api/v1/installations/heartbeat. */
    public JSONObject heartbeat() {
        String key = settings.clientKey();
        if (key.isEmpty()) return null; // register first
        try {
            JSONObject body = new JSONObject();
            body.put("installationId", settings.installationId());
            body.put("clientKey", key);
            body.put("appVersion", Constants.VERSION_NAME);
            return post("/api/v1/installations/heartbeat", body);
        } catch (Exception ignore) {
            return null;
        }
    }

    /** GET /api/v1/config?platform=android&version=… */
    public JSONObject getConfig(String platform, String version) {
        return get("/api/v1/config?platform=" + enc(platform)
                + "&version=" + enc(version));
    }

    /** GET /api/v1/releases/check?platform=&distributionType=&version= */
    public JSONObject releasesCheck(String platform, String distributionType, String version) {
        String dist = distributionType == null || distributionType.isEmpty()
                ? "apk" : distributionType;
        return get("/api/v1/releases/check?platform=" + enc(platform)
                + "&distributionType=" + enc(dist)
                + "&version=" + enc(version));
    }

    /** POST /api/v1/releases/report — download_started / download_completed /
     *  install_verified / install_failed / startup_ok. */
    public void reportReleaseEvent(long releaseId, String event, String detail) {
        String key = settings.clientKey();
        if (key.isEmpty()) return;
        try {
            JSONObject body = new JSONObject();
            body.put("installationId", settings.installationId());
            body.put("clientKey", key);
            body.put("releaseId", releaseId);
            body.put("platform", "android");
            body.put("distributionType", "apk");
            body.put("version", Constants.VERSION_NAME);
            body.put("event", event);
            body.put("detail", detail == null ? "" : detail);
            post("/api/v1/releases/report", body);
        } catch (Exception ignore) {
        }
    }

    /** GET /api/v1/notifications?installationId=&clientKey=&platform=android */
    public JSONObject getNotifications(String platform) {
        String key = settings.clientKey();
        if (key.isEmpty()) return null;
        return get("/api/v1/notifications?installationId=" + enc(settings.installationId())
                + "&clientKey=" + enc(key)
                + "&platform=" + enc(platform));
    }

    /** POST /api/v1/notifications/report — delivered/read/clicked. */
    public void reportNotification(long notificationId, String status) {
        String key = settings.clientKey();
        if (key.isEmpty()) return;
        try {
            JSONObject body = new JSONObject();
            body.put("installationId", settings.installationId());
            body.put("clientKey", key);
            body.put("notificationId", notificationId);
            body.put("status", status);
            post("/api/v1/notifications/report", body);
        } catch (Exception ignore) {
        }
    }

    /** POST /api/v1/events/batch (≤50 events; idempotent via eventId). */
    public boolean batchEvents(JSONArray events) {
        String key = settings.clientKey();
        if (key.isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            body.put("installationId", settings.installationId());
            body.put("clientKey", key);
            body.put("events", events);
            JSONObject resp = post("/api/v1/events/batch", body);
            return resp != null && resp.optBoolean("ok", false);
        } catch (Exception e) {
            return false;
        }
    }

    // ---- offline event queue ----

    /** Persist an event locally (never blocks, never throws). */
    public synchronized void enqueueEvent(String type, JSONObject metadata) {
        try {
            SharedPreferences p = settings.raw();
            JSONArray q = new JSONArray(p.getString("pending_events", "[]"));
            if (q.length() >= MAX_QUEUED_EVENTS) return; // bound local storage
            JSONObject e = new JSONObject();
            e.put("eventId", UUID.randomUUID().toString());
            e.put("ts", System.currentTimeMillis());
            e.put("version", Constants.VERSION_NAME);
            e.put("type", type);
            e.put("metadata", metadata == null ? new JSONObject() : metadata);
            q.put(e);
            p.edit().putString("pending_events", q.toString()).apply();
        } catch (Exception ignore) {
        }
    }

    /** Flush the queue in batches of ≤50; stop+keep remainder on any failure. */
    public synchronized void flushEvents() {
        SharedPreferences p = settings.raw();
        String stored = p.getString("pending_events", "[]");
        if ("[]".equals(stored)) return;
        try {
            JSONArray q = new JSONArray(stored);
            if (q.length() == 0) return;
            while (q.length() > 0) {
                int n = Math.min(MAX_BATCH, q.length());
                JSONArray batch = new JSONArray();
                for (int i = 0; i < n; i++) batch.put(q.get(i));
                if (!batchEvents(batch)) {
                    break; // offline / unauthorized: keep the remainder queued
                }
                JSONArray rest = new JSONArray();
                for (int i = n; i < q.length(); i++) rest.put(q.get(i));
                q = rest;
                if (batch.length() < MAX_BATCH) break;
            }
            p.edit().putString("pending_events", q.toString()).apply();
        } catch (Exception ignore) {
        }
    }

    // ---- verified download ----

    /**
     * Streams url to destFile while computing SHA-256 (never trusts the server
     * hash alone). On mismatch: abort + delete + throw with the reason.
     */
    public void downloadVerified(String url, String sha256HexExpected, File dest,
                                 ProgressCb progressCb) throws java.io.IOException {
        if (url == null || url.isEmpty()) throw new java.io.IOException("empty download url");
        // v1.0.10: chain-first — the download rides the DoH-resolved IP with
        // strict TLS (works even with poisoned system DNS); the direct transport
        // below stays as the fallback.
        try {
            File tmp = new File(dest.getAbsolutePath() + ".part");
            java.io.FileOutputStream out = new java.io.FileOutputStream(tmp);
            try {
                byte[] digest = dohHttp().downloadSha(url, (buf, off, len, done, total) -> {
                    try {
                        out.write(buf, off, len);
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    if (progressCb != null) progressCb.onProgress(done, total);
                });
                out.flush();
                out.close();
                String actual = toHex(digest);
                if (sha256HexExpected != null && !sha256HexExpected.isEmpty()
                        && !actual.equalsIgnoreCase(sha256HexExpected.trim())) {
                    tmp.delete();
                    throw new java.io.IOException("checksum mismatch: expected " + sha256HexExpected
                            + " got " + actual);
                }
                if (dest.exists()) dest.delete();
                if (!tmp.renameTo(dest)) {
                    tmp.delete();
                    throw new java.io.IOException("cannot finalize download file");
                }
                return; // chain download verified and finalized
            } catch (java.io.IOException ioe) {
                try {
                    out.close();
                } catch (Exception ignore) {
                }
                tmp.delete(); // fall through to the direct transport
            }
        } catch (Throwable t) {
            PLog.w(TAG, "chain download unavailable — direct transport fallback");
        }
        HttpURLConnection conn = null;
        File tmp = new File(dest.getAbsolutePath() + ".part");
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", userAgent());
            conn.setRequestMethod("GET");
            long total = conn.getContentLength();
            if (total < 0) total = -1;

            MessageDigest md = MessageDigest.getInstance("SHA-256");
            long done = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    md.update(buf, 0, n);
                    done += n;
                    if (progressCb != null) progressCb.onProgress(done, total);
                }
                out.flush();
            }
            String actual = toHex(md.digest());
            if (sha256HexExpected != null && !sha256HexExpected.isEmpty()
                    && !actual.equalsIgnoreCase(sha256HexExpected.trim())) {
                tmp.delete();
                throw new java.io.IOException("checksum mismatch: expected " + sha256HexExpected
                        + " got " + actual);
            }
            if (dest.exists()) dest.delete();
            if (!tmp.renameTo(dest)) {
                throw new java.io.IOException("cannot finalize download file");
            }
        } catch (java.io.IOException ioe) {
            tmp.delete(); // abort + delete on any failure (mismatch, network, …)
            throw ioe;
        } catch (Exception e) {
            tmp.delete();
            throw new java.io.IOException("download failed: " + e.getClass().getSimpleName());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---- HTTP plumbing ----

    private static String userAgent() {
        return "MiliConfig/" + Constants.VERSION_NAME + " (Android)";
    }

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private JSONObject get(String pathAndQuery) {
        // DoH-first (tamper-proof resolution, same chain as the WebView proxy);
        // plain system transport stays as the fallback.
        try {
            DohHttp.Resp r = dohHttp().request("GET",
                    settings.apiBase() + pathAndQuery, null, null);
            if (r.body != null) {
                return new JSONObject(new String(r.body, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            PLog.w(TAG, "DoH GET failed — falling back to system transport");
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL(settings.apiBase() + pathAndQuery);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", userAgent());
            conn.setRequestProperty("Accept", "application/json");
            int status = conn.getResponseCode();
            String body = readBody(status < 400 ? conn.getInputStream() : conn.getErrorStream());
            if (body == null) return null;
            return new JSONObject(body);
        } catch (Exception e) {
            PLog.w(TAG, "GET failed: " + e.getClass().getSimpleName());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private JSONObject post(String path, JSONObject body) {
        // DoH-first with system-transport fallback (mirrors get())
        try {
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            DohHttp.Resp r = dohHttp().request("POST", settings.apiBase() + path,
                    payload, "application/json; charset=utf-8");
            if (r.body != null) {
                return new JSONObject(new String(r.body, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            PLog.w(TAG, "DoH POST failed — falling back to system transport");
        }
        HttpURLConnection conn = null;
        try {
            URL u = new URL(settings.apiBase() + path);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(body.toString().getBytes(StandardCharsets.UTF_8).length);
            conn.setRequestProperty("User-Agent", userAgent());
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setRequestProperty("Accept", "application/json");
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
            }
            int status = conn.getResponseCode();
            String resp = readBody(status < 400 ? conn.getInputStream() : conn.getErrorStream());
            if (resp == null) return null;
            return new JSONObject(resp);
        } catch (Exception e) {
            PLog.w(TAG, "POST failed: " + e.getClass().getSimpleName());
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readBody(InputStream in) {
        if (in == null) return null;
        try (InputStream is = in) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static String toHex(byte[] d) {
        StringBuilder sb = new StringBuilder(d.length * 2);
        for (byte x : d) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }
}
