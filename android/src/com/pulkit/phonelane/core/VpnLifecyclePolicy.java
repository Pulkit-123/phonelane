package com.pulkit.phonelane.core;

/** Pure decisions for monthly mobile-data limit, boot/revoke recovery, and tile clicks. */
public final class VpnLifecyclePolicy {
    public static final long BYTES_PER_MB = 1024L * 1024L;

    public enum BootAction {
        DO_NOTHING,
        START_VPN,
        NOTIFY_NEEDS_CONSENT
    }

    public enum RevokeAction {
        DO_NOTHING,
        NOTIFY_REVOKED
    }

    public enum TileAction {
        TURN_OFF,
        TURN_ON,
        OPEN_APP
    }

    public enum StartAction {
        STOP,
        SHOW_NO_APPS_ERROR,
        SHOW_EXPLANATION,
        START
    }

    private VpnLifecyclePolicy() {}

    public static boolean isMonthlyLimitReached(long usedMobileBytes, long limitMb) {
        if (limitMb <= 0L) {
            return false;
        }
        if (limitMb >= Long.MAX_VALUE / BYTES_PER_MB) {
            return false;
        }
        return usedMobileBytes >= limitMb * BYTES_PER_MB;
    }

    public static boolean shouldNotifyLimitReached(
            long usedMobileBytes, long limitMb, String notifiedMonth, String currentMonth) {
        if (!isMonthlyLimitReached(usedMobileBytes, limitMb)) {
            return false;
        }
        String cleanCurrent = currentMonth == null ? "" : currentMonth.trim();
        String cleanNotified = notifiedMonth == null ? "" : notifiedMonth.trim();
        return !cleanCurrent.isEmpty() && !cleanCurrent.equals(cleanNotified);
    }

    public static BootAction decideOnBoot(
            boolean wasRoutingOn, boolean hasSelectedApps, boolean hasVpnConsent) {
        return decideOnBoot(wasRoutingOn, hasSelectedApps, hasVpnConsent, true);
    }

    public static BootAction decideOnBoot(
            boolean wasRoutingOn,
            boolean hasSelectedApps,
            boolean hasVpnConsent,
            boolean firstRunAccepted) {
        if (!wasRoutingOn || !firstRunAccepted || !hasSelectedApps) {
            return BootAction.DO_NOTHING;
        }
        return hasVpnConsent ? BootAction.START_VPN : BootAction.NOTIFY_NEEDS_CONSENT;
    }

    public static RevokeAction decideOnRevoke(boolean userInitiatedStop) {
        return userInitiatedStop ? RevokeAction.DO_NOTHING : RevokeAction.NOTIFY_REVOKED;
    }

    public static TileAction decideOnTileClick(
            boolean isRunning, boolean hasApps, boolean hasConsent, boolean firstRunAccepted) {
        if (isRunning) {
            return TileAction.TURN_OFF;
        }
        if (!firstRunAccepted || !hasApps || !hasConsent) {
            return TileAction.OPEN_APP;
        }
        return TileAction.TURN_ON;
    }

    public static StartAction decideOnStart(
            boolean isRunning, boolean hasSelectedApps, boolean firstRunAccepted) {
        if (isRunning) {
            return StartAction.STOP;
        }
        if (!hasSelectedApps) {
            return StartAction.SHOW_NO_APPS_ERROR;
        }
        if (!firstRunAccepted) {
            return StartAction.SHOW_EXPLANATION;
        }
        return StartAction.START;
    }
}
