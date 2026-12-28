package com.pulkit.phonelane.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Bounded thread-safe ring buffer of recent DNS lookup decisions for inspection. */
public final class ConnectionLog {
    public static final int DEFAULT_MAX_ENTRIES = 80;

    /** Immutable snapshot of a single DNS lookup outcome. */
    public static final class Entry {
        public final long tsMs;
        public final String app;
        public final String host;
        public final String provider;
        public final String path;
        public final String outcome;

        public Entry(
                long tsMs, String app, String host, String provider, String path, String outcome) {
            this.tsMs = tsMs;
            this.app = app == null ? "" : app;
            this.host = host == null ? "" : host;
            this.provider = provider == null ? "" : provider;
            this.path = path == null ? "" : path;
            this.outcome = outcome == null ? "" : outcome;
        }
    }

    private final int maxEntries;
    private final Deque<Entry> entries = new ArrayDeque<>();

    public ConnectionLog() {
        this(DEFAULT_MAX_ENTRIES);
    }

    public ConnectionLog(int maxEntries) {
        this.maxEntries = Math.max(1, maxEntries);
    }

    public synchronized void record(
            long tsMs, String app, String host, String provider, String path, String outcome) {
        if (entries.size() >= maxEntries) {
            entries.removeLast();
        }
        entries.addFirst(new Entry(tsMs, app, host, provider, path, outcome));
    }

    public synchronized List<Entry> snapshot(int limit) {
        int cap = Math.max(1, Math.min(limit, entries.size()));
        List<Entry> out = new ArrayList<>(cap);
        int i = 0;
        for (Entry e : entries) {
            if (i++ >= cap) {
                break;
            }
            out.add(e);
        }
        return out;
    }

    public synchronized void clear() {
        entries.clear();
    }

    public synchronized int size() {
        return entries.size();
    }
}
