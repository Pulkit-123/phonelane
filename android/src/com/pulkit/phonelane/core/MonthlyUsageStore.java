package com.pulkit.phonelane.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure Java per-app monthly Wi-Fi and mobile-data usage store with calendar month rollover. */
public final class MonthlyUsageStore {
    /** Mutable per-app byte totals for the current calendar month. */
    public static final class Entry {
        public long wifiBytes;
        public long mobileBytes;

        public Entry() {}

        public Entry(long wifiBytes, long mobileBytes) {
            this.wifiBytes = Math.max(0L, wifiBytes);
            this.mobileBytes = Math.max(0L, mobileBytes);
        }
    }

    private static final Pattern MONTH_PATTERN = Pattern.compile("\"month\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern DNS_MOBILE_PATTERN = Pattern.compile("\"dnsMobile\"\\s*:\\s*(\\d+)");
    private static final Pattern OTHER_WIFI_PATTERN = Pattern.compile("\"otherWifi\"\\s*:\\s*(\\d+)");
    private static final Pattern OTHER_MOBILE_PATTERN = Pattern.compile("\"otherMobile\"\\s*:\\s*(\\d+)");
    private static final Pattern APP_PATTERN = Pattern.compile(
            "\"pkg\"\\s*:\\s*\"([^\"]*)\"\\s*,\\s*\"w\"\\s*:\\s*(\\d+)\\s*,\\s*\"m\"\\s*:\\s*(\\d+)");

    private String month;
    private long dnsMobileBytes;
    private long otherWifiBytes;
    private long otherMobileBytes;
    private final Map<String, Entry> byApp = new HashMap<>();

    public MonthlyUsageStore(String initialMonth) {
        this.month = normalizeMonth(initialMonth);
    }

    public synchronized String getMonth() {
        return month;
    }

    public synchronized boolean rolloverIfNeeded(String currentMonth) {
        String norm = normalizeMonth(currentMonth);
        if (norm.isEmpty() || norm.equals(month)) {
            return false;
        }
        month = norm;
        dnsMobileBytes = 0L;
        otherWifiBytes = 0L;
        otherMobileBytes = 0L;
        byApp.clear();
        return true;
    }

    public synchronized void record(String packageName, RoutePath path, long bytes) {
        record(month, packageName, path, bytes);
    }

    public synchronized void record(String currentMonth, String packageName, RoutePath path, long bytes) {
        rolloverIfNeeded(currentMonth);
        if (bytes <= 0L) {
            return;
        }
        boolean mobile = path == RoutePath.CELLULAR;
        if (packageName == null || packageName.isEmpty()) {
            if (mobile) {
                otherMobileBytes = satAdd(otherMobileBytes, bytes);
            } else {
                otherWifiBytes = satAdd(otherWifiBytes, bytes);
            }
            return;
        }
        Entry entry = byApp.computeIfAbsent(packageName, k -> new Entry());
        if (mobile) {
            entry.mobileBytes = satAdd(entry.mobileBytes, bytes);
        } else {
            entry.wifiBytes = satAdd(entry.wifiBytes, bytes);
        }
    }

    public synchronized void recordDnsMobile(String currentMonth, long bytes) {
        rolloverIfNeeded(currentMonth);
        if (bytes > 0L) {
            dnsMobileBytes = satAdd(dnsMobileBytes, bytes);
        }
    }

    public synchronized long getAppWifiBytes(String packageName) {
        Entry entry = packageName == null ? null : byApp.get(packageName);
        return entry == null ? 0L : entry.wifiBytes;
    }

    public synchronized long getAppMobileBytes(String packageName) {
        Entry entry = packageName == null ? null : byApp.get(packageName);
        return entry == null ? 0L : entry.mobileBytes;
    }

    public synchronized long getDnsMobileBytes() {
        return dnsMobileBytes;
    }

    public synchronized long getTotalWifiBytes() {
        long sum = otherWifiBytes;
        for (Entry e : byApp.values()) {
            sum = satAdd(sum, e.wifiBytes);
        }
        return sum;
    }

    public synchronized long getTotalMobileBytes() {
        long sum = satAdd(dnsMobileBytes, otherMobileBytes);
        for (Entry e : byApp.values()) {
            sum = satAdd(sum, e.mobileBytes);
        }
        return sum;
    }

    private static long satAdd(long a, long b) {
        long cleanA = Math.max(0L, a);
        long cleanB = Math.max(0L, b);
        return cleanA > Long.MAX_VALUE - cleanB ? Long.MAX_VALUE : cleanA + cleanB;
    }

    public synchronized Map<String, Entry> snapshotApps() {
        Map<String, Entry> copy = new HashMap<>();
        for (Map.Entry<String, Entry> e : byApp.entrySet()) {
            copy.put(e.getKey(), new Entry(e.getValue().wifiBytes, e.getValue().mobileBytes));
        }
        return Collections.unmodifiableMap(copy);
    }

    public synchronized String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"month\":\"").append(escape(month)).append('"');
        sb.append(",\"dnsMobile\":").append(dnsMobileBytes);
        sb.append(",\"otherWifi\":").append(otherWifiBytes);
        sb.append(",\"otherMobile\":").append(otherMobileBytes);
        sb.append(",\"apps\":[");
        boolean first = true;
        for (Map.Entry<String, Entry> e : byApp.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"pkg\":\"").append(escape(e.getKey())).append('"');
            sb.append(",\"w\":").append(e.getValue().wifiBytes);
            sb.append(",\"m\":").append(e.getValue().mobileBytes).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    public static MonthlyUsageStore fromJson(String json, String currentMonth) {
        String normCurrent = normalizeMonth(currentMonth);
        MonthlyUsageStore store = new MonthlyUsageStore(normCurrent);
        if (json == null || json.trim().isEmpty()) {
            return store;
        }
        Matcher mm = MONTH_PATTERN.matcher(json);
        if (!mm.find() || !normCurrent.equals(mm.group(1))) {
            return store;
        }
        store.dnsMobileBytes = extractLong(DNS_MOBILE_PATTERN, json);
        store.otherWifiBytes = extractLong(OTHER_WIFI_PATTERN, json);
        store.otherMobileBytes = extractLong(OTHER_MOBILE_PATTERN, json);
        Matcher am = APP_PATTERN.matcher(json);
        while (am.find()) {
            String pkg = am.group(1);
            long w = parseLongSafe(am.group(2));
            long m = parseLongSafe(am.group(3));
            if (pkg != null && !pkg.isEmpty() && (w > 0 || m > 0)) {
                store.byApp.put(pkg, new Entry(w, m));
            }
        }
        return store;
    }

    private static long extractLong(Pattern pattern, String json) {
        Matcher m = pattern.matcher(json);
        return m.find() ? parseLongSafe(m.group(1)) : 0L;
    }

    private static long parseLongSafe(String raw) {
        try {
            return Math.max(0L, Long.parseLong(raw));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static String normalizeMonth(String month) {
        return month == null ? "" : month.trim();
    }

    private static String escape(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
