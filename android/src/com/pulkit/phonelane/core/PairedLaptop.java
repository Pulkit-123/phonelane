package com.pulkit.phonelane.core;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Per-laptop pairing record, live connection state, and daily mobile data counter. */
public final class PairedLaptop {
    public static final long CONNECTED_WINDOW_MS = 90_000L;

    private final String id;
    private volatile String ip;
    private volatile int port;
    private volatile String token;
    private volatile String name;
    private volatile boolean owner;
    private volatile Set<String> customMobileHosts = Collections.emptySet();

    private final AtomicLong bytesToday = new AtomicLong();
    private final AtomicLong lastAuthActivityMs = new AtomicLong(0L);
    private final AtomicInteger activeConnections = new AtomicInteger(0);

    public PairedLaptop(String id, String ip, int port, String token, String name, boolean owner) {
        this(id, ip, port, token, name, owner, 0L);
    }

    public PairedLaptop(
            String id,
            String ip,
            int port,
            String token,
            String name,
            boolean owner,
            long bytesToday) {
        this.id = id == null ? "" : id;
        this.ip = ip == null ? "" : ip;
        this.port = port;
        this.token = token == null ? "" : token;
        this.name = name == null ? "" : name.trim();
        this.owner = owner;
        this.bytesToday.set(Math.max(0L, bytesToday));
    }

    public String getId() {
        return id;
    }

    public String getIp() {
        return ip;
    }

    public int getPort() {
        return port;
    }

    public String getToken() {
        return token;
    }

    public String getName() {
        return name;
    }

    public String displayName() {
        return name.isEmpty() ? ip : name;
    }

    public boolean isOwner() {
        return owner;
    }

    public void setOwner(boolean owner) {
        this.owner = owner;
    }

    public void updateEndpoint(String ip, int port, String token, String name) {
        if (ip != null && !ip.isEmpty()) {
            this.ip = ip;
        }
        if (port > 0) {
            this.port = port;
        }
        if (token != null && !token.isEmpty()) {
            this.token = token;
        }
        if (name != null && !name.trim().isEmpty()) {
            this.name = name.trim();
        }
    }

    public void updateNameIfPresent(String newName) {
        if (newName != null && !newName.trim().isEmpty()) {
            this.name = newName.trim();
        }
    }

    public long getBytesToday() {
        return bytesToday.get();
    }

    public void addBytesToday(long bytes) {
        if (bytes > 0) {
            bytesToday.getAndUpdate(cur -> cur > Long.MAX_VALUE - bytes ? Long.MAX_VALUE : cur + bytes);
        }
    }

    public void resetBytesToday() {
        bytesToday.set(0L);
    }

    public void recordAuthActivity(long nowMs) {
        lastAuthActivityMs.set(nowMs);
    }

    public long getLastAuthActivityMs() {
        return lastAuthActivityMs.get();
    }

    public int incrementActiveConnections() {
        return activeConnections.incrementAndGet();
    }

    public int decrementActiveConnections() {
        return activeConnections.decrementAndGet();
    }

    public int getActiveConnections() {
        return activeConnections.get();
    }

    public boolean isConnected(long nowMs) {
        if (activeConnections.get() > 0) {
            return true;
        }
        long last = lastAuthActivityMs.get();
        return last > 0 && (nowMs - last) < CONNECTED_WINDOW_MS;
    }

    public Set<String> getCustomMobileHosts() {
        return customMobileHosts;
    }

    public void setCustomMobileHosts(Iterable<String> hosts) {
        this.customMobileHosts = RoutingRules.normalizeHosts(hosts);
    }
}
