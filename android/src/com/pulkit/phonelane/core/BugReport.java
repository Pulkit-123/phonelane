package com.pulkit.phonelane.core;

import java.util.Map;
import java.util.regex.Pattern;

/** Anonymised bug reports (Bug Button schema 1). Only the facts passed in and the scrubbed note are included. */
public final class BugReport {
    /** The relay address, ending in /report. Empty until one is set up: reports then cannot be sent. */
    public static final String ENDPOINT = "";
    public static final String ISSUES_URL = "https://github.com/Pulkit-123/phonelane/issues/new";
    public static final int MAX_NOTE = 2000;

    private static final String[] RULES = {
        "[a-z][a-z0-9+.-]*://\\S+",                      // links
        "[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+",                // email addresses
        "\\b(\\d{1,3}\\.){3}\\d{1,3}(:\\d+)?\\b",        // IPv4
        "\\b([0-9a-f]{1,4}:){2,}[0-9a-f:]*[0-9a-f]\\b|\\b[0-9a-f]{0,4}::[0-9a-f:]+", // IPv6, MAC
        "\\b([a-z0-9-]+\\.)+[a-z]{2,}(:\\d+)?\\b",       // host and package names
        "\\b[A-Za-z0-9_\\-+/=]{20,}",                    // keys and fingerprints
        "\\+?\\d[\\d \\-]{7,}\\d",                       // phone numbers
    };

    private BugReport() {}

    public static String scrub(String text) {
        if (text == null) {
            return "";
        }
        String out = text.length() > MAX_NOTE ? text.substring(0, MAX_NOTE) : text;
        for (String rule : RULES) {
            out = Pattern.compile(rule, Pattern.CASE_INSENSITIVE).matcher(out).replaceAll("[removed]");
        }
        return out;
    }

    /** Values that are text are scrubbed; numbers and booleans are written as they are. */
    public static String toJson(String id, String version, String os, String note, Map<String, Object> state) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"schema\": 1,\n  \"id\": ").append(quote(id))
                .append(",\n  \"app\": \"phonelane\",\n  \"platform\": \"android\",\n  \"version\": ")
                .append(quote(version)).append(",\n  \"os\": ").append(quote(os))
                .append(",\n  \"note\": ").append(quote(scrub(note))).append(",\n  \"state\": {");
        String gap = "\n    ";
        for (Map.Entry<String, Object> entry : state.entrySet()) {
            Object value = entry.getValue();
            sb.append(gap).append(quote(entry.getKey())).append(": ")
                    .append(value instanceof String ? quote(scrub((String) value)) : String.valueOf(value));
            gap = ",\n    ";
        }
        return sb.append("\n  }\n}").toString();
    }

    private static String quote(String text) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c < 0x20) {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }
}
