package com.pulkit.phonelane.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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
        CoreTestRunner.assertEquals("https://bugbutton-relay.pka-studios.workers.dev/report",
                BugReport.ENDPOINT, "relay address");
        checkIssueLink(json);
        checkSend();
    }

    private static void checkIssueLink(String json) {
        CoreTestRunner.assertEquals("```\n" + json + "\n```", body(BugReport.issueUrl(json)), "link body is the text");
        String url = BugReport.issueUrl("\uD83D\uDE00 broken ".repeat(800));
        CoreTestRunner.assertTrue(url.length() <= BugReport.MAX_ISSUE_URL, "link within limit");
        CoreTestRunner.assertTrue(url.length() > BugReport.MAX_ISSUE_URL - 200, "link not over-cut");
        CoreTestRunner.assertTrue(body(url).contains("cut short"), "says it was cut");
    }

    private static String body(String url) {
        try {
            return URLDecoder.decode(url.substring(url.indexOf("&body=") + 6), "UTF-8");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static void checkSend() {
        StringBuilder request = new StringBuilder();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread stub = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    InputStream in = socket.getInputStream();
                    byte[] chunk = new byte[4096];
                    for (int n; request.indexOf("--\r\n") < 0 && (n = in.read(chunk)) > 0; ) {
                        request.append(new String(chunk, 0, n, StandardCharsets.UTF_8));
                    }
                    socket.getOutputStream().write(
                            "HTTP/1.1 500 No\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
                } catch (IOException e) {
                    request.append(e);
                }
            });
            stub.start();
            String refused = "";
            try {
                BugReport.send("http://127.0.0.1:" + server.getLocalPort() + "/report", "what I saw");
            } catch (IOException e) {
                refused = e.getMessage();
            }
            stub.join(5000);
            CoreTestRunner.assertEquals("HTTP 500", refused, "a refusal is not Sent");
            CoreTestRunner.assertTrue(request.toString().contains("\r\n\r\nwhat I saw\r\n--"), "text uploaded");
        } catch (IOException | InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
