package com.pulkit.phonelane.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/** Test TLS handshakes (no application data) that tell whether Wi-Fi blocks a site. */
final class SiteProbe {
    enum Verdict {
        PASS,
        BLOCKED,
        BOTH_FAILED
    }

    private final TcpForwarder.NetworkOps ops;
    /** FailureMemory used as a 10-minute per-network set of hosts that need no further probe. */
    private final FailureMemory judged;
    private final Map<String, CompletableFuture<Verdict>> inFlight = new ConcurrentHashMap<>();

    SiteProbe(TcpForwarder.NetworkOps ops, LongSupplier clockMs) {
        this.ops = ops;
        this.judged = new FailureMemory(FailureMemory.DEFAULT_TTL_MS, clockMs);
    }

    /** True when this host was probed on this Wi-Fi and was not found blocked. */
    boolean isCleared(String wifiKey, String host) {
        return judged.isFailed(wifiKey, host);
    }

    /**
     * Probes Wi-Fi, then mobile data if Wi-Fi fails. Concurrent callers for one host share a single
     * probe; {@code onBlocked} runs once, in the caller that did it. Blocks, so never call it on the
     * tun reader thread.
     */
    Verdict judge(String wifiKey, InetAddress ip, int port, String host, Runnable onBlocked) {
        String key = wifiKey + "|" + host;
        CompletableFuture<Verdict> mine = new CompletableFuture<>();
        CompletableFuture<Verdict> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            return running.join();
        }
        Verdict verdict = Verdict.BOTH_FAILED;
        try {
            if (handshakeOk(RoutePath.NORMAL, ip, port, host)) {
                verdict = Verdict.PASS;
            } else if (handshakeOk(RoutePath.CELLULAR, ip, port, host)) {
                verdict = Verdict.BLOCKED;
                onBlocked.run();
            }
            if (verdict != Verdict.BLOCKED) {
                judged.markFailed(wifiKey, host);
            }
        } finally {
            mine.complete(verdict);
            inFlight.remove(key, mine);
        }
        return verdict;
    }

    /** Certificate chain and hostname are both checked against the factory's trust store. */
    private boolean handshakeOk(RoutePath path, InetAddress ip, int port, String host) {
        int timeoutMs = ops.probeTimeoutMs();
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        try (Socket raw = TcpForwarder.connect(ops, path, ip, port, timeoutMs);
                SSLSocket tls = (SSLSocket) ops.probeFactory().createSocket(raw, host, port, true)) {
            SSLParameters params = tls.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            tls.setSSLParameters(params);
            // shortcut: the remaining time is a per-read limit, so a server trickling bytes can
            // stretch the probe; add a watchdog close if that is ever seen.
            long leftMs = (deadline - System.nanoTime()) / 1_000_000L;
            raw.setSoTimeout((int) Math.max(1L, leftMs));
            tls.startHandshake();
            return true;
        } catch (IOException | IllegalArgumentException failed) {
            return false;
        }
    }
}
