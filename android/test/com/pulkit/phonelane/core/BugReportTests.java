package com.pulkit.phonelane.core;

import java.util.LinkedHashMap;
import java.util.Map;

final class BugReportTests {
    static void runAll() {
        String out = BugReport.scrub("Stops after 1.3.0. me@example.com 192.168.1.7:8765 fe80::1 http://x.test/a "
                + "com.whatsapp.android +91 98765 43210 a1a1a1a1a1a1a1a1a1a1a1a1");
        for (String secret : new String[] {"example", "192.168", "fe80", "x.test", "whatsapp", "98765", "a1a1"}) {
            CoreTestRunner.assertTrue(!out.contains(secret), "scrubbed " + secret);
        }
        CoreTestRunner.assertTrue(out.startsWith("Stops after 1.3.0."), "description kept");

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("laptops", 2);
        state.put("error", "no route to 10.0.0.9");
        String json = BugReport.toJson("20261223-000000-abcd", "1.3.0", "Android 16", "a \"quote\"\n", state);
        CoreTestRunner.assertTrue(json.contains("\"laptops\": 2"), "number kept");
        CoreTestRunner.assertTrue(!json.contains("10.0.0.9"), "state text scrubbed");
        CoreTestRunner.assertTrue(json.contains("a \\\"quote\\\"\\u000a"), "note escaped");
        CoreTestRunner.assertEquals("", BugReport.ENDPOINT, "no address configured");
    }
}
