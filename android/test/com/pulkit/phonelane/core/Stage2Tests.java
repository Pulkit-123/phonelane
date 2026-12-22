package com.pulkit.phonelane.core;

/** JVM tests for Stage 2 pure logic: monthly usage persistence, rollover, limits, boot/revoke/tile. */
public final class Stage2Tests {
    private Stage2Tests() {}

    public static void runAll() {
        testMonthlyUsageRecordingAndTotals();
        testMonthlyRolloverAndJsonRoundTrip();
        testMonthlyLimitAndNotification();
        testBootRevokeAndTileDecisions();
    }

    private static void testMonthlyUsageRecordingAndTotals() {
        MonthlyUsageStore store = new MonthlyUsageStore("2026-12");
        store.record("com.example.a", RoutePath.NORMAL, 1000L);
        store.record("com.example.a", RoutePath.CELLULAR, 2500L);
        store.record("com.example.b", RoutePath.NORMAL, 500L);
        store.record("", RoutePath.CELLULAR, 300L);
        store.recordDnsMobile("2026-12", 200L);

        CoreTestRunner.assertEquals(1000L, store.getAppWifiBytes("com.example.a"), "app A wifi");
        CoreTestRunner.assertEquals(2500L, store.getAppMobileBytes("com.example.a"), "app A mobile");
        CoreTestRunner.assertEquals(500L, store.getAppWifiBytes("com.example.b"), "app B wifi");
        CoreTestRunner.assertEquals(0L, store.getAppMobileBytes("com.example.b"), "app B mobile");
        CoreTestRunner.assertEquals(1500L, store.getTotalWifiBytes(), "total wifi");
        CoreTestRunner.assertEquals(3000L, store.getTotalMobileBytes(), "total mobile incl DNS");
        CoreTestRunner.assertEquals(200L, store.getDnsMobileBytes(), "dns mobile");
    }

    private static void testMonthlyRolloverAndJsonRoundTrip() {
        MonthlyUsageStore store = new MonthlyUsageStore("2026-12");
        store.record("com.example.a", RoutePath.NORMAL, 4096L);
        store.record("com.example.a", RoutePath.CELLULAR, 8192L);
        store.recordDnsMobile("2026-12", 512L);

        String json = store.toJson();
        MonthlyUsageStore restored = MonthlyUsageStore.fromJson(json, "2026-12");
        CoreTestRunner.assertEquals(4096L, restored.getAppWifiBytes("com.example.a"), "restored wifi");
        CoreTestRunner.assertEquals(8192L, restored.getAppMobileBytes("com.example.a"), "restored mobile");
        CoreTestRunner.assertEquals(512L, restored.getDnsMobileBytes(), "restored dns mobile");
        CoreTestRunner.assertEquals(8704L, restored.getTotalMobileBytes(), "restored total mobile");

        MonthlyUsageStore rolled = MonthlyUsageStore.fromJson(json, "2027-01");
        CoreTestRunner.assertEquals("2027-01", rolled.getMonth(), "rolled month");
        CoreTestRunner.assertEquals(0L, rolled.getTotalMobileBytes(), "rolled mobile reset");
        CoreTestRunner.assertEquals(0L, rolled.getTotalWifiBytes(), "rolled wifi reset");

        CoreTestRunner.assertTrue(restored.rolloverIfNeeded("2027-01"), "in-memory rollover");
        CoreTestRunner.assertEquals(0L, restored.getTotalMobileBytes(), "in-memory mobile reset");
        CoreTestRunner.assertEquals(0L, restored.getAppWifiBytes("com.example.a"), "in-memory app reset");

        MonthlyUsageStore corrupt = MonthlyUsageStore.fromJson("{not valid", "2026-12");
        CoreTestRunner.assertEquals(0L, corrupt.getTotalMobileBytes(), "corrupt json safe");
    }

    private static void testMonthlyLimitAndNotification() {
        long oneMb = VpnLifecyclePolicy.BYTES_PER_MB;
        CoreTestRunner.assertTrue(!VpnLifecyclePolicy.isMonthlyLimitReached(100 * oneMb, 0L), "0 = off");
        CoreTestRunner.assertTrue(!VpnLifecyclePolicy.isMonthlyLimitReached(100 * oneMb, -5L), "neg = off");
        CoreTestRunner.assertTrue(!VpnLifecyclePolicy.isMonthlyLimitReached(5 * oneMb - 1, 5L), "below limit");
        CoreTestRunner.assertTrue(VpnLifecyclePolicy.isMonthlyLimitReached(5 * oneMb, 5L), "at limit");
        CoreTestRunner.assertTrue(VpnLifecyclePolicy.isMonthlyLimitReached(6 * oneMb, 5L), "above limit");
        CoreTestRunner.assertTrue(
                !VpnLifecyclePolicy.isMonthlyLimitReached(5 * oneMb, Long.MAX_VALUE), "no overflow");

        CoreTestRunner.assertTrue(
                VpnLifecyclePolicy.shouldNotifyLimitReached(5 * oneMb, 5L, "", "2026-12"),
                "notify first time");
        CoreTestRunner.assertTrue(
                !VpnLifecyclePolicy.shouldNotifyLimitReached(6 * oneMb, 5L, "2026-12", "2026-12"),
                "notify only once per month");
        CoreTestRunner.assertTrue(
                VpnLifecyclePolicy.shouldNotifyLimitReached(5 * oneMb, 5L, "2026-12", "2027-01"),
                "notify again next month");
    }

    private static void testBootRevokeAndTileDecisions() {
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.DO_NOTHING,
                VpnLifecyclePolicy.decideOnBoot(false, true, true),
                "boot routing off");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.DO_NOTHING,
                VpnLifecyclePolicy.decideOnBoot(true, false, true),
                "boot no apps");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.START_VPN,
                VpnLifecyclePolicy.decideOnBoot(true, true, true),
                "boot start");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.BootAction.NOTIFY_NEEDS_CONSENT,
                VpnLifecyclePolicy.decideOnBoot(true, true, false),
                "boot needs consent");

        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.RevokeAction.DO_NOTHING,
                VpnLifecyclePolicy.decideOnRevoke(true),
                "user stop no notify");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.RevokeAction.NOTIFY_REVOKED,
                VpnLifecyclePolicy.decideOnRevoke(false),
                "external revoke notifies");

        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.TileAction.TURN_OFF,
                VpnLifecyclePolicy.decideOnTileClick(true, true, true, true),
                "tile running -> off");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.TileAction.TURN_ON,
                VpnLifecyclePolicy.decideOnTileClick(false, true, true, true),
                "tile ready -> on");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.TileAction.OPEN_APP,
                VpnLifecyclePolicy.decideOnTileClick(false, false, true, true),
                "tile no apps -> open");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.TileAction.OPEN_APP,
                VpnLifecyclePolicy.decideOnTileClick(false, true, false, true),
                "tile no consent -> open");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.TileAction.OPEN_APP,
                VpnLifecyclePolicy.decideOnTileClick(false, true, true, false),
                "tile no first run -> open");
    }
}
