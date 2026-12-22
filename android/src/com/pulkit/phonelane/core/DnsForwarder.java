package com.pulkit.phonelane.core;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Routes per-app DNS queries via DoT (Wi-Fi first, then mobile data) or plain DNS. */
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
    private final FailureMemory failureMemory;
    private final DnsCache dnsCache;
    private final NetworkOps ops;
    private final AtomicLong cellularBytes = new AtomicLong();
    private volatile String lastPath = "Idle";

    public DnsForwarder(
            DotClient dotClient,
            FailureMemory failureMemory,
            DnsCache dnsCache,
            NetworkOps ops) {
        this.dotClient = dotClient;
        this.failureMemory = failureMemory;
        this.dnsCache = dnsCache;
        this.ops = ops;
    }

    public byte[] handleQuery(byte[] query, boolean usePrivateDns, String providerHost) {
        DnsPacket.QueryInfo info = DnsPacket.parseQuery(query);
        byte[] response = usePrivateDns
                ? handlePrivateDns(query, providerHost)
                : handlePlainDns(query);
        if (info != null && info.qtype == DnsPacket.TYPE_A) {
            dnsCache.recordResponse(info.qname, response);
        }
        return response;
    }

    private byte[] handlePlainDns(byte[] query) {
        try {
            byte[] resp = ops.forwardPlainDns(query);
            lastPath = "Active network (plain DNS)";
            return resp;
        } catch (IOException e) {
            lastPath = "Plain DNS failed";
            return DnsPacket.buildServfail(query);
        }
    }

    private byte[] handlePrivateDns(byte[] query, String providerHost) {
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

    public long getCellularBytes() {
        return cellularBytes.get();
    }

    public String getLastPath() {
        return lastPath;
    }
}
