package com.pulkit.phonelane.core;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Routes per-app DNS queries via DoH/DoT (Wi-Fi first, then mobile data) or plain DNS. */
public final class DnsForwarder {
    /** Abstracts network availability, plain DNS forwarding, and status reporting. */
    public interface NetworkOps {
        boolean isWifiAvailable();

        boolean isCellularAvailable();

        String currentWifiKey();

        byte[] forwardPlainDns(byte[] query) throws IOException;

        default void recordCellularBytes(long bytes) {}
    }

    private final DotClient dotClient;
    private final DohClient dohClient;
    private final FailureMemory failureMemory;
    private final DnsCache dnsCache;
    private final NetworkOps ops;
    private final ConnectionLog connectionLog = new ConnectionLog();
    private final AtomicLong cellularBytes = new AtomicLong();
    private volatile String lastPath = "Idle";

    public DnsForwarder(
            DotClient dotClient,
            FailureMemory failureMemory,
            DnsCache dnsCache,
            NetworkOps ops) {
        this(dotClient, null, failureMemory, dnsCache, ops);
    }

    public DnsForwarder(
            DotClient dotClient,
            DohClient dohClient,
            FailureMemory failureMemory,
            DnsCache dnsCache,
            NetworkOps ops) {
        this.dotClient = dotClient;
        this.dohClient = dohClient;
        this.failureMemory = failureMemory;
        this.dnsCache = dnsCache;
        this.ops = ops;
    }

    public byte[] handleQuery(byte[] query, boolean usePrivateDns, String providerHost) {
        DnsPacket.QueryInfo info = DnsPacket.parseQuery(query);
        byte[] response = usePrivateDns
                ? handleLegacyPrivateDns(query, providerHost)
                : handlePlainDns(query);
        if (info != null && info.qtype == DnsPacket.TYPE_A) {
            dnsCache.recordResponse(info.qname, response);
        }
        return response;
    }

    /** Per-provider query entry point. Null provider with usePrivateDns=true returns SERVFAIL. */
    public byte[] handleQuery(
            byte[] query, boolean usePrivateDns, DnsProviderStore.Provider provider) {
        DnsPacket.QueryInfo info = DnsPacket.parseQuery(query);
        byte[] response = usePrivateDns
                ? handleProviderDns(query, provider)
                : handlePlainDns(query);
        String qname = info != null ? info.qname : "";
        String pName = provider != null ? provider.name : (usePrivateDns ? "missing" : "plain");
        String outcome = (response != null && response.length >= 4 && (response[3] & 0x0F) == 0)
                ? "ok" : "error";
        connectionLog.record(System.currentTimeMillis(), "", qname, pName, lastPath, outcome);
        if (info != null && info.qtype == DnsPacket.TYPE_A) {
            dnsCache.recordResponse(info.qname, response);
        }
        return response;
    }

    private byte[] handlePlainDns(byte[] query) {
        try {
            byte[] resp = ops.forwardPlainDns(query);
            lastPath = "Network's DNS";
            return resp;
        } catch (IOException e) {
            lastPath = "Plain DNS failed";
            return DnsPacket.buildServfail(query);
        }
    }

    private byte[] handleLegacyPrivateDns(byte[] query, String providerHost) {
        String cleanHost = providerHost == null ? "" : providerHost.trim();
        if (cleanHost.isEmpty()) {
            lastPath = "No Private DNS provider";
            return DnsPacket.buildServfail(query);
        }
        String targetKey = "dot:" + cleanHost;
        String wifiKey = ops.currentWifiKey();
        if (ops.isWifiAvailable() && !failureMemory.isFailed(wifiKey, targetKey)) {
            try {
                DotClient.Result res = dotClient.query(RoutePath.NORMAL, wifiKey, cleanHost, query);
                lastPath = "Wi-Fi (Private DNS)";
                return res.response;
            } catch (IOException e) {
                failureMemory.markFailed(wifiKey, targetKey);
            }
        }
        if (ops.isCellularAvailable()) {
            try {
                DotClient.Result res = dotClient.query(RoutePath.CELLULAR, "cellular", cleanHost, query);
                cellularBytes.addAndGet(res.bytes);
                ops.recordCellularBytes(res.bytes);
                lastPath = "Mobile data (Private DNS)";
                return res.response;
            } catch (IOException ignored) {
            }
        }
        lastPath = "Private DNS failed (SERVFAIL)";
        return DnsPacket.buildServfail(query);
    }

    private byte[] handleProviderDns(byte[] query, DnsProviderStore.Provider provider) {
        if (provider == null) {
            lastPath = "Provider missing (SERVFAIL)";
            return DnsPacket.buildServfail(query);
        }
        String targetKey = provider.failureTargetKey();
        String wifiKey = ops.currentWifiKey();
        // Skipping a Wi-Fi path that failed only helps when mobile data can take the lookup.
        if (ops.isWifiAvailable()
                && (!failureMemory.isFailed(wifiKey, targetKey) || !ops.isCellularAvailable())) {
            try {
                DotClient.Result res = sendViaProvider(RoutePath.NORMAL, wifiKey, provider, query);
                lastPath = provider.name + " via Wi-Fi";
                return res.response;
            } catch (IOException e) {
                failureMemory.markFailed(wifiKey, targetKey);
            }
        }
        if (ops.isCellularAvailable()) {
            try {
                DotClient.Result res =
                        sendViaProvider(RoutePath.CELLULAR, "cellular", provider, query);
                cellularBytes.addAndGet(res.bytes);
                ops.recordCellularBytes(res.bytes);
                lastPath = provider.name + " via mobile data";
                return res.response;
            } catch (IOException ignored) {
            }
        }
        lastPath = provider.name + " could not be reached";
        return DnsPacket.buildServfail(query);
    }

    private DotClient.Result sendViaProvider(
            RoutePath path, String networkKey, DnsProviderStore.Provider provider, byte[] query)
            throws IOException {
        if (provider.isDoh()) {
            if (dohClient == null) {
                throw new IOException("DoH client unavailable");
            }
            return dohClient.query(path, networkKey, provider, query);
        }
        if (dotClient == null) {
            throw new IOException("DoT client unavailable");
        }
        return dotClient.query(path, networkKey, provider.host, query);
    }

    public long getCellularBytes() {
        return cellularBytes.get();
    }

    public String getLastPath() {
        return lastPath;
    }

    public ConnectionLog getConnectionLog() {
        return connectionLog;
    }
}
