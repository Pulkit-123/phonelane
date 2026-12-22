package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/** Blocks that appear after the connection opens: replay, certificate check, block pages. */
public final class EarlyRetryTests {
    private static final String HOST = "site.test";
    private static final String WIFI = "campus-wifi";

    private EarlyRetryTests() {}

    public static void runAll() throws Exception {
        testClientHelloParser();
        testReplayGuard();
        testConnectionSurvivesPauseAfterReply();
        testResetAfterHelloReplaysSameBytes();
        testSilenceReplays();
        testNoReplayOfPostOrAfterReply();
        testBlockPageBothWays();
        testCertificateCheck();
        testAppWithoutFallbackUntouched();
    }

    private static void testClientHelloParser() throws Exception {
        byte[] hello = clientHello();
        ClientHello full = ClientHello.parse(hello);
        check(full.status == ClientHello.Status.COMPLETE && HOST.equals(full.sni), "SNI read");
        for (int len = 0; len < hello.length; len++) {
            ClientHello part = ClientHello.parse(java.util.Arrays.copyOf(hello, len));
            check(part.status == ClientHello.Status.NEED_MORE, "truncated hello waits at " + len);
        }
        byte[] garbage = bytes("GET / HTTP/1.1\r\n\r\n");
        check(ClientHello.parse(garbage).status == ClientHello.Status.NOT_HELLO, "HTTP is no hello");
        java.util.Random random = new java.util.Random(7);
        for (int i = 0; i < 2000; i++) {
            byte[] broken = hello.clone();
            broken[5 + random.nextInt(broken.length - 5)] = (byte) random.nextInt();
            ClientHello.parse(broken);
        }
    }

    private static void testReplayGuard() throws Exception {
        byte[] hello = clientHello();
        check(ReplayGuard.isReplayable(hello), "hello replayable");
        check(!ReplayGuard.isReplayable(join(hello, new byte[] {23, 3, 3, 0, 1, 9})),
                "0-RTT data is never replayed");
        check(ReplayGuard.isReplayable(bytes("GET / HTTP/1.1\r\n\r\n")), "GET replayable");
        check(!ReplayGuard.isReplayable(bytes("POST / HTTP/1.1\r\n\r\n")), "POST never replayed");
        check(!ReplayGuard.isReplayable(bytes("GET / HTTP/1.1\r\n\r\nPOST / HTTP/1.1\r\n\r\n")),
                "pipelined POST never replayed");
        check(!ReplayGuard.isReplayable(bytes("GET / HTTP/1.1\r\nContent-Length: 2\r\n\r\nhi")),
                "GET with body never replayed");
    }

    /** Regression: the short polling timeout must not stay on the socket once the server answers. */
    private static void testConnectionSurvivesPauseAfterReply() throws Exception {
        for (int port : new int[] {80, 8080}) {
            Behaviour slow = s -> {
                read(s);
                send(s, "HTTP/1.1 200 OK\r\n\r\nfirst");
                sleep(600);
                send(s, "second");
                sleep(600);
            };
            try (Flow flow = new Flow(port, true, slow, slow)) {
                flow.send(bytes("GET / HTTP/1.1\r\n\r\n"));
                check(flow.awaitText("second"), "data after a pause arrives, port " + port);
            }
        }
    }

    private static void testResetAfterHelloReplaysSameBytes() throws Exception {
        byte[] hello = clientHello();
        ByteArrayOutputStream onMobile = new ByteArrayOutputStream();
        Behaviour reset = s -> {
            read(s);
            s.setSoLinger(true, 0);
        };
        Behaviour answer = s -> {
            onMobile.write(readExactly(s, hello.length));
            send(s, "mobile-answer");
            sleep(300);
        };
        try (Flow flow = new Flow(8443, true, reset, answer)) {
            flow.send(hello);
            check(flow.awaitText("mobile-answer"), "reset after hello retried on mobile");
            check(java.util.Arrays.equals(hello, onMobile.toByteArray()), "identical bytes replayed");
            check(flow.memory.isFailed(WIFI, "host:" + HOST), "block remembered");
        }
    }

    private static void testSilenceReplays() throws Exception {
        Behaviour silent = s -> sleep(3000);
        Behaviour answer = s -> {
            read(s);
            send(s, "mobile-answer");
            sleep(300);
        };
        try (Flow flow = new Flow(8443, true, silent, answer)) {
            flow.send(clientHello());
            check(flow.awaitText("mobile-answer"), "silence after hello retried on mobile");
        }
    }

    private static void testNoReplayOfPostOrAfterReply() throws Exception {
        Behaviour reset = s -> {
            read(s);
            s.setSoLinger(true, 0);
        };
        Behaviour answer = s -> send(s, "mobile-answer");
        try (Flow flow = new Flow(80, true, reset, answer)) {
            flow.send(bytes("POST / HTTP/1.1\r\nContent-Length: 0\r\n\r\n"));
            check(flow.awaitReset(), "failed POST is reset");
            check(!flow.paths.contains(RoutePath.CELLULAR), "POST never sent twice");
        }
        Behaviour partThenReset = s -> {
            read(s);
            send(s, "HTTP/1.1 200 OK\r\n\r\n");
            sleep(200);
            s.setSoLinger(true, 0);
        };
        try (Flow flow = new Flow(80, true, partThenReset, answer)) {
            flow.send(bytes("GET / HTTP/1.1\r\n\r\n"));
            check(flow.awaitReset(), "reset after a reply reaches the app");
            check(!flow.paths.contains(RoutePath.CELLULAR), "no retry after a server byte");
        }
    }

    private static void testBlockPageBothWays() throws Exception {
        Behaviour blocked = page("HTTP/1.1 403 Forbidden\r\n\r\nwifi-page");
        try (Flow flow = new Flow(80, true, blocked, page("HTTP/1.1 200 OK\r\n\r\nmobile-page"))) {
            flow.send(bytes("GET / HTTP/1.1\r\n\r\n"));
            check(flow.awaitText("mobile-page"), "block page replaced by mobile answer");
            check(!flow.text().contains("wifi-page"), "Wi-Fi block page withheld");
        }
        try (Flow flow = new Flow(80, true, blocked, page("HTTP/1.1 403 Forbidden\r\n\r\nother"))) {
            flow.send(bytes("GET / HTTP/1.1\r\n\r\n"));
            check(flow.awaitText("wifi-page"), "a real 403 is delivered from Wi-Fi");
            check(!flow.memory.isFailed(WIFI, "ip:127.0.0.1"), "nothing remembered for a real 403");
        }
    }

    private static void testCertificateCheck() throws Exception {
        KeyStore good = makeKeyStore();
        KeyStore bad = loadKeyStore(System.getProperty("phonelane.test.keystore"));
        try (Flow flow = new Flow(443, true, tls(bad, "wifi-data"), tls(good, "mobile-data"))) {
            flow.trust(good);
            flow.send(clientHello());
            check(flow.awaitPath(RoutePath.CELLULAR, 3), "untrusted on Wi-Fi only: moved to mobile");
            check(flow.memory.isFailed(WIFI, "host:" + HOST), "interception remembered");
        }
        try (Flow flow = new Flow(443, true, tls(bad, "wifi-data"), tls(bad, "mobile-data"))) {
            flow.trust(good);
            flow.send(clientHello());
            sleep(1500);
            check(!flow.memory.isFailed(WIFI, "host:" + HOST), "bad everywhere stays on Wi-Fi");
        }
    }

    private static void testAppWithoutFallbackUntouched() throws Exception {
        Behaviour reset = s -> {
            read(s);
            s.setSoLinger(true, 0);
        };
        try (Flow flow = new Flow(8443, false, reset, page("mobile-answer"))) {
            flow.send(clientHello());
            check(flow.awaitReset(), "no-fallback app sees the reset");
            check(!flow.paths.contains(RoutePath.CELLULAR), "no mobile data without fallback");
        }
    }

    private interface Behaviour {
        void run(Socket s) throws Exception;
    }

    private static Behaviour page(String reply) {
        return s -> {
            read(s);
            send(s, reply);
            sleep(400);
        };
    }

    private static Behaviour tls(KeyStore store, String reply) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, "testpass".toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(keys.getKeyManagers(), null, null);
        return raw -> {
            javax.net.ssl.SSLSocket s = (javax.net.ssl.SSLSocket)
                    ctx.getSocketFactory().createSocket(raw, null, raw.getPort(), true);
            s.setUseClientMode(false);
            s.startHandshake();
            send(s, reply);
        };
    }

    /** One app connection through the forwarder; each path leads to its own local server. */
    private static final class Flow implements AutoCloseable {
        final FailureMemory memory = new FailureMemory();
        final List<RoutePath> paths = Collections.synchronizedList(new ArrayList<>());
        private final BlockingQueue<byte[]> tun = new LinkedBlockingQueue<>();
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final ByteArrayOutputStream received = new ByteArrayOutputStream();
        private final ServerSocket wifi = new ServerSocket(0);
        private final ServerSocket mobile = new ServerSocket(0);
        private final TcpForwarder tcp;
        private final IpPacket.FlowKey key;
        private volatile SSLSocketFactory trusted = (SSLSocketFactory) SSLSocketFactory.getDefault();
        private long seq = 101L;
        private long ack;
        private boolean reset;

        Flow(int port, boolean fallback, Behaviour onWifi, Behaviour onMobile) throws IOException {
            serve(wifi, onWifi);
            serve(mobile, onMobile);
            key = new IpPacket.FlowKey(IpPacket.ipv4ToInt("10.77.0.1"),
                    IpPacket.ipv4ToInt("127.0.0.1"), 41000, port);
            tcp = new TcpForwarder(tun::offer, ops(fallback), memory, new DnsCache(), pool);
            packet(IpPacket.TCP_SYN, 100L, null);
            pump(() -> ack != 0);
        }

        void trust(KeyStore store) throws Exception {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(store);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            trusted = ctx.getSocketFactory();
        }

        void send(byte[] data) {
            for (int at = 0; at < data.length; at += 1000) {
                byte[] part = java.util.Arrays.copyOfRange(data, at, Math.min(data.length, at + 1000));
                packet(IpPacket.TCP_PSH | IpPacket.TCP_ACK, seq, part);
                seq += part.length;
            }
        }

        String text() {
            return new String(received.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        boolean awaitText(String wanted) {
            return pump(() -> text().contains(wanted));
        }

        boolean awaitReset() {
            return pump(() -> reset);
        }

        boolean awaitPath(RoutePath path, int count) {
            return pump(() -> Collections.frequency(new ArrayList<>(paths), path) >= count - 1);
        }

        private boolean pump(java.util.function.BooleanSupplier done) {
            long deadline = System.currentTimeMillis() + 5000;
            while (!done.getAsBoolean() && System.currentTimeMillis() < deadline) {
                byte[] raw = poll();
                if (raw != null) {
                    accept(IpPacket.parse(raw, raw.length), raw);
                }
            }
            return done.getAsBoolean();
        }

        private byte[] poll() {
            try {
                return tun.poll(50, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }

        private void accept(IpPacket.Parsed pkt, byte[] raw) {
            reset |= (pkt.tcpFlags & IpPacket.TCP_RST) != 0;
            int synFin = pkt.tcpFlags & (IpPacket.TCP_SYN | IpPacket.TCP_FIN);
            if (pkt.payloadLen == 0 && synFin == 0) {
                return;
            }
            if (ack == 0 || pkt.tcpSeq == ack) {
                if (pkt.payloadLen > 0) {
                    byte[] data = pkt.copyPayload(raw);
                    received.write(data, 0, data.length);
                }
                ack = (pkt.tcpSeq + pkt.payloadLen + (synFin != 0 ? 1 : 0)) & 0xFFFFFFFFL;
                packet(IpPacket.TCP_ACK, seq, null);
            }
        }

        private void packet(int flags, long at, byte[] payload) {
            byte[] raw = IpPacket.buildTcp(key, at, ack, flags, 65535, payload);
            tcp.handlePacket(IpPacket.parse(raw, raw.length), raw);
        }

        private void serve(ServerSocket server, Behaviour behaviour) {
            pool.execute(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        pool.execute(() -> {
                            try (s) {
                                behaviour.run(s);
                            } catch (Exception expected) {
                                // A probe or a dropped connection ends the script early.
                            }
                        });
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        private TcpForwarder.NetworkOps ops(boolean fallback) {
            return new TcpForwarder.NetworkOps() {
                public boolean isWifiAvailable() {
                    return true;
                }

                public boolean isCellularAvailable() {
                    return true;
                }

                public String currentWifiKey() {
                    return WIFI;
                }

                public Socket createSocket(RoutePath path) {
                    paths.add(path);
                    int real = (path == RoutePath.CELLULAR ? mobile : wifi).getLocalPort();
                    return new Socket() {
                        @Override
                        public void connect(SocketAddress to, int timeout) throws IOException {
                            super.connect(new InetSocketAddress("127.0.0.1", real), timeout);
                        }
                    };
                }

                public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                    return new TcpForwarder.AppPolicy("com.example.app", fallback);
                }

                public void recordBytes(String pkg, RoutePath path, long bytes) {}

                @Override
                public SSLSocketFactory probeFactory() {
                    return trusted;
                }

                @Override
                public int probeTimeoutMs() {
                    return 1000;
                }

                @Override
                public int silenceTimeoutMs() {
                    return 400;
                }
            };
        }

        @Override
        public void close() throws IOException {
            tcp.close();
            wifi.close();
            mobile.close();
            pool.shutdownNow();
        }
    }

    private static byte[] clientHello() throws Exception {
        SSLEngine engine = SSLContext.getDefault().createSSLEngine(HOST, 443);
        engine.setUseClientMode(true);
        SSLParameters params = engine.getSSLParameters();
        params.setServerNames(Collections.singletonList(new SNIHostName(HOST)));
        engine.setSSLParameters(params);
        ByteBuffer out = ByteBuffer.allocate(engine.getSession().getPacketBufferSize());
        engine.wrap(ByteBuffer.allocate(0), out);
        return java.util.Arrays.copyOf(out.array(), out.position());
    }

    private static KeyStore makeKeyStore() throws Exception {
        File file = File.createTempFile("phonelane-site", ".p12");
        if (!file.delete()) {
            throw new IOException("Could not clear " + file);
        }
        file.deleteOnExit();
        Process keytool = new ProcessBuilder(
                System.getProperty("java.home") + "/bin/keytool", "-genkeypair",
                "-keystore", file.getPath(), "-storetype", "PKCS12", "-alias", "site",
                "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-storepass", "testpass", "-keypass", "testpass",
                "-dname", "CN=" + HOST, "-ext", "SAN=dns:" + HOST)
                .redirectErrorStream(true).start();
        keytool.getInputStream().readAllBytes();
        check(keytool.waitFor() == 0, "test certificate made");
        return loadKeyStore(file.getPath());
    }

    private static KeyStore loadKeyStore(String path) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(path)) {
            store.load(in, "testpass".toCharArray());
        }
        return store;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static byte[] join(byte[] a, byte[] b) {
        byte[] all = java.util.Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    private static void read(Socket s) throws IOException {
        if (s.getInputStream().read(new byte[4096]) < 0) {
            throw new IOException("closed before sending");
        }
    }

    private static byte[] readExactly(Socket s, int count) throws IOException {
        return s.getInputStream().readNBytes(count);
    }

    private static void send(Socket s, String text) throws IOException {
        s.getOutputStream().write(bytes(text));
        s.getOutputStream().flush();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void check(boolean ok, String what) {
        CoreTestRunner.assertTrue(ok, what);
    }
}
