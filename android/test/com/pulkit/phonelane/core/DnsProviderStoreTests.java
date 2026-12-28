package com.pulkit.phonelane.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** JVM tests for DnsProviderStore: built-ins, validation, undo, migration, and JSON. */
public final class DnsProviderStoreTests {
    private DnsProviderStoreTests() {}

    public static void runAll() {
        testBuiltins();
        testAddressValidation();
        testNameAndDuplicateValidation();
        testAddRemoveAndUndo();
        testPerAppSelectionAndLastPicked();
        testUndoAfterSameAddressAddedAgain();
        testSharedUidPackageChoice();
        testBareDottedNumbersRefused();
        testLegacyMigration();
        testUniformChoiceAndFirstActive();
        testJsonRoundTripAndCorruption();
    }

    private static void testBuiltins() {
        List<DnsProviderStore.Provider> builtins = DnsProviderStore.builtinProviders();
        CoreTestRunner.assertEquals(3, builtins.size(), "3 built-in providers");
        CoreTestRunner.assertEquals("Cloudflare", builtins.get(0).name, "cf name");
        CoreTestRunner.assertEquals("https://1.1.1.1/dns-query", builtins.get(0).address, "cf addr");
        CoreTestRunner.assertTrue(builtins.get(0).isDoh(), "cf is DoH");
        CoreTestRunner.assertEquals("Google", builtins.get(1).name, "google name");
        CoreTestRunner.assertEquals("https://8.8.8.8/dns-query", builtins.get(1).address, "google addr");
        CoreTestRunner.assertEquals("Quad9", builtins.get(2).name, "quad9 name");
        CoreTestRunner.assertEquals("dns.quad9.net", builtins.get(2).address, "quad9 addr");

        DnsProviderStore store = new DnsProviderStore();
        assertThrowsMsg(
                () -> store.removeProvider(DnsProviderStore.CLOUDFLARE_ID),
                DnsProviderStore.ERR_REMOVE_BUILTIN,
                "cannot remove builtin");
    }

    private static void testAddressValidation() {
        DnsProviderStore.ParsedAddress dohIp =
                DnsProviderStore.parseAddress("https://1.1.1.1/dns-query");
        CoreTestRunner.assertEquals(DnsProviderStore.Kind.DOH, dohIp.kind, "doh ip kind");
        CoreTestRunner.assertEquals("1.1.1.1", dohIp.host, "doh ip host");
        CoreTestRunner.assertEquals(443, dohIp.port, "doh ip default port");
        CoreTestRunner.assertEquals("/dns-query", dohIp.path, "doh ip path");

        DnsProviderStore.ParsedAddress dohV6 =
                DnsProviderStore.parseAddress("HTTPS://[2606:4700:4700::1111]:8443/dns-query?x=1");
        CoreTestRunner.assertEquals("2606:4700:4700::1111", dohV6.host, "ipv6 host stripped");
        CoreTestRunner.assertEquals(8443, dohV6.port, "custom port");
        CoreTestRunner.assertEquals(
                "https://[2606:4700:4700::1111]:8443/dns-query?x=1", dohV6.canonical, "ipv6 canonical");

        DnsProviderStore.ParsedAddress dohNoPath =
                DnsProviderStore.parseAddress("https://dns.google:443");
        CoreTestRunner.assertEquals("https://dns.google/", dohNoPath.canonical, "default path & omit 443");

        DnsProviderStore.ParsedAddress dot = DnsProviderStore.parseAddress("  DNS.Quad9.Net. ");
        CoreTestRunner.assertEquals(DnsProviderStore.Kind.DOT, dot.kind, "dot kind");
        CoreTestRunner.assertEquals("dns.quad9.net", dot.host, "dot host normalized");
        CoreTestRunner.assertEquals(853, dot.port, "dot port");

        String[] bad = {
            null, "", "   ", "1.1.1.1", "8.8.8.8", "2606:4700:4700::1111", "[::1]",
            "http://dns.google/dns-query", "dns.google/dns-query", "dns.google:853",
            "https://user:pass@dns.google/dns-query", "https://dns.google/dns-query#frag",
            "https://bad host/dns-query", "https://999.1.1.1/dns-query", "https://dns.google:0/",
            "https://dns.google:99999/", "not a host!!"
        };
        for (String addr : bad) {
            assertThrowsMsg(
                    () -> DnsProviderStore.parseAddress(addr),
                    DnsProviderStore.ERR_INVALID_ADDRESS,
                    "reject invalid address: " + addr);
        }
    }

    private static void testNameAndDuplicateValidation() {
        DnsProviderStore store = new DnsProviderStore();
        assertThrowsMsg(() -> store.addProvider("", "dns.google"),
                DnsProviderStore.ERR_EMPTY_NAME, "empty name");
        assertThrowsMsg(() -> store.addProvider("a".repeat(61), "dns.google"),
                DnsProviderStore.ERR_NAME_TOO_LONG, "long name");
        assertThrowsMsg(() -> store.addProvider("CF dup", "https://1.1.1.1:443/dns-query"),
                DnsProviderStore.ERR_DUPLICATE_ADDRESS, "duplicate builtin");
        store.addProvider("Custom", "dns.adguard-dns.com");
        assertThrowsMsg(() -> store.addProvider("Custom 2", "DNS.ADGUARD-DNS.COM."),
                DnsProviderStore.ERR_DUPLICATE_ADDRESS, "duplicate custom case-insensitive");
    }

    private static void testAddRemoveAndUndo() {
        DnsProviderStore store = new DnsProviderStore();
        DnsProviderStore.Provider custom = store.addProvider("AdGuard", "dns.adguard-dns.com");
        store.setAppProvider("com.app.one", custom.id);
        store.setAppProvider("com.app.two", custom.id);
        store.setAppProvider("com.app.three", DnsProviderStore.GOOGLE_ID);

        DnsProviderStore.RemovedProvider removed = store.removeProvider(custom.id);
        CoreTestRunner.assertEquals(custom.id, removed.provider.id, "removed id");
        CoreTestRunner.assertEquals(2, removed.affectedApps.size(), "2 apps affected");
        CoreTestRunner.assertTrue(!store.isAppEnabled("com.app.one"), "app one turned off");
        CoreTestRunner.assertTrue(!store.isAppEnabled("com.app.two"), "app two turned off");
        CoreTestRunner.assertEquals(
                DnsProviderStore.GOOGLE_ID, store.getAppProviderId("com.app.three"), "other untouched");
        CoreTestRunner.assertTrue(store.getProviderById(custom.id) == null, "provider removed");

        // Changing app one before Undo must not be overwritten by Undo.
        store.setAppProvider("com.app.one", DnsProviderStore.QUAD9_ID);
        store.restoreProvider(removed);
        CoreTestRunner.assertTrue(store.getProviderById(custom.id) != null, "provider restored");
        CoreTestRunner.assertEquals(
                custom.id, store.getAppProviderId("com.app.two"), "app two restored");
        CoreTestRunner.assertEquals(
                DnsProviderStore.QUAD9_ID, store.getAppProviderId("com.app.one"), "app one kept new pick");
    }

    private static void testUndoAfterSameAddressAddedAgain() {
        DnsProviderStore store = new DnsProviderStore();
        DnsProviderStore.Provider first = store.addProvider("First", "dns.example.org");
        store.setAppProvider("com.app.one", first.id);
        DnsProviderStore.RemovedProvider removed = store.removeProvider(first.id);
        DnsProviderStore.Provider again = store.addProvider("Again", "dns.example.org");
        store.restoreProvider(removed);
        CoreTestRunner.assertEquals(4, store.getAllProviders().size(), "Undo adds no duplicate");
        CoreTestRunner.assertEquals(
                again.id, store.getAppProviderId("com.app.one"), "app switched back on");
    }

    private static void testSharedUidPackageChoice() {
        DnsProviderStore store = new DnsProviderStore();
        String[] shared = {"com.a.helper", "com.a.ui"};
        CoreTestRunner.assertEquals("com.a.helper", store.packageForDns(shared), "none on: first");
        store.setAppProvider("com.a.ui", DnsProviderStore.QUAD9_ID);
        CoreTestRunner.assertEquals(
                "com.a.ui", store.packageForDns(shared), "the sibling with Private DNS on wins");
        CoreTestRunner.assertTrue(store.packageForDns(null) == null, "no packages");
        CoreTestRunner.assertTrue(store.packageForDns(new String[0]) == null, "empty packages");
    }

    private static void testBareDottedNumbersRefused() {
        for (String raw : new String[] {"1.1.1.1", "01.1.1.1", "001.001.001.001", "1.1.1.1.", "1.1.1.01"}) {
            assertThrowsMsg(() -> DnsProviderStore.parseAddress(raw),
                    DnsProviderStore.ERR_INVALID_ADDRESS, raw);
        }
    }

    private static void testPerAppSelectionAndLastPicked() {
        DnsProviderStore store = new DnsProviderStore();
        CoreTestRunner.assertEquals(
                DnsProviderStore.CLOUDFLARE_ID, store.getDefaultProviderId(), "default is Cloudflare");
        store.setAppProvider("com.app.a", DnsProviderStore.QUAD9_ID);
        CoreTestRunner.assertEquals(
                DnsProviderStore.QUAD9_ID, store.getDefaultProviderId(), "last picked updates default");
        store.setAppProvider("com.app.b", DnsProviderStore.GOOGLE_ID);
        CoreTestRunner.assertEquals(
                DnsProviderStore.GOOGLE_ID, store.getDefaultProviderId(), "last picked is Google");
        CoreTestRunner.assertEquals(
                DnsProviderStore.QUAD9_ID, store.getAppProviderId("com.app.a"), "app A keeps Quad9");
        store.setAppProvider("com.app.a", "");
        CoreTestRunner.assertTrue(!store.isAppEnabled("com.app.a"), "empty turns app off");
    }

    private static void testLegacyMigration() {
        Set<String> legacyApps = new HashSet<>(Arrays.asList("com.one", "com.two"));
        DnsProviderStore custom = DnsProviderStore.migrateLegacy("dns.google", legacyApps);
        CoreTestRunner.assertEquals(4, custom.getAllProviders().size(), "hostname kept as separate provider");
        DnsProviderStore.Provider migrated = custom.findByAddress("dns.google");
        CoreTestRunner.assertTrue(migrated != null, "dns.google saved");
        CoreTestRunner.assertEquals("dns.google", migrated.name, "named after hostname");
        CoreTestRunner.assertEquals(migrated.id, custom.getAppProviderId("com.one"), "app one migrated");
        CoreTestRunner.assertEquals(migrated.id, custom.getAppProviderId("com.two"), "app two migrated");

        DnsProviderStore merged = DnsProviderStore.migrateLegacy(
                "https://8.8.8.8/dns-query", Collections.singleton("com.one"));
        CoreTestRunner.assertEquals(3, merged.getAllProviders().size(), "identical addr merged into builtin");
        CoreTestRunner.assertEquals(
                DnsProviderStore.GOOGLE_ID, merged.getAppProviderId("com.one"), "merged to Google id");

        DnsProviderStore invalid = DnsProviderStore.migrateLegacy("not a host!!", legacyApps);
        CoreTestRunner.assertEquals(3, invalid.getAllProviders().size(), "invalid legacy ignored");
        CoreTestRunner.assertTrue(!invalid.isAppEnabled("com.one"), "invalid legacy not mapped");
    }

    private static void testUniformChoiceAndFirstActive() {
        DnsProviderStore store = new DnsProviderStore();
        Set<String> two = new HashSet<>(Arrays.asList("com.a", "com.b"));
        CoreTestRunner.assertTrue(store.hasUniformDnsChoice(two), "both plain DNS is uniform");

        store.setAppProvider("com.a", DnsProviderStore.QUAD9_ID);
        CoreTestRunner.assertTrue(!store.hasUniformDnsChoice(two), "private + plain is mixed");

        store.setAppProvider("com.b", DnsProviderStore.QUAD9_ID);
        CoreTestRunner.assertTrue(store.hasUniformDnsChoice(two), "same provider is uniform");

        store.setAppProvider("com.b", DnsProviderStore.GOOGLE_ID);
        CoreTestRunner.assertTrue(!store.hasUniformDnsChoice(two), "two different providers is mixed");

        // List order: Cloudflare, Google, Quad9, custom. Google comes before Quad9.
        CoreTestRunner.assertEquals(
                DnsProviderStore.GOOGLE_ID,
                store.firstActiveProviderInListOrder("com.self").id,
                "first active in list order is Google");
        CoreTestRunner.assertTrue(
                new DnsProviderStore().firstActiveProviderInListOrder("com.self") == null,
                "no active apps -> null");
    }

    private static void testJsonRoundTripAndCorruption() {
        DnsProviderStore store = new DnsProviderStore();
        DnsProviderStore.Provider custom =
                store.addProvider("Bob's \"Fast\" DNS \\ \u00e9", "https://dns.example.org:8443/q?a=1");
        store.setAppProvider("com.example.a", custom.id);
        store.setAppProvider("com.example.b", DnsProviderStore.QUAD9_ID);

        DnsProviderStore restored = DnsProviderStore.fromJson(store.toJson());
        DnsProviderStore.Provider rp = restored.getProviderById(custom.id);
        CoreTestRunner.assertTrue(rp != null, "custom restored");
        CoreTestRunner.assertEquals("Bob's \"Fast\" DNS \\ \u00e9", rp.name, "escaped name restored");
        CoreTestRunner.assertEquals("https://dns.example.org:8443/q?a=1", rp.address, "addr restored");
        CoreTestRunner.assertEquals(custom.id, restored.getAppProviderId("com.example.a"), "app A restored");
        CoreTestRunner.assertEquals(
                DnsProviderStore.QUAD9_ID, restored.getLastPickedProviderId(), "lastPicked restored");

        DnsProviderStore bad = DnsProviderStore.fromJson("{not json");
        CoreTestRunner.assertEquals(3, bad.getAllProviders().size(), "corrupt json keeps builtins");
        CoreTestRunner.assertTrue(bad.getEnabledApps().isEmpty(), "corrupt json has no apps");
    }

    private static void assertThrowsMsg(Runnable action, String expectedMsg, String label) {
        try {
            action.run();
        } catch (IllegalArgumentException e) {
            CoreTestRunner.assertEquals(expectedMsg, e.getMessage(), label);
            return;
        }
        throw new AssertionError("Expected IllegalArgumentException for: " + label);
    }
}
