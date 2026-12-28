package com.pulkit.phonelane.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** JVM stress, fuzz, concurrency, half-close, rollover, and leak tests for PhoneLane core. */
public final class StressTests {
    private static final String TOKEN = "stress-token-123456";

    private StressTests() {}

    public static void runAll() throws Exception {
        testDnsParserFuzzAndBugs();
        testClientHelloFuzzAndFragmentation();
        testHttpParserFuzzAndBugs();
        testIpPacketFuzzAndBugs();
        testConcurrentProxySessions();
        testConcurrentTcpForwarderSessions();
        testProxyHalfCloses();
        testTcpAbruptResetWildAckAndRejectedExec();
        testLimitsRolloverAndCorruptedState();
        testSocketAndResourceLeakCycles();
    }

    private static void testDnsParserFuzzAndBugs() {
        CoreTestRunner.assertTrue(DnsPacket.parseQuery(null) == null, "null dns");
        CoreTestRunner.assertTrue(DnsPacket.parseQuery(new byte[11]) == null, "short dns");

        byte[] hdr = StressTestSupport.makeDnsHeader(0x1111, 1);
        byte[] badLabel = StressTestSupport.concat(hdr, new byte[] {0x45, 'a', 'b', 'c', 0, 0, 1, 0, 1});
        CoreTestRunner.assertTrue(DnsPacket.parseQuery(badLabel) == null, "reserved label bits rejected");
        byte[] fwdPtr = StressTestSupport.concat(hdr, new byte[] {(byte) 0xC0, 14, 0, 1, 0, 1});
        CoreTestRunner.assertTrue(DnsPacket.parseQuery(fwdPtr) == null, "forward pointer rejected");
        byte[] hdrPtr = StressTestSupport.concat(hdr, new byte[] {(byte) 0xC0, 4, 0, 1, 0, 1});
        CoreTestRunner.assertTrue(DnsPacket.parseQuery(hdrPtr) == null, "header pointer rejected");

        byte[] twoQ = StressTestSupport.concat(
                StressTestSupport.makeDnsHeader(0x2222, 2),
                new byte[] {1, 'a', 0, 0, 1, 0, 1, 1, 'b', 0, 0, 1, 0, 1});
        byte[] sf = DnsPacket.buildServfail(twoQ);
        CoreTestRunner.assertEquals(1, ((sf[4] & 0xFF) << 8) | (sf[5] & 0xFF), "servfail qdcount == 1");

        Random rnd = new Random(42);
        for (int i = 0; i < 2000; i++) {
            byte[] buf = new byte[rnd.nextInt(512)];
            rnd.nextBytes(buf);
            DnsPacket.parseQuery(buf);
            DnsPacket.buildServfail(buf);
            DnsPacket.extractARecords(buf);
        }
    }

    private static void testClientHelloFuzzAndFragmentation() {
        CoreTestRunner.assertEquals(ClientHello.Status.NOT_HELLO, ClientHello.parse(null).status, "null hello");
        byte[] body = new byte[1000];
        body[0] = 1;
        body[2] = (byte) (996 >>> 8);
        body[3] = (byte) (996 & 0xFF);
        byte[] fragmented = new byte[body.length * 6];
        for (int i = 0; i < body.length; i++) {
            int off = i * 6;
            fragmented[off] = 22;
            fragmented[off + 1] = 3;
            fragmented[off + 2] = 3;
            fragmented[off + 4] = 1;
            fragmented[off + 5] = body[i];
        }
        CoreTestRunner.assertEquals(
                ClientHello.Status.COMPLETE, ClientHello.parse(fragmented).status, "1-byte record hello");

        byte[] hugeHs = {22, 3, 1, 0, 10, 1, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0, 0, 0, 0, 0, 0};
        CoreTestRunner.assertEquals(ClientHello.Status.NOT_HELLO, ClientHello.parse(hugeHs).status, "oversized hs");
        byte[] hugeRec = {22, 3, 1, 0x45, 0, 1, 0, 0, 0};
        CoreTestRunner.assertEquals(ClientHello.Status.NOT_HELLO, ClientHello.parse(hugeRec).status, "oversized rec");

        Random rnd = new Random(43);
        for (int i = 0; i < 2000; i++) {
            byte[] buf = new byte[rnd.nextInt(300)];
            rnd.nextBytes(buf);
            ClientHello.parse(buf);
        }
    }

    private static void testHttpParserFuzzAndBugs() {
        CoreTestRunner.assertTrue(HttpMessages.parseConnectTarget("[]:443") == null, "empty ipv6 host");
        CoreTestRunner.assertTrue(HttpMessages.parseConnectTarget("bad host:443") == null, "space in host");
        StressTestSupport.assertReadThrows("GET /status HTTP/1.1\r\nHost: a");
        StressTestSupport.assertReadThrows("GET http://example.com/ HTTP/1.1\nEvil: 1\r\n\r\n");
        StressTestSupport.assertReadThrows("GET / HTTP/1.1\r\nX-A: " + "a".repeat(17000) + "\r\n\r\n");

        Random rnd = new Random(44);
        for (int i = 0; i < 1000; i++) {
            byte[] buf = new byte[rnd.nextInt(400)];
            rnd.nextBytes(buf);
            try {
                HttpMessages.readRequest(new ByteArrayInputStream(buf));
            } catch (IOException ignored) {
            }
            HttpMessages.parseConfigRequest(new String(buf, StandardCharsets.ISO_8859_1));
        }
    }

    private static void testIpPacketFuzzAndBugs() {
        CoreTestRunner.assertTrue(IpPacket.parse(null, 0) == null, "null ip");
        CoreTestRunner.assertTrue(IpPacket.parse(new byte[20], 25) == null, "len > buf");

        IpPacket.FlowKey flow = new IpPacket.FlowKey(0x0A4D0001, 0x0A4D0002, 1234, 53);
        byte[] pkt = IpPacket.buildUdp(flow, new byte[] {1, 2, 3});
        pkt[6] = 0x40;
        CoreTestRunner.assertTrue(IpPacket.parse(pkt, pkt.length) != null, "DF packet parses");
        pkt[6] = 0x20;
        CoreTestRunner.assertTrue(IpPacket.parse(pkt, pkt.length) == null, "MF fragment rejected");
        pkt[6] = 0x00;
        pkt[7] = 0x01;
        CoreTestRunner.assertTrue(IpPacket.parse(pkt, pkt.length) == null, "offset fragment rejected");

        StressTestSupport.assertIae(() -> IpPacket.buildUdp(flow, new byte[65510]), "oversized udp");
        StressTestSupport.assertIae(() -> IpPacket.buildTcp(flow, 0, 0, 0, 0, new byte[65500]), "oversized tcp");
        StressTestSupport.assertIae(() -> IpPacket.ipv4ToInt("1.2.3.4."), "trailing dot ipv4");
        StressTestSupport.assertIae(() -> IpPacket.ipv4ToInt("+1.2.3.4"), "plus sign ipv4");
        StressTestSupport.assertIae(() -> IpPacket.ipv4ToInt(null), "null ipv4");

        Random rnd = new Random(45);
        for (int i = 0; i < 2000; i++) {
            byte[] buf = new byte[rnd.nextInt(256)];
            rnd.nextBytes(buf);
            IpPacket.parse(buf, buf.length);
        }
    }

    private static void testConcurrentProxySessions() throws Exception {
        final int sessions = 150;
        ExecutorService serverPool = Executors.newCachedThreadPool();
        ExecutorService clientPool = Executors.newFixedThreadPool(50);
        try (ServerSocket echo = new ServerSocket(0, 256)) {
            StressTestSupport.startMultiEcho(echo, serverPool);
            int echoPort = echo.getLocalPort();
            ProxyConfig config = new ProxyConfig(0);
            config.setPairing("127.0.0.1", TOKEN);
            CoreTestRunner.FakeBackend backend = new CoreTestRunner.FakeBackend(InetAddress.getByName("127.0.0.1"));
            try (ProxyServer server = new ProxyServer(config, backend, addr -> false, p -> p == echoPort)) {
                int proxyPort = server.start();
                String auth = Base64.getEncoder().encodeToString(("phonelane:" + TOKEN).getBytes(StandardCharsets.UTF_8));
                List<Future<String>> results = new ArrayList<>();
                for (int i = 0; i < sessions; i++) {
                    int idx = i;
                    results.add(clientPool.submit(() -> CoreTestRunner.sendConnectEcho(
                            proxyPort, "api.anthropic.com", echoPort, auth, "m" + idx + "\n")));
                }
                for (int i = 0; i < sessions; i++) {
                    String reply = results.get(i).get(10, TimeUnit.SECONDS);
                    CoreTestRunner.assertTrue(reply.contains("echo:m" + i), "concurrent reply " + i);
                }
                StressTestSupport.awaitZeroActive(config);
                CoreTestRunner.assertEquals(0, config.getActiveConnections(), "proxy active connections drained");
            }
        } finally {
            clientPool.shutdownNow();
            serverPool.shutdownNow();
        }
    }

    private static void testConcurrentTcpForwarderSessions() throws Exception {
        final int count = 150;
        ExecutorService pool = Executors.newCachedThreadPool();
        BlockingQueue<byte[]> tunOut = new LinkedBlockingQueue<>();
        List<Socket> created = new CopyOnWriteArrayList<>();
        try (ServerSocket echo = new ServerSocket(0, 256)) {
            StressTestSupport.startMultiEcho(echo, pool);
            int port = echo.getLocalPort();
            TcpForwarder.NetworkOps ops = StressTestSupport.simpleTcpOps(created, false);
            try (TcpForwarder tcp = new TcpForwarder(
                    tunOut::offer, ops, new FailureMemory(), new DnsCache(), pool)) {
                int srcIp = IpPacket.ipv4ToInt("10.77.0.1");
                int dstIp = IpPacket.ipv4ToInt("127.0.0.1");
                for (int i = 0; i < count; i++) {
                    byte[] syn = IpPacket.buildTcp(
                            new IpPacket.FlowKey(srcIp, dstIp, 30000 + i, port), 100L, 0L, IpPacket.TCP_SYN, 65535, null);
                    tcp.handlePacket(IpPacket.parse(syn, syn.length), syn);
                }
                CoreTestRunner.assertEquals(count, driveConcurrentFlows(tcp, tunOut, count), "all 150 TCP handshakes");
            }
            for (Socket s : created) {
                StressTestSupport.awaitClosed(s);
                CoreTestRunner.assertTrue(s.isClosed(), "concurrent tcp socket closed");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static int driveConcurrentFlows(TcpForwarder tcp, BlockingQueue<byte[]> tunOut, int expected)
            throws InterruptedException {
        int synAcks = 0;
        long deadline = System.currentTimeMillis() + 10_000L;
        while (synAcks < expected && System.currentTimeMillis() < deadline) {
            byte[] raw = tunOut.poll(100, TimeUnit.MILLISECONDS);
            IpPacket.Parsed p = raw == null ? null : IpPacket.parse(raw, raw.length);
            if (p != null && (p.tcpFlags & IpPacket.TCP_SYN) != 0) {
                synAcks++;
                long ackSeq = (p.tcpSeq + 1L) & 0xFFFFFFFFL;
                byte[] fin = IpPacket.buildTcp(
                        p.flow.reversed(), 101L, ackSeq, IpPacket.TCP_FIN | IpPacket.TCP_ACK, 65535, null);
                tcp.handlePacket(IpPacket.parse(fin, fin.length), fin);
            }
        }
        return synAcks;
    }

    private static void testProxyHalfCloses() throws Exception {
        ProxyConfig config = new ProxyConfig(0);
        config.setLaptops(Collections.singletonList(
                new PairedLaptop("id-1", "127.0.0.1", 8766, TOKEN, "Mac", true)));
        CoreTestRunner.FakeBackend backend = new CoreTestRunner.FakeBackend(InetAddress.getByName("127.0.0.1"));
        String auth = Base64.getEncoder().encodeToString(("phonelane:" + TOKEN).getBytes(StandardCharsets.UTF_8));
        try (ServerSocket srv = new ServerSocket(0)) {
            int srvPort = srv.getLocalPort();
            Thread srvThread = StressTestSupport.startHalfCloseServer(srv);
            try (ProxyServer proxy = new ProxyServer(config, backend, addr -> false, p -> p == srvPort)) {
                int proxyPort = proxy.start();
                long t0 = System.nanoTime();
                try (Socket c = new Socket("127.0.0.1", proxyPort)) {
                    c.setSoTimeout(3000);
                    StressTestSupport.sendConnectHeaders(c, srvPort, auth, "");
                    String resp = StressTestSupport.readAll(c.getInputStream());
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);
                    CoreTestRunner.assertTrue(resp.contains("fast-eof"), "received server half-close reply");
                    CoreTestRunner.assertTrue(elapsedMs < 1200L, "half-close avoided 2s stall: " + elapsedMs + "ms");
                }
                try (Socket c = new Socket("127.0.0.1", proxyPort)) {
                    c.setSoTimeout(3000);
                    StressTestSupport.sendConnectHeaders(c, srvPort, auth, "ping\n");
                    c.shutdownOutput();
                    String reply = StressTestSupport.readAll(c.getInputStream());
                    CoreTestRunner.assertTrue(reply.contains("after-client-fin"), "client FIN");
                }
            }
            srvThread.join(1000);
        }
    }

    private static void testTcpAbruptResetWildAckAndRejectedExec() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        BlockingQueue<byte[]> tunOut = new LinkedBlockingQueue<>();
        List<Socket> created = new CopyOnWriteArrayList<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch allow = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            StressTestSupport.startMultiEcho(server, pool);
            TcpForwarder.NetworkOps ops = StressTestSupport.gatedTcpOps(created, entered, allow);
            try (TcpForwarder tcp = new TcpForwarder(tunOut::offer, ops, new FailureMemory(), new DnsCache(), pool)) {
                byte[] synRst = IpPacket.buildTcp(
                        new IpPacket.FlowKey(1, 2, 10, 443), 1L, 0L, IpPacket.TCP_SYN | IpPacket.TCP_RST, 65535, null);
                tcp.handlePacket(IpPacket.parse(synRst, synRst.length), synRst);
                CoreTestRunner.assertTrue(tunOut.isEmpty(), "SYN|RST ignored");

                IpPacket.FlowKey flow = new IpPacket.FlowKey(
                        IpPacket.ipv4ToInt("10.77.0.1"), IpPacket.ipv4ToInt("127.0.0.1"), 45001, port);
                byte[] syn = IpPacket.buildTcp(flow, 10L, 0L, IpPacket.TCP_SYN, 65535, null);
                tcp.handlePacket(IpPacket.parse(syn, syn.length), syn);
                CoreTestRunner.assertTrue(entered.await(2, TimeUnit.SECONDS), "connect started");
                byte[] rst = IpPacket.buildTcp(flow, 11L, 0L, IpPacket.TCP_RST, 0, null);
                tcp.handlePacket(IpPacket.parse(rst, rst.length), rst);
                allow.countDown();
                StressTestSupport.awaitClosed(created.get(0));
                CoreTestRunner.assertTrue(created.get(0).isClosed(), "outbound socket closed after RST");
            }
            verifyWildAckAndRejectedExec(port, tunOut);
        } finally {
            allow.countDown();
            pool.shutdownNow();
        }
    }

    private static void verifyWildAckAndRejectedExec(int port, BlockingQueue<byte[]> tunOut) throws Exception {
        ExecutorService deadPool = Executors.newSingleThreadExecutor();
        deadPool.shutdownNow();
        List<Socket> socks = new CopyOnWriteArrayList<>();
        List<DatagramSocket> dgrams = new CopyOnWriteArrayList<>();
        try (TcpForwarder tcpDead = new TcpForwarder(
                tunOut::offer, StressTestSupport.simpleTcpOps(socks, false),
                new FailureMemory(), new DnsCache(), deadPool);
                UdpNatForwarder udpDead = new UdpNatForwarder(
                        p -> {}, StressTestSupport.simpleUdpOps(dgrams), deadPool)) {
            IpPacket.FlowKey f = new IpPacket.FlowKey(
                    IpPacket.ipv4ToInt("10.77.0.1"), IpPacket.ipv4ToInt("127.0.0.1"), 45002, port);
            byte[] syn = IpPacket.buildTcp(f, 10L, 0L, IpPacket.TCP_SYN, 65535, null);
            tcpDead.handlePacket(IpPacket.parse(syn, syn.length), syn);
            byte[] udp = IpPacket.buildUdp(f, new byte[] {1, 2});
            udpDead.handlePacket(IpPacket.parse(udp, udp.length), udp);
            CoreTestRunner.assertTrue(dgrams.isEmpty() || dgrams.get(0).isClosed(), "udp socket closed on reject");
        }
        TcpSession session = new TcpSession(new IpPacket.FlowKey(1, 2, 3, 4), 10L, 65535, "pkg", false);
        session.unacked.addLast(new TcpSession.UnackedSegment(1000L, IpPacket.TCP_SYN | IpPacket.TCP_ACK, null, 0L));
        session.serverSeq = 1001L;
        synchronized (session.lock) {
            session.ackUpTo(5000L);
        }
        CoreTestRunner.assertEquals(1, session.unacked.size(), "wild future ACK must not drop unacked segment");
    }

    private static void testLimitsRolloverAndCorruptedState() {
        PairedLaptop friend = new PairedLaptop("f1", "10.0.0.2", 8766, "tok", "Friend", false);
        CoreTestRunner.assertTrue(!LaptopStore.isFriendLimitReached(friend, Long.MAX_VALUE), "friend limit no overflow");
        ProxyConfig cfg = new ProxyConfig(0);
        cfg.setFriendLimitMb(Long.MAX_VALUE);
        String statusJson = HttpMessages.formatStatusJson(cfg, new CoreTestRunner.FakeBackend(null), friend);
        CoreTestRunner.assertTrue(!statusJson.contains("\"laptopLimitBytes\":-"), "status limitBytes non-negative");

        List<PairedLaptop> parsed = LaptopStore.fromJson(
                "[{\"ip\":\"1.2.3.4\",\"token\":\"abc12345\",\"port\":999999999999,\"bytesToday\":-50},"
                        + "{\"ip\":\"1.2.3.5\",\"token\":\"\"},{\"broken");
        CoreTestRunner.assertEquals(1, parsed.size(), "corrupted laptop json recovers valid entry");
        CoreTestRunner.assertEquals(8766, parsed.get(0).getPort(), "invalid port falls back to 8766");
        CoreTestRunner.assertEquals(0L, parsed.get(0).getBytesToday(), "negative bytes clamped to 0");

        String hugeJson = "{\"month\":\"2026-12\",\"dnsMobile\":0,\"otherWifi\":0,\"otherMobile\":0,"
                + "\"apps\":[{\"pkg\":\"a\",\"w\":0,\"m\":" + Long.MAX_VALUE + "},{\"pkg\":\"b\",\"w\":0,\"m\":1000}]}";
        MonthlyUsageStore huge = MonthlyUsageStore.fromJson(hugeJson, "2026-12");
        CoreTestRunner.assertEquals(Long.MAX_VALUE, huge.getTotalMobileBytes(), "saturating sum avoids wrap");
        CoreTestRunner.assertTrue(
                VpnLifecyclePolicy.isMonthlyLimitReached(huge.getTotalMobileBytes(), 100L), "limit enforced");
        CoreTestRunner.assertTrue(!huge.rolloverIfNeeded(""), "empty month does not wipe usage");
        CoreTestRunner.assertEquals(Long.MAX_VALUE, huge.getTotalMobileBytes(), "usage preserved");
        CoreTestRunner.assertTrue(huge.rolloverIfNeeded("2027-01"), "valid month rolls over");
        CoreTestRunner.assertEquals(0L, huge.getTotalMobileBytes(), "rolled over to 0");
    }

    private static void testSocketAndResourceLeakCycles() throws Exception {
        for (int cycle = 0; cycle < 5; cycle++) {
            ExecutorService pool = Executors.newCachedThreadPool();
            List<Socket> tcpSocks = new CopyOnWriteArrayList<>();
            List<DatagramSocket> udpSocks = new CopyOnWriteArrayList<>();
            try (ServerSocket echo = new ServerSocket(0)) {
                StressTestSupport.startMultiEcho(echo, pool);
                int port = echo.getLocalPort();
                try (TcpForwarder tcp = new TcpForwarder(
                        p -> {}, StressTestSupport.simpleTcpOps(tcpSocks, false),
                        new FailureMemory(), new DnsCache(), pool);
                        UdpNatForwarder udp = new UdpNatForwarder(
                                p -> {}, StressTestSupport.simpleUdpOps(udpSocks), pool)) {
                    int src = IpPacket.ipv4ToInt("10.77.0.1");
                    int dst = IpPacket.ipv4ToInt("127.0.0.1");
                    for (int i = 0; i < 20; i++) {
                        IpPacket.FlowKey f = new IpPacket.FlowKey(src, dst, 50000 + i, port);
                        byte[] syn = IpPacket.buildTcp(f, 1L, 0L, IpPacket.TCP_SYN, 65535, null);
                        tcp.handlePacket(IpPacket.parse(syn, syn.length), syn);
                        byte[] u = IpPacket.buildUdp(f, new byte[] {1, 2, 3});
                        udp.handlePacket(IpPacket.parse(u, u.length), u);
                    }
                    Thread.sleep(50);
                }
                pool.shutdownNow();
                pool.awaitTermination(2, TimeUnit.SECONDS);
                for (Socket s : tcpSocks) {
                    StressTestSupport.awaitClosed(s);
                    CoreTestRunner.assertTrue(s.isClosed(), "cycle tcp socket closed");
                }
                for (DatagramSocket d : udpSocks) {
                    CoreTestRunner.assertTrue(d.isClosed(), "cycle udp socket closed");
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
