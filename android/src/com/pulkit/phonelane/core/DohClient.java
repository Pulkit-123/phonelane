package com.pulkit.phonelane.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/** Reusable RFC 8484 DNS-over-HTTPS (POST) client with bounded pool and strict TLS verification. */
public final class DohClient implements AutoCloseable {
    public static final int CONNECT_TIMEOUT_MS = 3_000;
    public static final int IO_TIMEOUT_MS = 4_000;
    public static final long IDLE_TIMEOUT_MS = 30_000L;
    public static final int MAX_IDLE_PER_KEY = 4;
    public static final int MAX_RESPONSE_BYTES = 65_535;
    private static final int MAX_HEADER_BYTES = 16_384;
    private static final int MIN_DNS_BYTES = 12;

    private static final class PooledConn {
        final RoutePath path;
        final SSLSocket socket;
        final InputStream in;
        final OutputStream out;
        long lastUsedMs;

        PooledConn(RoutePath path, SSLSocket socket, long nowMs) throws IOException {
            this.path = path;
            this.socket = socket;
            this.in = new BufferedInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
            this.lastUsedMs = nowMs;
        }

        void closeQuietly() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class HttpReply {
        final byte[] body;
        final long wireBytes;
        final boolean closeAfter;

        HttpReply(byte[] body, long wireBytes, boolean closeAfter) {
            this.body = body;
            this.wireBytes = wireBytes;
            this.closeAfter = closeAfter;
        }
    }

    private final DotClient.Transport transport;
    private final LongSupplier clockMs;
    private final int connectTimeoutMs;
    private final int ioTimeoutMs;
    private final Object poolLock = new Object();
    private final Map<String, Deque<PooledConn>> pool = new HashMap<>();
    private final Set<PooledConn> cellularConns = new HashSet<>();
    private volatile boolean closed;

    public DohClient(DotClient.Transport transport) {
        this(transport, System::currentTimeMillis, CONNECT_TIMEOUT_MS, IO_TIMEOUT_MS);
    }

    public DohClient(DotClient.Transport transport, LongSupplier clockMs) {
        this(transport, clockMs, CONNECT_TIMEOUT_MS, IO_TIMEOUT_MS);
    }

    public DohClient(
            DotClient.Transport transport,
            LongSupplier clockMs,
            int connectTimeoutMs,
            int ioTimeoutMs) {
        this.transport = transport;
        this.clockMs = clockMs;
        this.connectTimeoutMs = connectTimeoutMs;
        this.ioTimeoutMs = ioTimeoutMs;
    }

    public DotClient.Result query(
            RoutePath path, String networkKey, DnsProviderStore.Provider provider, byte[] dnsQuery)
            throws IOException {
        if (closed) {
            throw new IOException("DohClient is closed");
        }
        if (provider == null || !provider.isDoh()) {
            throw new IOException("Invalid DoH provider");
        }
        if (dnsQuery == null || dnsQuery.length < 1 || dnsQuery.length > MAX_RESPONSE_BYTES) {
            throw new IOException("Invalid DNS query length");
        }
        String poolKey = networkKey + "|" + provider.address.toLowerCase(Locale.ROOT) + "|" + path.name();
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
                return executeAndPool(poolKey, existing, provider, dnsQuery);
            } catch (IOException e) {
                closeAndUntrack(existing);
            }
        }
        PooledConn fresh = openConnection(path, provider);
        try {
            return executeAndPool(poolKey, fresh, provider, dnsQuery);
        } catch (IOException e) {
            closeAndUntrack(fresh);
            throw e;
        }
    }

    private DotClient.Result executeAndPool(
            String poolKey, PooledConn conn, DnsProviderStore.Provider provider, byte[] dnsQuery)
            throws IOException {
        byte[] reqHeader = buildRequestHeader(provider, dnsQuery.length);
        conn.out.write(reqHeader);
        conn.out.write(dnsQuery);
        conn.out.flush();
        HttpReply reply = readHttpReply(conn.in);
        conn.lastUsedMs = clockMs.getAsLong();
        if (reply.closeAfter) {
            closeAndUntrack(conn);
        } else {
            returnConn(poolKey, conn);
        }
        return new DotClient.Result(reply.body, reqHeader.length + dnsQuery.length + reply.wireBytes);
    }

    private byte[] buildRequestHeader(DnsProviderStore.Provider provider, int contentLen) {
        String displayHost = provider.host.indexOf(':') >= 0
                ? "[" + provider.host + "]"
                : provider.host;
        String hostHeader = provider.port == DnsProviderStore.DOH_DEFAULT_PORT
                ? displayHost
                : displayHost + ":" + provider.port;
        String req = "POST " + provider.path + " HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Content-Type: application/dns-message\r\n"
                + "Accept: application/dns-message\r\n"
                + "Content-Length: " + contentLen + "\r\n"
                + "Connection: keep-alive\r\n\r\n";
        return req.getBytes(StandardCharsets.ISO_8859_1);
    }

    private PooledConn openConnection(RoutePath path, DnsProviderStore.Provider provider)
            throws IOException {
        InetAddress addr = resolveTarget(path, provider.host);
        Socket raw = transport.createSocket(path);
        boolean handedOff = false;
        try {
            raw.connect(new InetSocketAddress(addr, provider.port), connectTimeoutMs);
            raw.setSoTimeout(connectTimeoutMs);
            SSLSocket ssl = (SSLSocket) transport.sslSocketFactory()
                    .createSocket(raw, provider.host, provider.port, true);
            if (transport.verifyHostname()) {
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
            }
            ssl.startHandshake();
            ssl.setSoTimeout(ioTimeoutMs);
            PooledConn conn = new PooledConn(path, ssl, clockMs.getAsLong());
            synchronized (poolLock) {
                if (closed) {
                    throw new IOException("DohClient is closed");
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

    private InetAddress resolveTarget(RoutePath path, String host) throws IOException {
        if (DnsProviderStore.isIpLiteral(host)) {
            return InetAddress.getByName(host);
        }
        InetAddress[] addrs = transport.resolve(path, host);
        if (addrs == null || addrs.length == 0) {
            throw new IOException("Could not resolve DoH host: " + host);
        }
        return addrs[0];
    }

    private HttpReply readHttpReply(InputStream in) throws IOException {
        String headerBlock = readHeaderBlock(in);
        long headerBytes = headerBlock.length() + 4L;
        String[] lines = headerBlock.split("\r\n");
        if (lines.length == 0) {
            throw new IOException("Empty DoH HTTP response");
        }
        int status = parseStatusCode(lines[0]);
        if (status != 200) {
            throw new IOException("DoH server returned HTTP " + status);
        }
        Map<String, String> headers = parseHeaders(lines);
        validateContentType(headers.get("content-type"));
        boolean chunked = isChunked(headers.get("transfer-encoding"));
        boolean closeAfter = "close".equalsIgnoreCase(headers.get("connection"))
                || lines[0].startsWith("HTTP/1.0");
        byte[] body;
        long wireBodyBytes;
        if (chunked) {
            ChunkedRead cr = readChunkedBody(in);
            body = cr.body;
            wireBodyBytes = cr.wireBytes;
        } else {
            String cl = headers.get("content-length");
            if (cl != null) {
                body = readFixedBody(in, parseContentLength(cl));
                wireBodyBytes = body.length;
            } else {
                body = readUntilEofBounded(in);
                wireBodyBytes = body.length;
                closeAfter = true;
            }
        }
        if (body.length < MIN_DNS_BYTES || body.length > MAX_RESPONSE_BYTES) {
            throw new IOException("Invalid DoH DNS response length: " + body.length);
        }
        return new HttpReply(body, headerBytes + wireBodyBytes, closeAfter);
    }

    private static String readHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (buf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("Connection closed before DoH headers completed");
            }
            buf.write(b);
            if ((state == 0 || state == 2) && b == '\r') {
                state++;
            } else if ((state == 1 || state == 3) && b == '\n') {
                state++;
            } else {
                state = b == '\r' ? 1 : 0;
            }
            if (state == 4) {
                String raw = buf.toString(StandardCharsets.ISO_8859_1.name());
                return raw.substring(0, raw.length() - 4);
            }
        }
        throw new IOException("DoH HTTP headers too large");
    }

    private static int parseStatusCode(String statusLine) throws IOException {
        String[] parts = statusLine.split(" ", 3);
        if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
            throw new IOException("Malformed DoH HTTP status line");
        }
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid DoH HTTP status code");
        }
    }

    private static Map<String, String> parseHeaders(String[] lines) {
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String key = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String val = lines[i].substring(colon + 1).trim();
                headers.put(key, val);
            }
        }
        return headers;
    }

    private static void validateContentType(String contentType) throws IOException {
        if (contentType == null || contentType.isEmpty()) {
            return;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("application/dns-message")) {
            throw new IOException("Unexpected DoH content-type: " + contentType);
        }
    }

    private static boolean isChunked(String te) {
        return te != null && te.toLowerCase(Locale.ROOT).contains("chunked");
    }

    private static int parseContentLength(String raw) throws IOException {
        try {
            int len = Integer.parseInt(raw.trim());
            if (len < MIN_DNS_BYTES || len > MAX_RESPONSE_BYTES) {
                throw new IOException("DoH Content-Length out of bounds: " + len);
            }
            return len;
        } catch (NumberFormatException e) {
            throw new IOException("Invalid DoH Content-Length");
        }
    }

    private static byte[] readFixedBody(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Truncated DoH response body");
            }
            off += n;
        }
        return buf;
    }

    private static byte[] readUntilEofBounded(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (out.size() + n > MAX_RESPONSE_BYTES) {
                throw new IOException("DoH response too large");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static final class ChunkedRead {
        final byte[] body;
        final long wireBytes;

        ChunkedRead(byte[] body, long wireBytes) {
            this.body = body;
            this.wireBytes = wireBytes;
        }
    }

    private static ChunkedRead readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long wire = 0L;
        while (true) {
            String sizeLine = readCrlfLine(in);
            wire += sizeLine.length() + 2L;
            int semi = sizeLine.indexOf(';');
            String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int chunkLen;
            try {
                chunkLen = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid DoH chunk size");
            }
            if (chunkLen < 0 || chunkLen > MAX_RESPONSE_BYTES - out.size()) {
                throw new IOException("DoH chunked response too large");
            }
            if (chunkLen == 0) {
                return new ChunkedRead(out.toByteArray(), wire + skipTrailers(in));
            }
            byte[] chunk = readFixedBody(in, chunkLen);
            out.write(chunk);
            wire += chunkLen;
            String end = readCrlfLine(in);
            if (!end.isEmpty()) {
                throw new IOException("Malformed DoH chunk terminator");
            }
            wire += 2L;
        }
    }

    /** Reads trailer lines up to the blank one, under the same size limit as the headers. */
    private static long skipTrailers(InputStream in) throws IOException {
        long wire = 0L;
        while (wire <= MAX_HEADER_BYTES) {
            String trailer = readCrlfLine(in);
            wire += trailer.length() + 2L;
            if (trailer.isEmpty()) {
                return wire;
            }
        }
        throw new IOException("DoH trailers too large");
    }

    private static String readCrlfLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int prev = -1;
        while (line.size() < 256) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("Unexpected EOF in DoH chunked body");
            }
            if (prev == '\r' && b == '\n') {
                byte[] bytes = line.toByteArray();
                return new String(bytes, 0, bytes.length - 1, StandardCharsets.ISO_8859_1);
            }
            line.write(b);
            prev = b;
        }
        throw new IOException("DoH chunk line too long");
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
