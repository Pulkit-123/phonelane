package com.pulkit.phonelane.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/** Package-private helpers and mock network ops for {@link StressTests}. */
final class StressTestSupport {
    private StressTestSupport() {}

    static TcpForwarder.NetworkOps gatedTcpOps(
            List<Socket> created, CountDownLatch entered, CountDownLatch allow) {
        return new TcpForwarder.NetworkOps() {
            @Override public boolean isWifiAvailable() { return true; }
            @Override public boolean isCellularAvailable() { return false; }
            @Override public String currentWifiKey() { return "w"; }
            @Override public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                return new TcpForwarder.AppPolicy("pkg", false);
            }
            @Override public void recordBytes(String pkg, RoutePath path, long bytes) {}
            @Override public Socket createSocket(RoutePath path) {
                Socket s = new Socket() {
                    @Override public void connect(SocketAddress a, int t) throws IOException {
                        entered.countDown();
                        try { allow.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        super.connect(a, t);
                    }
                };
                created.add(s);
                return s;
            }
        };
    }

    static TcpForwarder.NetworkOps simpleTcpOps(List<Socket> created, boolean fallback) {
        return new TcpForwarder.NetworkOps() {
            @Override public boolean isWifiAvailable() { return true; }
            @Override public boolean isCellularAvailable() { return false; }
            @Override public String currentWifiKey() { return "w"; }
            @Override public void recordBytes(String pkg, RoutePath path, long bytes) {}
            @Override public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                return new TcpForwarder.AppPolicy("com.stress", fallback);
            }
            @Override public Socket createSocket(RoutePath path) {
                Socket s = new Socket();
                created.add(s);
                return s;
            }
        };
    }

    static UdpNatForwarder.NetworkOps simpleUdpOps(List<DatagramSocket> created) {
        return new UdpNatForwarder.NetworkOps() {
            @Override public void recordBytes(String pkg, RoutePath path, long bytes) {}
            @Override public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey f) {
                return new TcpForwarder.AppPolicy("com.stress", false);
            }
            @Override public DatagramSocket createDatagramSocket() throws IOException {
                DatagramSocket s = new DatagramSocket();
                created.add(s);
                return s;
            }
        };
    }

    static void sendConnectHeaders(Socket c, int port, String auth, String body) throws IOException {
        OutputStream out = c.getOutputStream();
        out.write(("CONNECT api.anthropic.com:" + port + " HTTP/1.1\r\nProxy-Authorization: Basic "
                + auth + "\r\n\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    static void startMultiEcho(ServerSocket server, ExecutorService pool) {
        pool.execute(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> handleEchoConn(s));
                } catch (IOException ignored) {
                    break;
                }
            }
        });
    }

    private static void handleEchoConn(Socket s) {
        try (s) {
            byte[] buf = new byte[512];
            int n = s.getInputStream().read(buf);
            if (n > 0) {
                String line = new String(buf, 0, n, StandardCharsets.UTF_8).trim();
                s.getOutputStream().write(("echo:" + line + "\n").getBytes(StandardCharsets.UTF_8));
                s.getOutputStream().flush();
            }
        } catch (IOException ignored) {
        }
    }

    static Thread startHalfCloseServer(ServerSocket srv) {
        Thread t = new Thread(() -> {
            try (Socket s1 = srv.accept()) {
                s1.getOutputStream().write("fast-eof\n".getBytes(StandardCharsets.ISO_8859_1));
                s1.getOutputStream().flush();
            } catch (IOException ignored) {}
            try (Socket s2 = srv.accept()) {
                InputStream in = s2.getInputStream();
                while (in.read(new byte[128]) >= 0) {}
                Thread.sleep(40);
                s2.getOutputStream().write("after-client-fin\n".getBytes(StandardCharsets.ISO_8859_1));
                s2.getOutputStream().flush();
            } catch (IOException | InterruptedException ignored) {}
        }, "stress-half-close");
        t.setDaemon(true);
        t.start();
        return t;
    }

    static byte[] makeDnsHeader(int id, int qdCount) {
        byte[] h = new byte[12];
        h[0] = (byte) (id >>> 8);
        h[1] = (byte) id;
        h[4] = (byte) (qdCount >>> 8);
        h[5] = (byte) qdCount;
        return h;
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static String readAll(InputStream in) throws IOException {
        byte[] buf = new byte[1024];
        StringBuilder sb = new StringBuilder();
        int n;
        while ((n = in.read(buf)) >= 0) {
            sb.append(new String(buf, 0, n, StandardCharsets.ISO_8859_1));
        }
        return sb.toString();
    }

    static void assertReadThrows(String raw) {
        boolean threw = false;
        try {
            HttpMessages.readRequest(new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)));
        } catch (IOException e) {
            threw = true;
        }
        CoreTestRunner.assertTrue(threw, "expected IOException");
    }

    static void awaitZeroActive(ProxyConfig config) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline && config.getActiveConnections() > 0) {
            Thread.sleep(10L);
        }
    }

    static void awaitClosed(Socket s) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2000L;
        while (System.currentTimeMillis() < deadline && !s.isClosed()) {
            Thread.sleep(10L);
        }
    }

    static void assertIae(Runnable r, String msg) {
        boolean threw = false;
        try {
            r.run();
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        CoreTestRunner.assertTrue(threw, msg);
    }
}
