package com.pulkit.phonelane.core;

import java.util.Locale;

/** Pure formatting helpers for PhoneLane UI and notification text. */
public final class UiFormat {
    private UiFormat() {}

    public static String formatBytes(long bytes) {
        if (bytes < 0) {
            return "0 B";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1f KB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.US, "%.2f MB", mb);
        }
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    public static String notificationTitle(boolean routingOn, boolean connected) {
        if (!routingOn) {
            return "PhoneLane \u00b7 Normal mode";
        }
        return connected ? "PhoneLane \u00b7 Connected" : "PhoneLane \u00b7 Waiting";
    }

    public static String notificationTitle(boolean routingOn, int connectedCount) {
        if (!routingOn) {
            return "PhoneLane \u00b7 Normal mode";
        }
        if (connectedCount <= 0) {
            return "PhoneLane \u00b7 Waiting";
        }
        if (connectedCount == 1) {
            return "PhoneLane \u00b7 1 laptop connected";
        }
        return "PhoneLane \u00b7 " + connectedCount + " laptops connected";
    }

    public static String notificationBody(boolean routingOn, long cellularBytes) {
        if (cellularBytes > 0) {
            return "Mobile data today: " + formatBytes(cellularBytes);
        }
        return routingOn ? "Ready \u00b7 Mobile data today: 0 B" : "Normal network \u00b7 Mobile data today: 0 B";
    }
}
