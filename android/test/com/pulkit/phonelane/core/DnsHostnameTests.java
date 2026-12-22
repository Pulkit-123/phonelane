package com.pulkit.phonelane.core;

/** JVM tests for DnsHostname validation/normalization and VpnLifecyclePolicy start order. */
public final class DnsHostnameTests {
    private DnsHostnameTests() {}

    public static void runAll() {
        testValidHostnames();
        testInvalidHostnames();
        testNormalize();
        testStartDecisionOrder();
    }

    private static void testValidHostnames() {
        CoreTestRunner.assertTrue(DnsHostname.isValid("dns.google"), "dns.google");
        CoreTestRunner.assertTrue(DnsHostname.isValid("DNS.GOOGLE"), "uppercase host");
        CoreTestRunner.assertTrue(DnsHostname.isValid("one.one.one.one"), "one.one.one.one");
        CoreTestRunner.assertTrue(DnsHostname.isValid("dns.quad9.net"), "dns.quad9.net");
        CoreTestRunner.assertTrue(
                DnsHostname.isValid("1dot1dot1dot1.cloudflare-dns.com"), "hyphen and digits");
        CoreTestRunner.assertTrue(DnsHostname.isValid("dns.google."), "single trailing dot");
        CoreTestRunner.assertTrue(DnsHostname.isValid("  dns.adguard-dns.com  "), "surrounding space");
        CoreTestRunner.assertTrue(DnsHostname.isValid("a.b.xn--p1ai"), "punycode tld");
    }

    private static void testInvalidHostnames() {
        CoreTestRunner.assertTrue(!DnsHostname.isValid(null), "null");
        CoreTestRunner.assertTrue(!DnsHostname.isValid(""), "empty");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("   "), "whitespace");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("not a host!!"), "spaces and punctuation");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("localhost"), "single label");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns"), "single label short");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("https://dns.google"), "scheme");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("http://dns.google"), "http scheme");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns.google/dns-query"), "path");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns.google:853"), "port");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("-dns.google"), "leading hyphen");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns-.google"), "trailing hyphen");
        CoreTestRunner.assertTrue(!DnsHostname.isValid(".dns.google"), "leading dot");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns..google"), "double dot");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("1.1.1.1"), "ipv4 literal");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns.a"), "one-char tld");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("dns.google.."), "double trailing dot");
        CoreTestRunner.assertTrue(!DnsHostname.isValid("a".repeat(64) + ".com"), "label over 63");
        String longHost = ("a".repeat(60) + ".").repeat(4) + "abcdefghijkl.com";
        CoreTestRunner.assertTrue(longHost.length() > 253, "fixture over 253 chars");
        CoreTestRunner.assertTrue(!DnsHostname.isValid(longHost), "host over 253");
    }

    private static void testNormalize() {
        CoreTestRunner.assertEquals("", DnsHostname.normalize(null), "normalize null");
        CoreTestRunner.assertEquals("", DnsHostname.normalize("   "), "normalize spaces");
        CoreTestRunner.assertEquals("dns.google", DnsHostname.normalize("  DNS.Google.  "), "normalize host");
    }

    private static void testStartDecisionOrder() {
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.StartAction.STOP,
                VpnLifecyclePolicy.decideOnStart(true, false, false),
                "running always stops");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.StartAction.SHOW_NO_APPS_ERROR,
                VpnLifecyclePolicy.decideOnStart(false, false, false),
                "no apps beats explanation and prompt");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.StartAction.SHOW_NO_APPS_ERROR,
                VpnLifecyclePolicy.decideOnStart(false, false, true),
                "no apps when accepted");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.StartAction.SHOW_EXPLANATION,
                VpnLifecyclePolicy.decideOnStart(false, true, false),
                "explanation after app selected");
        CoreTestRunner.assertEquals(
                VpnLifecyclePolicy.StartAction.START,
                VpnLifecyclePolicy.decideOnStart(false, true, true),
                "start when app selected and accepted");
    }
}
