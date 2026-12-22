package com.pulkit.phonelane.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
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

/** JVM concurrency and pool-cap tests for DotClient. */
public final class DotClientTests {
    private DotClientTests() {}

    public static void runAll() throws Exception {
        testConcurrentQueriesWhenOneStalled();
        testIdlePoolCapPerKey();
    }

    private static void testConcurrentQueriesWhenOneStalled() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        ExecutorService serverPool = Executors.newCachedThreadPool();
        ExecutorService clientPool = Executors.newCachedThreadPool();

        try (SSLServerSocket server = (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = server.getLocalPort();
            Thread acceptThread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        serverPool.submit(() -> handleDotConn(s, slowStarted, releaseSlow));
                    } catch (IOException ignored) {
                    }
                }
            }, "dot-concurrent-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();

            try (DotClient dot = new DotClient(localTransport(sslCtx, port))) {
                byte[] slowQuery = buildDnsQuery(0x1111);
                byte[] fastQuery = buildDnsQuery(0x2222);

                Future<DotClient.Result> slowFuture = clientPool.submit(() ->
                        dot.query(RoutePath.CELLULAR, "cell", "dns.google", slowQuery));
                CoreTestRunner.assertTrue(
                        slowStarted.await(2, TimeUnit.SECONDS),
                        "First DoT query reached server and stalled");

                Future<DotClient.Result> fastFuture = clientPool.submit(() ->
                        dot.query(RoutePath.CELLULAR, "cell", "dns.google", fastQuery));
                DotClient.Result fastRes = fastFuture.get(1500, TimeUnit.MILLISECONDS);
                CoreTestRunner.assertEquals(0x22, fastRes.response[0] & 0xFF, "Second query ID hi");
                CoreTestRunner.assertEquals(0x22, fastRes.response[1] & 0xFF, "Second query ID lo");

                releaseSlow.countDown();
                DotClient.Result slowRes = slowFuture.get(2, TimeUnit.SECONDS);
                CoreTestRunner.assertEquals(0x11, slowRes.response[0] & 0xFF, "Stalled query completed");
            }
        } finally {
            releaseSlow.countDown();
            clientPool.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    private static void testIdlePoolCapPerKey() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        int totalQueries = DotClient.MAX_IDLE_PER_KEY + 2;
        CountDownLatch wave1Arrived = new CountDownLatch(totalQueries);
        CountDownLatch wave1Release = new CountDownLatch(1);
        // Wave 2 is held too, so no query can finish early and lend its connection to a later one.
        CountDownLatch wave2Arrived = new CountDownLatch(totalQueries);
        CountDownLatch wave2Release = new CountDownLatch(1);
        AtomicInteger connectionsOpened = new AtomicInteger();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        ExecutorService clientPool = Executors.newCachedThreadPool();

        try (SSLServerSocket server = (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = server.getLocalPort();
            Thread acceptThread = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket s = server.accept();
                        connectionsOpened.incrementAndGet();
                        serverPool.submit(() -> handleBarrierConn(
                                s, wave1Arrived, wave1Release, wave2Arrived, wave2Release));
                    } catch (IOException ignored) {
                    }
                }
            }, "dot-cap-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();

            try (DotClient dot = new DotClient(localTransport(sslCtx, port))) {
                List<Future<DotClient.Result>> futures = new ArrayList<>();
                for (int i = 0; i < totalQueries; i++) {
                    int id = 0x3000 + i;
                    futures.add(clientPool.submit(() ->
                            dot.query(RoutePath.CELLULAR, "cell", "dns.google", buildDnsQuery(id))));
                }
                CoreTestRunner.assertTrue(
                        wave1Arrived.await(2, TimeUnit.SECONDS),
                        "All concurrent queries opened separate connections");
                wave1Release.countDown();
                for (Future<DotClient.Result> f : futures) {
                    f.get(2, TimeUnit.SECONDS);
                }

                // Only MAX_IDLE_PER_KEY connections were kept; a second concurrent wave opens (total - MAX_IDLE).
                int afterWave1 = connectionsOpened.get();
                CoreTestRunner.assertEquals(totalQueries, afterWave1, "Wave 1 opened totalQueries connections");

                List<Future<DotClient.Result>> wave2 = new ArrayList<>();
                for (int i = 0; i < totalQueries; i++) {
                    int id = 0x4000 + i;
                    wave2.add(clientPool.submit(() ->
                            dot.query(RoutePath.CELLULAR, "cell", "dns.google", buildDnsQuery(id))));
                }
                CoreTestRunner.assertTrue(
                        wave2Arrived.await(2, TimeUnit.SECONDS), "All wave 2 queries were in flight together");
                wave2Release.countDown();
                for (Future<DotClient.Result> f : wave2) {
                    f.get(2, TimeUnit.SECONDS);
                }
                int excess = totalQueries - DotClient.MAX_IDLE_PER_KEY;
                CoreTestRunner.assertTrue(
                        connectionsOpened.get() >= afterWave1 + excess,
                        "Idle pool capped at MAX_IDLE_PER_KEY (" + DotClient.MAX_IDLE_PER_KEY + ")");
            }
        } finally {
            wave1Release.countDown();
            wave2Release.countDown();
            clientPool.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    private static void handleDotConn(Socket s, CountDownLatch slowStarted, CountDownLatch releaseSlow) {
        try (s) {
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            while (true) {
                int len = in.readUnsignedShort();
                byte[] q = new byte[len];
                in.readFully(q);
                int id = ((q[0] & 0xFF) << 8) | (q[1] & 0xFF);
                if (id == 0x1111) {
                    slowStarted.countDown();
                    releaseSlow.await();
                }
                byte[] resp = buildDnsResponse(q);
                out.writeShort(resp.length);
                out.write(resp);
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
        }
    }

    private static void handleBarrierConn(Socket s, CountDownLatch arrived1, CountDownLatch release1,
            CountDownLatch arrived2, CountDownLatch release2) {
        try (s) {
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            while (true) {
                int len = in.readUnsignedShort();
                byte[] q = new byte[len];
                in.readFully(q);
                boolean wave2 = (q[0] & 0xF0) == 0x40;
                (wave2 ? arrived2 : arrived1).countDown();
                (wave2 ? release2 : release1).await();
                byte[] resp = buildDnsResponse(q);
                out.writeShort(resp.length);
                out.write(resp);
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
        }
    }

    private static DotClient.Transport localTransport(SSLContext sslCtx, int port) {
        return new DotClient.Transport() {
            @Override
            public InetAddress[] resolve(RoutePath path, String host) throws IOException {
                return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
            }

            @Override
            public Socket createSocket(RoutePath path) {
                return new Socket();
            }

            @Override
            public SSLSocketFactory sslSocketFactory() {
                return sslCtx.getSocketFactory();
            }

            @Override
            public int dotPort() {
                return port;
            }

            @Override
            public boolean verifyHostname() {
                return false;
            }
        };
    }

    private static byte[] buildDnsQuery(int id) {
        byte[] out = new byte[29];
        out[0] = (byte) ((id >>> 8) & 0xFF);
        out[1] = (byte) (id & 0xFF);
        out[2] = 0x01;
        out[5] = 0x01;
        out[12] = 7;
        System.arraycopy("example".getBytes(), 0, out, 13, 7);
        out[20] = 3;
        System.arraycopy("com".getBytes(), 0, out, 21, 3);
        out[24] = 0;
        out[26] = 1;
        out[28] = 1;
        return out;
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
