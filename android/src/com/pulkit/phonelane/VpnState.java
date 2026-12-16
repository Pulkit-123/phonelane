package com.pulkit.phonelane;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import com.pulkit.phonelane.core.VpnStats;
import java.util.HashSet;
import java.util.Set;

/** Persistent per-app VPN settings, provider hostname, and runtime counters. */
public final class VpnState {
    private static final String PREFS_NAME = "phonelane_vpn_prefs";
    private static final String KEY_PROVIDER = "vpn_provider";
    private static final String KEY_DNS_APPS = "vpn_dns_apps";
    private static final String KEY_FALLBACK_APPS = "vpn_fallback_apps";
    private static final String KEY_DNS_CELL_BYTES = "vpn_dns_cell_bytes";

    private static volatile boolean loaded;
    private static volatile boolean running;
    private static volatile String lastError = "";
    private static volatile String lastDnsPath = "Idle";
    private static volatile String providerHost = "";
    private static volatile long savedDnsCellularBytes;
    private static volatile long sessionDnsCellularBytes;
    private static final Set<String> dnsApps = new HashSet<>();
    private static final Set<String> fallbackApps = new HashSet<>();
    private static final VpnStats STATS = new VpnStats();

    private VpnState() {}

    public static synchronized void ensureLoaded(Context context) {
        if (loaded) {
            return;
        }
        SharedPreferences prefs = prefs(context);
        if (prefs.contains(KEY_PROVIDER)) {
            providerHost = cleanHost(prefs.getString(KEY_PROVIDER, ""));
        } else {
            String sys = Settings.Global.getString(context.getContentResolver(), "private_dns_specifier");
            providerHost = cleanHost(sys);
            if (!providerHost.isEmpty()) {
                prefs.edit().putString(KEY_PROVIDER, providerHost).apply();
            }
        }
        dnsApps.clear();
        dnsApps.addAll(prefs.getStringSet(KEY_DNS_APPS, new HashSet<>()));
        fallbackApps.clear();
        fallbackApps.addAll(prefs.getStringSet(KEY_FALLBACK_APPS, new HashSet<>()));
        savedDnsCellularBytes = prefs.getLong(KEY_DNS_CELL_BYTES, 0L);
        loaded = true;
    }

    public static synchronized String getProviderHost(Context context) {
        ensureLoaded(context);
        return providerHost;
    }

    public static synchronized void setProviderHost(Context context, String host) {
        ensureLoaded(context);
        providerHost = cleanHost(host);
        prefs(context).edit().putString(KEY_PROVIDER, providerHost).apply();
    }

    public static synchronized boolean isPrivateDnsApp(Context context, String pkg) {
        ensureLoaded(context);
        return dnsApps.contains(pkg);
    }

    public static synchronized boolean isFallbackApp(Context context, String pkg) {
        ensureLoaded(context);
        return fallbackApps.contains(pkg);
    }

    public static synchronized void setPrivateDnsApp(Context context, String pkg, boolean enabled) {
        ensureLoaded(context);
        if (enabled) {
            dnsApps.add(pkg);
        } else {
            dnsApps.remove(pkg);
        }
        prefs(context).edit().putStringSet(KEY_DNS_APPS, new HashSet<>(dnsApps)).apply();
    }

    public static synchronized void setFallbackApp(Context context, String pkg, boolean enabled) {
        ensureLoaded(context);
        if (enabled) {
            fallbackApps.add(pkg);
        } else {
            fallbackApps.remove(pkg);
        }
        prefs(context).edit().putStringSet(KEY_FALLBACK_APPS, new HashSet<>(fallbackApps)).apply();
    }

    public static synchronized Set<String> getAllowedApps(Context context) {
        ensureLoaded(context);
        Set<String> all = new HashSet<>(dnsApps);
        all.addAll(fallbackApps);
        all.remove(context.getPackageName());
        return all;
    }

    public static synchronized boolean hasAnyFallbackApp(Context context) {
        ensureLoaded(context);
        for (String pkg : fallbackApps) {
            if (!pkg.equals(context.getPackageName())) {
                return true;
            }
        }
        return false;
    }

    public static synchronized boolean hasAnyPrivateDnsApp(Context context) {
        ensureLoaded(context);
        for (String pkg : dnsApps) {
            if (!pkg.equals(context.getPackageName())) {
                return true;
            }
        }
        return false;
    }

    public static boolean isRunning() {
        return running;
    }

    public static void setRunning(boolean isRunning) {
        running = isRunning;
    }

    public static String getLastError() {
        return lastError;
    }

    public static void setLastError(String error) {
        lastError = error == null ? "" : error;
    }

    public static String getLastDnsPath() {
        return lastDnsPath;
    }

    public static void setLastDnsPath(String path) {
        lastDnsPath = path == null ? "Idle" : path;
    }

    public static void setSessionDnsCellularBytes(long bytes) {
        sessionDnsCellularBytes = Math.max(0L, bytes);
    }

    public static synchronized long getTotalDnsCellularBytes(Context context) {
        ensureLoaded(context);
        return savedDnsCellularBytes + sessionDnsCellularBytes;
    }

    public static synchronized void commitSessionDnsBytes(Context context) {
        ensureLoaded(context);
        if (sessionDnsCellularBytes > 0) {
            savedDnsCellularBytes += sessionDnsCellularBytes;
            sessionDnsCellularBytes = 0L;
            prefs(context).edit().putLong(KEY_DNS_CELL_BYTES, savedDnsCellularBytes).apply();
        }
    }

    public static VpnStats getStats() {
        return STATS;
    }

    private static String cleanHost(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
