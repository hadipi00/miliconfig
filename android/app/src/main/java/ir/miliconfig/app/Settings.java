package ir.miliconfig.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.UUID;

/**
 * Local settings (SharedPreferences; every write uses apply() = async).
 *
 * Identity model (architecture.md §5, no PII):
 * - installationId: random UUID generated once per app-data install.
 * - userId: random anonymous UUID generated once, stable across installs —
 *   links installs to a person without any personal data.
 * - firstLaunchAt: epoch-ms captured on the very first run.
 */
public final class Settings {

    private static final String PREFS = "miliconfig";

    private final SharedPreferences p;

    public Settings(Context c) {
        p = c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Raw prefs (used by Api for the offline event queue). */
    public SharedPreferences raw() {
        return p;
    }

    // ---- identity ----

    public String installationId() {
        String v = p.getString("installation_id", null);
        if (v == null || v.isEmpty()) {
            v = UUID.randomUUID().toString();
            p.edit().putString("installation_id", v).apply();
        }
        return v;
    }

    public String userId() {
        String v = p.getString("user_id", null);
        if (v == null || v.isEmpty()) {
            v = UUID.randomUUID().toString();
            p.edit().putString("user_id", v).apply();
        }
        return v;
    }

    /** Epoch-ms of the very first launch. Returns true exactly once (first run). */
    public boolean firstLaunchAtIfFirst(long[] out) {
        boolean done = p.getBoolean("first_launch_done", false);
        long v = p.getLong("first_launch_at", 0);
        if (v == 0) {
            v = System.currentTimeMillis();
            p.edit().putLong("first_launch_at", v).apply();
        }
        if (out != null && out.length > 0) out[0] = v;
        if (!done) {
            p.edit().putBoolean("first_launch_done", true).apply();
            return true;
        }
        return false;
    }

    // ---- configuration ----

    public String apiBase() {
        return p.getString("api_base", Constants.API_BASE_DEFAULT);
    }

    public void setApiBase(String base) {
        if (base != null && !base.isEmpty()) p.edit().putString("api_base", base).apply();
    }

    public String deviceLabel() {
        return p.getString("device_label", "");
    }

    public void setDeviceLabel(String label) {
        p.edit().putString("device_label", label == null ? "" : label).apply();
    }

    public String lastReportedVersion() {
        return p.getString("last_reported_version", "");
    }

    public void setLastReportedVersion(String version) {
        p.edit().putString("last_reported_version", version).apply();
    }

    /**
     * Version recorded as running/installed on this device; when it differs
     * from Constants.VERSION_NAME on startup the app reports install_verified
     * + version_changed and updates it (Updater).
     */
    public String lastInstalledVersion() {
        return p.getString("last_installed_version", "");
    }

    public void setLastInstalledVersion(String version) {
        p.edit().putString("last_installed_version", version).apply();
    }

    // ---- auth (clientKey returned by register; hashed server-side, never logged) ----

    public String clientKey() {
        return p.getString("client_key", "");
    }

    public void setClientKey(String key) {
        p.edit().putString("client_key", key == null ? "" : key).apply();
    }

    // ---- update flow ----

    /** releaseId of the release offered/being installed (for install_verified). */
    public long pendingReleaseId() {
        return p.getLong("pending_release_id", 0);
    }

    public void setPendingReleaseId(long releaseId) {
        p.edit().putLong("pending_release_id", releaseId).apply();
    }

    /** Path of a downloaded+verified APK waiting for install-permission grant. */
    public String pendingInstallPath() {
        return p.getString("pending_install_path", "");
    }

    public void setPendingInstallPath(String path) {
        p.edit().putString("pending_install_path", path == null ? "" : path).apply();
    }

    // ---- notifications ----

    public java.util.Set<String> shownNotificationIds() {
        return p.getStringSet("notification_shown_ids", new java.util.HashSet<>());
    }

    public void markNotificationShown(String id) {
        java.util.Set<String> cur = new java.util.HashSet<>(shownNotificationIds());
        cur.add(id);
        p.edit().putStringSet("notification_shown_ids", cur).apply();
    }

    public boolean notifAskedOnce() {
        return p.getBoolean("notif_asked_once", false);
    }

    public void markNotifAsked() {
        p.edit().putBoolean("notif_asked_once", true).apply();
    }
}
