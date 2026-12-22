package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;

/**
 * Catches Wi-Fi blocks that appear after the connection opens, for fallback apps only: a
 * certificate check before the ClientHello goes out, one replay on mobile data if the Wi-Fi
 * connection dies before answering, and a second look at plain-HTTP 403/451 pages.
 */
final class EarlyRetry {
    private static final int HTTPS_PORT = 443;
    private static final int HTTP_PORT = 80;
    private static final int POLL_MS = 100;
    private static final int CHUNK_BYTES = 1400;
    private static final byte[] NOTHING = new byte[0];

    private final TcpForwarder.NetworkOps ops;
    private final FailureMemory failureMemory;
    private final DnsCache dnsCache;
    private final ExecutorService executor;
    private final LongSupplier clockMs;
    private final SiteProbe probe;

    EarlyRetry(
            TcpForwarder.NetworkOps ops,
            FailureMemory failureMemory,
            DnsCache dnsCache,
            ExecutorService executor,
            LongSupplier clockMs) {
        this.ops = ops;
        this.failureMemory = failureMemory;
        this.dnsCache = dnsCache;
        this.executor = executor;
        this.clockMs = clockMs;
        this.probe = new SiteProbe(ops, clockMs);
    }

    /** Starts watching a new connection when it is a fallback app's, on Wi-Fi, with mobile data there. */
    void watch(TcpSession session) {
        if (session.mobileFallback && session.activePath == RoutePath.NORMAL
                && ops.isWifiAvailable() && ops.isCellularAvailable()) {
            synchronized (session.lock) {
                session.guard = new EarlyGuard(ops.currentWifiKey());
            }
        }
    }

    /** Tun reader thread, session lock held: never probes or connects here. */
    void onClientData(TcpSession session, byte[] data) {
        EarlyGuard guard = session.guard;
        guard.add(data);
        if (guard.size() > EarlyGuard.HOLD_CAP_BYTES) {
            session.guard = null;
            guard.flush(session, ops, clockMs.getAsLong());
        } else if (!guard.paused) {
            forward(session, guard);
        }
    }

    /** Tun reader thread, session lock held: the app will send nothing more. */
    void onClientFin(TcpSession session) {
        if (!session.guard.paused) {
            session.guard.flush(session, ops, clockMs.getAsLong());
        }
    }

    private void forward(TcpSession session, EarlyGuard guard) {
        if (!guard.checked && session.flow.dstPort == HTTPS_PORT) {
            ClientHello hello = ClientHello.parse(guard.bytes());
            if (hello.status == ClientHello.Status.NEED_MORE) {
                return;
            }
            guard.checked = true;
            guard.sni = hello.sni;
            if (hello.sni != null && !probe.isCleared(guard.wifiKey, hello.sni)) {
                guard.paused = true;
                try {
                    executor.execute(() -> checkSite(session, guard, hello.sni));
                    return;
                } catch (RejectedExecutionException rejected) {
                    guard.paused = false;
                }
            }
        }
        guard.flush(session, ops, clockMs.getAsLong());
    }

    private void checkSite(TcpSession session, EarlyGuard guard, String host) {
        Socket cellular = null;
        try {
            if (isBlocked(session, guard, host)) {
                remember(session, guard);
                cellular = connectCellular(session);
            }
        } catch (IOException noMobile) {
            // Stay on Wi-Fi; the replay on failure still applies.
        }
        synchronized (session.lock) {
            guard.paused = false;
            session.lock.notifyAll();
            if (session.closed || session.guard != guard) {
                closeQuietly(cellular);
                return;
            }
            if (cellular != null) {
                moveTo(session, guard, cellular, 0);
                session.guard = null;
            }
            guard.flush(session, ops, clockMs.getAsLong());
        }
    }

    private boolean isBlocked(TcpSession session, EarlyGuard guard, String host) throws IOException {
        if (failureMemory.isFailed(guard.wifiKey, "host:" + host)) {
            return true;
        }
        InetAddress ip = IpPacket.intToAddress(session.flow.dstIp);
        return probe.judge(guard.wifiKey, ip, session.flow.dstPort, host, () -> ops.recordBlock(host))
                == SiteProbe.Verdict.BLOCKED;
    }

    /**
     * Runs on the session's reader thread until the server answers or the flow is no longer watched.
     * Returns bytes still to be delivered to the app; afterwards session.socket is the one to pump.
     */
    byte[] awaitResponse(TcpSession session) throws IOException {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        byte[] buf = new byte[CHUNK_BYTES];
        while (!session.closed) {
            Socket sock;
            synchronized (session.lock) {
                sock = session.socket;
                if (session.guard == null) {
                    sock.setSoTimeout(0);
                    return response.toByteArray();
                }
            }
            try {
                sock.setSoTimeout(POLL_MS);
                InputStream in = sock.getInputStream();
                int n = in.read(buf);
                if (n > 0) {
                    response.write(buf, 0, n);
                    byte[] ready = onResponse(session, sock, response.toByteArray());
                    if (ready != null) {
                        clearSocketTimeout(session);
                        return ready;
                    }
                } else if (response.size() > 0 || !retryOnMobile(session, sock)) {
                    return stopWatching(session, response);
                }
            } catch (SocketTimeoutException quiet) {
                if (response.size() == 0) {
                    checkSilence(session, sock);
                }
            } catch (IOException dead) {
                if (response.size() > 0) {
                    return stopWatching(session, response);
                }
                if (!retryOnMobile(session, sock)) {
                    stopWatching(session, response);
                    throw dead;
                }
            }
        }
        return NOTHING;
    }

    private static void clearSocketTimeout(TcpSession session) throws IOException {
        synchronized (session.lock) {
            if (!session.closed && session.socket != null) {
                session.socket.setSoTimeout(0);
            }
        }
    }

    private byte[] stopWatching(TcpSession session, ByteArrayOutputStream response) throws IOException {
        synchronized (session.lock) {
            session.guard = null;
            if (!session.closed && session.socket != null) {
                session.socket.setSoTimeout(0);
            }
        }
        return response.toByteArray();
    }

    private void checkSilence(TcpSession session, Socket sock) {
        synchronized (session.lock) {
            EarlyGuard guard = session.guard;
            if (guard == null || guard.paused || guard.helloSentAtMs == 0
                    || clockMs.getAsLong() - guard.helloSentAtMs < ops.silenceTimeoutMs()) {
                return;
            }
            // One look only: if the replay is not possible, keep waiting on Wi-Fi.
            guard.helloSentAtMs = 0;
        }
        retryOnMobile(session, sock);
    }

    /** Replays the held bytes on mobile data. True when the session now has another socket. */
    private boolean retryOnMobile(TcpSession session, Socket dead) {
        EarlyGuard guard;
        synchronized (session.lock) {
            guard = awaitCheck(session, dead);
            if (session.socket != dead) {
                return true;
            }
            if (guard == null || guard.retried || !ReplayGuard.isReplayable(guard.bytes())
                    || !ops.isCellularAvailable()) {
                return false;
            }
            guard.paused = true;
        }
        Socket cellular = null;
        try {
            cellular = connectCellular(session);
        } catch (IOException noMobile) {
            // Falls through to the failure path below.
        }
        synchronized (session.lock) {
            guard.paused = false;
            session.lock.notifyAll();
            // Checked again: the app may have sent more while we were connecting.
            if (cellular == null || session.closed || session.guard != guard
                    || !ReplayGuard.isReplayable(guard.bytes())) {
                closeQuietly(cellular);
                return false;
            }
            guard.retried = true;
            moveTo(session, guard, cellular, 0);
            guard.flush(session, ops, clockMs.getAsLong());
            return true;
        }
    }

    /** Lets a running certificate check finish first; it may move the session itself. */
    private EarlyGuard awaitCheck(TcpSession session, Socket dead) {
        while (session.guard != null && session.guard.paused && !session.closed
                && session.socket == dead) {
            try {
                session.lock.wait(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return session.closed ? null : session.guard;
    }

    /** Null means keep reading; otherwise the bytes to hand to the app. */
    private byte[] onResponse(TcpSession session, Socket sock, byte[] response) {
        EarlyGuard guard;
        byte[] request;
        synchronized (session.lock) {
            guard = session.guard;
            if (guard == null || session.socket != sock) {
                return response;
            }
            request = guard.bytes();
        }
        boolean blockPagePossible = session.flow.dstPort == HTTP_PORT && !guard.retried
                && ReplayGuard.isHttpGetOrHead(request);
        if (blockPagePossible && ReplayGuard.isPartialStatusLine(response)) {
            return null;
        }
        int status = blockPagePossible ? ReplayGuard.httpStatus(response) : -1;
        if (status == 403 || status == 451) {
            return compareOnMobile(session, guard, response, status);
        }
        synchronized (session.lock) {
            session.guard = null;
        }
        if (guard.retried) {
            remember(session, guard);
            ops.recordBlock(label(session, guard));
        }
        return response;
    }

    /** Asks for the same page over mobile data; keeps it only if the status class differs. */
    private byte[] compareOnMobile(TcpSession session, EarlyGuard guard, byte[] wifiPage, int status) {
        byte[] request;
        synchronized (session.lock) {
            request = guard.bytes();
            guard.paused = true;
        }
        Socket cellular = null;
        byte[] answer = NOTHING;
        try {
            cellular = connectCellular(session);
            cellular.getOutputStream().write(request);
            ops.recordBytes(session.packageName, RoutePath.CELLULAR, request.length);
            answer = readStatusLine(cellular);
            ops.recordBytes(session.packageName, RoutePath.CELLULAR, answer.length);
        } catch (IOException noAnswer) {
            // The Wi-Fi page stands.
        }
        int mobileStatus = ReplayGuard.httpStatus(answer);
        boolean better = mobileStatus > 0 && mobileStatus / 100 != status / 100;
        synchronized (session.lock) {
            better = better && !session.closed && session.guard == guard;
            guard.paused = false;
            session.lock.notifyAll();
            if (better) {
                moveTo(session, guard, cellular, request.length);
            } else {
                closeQuietly(cellular);
            }
            if (session.guard == guard) {
                session.guard = null;
                guard.flush(session, ops, clockMs.getAsLong());
            }
        }
        if (better) {
            remember(session, guard);
            ops.recordBlock(label(session, guard));
        }
        return better ? answer : wifiPage;
    }

    private byte[] readStatusLine(Socket sock) throws IOException {
        sock.setSoTimeout(TcpForwarder.CELL_CONNECT_TIMEOUT_MS);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[CHUNK_BYTES];
        do {
            int n = sock.getInputStream().read(buf);
            if (n < 0) {
                break;
            }
            out.write(buf, 0, n);
        } while (ReplayGuard.isPartialStatusLine(out.toByteArray()));
        return Arrays.copyOf(out.toByteArray(), out.size());
    }

    private Socket connectCellular(TcpSession session) throws IOException {
        return TcpForwarder.connect(ops, RoutePath.CELLULAR, IpPacket.intToAddress(session.flow.dstIp),
                session.flow.dstPort, TcpForwarder.CELL_CONNECT_TIMEOUT_MS);
    }

    /** Session lock held. {@code alreadySent} is how much of the held bytes the new socket has had. */
    private static void moveTo(TcpSession session, EarlyGuard guard, Socket cellular, int alreadySent) {
        Socket old = session.socket;
        session.socket = cellular;
        session.activePath = RoutePath.CELLULAR;
        guard.sent = alreadySent;
        closeQuietly(old);
    }

    private void remember(TcpSession session, EarlyGuard guard) {
        failureMemory.markFailed(guard.wifiKey, "ip:" + IpPacket.intToIpv4(session.flow.dstIp));
        String host = guard.sni != null ? guard.sni : dnsCache.lookupHost(session.flow.dstIp);
        if (host != null) {
            failureMemory.markFailed(guard.wifiKey, "host:" + host);
        }
    }

    private String label(TcpSession session, EarlyGuard guard) {
        if (guard.sni != null) {
            return guard.sni;
        }
        String host = dnsCache.lookupHost(session.flow.dstIp);
        return host != null ? host : IpPacket.intToIpv4(session.flow.dstIp);
    }

    private static void closeQuietly(Socket sock) {
        if (sock == null) {
            return;
        }
        try {
            sock.close();
        } catch (IOException ignored) {
            // Nothing to do with a socket we are dropping.
        }
    }
}
