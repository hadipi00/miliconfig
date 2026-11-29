package ir.miliconfig.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;

/**
 * Update flow:
 *  releases/check → branded popup (UpdatePopup) → verified download
 *  (SHA-256 recomputed while streaming, live % in the popup) →
 *  REQUEST_INSTALL_PACKAGES grant if needed → FileProvider + ACTION_VIEW
 *  package-archive install.
 *
 * install_verified is only reported when verifiable: on the next startup the
 * stored lastInstalledVersion differing from Constants.VERSION_NAME proves the
 * new package is actually running.
 */
public final class Updater {

    public static final String TAG = "MiliUpdate";

    private Updater() {
    }

    /** Parse GET /api/v1/releases/check response; offer the update popup. */
    public static void handleCheck(MainActivity activity, JSONObject resp) {
        if (resp == null) return;
        try {
            if (!resp.optBoolean("updateAvailable", false)) return;
            String version = resp.optString("version", "");
            if (version.isEmpty()) return;
            // defense in depth: the server comparison is re-checked locally
            if (Semver.compare(version, Constants.VERSION_NAME) <= 0) return;
            ir.miliconfig.app.Settings settings = activity.settings();
            boolean mandatory = resp.optBoolean("mandatory", false);
            if (!mandatory && version.equals(settings.lastReportedVersion())) return; // already offered

            String notes = truncate(resp.optString("releaseNotes", ""), 500);
            String url = resp.optString("downloadUrl", "");
            String sha256 = resp.optString("sha256", "");
            long releaseId = resp.optLong("releaseId", 0);
            long size = resp.optLong("fileSize", 0);
            if (url.isEmpty()) return;

            settings.setLastReportedVersion(version);
            settings.setPendingReleaseId(releaseId);

            activity.runOnUiThread(() -> {
                UpdatePopup popup = new UpdatePopup(activity, mandatory);
                popup.showOffer(version, notes, size, mandatory,
                        v -> downloadAndInstall(activity, popup, version, url, sha256, releaseId),
                        v -> popup.hide());
            });
        } catch (Exception ignore) {
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /** Background verified download with the popup's real progress, then install. */
    private static void downloadAndInstall(MainActivity activity, UpdatePopup popup,
                                           String version, String url, String sha256,
                                           long releaseId) {
        File dir = activity.getExternalFilesDir("update");
        if (dir == null) dir = new File(activity.getFilesDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        File[] stale = dir.listFiles();
        if (stale != null) {
            for (File f : stale) f.delete(); // keep exactly one update artifact
        }
        File apk = new File(dir, ("MiliConfig-" + version)
                .replaceAll("[^A-Za-z0-9.\\-]", "") + ".apk");

        Api api = activity.api();
        activity.runOnUiThread(() -> {
            popup.showProgress("0٪");
            Toast.makeText(activity, activity.getString(R.string.download_started_toast),
                    Toast.LENGTH_SHORT).show();
        });

        new Thread(() -> {
            api.reportReleaseEvent(releaseId, "download_started", version);
            try {
                api.downloadVerified(url, sha256, apk, (bytes, total) -> {
                    if (total <= 0) return;
                    int pct = (int) (bytes * 100 / total);
                    activity.runOnUiThread(() -> popup.setProgress(pct));
                });
                api.reportReleaseEvent(releaseId, "download_completed", version);
                activity.runOnUiThread(() -> {
                    Toast.makeText(activity, activity.getString(R.string.download_done_toast),
                            Toast.LENGTH_SHORT).show();
                    popup.setPreparing();
                    installApk(activity, apk, popup);
                });
            } catch (Exception e) {
                apk.delete(); // never keep an unverified/failed artifact
                api.reportReleaseEvent(releaseId, "install_failed",
                        "download: " + e.getMessage());
                activity.runOnUiThread(() -> {
                    popup.hide();
                    Toast.makeText(activity, activity.getString(R.string.download_failed_toast),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "MiliUpdate-Dl").start();
    }

    /**
     * Install a verified APK: REQUEST_INSTALL_PACKAGES grant first (Android 8+),
     * then FileProvider URI + ACTION_VIEW package-archive. When permission is
     * missing, the path is stored and install proceeds on the next attempt.
     */
    public static void installApk(MainActivity activity, File apk, UpdatePopup popup) {
        if (apk == null || !apk.exists()) return;
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager().canRequestPackageInstalls()) {
            activity.settings().setPendingInstallPath(apk.getAbsolutePath());
            if (popup != null) popup.hide();
            Toast.makeText(activity,
                    activity.getString(R.string.install_permission_explanation),
                    Toast.LENGTH_LONG).show();
            try {
                activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + activity.getPackageName())));
            } catch (Exception ignore) {
            }
            return; // next attempt (onResume) proceeds with the grant in place
        }
        activity.settings().setPendingInstallPath("");
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".fileprovider", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(i);
        } catch (Exception e) {
            if (popup != null) popup.hide();
            Toast.makeText(activity, activity.getString(R.string.download_failed_toast),
                    Toast.LENGTH_LONG).show();
        }
    }

    /** onResume: continue a pending install after the permission was granted. */
    public static void continuePendingInstall(MainActivity activity) {
        String path = activity.settings().pendingInstallPath();
        if (path.isEmpty()) return;
        if (Build.VERSION.SDK_INT >= 26
                && !activity.getPackageManager().canRequestPackageInstalls()) return;
        File apk = new File(path);
        activity.settings().setPendingInstallPath("");
        installApk(activity, apk, null);
    }

    /**
     * Startup reconcile: if the stored running version differs from the current
     * one, the package was replaced while we were away → verifiable install.
     * Reports install_verified (release event) + version_changed (event batch).
     */
    public static void reconcileInstalledVersion(MainActivity activity) {
        ir.miliconfig.app.Settings settings = activity.settings();
        Api api = activity.api();
        String last = settings.lastInstalledVersion();
        if (last.equals(Constants.VERSION_NAME)) return;
        long releaseId = settings.pendingReleaseId();
        if (!last.isEmpty()) { // a previous version ran here: a real upgrade happened
            api.reportReleaseEvent(releaseId, "install_verified",
                    last + " -> " + Constants.VERSION_NAME);
            JSONObject meta = new JSONObject();
            try {
                meta.put("from", last);
                meta.put("to", Constants.VERSION_NAME);
            } catch (Exception ignore) {
            }
            api.enqueueEvent("version_changed", meta);
        }
        settings.setLastInstalledVersion(Constants.VERSION_NAME);
    }
}
