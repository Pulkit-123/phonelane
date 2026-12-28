package com.pulkit.phonelane;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import com.pulkit.phonelane.core.DnsProviderStore;
import com.pulkit.phonelane.core.DomainRuleStore;
import com.pulkit.phonelane.core.MonthlyUsageStore;
import com.pulkit.phonelane.core.NetworkProfileStore;
import com.pulkit.phonelane.core.PresetCodec;
import com.pulkit.phonelane.core.RoutePath;
import com.pulkit.phonelane.core.VpnLifecyclePolicy;
import com.pulkit.phonelane.core.VpnStats;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Persistent per-app VPN settings, monthly usage, limits, and runtime counters. */
public final class VpnState {
    public static final String ERR_NO_APPS_SELECTED = "Select at least one app first.";
    private static final String PREFS_NAME = "phonelane_vpn_prefs";
    private static final String KEY_PROVIDER = "vpn_provider";
    private static final String KEY_DNS_APPS = "vpn_dns_apps";
    private static final String KEY_DNS_STORE_JSON = "vpn_dns_store_json";
    private static final String KEY_DOMAIN_RULES_JSON = "vpn_domain_rules_json";
    private static final String KEY_PROFILES_JSON = "vpn_profiles_json";
    private static final String KEY_FALLBACK_APPS = "vpn_fallback_apps";
    private static final String KEY_DNS_CELL_BYTES = "vpn_dns_cell_bytes";
    private static final String KEY_MONTHLY_USAGE_JSON = "vpn_monthly_usage_json";
    private static final String KEY_MONTHLY_LIMIT_MB = "vpn_monthly_limit_mb";
    private static final String KEY_LIMIT_NOTIFIED_MONTH = "vpn_limit_notified_month";
    private static final String KEY_ROUTING_ENABLED = "vpn_routing_enabled";
    private static final String KEY_FIRST_RUN_SHOWN = "vpn_first_run_shown";
    private static final String KEY_FIRST_RUN_ACCEPTED = "vpn_first_run_accepted";
    private static final String KEY_NOTIF_PROMPTED_ON_START = "vpn_notif_prompted_on_start";

    private static volatile boolean loaded;
    private static volatile boolean running;
    private static volatile String lastError = "";
    private static volatile String lastDnsPath = "Idle";
    private static volatile long savedDnsCellularBytes;
    private static volatile long sessionDnsCellularBytes;
    private static volatile long monthlyLimitMb;
    private static volatile String limitNotifiedMonth = "";
    private static volatile boolean routingEnabled;
    private static volatile boolean firstRunShown;
    private static volatile boolean firstRunAccepted;
    private static volatile boolean notifPromptedOnStart;
    private static volatile boolean usageDirty;
    private static volatile boolean pendingDirty;
    private static volatile long committedMobileBytes;
    private static MonthlyUsageStore monthlyUsage;
    private static DnsProviderStore dnsStore;
    private static DomainRuleStore domainRules;
    private static NetworkProfileStore profileStore;
    private static final Set<String> fallbackApps = new HashSet<>();
    private static final VpnStats STATS = new VpnStats();
    private static final AtomicLong pendingTotalMobile = new AtomicLong();
    private static final AtomicLong pendingDnsMobile = new AtomicLong();
    private static final AtomicLong pendingOtherWifi = new AtomicLong();
    private static final AtomicLong pendingOtherMobile = new AtomicLong();
    private static final Map<String, VpnStats.AppBytes> pendingByApp = new ConcurrentHashMap<>();

    private VpnState() {}

    public static synchronized void ensureLoaded(Context context) {
        if (loaded) {
            return;
        }
        SharedPreferences prefs = prefs(context);
        if (prefs.contains(KEY_DNS_STORE_JSON)) {
            dnsStore = DnsProviderStore.fromJson(prefs.getString(KEY_DNS_STORE_JSON, ""));
        } else {
            String legacy = prefs.contains(KEY_PROVIDER)
                    ? prefs.getString(KEY_PROVIDER, "")
                    : Settings.Global.getString(context.getContentResolver(), "private_dns_specifier");
            Set<String> legacyApps = prefs.getStringSet(KEY_DNS_APPS, new HashSet<>());
            dnsStore = DnsProviderStore.migrateLegacy(cleanHost(legacy), legacyApps);
            prefs.edit().putString(KEY_DNS_STORE_JSON, dnsStore.toJson()).apply();
        }
        fallbackApps.clear();
        fallbackApps.addAll(prefs.getStringSet(KEY_FALLBACK_APPS, new HashSet<>()));
        domainRules = DomainRuleStore.fromJson(prefs.getString(KEY_DOMAIN_RULES_JSON, ""));
        profileStore = NetworkProfileStore.fromJson(prefs.getString(KEY_PROFILES_JSON, ""));
        savedDnsCellularBytes = prefs.getLong(KEY_DNS_CELL_BYTES, 0L);
        String nowMonth = currentMonth();
        monthlyUsage = MonthlyUsageStore.fromJson(prefs.getString(KEY_MONTHLY_USAGE_JSON, ""), nowMonth);
        committedMobileBytes = monthlyUsage.getTotalMobileBytes();
        monthlyLimitMb = Math.max(0L, prefs.getLong(KEY_MONTHLY_LIMIT_MB, 0L));
        limitNotifiedMonth = prefs.getString(KEY_LIMIT_NOTIFIED_MONTH, "");
        routingEnabled = prefs.getBoolean(KEY_ROUTING_ENABLED, false);
        firstRunShown = prefs.getBoolean(KEY_FIRST_RUN_SHOWN, false);
        firstRunAccepted = prefs.getBoolean(KEY_FIRST_RUN_ACCEPTED, false);
        notifPromptedOnStart = prefs.getBoolean(KEY_NOTIF_PROMPTED_ON_START, false);
        loaded = true;
    }

    public static synchronized List<DnsProviderStore.Provider> getProviders(Context context) {
        ensureLoaded(context);
        return dnsStore.getAllProviders();
    }
    public static synchronized DnsProviderStore.Provider getProviderById(Context context, String id) {
        ensureLoaded(context);
        return dnsStore.getProviderById(id);
    }
    public static synchronized DnsProviderStore.Provider addDnsProvider(
            Context context, String name, String address) {
        ensureLoaded(context);
        DnsProviderStore.Provider added = dnsStore.addProvider(name, address);
        saveDnsStore(context);
        return added;
    }
    public static synchronized DnsProviderStore.RemovedProvider removeDnsProvider(
            Context context, String id) {
        ensureLoaded(context);
        DnsProviderStore.RemovedProvider removed = dnsStore.removeProvider(id);
        saveDnsStore(context);
        return removed;
    }
    public static synchronized void restoreDnsProvider(
            Context context, DnsProviderStore.RemovedProvider removed) {
        ensureLoaded(context);
        dnsStore.restoreProvider(removed);
        if (!removed.affectedApps.isEmpty()) {
            clearNoAppsError();
        }
        saveDnsStore(context);
    }
    public static synchronized String getDefaultProviderId(Context context) {
        ensureLoaded(context);
        return dnsStore.getDefaultProviderId();
    }
    public static synchronized String getAppProviderId(Context context, String pkg) {
        ensureLoaded(context);
        return dnsStore.getAppProviderId(pkg);
    }
    public static synchronized DnsProviderStore.Provider getAppProvider(Context context, String pkg) {
        ensureLoaded(context);
        return dnsStore.getAppProvider(pkg);
    }
    public static synchronized String getAppProviderBadge(Context context, String pkg) {
        ensureLoaded(context);
        DnsProviderStore.Provider p = dnsStore.getAppProvider(pkg);
        return p != null ? p.name : (dnsStore.isAppEnabled(pkg) ? "Missing" : "");
    }
    public static synchronized void setAppProvider(Context context, String pkg, String providerId) {
        ensureLoaded(context);
        dnsStore.setAppProvider(pkg, providerId);
        if (providerId != null && !providerId.trim().isEmpty()) {
            clearNoAppsError();
        }
        saveDnsStore(context);
    }
    public static synchronized DnsProviderStore.Provider getFirstActiveProvider(Context context) {
        ensureLoaded(context);
        return dnsStore.firstActiveProviderInListOrder(context.getPackageName());
    }
    public static synchronized boolean hasUniformDnsChoice(Context context) {
        ensureLoaded(context);
        return dnsStore.hasUniformDnsChoice(getAllowedApps(context));
    }

    public static synchronized boolean isPrivateDnsApp(Context context, String pkg) {
        ensureLoaded(context);
        return dnsStore.isAppEnabled(pkg);
    }

    public static synchronized String packageForDns(Context context, String[] uidPackages) {
        ensureLoaded(context);
        return dnsStore.packageForDns(uidPackages);
    }

    public static synchronized boolean isFallbackApp(Context context, String pkg) {
        ensureLoaded(context);
        return fallbackApps.contains(pkg);
    }

    public static synchronized void setFallbackApp(Context context, String pkg, boolean enabled) {
        ensureLoaded(context);
        if (enabled) {
            fallbackApps.add(pkg);
            clearNoAppsError();
        } else {
            fallbackApps.remove(pkg);
        }
        prefs(context).edit().putStringSet(KEY_FALLBACK_APPS, new HashSet<>(fallbackApps)).apply();
    }

    public static synchronized String exportPresetJson(Context context) {
        ensureLoaded(context);
        return PresetCodec.exportJson("PhoneLane preset", dnsStore);
    }

    public static synchronized int importPreset(Context context, PresetCodec.ParsedPreset preset) {
        ensureLoaded(context);
        int added = PresetCodec.mergeInto(dnsStore, preset);
        if (added > 0) {
            saveDnsStore(context);
        }
        return added;
    }

    public static synchronized DnsProviderStore.Provider getDomainOverrideProvider(
            Context context, String qname) {
        ensureLoaded(context);
        DomainRuleStore.Rule rule = domainRules.match(qname);
        if (rule == null) {
            return null;
        }
        return dnsStore.getProviderById(rule.providerId);
    }

    public static synchronized boolean hasDomainOverride(Context context, String qname) {
        ensureLoaded(context);
        return domainRules.match(qname) != null;
    }

    public static synchronized void setDomainRule(
            Context context, String domain, String providerId) {
        ensureLoaded(context);
        domainRules.setRule(domain, providerId);
        prefs(context).edit().putString(KEY_DOMAIN_RULES_JSON, domainRules.toJson()).apply();
    }

    public static synchronized List<DomainRuleStore.Rule> getDomainRules(Context context) {
        ensureLoaded(context);
        return domainRules.getAllRules();
    }

    public static synchronized void saveNetworkProfile(
            Context context, String name, String ssid, String providerId) {
        ensureLoaded(context);
        profileStore.saveProfile(name, ssid, providerId);
        prefs(context).edit().putString(KEY_PROFILES_JSON, profileStore.toJson()).apply();
    }

    public static synchronized List<NetworkProfileStore.Profile> getNetworkProfiles(Context context) {
        ensureLoaded(context);
        return profileStore.getAll();
    }

    public static synchronized Set<String> getAllowedApps(Context context) {
        ensureLoaded(context);
        Set<String> all = new HashSet<>(dnsStore.getEnabledApps());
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
        return dnsStore.hasAnyEnabledApp(context.getPackageName());
    }

    private static void saveDnsStore(Context context) {
        prefs(context).edit().putString(KEY_DNS_STORE_JSON, dnsStore.toJson()).apply();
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

    private static void clearNoAppsError() {
        if (ERR_NO_APPS_SELECTED.equals(lastError)) {
            lastError = "";
        }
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

    /** Lock-free hot-path recording; drained into MonthlyUsageStore during maintenance/flush. */
    public static void recordAppBytesFast(String packageName, RoutePath path, long bytes) {
        if (bytes <= 0L) {
            return;
        }
        boolean mobile = path == RoutePath.CELLULAR;
        if (packageName == null || packageName.isEmpty()) {
            if (mobile) {
                pendingOtherMobile.addAndGet(bytes);
            } else {
                pendingOtherWifi.addAndGet(bytes);
            }
        } else {
            VpnStats.AppBytes entry =
                    pendingByApp.computeIfAbsent(packageName, k -> new VpnStats.AppBytes());
            if (mobile) {
                entry.cellularBytes.addAndGet(bytes);
            } else {
                entry.wifiBytes.addAndGet(bytes);
            }
        }
        if (mobile) {
            pendingTotalMobile.addAndGet(bytes);
        }
        pendingDirty = true;
    }

    /** Lock-free hot-path DNS cellular byte recording. */
    public static void recordDnsCellularBytesFast(long deltaBytes) {
        if (deltaBytes <= 0L) {
            return;
        }
        pendingDnsMobile.addAndGet(deltaBytes);
        pendingTotalMobile.addAndGet(deltaBytes);
        pendingDirty = true;
    }

    /** Lock-free check including unflushed bytes; avoids YearMonth.now on every chunk. */
    public static boolean isMonthlyLimitReachedFast() {
        return VpnLifecyclePolicy.isMonthlyLimitReached(
                committedMobileBytes + pendingTotalMobile.get(), monthlyLimitMb);
    }

    public static synchronized long getAppMonthlyWifiBytes(Context context, String packageName) {
        ensureLoaded(context);
        syncMonthAndPendingLocked(context);
        return monthlyUsage.getAppWifiBytes(packageName);
    }

    public static synchronized long getAppMonthlyMobileBytes(Context context, String packageName) {
        ensureLoaded(context);
        syncMonthAndPendingLocked(context);
        return monthlyUsage.getAppMobileBytes(packageName);
    }

    public static synchronized long getTotalMonthlyWifiBytes(Context context) {
        ensureLoaded(context);
        syncMonthAndPendingLocked(context);
        return monthlyUsage.getTotalWifiBytes();
    }

    public static synchronized long getTotalMonthlyMobileBytes(Context context) {
        ensureLoaded(context);
        syncMonthAndPendingLocked(context);
        return monthlyUsage.getTotalMobileBytes();
    }

    public static synchronized void flushUsageIfDirty(Context context) {
        if (!loaded) {
            return;
        }
        boolean monthChanged = monthlyUsage == null || !currentMonth().equals(monthlyUsage.getMonth());
        if (!usageDirty && !pendingDirty && !monthChanged) {
            return;
        }
        flushUsage(context);
    }

    public static synchronized void flushUsage(Context context) {
        ensureLoaded(context);
        syncMonthAndPendingLocked(context);
        prefs(context).edit().putString(KEY_MONTHLY_USAGE_JSON, monthlyUsage.toJson()).apply();
        usageDirty = false;
    }

    public static synchronized long getMonthlyLimitMb(Context context) {
        ensureLoaded(context);
        return monthlyLimitMb;
    }

    public static synchronized void setMonthlyLimitMb(Context context, long limitMb) {
        ensureLoaded(context);
        monthlyLimitMb = Math.max(0L, limitMb);
        SharedPreferences.Editor ed = prefs(context).edit().putLong(KEY_MONTHLY_LIMIT_MB, monthlyLimitMb);
        if (!isMonthlyLimitReached(context)) {
            limitNotifiedMonth = "";
            ed.putString(KEY_LIMIT_NOTIFIED_MONTH, "");
        }
        ed.apply();
    }

    public static synchronized boolean isMonthlyLimitReached(Context context) {
        ensureLoaded(context);
        syncMonthAndPendingLocked(context);
        return VpnLifecyclePolicy.isMonthlyLimitReached(
                monthlyUsage.getTotalMobileBytes(), monthlyLimitMb);
    }

    public static synchronized boolean consumeLimitNotification(Context context) {
        ensureLoaded(context);
        String month = syncMonthAndPendingLocked(context);
        if (!VpnLifecyclePolicy.shouldNotifyLimitReached(
                monthlyUsage.getTotalMobileBytes(), monthlyLimitMb, limitNotifiedMonth, month)) {
            return false;
        }
        limitNotifiedMonth = month;
        prefs(context).edit().putString(KEY_LIMIT_NOTIFIED_MONTH, month).apply();
        return true;
    }

    public static synchronized boolean wasRoutingEnabled(Context context) {
        ensureLoaded(context);
        return routingEnabled;
    }

    public static synchronized void setRoutingEnabled(Context context, boolean enabled) {
        ensureLoaded(context);
        routingEnabled = enabled;
        prefs(context).edit().putBoolean(KEY_ROUTING_ENABLED, enabled).apply();
    }

    public static synchronized boolean isFirstRunShown(Context context) {
        ensureLoaded(context);
        return firstRunShown;
    }

    public static synchronized boolean isFirstRunAccepted(Context context) {
        ensureLoaded(context);
        return firstRunAccepted;
    }

    public static synchronized void setFirstRunDecision(Context context, boolean accepted) {
        ensureLoaded(context);
        firstRunShown = true;
        firstRunAccepted = accepted;
        prefs(context).edit()
                .putBoolean(KEY_FIRST_RUN_SHOWN, true)
                .putBoolean(KEY_FIRST_RUN_ACCEPTED, accepted)
                .apply();
    }

    public static synchronized boolean wasNotificationPromptedOnStart(Context context) {
        ensureLoaded(context);
        return notifPromptedOnStart;
    }

    public static synchronized void markNotificationPromptedOnStart(Context context) {
        ensureLoaded(context);
        notifPromptedOnStart = true;
        prefs(context).edit().putBoolean(KEY_NOTIF_PROMPTED_ON_START, true).apply();
    }

    private static String syncMonthAndPendingLocked(Context context) {
        String nowMonth = currentMonth();
        if (monthlyUsage.rolloverIfNeeded(nowMonth)) {
            limitNotifiedMonth = "";
            usageDirty = false;
            committedMobileBytes = 0L;
            prefs(context).edit()
                    .putString(KEY_MONTHLY_USAGE_JSON, monthlyUsage.toJson())
                    .putString(KEY_LIMIT_NOTIFIED_MONTH, "")
                    .apply();
        }
        drainPendingLocked(nowMonth);
        return nowMonth;
    }

    private static void drainPendingLocked(String nowMonth) {
        boolean changed = false;
        long dnsDelta = pendingDnsMobile.getAndSet(0L);
        if (dnsDelta > 0L) {
            monthlyUsage.recordDnsMobile(nowMonth, dnsDelta);
            changed = true;
        }
        long otherW = pendingOtherWifi.getAndSet(0L);
        if (otherW > 0L) {
            monthlyUsage.record(nowMonth, "", RoutePath.NORMAL, otherW);
            changed = true;
        }
        long otherM = pendingOtherMobile.getAndSet(0L);
        if (otherM > 0L) {
            monthlyUsage.record(nowMonth, "", RoutePath.CELLULAR, otherM);
            changed = true;
        }
        long drainedMobile = dnsDelta + otherM;
        for (Map.Entry<String, VpnStats.AppBytes> e : pendingByApp.entrySet()) {
            long w = e.getValue().wifiBytes.getAndSet(0L);
            long m = e.getValue().cellularBytes.getAndSet(0L);
            if (w > 0L) {
                monthlyUsage.record(nowMonth, e.getKey(), RoutePath.NORMAL, w);
                changed = true;
            }
            if (m > 0L) {
                monthlyUsage.record(nowMonth, e.getKey(), RoutePath.CELLULAR, m);
                drainedMobile += m;
                changed = true;
            }
        }
        committedMobileBytes = monthlyUsage.getTotalMobileBytes();
        if (drainedMobile > 0L) {
            pendingTotalMobile.addAndGet(-drainedMobile);
        }
        if (changed) {
            usageDirty = true;
        }
        pendingDirty = false;
    }

    private static String currentMonth() {
        return YearMonth.now().toString();
    }

    private static String cleanHost(String raw) {
        return raw == null ? "" : raw.trim();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
