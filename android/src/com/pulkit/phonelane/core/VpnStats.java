package com.pulkit.phonelane.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Thread-safe per-app Wi-Fi and mobile-data byte counters for PhoneLane VPN. */
public final class VpnStats {
    /** Per-package byte totals. */
    public static final class AppBytes {
        public final AtomicLong wifiBytes = new AtomicLong();
        public final AtomicLong cellularBytes = new AtomicLong();
    }

    private final Map<String, AppBytes> byApp = new ConcurrentHashMap<>();
    private final AtomicLong totalWifiBytes = new AtomicLong();
    private final AtomicLong totalCellularBytes = new AtomicLong();

    private int blockCount;
    private String lastBlockedHost = "";

    public synchronized void recordBlock(String host) {
        blockCount++;
        lastBlockedHost = host == null ? "" : host;
    }

    public synchronized int getBlockCount() {
        return blockCount;
    }

    public synchronized String getLastBlockedHost() {
        return lastBlockedHost;
    }

    public void record(String packageName, RoutePath path, long bytes) {
        if (bytes <= 0) {
            return;
        }
        if (path == RoutePath.CELLULAR) {
            addSaturated(totalCellularBytes, bytes);
        } else {
            addSaturated(totalWifiBytes, bytes);
        }
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        AppBytes entry = byApp.computeIfAbsent(packageName, k -> new AppBytes());
        if (path == RoutePath.CELLULAR) {
            addSaturated(entry.cellularBytes, bytes);
        } else {
            addSaturated(entry.wifiBytes, bytes);
        }
    }

    private static void addSaturated(AtomicLong target, long delta) {
        target.getAndUpdate(cur -> cur > Long.MAX_VALUE - delta ? Long.MAX_VALUE : cur + delta);
    }

    public long getWifiBytes(String packageName) {
        AppBytes entry = byApp.get(packageName);
        return entry == null ? 0L : entry.wifiBytes.get();
    }

    public long getCellularBytes(String packageName) {
        AppBytes entry = byApp.get(packageName);
        return entry == null ? 0L : entry.cellularBytes.get();
    }

    public long getTotalWifiBytes() {
        return totalWifiBytes.get();
    }

    public long getTotalCellularBytes() {
        return totalCellularBytes.get();
    }

    public synchronized void reset() {
        blockCount = 0;
        lastBlockedHost = "";
        byApp.clear();
        totalWifiBytes.set(0L);
        totalCellularBytes.set(0L);
    }
}
