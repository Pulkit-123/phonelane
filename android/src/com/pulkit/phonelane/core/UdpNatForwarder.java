package com.pulkit.phonelane.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;

/** Pure Java UDP NAT forwarder with 60s idle timeout; drops UDP/443 for fallback apps. */
public final class UdpNatForwarder implements AutoCloseable {
    public static final long IDLE_TIMEOUT_MS = 60_000L;
    private static final int MAX_UDP_BYTES = 2048;

    /** Network provider for protected default-network UDP sockets. */
    public interface NetworkOps {
        DatagramSocket createDatagramSocket() throws IOException;

        TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey flow);

        void recordBytes(String packageName, RoutePath path, long bytes);
    }

    private static final class NatEntry {
        final IpPacket.FlowKey reverseFlow;
        final DatagramSocket socket;
        final String packageName;
        volatile long lastUsedMs;

        NatEntry(IpPacket.FlowKey flow, DatagramSocket socket, String packageName, long nowMs) {
            this.reverseFlow = flow.reversed();
            this.socket = socket;
            this.packageName = packageName;
            this.lastUsedMs = nowMs;
        }
    }

    private final TcpForwarder.PacketSink sink;
    private final NetworkOps ops;
    private final ExecutorService executor;
    private final LongSupplier clockMs;
    private final Map<IpPacket.FlowKey, NatEntry> nat = new ConcurrentHashMap<>();

    public UdpNatForwarder(
            TcpForwarder.PacketSink sink,
            NetworkOps ops,
            ExecutorService executor) {
        this(sink, ops, executor, System::currentTimeMillis);
    }

    public UdpNatForwarder(
            TcpForwarder.PacketSink sink,
            NetworkOps ops,
            ExecutorService executor,
            LongSupplier clockMs) {
        this.sink = sink;
        this.ops = ops;
        this.executor = executor;
        this.clockMs = clockMs;
    }

    public void handlePacket(IpPacket.Parsed pkt, byte[] raw) {
        TcpForwarder.AppPolicy policy = ops.policyForFlow(pkt.flow);
        if (policy.mobileFallback && pkt.flow.dstPort == 443) {
            // Drop QUIC for fallback apps so connections fall back to TCP.
            return;
        }
        NatEntry entry = nat.get(pkt.flow);
        if (entry == null || entry.socket.isClosed()) {
            entry = openNatEntry(pkt.flow, policy.packageName);
            if (entry == null) {
                return;
            }
        }
        entry.lastUsedMs = clockMs.getAsLong();
        byte[] payload = pkt.copyPayload(raw);
        try {
            InetAddress dst = IpPacket.intToAddress(pkt.flow.dstIp);
            entry.socket.send(new DatagramPacket(payload, payload.length, dst, pkt.flow.dstPort));
            ops.recordBytes(entry.packageName, RoutePath.NORMAL, payload.length);
        } catch (IOException e) {
            nat.remove(pkt.flow, entry);
            entry.socket.close();
        }
    }

    private NatEntry openNatEntry(IpPacket.FlowKey flow, String packageName) {
        try {
            DatagramSocket sock = ops.createDatagramSocket();
            NatEntry entry = new NatEntry(flow, sock, packageName, clockMs.getAsLong());
            NatEntry prev = nat.putIfAbsent(flow, entry);
            if (prev != null) {
                sock.close();
                return prev;
            }
            try {
                executor.execute(() -> pumpReplies(flow, entry));
            } catch (RejectedExecutionException rejected) {
                nat.remove(flow, entry);
                sock.close();
                return null;
            }
            return entry;
        } catch (IOException e) {
            return null;
        }
    }

    private void pumpReplies(IpPacket.FlowKey flow, NatEntry entry) {
        byte[] buf = new byte[MAX_UDP_BYTES];
        DatagramPacket dp = new DatagramPacket(buf, buf.length);
        try {
            while (!entry.socket.isClosed()) {
                entry.socket.receive(dp);
                entry.lastUsedMs = clockMs.getAsLong();
                byte[] reply = java.util.Arrays.copyOf(dp.getData(), dp.getLength());
                ops.recordBytes(entry.packageName, RoutePath.NORMAL, reply.length);
                sink.sendPacket(IpPacket.buildUdp(entry.reverseFlow, reply));
            }
        } catch (IOException ignored) {
        } finally {
            nat.remove(flow, entry);
            entry.socket.close();
        }
    }

    public void closeIdle() {
        long now = clockMs.getAsLong();
        Iterator<Map.Entry<IpPacket.FlowKey, NatEntry>> it = nat.entrySet().iterator();
        while (it.hasNext()) {
            NatEntry entry = it.next().getValue();
            if (now - entry.lastUsedMs >= IDLE_TIMEOUT_MS) {
                it.remove();
                entry.socket.close();
            }
        }
    }

    @Override
    public void close() {
        for (NatEntry entry : nat.values()) {
            entry.socket.close();
        }
        nat.clear();
    }
}
