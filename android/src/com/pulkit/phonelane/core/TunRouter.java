package com.pulkit.phonelane.core;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/** Dispatches TUN IPv4 packets to DNS, TCP, or UDP forwarders. */
public final class TunRouter {
    public static final int VPN_DNS_IP = IpPacket.ipv4ToInt("10.77.0.2");
    public static final int DNS_PORT = 53;

    /** Per-query DNS routing decision. */
    public static final class DnsQueryDecision {
        public final boolean usePrivateDns;
        public final DnsProviderStore.Provider provider;

        public DnsQueryDecision(boolean usePrivateDns, DnsProviderStore.Provider provider) {
            this.usePrivateDns = usePrivateDns;
            this.provider = provider;
        }
    }

    /** Resolves whether a DNS query should use Private DNS and returns the provider. */
    public interface DnsPolicyLookup {
        boolean shouldUsePrivateDns(IpPacket.FlowKey flow);

        String providerHost();

        /** Return non-null to use per-provider routing with a single UID lookup per query. */
        default DnsQueryDecision decideQuery(IpPacket.FlowKey flow) {
            return null;
        }

        /** False when apps in the tunnel do not all share the same DNS choice (zeros TTLs). */
        default boolean hasUniformChoice() {
            return true;
        }

        /** Return non-null to override the app's DNS provider for a specific domain. */
        default DnsQueryDecision resolveDomainOverride(String qname) {
            return null;
        }
    }

    private final DnsForwarder dnsForwarder;
    private final DnsPolicyLookup dnsPolicy;
    private final TcpForwarder tcpForwarder;
    private final UdpNatForwarder udpForwarder;
    private final TcpForwarder.PacketSink sink;
    private final ExecutorService executor;
    private final boolean routeAllTraffic;

    public TunRouter(
            DnsForwarder dnsForwarder,
            DnsPolicyLookup dnsPolicy,
            TcpForwarder tcpForwarder,
            UdpNatForwarder udpForwarder,
            TcpForwarder.PacketSink sink,
            ExecutorService executor,
            boolean routeAllTraffic) {
        this.dnsForwarder = dnsForwarder;
        this.dnsPolicy = dnsPolicy;
        this.tcpForwarder = tcpForwarder;
        this.udpForwarder = udpForwarder;
        this.sink = sink;
        this.executor = executor;
        this.routeAllTraffic = routeAllTraffic;
    }

    public void routePacket(byte[] raw, int len) {
        IpPacket.Parsed pkt = IpPacket.parse(raw, len);
        if (pkt == null) {
            return;
        }
        if (pkt.protocol == IpPacket.PROTO_UDP
                && pkt.flow.dstIp == VPN_DNS_IP
                && pkt.flow.dstPort == DNS_PORT) {
            byte[] query = pkt.copyPayload(raw);
            try {
                executor.execute(() -> handleDns(pkt.flow, query));
            } catch (RejectedExecutionException ignored) {
            }
            return;
        }
        if (!routeAllTraffic) {
            return;
        }
        if (pkt.protocol == IpPacket.PROTO_TCP && tcpForwarder != null) {
            tcpForwarder.handlePacket(pkt, raw);
        } else if (pkt.protocol == IpPacket.PROTO_UDP && udpForwarder != null) {
            udpForwarder.handlePacket(pkt, raw);
        }
    }

    private void handleDns(IpPacket.FlowKey flow, byte[] query) {
        DnsPacket.QueryInfo info = DnsPacket.parseQuery(query);
        DnsQueryDecision decision = info != null
                ? dnsPolicy.resolveDomainOverride(info.qname)
                : null;
        if (decision == null) {
            decision = dnsPolicy.decideQuery(flow);
        }
        byte[] resp;
        if (decision != null) {
            resp = dnsForwarder.handleQuery(query, decision.usePrivateDns, decision.provider);
        } else {
            boolean usePrivateDns = dnsPolicy.shouldUsePrivateDns(flow);
            resp = dnsForwarder.handleQuery(query, usePrivateDns, dnsPolicy.providerHost());
        }
        if (!dnsPolicy.hasUniformChoice()) {
            resp = DnsPacket.zeroAnswerTtls(resp);
        }
        sink.sendPacket(IpPacket.buildUdp(flow.reversed(), resp));
    }
}
