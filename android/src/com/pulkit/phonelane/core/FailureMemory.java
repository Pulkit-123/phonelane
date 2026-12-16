package com.pulkit.phonelane.core;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Remembers Wi-Fi-blocked targets per Wi-Fi network for 10 minutes. */
public final class FailureMemory {
    public static final long DEFAULT_TTL_MS = 10 * 60 * 1000L;

    private final Map<String, Long> failures = new ConcurrentHashMap<>();
    private final long ttlMs;
    private final LongSupplier clockMs;

    public FailureMemory() {
        this(DEFAULT_TTL_MS, System::currentTimeMillis);
    }

    public FailureMemory(long ttlMs, LongSupplier clockMs) {
        this.ttlMs = ttlMs;
        this.clockMs = clockMs;
    }

    public void markFailed(String networkKey, String targetKey) {
        if (networkKey == null || networkKey.isEmpty() || targetKey == null || targetKey.isEmpty()) {
            return;
        }
        failures.put(composeKey(networkKey, targetKey), clockMs.getAsLong() + ttlMs);
    }

    public boolean isFailed(String networkKey, String targetKey) {
        if (networkKey == null || networkKey.isEmpty() || targetKey == null || targetKey.isEmpty()) {
            return false;
        }
        String key = composeKey(networkKey, targetKey);
        Long until = failures.get(key);
        if (until == null) {
            return false;
        }
        if (clockMs.getAsLong() >= until) {
            failures.remove(key, until);
            return false;
        }
        return true;
    }

    public void clear() {
        failures.clear();
    }

    private static String composeKey(String networkKey, String targetKey) {
        return networkKey + "|" + targetKey;
    }
}
