package com.pulkit.phonelane.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Maps resolved IPv4 addresses back to hostnames for blocked-host fallback memory. */
public final class DnsCache {
    private static final long MIN_TTL_MS = 60_000L;
    private static final long MAX_TTL_MS = 3_600_000L;

    private static final class Entry {
        final String host;
        final long expiresAtMs;

        Entry(String host, long expiresAtMs) {
            this.host = host;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final Map<Integer, Entry> byIp = new ConcurrentHashMap<>();
    private final LongSupplier clockMs;

    public DnsCache() {
        this(System::currentTimeMillis);
    }

    public DnsCache(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    public void recordResponse(String qname, byte[] dnsResponse) {
        if (qname == null || qname.isEmpty() || dnsResponse == null) {
            return;
        }
        List<DnsPacket.ARecord> records = DnsPacket.extractARecords(dnsResponse);
        if (records.isEmpty()) {
            return;
        }
        long now = clockMs.getAsLong();
        for (DnsPacket.ARecord rec : records) {
            long ttlMs = Math.max(MIN_TTL_MS, Math.min(MAX_TTL_MS, rec.ttlSeconds * 1000L));
            byIp.put(rec.ipv4, new Entry(qname, now + ttlMs));
        }
    }

    public String lookupHost(int ipv4) {
        Entry entry = byIp.get(ipv4);
        if (entry == null) {
            return null;
        }
        if (clockMs.getAsLong() >= entry.expiresAtMs) {
            byIp.remove(ipv4, entry);
            return null;
        }
        return entry.host;
    }

    public void clear() {
        byIp.clear();
    }
}
