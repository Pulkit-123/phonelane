package com.pulkit.phonelane.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLSocketFactory;

/** Pure Java userspace TCP forwarder with Wi-Fi-first then mobile-data fallback. */
public final class TcpForwarder implements AutoCloseable {
    public static final int WIFI_CONNECT_TIMEOUT_MS = 4_000;
    public static final int CELL_CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_CHUNK_BYTES = 1400;
    private static final int MAX_WINDOW_BYTES = 32768;
    private static final long RETRANSMIT_MS = 500L;
    private static final int MAX_RETRIES = 6;

    /** Sink for writing synthesized IPv4/TCP packets back into the TUN. */
    public interface PacketSink {
        void sendPacket(byte[] ipv4Packet);
    }

    /** Policy for a TCP flow resolved from connection owner UID. */
    public static final class AppPolicy {
        public final String packageName;
        public final boolean mobileFallback;

        public AppPolicy(String packageName, boolean mobileFallback) {
            this.packageName = packageName;
            this.mobileFallback = mobileFallback;
        }
    }

    /** Network socket factory and per-app policy lookup. */
    public interface NetworkOps {
        boolean isWifiAvailable();

        boolean isCellularAvailable();

        String currentWifiKey();

        Socket createSocket(RoutePath path) throws IOException;

        AppPolicy policyForFlow(IpPacket.FlowKey flow);

        void recordBytes(String packageName, RoutePath path, long bytes);

        /** Trust store used by the site probe; the default is the system's. */
        default SSLSocketFactory probeFactory() {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }

        default int probeTimeoutMs() {
            return WIFI_CONNECT_TIMEOUT_MS;
        }

        /** How long a TLS server may stay silent on Wi-Fi before the replay on mobile data. */
        default int silenceTimeoutMs() {
            return 6_000;
        }

        /** A block that was found after the connection opened. */
        default void recordBlock(String host) {}
    }

    private static final class ConnectResult {
        final Socket socket;
        final RoutePath path;

        ConnectResult(Socket socket, RoutePath path) {
            this.socket = socket;
            this.path = path;
        }
    }

    private final PacketSink sink;
    private final NetworkOps ops;
    private final FailureMemory failureMemory;
    private final DnsCache dnsCache;
    private final ExecutorService executor;
    private final LongSupplier clockMs;
    private final EarlyRetry early;
    private final Map<IpPacket.FlowKey, TcpSession> sessions = new ConcurrentHashMap<>();

    public TcpForwarder(
            PacketSink sink,
            NetworkOps ops,
            FailureMemory failureMemory,
            DnsCache dnsCache,
            ExecutorService executor) {
        this(sink, ops, failureMemory, dnsCache, executor, System::currentTimeMillis);
    }

    public TcpForwarder(
            PacketSink sink,
            NetworkOps ops,
            FailureMemory failureMemory,
            DnsCache dnsCache,
            ExecutorService executor,
            LongSupplier clockMs) {
        this.sink = sink;
        this.ops = ops;
        this.failureMemory = failureMemory;
        this.dnsCache = dnsCache;
        this.executor = executor;
        this.clockMs = clockMs;
        this.early = new EarlyRetry(ops, failureMemory, dnsCache, executor, clockMs);
    }

    public void handlePacket(IpPacket.Parsed pkt, byte[] raw) {
        boolean isSyn = (pkt.tcpFlags & IpPacket.TCP_SYN) != 0
                && (pkt.tcpFlags & (IpPacket.TCP_ACK | IpPacket.TCP_RST)) == 0;
        if (isSyn) {
            handleSyn(pkt);
            return;
        }
        TcpSession session = sessions.get(pkt.flow);
        if (session == null) {
            if ((pkt.tcpFlags & IpPacket.TCP_RST) == 0) {
                sink.sendPacket(IpPacket.buildTcp(
                        pkt.flow.reversed(), pkt.tcpAck, 0L, IpPacket.TCP_RST, 0, null));
            }
            return;
        }
        if ((pkt.tcpFlags & IpPacket.TCP_RST) != 0) {
            closeSession(session);
            return;
        }
        processEstablishedPacket(session, pkt, raw);
    }

    private void handleSyn(IpPacket.Parsed pkt) {
        TcpSession existing = sessions.get(pkt.flow);
        if (existing != null && !existing.closed) {
            return;
        }
        AppPolicy policy = ops.policyForFlow(pkt.flow);
        TcpSession session = new TcpSession(
                pkt.flow, pkt.tcpSeq, pkt.tcpWindow, policy.packageName, policy.mobileFallback);
        sessions.put(pkt.flow, session);
        try {
            executor.execute(() -> connectAndPump(session));
        } catch (RejectedExecutionException rejected) {
            closeSession(session);
        }
    }

    private void connectAndPump(TcpSession session) {
        ConnectResult conn = openOutbound(session);
        if (conn == null) {
            if (!session.closed) {
                sendRst(session);
            }
            closeSession(session);
            return;
        }
        synchronized (session.lock) {
            if (session.closed) {
                closeQuietly(conn.socket);
                closeSession(session);
                return;
            }
            session.socket = conn.socket;
            session.activePath = conn.path;
        }
        early.watch(session);
        sendTracked(session, IpPacket.TCP_SYN | IpPacket.TCP_ACK, null);
        pumpFromSocket(session);
    }

    private ConnectResult openOutbound(TcpSession session) {
        try {
            InetAddress dst = IpPacket.intToAddress(session.flow.dstIp);
            int port = session.flow.dstPort;
            if (!session.mobileFallback) {
                return new ConnectResult(
                        connect(ops, RoutePath.NORMAL, dst, port, CELL_CONNECT_TIMEOUT_MS),
                        RoutePath.NORMAL);
            }
            return openWithFallback(session, dst, port);
        } catch (IOException e) {
            return null;
        }
    }

    private ConnectResult openWithFallback(TcpSession session, InetAddress dst, int port)
            throws IOException {
        String wifiKey = ops.currentWifiKey();
        String ipStr = IpPacket.intToIpv4(session.flow.dstIp);
        String host = dnsCache.lookupHost(session.flow.dstIp);
        boolean blocked = failureMemory.isFailed(wifiKey, "ip:" + ipStr)
                || (host != null && failureMemory.isFailed(wifiKey, "host:" + host));
        if (ops.isWifiAvailable() && !blocked) {
            try {
                Socket wifiSock = connect(ops, RoutePath.NORMAL, dst, port, WIFI_CONNECT_TIMEOUT_MS);
                return new ConnectResult(wifiSock, RoutePath.NORMAL);
            } catch (IOException e) {
                failureMemory.markFailed(wifiKey, "ip:" + ipStr);
                if (host != null) {
                    failureMemory.markFailed(wifiKey, "host:" + host);
                }
            }
        }
        if (!ops.isCellularAvailable()) {
            throw new IOException("Cellular unavailable");
        }
        return new ConnectResult(
                connect(ops, RoutePath.CELLULAR, dst, port, CELL_CONNECT_TIMEOUT_MS),
                RoutePath.CELLULAR);
    }

    static Socket connect(NetworkOps ops, RoutePath path, InetAddress dst, int port, int timeoutMs)
            throws IOException {
        Socket sock = ops.createSocket(path);
        try {
            sock.connect(new InetSocketAddress(dst, port), timeoutMs);
            sock.setTcpNoDelay(true);
            return sock;
        } catch (IOException e) {
            closeQuietly(sock);
            throw e;
        }
    }

    private void pumpFromSocket(TcpSession session) {
        byte[] buf = new byte[READ_CHUNK_BYTES];
        try {
            // Delivers nothing for flows that are not watched; a watched one may change socket here.
            byte[] first = early.awaitResponse(session);
            RoutePath path = session.activePath;
            for (int at = 0; at < first.length; at += READ_CHUNK_BYTES) {
                int end = Math.min(first.length, at + READ_CHUNK_BYTES);
                deliver(session, path, java.util.Arrays.copyOfRange(first, at, end));
            }
            InputStream in = session.socket.getInputStream();
            while (!session.closed) {
                int n = in.read(buf);
                if (n < 0) {
                    sendFinOnce(session);
                    break;
                }
                if (n > 0) {
                    deliver(session, path, java.util.Arrays.copyOf(buf, n));
                }
            }
        } catch (IOException e) {
            if (!session.closed) {
                sendRst(session);
            }
            closeSession(session);
        }
    }

    private void deliver(TcpSession session, RoutePath path, byte[] chunk) {
        ops.recordBytes(session.packageName, path, chunk.length);
        waitForWindow(session);
        if (!session.closed) {
            sendTracked(session, IpPacket.TCP_PSH | IpPacket.TCP_ACK, chunk);
        }
    }

    private void sendFinOnce(TcpSession session) {
        synchronized (session.lock) {
            if (!session.finSent && !session.closed) {
                session.finSent = true;
                sendTrackedLocked(session, IpPacket.TCP_FIN | IpPacket.TCP_ACK, null);
            }
        }
    }

    private void waitForWindow(TcpSession session) {
        synchronized (session.lock) {
            while (!session.closed) {
                int limit = Math.min(MAX_WINDOW_BYTES, Math.max(1460, session.clientWindow));
                if (session.unackedBytes() < limit) {
                    return;
                }
                try {
                    session.lock.wait(200L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void processEstablishedPacket(TcpSession session, IpPacket.Parsed pkt, byte[] raw) {
        synchronized (session.lock) {
            if (session.closed) {
                return;
            }
            if ((pkt.tcpFlags & IpPacket.TCP_ACK) != 0) {
                session.clientWindow = pkt.tcpWindow;
                session.ackUpTo(pkt.tcpAck);
            }
            if (pkt.payloadLen > 0) {
                handleClientDataLocked(session, pkt, raw);
            }
            if ((pkt.tcpFlags & IpPacket.TCP_FIN) != 0) {
                handleClientFinLocked(session, pkt);
            }
            // The final ACK can arrive without a FIN, so check after every ACK too.
            if (session.finSent && session.clientFinSeen && session.unacked.isEmpty()) {
                closeSession(session);
            }
        }
    }

    private void handleClientDataLocked(TcpSession session, IpPacket.Parsed pkt, byte[] raw) {
        if (pkt.tcpSeq != session.clientNextSeq) {
            sendAckLocked(session);
            return;
        }
        Socket sock = session.socket;
        if (sock == null) {
            return;
        }
        byte[] data = pkt.copyPayload(raw);
        if (session.guard != null) {
            early.onClientData(session, data);
            session.clientNextSeq = (session.clientNextSeq + data.length) & 0xFFFFFFFFL;
            sendAckLocked(session);
            return;
        }
        try {
            OutputStream out = sock.getOutputStream();
            out.write(data);
            out.flush();
            session.clientNextSeq = (session.clientNextSeq + data.length) & 0xFFFFFFFFL;
            ops.recordBytes(session.packageName, session.activePath, data.length);
            sendAckLocked(session);
        } catch (IOException e) {
            sendRst(session);
            closeSession(session);
        }
    }

    private void handleClientFinLocked(TcpSession session, IpPacket.Parsed pkt) {
        if (pkt.tcpSeq == session.clientNextSeq && !session.clientFinSeen) {
            session.clientFinSeen = true;
            session.clientNextSeq = (session.clientNextSeq + 1L) & 0xFFFFFFFFL;
            if (session.guard != null) {
                early.onClientFin(session);
            } else {
                session.shutdownOutput();
            }
        }
        sendAckLocked(session);
    }

    private void sendTracked(TcpSession session, int flags, byte[] payload) {
        synchronized (session.lock) {
            sendTrackedLocked(session, flags, payload);
        }
    }

    private void sendTrackedLocked(TcpSession session, int flags, byte[] payload) {
        long seq = session.serverSeq;
        TcpSession.UnackedSegment seg =
                new TcpSession.UnackedSegment(seq, flags, payload, clockMs.getAsLong());
        session.unacked.addLast(seg);
        session.serverSeq = seg.endSeq & 0xFFFFFFFFL;
        sink.sendPacket(IpPacket.buildTcp(
                session.reverseFlow, seq, session.clientNextSeq, flags, 65535, payload));
    }

    private void sendAckLocked(TcpSession session) {
        sink.sendPacket(IpPacket.buildTcp(
                session.reverseFlow, session.serverSeq, session.clientNextSeq,
                IpPacket.TCP_ACK, 65535, null));
    }

    private void sendRst(TcpSession session) {
        sink.sendPacket(IpPacket.buildTcp(
                session.reverseFlow, session.serverSeq, session.clientNextSeq,
                IpPacket.TCP_RST | IpPacket.TCP_ACK, 0, null));
    }

    private void closeSession(TcpSession session) {
        sessions.remove(session.flow, session);
        session.closeQuietly();
    }

    public void retransmitAndCleanup() {
        long now = clockMs.getAsLong();
        List<TcpSession> toClose = new ArrayList<>();
        for (TcpSession session : sessions.values()) {
            if (session.closed) {
                toClose.add(session);
                continue;
            }
            retransmitSession(session, now, toClose);
        }
        for (TcpSession session : toClose) {
            closeSession(session);
        }
    }

    private void retransmitSession(TcpSession session, long now, List<TcpSession> toClose) {
        synchronized (session.lock) {
            for (TcpSession.UnackedSegment seg : session.unacked) {
                if (now - seg.sentAtMs < RETRANSMIT_MS) {
                    break;
                }
                if (seg.retries >= MAX_RETRIES) {
                    sendRst(session);
                    toClose.add(session);
                    return;
                }
                seg.retries++;
                seg.sentAtMs = now;
                sink.sendPacket(IpPacket.buildTcp(
                        session.reverseFlow, seg.seq, session.clientNextSeq,
                        seg.flags, 65535, seg.payload));
            }
        }
    }

    private static void closeQuietly(Socket sock) {
        try {
            sock.close();
        } catch (IOException ignored) {
        }
    }

    public void closeCellularSessions() {
        for (TcpSession session : sessions.values()) {
            if (session.activePath == RoutePath.CELLULAR) {
                sendRst(session);
                closeSession(session);
            }
        }
    }

    @Override
    public void close() {
        for (TcpSession session : sessions.values()) {
            session.closeQuietly();
        }
        sessions.clear();
    }
}
