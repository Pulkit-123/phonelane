package com.pulkit.phonelane.core;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Unit tests for multi-laptop pairing, per-laptop auth/source IP, revocation, and friend limits. */
final class MultiLaptopTests {
    private MultiLaptopTests() {}

    static void runAll() throws Exception {
        testMultiLaptopPairingMigrationAndLimit();
        testPerLaptopAuthSourceIpAndRemovalRevokesTunnels();
        testFriendDailyLimitAndDayRollover();
        testMultiLaptopNotificationTitle();
        testStatusChecksDoNotCountAsTraffic();
        testOnlySilentTunnelsAreClosed();
    }

    private static void testStatusChecksDoNotCountAsTraffic() throws Exception {
        ProxyConfig config = new ProxyConfig(0);
        PairedLaptop laptop = new PairedLaptop("a", "10.0.0.2", 1, "tok", "Mac", true);
        long before = config.getLastAuthActivityMs();
        Thread.sleep(5);
        config.recordLaptopSeen(laptop);
        CoreTestRunner.assertEquals(before, config.getLastAuthActivityMs(), "status check is not traffic");
        CoreTestRunner.assertTrue(laptop.getLastAuthActivityMs() > 0, "laptop still shown as seen");
        Thread.sleep(5);
        config.recordAuthActivity(laptop);
        CoreTestRunner.assertTrue(config.getLastAuthActivityMs() > before, "real traffic counts");
    }

    private static void testOnlySilentTunnelsAreClosed() throws Exception {
        IdleTunnels tunnels = new IdleTunnels();
        Socket quietClient = new Socket();
        Socket busyClient = new Socket();
        tunnels.add(quietClient, new Socket());
        IdleTunnels.Tunnel busy = tunnels.add(busyClient, new Socket());
        Thread.sleep(60);
        busy.touch();
        CoreTestRunner.assertEquals(1, tunnels.closeSilent(50), "one silent tunnel");
        CoreTestRunner.assertTrue(quietClient.isClosed(), "silent closed");
        CoreTestRunner.assertTrue(!busyClient.isClosed(), "busy kept");
    }

    private static void testMultiLaptopPairingMigrationAndLimit() {
        List<PairedLaptop> migrated = LaptopStore.migrateLegacy("192.168.1.50", 8766, "tok-owner");
        CoreTestRunner.assertEquals(1, migrated.size(), "legacy migrated");
        CoreTestRunner.assertTrue(migrated.get(0).isOwner(), "migrated is owner");
        CoreTestRunner.assertEquals("192.168.1.50", migrated.get(0).displayName(), "fallback to ip");

        CoreTestRunner.assertTrue(
                LaptopStore.migrateLegacy("", 8766, "tok").isEmpty(), "empty legacy ip");

        List<PairedLaptop> list = new ArrayList<>();
        LaptopStore.AddResult r1 = LaptopStore.addOrUpdate(list, "192.168.1.10", 8766, "tok-1", "MyMac");
        CoreTestRunner.assertEquals(LaptopStore.AddStatus.ADDED, r1.status, "1st added");
        CoreTestRunner.assertTrue(r1.laptop.isOwner(), "1st is owner");

        LaptopStore.AddResult r2 = LaptopStore.addOrUpdate(list, "192.168.1.11", 8766, "tok-2", "FriendWin");
        CoreTestRunner.assertEquals(LaptopStore.AddStatus.ADDED, r2.status, "2nd added");
        CoreTestRunner.assertTrue(!r2.laptop.isOwner(), "2nd is friend");

        LaptopStore.AddResult r3 = LaptopStore.addOrUpdate(list, "192.168.1.12", 8766, "tok-3", "");
        CoreTestRunner.assertEquals(LaptopStore.AddStatus.ADDED, r3.status, "3rd added");

        LaptopStore.AddResult rUpd = LaptopStore.addOrUpdate(list, "192.168.1.99", 8766, "tok-2", "FriendWin2");
        CoreTestRunner.assertEquals(LaptopStore.AddStatus.UPDATED, rUpd.status, "re-scan updates");
        CoreTestRunner.assertEquals(3, list.size(), "no duplicate");
        CoreTestRunner.assertEquals("FriendWin2", r2.laptop.getName(), "name updated");

        CoreTestRunner.assertTrue(
                LaptopStore.wouldExceedLimit(list, "192.168.1.13", "tok-4"), "4th exceeds limit");
        LaptopStore.AddResult r4 = LaptopStore.addOrUpdate(list, "192.168.1.13", 8766, "tok-4", "Fourth");
        CoreTestRunner.assertEquals(LaptopStore.AddStatus.LIMIT_FULL, r4.status, "4th refused");
        CoreTestRunner.assertEquals(3, list.size(), "still 3");

        r2.laptop.addBytesToday(12345L);
        String json = LaptopStore.toJson(list);
        List<PairedLaptop> parsed = LaptopStore.fromJson(json);
        CoreTestRunner.assertEquals(3, parsed.size(), "json roundtrip count");
        CoreTestRunner.assertEquals("MyMac", parsed.get(0).getName(), "json roundtrip name");
        CoreTestRunner.assertTrue(parsed.get(0).isOwner(), "json roundtrip owner");
        CoreTestRunner.assertEquals(12345L, parsed.get(1).getBytesToday(), "json roundtrip bytesToday");
    }

    private static void testPerLaptopAuthSourceIpAndRemovalRevokesTunnels() throws Exception {
        CoreTestRunner.FakeBackend backend =
                new CoreTestRunner.FakeBackend(InetAddress.getByName("127.0.0.1"));
        ProxyConfig totals = new ProxyConfig(0);
        PairedLaptop gone = new PairedLaptop("id-x", "192.0.2.9", 8766, "tok-x-12345", "Gone", false);
        gone.addBytesToday(500L);
        totals.setLaptops(List.of(gone));
        CoreTestRunner.assertTrue(totals.removeLaptop("id-x"), "removed");
        CoreTestRunner.assertEquals(500L, totals.getTotalBytesToday(), "total keeps removed laptop's data");

        ProxyConfig config = new ProxyConfig(0);
        PairedLaptop owner = new PairedLaptop("id-a", "127.0.0.1", 8766, "tok-a-12345", "OwnerMac", true);
        PairedLaptop remote = new PairedLaptop("id-b", "192.0.2.20", 8766, "tok-b-12345", "OtherMac", false);
        config.setLaptops(List.of(owner, remote));

        try (ServerSocket holdOpen = new ServerSocket(0);
                ProxyServer server = new ProxyServer(
                        config, backend, addr -> false, p -> p == holdOpen.getLocalPort() || RoutingRules.isAllowedPort(p))) {
            Thread holdThread = new Thread(() -> {
                try (Socket accepted = holdOpen.accept()) {
                    accepted.getInputStream().read();
                } catch (IOException ignored) {
                    // Closed when test finishes.
                }
            });
            holdThread.setDaemon(true);
            holdThread.start();

            int proxyPort = server.start();
            String wrongIpStatus = CoreTestRunner.sendRaw(proxyPort,
                    "GET /status HTTP/1.1\r\nHost: localhost\r\nX-PhoneLane-Token: tok-b-12345\r\n\r\n");
            CoreTestRunner.assertTrue(wrongIpStatus.startsWith("HTTP/1.1 401"), "Wrong source IP rejected: " + wrongIpStatus);

            String okStatus = CoreTestRunner.sendRaw(proxyPort,
                    "GET /status HTTP/1.1\r\nHost: localhost\r\nX-PhoneLane-Token: tok-a-12345\r\n\r\n");
            CoreTestRunner.assertTrue(okStatus.startsWith("HTTP/1.1 200"), "Owner status 200");
            CoreTestRunner.assertTrue(okStatus.contains("\"isOwner\":true"), "Owner flag in status");

            String authA = Base64.getEncoder().encodeToString("phonelane:tok-a-12345".getBytes(StandardCharsets.UTF_8));
            try (Socket tunnel = new Socket("127.0.0.1", proxyPort)) {
                tunnel.setSoTimeout(3000);
                OutputStream out = tunnel.getOutputStream();
                out.write(("CONNECT api.anthropic.com:" + holdOpen.getLocalPort() + " HTTP/1.1\r\n"
                        + "Host: api.anthropic.com:" + holdOpen.getLocalPort() + "\r\n"
                        + "Proxy-Authorization: Basic " + authA + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                byte[] buf = new byte[256];
                int n = tunnel.getInputStream().read(buf);
                String head = new String(buf, 0, Math.max(0, n), StandardCharsets.ISO_8859_1);
                CoreTestRunner.assertTrue(head.contains("200 Connection Established"), "Tunnel established");

                CoreTestRunner.assertTrue(config.removeLaptop("id-a"), "Laptop removed");
                int afterRevoke = tunnel.getInputStream().read(buf);
                CoreTestRunner.assertEquals(-1, afterRevoke, "Open tunnel closed immediately on remove");
            }

            String afterRemoveStatus = CoreTestRunner.sendRaw(proxyPort,
                    "GET /status HTTP/1.1\r\nHost: localhost\r\nX-PhoneLane-Token: tok-a-12345\r\n\r\n");
            CoreTestRunner.assertTrue(afterRemoveStatus.startsWith("HTTP/1.1 401"), "Removed laptop gets 401");
        }
    }

    private static void testFriendDailyLimitAndDayRollover() throws Exception {
        String[] dayBox = {"2026-12-11"};
        CoreTestRunner.FakeBackend backend =
                new CoreTestRunner.FakeBackend(InetAddress.getByName("127.0.0.1"));
        ProxyConfig config = new ProxyConfig(0);
        config.setDayKeySupplier(() -> dayBox[0]);
        config.setFriendLimitMb(1L);
        PairedLaptop owner = new PairedLaptop("id-own", "127.0.0.1", 8766, "tok-own-1234", "Owner", true);
        PairedLaptop friend = new PairedLaptop("id-fr", "127.0.0.1", 8766, "tok-fr-1234", "Friend", false);
        config.setLaptops(List.of(owner, friend));

        long oneMb = LaptopStore.BYTES_PER_MB;
        config.recordBytes(owner, RoutePath.CELLULAR, oneMb);
        config.recordBytes(friend, RoutePath.CELLULAR, oneMb);
        CoreTestRunner.assertTrue(!config.isLimitReached(owner), "Owner exempt from friend limit");
        CoreTestRunner.assertTrue(config.isLimitReached(friend), "Friend hit 1 MB limit");

        try (ServerSocket echo = new ServerSocket(0);
                ProxyServer server = new ProxyServer(
                        config, backend, addr -> false, p -> p == echo.getLocalPort() || RoutingRules.isAllowedPort(p))) {
            Thread echoThread = CoreTestRunner.startEchoServer(echo);
            int proxyPort = server.start();
            String authFriend = Base64.getEncoder().encodeToString("phonelane:tok-fr-1234".getBytes(StandardCharsets.UTF_8));
            String refused = CoreTestRunner.sendRaw(proxyPort,
                    "CONNECT api.anthropic.com:" + echo.getLocalPort() + " HTTP/1.1\r\n"
                            + "Host: api.anthropic.com:" + echo.getLocalPort() + "\r\n"
                            + "Proxy-Authorization: Basic " + authFriend + "\r\n\r\n");
            CoreTestRunner.assertTrue(refused.startsWith("HTTP/1.1 429"), "Friend over limit refused with 429: " + refused);
            CoreTestRunner.assertTrue(refused.contains("X-PhoneLane-Refused: limit"), "Refusal header present");

            String frStatus = CoreTestRunner.sendRaw(proxyPort,
                    "GET /status HTTP/1.1\r\nHost: localhost\r\nX-PhoneLane-Token: tok-fr-1234\r\n\r\n");
            CoreTestRunner.assertTrue(frStatus.startsWith("HTTP/1.1 200"), "Status still 200 when limited");
            CoreTestRunner.assertTrue(frStatus.contains("\"limitReached\":true"), "Status reports limitReached");

            String authOwner = Base64.getEncoder().encodeToString("phonelane:tok-own-1234".getBytes(StandardCharsets.UTF_8));
            String ownerReply = CoreTestRunner.sendConnectEcho(
                    proxyPort, "api.anthropic.com", echo.getLocalPort(), authOwner, "ok\n");
            CoreTestRunner.assertTrue(ownerReply.contains("200 Connection Established"), "Owner still works");
            echoThread.join(1000);
        }

        dayBox[0] = "2026-12-12";
        CoreTestRunner.assertTrue(!config.isLimitReached(friend), "Day rollover resets friend limit");
        CoreTestRunner.assertEquals(0L, friend.getBytesToday(), "Day rollover resets bytesToday");
    }

    private static void testMultiLaptopNotificationTitle() {
        CoreTestRunner.assertEquals("PhoneLane \u00b7 Waiting", UiFormat.notificationTitle(true, 0), "0 connected");
        CoreTestRunner.assertEquals("PhoneLane \u00b7 1 laptop connected", UiFormat.notificationTitle(true, 1), "1 connected");
        CoreTestRunner.assertEquals("PhoneLane \u00b7 2 laptops connected", UiFormat.notificationTitle(true, 2), "2 connected");
        CoreTestRunner.assertEquals("PhoneLane \u00b7 Normal mode", UiFormat.notificationTitle(false, 2), "normal mode");
    }
}
