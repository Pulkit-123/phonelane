package com.pulkit.phonelane.core;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Thread-safe configuration, per-laptop pairing, activity timestamps, and traffic counters. */
public final class ProxyConfig {
    public static final long DEFAULT_IDLE_TIMEOUT_MS = 10L * 60L * 1000L;
    public static final long MIN_IDLE_TIMEOUT_MS = 60_000L;
    public static final long MAX_IDLE_TIMEOUT_MS = 180L * 60L * 1000L;

    private volatile boolean routingOn = true;
    private volatile boolean enforceSourceIp = false;
    private volatile long idleTimeoutMs = DEFAULT_IDLE_TIMEOUT_MS;
    private volatile long friendLimitMb = LaptopStore.DEFAULT_FRIEND_LIMIT_MB;
    private volatile Set<String> customMobileHosts = Collections.emptySet();
    private volatile Runnable configChangeListener;
    private volatile Runnable trafficListener;
    private volatile Consumer<String> laptopRevokeListener;
    private volatile Supplier<String> dayKeySupplier = () -> LocalDate.now().toString();
    private volatile String currentDayKey = LocalDate.now().toString();
    private final int proxyPort;

    private final CopyOnWriteArrayList<PairedLaptop> laptops = new CopyOnWriteArrayList<>();
    private final AtomicLong cellularConnections = new AtomicLong();
    private final AtomicLong cellularBytes = new AtomicLong();
    private final AtomicLong normalConnections = new AtomicLong();
    private final AtomicLong normalBytes = new AtomicLong();
    private final AtomicLong lastAuthActivityMs = new AtomicLong(System.currentTimeMillis());
    private final AtomicInteger activeConnections = new AtomicInteger();

    public ProxyConfig(int proxyPort) {
        this.proxyPort = proxyPort;
    }

    public int getProxyPort() {
        return proxyPort;
    }

    public boolean isRoutingOn() {
        return routingOn;
    }

    public void setRoutingOn(boolean routingOn) {
        this.routingOn = routingOn;
    }

    public boolean isEnforceSourceIp() {
        return enforceSourceIp;
    }

    public void setEnforceSourceIp(boolean enforceSourceIp) {
        this.enforceSourceIp = enforceSourceIp;
    }

    public String getPairedMacIp() {
        return laptops.isEmpty() ? "" : laptops.get(0).getIp();
    }

    public String getPairingToken() {
        return laptops.isEmpty() ? "" : laptops.get(0).getToken();
    }

    public synchronized void setPairing(String macIp, String token) {
        this.enforceSourceIp = false;
        laptops.clear();
        if (macIp != null && !macIp.isEmpty() && token != null && !token.isEmpty()) {
            laptops.add(new PairedLaptop("legacy", macIp, 8766, token, "", true));
        }
    }

    public synchronized void setLaptops(List<PairedLaptop> newLaptops) {
        this.enforceSourceIp = true;
        laptops.clear();
        if (newLaptops != null) {
            laptops.addAll(newLaptops);
        }
    }

    public List<PairedLaptop> getLaptops() {
        return Collections.unmodifiableList(laptops);
    }

    public synchronized LaptopStore.AddResult addOrUpdateLaptop(
            String ip, int port, String token, String name) {
        this.enforceSourceIp = true;
        return LaptopStore.addOrUpdate(laptops, ip, port, token, name);
    }

    /** Data used today by laptops removed since midnight, so removing one does not shrink the total. */
    private long removedBytesToday;

    public synchronized long getRemovedBytesToday() {
        checkDayRollover();
        return removedBytesToday;
    }

    public synchronized void setRemovedBytesToday(long bytes) {
        removedBytesToday = Math.max(0L, bytes);
    }

    public synchronized boolean removeLaptop(String laptopId) {
        checkDayRollover();
        for (PairedLaptop item : laptops) {
            if (item.getId().equals(laptopId)) {
                laptops.remove(item);
                removedBytesToday += item.getBytesToday();
                Consumer<String> listener = this.laptopRevokeListener;
                if (listener != null) {
                    listener.accept(laptopId);
                }
                return true;
            }
        }
        return false;
    }

    public boolean isLaptopPaired(String laptopId) {
        if (laptopId == null || laptopId.isEmpty()) {
            return false;
        }
        for (PairedLaptop item : laptops) {
            if (laptopId.equals(item.getId())) {
                return true;
            }
        }
        return false;
    }

    public synchronized void setLaptopOwner(String laptopId, boolean owner) {
        for (PairedLaptop item : laptops) {
            if (item.getId().equals(laptopId)) {
                item.setOwner(owner);
                return;
            }
        }
    }

    public PairedLaptop authenticateToken(String token, String clientIp) {
        return LaptopStore.authenticate(laptops, token, clientIp, enforceSourceIp);
    }

    public long getFriendLimitMb() {
        return friendLimitMb;
    }

    public void setFriendLimitMb(long limitMb) {
        this.friendLimitMb = Math.max(0L, limitMb);
    }

    public boolean isLimitReached(PairedLaptop laptop) {
        checkDayRollover();
        return LaptopStore.isFriendLimitReached(laptop, friendLimitMb);
    }

    public synchronized void setDayKeySupplier(Supplier<String> supplier) {
        if (supplier != null) {
            this.dayKeySupplier = supplier;
            this.currentDayKey = supplier.get();
        }
    }

    public synchronized String checkDayRollover() {
        String today = dayKeySupplier.get();
        String updated = LaptopStore.rolloverDayIfNeeded(laptops, currentDayKey, today);
        if (!updated.equals(currentDayKey)) {
            removedBytesToday = 0L;
        }
        this.currentDayKey = updated;
        return updated;
    }

    public void recordAuthActivity() {
        lastAuthActivityMs.set(System.currentTimeMillis());
    }

    public void recordAuthActivity(PairedLaptop laptop) {
        long now = System.currentTimeMillis();
        lastAuthActivityMs.set(now);
        if (laptop != null) {
            laptop.recordAuthActivity(now);
        }
    }

    /** A status check or list update: shows the laptop as seen, but is not real traffic. */
    public void recordLaptopSeen(PairedLaptop laptop) {
        if (laptop != null) {
            laptop.recordAuthActivity(System.currentTimeMillis());
        }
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

    public int getConnectedCount(long nowMs) {
        int count = 0;
        for (PairedLaptop laptop : laptops) {
            if (laptop.isConnected(nowMs)) {
                count++;
            }
        }
        return count;
    }

    public void recordConnection(RoutePath path) {
        if (path == RoutePath.CELLULAR) {
            cellularConnections.incrementAndGet();
        } else {
            normalConnections.incrementAndGet();
        }
    }

    public void addBytes(RoutePath path, long bytes) {
        if (bytes <= 0) {
            return;
        }
        if (path == RoutePath.CELLULAR) {
            cellularBytes.addAndGet(bytes);
        } else {
            normalBytes.addAndGet(bytes);
        }
    }

    public void recordBytes(PairedLaptop laptop, RoutePath path, long bytes) {
        if (bytes <= 0) {
            return;
        }
        checkDayRollover();
        addBytes(path, bytes);
        if (path == RoutePath.CELLULAR && laptop != null) {
            laptop.addBytesToday(bytes);
        }
        Runnable listener = trafficListener;
        if (listener != null) {
            listener.run();
        }
    }

    public void setTrafficListener(Runnable listener) {
        this.trafficListener = listener;
    }

    public long getTotalBytesToday() {
        checkDayRollover();
        long total = removedBytesToday;
        for (PairedLaptop laptop : laptops) {
            total += laptop.getBytesToday();
        }
        return total;
    }

    public long getCellularConnections() {
        return cellularConnections.get();
    }

    public long getCellularBytes() {
        return cellularBytes.get();
    }

    public long getNormalConnections() {
        return normalConnections.get();
    }

    public long getNormalBytes() {
        return normalBytes.get();
    }

    public long getIdleTimeoutMs() {
        return idleTimeoutMs;
    }

    public void setIdleTimeoutMs(long timeoutMs) {
        long clamped = Math.max(MIN_IDLE_TIMEOUT_MS, Math.min(MAX_IDLE_TIMEOUT_MS, timeoutMs));
        this.idleTimeoutMs = clamped;
        Runnable listener = this.configChangeListener;
        if (listener != null) {
            listener.run();
        }
    }

    public Set<String> getCustomMobileHosts() {
        return customMobileHosts;
    }

    public void setCustomMobileHosts(Collection<String> hosts) {
        this.customMobileHosts = RoutingRules.normalizeHosts(hosts);
    }

    public void setConfigChangeListener(Runnable listener) {
        this.configChangeListener = listener;
    }

    public void setLaptopRevokeListener(Consumer<String> listener) {
        this.laptopRevokeListener = listener;
    }
}
