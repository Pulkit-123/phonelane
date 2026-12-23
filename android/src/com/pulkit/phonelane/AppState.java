package com.pulkit.phonelane;

import android.content.Context;
import android.content.SharedPreferences;
import com.pulkit.phonelane.core.LaptopStore;
import com.pulkit.phonelane.core.PairedLaptop;
import com.pulkit.phonelane.core.ProxyConfig;
import com.pulkit.phonelane.core.ThemeMode;
import java.time.LocalDate;
import java.util.List;

/** Shared application state and persistent multi-laptop pairing preferences. */
public final class AppState {
    public static final int PROXY_PORT = 8765;
    private static final String PREFS_NAME = "phonelane_prefs";
    private static final String KEY_MAC_IP = "mac_ip";
    private static final String KEY_MAC_PORT = "mac_port";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_LAPTOPS_JSON = "paired_laptops_json";
    private static final String KEY_FRIEND_LIMIT_MB = "friend_limit_mb";
    private static final String KEY_USAGE_DATE = "usage_date";
    private static final String KEY_REMOVED_BYTES = "removed_bytes_today";
    private static final String KEY_ROUTING_ON = "routing_on";
    private static final String KEY_THEME = "theme_mode";

    private static final ProxyConfig CONFIG = new ProxyConfig(PROXY_PORT);
    private static volatile boolean serviceRunning;
    private static volatile String lastError = "";
    private static volatile ThemeMode themeMode = ThemeMode.SYSTEM;
    private static volatile boolean loaded;

    private AppState() {}

    public static ProxyConfig getConfig() {
        return CONFIG;
    }

    public static boolean isServiceRunning() {
        return serviceRunning;
    }

    public static void setServiceRunning(boolean running) {
        serviceRunning = running;
    }

    public static String getLastError() {
        return lastError;
    }

    public static void setLastError(String error) {
        lastError = error == null ? "" : error;
    }

    public static ThemeMode getThemeMode() {
        return themeMode;
    }

    public static synchronized void ensureLoaded(Context context) {
        if (loaded) {
            return;
        }
        SharedPreferences prefs = prefs(context);
        String laptopsJson = prefs.getString(KEY_LAPTOPS_JSON, "");
        List<PairedLaptop> laptops;
        boolean migrated = false;
        if (laptopsJson == null || laptopsJson.trim().isEmpty()) {
            String legacyIp = prefs.getString(KEY_MAC_IP, "");
            int legacyPort = prefs.getInt(KEY_MAC_PORT, 8766);
            String legacyToken = prefs.getString(KEY_TOKEN, "");
            laptops = LaptopStore.migrateLegacy(legacyIp, legacyPort, legacyToken);
            migrated = !laptops.isEmpty();
        } else {
            laptops = LaptopStore.fromJson(laptopsJson);
        }

        String today = LocalDate.now().toString();
        String savedDate = prefs.getString(KEY_USAGE_DATE, today);
        LaptopStore.rolloverDayIfNeeded(laptops, savedDate, today);

        long friendLimitMb = prefs.getLong(KEY_FRIEND_LIMIT_MB, LaptopStore.DEFAULT_FRIEND_LIMIT_MB);
        CONFIG.setLaptops(laptops);
        CONFIG.setRemovedBytesToday(today.equals(savedDate) ? prefs.getLong(KEY_REMOVED_BYTES, 0L) : 0L);
        CONFIG.setFriendLimitMb(friendLimitMb);
        CONFIG.setRoutingOn(prefs.getBoolean(KEY_ROUTING_ON, true));
        themeMode = ThemeMode.fromKey(prefs.getString(KEY_THEME, ThemeMode.SYSTEM.key()));
        loaded = true;
        if (migrated || !today.equals(savedDate)) {
            persistLaptopsLocked(prefs, today);
        }
    }

    public static synchronized LaptopStore.AddResult addOrUpdatePairing(
            Context context, String ip, int port, String token, String name) {
        ensureLoaded(context);
        LaptopStore.AddResult result = CONFIG.addOrUpdateLaptop(ip, port, token, name);
        if (result.status != LaptopStore.AddStatus.LIMIT_FULL) {
            persistLaptopsLocked(prefs(context), CONFIG.checkDayRollover());
        }
        return result;
    }

    public static synchronized void removeLaptop(Context context, String laptopId) {
        ensureLoaded(context);
        if (CONFIG.removeLaptop(laptopId)) {
            persistLaptopsLocked(prefs(context), CONFIG.checkDayRollover());
        }
    }

    public static synchronized void setLaptopOwner(
            Context context, String laptopId, boolean isOwner) {
        ensureLoaded(context);
        CONFIG.setLaptopOwner(laptopId, isOwner);
        persistLaptopsLocked(prefs(context), CONFIG.checkDayRollover());
    }

    public static synchronized void saveFriendLimitMb(Context context, long limitMb) {
        ensureLoaded(context);
        long clean = Math.max(0L, limitMb);
        CONFIG.setFriendLimitMb(clean);
        prefs(context).edit().putLong(KEY_FRIEND_LIMIT_MB, clean).apply();
    }

    public static synchronized void persistUsage(Context context) {
        if (!loaded) {
            return;
        }
        persistLaptopsLocked(prefs(context), CONFIG.checkDayRollover());
    }

    public static synchronized void saveRoutingOn(Context context, boolean routingOn) {
        ensureLoaded(context);
        CONFIG.setRoutingOn(routingOn);
        prefs(context).edit().putBoolean(KEY_ROUTING_ON, routingOn).apply();
    }

    public static synchronized void saveThemeMode(Context context, ThemeMode mode) {
        ensureLoaded(context);
        themeMode = mode == null ? ThemeMode.SYSTEM : mode;
        prefs(context).edit().putString(KEY_THEME, themeMode.key()).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void persistLaptopsLocked(SharedPreferences prefs, String dayKey) {
        prefs.edit()
                .putString(KEY_LAPTOPS_JSON, LaptopStore.toJson(CONFIG.getLaptops()))
                .putString(KEY_USAGE_DATE, dayKey)
                .putLong(KEY_REMOVED_BYTES, CONFIG.getRemovedBytesToday())
                .apply();
    }
}
