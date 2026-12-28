package com.pulkit.phonelane.core;

/** JVM tests for Phase 1 core helpers: ConnectionLog, NetworkHealthChecker, PresetCodec. */
public final class Phase1CoreTests {
    private Phase1CoreTests() {}

    public static void runAll() {
        testConnectionLogRingBuffer();
        testNetworkHealthVerdicts();
        testPresetCodecRoundtripAndValidation();
    }

    private static void testConnectionLogRingBuffer() {
        ConnectionLog log = new ConnectionLog(3);
        log.record(1L, "a", "one.example", "Cloudflare", "via Wi-Fi", "ok");
        log.record(2L, "b", "two.example", "Google", "via mobile data", "ok");
        log.record(3L, "c", "three.example", "Quad9", "failed", "error");
        log.record(4L, "d", "four.example", "plain", "Network's DNS", "ok");
        CoreTestRunner.assertEquals(3, log.size(), "ring buffer capped at 3");
        CoreTestRunner.assertEquals("four.example", log.snapshot(5).get(0).host, "newest first");
        CoreTestRunner.assertEquals("two.example", log.snapshot(5).get(2).host, "oldest kept");
        log.clear();
        CoreTestRunner.assertEquals(0, log.size(), "cleared");
    }

    private static void testNetworkHealthVerdicts() {
        CoreTestRunner.assertTrue(
                NetworkHealthChecker.buildVerdict(true, true, true, false).contains("Use Mobile data"),
                "TLS blocked verdict");
        CoreTestRunner.assertTrue(
                NetworkHealthChecker.buildVerdict(true, false, true, true).contains("Port 853"),
                "DoT blocked verdict");
        CoreTestRunner.assertTrue(
                NetworkHealthChecker.buildVerdict(true, true, false, true).contains("bare hostname"),
                "DoH blocked verdict");
        NetworkHealthChecker.Report report = NetworkHealthChecker.run(
                new NetworkHealthChecker.ProbeOps() {
                    @Override
                    public boolean checkPlainDns(String host) { return true; }

                    @Override
                    public boolean checkDot(String host) { return false; }

                    @Override
                    public boolean checkDoh(String url) { return true; }

                    @Override
                    public boolean checkControlTls(String host) { return true; }
                });
        CoreTestRunner.assertTrue(report.toSummaryText().contains("DNS over TLS (:853): Blocked"), "summary text");
    }

    private static void testPresetCodecRoundtripAndValidation() {
        DnsProviderStore store = new DnsProviderStore();
        store.addProvider("NextDNS", "https://dns.nextdns.io/abc123");
        String json = PresetCodec.exportJson("Campus", store);
        CoreTestRunner.assertTrue(json.contains("\"version\":1"), "version 1");
        CoreTestRunner.assertTrue(!json.contains("Cloudflare"), "builtins omitted");

        PresetCodec.ParsedPreset parsed = PresetCodec.parseAndValidate(json);
        CoreTestRunner.assertEquals("Campus", parsed.name, "preset name");
        CoreTestRunner.assertEquals(1, parsed.providers.size(), "one custom provider");
        CoreTestRunner.assertEquals(0, parsed.skipped.size(), "no skipped");

        DnsProviderStore target = new DnsProviderStore();
        int added = PresetCodec.mergeInto(target, parsed);
        CoreTestRunner.assertEquals(1, added, "merged 1 provider");
        CoreTestRunner.assertEquals(0, PresetCodec.mergeInto(target, parsed), "idempotent re-import");

        boolean threw = false;
        try {
            PresetCodec.parseAndValidate("{\"version\":2,\"providers\":[]}");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        CoreTestRunner.assertTrue(threw, "bad version refused");
    }
}
