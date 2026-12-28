package com.pulkit.phonelane.core;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Standalone JVM tests for PhoneLane pure Java proxy core. */
public final class CoreTestRunner {
    private static final String TOKEN = "test-secret-token-123";

    private CoreTestRunner() {}

    public static void main(String[] args) throws Exception {
        testRoutingRules();
        testConnectTunnelAndRoutingChoice();
        testAuthRefusalAndPairedIp();
        testPrivateTargetRefusal();
        testCellularUnavailableReturns502();
        testDisallowedPortReturns403();
        testStatusEndpoint();
        testTlsCoreWithKeytoolKeystore();
        testConfigEndpointAndCustomHosts();
        testThemeAndFormatting();
        testReleaseChecker();
        MultiLaptopTests.runAll();
        BugReportTests.runAll();
        VpnCoreTests.runAll();
        DotClientTests.runAll();
        EarlyRetryTests.runAll();
        Stage2Tests.runAll();
        Stage2LimitTests.runAll();
        DnsHostnameTests.runAll();
        DnsProviderStoreTests.runAll();
        DohClientTests.runAll();
        DnsTtlZeroTests.runAll();
        Phase1CoreTests.runAll();
        Phase1StressTests.runAll();
        Phase2CoreTests.runAll();
        StressTests.runAll();
        System.out.println("All Java core tests passed.");
    }

    static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed: " + msg);
        }
    }

    static void assertEquals(Object expected, Object actual, String msg) {
        if (!expected.equals(actual)) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }

    static final class FakeBackend implements NetworkBackend {
        volatile boolean cellularAvailable = true;
        volatile boolean wifiAvailable = true;
        final List<RoutePath> resolvedPaths = new ArrayList<>();
        final InetAddress fixedResolve;

        FakeBackend(InetAddress fixedResolve) {
            this.fixedResolve = fixedResolve;
        }

        @Override
        public boolean isCellularAvailable() {
            return cellularAvailable;
        }

        @Override
        public boolean isWifiAvailable() {
            return wifiAvailable;
        }

        @Override
        public InetAddress[] resolve(RoutePath path, String host) {
            resolvedPaths.add(path);
            return new InetAddress[] {fixedResolve};
        }

        @Override
        public Socket createSocket(RoutePath path) {
            return new Socket();
        }
    }

    private static void testRoutingRules() {
        assertTrue(RoutingRules.isClaudeHost("api.anthropic.com"), "api.anthropic.com");
        assertTrue(RoutingRules.isClaudeHost("claude.ai"), "claude.ai");
        assertTrue(RoutingRules.isClaudeHost("sub.claude.com"), "sub.claude.com");
        assertTrue(RoutingRules.isClaudeHost("a.claudeusercontent.com"), "claudeusercontent");
        assertTrue(!RoutingRules.isClaudeHost("evil-anthropic.com"), "evil-anthropic.com");
        assertTrue(!RoutingRules.isClaudeHost("example.com"), "example.com");
        assertEquals(RoutePath.CELLULAR, RoutingRules.decideRoute("api.anthropic.com", true), "on+claude");
        assertEquals(RoutePath.NORMAL, RoutingRules.decideRoute("api.anthropic.com", false), "off+claude");
        assertEquals(RoutePath.NORMAL, RoutingRules.decideRoute("example.com", true), "on+other");
        assertTrue(RoutingRules.isAllowedPort(443), "443 allowed");
        assertTrue(RoutingRules.isAllowedPort(80), "80 allowed");
        assertTrue(!RoutingRules.isAllowedPort(22), "22 disallowed");
    }

    private static void testConnectTunnelAndRoutingChoice() throws Exception {
        try (ServerSocket echo = new ServerSocket(0)) {
            Thread echoThread = startEchoServer(echo);
            int echoPort = echo.getLocalPort();
            FakeBackend backend = new FakeBackend(InetAddress.getByName("127.0.0.1"));
            ProxyConfig config = new ProxyConfig(0);
            config.setPairing("192.0.2.10", TOKEN);
            config.setRoutingOn(true);

            try (ProxyServer server = new ProxyServer(
                    config, backend, addr -> false, p -> p == echoPort || RoutingRules.isAllowedPort(p))) {
                int proxyPort = server.start();
                String auth = Base64.getEncoder().encodeToString(("phonelane:" + TOKEN).getBytes(StandardCharsets.UTF_8));
                String reply = sendConnectEcho(proxyPort, "api.anthropic.com", echoPort, auth, "ping\n");
                assertTrue(reply.contains("200 Connection Established"), "CONNECT 200");
                assertTrue(reply.contains("echo:ping"), "Echoed payload");
                assertEquals(RoutePath.CELLULAR, backend.resolvedPaths.get(0), "Claude host routed over CELLULAR");

                sendConnectEcho(proxyPort, "example.com", echoPort, auth, "hello\n");
                assertEquals(RoutePath.NORMAL, backend.resolvedPaths.get(1), "Other host routed over NORMAL");
            }
            echoThread.join(1000);
        }
    }

    private static void testAuthRefusalAndPairedIp() throws Exception {
        FakeBackend backend = new FakeBackend(InetAddress.getByName("127.0.0.1"));
        ProxyConfig config = new ProxyConfig(0);
        config.setPairing("127.0.0.1", TOKEN);

        try (ProxyServer server = new ProxyServer(config, backend, addr -> false)) {
            int proxyPort = server.start();
            String resp = sendRaw(proxyPort, "CONNECT api.anthropic.com:443 HTTP/1.1\r\nHost: api.anthropic.com:443\r\n\r\n");
            assertTrue(resp.startsWith("HTTP/1.1 407"), "Missing auth refused even from paired IP: " + resp);

            String badAuth = Base64.getEncoder().encodeToString("phonelane:wrong".getBytes(StandardCharsets.UTF_8));
            String respBad = sendRaw(proxyPort,
                    "CONNECT api.anthropic.com:443 HTTP/1.1\r\nProxy-Authorization: Basic " + badAuth + "\r\n\r\n");
            assertTrue(respBad.startsWith("HTTP/1.1 407"), "Wrong token refused with 407: " + respBad);
        }
    }

    private static String basicAuthHeader() {
        String auth = Base64.getEncoder().encodeToString(("phonelane:" + TOKEN).getBytes(StandardCharsets.UTF_8));
        return "Proxy-Authorization: Basic " + auth + "\r\n";
    }

    private static void testPrivateTargetRefusal() throws Exception {
        FakeBackend backend = new FakeBackend(InetAddress.getByName("127.0.0.1"));
        ProxyConfig config = new ProxyConfig(0);
        config.setPairing("127.0.0.1", TOKEN);

        try (ProxyServer server = new ProxyServer(config, backend, TargetPolicy.DEFAULT)) {
            int proxyPort = server.start();
            String resp = sendRaw(proxyPort,
                    "CONNECT api.anthropic.com:443 HTTP/1.1\r\nHost: api.anthropic.com:443\r\n" + basicAuthHeader() + "\r\n");
            assertTrue(resp.startsWith("HTTP/1.1 403"), "Private/loopback target refused with 403: " + resp);
        }
    }

    private static void testCellularUnavailableReturns502() throws Exception {
        FakeBackend backend = new FakeBackend(InetAddress.getByName("93.184.216.34"));
        backend.cellularAvailable = false;
        ProxyConfig config = new ProxyConfig(0);
        config.setPairing("127.0.0.1", TOKEN);
        config.setRoutingOn(true);

        try (ProxyServer server = new ProxyServer(config, backend, TargetPolicy.DEFAULT)) {
            int proxyPort = server.start();
            String resp = sendRaw(proxyPort,
                    "CONNECT api.anthropic.com:443 HTTP/1.1\r\nHost: api.anthropic.com:443\r\n" + basicAuthHeader() + "\r\n");
            assertTrue(resp.startsWith("HTTP/1.1 502"), "Unavailable cellular returns 502: " + resp);
            assertTrue(backend.resolvedPaths.isEmpty(), "Never fell back to Wi-Fi");
        }
    }

    private static void testDisallowedPortReturns403() throws Exception {
        FakeBackend backend = new FakeBackend(InetAddress.getByName("93.184.216.34"));
        ProxyConfig config = new ProxyConfig(0);
        config.setPairing("127.0.0.1", TOKEN);

        try (ProxyServer server = new ProxyServer(config, backend, TargetPolicy.DEFAULT)) {
            int proxyPort = server.start();
            String resp = sendRaw(proxyPort,
                    "CONNECT example.com:22 HTTP/1.1\r\nHost: example.com:22\r\n" + basicAuthHeader() + "\r\n");
            assertTrue(resp.startsWith("HTTP/1.1 403"), "Port 22 refused with 403: " + resp);
        }
    }

    private static void testStatusEndpoint() throws Exception {
        FakeBackend backend = new FakeBackend(InetAddress.getByName("93.184.216.34"));
        ProxyConfig config = new ProxyConfig(0);
        config.setPairing("192.0.2.10", TOKEN);

        try (ProxyServer server = new ProxyServer(config, backend, TargetPolicy.DEFAULT)) {
            int proxyPort = server.start();
            String unauth = sendRaw(proxyPort, "GET /status HTTP/1.1\r\nHost: localhost\r\n\r\n");
            assertTrue(unauth.startsWith("HTTP/1.1 401"), "Status without token returns 401");

            String ok = sendRaw(proxyPort,
                    "GET /status HTTP/1.1\r\nHost: localhost\r\nX-PhoneLane-Token: " + TOKEN + "\r\n\r\n");
            assertTrue(ok.startsWith("HTTP/1.1 200"), "Status with token returns 200");
            assertTrue(ok.contains("\"routingOn\":true"), "Status JSON contains routingOn");
            assertTrue(ok.contains("\"proxyPort\":0"), "Status JSON contains proxyPort");
        }
    }

    private static void testTlsCoreWithKeytoolKeystore() throws Exception {
        String ksPath = System.getProperty("phonelane.test.keystore");
        assertTrue(ksPath != null && !ksPath.isEmpty(), "phonelane.test.keystore property must be set");

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (FileInputStream fis = new FileInputStream(ksPath)) {
            ks.load(fis, "testpass".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "testpass".toCharArray());

        SSLContext serverCtx = SSLContext.getInstance("TLS");
        serverCtx.init(kmf.getKeyManagers(), null, null);

        TrustManager[] trustAll = new TrustManager[] {
            new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] c, String a) {}
            }
        };
        SSLContext clientCtx = SSLContext.getInstance("TLS");
        clientCtx.init(null, trustAll, null);
        SSLSocketFactory clientFactory = clientCtx.getSocketFactory();

        String expectedFp = HttpMessages.sha256Hex(ks.getCertificate("phonelane").getEncoded());
        String macHex = HttpMessages.hmacSha256Hex(TOKEN, expectedFp + "|8765");
        assertEquals(64, macHex.length(), "HMAC-SHA256 hex length");

        try (ServerSocket echo = new ServerSocket(0)) {
            Thread echoThread = startEchoServer(echo);
            int echoPort = echo.getLocalPort();
            FakeBackend backend = new FakeBackend(InetAddress.getByName("127.0.0.1"));
            ProxyConfig config = new ProxyConfig(0);
            config.setPairing("127.0.0.1", TOKEN);
            AtomicInteger maxActive = new AtomicInteger();

            try (ProxyServer server = new ProxyServer(
                    config,
                    backend,
                    addr -> false,
                    p -> p == echoPort || RoutingRules.isAllowedPort(p),
                    serverCtx.getServerSocketFactory(),
                    count -> maxActive.accumulateAndGet(count, Math::max))) {
                int proxyPort = server.start();

                // Verify TLS /status and certificate fingerprint
                try (SSLSocket s = (SSLSocket) clientFactory.createSocket("127.0.0.1", proxyPort)) {
                    s.setSoTimeout(3000);
                    s.startHandshake();
                    String actualFp = HttpMessages.sha256Hex(s.getSession().getPeerCertificates()[0].getEncoded());
                    assertEquals(expectedFp, actualFp, "TLS peer certificate fingerprint");
                    OutputStream out = s.getOutputStream();
                    out.write(("GET /status HTTP/1.1\r\nHost: localhost\r\nX-PhoneLane-Token: " + TOKEN + "\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    String statusResp = readAll(s.getInputStream());
                    assertTrue(statusResp.startsWith("HTTP/1.1 200"), "TLS /status 200: " + statusResp);
                }

                // Verify TLS CONNECT without auth -> 407
                try (SSLSocket s = (SSLSocket) clientFactory.createSocket("127.0.0.1", proxyPort)) {
                    s.setSoTimeout(3000);
                    OutputStream out = s.getOutputStream();
                    out.write(("CONNECT api.anthropic.com:" + echoPort + " HTTP/1.1\r\nHost: x\r\n\r\n")
                            .getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                    String noAuthResp = readAll(s.getInputStream());
                    assertTrue(noAuthResp.startsWith("HTTP/1.1 407"), "TLS unauth CONNECT 407: " + noAuthResp);
                }

                // Verify TLS CONNECT with auth -> 200 + echo
                try (SSLSocket s = (SSLSocket) clientFactory.createSocket("127.0.0.1", proxyPort)) {
                    s.setSoTimeout(3000);
                    OutputStream out = s.getOutputStream();
                    String req = "CONNECT api.anthropic.com:" + echoPort + " HTTP/1.1\r\n"
                            + "Host: api.anthropic.com:" + echoPort + "\r\n"
                            + basicAuthHeader() + "\r\nping\n";
                    out.write(req.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    String okResp = readAll(s.getInputStream());
                    assertTrue(okResp.contains("200 Connection Established"), "TLS CONNECT 200");
                    assertTrue(okResp.contains("echo:ping"), "TLS CONNECT echoed");
                }
                assertTrue(maxActive.get() >= 1, "Active connection listener observed >= 1");
                assertEquals(0, config.getActiveConnections(), "Active connections returned to 0");
            }
            echoThread.join(1000);
        }
    }

    private static void testConfigEndpointAndCustomHosts() throws Exception {
        FakeBackend backend = new FakeBackend(InetAddress.getByName("127.0.0.1"));
        ProxyConfig config = new ProxyConfig(0);
        config.setPairing("192.0.2.10", TOKEN);
        config.setRoutingOn(true);

        try (ServerSocket echo = new ServerSocket(0)) {
            Thread echoThread = startEchoServer(echo);
            int echoPort = echo.getLocalPort();
            try (ProxyServer server = new ProxyServer(
                    config, backend, addr -> false, p -> p == echoPort || RoutingRules.isAllowedPort(p))) {
                int proxyPort = server.start();
                String body = "{\"resetTimeoutSec\":300,\"hosts\":[\"poki.com\"]}";
                String unauth = sendRaw(proxyPort,
                        "POST /config HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: "
                                + body.length() + "\r\n\r\n" + body);
                assertTrue(unauth.startsWith("HTTP/1.1 401"), "POST /config without token -> 401");

                String ok = sendRaw(proxyPort,
                        "POST /config HTTP/1.1\r\nHost: 127.0.0.1\r\nX-PhoneLane-Token: "
                                + TOKEN + "\r\nContent-Length: " + body.length() + "\r\n\r\n" + body);
                assertTrue(ok.startsWith("HTTP/1.1 200"), "POST /config with token -> 200");
                assertEquals(300_000L, config.getIdleTimeoutMs(), "resetTimeoutSec updated");

                String status = sendRaw(proxyPort,
                        "GET /status HTTP/1.1\r\nHost: 127.0.0.1\r\nX-PhoneLane-Token: " + TOKEN + "\r\n\r\n");
                assertTrue(status.contains("\"resetTimeoutSec\":300"), "/status includes resetTimeoutSec");
                assertTrue(status.contains("\"customHostCount\":1"), "/status includes customHostCount");

                String auth = Base64.getEncoder().encodeToString(("phonelane:" + TOKEN).getBytes(StandardCharsets.UTF_8));
                sendConnectEcho(proxyPort, "games.poki.com", echoPort, auth, "play\n");
                assertEquals(RoutePath.CELLULAR, backend.resolvedPaths.get(0), "games.poki.com -> CELLULAR");
                sendConnectEcho(proxyPort, "example.com", echoPort, auth, "hi\n");
                assertEquals(RoutePath.NORMAL, backend.resolvedPaths.get(1), "example.com -> NORMAL");

                backend.cellularAvailable = false;
                String noCell = sendRaw(proxyPort,
                        "CONNECT poki.com:" + echoPort + " HTTP/1.1\r\n" + basicAuthHeader() + "\r\n");
                assertTrue(noCell.startsWith("HTTP/1.1 502"), "Custom mobile host never falls back to Wi-Fi");
            }
            echoThread.join(1000);
        }
    }

    static Thread startEchoServer(ServerSocket echo) {
        Thread t = new Thread(() -> {
            for (int i = 0; i < 2; i++) {
                try (Socket s = echo.accept()) {
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                    String line = br.readLine();
                    OutputStream out = s.getOutputStream();
                    out.write(("echo:" + line + "\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (IOException ignored) {
                    break;
                }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    static String sendConnectEcho(int proxyPort, String host, int targetPort, String authB64, String payload)
            throws IOException {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            String req = "CONNECT " + host + ":" + targetPort + " HTTP/1.1\r\n"
                    + "Host: " + host + ":" + targetPort + "\r\n"
                    + "Proxy-Authorization: Basic " + authB64 + "\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.write(payload.getBytes(StandardCharsets.UTF_8));
            out.flush();
            return readAll(s.getInputStream());
        }
    }

    static String sendRaw(int proxyPort, String rawRequest) throws IOException {
        try (Socket s = new Socket("127.0.0.1", proxyPort)) {
            s.setSoTimeout(3000);
            OutputStream out = s.getOutputStream();
            out.write(rawRequest.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return readAll(s.getInputStream());
        }
    }

    private static String readAll(InputStream in) throws IOException {
        byte[] buf = new byte[4096];
        StringBuilder sb = new StringBuilder();
        int n;
        while ((n = in.read(buf)) >= 0) {
            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static void testThemeAndFormatting() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey(null), "null theme defaults to SYSTEM");
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromKey("unknown"), "unknown theme defaults to SYSTEM");
        assertEquals(ThemeMode.SEPIA, ThemeMode.fromKey("Sepia"), "case-insensitive sepia");
        assertEquals(ThemeMode.DARK, ThemeMode.fromKey("dark"), "dark key");
        assertEquals(ThemeMode.LIGHT, ThemeMode.SYSTEM.resolve(false), "system light");
        assertEquals(ThemeMode.DARK, ThemeMode.SYSTEM.resolve(true), "system dark");
        assertEquals(ThemeMode.SEPIA, ThemeMode.SEPIA.resolve(true), "sepia ignores system dark");

        assertEquals("0 B", UiFormat.formatBytes(-5), "negative bytes");
        assertEquals("512 B", UiFormat.formatBytes(512), "bytes");
        assertEquals("1.5 KB", UiFormat.formatBytes(1536), "kilobytes");
        assertEquals("2.00 MB", UiFormat.formatBytes(2L * 1024L * 1024L), "megabytes");
        assertEquals("1.00 GB", UiFormat.formatBytes(1024L * 1024L * 1024L), "gigabytes");

        assertEquals("PhoneLane \u00b7 Connected", UiFormat.notificationTitle(true, true), "connected title");
        assertEquals("PhoneLane \u00b7 Waiting", UiFormat.notificationTitle(true, false), "waiting title");
        assertEquals("PhoneLane \u00b7 Normal mode", UiFormat.notificationTitle(false, true), "normal mode title");
        assertEquals("Mobile data today: 1.5 KB", UiFormat.notificationBody(true, 1536), "body with usage");
        assertEquals("Ready \u00b7 Mobile data today: 0 B", UiFormat.notificationBody(true, 0), "body zero routing on");
    }

    private static void testReleaseChecker() {
        assertEquals(0, ReleaseChecker.compareVersions("v1.0.0", "1.0"), "v1.0.0 == 1.0");
        assertEquals(0, ReleaseChecker.compareVersions("1.1", "v1.1.0"), "1.1 == v1.1.0");
        assertTrue(ReleaseChecker.isNewerVersion("v1.1.0", "1.0"), "1.1.0 > 1.0");
        assertTrue(ReleaseChecker.isNewerVersion("v1.10", "1.2"), "1.10 > 1.2 numeric");
        assertTrue(!ReleaseChecker.isNewerVersion("v1.0.9", "1.1"), "1.0.9 < 1.1");
        assertTrue(!ReleaseChecker.isNewerVersion("v1.1", "1.1"), "1.1 == 1.1");
        assertTrue(
                ReleaseChecker.isAllowedDownloadUrl("https://github.com/Pulkit-123/phonelane/releases/download/v1.1/phonelane.apk"),
                "allowed repo url");
        assertTrue(!ReleaseChecker.isAllowedDownloadUrl("http://github.com/Pulkit-123/phonelane/a.apk"), "http rejected");
        assertTrue(!ReleaseChecker.isAllowedDownloadUrl("https://evil.com/phonelane.apk"), "other host rejected");
        boolean threw = false;
        try {
            ReleaseChecker.parseVersion("v1.1-bad");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        assertTrue(threw, "invalid version rejected");
    }
}
