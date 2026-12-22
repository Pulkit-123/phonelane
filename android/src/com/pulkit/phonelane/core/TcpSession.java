package com.pulkit.phonelane.core;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.Deque;

/** Per-flow userspace TCP state, sequence tracking, and unacked segment buffer. */
final class TcpSession {
    static final class UnackedSegment {
        final long seq;
        final long endSeq;
        final int flags;
        final byte[] payload;
        long sentAtMs;
        int retries;

        UnackedSegment(long seq, int flags, byte[] payload, long sentAtMs) {
            this.seq = seq;
            int len = payload == null ? 0 : payload.length;
            int synFin = ((flags & IpPacket.TCP_SYN) != 0 ? 1 : 0)
                    + ((flags & IpPacket.TCP_FIN) != 0 ? 1 : 0);
            this.endSeq = seq + len + synFin;
            this.flags = flags;
            this.payload = payload;
            this.sentAtMs = sentAtMs;
        }
    }

    final IpPacket.FlowKey flow;
    final IpPacket.FlowKey reverseFlow;
    final String packageName;
    final boolean mobileFallback;
    final Object lock = new Object();
    final Deque<UnackedSegment> unacked = new ArrayDeque<>();

    volatile Socket socket;
    volatile RoutePath activePath = RoutePath.NORMAL;
    volatile boolean closed;
    long clientNextSeq;
    long serverSeq;
    long serverAcked;
    int clientWindow;
    boolean finSent;
    boolean clientFinSeen;
    /** Non-null only while a fallback flow on Wi-Fi has had no server byte. Guarded by lock. */
    EarlyGuard guard;

    TcpSession(
            IpPacket.FlowKey flow,
            long clientSynSeq,
            int clientWindow,
            String packageName,
            boolean mobileFallback) {
        this.flow = flow;
        this.reverseFlow = flow.reversed();
        this.clientNextSeq = (clientSynSeq + 1L) & 0xFFFFFFFFL;
        this.serverSeq = 1000L;
        this.serverAcked = 1000L;
        this.clientWindow = Math.max(1460, clientWindow);
        this.packageName = packageName;
        this.mobileFallback = mobileFallback;
    }

    int unackedBytes() {
        int total = 0;
        for (UnackedSegment seg : unacked) {
            if (seg.payload != null) {
                total += seg.payload.length;
            }
        }
        return total;
    }

    void ackUpTo(long ackNum) {
        long clean = ackNum & 0xFFFFFFFFL;
        if (seqLessThan(serverAcked, clean) && seqLessOrEqual(clean, serverSeq)) {
            serverAcked = clean;
        }
        while (!unacked.isEmpty()) {
            UnackedSegment head = unacked.peekFirst();
            if (!seqLessOrEqual(head.endSeq, serverAcked)) {
                break;
            }
            unacked.pollFirst();
        }
        lock.notifyAll();
    }

    void shutdownOutput() {
        Socket s = socket;
        if (s != null && !s.isClosed()) {
            try {
                s.shutdownOutput();
            } catch (IOException ignored) {
            }
        }
    }

    void closeQuietly() {
        Socket s;
        synchronized (lock) {
            closed = true;
            s = socket;
            lock.notifyAll();
        }
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    static boolean seqLessThan(long a, long b) {
        return ((int) (a - b)) < 0;
    }

    static boolean seqLessOrEqual(long a, long b) {
        return ((int) (a - b)) <= 0;
    }
}
