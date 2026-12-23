package com.pulkit.phonelane.core;

import com.pulkit.phonelane.core.HttpMessages.HostPort;
import com.pulkit.phonelane.core.HttpMessages.ParsedRequest;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.LongConsumer;
import javax.net.ServerSocketFactory;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** Pure Java HTTP proxy server handling CONNECT tunnels, plain HTTP, /status, and /config. */
public final class ProxyServer implements AutoCloseable {
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    /** Room for about 20,000 laptop site names; 64 KB stopped taking the list at a few thousand. */
    private static final int MAX_CONFIG_BYTES = 512 * 1024;
    private static final int BUFFER_SIZE = 16_384;
    public static final long SILENT_TUNNEL_MS = 5L * 60L * 1000L;
    private final IdleTunnels tunnels = new IdleTunnels();

    private final ProxyConfig config;
    private final NetworkBackend backend;
    private final TargetPolicy targetPolicy;
    private final IntPredicate allowedPortPolicy;
    private final ServerSocketFactory serverSocketFactory;
    private final IntConsumer activeCountListener;
    private final ExecutorService workers;
    private final ConcurrentHashMap<String, Set<Socket>> activeSocketsByLaptop =
            new ConcurrentHashMap<>();
    private volatile ServerSocket serverSocket;
    private volatile boolean running;

    public ProxyServer(ProxyConfig config, NetworkBackend backend, TargetPolicy targetPolicy) {
        this(config, backend, targetPolicy, RoutingRules::isAllowedPort);
    }

    public ProxyServer(
            ProxyConfig config,
            NetworkBackend backend,
            TargetPolicy targetPolicy,
            IntPredicate allowedPortPolicy) {
        this(
                config,
                backend,
                targetPolicy,
                allowedPortPolicy,
                ServerSocketFactory.getDefault(),
                count -> {});
    }

    public ProxyServer(
            ProxyConfig config,
            NetworkBackend backend,
            TargetPolicy targetPolicy,
            IntPredicate allowedPortPolicy,
            ServerSocketFactory serverSocketFactory,
            IntConsumer activeCountListener) {
        this.config = config;
        this.backend = backend;
        this.targetPolicy = targetPolicy;
        this.allowedPortPolicy = allowedPortPolicy;
        this.serverSocketFactory =
                serverSocketFactory == null ? ServerSocketFactory.getDefault() : serverSocketFactory;
        this.activeCountListener = activeCountListener == null ? count -> {} : activeCountListener;
        this.workers = Executors.newCachedThreadPool();
    }

    public int start() throws IOException {
        ServerSocket ss = serverSocketFactory.createServerSocket();
        if (ss instanceof SSLServerSocket sslSs) {
            configureTlsProtocols(sslSs);
        }
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(config.getProxyPort()));
        this.serverSocket = ss;
        this.running = true;
        config.setLaptopRevokeListener(this::closeLaptopSockets);
        Thread acceptThread = new Thread(this::acceptLoop, "phonelane-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return ss.getLocalPort();
    }

    private static void configureTlsProtocols(SSLServerSocket sslSs) {
        String[] supported = sslSs.getSupportedProtocols();
        List<String> enabled = new ArrayList<>();
        for (String p : supported) {
            if ("TLSv1.3".equals(p) || "TLSv1.2".equals(p)) {
                enabled.add(p);
            }
        }
        if (!enabled.isEmpty()) {
            sslSs.setEnabledProtocols(enabled.toArray(new String[0]));
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket client = null;
            try {
                client = serverSocket.accept();
                Socket accepted = client;
                workers.execute(() -> handleClient(accepted));
            } catch (IOException | RejectedExecutionException e) {
                closeQuietly(client);
                if (!running || serverSocket.isClosed()) {
                    break;
                }
            }
        }
    }

    @Override
    public void close() {
        running = false;
        config.setLaptopRevokeListener(null);
        for (String id : new ArrayList<>(activeSocketsByLaptop.keySet())) {
            closeLaptopSockets(id);
        }
        ServerSocket ss = this.serverSocket;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
                // Closing during shutdown.
            }
        }
        workers.shutdownNow();
    }

    /** Runs off the caller's thread: closing a socket is network work. */
    public void closeIdleTunnels() {
        if (running) {
            workers.execute(() -> tunnels.closeSilent(SILENT_TUNNEL_MS));
        }
    }

    private void registerLaptopSocket(String laptopId, Socket socket) {
        if (laptopId == null || laptopId.isEmpty() || socket == null) {
            return;
        }
        activeSocketsByLaptop
                .computeIfAbsent(laptopId, k -> Collections.newSetFromMap(new ConcurrentHashMap<>()))
                .add(socket);
    }

    private void unregisterLaptopSocket(String laptopId, Socket socket) {
        if (laptopId == null || laptopId.isEmpty() || socket == null) {
            return;
        }
        Set<Socket> set = activeSocketsByLaptop.get(laptopId);
        if (set != null) {
            set.remove(socket);
        }
    }

    private void closeLaptopSockets(String laptopId) {
        if (laptopId == null || laptopId.isEmpty()) {
            return;
        }
        Set<Socket> sockets = activeSocketsByLaptop.remove(laptopId);
        if (sockets == null) {
            return;
        }
        // Own thread: Stop and Remove call this on Android's main thread, where closing a TLS
        // socket (it sends a goodbye) crashes the app. Not the workers, which close() shuts down.
        new Thread(() -> {
            for (Socket s : sockets) {
                closeQuietly(s);
            }
        }, "phonelane-close").start();
    }

    private void handleClient(Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(60_000);
            String clientIp = c.getInetAddress() != null ? c.getInetAddress().getHostAddress() : "";
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            ParsedRequest req = HttpMessages.readRequest(in);
            if (req == null) {
                return;
            }
            if (req.target.startsWith("/")) {
                handleDirectRequest(req, clientIp, in, out);
                return;
            }
            String password = HttpMessages.extractProxyAuthPassword(req.headers);
            PairedLaptop laptop = config.authenticateToken(password, clientIp);
            if (laptop == null) {
                HttpMessages.sendResponse(
                        out,
                        407,
                        "Proxy Authentication Required",
                        "Proxy-Authenticate: Basic realm=\"PhoneLane\"",
                        "Unauthorized\n");
                return;
            }
            config.recordAuthActivity(laptop);
            handleProxyRequest(req, laptop, c, out);
        } catch (IOException ignored) {
            // Client disconnected or malformed HTTP.
        }
    }

    private void handleDirectRequest(
            ParsedRequest req, String clientIp, InputStream in, OutputStream out)
            throws IOException {
        boolean isGetStatus = "GET".equalsIgnoreCase(req.method) && "/status".equals(req.target);
        boolean isPostConfig = "POST".equalsIgnoreCase(req.method) && "/config".equals(req.target);
        if (!isGetStatus && !isPostConfig) {
            drainAvailable(in);
            HttpMessages.sendResponse(out, 404, "Not Found", null, "Not found\n");
            return;
        }
        String token = req.headers.get("x-phonelane-token");
        PairedLaptop laptop = config.authenticateToken(token, clientIp);
        if (laptop == null) {
            drainAvailable(in);
            HttpMessages.sendResponse(
                    out, 401, "Unauthorized", null, "Laptop removed or invalid token\n");
            drainAvailable(in);
            return;
        }
        String body = isPostConfig ? HttpMessages.readBody(in, req.headers, MAX_CONFIG_BYTES) : "";
        config.recordLaptopSeen(laptop);
        closeIdleTunnels();
        if (isGetStatus) {
            HttpMessages.sendJson(out, 200, "OK", HttpMessages.formatStatusJson(config, backend, laptop));
            return;
        }
        HttpMessages.ConfigUpdate update = HttpMessages.parseConfigRequest(body);
        if (update.resetTimeoutSec != null) {
            config.setIdleTimeoutMs(update.resetTimeoutSec * 1000L);
        }
        if (update.hosts != null) {
            laptop.setCustomMobileHosts(update.hosts);
            if (!config.isEnforceSourceIp()) {
                config.setCustomMobileHosts(update.hosts);
            }
        }
        if (update.laptopName != null) {
            laptop.updateNameIfPresent(update.laptopName);
        }
        String resp = "{\"ok\":true,\"resetTimeoutSec\":"
                + (config.getIdleTimeoutMs() / 1000L)
                + ",\"customHostCount\":"
                + laptop.getCustomMobileHosts().size()
                + "}";
        HttpMessages.sendJson(out, 200, "OK", resp);
    }

    private void handleProxyRequest(
            ParsedRequest req, PairedLaptop laptop, Socket client, OutputStream clientOut)
            throws IOException {
        boolean isConnect = "CONNECT".equalsIgnoreCase(req.method);
        HostPort target = isConnect
                ? HttpMessages.parseConnectTarget(req.target)
                : HttpMessages.parsePlainHttpTarget(req.target);
        if (target == null) {
            HttpMessages.sendResponse(clientOut, 400, "Bad Request", null, "Invalid target\n");
            return;
        }
        if (!allowedPortPolicy.test(target.port)) {
            HttpMessages.sendResponse(clientOut, 403, "Forbidden", null, "Port not allowed\n");
            return;
        }
        Set<String> customHosts = laptop.getCustomMobileHosts();
        if (customHosts.isEmpty() && !config.isEnforceSourceIp()) {
            customHosts = config.getCustomMobileHosts();
        }
        RoutePath path = RoutingRules.decideRoute(target.host, config.isRoutingOn(), customHosts);
        if (path == RoutePath.CELLULAR && !backend.isCellularAvailable()) {
            HttpMessages.sendResponse(
                    clientOut, 502, "Bad Gateway", null, "Cellular network unavailable for Claude host\n");
            return;
        }
        if (path == RoutePath.CELLULAR && config.isLimitReached(laptop)) {
            HttpMessages.sendResponse(
                    clientOut,
                    429,
                    "Too Many Requests",
                    "X-PhoneLane-Refused: limit",
                    "Daily mobile data limit reached for this laptop\n");
            return;
        }
        registerLaptopSocket(laptop.getId(), client);
        if (!config.isLaptopPaired(laptop.getId())) {
            unregisterLaptopSocket(laptop.getId(), client);
            return;
        }
        laptop.incrementActiveConnections();
        activeCountListener.accept(config.incrementActiveConnections());
        try {
            connectAndRelay(req, laptop, target, path, isConnect, client, clientOut);
        } finally {
            unregisterLaptopSocket(laptop.getId(), client);
            laptop.decrementActiveConnections();
            config.recordAuthActivity();
            activeCountListener.accept(config.decrementActiveConnections());
        }
    }

    private void connectAndRelay(
            ParsedRequest req,
            PairedLaptop laptop,
            HostPort target,
            RoutePath path,
            boolean isConnect,
            Socket client,
            OutputStream clientOut)
            throws IOException {
        InetAddress addr = resolveAllowedAddress(path, target.host, clientOut);
        if (addr == null) {
            return;
        }
        try (Socket upstream = backend.createSocket(path)) {
            registerLaptopSocket(laptop.getId(), upstream);
            if (!config.isLaptopPaired(laptop.getId())) {
                return;
            }
            try {
                upstream.connect(new InetSocketAddress(addr, target.port), CONNECT_TIMEOUT_MS);
                config.recordConnection(path);
                if (isConnect) {
                    clientOut.write(
                            "HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    clientOut.flush();
                } else {
                    writeUpstreamHttpRequest(req, target, upstream.getOutputStream());
                }
                IdleTunnels.Tunnel tunnel = tunnels.add(client, upstream);
                try {
                    relayBothDirections(client, upstream, n -> {
                        tunnel.touch();
                        config.recordBytes(laptop, path, n);
                    });
                } finally {
                    tunnels.remove(tunnel);
                }
            } finally {
                unregisterLaptopSocket(laptop.getId(), upstream);
            }
        } catch (IOException e) {
            HttpMessages.sendResponse(
                    clientOut, 502, "Bad Gateway", null, "Upstream connect failed: " + e.getMessage() + "\n");
        }
    }

    private InetAddress resolveAllowedAddress(RoutePath path, String host, OutputStream clientOut)
            throws IOException {
        InetAddress[] addresses;
        try {
            addresses = backend.resolve(path, host);
        } catch (IOException e) {
            HttpMessages.sendResponse(clientOut, 502, "Bad Gateway", null, "DNS resolution failed\n");
            return null;
        }
        if (addresses == null || addresses.length == 0) {
            HttpMessages.sendResponse(clientOut, 502, "Bad Gateway", null, "No DNS addresses\n");
            return null;
        }
        for (InetAddress addr : addresses) {
            if (targetPolicy.isBlockedAddress(addr)) {
                HttpMessages.sendResponse(clientOut, 403, "Forbidden", null, "Target address blocked by policy\n");
                return null;
            }
        }
        return addresses[0];
    }

    private void writeUpstreamHttpRequest(ParsedRequest req, HostPort target, OutputStream upstreamOut)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(req.method).append(' ').append(target.originTarget).append(' ').append(req.version).append("\r\n");
        for (Map.Entry<String, String> entry : req.headers.entrySet()) {
            String lower = entry.getKey();
            if ("proxy-authorization".equals(lower) || "proxy-connection".equals(lower) || "connection".equals(lower)) {
                continue;
            }
            String rawName = req.rawHeaderNames.getOrDefault(lower, lower);
            sb.append(rawName).append(": ").append(entry.getValue()).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        upstreamOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        upstreamOut.flush();
    }

    private void relayBothDirections(Socket client, Socket upstream, LongConsumer onBytes)
            throws IOException {
        // The 60 s limit is for reading the request. Clear the timeout for the tunnel
        // so a long streamed reply or quiet connection is never cut.
        client.setSoTimeout(0);
        client.setKeepAlive(true);
        upstream.setKeepAlive(true);
        InputStream clientIn = client.getInputStream();
        OutputStream clientOut = client.getOutputStream();
        InputStream upIn = upstream.getInputStream();
        OutputStream upOut = upstream.getOutputStream();
        Thread t = new Thread(
                () -> copyStream(clientIn, upOut, onBytes, upstream, client, upstream), "phonelane-up");
        t.setDaemon(true);
        t.start();
        copyStream(upIn, clientOut, onBytes, client, client, upstream);
        try {
            t.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void copyStream(
            InputStream in,
            OutputStream out,
            LongConsumer onBytes,
            Socket toShutdownOut,
            Socket client,
            Socket upstream) {
        byte[] buf = new byte[BUFFER_SIZE];
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    out.write(buf, 0, n);
                    out.flush();
                    onBytes.accept(n);
                }
            }
            if (toShutdownOut != null && !toShutdownOut.isClosed()
                    && !(toShutdownOut instanceof SSLSocket)) {
                toShutdownOut.shutdownOutput();
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            closeQuietly(client);
            closeQuietly(upstream);
        }
    }

    private static void drainAvailable(InputStream in) {
        try {
            byte[] discard = new byte[1024];
            int remaining = 65536;
            while (remaining > 0 && in.available() > 0) {
                int n = in.read(discard, 0, Math.min(discard.length, remaining));
                if (n <= 0) {
                    break;
                }
                remaining -= n;
            }
        } catch (IOException ignored) {
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null && !socket.isClosed()) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Best-effort cleanup on failed tunnel copy.
            }
        }
    }
}
