package com.pulkit.phonelane.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Pure Java JVM tests for Phase A (DNS/DoT) and Phase B (TCP/UDP) VPN core. */
public final class VpnCoreTests {
    private VpnCoreTests() {}

    public static void runAll() throws Exception {
        testIpPacketParseBuildAndChecksum();
        testDotFramingAndFallbackMemory();
        testServfailAndNeverUnfiltered();
        testTcpForwarderLoopbackAndDuplicate();
        testTcpFallbackOnWifiFailure();
        testTcpSessionClosesAfterBothFinsAcked();
        testUdpDropsQuicForFallbackApp();
    }

    private static void testIpPacketParseBuildAndChecksum() {
        byte[] dnsQuery = buildDnsQuery("api.anthropic.com", 0x1234);
        int src = IpPacket.ipv4ToInt("10.77.0.1");
        int dst = IpPacket.ipv4ToInt("10.77.0.2");
        byte[] udpPkt = IpPacket.buildUdp(new IpPacket.FlowKey(src, dst, 51234, 53), dnsQuery);

        CoreTestRunner.assertEquals(0, IpPacket.checksum(udpPkt, 0, 20), "IPv4 header checksum valid");
        int udpSum = IpPacket.transportChecksum(src, dst, IpPacket.PROTO_UDP, udpPkt, 20, udpPkt.length - 20);
        CoreTestRunner.assertEquals(0, udpSum, "UDP checksum valid");

        IpPacket.Parsed parsed = IpPacket.parse(udpPkt, udpPkt.length);
        CoreTestRunner.assertTrue(parsed != null, "Parsed UDP packet");
        CoreTestRunner.assertEquals(IpPacket.PROTO_UDP, parsed.protocol, "UDP proto");
        CoreTestRunner.assertEquals(53, parsed.flow.dstPort, "DNS port");

        DnsPacket.QueryInfo q = DnsPacket.parseQuery(parsed.copyPayload(udpPkt));
        CoreTestRunner.assertTrue(q != null, "Parsed DNS query");
        CoreTestRunner.assertEquals(0x1234, q.id, "DNS ID");
        CoreTestRunner.assertEquals("api.anthropic.com", q.qname, "DNS QNAME");
    }

    private static void testDotFramingAndFallbackMemory() throws Exception {
        SSLContext sslCtx = loadTestSslContext();
        SSLServerSocketFactory ssf = sslCtx.getServerSocketFactory();
        try (SSLServerSocket dotServer = (SSLServerSocket) ssf.createServerSocket(0)) {
            int port = dotServer.getLocalPort();
            Thread serverThread = startFakeDotServer(dotServer);
            AtomicLong now = new AtomicLong(1_000_000L);
            FailureMemory mem = new FailureMemory(FailureMemory.DEFAULT_TTL_MS, now::get);
            DnsCache cache = new DnsCache(now::get);
            List<RoutePath> attempts = new ArrayList<>();

            DotClient.Transport transport = new DotClient.Transport() {
                @Override
                public InetAddress[] resolve(RoutePath path, String host) throws IOException {
                    attempts.add(path);
                    return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                }

                @Override
                public Socket createSocket(RoutePath path) throws IOException {
                    if (path == RoutePath.NORMAL) {
                        throw new IOException("Wi-Fi blocked port 853");
                    }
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

            DnsForwarder.NetworkOps netOps = new DnsForwarder.NetworkOps() {
                @Override
                public boolean isWifiAvailable() {
                    return true;
                }

                @Override
                public boolean isCellularAvailable() {
                    return true;
                }

                @Override
                public String currentWifiKey() {
                    return "campus-wifi";
                }

                @Override
                public byte[] forwardPlainDns(byte[] query) {
                    throw new AssertionError("Must never use plain DNS when Private DNS is on");
                }
            };

            try (DotClient dot = new DotClient(transport, now::get)) {
                DnsForwarder fwd = new DnsForwarder(dot, mem, cache, netOps);
                byte[] query = buildDnsQuery("example.com", 0x4242);

                byte[] resp1 = fwd.handleQuery(query, true, "dns.google");
                CoreTestRunner.assertEquals(0, resp1[3] & 0x0F, "NOERROR over cellular");
                CoreTestRunner.assertEquals(2, attempts.size(), "First query tried Wi-Fi then mobile");
                CoreTestRunner.assertEquals(RoutePath.NORMAL, attempts.get(0), "Wi-Fi first");
                CoreTestRunner.assertEquals(RoutePath.CELLULAR, attempts.get(1), "Mobile second");
                CoreTestRunner.assertTrue(fwd.getCellularBytes() > 0, "Cellular bytes counted");

                attempts.clear();
                byte[] resp2 = fwd.handleQuery(query, true, "dns.google");
                CoreTestRunner.assertEquals(0, resp2[3] & 0x0F, "Second query succeeded");
                CoreTestRunner.assertEquals(0, attempts.size(), "Second query reused pooled cellular TLS connection");
                CoreTestRunner.assertEquals("Mobile data (Private DNS)", fwd.getLastPath(), "Went straight to mobile");

                now.addAndGet(DotClient.IDLE_TIMEOUT_MS + 1_000L);
                dot.closeIdleConnections();
                attempts.clear();
                byte[] resp3 = fwd.handleQuery(query, true, "dns.google");
                CoreTestRunner.assertEquals(0, resp3[3] & 0x0F, "Third query succeeded after idle close");
                CoreTestRunner.assertEquals(1, attempts.size(), "Third query skipped Wi-Fi via 10m memory");
                CoreTestRunner.assertEquals(RoutePath.CELLULAR, attempts.get(0), "Opened fresh mobile connection");

                now.addAndGet(FailureMemory.DEFAULT_TTL_MS + 1L);
                attempts.clear();
                fwd.handleQuery(query, true, "dns.google");
                CoreTestRunner.assertEquals(RoutePath.NORMAL, attempts.get(0), "Wi-Fi retried after 10m");
            }
            dotServer.close();
            serverThread.join(1000);
        }
    }

    private static void testServfailAndNeverUnfiltered() {
        AtomicInteger plainCalls = new AtomicInteger();
        DotClient.Transport failingTransport = new DotClient.Transport() {
            @Override
            public InetAddress[] resolve(RoutePath path, String host) throws IOException {
                throw new IOException("No network");
            }

            @Override
            public Socket createSocket(RoutePath path) throws IOException {
                throw new IOException("No network");
            }
        };
        DnsForwarder.NetworkOps ops = new DnsForwarder.NetworkOps() {
            @Override
            public boolean isWifiAvailable() {
                return true;
            }

            @Override
            public boolean isCellularAvailable() {
                return true;
            }

            @Override
            public String currentWifiKey() {
                return "wifi-1";
            }

            @Override
            public byte[] forwardPlainDns(byte[] query) {
                plainCalls.incrementAndGet();
                return query;
            }
        };
        try (DotClient dot = new DotClient(failingTransport)) {
            DnsForwarder fwd = new DnsForwarder(dot, new FailureMemory(), new DnsCache(), ops);
            byte[] query = buildDnsQuery("blocked.example", 0x5555);
            byte[] resp = fwd.handleQuery(query, true, "dns.google");
            CoreTestRunner.assertEquals(DnsPacket.RCODE_SERVFAIL, resp[3] & 0x0F, "Returns SERVFAIL");
            CoreTestRunner.assertEquals(0, plainCalls.get(), "Never falls back to unfiltered plain DNS");
        }
    }

    private static void testTcpForwarderLoopbackAndDuplicate() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        BlockingQueue<byte[]> tunOut = new LinkedBlockingQueue<>();
        try (ServerSocket echo = new ServerSocket(0)) {
            int echoPort = echo.getLocalPort();
            Thread echoThread = startTcpEcho(echo);
            int clientIp = IpPacket.ipv4ToInt("10.77.0.1");
            int serverIp = IpPacket.ipv4ToInt("127.0.0.1");
            IpPacket.FlowKey flow = new IpPacket.FlowKey(clientIp, serverIp, 40001, echoPort);
            VpnStats stats = new VpnStats();

            TcpForwarder.NetworkOps ops = new TcpForwarder.NetworkOps() {
                @Override
                public boolean isWifiAvailable() {
                    return true;
                }

                @Override
                public boolean isCellularAvailable() {
                    return true;
                }

                @Override
                public String currentWifiKey() {
                    return "home-wifi";
                }

                @Override
                public Socket createSocket(RoutePath path) {
                    return new Socket();
                }

                @Override
                public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                    return new TcpForwarder.AppPolicy("com.example.app", false);
                }

                @Override
                public void recordBytes(String pkg, RoutePath path, long bytes) {
                    stats.record(pkg, path, bytes);
                }
            };

            try (TcpForwarder tcp = new TcpForwarder(
                    tunOut::offer, ops, new FailureMemory(), new DnsCache(), pool)) {
                byte[] syn = IpPacket.buildTcp(flow, 100L, 0L, IpPacket.TCP_SYN, 65535, null);
                tcp.handlePacket(IpPacket.parse(syn, syn.length), syn);

                IpPacket.Parsed synAck = awaitTcpPacket(tunOut, IpPacket.TCP_SYN | IpPacket.TCP_ACK);
                CoreTestRunner.assertTrue(synAck != null, "Received SYN-ACK");
                long serverSeq = (synAck.tcpSeq + 1L) & 0xFFFFFFFFL;

                byte[] payload = "ping\n".getBytes(StandardCharsets.UTF_8);
                byte[] dataPkt = IpPacket.buildTcp(
                        flow, 101L, serverSeq, IpPacket.TCP_PSH | IpPacket.TCP_ACK, 65535, payload);
                tcp.handlePacket(IpPacket.parse(dataPkt, dataPkt.length), dataPkt);
                // Duplicate segment must be acked without duplicating data on socket.
                tcp.handlePacket(IpPacket.parse(dataPkt, dataPkt.length), dataPkt);

                String echoed = awaitTcpPayload(tunOut);
                CoreTestRunner.assertEquals("echo:ping\n", echoed, "Loopback TCP echo without duplicate");
                CoreTestRunner.assertTrue(stats.getWifiBytes("com.example.app") > 0, "Wi-Fi bytes recorded");
            }
            echo.close();
            echoThread.join(1000);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void testTcpFallbackOnWifiFailure() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        BlockingQueue<byte[]> tunOut = new LinkedBlockingQueue<>();
        try (ServerSocket echo = new ServerSocket(0)) {
            int echoPort = echo.getLocalPort();
            Thread echoThread = startTcpEcho(echo);
            int clientIp = IpPacket.ipv4ToInt("10.77.0.1");
            int serverIp = IpPacket.ipv4ToInt("127.0.0.1");
            IpPacket.FlowKey flow = new IpPacket.FlowKey(clientIp, serverIp, 40002, echoPort);
            List<RoutePath> paths = new ArrayList<>();
            FailureMemory mem = new FailureMemory();

            TcpForwarder.NetworkOps ops = new TcpForwarder.NetworkOps() {
                @Override
                public boolean isWifiAvailable() {
                    return true;
                }

                @Override
                public boolean isCellularAvailable() {
                    return true;
                }

                @Override
                public String currentWifiKey() {
                    return "campus-wifi";
                }

                @Override
                public Socket createSocket(RoutePath path) throws IOException {
                    paths.add(path);
                    if (path == RoutePath.NORMAL) {
                        throw new IOException("Wi-Fi reset");
                    }
                    return new Socket();
                }

                @Override
                public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                    return new TcpForwarder.AppPolicy("com.example.fb", true);
                }

                @Override
                public void recordBytes(String pkg, RoutePath path, long bytes) {}
            };

            try (TcpForwarder tcp = new TcpForwarder(
                    tunOut::offer, ops, mem, new DnsCache(), pool)) {
                byte[] syn = IpPacket.buildTcp(flow, 200L, 0L, IpPacket.TCP_SYN, 65535, null);
                tcp.handlePacket(IpPacket.parse(syn, syn.length), syn);
                IpPacket.Parsed synAck = awaitTcpPacket(tunOut, IpPacket.TCP_SYN | IpPacket.TCP_ACK);
                CoreTestRunner.assertTrue(synAck != null, "Fallback TCP SYN-ACK");
                CoreTestRunner.assertEquals(RoutePath.NORMAL, paths.get(0), "Tried Wi-Fi first");
                CoreTestRunner.assertEquals(RoutePath.CELLULAR, paths.get(1), "Fell back to mobile");
                CoreTestRunner.assertTrue(mem.isFailed("campus-wifi", "ip:127.0.0.1"), "10m memory recorded");
            }
            echo.close();
            echoThread.join(1000);
        } finally {
            pool.shutdownNow();
        }
    }

    /** App sends FIN first, remote then closes; the session and socket must close after the final ACK. */
    private static void testTcpSessionClosesAfterBothFinsAcked() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        BlockingQueue<byte[]> tunOut = new LinkedBlockingQueue<>();
        AtomicReference<Socket> outbound = new AtomicReference<>();
        try (ServerSocket server = new ServerSocket(0)) {
            Thread serverThread = new Thread(() -> {
                try (Socket s = server.accept()) {
                    InputStream in = s.getInputStream();
                    while (in.read(new byte[256]) >= 0) {
                        // Read until the app's FIN, then close (try-with-resources).
                    }
                } catch (IOException ignored) {
                }
            }, "tcp-fin-server");
            serverThread.setDaemon(true);
            serverThread.start();
            IpPacket.FlowKey flow = new IpPacket.FlowKey(
                    IpPacket.ipv4ToInt("10.77.0.1"), IpPacket.ipv4ToInt("127.0.0.1"),
                    40003, server.getLocalPort());
            TcpForwarder.NetworkOps ops = new TcpForwarder.NetworkOps() {
                @Override
                public boolean isWifiAvailable() {
                    return true;
                }

                @Override
                public boolean isCellularAvailable() {
                    return true;
                }

                @Override
                public String currentWifiKey() {
                    return "home-wifi";
                }

                @Override
                public Socket createSocket(RoutePath path) {
                    Socket s = new Socket();
                    outbound.set(s);
                    return s;
                }

                @Override
                public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                    return new TcpForwarder.AppPolicy("com.example.app", false);
                }

                @Override
                public void recordBytes(String pkg, RoutePath path, long bytes) {}
            };

            try (TcpForwarder tcp = new TcpForwarder(
                    tunOut::offer, ops, new FailureMemory(), new DnsCache(), pool)) {
                byte[] syn = IpPacket.buildTcp(flow, 100L, 0L, IpPacket.TCP_SYN, 65535, null);
                tcp.handlePacket(IpPacket.parse(syn, syn.length), syn);
                IpPacket.Parsed synAck = awaitTcpPacket(tunOut, IpPacket.TCP_SYN | IpPacket.TCP_ACK);
                CoreTestRunner.assertTrue(synAck != null, "SYN-ACK received");
                long serverSeq = (synAck.tcpSeq + 1L) & 0xFFFFFFFFL;

                byte[] appFin = IpPacket.buildTcp(
                        flow, 101L, serverSeq, IpPacket.TCP_FIN | IpPacket.TCP_ACK, 65535, null);
                tcp.handlePacket(IpPacket.parse(appFin, appFin.length), appFin);
                IpPacket.Parsed serverFin = awaitTcpPacket(tunOut, IpPacket.TCP_FIN | IpPacket.TCP_ACK);
                CoreTestRunner.assertTrue(serverFin != null, "Remote FIN relayed to app");

                long afterAppFin = (101L + 1L) & 0xFFFFFFFFL;
                byte[] finalAck = IpPacket.buildTcp(
                        flow, afterAppFin, (serverFin.tcpSeq + 1L) & 0xFFFFFFFFL,
                        IpPacket.TCP_ACK, 65535, null);
                tcp.handlePacket(IpPacket.parse(finalAck, finalAck.length), finalAck);

                Socket sock = outbound.get();
                CoreTestRunner.assertTrue(sock != null, "Outbound socket created");
                CoreTestRunner.assertTrue(awaitSocketClosed(sock), "Socket closed after final ACK");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static boolean awaitSocketClosed(Socket sock) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline && !sock.isClosed()) {
            Thread.sleep(20L);
        }
        return sock.isClosed();
    }

    private static void testUdpDropsQuicForFallbackApp() {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicInteger socketsCreated = new AtomicInteger();
        UdpNatForwarder.NetworkOps ops = new UdpNatForwarder.NetworkOps() {
            @Override
            public DatagramSocket createDatagramSocket() throws IOException {
                socketsCreated.incrementAndGet();
                return new DatagramSocket();
            }

            @Override
            public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey flow) {
                return new TcpForwarder.AppPolicy("com.example.fb", true);
            }

            @Override
            public void recordBytes(String pkg, RoutePath path, long bytes) {}
        };
        try (UdpNatForwarder udp = new UdpNatForwarder(pkt -> {}, ops, pool)) {
            int src = IpPacket.ipv4ToInt("10.77.0.1");
            int dst = IpPacket.ipv4ToInt("93.184.216.34");
            byte[] quic = IpPacket.buildUdp(new IpPacket.FlowKey(src, dst, 50000, 443), new byte[] {1, 2, 3});
            udp.handlePacket(IpPacket.parse(quic, quic.length), quic);
            CoreTestRunner.assertEquals(0, socketsCreated.get(), "UDP/443 dropped for fallback app");
        } finally {
            pool.shutdownNow();
        }
    }

    private static IpPacket.Parsed awaitTcpPacket(BlockingQueue<byte[]> q, int requiredFlags)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            byte[] raw = q.poll(200, TimeUnit.MILLISECONDS);
            if (raw == null) {
                continue;
            }
            IpPacket.Parsed p = IpPacket.parse(raw, raw.length);
            if (p != null && (p.tcpFlags & requiredFlags) == requiredFlags) {
                return p;
            }
        }
        return null;
    }

    private static String awaitTcpPayload(BlockingQueue<byte[]> q) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline) {
            byte[] raw = q.poll(200, TimeUnit.MILLISECONDS);
            if (raw == null) {
                continue;
            }
            IpPacket.Parsed p = IpPacket.parse(raw, raw.length);
            if (p != null && p.payloadLen > 0) {
                return new String(p.copyPayload(raw), StandardCharsets.UTF_8);
            }
        }
        return "";
    }

    private static byte[] buildDnsQuery(String host, int id) {
        String[] labels = host.split("\\.");
        int qnameLen = 1;
        for (String l : labels) {
            qnameLen += 1 + l.length();
        }
        byte[] out = new byte[12 + qnameLen + 4];
        out[0] = (byte) ((id >>> 8) & 0xFF);
        out[1] = (byte) (id & 0xFF);
        out[2] = 0x01;
        out[5] = 0x01;
        int pos = 12;
        for (String l : labels) {
            out[pos++] = (byte) l.length();
            for (int i = 0; i < l.length(); i++) {
                out[pos++] = (byte) l.charAt(i);
            }
        }
        out[pos++] = 0;
        out[pos + 1] = 1;
        out[pos + 3] = 1;
        return out;
    }

    private static Thread startFakeDotServer(SSLServerSocket server) {
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    serveDotSocket(s);
                } catch (IOException ignored) {
                }
            }
        }, "fake-dot-server");
        t.start();
        return t;
    }

    private static void serveDotSocket(Socket s) throws IOException {
        DataInputStream in = new DataInputStream(s.getInputStream());
        DataOutputStream out = new DataOutputStream(s.getOutputStream());
        while (true) {
            int len = in.readUnsignedShort();
            byte[] q = new byte[len];
            in.readFully(q);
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
            out.writeShort(resp.length);
            out.write(resp);
            out.flush();
        }
    }

    private static Thread startTcpEcho(ServerSocket server) {
        Thread t = new Thread(() -> {
            try (Socket s = server.accept()) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n > 0) {
                    String msg = "echo:" + new String(buf, 0, n, StandardCharsets.UTF_8);
                    out.write(msg.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }, "tcp-echo-server");
        t.start();
        return t;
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
