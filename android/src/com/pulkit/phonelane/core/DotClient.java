package com.pulkit.phonelane.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Reusable RFC 7858 DNS-over-TLS client with a bounded concurrent connection pool. */
public final class DotClient implements AutoCloseable {
    public static final int DEFAULT_PORT = 853;
    public static final int CONNECT_TIMEOUT_MS = 3_000;
    public static final int IO_TIMEOUT_MS = 4_000;
    public static final long IDLE_TIMEOUT_MS = 30_000L;
    public static final int MAX_IDLE_PER_KEY = 4;

    /** Network and TLS socket provider for DoT connections. */
    public interface Transport {
        InetAddress[] resolve(RoutePath path, String host) throws IOException;

        Socket createSocket(RoutePath path) throws IOException;

        default SSLSocketFactory sslSocketFactory() {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }

        default int dotPort() {
            return DEFAULT_PORT;
        }

        default boolean verifyHostname() {
            return true;
        }
    }

    /** DoT query response and byte count (request + response with framing). */
    public static final class Result {
        public final byte[] response;
        public final long bytes;

        public Result(byte[] response, long bytes) {
            this.response = response;
            this.bytes = bytes;
        }
    }

    private static final class PooledConn {
        final RoutePath path;
        final SSLSocket socket;
        final DataInputStream in;
        final DataOutputStream out;
        long lastUsedMs;

        PooledConn(RoutePath path, SSLSocket socket, long nowMs) throws IOException {
            this.path = path;
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = new DataOutputStream(socket.getOutputStream());
            this.lastUsedMs = nowMs;
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private final Transport transport;
    private final LongSupplier clockMs;
    private final Object poolLock = new Object();
    private final Map<String, Deque<PooledConn>> pool = new HashMap<>();
    private final Set<PooledConn> cellularConns = new HashSet<>();
    private volatile boolean closed;

    public DotClient(Transport transport) {
        this(transport, System::currentTimeMillis);
    }

    public DotClient(Transport transport, LongSupplier clockMs) {
        this.transport = transport;
        this.clockMs = clockMs;
    }

    public Result query(RoutePath path, String networkKey, String providerHost, byte[] dnsQuery)
            throws IOException {
        if (closed) {
            throw new IOException("DotClient is closed");
        }
        if (providerHost == null || providerHost.trim().isEmpty()) {
            throw new IOException("Empty DoT provider");
        }
        if (dnsQuery == null || dnsQuery.length < 1 || dnsQuery.length > 65535) {
            throw new IOException("Invalid DNS query length");
        }
        String host = providerHost.trim();
        String poolKey = networkKey + "|" + host + "|" + path.name();
        while (true) {
            PooledConn existing = borrowIdleConn(poolKey);
            if (existing == null) {
                break;
            }
            if (existing.socket.isClosed()) {
                closeAndUntrack(existing);
                continue;
            }
            try {
                Result res = sendOnConn(existing, dnsQuery);
                returnConn(poolKey, existing);
                return res;
            } catch (IOException e) {
                closeAndUntrack(existing);
            }
        }
        PooledConn fresh = openConnection(path, host);
        try {
            Result res = sendOnConn(fresh, dnsQuery);
            returnConn(poolKey, fresh);
            return res;
        } catch (IOException e) {
            closeAndUntrack(fresh);
            throw e;
        }
    }

    private PooledConn borrowIdleConn(String poolKey) {
        synchronized (poolLock) {
            if (closed) {
                return null;
            }
            Deque<PooledConn> deque = pool.get(poolKey);
            if (deque == null) {
                return null;
            }
            PooledConn conn = deque.pollFirst();
            if (deque.isEmpty()) {
                pool.remove(poolKey);
            }
            return conn;
        }
    }

    private void returnConn(String poolKey, PooledConn conn) {
        if (conn.socket.isClosed()) {
            closeAndUntrack(conn);
            return;
        }
        PooledConn evicted = null;
        synchronized (poolLock) {
            if (closed) {
                evicted = conn;
            } else {
                Deque<PooledConn> deque = pool.computeIfAbsent(poolKey, k -> new ArrayDeque<>());
                if (deque.size() >= MAX_IDLE_PER_KEY) {
                    evicted = deque.pollLast();
                }
                deque.addFirst(conn);
            }
        }
        if (evicted != null) {
            closeAndUntrack(evicted);
        }
    }

    private PooledConn openConnection(RoutePath path, String host) throws IOException {
        InetAddress[] addrs = transport.resolve(path, host);
        if (addrs == null || addrs.length == 0) {
            throw new IOException("Could not resolve DoT host: " + host);
        }
        Socket raw = transport.createSocket(path);
        boolean handedOff = false;
        try {
            raw.connect(new InetSocketAddress(addrs[0], transport.dotPort()), CONNECT_TIMEOUT_MS);
            raw.setSoTimeout(CONNECT_TIMEOUT_MS);
            SSLSocket ssl = (SSLSocket) transport.sslSocketFactory()
                    .createSocket(raw, host, transport.dotPort(), true);
            if (transport.verifyHostname()) {
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
            }
            ssl.startHandshake();
            ssl.setSoTimeout(IO_TIMEOUT_MS);
            PooledConn conn = new PooledConn(path, ssl, clockMs.getAsLong());
            synchronized (poolLock) {
                if (closed) {
                    throw new IOException("DotClient is closed");
                }
                if (path == RoutePath.CELLULAR) {
                    cellularConns.add(conn);
                }
            }
            handedOff = true;
            return conn;
        } finally {
            if (!handedOff) {
                try {
                    raw.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private Result sendOnConn(PooledConn conn, byte[] query) throws IOException {
        conn.out.writeShort(query.length);
        conn.out.write(query);
        conn.out.flush();
        int respLen = conn.in.readUnsignedShort();
        if (respLen < 12 || respLen > 65535) {
            throw new IOException("Invalid DoT response length: " + respLen);
        }
        byte[] resp = new byte[respLen];
        conn.in.readFully(resp);
        conn.lastUsedMs = clockMs.getAsLong();
        return new Result(resp, 4L + query.length + respLen);
    }

    public void closeIdleConnections() {
        long now = clockMs.getAsLong();
        List<PooledConn> toClose = new ArrayList<>();
        synchronized (poolLock) {
            Iterator<Map.Entry<String, Deque<PooledConn>>> mapIt = pool.entrySet().iterator();
            while (mapIt.hasNext()) {
                Deque<PooledConn> deque = mapIt.next().getValue();
                Iterator<PooledConn> qIt = deque.iterator();
                while (qIt.hasNext()) {
                    PooledConn conn = qIt.next();
                    if (conn.socket.isClosed() || now - conn.lastUsedMs >= IDLE_TIMEOUT_MS) {
                        qIt.remove();
                        cellularConns.remove(conn);
                        toClose.add(conn);
                    }
                }
                if (deque.isEmpty()) {
                    mapIt.remove();
                }
            }
        }
        for (PooledConn conn : toClose) {
            conn.closeQuietly();
        }
    }

    public void closeCellularConnections() {
        List<PooledConn> toClose = new ArrayList<>();
        synchronized (poolLock) {
            Iterator<Map.Entry<String, Deque<PooledConn>>> mapIt = pool.entrySet().iterator();
            while (mapIt.hasNext()) {
                Deque<PooledConn> deque = mapIt.next().getValue();
                Iterator<PooledConn> qIt = deque.iterator();
                while (qIt.hasNext()) {
                    if (qIt.next().path == RoutePath.CELLULAR) {
                        qIt.remove();
                    }
                }
                if (deque.isEmpty()) {
                    mapIt.remove();
                }
            }
            toClose.addAll(cellularConns);
            cellularConns.clear();
        }
        for (PooledConn conn : toClose) {
            conn.closeQuietly();
        }
    }

    private void closeAndUntrack(PooledConn conn) {
        if (conn.path == RoutePath.CELLULAR) {
            synchronized (poolLock) {
                cellularConns.remove(conn);
            }
        }
        conn.closeQuietly();
    }

    @Override
    public void close() {
        List<PooledConn> toClose = new ArrayList<>();
        synchronized (poolLock) {
            closed = true;
            for (Deque<PooledConn> deque : pool.values()) {
                toClose.addAll(deque);
            }
            pool.clear();
            toClose.addAll(cellularConns);
            cellularConns.clear();
        }
        for (PooledConn conn : toClose) {
            conn.closeQuietly();
        }
    }
}
