package com.pulkit.phonelane;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/** Posts user-facing alerts for phone routing limit, revoke, and boot consent. */
final class VpnNotifications {
    private static final String CHANNEL_ALERTS = "phonelane_vpn_alerts";
    private static final int NOTIF_LIMIT_REACHED = 1003;
    private static final int NOTIF_REVOKED = 1004;
    private static final int NOTIF_BOOT_CONSENT = 1005;

    private VpnNotifications() {}

    static void notifyLimitReached(Context context, long limitMb) {
        post(
                context,
                NOTIF_LIMIT_REACHED,
                "Monthly mobile data limit reached",
                "Phone routing reached " + limitMb + " MB and paused mobile data until next month.",
                MainActivity.TAB_SETTINGS);
    }

    static void notifyVpnRevoked(Context context) {
        post(
                context,
                NOTIF_REVOKED,
                "Phone routing stopped",
                "Another VPN took over. Tap to open PhoneLane and resume.",
                MainActivity.TAB_APPS);
    }

    static void notifyBootNeedsConsent(Context context) {
        post(
                context,
                NOTIF_BOOT_CONSENT,
                "Phone routing needs permission",
                "Tap to open PhoneLane and allow VPN routing after reboot.",
                MainActivity.TAB_APPS);
    }

    private static void post(Context context, int id, String title, String body, String targetTab) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ALERTS, "Phone routing alerts", NotificationManager.IMPORTANCE_DEFAULT);
        nm.createNotificationChannel(ch);

        Intent open = new Intent(context, MainActivity.class)
                .putExtra(MainActivity.EXTRA_TAB, targetTab)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                context, id, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notif = new Notification.Builder(context, CHANNEL_ALERTS)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setSmallIcon(R.drawable.ic_stat_phonelane)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
        nm.notify(id, notif);
    }
}
