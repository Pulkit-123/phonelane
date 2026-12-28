package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** JVM tests for DohClient (POST, pooling, chunked, limits) and per-provider DnsForwarder. */
public final class DohClientTests {
    private DohClientTests() {}

    public static void runAll() throws Exception {
        testPostReuseChunkedAndErrors();
        testConcurrentQueriesAndCloseCellular();
        testForwarderPerProviderFailureMemory();
        testHostileChunkedRepliesFail();
        testWifiRetriedWhenNoMobileData();
    }

    private static void testPostReuseChunkedAndErrors() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        AtomicInteger accepted = new AtomicInteger();
        ExecutorService pool = Executors.newCachedThreadPool();
        try (SSLServerSocket srv =
                (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = srv.getLocalPort();
            startServer(srv, pool, accepted, (req, body, out) -> {
                if (req.startsWith("POST /err500 ")) {
                    writeSimple(out, 500, "text/plain", new byte[0], true);
                } else if (req.startsWith("POST /badtype ")) {
                    writeSimple(out, 200, "text/html", DnsPacket.buildServfail(body), true);
                } else if (req.startsWith("POST /huge ")) {
                    String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\n"
                            + "Content-Length: 70000\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } else if (req.startsWith("POST /chunked ")) {
                    writeChunked(out, buildDnsResponse(body));
                } else {
                    CoreTestRunner.assertTrue(
                            req.toLowerCase().contains("content-type: application/dns-message"),
                            "POST carries dns-message content-type");
                    writeSimple(out, 200, "application/dns-message", buildDnsResponse(body), false);
                }
            });
            try (DohClient doh = new DohClient(localTransport(sslCtx))) {
                byte[] q = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x1234);
                DnsProviderStore.Provider ok = dohProvider("ok", "OK", port, "/dns-query");
                DotClient.Result r1 = doh.query(RoutePath.NORMAL, "wifi:1", ok, q);
                DotClient.Result r2 = doh.query(RoutePath.NORMAL, "wifi:1", ok, q);
                CoreTestRunner.assertEquals(0, r1.response[3] & 0x0F, "DoH NOERROR");
                CoreTestRunner.assertEquals(0, r2.response[3] & 0x0F, "DoH reused NOERROR");
                CoreTestRunner.assertEquals(1, accepted.get(), "Keep-alive connection reused");

                DnsProviderStore.Provider chunked = dohProvider("ch", "CH", port, "/chunked");
                DotClient.Result rc = doh.query(RoutePath.NORMAL, "wifi:1", chunked, q);
                CoreTestRunner.assertEquals(0, rc.response[3] & 0x0F, "Chunked DoH NOERROR");

                assertQueryFails(doh, dohProvider("e1", "E1", port, "/err500"), q, "HTTP 500");
                assertQueryFails(doh, dohProvider("e2", "E2", port, "/badtype"), q, "bad content-type");
                assertQueryFails(doh, dohProvider("e3", "E3", port, "/huge"), q, "oversized");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testConcurrentQueriesAndCloseCellular() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        AtomicInteger accepted = new AtomicInteger();
        CountDownLatch slowArrived = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        ExecutorService serverPool = Executors.newCachedThreadPool();
        ExecutorService clientPool = Executors.newCachedThreadPool();
        try (SSLServerSocket srv =
                (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = srv.getLocalPort();
            startServer(srv, serverPool, accepted, (req, body, out) -> {
                int id = ((body[0] & 0xFF) << 8) | (body[1] & 0xFF);
                if (id == 0x1111) {
                    slowArrived.countDown();
                    try {
                        releaseSlow.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                writeSimple(out, 200, "application/dns-message", buildDnsResponse(body), false);
            });
            try (DohClient doh = new DohClient(localTransport(sslCtx))) {
                DnsProviderStore.Provider p = dohProvider("p", "P", port, "/dns-query");
                Future<DotClient.Result> slow = clientPool.submit(() -> doh.query(
                        RoutePath.NORMAL, "wifi:1", p,
                        DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x1111)));
                CoreTestRunner.assertTrue(slowArrived.await(2, TimeUnit.SECONDS), "slow arrived");
                DotClient.Result fast = doh.query(
                        RoutePath.NORMAL, "wifi:1", p,
                        DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x2222));
                CoreTestRunner.assertEquals(0x22, fast.response[0] & 0xFF, "fast completed");
                releaseSlow.countDown();
                CoreTestRunner.assertEquals(0x11, slow.get(2, TimeUnit.SECONDS).response[0] & 0xFF, "slow ok");

                int beforeCell = accepted.get();
                doh.query(RoutePath.CELLULAR, "cellular", p,
                        DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x3333));
                CoreTestRunner.assertEquals(beforeCell + 1, accepted.get(), "cellular opened socket");
                doh.closeCellularConnections();
                doh.query(RoutePath.NORMAL, "wifi:1", p,
                        DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x4444));
                CoreTestRunner.assertEquals(beforeCell + 1, accepted.get(), "wifi socket stayed open");
                doh.query(RoutePath.CELLULAR, "cellular", p,
                        DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x5555));
                CoreTestRunner.assertEquals(beforeCell + 2, accepted.get(), "cellular reopened socket");
            }
        } finally {
            releaseSlow.countDown();
            clientPool.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    private static void testForwarderPerProviderFailureMemory() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger failFirstA = new AtomicInteger(1);
        AtomicInteger plainCalls = new AtomicInteger();
        List<RoutePath> attempts = new ArrayList<>();
        ExecutorService pool = Executors.newCachedThreadPool();
        try (SSLServerSocket srv =
                (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = srv.getLocalPort();
            startServer(srv, pool, accepted, (req, body, out) -> {
                if (req.startsWith("POST /a ") && failFirstA.getAndDecrement() > 0) {
                    writeSimple(out, 500, "text/plain", new byte[0], true);
                } else if (req.startsWith("POST /dead ")) {
                    writeSimple(out, 503, "text/plain", new byte[0], true);
                } else {
                    writeSimple(out, 200, "application/dns-message", buildDnsResponse(body), false);
                }
            });
            DotClient.Transport tracked = new DotClient.Transport() {
                @Override public InetAddress[] resolve(RoutePath path, String host) {
                    throw new AssertionError("IP literal must not invoke resolve");
                }
                @Override public Socket createSocket(RoutePath path) {
                    attempts.add(path);
                    return new Socket();
                }
                @Override public SSLSocketFactory sslSocketFactory() { return sslCtx.getSocketFactory(); }
                @Override public boolean verifyHostname() { return false; }
            };
            DnsForwarder.NetworkOps ops = new DnsForwarder.NetworkOps() {
                @Override public boolean isWifiAvailable() { return true; }
                @Override public boolean isCellularAvailable() { return true; }
                @Override public String currentWifiKey() { return "wifi-test"; }
                @Override public byte[] forwardPlainDns(byte[] query) {
                    plainCalls.incrementAndGet();
                    return query;
                }
            };
            try (DohClient doh = new DohClient(tracked)) {
                DnsForwarder fwd = new DnsForwarder(null, doh, new FailureMemory(), new DnsCache(), ops);
                byte[] q = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x5555);
                DnsProviderStore.Provider pA = dohProvider("a", "Provider A", port, "/a");
                DnsProviderStore.Provider pB = dohProvider("b", "Provider B", port, "/b");
                DnsProviderStore.Provider dead = dohProvider("d", "Provider Dead", port, "/dead");

                byte[] ra = fwd.handleQuery(q, true, pA);
                CoreTestRunner.assertEquals(0, ra[3] & 0x0F, "A succeeded on mobile");
                CoreTestRunner.assertEquals("Provider A via mobile data", fwd.getLastPath(), "A status");
                CoreTestRunner.assertEquals(RoutePath.NORMAL, attempts.get(0), "A tried wifi first");
                CoreTestRunner.assertEquals(RoutePath.CELLULAR, attempts.get(1), "A fell back to mobile");

                attempts.clear();
                byte[] rb = fwd.handleQuery(q, true, pB);
                CoreTestRunner.assertEquals(0, rb[3] & 0x0F, "B succeeded on wifi");
                CoreTestRunner.assertEquals("Provider B via Wi-Fi", fwd.getLastPath(), "B status");
                CoreTestRunner.assertTrue(attempts.size() == 1 && attempts.get(0) == RoutePath.NORMAL,
                        "B unaffected by A failure memory");

                byte[] missing = fwd.handleQuery(q, true, (DnsProviderStore.Provider) null);
                CoreTestRunner.assertEquals(DnsPacket.RCODE_SERVFAIL, missing[3] & 0x0F, "missing -> SERVFAIL");
                CoreTestRunner.assertEquals("Provider missing (SERVFAIL)", fwd.getLastPath(), "missing status");

                byte[] unreachable = fwd.handleQuery(q, true, dead);
                CoreTestRunner.assertEquals(DnsPacket.RCODE_SERVFAIL, unreachable[3] & 0x0F, "dead -> SERVFAIL");
                CoreTestRunner.assertEquals(
                        "Provider Dead could not be reached", fwd.getLastPath(), "dead status");
                CoreTestRunner.assertEquals(0, plainCalls.get(), "never fell back to plain DNS");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testHostileChunkedRepliesFail() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        ExecutorService pool = Executors.newCachedThreadPool();
        try (SSLServerSocket srv =
                (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = srv.getLocalPort();
            startServer(srv, pool, new AtomicInteger(), (req, body, out) -> {
                String hdr = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
                out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                byte[] answer = buildDnsResponse(body);
                if (req.startsWith("POST /overflow ")) {
                    writeChunk(out, answer, 0, answer.length);
                    out.write("7fffffff\r\n".getBytes(StandardCharsets.ISO_8859_1));
                } else {
                    writeChunk(out, answer, 0, answer.length);
                    out.write("0\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    for (int i = 0; i < 5_000; i++) {
                        out.write("X-Pad: 1\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    }
                    out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                }
                out.flush();
            });
            try (DohClient doh = new DohClient(localTransport(sslCtx))) {
                byte[] q = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x0101);
                assertQueryFails(doh, dohProvider("o", "O", port, "/overflow"), q, "chunk size overflow");
                assertQueryFails(doh, dohProvider("t", "T", port, "/trailers"), q, "endless trailers");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testWifiRetriedWhenNoMobileData() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        AtomicInteger failures = new AtomicInteger(1);
        ExecutorService pool = Executors.newCachedThreadPool();
        try (SSLServerSocket srv =
                (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = srv.getLocalPort();
            startServer(srv, pool, new AtomicInteger(), (req, body, out) -> {
                if (failures.getAndDecrement() > 0) {
                    writeSimple(out, 500, "text/plain", new byte[0], true);
                } else {
                    writeSimple(out, 200, "application/dns-message", buildDnsResponse(body), true);
                }
            });
            DnsForwarder.NetworkOps wifiOnly = new DnsForwarder.NetworkOps() {
                @Override public boolean isWifiAvailable() { return true; }
                @Override public boolean isCellularAvailable() { return false; }
                @Override public String currentWifiKey() { return "wifi-only"; }
                @Override public byte[] forwardPlainDns(byte[] query) {
                    throw new AssertionError("never plain DNS");
                }
            };
            try (DohClient doh = new DohClient(localTransport(sslCtx))) {
                DnsForwarder fwd =
                        new DnsForwarder(null, doh, new FailureMemory(), new DnsCache(), wifiOnly);
                DnsProviderStore.Provider p = dohProvider("w", "W", port, "/dns-query");
                byte[] q = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x0202);
                CoreTestRunner.assertEquals(
                        DnsPacket.RCODE_SERVFAIL, fwd.handleQuery(q, true, p)[3] & 0x0F, "first fails");
                CoreTestRunner.assertEquals(0, fwd.handleQuery(q, true, p)[3] & 0x0F,
                        "Wi-Fi is tried again when there is no mobile data to use instead");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private interface Handler {
        void handle(String requestHeader, byte[] body, OutputStream out) throws IOException;
    }

    private static void startServer(
            SSLServerSocket srv, ExecutorService pool, AtomicInteger accepted, Handler handler) {
        Thread t = new Thread(() -> {
            while (!srv.isClosed()) {
                try {
                    Socket s = srv.accept();
                    accepted.incrementAndGet();
                    pool.submit(() -> serveConn(s, handler));
                } catch (IOException ignored) {
                }
            }
        }, "doh-test-accept");
        t.setDaemon(true);
        t.start();
    }

    private static void serveConn(Socket s, Handler handler) {
        try (Socket sock = s) {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            while (true) {
                String hdr = readHeaders(in);
                if (hdr == null) {
                    return;
                }
                int cl = parseContentLength(hdr);
                byte[] body = new byte[cl];
                int off = 0;
                while (off < cl) {
                    int n = in.read(body, off, cl - off);
                    if (n < 0) {
                        return;
                    }
                    off += n;
                }
                handler.handle(hdr, body, out);
            }
        } catch (IOException ignored) {
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                return null;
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
                return buf.toString(StandardCharsets.ISO_8859_1.name());
            }
        }
    }

    private static int parseContentLength(String hdr) {
        for (String line : hdr.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                return Integer.parseInt(line.substring(15).trim());
            }
        }
        return 0;
    }

    private static void writeSimple(
            OutputStream out, int code, String type, byte[] body, boolean close) throws IOException {
        String hdr = "HTTP/1.1 " + code + " OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: " + (close ? "close" : "keep-alive") + "\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void writeChunked(OutputStream out, byte[] body) throws IOException {
        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/dns-message\r\n"
                + "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
        int mid = body.length / 2;
        writeChunk(out, body, 0, mid);
        writeChunk(out, body, mid, body.length - mid);
        out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void writeChunk(OutputStream out, byte[] body, int off, int len)
            throws IOException {
        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(body, off, len);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void assertQueryFails(
            DohClient doh, DnsProviderStore.Provider p, byte[] q, String label) {
        try {
            doh.query(RoutePath.NORMAL, "wifi:1", p, q);
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Expected IOException for: " + label);
    }

    private static DnsProviderStore.Provider dohProvider(
            String id, String name, int port, String path) {
        return new DnsProviderStore.Provider(
                id, name, DnsProviderStore.parseAddress("https://127.0.0.1:" + port + path), false);
    }

    private static DotClient.Transport localTransport(SSLContext sslCtx) {
        return new DotClient.Transport() {
            @Override public InetAddress[] resolve(RoutePath path, String host) throws IOException {
                return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
            }
            @Override public Socket createSocket(RoutePath path) { return new Socket(); }
            @Override public SSLSocketFactory sslSocketFactory() { return sslCtx.getSocketFactory(); }
            @Override public boolean verifyHostname() { return false; }
        };
    }

    private static byte[] buildDnsResponse(byte[] q) {
        byte[] resp = new byte[q.length + 16];
        System.arraycopy(q, 0, resp, 0, q.length);
        resp[2] = (byte) 0x81;
        resp[3] = (byte) 0x80;
        resp[7] = 1;
        int p = q.length;
        resp[p++] = (byte) 0xC0;
        resp[p++] = 12;
        resp[p++] = 0;
        resp[p++] = 1;
        resp[p++] = 0;
        resp[p++] = 1;
        resp[p + 3] = 60;
        resp[p + 5] = 4;
        resp[p + 6] = 93;
        resp[p + 7] = (byte) 184;
        resp[p + 8] = (byte) 216;
        resp[p + 9] = 34;
        return resp;
    }

    private static SSLContext loadTestSslContext() throws Exception {
        String ksPath = System.getProperty("phonelane.test.keystore");
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(ksPath)) {
            ks.load(fis, "testpass".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "testpass".toCharArray());
        TrustManager[] trustAll = new TrustManager[] {
            new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
            }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), trustAll, null);
        return ctx;
    }
}
