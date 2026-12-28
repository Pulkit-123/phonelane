package com.pulkit.phonelane.core;

/** JVM unit tests for Phase 2: DomainRuleStore, NetworkProfileStore, and TunRouter override. */
public final class Phase2CoreTests {
    private Phase2CoreTests() {}

    public static void runAll() {
        testDomainRuleStoreMatchingAndPersistence();
        testNetworkProfileStoreCrudAndSsid();
        testTunRouterDomainOverridePrecedence();
    }

    private static void testDomainRuleStoreMatchingAndPersistence() {
        DomainRuleStore store = new DomainRuleStore();
        store.setRule("Example.COM.", "cloudflare");
        store.setRule("api.example.com", "quad9");
        CoreTestRunner.assertEquals("quad9", store.match("v1.api.example.com").providerId, "most specific wins");
        CoreTestRunner.assertEquals("cloudflare", store.match("www.example.com").providerId, "parent matches");
        CoreTestRunner.assertTrue(store.match("other.org") == null, "non-match returns null");
        CoreTestRunner.assertTrue(store.match("notexample.com") == null, "suffix boundary respected");

        String json = store.toJson();
        DomainRuleStore loaded = DomainRuleStore.fromJson(json);
        CoreTestRunner.assertEquals(2, loaded.getAllRules().size(), "roundtrip rule count");
        CoreTestRunner.assertEquals(1, loaded.removeRulesForProvider("quad9"), "removed by provider");
        CoreTestRunner.assertEquals("cloudflare", loaded.match("v1.api.example.com").providerId, "falls back to parent");
        CoreTestRunner.assertTrue(loaded.removeRule("example.com"), "removed rule");
        CoreTestRunner.assertEquals(0, loaded.getAllRules().size(), "empty after remove");

        boolean threw = false;
        try {
            store.setRule("https://bad/url", "cloudflare");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        CoreTestRunner.assertTrue(threw, "invalid domain refused");
    }

    private static void testNetworkProfileStoreCrudAndSsid() {
        NetworkProfileStore store = new NetworkProfileStore();
        store.saveProfile("Campus", "ISB-WiFi", "quad9");
        store.saveProfile("campus", "ISB-5G", "cloudflare");
        CoreTestRunner.assertEquals(1, store.getAll().size(), "case-insensitive overwrite");
        CoreTestRunner.assertEquals("cloudflare", store.matchBySsid("isb-5g").defaultProviderId, "ssid matched");
        CoreTestRunner.assertTrue(store.matchBySsid("Home") == null, "unknown ssid null");

        NetworkProfileStore reloaded = NetworkProfileStore.fromJson(store.toJson());
        CoreTestRunner.assertEquals(1, reloaded.getAll().size(), "profile JSON roundtrip");
        CoreTestRunner.assertTrue(reloaded.deleteProfile("CAMPUS"), "delete case-insensitive");
        CoreTestRunner.assertEquals(0, reloaded.getAll().size(), "empty after delete");
    }

    private static void testTunRouterDomainOverridePrecedence() {
        DnsProviderStore providers = new DnsProviderStore();
        DnsProviderStore.Provider cloudflare = providers.getProviderById(DnsProviderStore.CLOUDFLARE_ID);
        DnsForwarder fwd = new DnsForwarder(
                null,
                null,
                new FailureMemory(),
                new DnsCache(),
                new DnsForwarder.NetworkOps() {
                    @Override
                    public boolean isWifiAvailable() { return false; }

                    @Override
                    public boolean isCellularAvailable() { return false; }

                    @Override
                    public String currentWifiKey() { return "wifi"; }

                    @Override
                    public byte[] forwardPlainDns(byte[] query) {
                        return DnsPacket.buildServfail(query);
                    }
                });
        final int[] sentCount = new int[1];
        java.util.concurrent.ExecutorService syncExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        TunRouter router = new TunRouter(
                fwd,
                new TunRouter.DnsPolicyLookup() {
                    @Override
                    public boolean shouldUsePrivateDns(IpPacket.FlowKey flow) { return false; }

                    @Override
                    public String providerHost() { return ""; }

                    @Override
                    public TunRouter.DnsQueryDecision resolveDomainOverride(String qname) {
                        return "blocked.example".equals(qname)
                                ? new TunRouter.DnsQueryDecision(true, cloudflare)
                                : null;
                    }

                    @Override
                    public boolean hasUniformChoice() { return false; }
                },
                null,
                null,
                pkt -> sentCount[0]++,
                syncExec,
                false);
        byte[] dnsQuery = DnsPacket.buildQuery("blocked.example", DnsPacket.TYPE_A, 7);
        byte[] ipPkt = IpPacket.buildUdp(
                new IpPacket.FlowKey(
                        IpPacket.ipv4ToInt("10.77.0.1"),
                        TunRouter.VPN_DNS_IP,
                        55555,
                        TunRouter.DNS_PORT),
                dnsQuery);
        router.routePacket(ipPkt, ipPkt.length);
        syncExec.shutdown();
        try {
            syncExec.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        CoreTestRunner.assertEquals(1, sentCount[0], "response sent");
        CoreTestRunner.assertTrue(fwd.getLastPath().contains("Cloudflare"), "domain override took precedence");
    }
}
