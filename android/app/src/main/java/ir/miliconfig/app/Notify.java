package ir.miliconfig.app;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Pull-based notifications (no FCM dependency — architecture.md §2).
 *
 * pollAndShow: GET /api/v1/notifications → show each previously-unseen one as
 * a local notification (channels "updates"/"general"), report "delivered";
 * "clicked" is reported when MainActivity resumes carrying the notification
 * extra (best-effort per spec). destinationUrl must be https — anything else
 * falls back to launching the app. Respects the user's notification permission
 * (POST_NOTIFICATIONS on 33+, always-allowed below).
 */
public final class Notify {

    public static final String TAG = "MiliNotify";
    public static final String CH_UPDATES = "updates";
    public static final String CH_GENERAL = "general";
    /** Intent extra carrying the notification id into MainActivity. */
    public static final String EXTRA_NOTIF_ID = "miliconfig_notif_id";

    private Notify() {
    }

    public static void ensureChannels(Context c) {
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || Build.VERSION.SDK_INT < 26) return;
        NotificationChannel updates = new NotificationChannel(CH_UPDATES,
                "به‌روزرسانی‌ها", NotificationManager.IMPORTANCE_DEFAULT);
        updates.setDescription("اطلاع‌رسانی نسخه‌های جدید MiliConfig");
        nm.createNotificationChannel(updates);
        NotificationChannel general = new NotificationChannel(CH_GENERAL,
                "عمومی", NotificationManager.IMPORTANCE_HIGH);
        general.setDescription("اطلاعیه‌های عمومی MiliConfig");
        nm.createNotificationChannel(general);
    }

    /** Notification permission is granted? (33+ checks the OS grant.) */
    public static boolean permissionGranted(Context c) {
        if (Build.VERSION.SDK_INT < 33) return true; // legacy apps may post
        return c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** granted|denied|unknown — value sent with register(). */
    public static String permissionState(Context c, Settings s) {
        if (Build.VERSION.SDK_INT < 33) return "granted";
        boolean granted = permissionGranted(c);
        if (granted) return "granted";
        return s.notifAskedOnce() ? "denied" : "unknown";
    }

    /** Fetch + display unseen notifications; reports delivered. Runs its own thread. */
    public static void pollAndShow(MainActivity activity) {
        Api api = activity.api();
        Settings settings = activity.settings();
        new Thread(() -> {
            try {
                JSONObject resp = api.getNotifications("android");
                if (resp == null) return;
                JSONArray list = resp.optJSONArray("notifications");
                if (list == null || list.length() == 0) return;
                ensureChannels(activity);
                NotificationManager nm = (NotificationManager)
                        activity.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) return;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject n = list.optJSONObject(i);
                    if (n == null) continue;
                    long id = n.optLong("id", -1);
                    String title = n.optString("title", "");
                    String message = n.optString("message", "");
                    String destination = n.optString("destinationUrl", "");
                    boolean high = "high".equalsIgnoreCase(n.optString("priority", "normal"));
                    if (id < 0 || title.isEmpty()) continue;
                    String idKey = String.valueOf(id);
                    if (settings.shownNotificationIds().contains(idKey)) continue;

                    settings.markNotificationShown(idKey);
                    show(activity, nm, settings, api, id, title, message, destination, high);
                }
            } catch (Exception ignore) {
            }
        }, "MiliNotify").start();
    }

    private static void show(Context c, NotificationManager nm, Settings settings,
                             Api api, long id, String title, String message,
                             String destinationUrl, boolean high) {
        // permission gate: never post without the user's notification permission
        if (!permissionGranted(c)) return;

        PendingIntent contentIntent = contentIntent(c, destinationUrl, id);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(c, high ? CH_GENERAL : CH_UPDATES)
                : new Notification.Builder(c);
        Notification n = b
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(new Notification.BigTextStyle().bigText(message))
                .setSmallIcon(R.drawable.ic_notif)
                .setAutoCancel(true) // notification deleted on click
                .setContentIntent(contentIntent)
                .build();
        try {
            nm.notify((int) (id % 1_000_000L), n);
        } catch (Exception ignore) {
            return;
        }
        final long nid = id;
        new Thread(() -> api.reportNotification(nid, "delivered"), "MiliNotify-Delivered").start();
    }

    /** https-only ACTION_VIEW; anything else falls back to launching the app. */
    private static PendingIntent contentIntent(Context c, String destinationUrl, long id) {
        Intent intent;
        boolean https = destinationUrl != null && destinationUrl.toLowerCase(java.util.Locale.ROOT)
                .startsWith("https://");
        if (https) {
            intent = new Intent(Intent.ACTION_VIEW, Uri.parse(destinationUrl));
        } else {
            intent = new Intent(c, MainActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            intent.putExtra(EXTRA_NOTIF_ID, id);
        }
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        return PendingIntent.getActivity(c, (int) (id % 1_000_000L) + 1, intent, flags);
    }

    /** Called from MainActivity.onResume when launched/tapped with EXTRA_NOTIF_ID. */
    public static void reportClicked(MainActivity activity, long id) {
        Api api = activity.api();
        new Thread(() -> api.reportNotification(id, "clicked"), "MiliNotify-Clicked").start();
    }
}
