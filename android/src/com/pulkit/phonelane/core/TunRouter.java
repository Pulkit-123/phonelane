package com.pulkit.phonelane.core;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/** Dispatches TUN IPv4 packets to DNS, TCP, or UDP forwarders. */
public final class TunRouter {
    public static final int VPN_DNS_IP = IpPacket.ipv4ToInt("10.77.0.2");
    public static final int DNS_PORT = 53;

    /** Resolves whether a DNS query should use Private DNS and returns the provider host. */
    public interface DnsPolicyLookup {
        boolean shouldUsePrivateDns(IpPacket.FlowKey flow);

        String providerHost();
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
        boolean usePrivateDns = dnsPolicy.shouldUsePrivateDns(flow);
        byte[] resp = dnsForwarder.handleQuery(query, usePrivateDns, dnsPolicy.providerHost());
        sink.sendPacket(IpPacket.buildUdp(flow.reversed(), resp));
    }
}
