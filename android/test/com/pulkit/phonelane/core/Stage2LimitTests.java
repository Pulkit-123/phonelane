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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** JVM tests for Stage 2 monthly limit cutoff, month rollover, and boot consent checks. */
public final class Stage2LimitTests {
    private Stage2LimitTests() {}

    public static void runAll() throws Exception {
        testTcpCloseCellularSessionsLeavesWifiOpen();
        testDotCloseCellularConnectionsLeavesWifiOpen();
        testRolloverAndLimitEdgeCases();
    }

    private static void testTcpCloseCellularSessionsLeavesWifiOpen() throws Exception {
        ExecutorService exec = Executors.newCachedThreadPool();
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            startAcceptAndHold(server);
            int clientIp = IpPacket.ipv4ToInt("10.77.0.1");
            int dstIp = IpPacket.ipv4ToInt("127.0.0.1");
            IpPacket.FlowKey wifiFlow = new IpPacket.FlowKey(clientIp, dstIp, 41001, port);
            IpPacket.FlowKey cellFlow = new IpPacket.FlowKey(clientIp, dstIp, 41002, port);

            CountDownLatch bothConnected = new CountDownLatch(2);
            AtomicReference<Socket> wifiSock = new AtomicReference<>();
            AtomicReference<Socket> cellSock = new AtomicReference<>();
            List<IpPacket.Parsed> sent = new CopyOnWriteArrayList<>();

            TcpForwarder.NetworkOps ops = createTcpTestOps(
                    wifiFlow, cellFlow, wifiSock, cellSock, bothConnected);
            try (TcpForwarder fwd = new TcpForwarder(
                    pkt -> sent.add(IpPacket.parse(pkt, pkt.length)),
                    ops, new FailureMemory(), new DnsCache(), exec)) {
                byte[] wifiSyn = IpPacket.buildTcp(wifiFlow, 100L, 0L, IpPacket.TCP_SYN, 32768, null);
                byte[] cellSyn = IpPacket.buildTcp(cellFlow, 200L, 0L, IpPacket.TCP_SYN, 32768, null);
                fwd.handlePacket(IpPacket.parse(wifiSyn, wifiSyn.length), wifiSyn);
                fwd.handlePacket(IpPacket.parse(cellSyn, cellSyn.length), cellSyn);
                CoreTestRunner.assertTrue(
                        bothConnected.await(5, TimeUnit.SECONDS), "both sockets opened");
                waitForSynAck(sent, 2);

                fwd.closeCellularSessions();
                CoreTestRunner.assertTrue(cellSock.get().isClosed(), "cellular TCP socket closed");
                CoreTestRunner.assertTrue(!wifiSock.get().isClosed(), "wifi TCP socket stays open");
                CoreTestRunner.assertTrue(
                        hasRstFor(sent, cellFlow.reversed()), "RST sent for cellular flow");
            }
        } finally {
            exec.shutdownNow();
        }
    }

    private static TcpForwarder.NetworkOps createTcpTestOps(
            IpPacket.FlowKey wifiFlow,
            IpPacket.FlowKey cellFlow,
            AtomicReference<Socket> wifiSock,
            AtomicReference<Socket> cellSock,
            CountDownLatch bothConnected) {
        return new TcpForwarder.NetworkOps() {
            @Override public boolean isWifiAvailable() { return false; }
            @Override public boolean isCellularAvailable() { return true; }
            @Override public String currentWifiKey() { return "wifi:none"; }
            @Override public void recordBytes(String pkg, RoutePath path, long bytes) {}

            @Override
            public Socket createSocket(RoutePath path) {
                Socket s = new Socket();
                if (path == RoutePath.CELLULAR) {
                    cellSock.set(s);
                } else {
                    wifiSock.set(s);
                }
                bothConnected.countDown();
                return s;
            }

            @Override
            public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey flow) {
                if (flow.equals(cellFlow)) {
                    return new TcpForwarder.AppPolicy("com.cell.app", true);
                }
                if (flow.equals(wifiFlow)) {
                    return new TcpForwarder.AppPolicy("com.wifi.app", false);
                }
                return new TcpForwarder.AppPolicy("", false);
            }
        };
    }

    private static void testDotCloseCellularConnectionsLeavesWifiOpen() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        ExecutorService serverPool = Executors.newCachedThreadPool();
        AtomicInteger acceptedCount = new AtomicInteger();
        List<Socket> acceptedSockets = new CopyOnWriteArrayList<>();

        try (SSLServerSocket server =
                (SSLServerSocket) sslCtx.getServerSocketFactory().createServerSocket(0)) {
            int port = server.getLocalPort();
            startDotAcceptLoop(server, serverPool, acceptedCount, acceptedSockets);

            try (DotClient dot = new DotClient(localTransport(sslCtx, port))) {
                byte[] q = buildDnsQuery(0x3344);
                DotClient.Result r1 = dot.query(RoutePath.CELLULAR, "cell", "dns.test", q);
                DotClient.Result r2 = dot.query(RoutePath.NORMAL, "wifi:1", "dns.test", q);
                CoreTestRunner.assertEquals(q.length, r1.response.length, "cell DoT response");
                CoreTestRunner.assertEquals(q.length, r2.response.length, "wifi DoT response");
                CoreTestRunner.assertEquals(2, acceptedCount.get(), "two DoT connections opened");

                dot.closeCellularConnections();
                // Wi-Fi query should reuse the pooled Wi-Fi socket (acceptedCount stays 2).
                dot.query(RoutePath.NORMAL, "wifi:1", "dns.test", q);
                CoreTestRunner.assertEquals(2, acceptedCount.get(), "wifi DoT connection reused");

                // Next cellular query must open a fresh socket since the old one was closed.
                dot.query(RoutePath.CELLULAR, "cell", "dns.test", q);
                CoreTestRunner.assertEquals(3, acceptedCount.get(), "new cellular DoT opened");
            }
        } finally {
            for (Socket s : acceptedSockets) {
                try {
                    s.close();
                } catch (IOException ignored) {
                }
            }
            serverPool.shutdownNow();
        }
    }

    private static void testRolloverAndLimitEdgeCases() {
        MonthlyUsageStore store = new MonthlyUsageStore("2026-12");
        store.record("2026-12", "com.a", RoutePath.CELLULAR, 500_000L);
        store.record("2026-12", "", RoutePath.CELLULAR, 100_000L);
        store.recordDnsMobile("2026-12", 50_000L);
        CoreTestRunner.assertEquals(650_000L, store.getTotalMobileBytes(), "december mobile total");

        // Rollover triggered via record() on a new month clears previous app, other, and DNS totals.
        store.record("2027-01", "com.b", RoutePath.NORMAL, 1000L);
        CoreTestRunner.assertEquals("2027-01", store.getMonth(), "rolled month via record");
        CoreTestRunner.assertEquals(0L, store.getTotalMobileBytes(), "rolled mobile cleared");
        CoreTestRunner.assertEquals(0L, store.getAppMobileBytes("com.a"), "rolled app cleared");
        CoreTestRunner.assertEquals(0L, store.getDnsMobileBytes(), "rolled dns cleared");
        CoreTestRunner.assertEquals(1000L, store.getTotalWifiBytes(), "new month wifi recorded");

        // Committed + unflushed bytes crossing the MB limit boundary.
        long committed = 512L * 1024L;
        long unflushed = 512L * 1024L;
        CoreTestRunner.assertTrue(
                !VpnLifecyclePolicy.isMonthlyLimitReached(committed + unflushed - 1, 1L),
                "1 byte below 1 MB limit");
        CoreTestRunner.assertTrue(
                VpnLifecyclePolicy.isMonthlyLimitReached(committed + unflushed, 1L),
                "committed + unflushed hits 1 MB limit");

        // BootReceiver first-run-accepted check matches tile policy.
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.DO_NOTHING,
                VpnLifecyclePolicy.decideOnBoot(true, true, true, false),
                "boot requires firstRunAccepted");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.START_VPN,
                VpnLifecyclePolicy.decideOnBoot(true, true, true, true),
                "boot starts when accepted");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.NOTIFY_NEEDS_CONSENT,
                VpnLifecyclePolicy.decideOnBoot(true, true, false, true),
                "boot notifies when consent missing");
    }

    private static void startAcceptAndHold(ServerSocket server) {
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    s.setSoTimeout(5000);
                } catch (IOException ignored) {
                    break;
                }
            }
        }, "tcp-limit-accept");
        t.setDaemon(true);
        t.start();
    }

    private static void waitForSynAck(List<IpPacket.Parsed> sent, int minCount)
            throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            int synAcks = 0;
            for (IpPacket.Parsed p : sent) {
                if (p != null && (p.tcpFlags & IpPacket.TCP_SYN) != 0) {
                    synAcks++;
                }
            }
            if (synAcks >= minCount) {
                return;
            }
            Thread.sleep(20);
        }
    }

    private static boolean hasRstFor(List<IpPacket.Parsed> sent, IpPacket.FlowKey reverseFlow) {
        for (IpPacket.Parsed p : sent) {
            if (p != null && p.flow.equals(reverseFlow)
                    && (p.tcpFlags & IpPacket.TCP_RST) != 0) {
                return true;
            }
        }
        return false;
    }

    private static void startDotAcceptLoop(
            SSLServerSocket server,
            ExecutorService pool,
            AtomicInteger acceptedCount,
            List<Socket> acceptedSockets) {
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    acceptedSockets.add(s);
                    acceptedCount.incrementAndGet();
                    pool.submit(() -> echoDotFrames(s));
                } catch (IOException ignored) {
                    break;
                }
            }
        }, "dot-limit-accept");
        t.setDaemon(true);
        t.start();
    }

    private static void echoDotFrames(Socket s) {
        try {
            DataInputStream in = new DataInputStream(s.getInputStream());
            DataOutputStream out = new DataOutputStream(s.getOutputStream());
            while (!s.isClosed()) {
                int len = in.readUnsignedShort();
                byte[] buf = new byte[len];
                in.readFully(buf);
                out.writeShort(len);
                out.write(buf);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private static DotClient.Transport localTransport(SSLContext sslCtx, int port) {
        SSLSocketFactory factory = sslCtx.getSocketFactory();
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
                return factory;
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

    private static SSLContext loadTestSslContext() throws Exception {
        String ksPath = System.getProperty("phonelane.test.keystore");
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(ksPath)) {
            ks.load(fis, "testpass".toCharArray());
        }
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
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

    private static byte[] buildDnsQuery(int txId) {
        byte[] q = new byte[17];
        q[0] = (byte) ((txId >> 8) & 0xFF);
        q[1] = (byte) (txId & 0xFF);
        q[2] = 0x01;
        q[5] = 0x01;
        q[12] = 1;
        q[13] = 'a';
        q[14] = 0;
        q[16] = 1;
        return q;
    }
}
