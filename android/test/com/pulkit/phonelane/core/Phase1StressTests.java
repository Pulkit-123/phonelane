package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Stress and edge-case JVM tests for Phase 1 core helpers. */
public final class Phase1StressTests {
    private Phase1StressTests() {}

    public static void runAll() throws Exception {
        testConnectionLogConcurrency();
        testPresetCodecEdgeCases();
        testNetworkHealthAllTruthTableStates();
        testZeroTtlsMalformedInputs();
    }

    private static void testConnectionLogConcurrency() throws Exception {
        ConnectionLog log = new ConnectionLog(40);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        AtomicInteger failures = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            final int tid = t;
            futures.add(pool.submit(() -> {
                try {
                    for (int i = 0; i < 400; i++) {
                        log.record(i, "app" + tid, "h" + i + ".example", "Cloudflare", "Wi-Fi", "ok");
                        if (i % 25 == 0) {
                            List<ConnectionLog.Entry> snap = log.snapshot(20);
                            if (snap.size() > 20) {
                                failures.incrementAndGet();
                            }
                        }
                        if (tid == 0 && i == 200) {
                            log.clear();
                        }
                    }
                } catch (RuntimeException e) {
                    failures.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        CoreTestRunner.assertEquals(0, failures.get(), "no concurrency failures");
        CoreTestRunner.assertTrue(log.size() <= 40, "size bounded");
    }

    private static void testPresetCodecEdgeCases() {
        String[] invalid = new String[] {
            "",
            "   ",
            "[]",
            "{\"version\":10,\"providers\":[]}",
            "{\"version\":2,\"providers\":[]}",
            "{\"version\":\"2\",\"providers\":[]}",
            "{\"name\":\"no version\",\"providers\":[]}",
            "{\"nested\":{\"version\":1},\"providers\":[]}",
            "{broken json"
        };
        for (String raw : invalid) {
            boolean threw = false;
            try {
                PresetCodec.parseAndValidate(raw);
            } catch (IllegalArgumentException e) {
                threw = true;
            }
            CoreTestRunner.assertTrue(threw, "rejected invalid preset: " + raw);
        }

        // Provider name containing "version": 1 must not be corrupted.
        String tricky = "{\"version\": 1, \"name\": \"Team \\\"version\\\": 1\", \"providers\": ["
                + "{\"name\":\"Cloudflare\",\"address\":\"https://1.1.1.1/dns-query\"},"
                + "{\"name\":\"BadHTTP\",\"address\":\"http://1.1.1.1/dns-query\"},"
                + "{\"name\":\"BadIP\",\"address\":\"1.1.1.1\"},"
                + "{\"name\":\"ValidDoT\",\"address\":\"dns.nextdns.io\"},"
                + "{\"name\":\"ValidDoTDup\",\"address\":\"dns.nextdns.io\"}"
                + "]}";
        PresetCodec.ParsedPreset parsed = PresetCodec.parseAndValidate(tricky);
        CoreTestRunner.assertEquals(1, parsed.providers.size(), "only 1 valid unique custom provider");
        CoreTestRunner.assertEquals("ValidDoT", parsed.providers.get(0).name, "kept valid provider");
        CoreTestRunner.assertEquals(2, parsed.skipped.size(), "http and bare IP skipped");
    }

    private static void testNetworkHealthAllTruthTableStates() {
        boolean[] bools = new boolean[] {false, true};
        for (boolean plain : bools) {
            for (boolean dot : bools) {
                for (boolean doh : bools) {
                    for (boolean tls : bools) {
                        String v = NetworkHealthChecker.buildVerdict(plain, dot, doh, tls);
                        CoreTestRunner.assertTrue(v != null && v.length() > 10, "non-empty verdict");
                        if (!tls) {
                            CoreTestRunner.assertTrue(v.contains("Use Mobile data"), "tls fail recommends mobile");
                        }
                    }
                }
            }
        }
    }

    private static void testZeroTtlsMalformedInputs() {
        // Must never throw on null, empty, truncated, or query-only packets.
        CoreTestRunner.assertTrue(DnsPacket.zeroAnswerTtls(null) == null, "null safe");
        CoreTestRunner.assertEquals(0, DnsPacket.zeroAnswerTtls(new byte[0]).length, "empty safe");
        CoreTestRunner.assertEquals(5, DnsPacket.zeroAnswerTtls(new byte[5]).length, "short safe");
        byte[] query = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 1);
        CoreTestRunner.assertTrue(DnsPacket.zeroAnswerTtls(query) != null, "query packet safe");
        // Response flag set, claiming 5 answers with truncated body.
        byte[] lying = new byte[] {0, 1, (byte) 0x81, (byte) 0x80, 0, 1, 0, 5, 0, 0, 0, 0, 3, 'a', 'b'};
        CoreTestRunner.assertTrue(DnsPacket.zeroAnswerTtls(lying) != null, "truncated response safe");
    }
}
