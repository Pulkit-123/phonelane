package com.pulkit.phonelane.core;

import java.util.Locale;

/** Pure validation and normalization helpers for DNS-over-TLS hostnames. */
public final class DnsHostname {
    private static final int MAX_HOST_LENGTH = 253;
    private static final int MAX_LABEL_LENGTH = 63;

    private DnsHostname() {}

    /** Trims, lowercases, and strips one trailing root dot from a hostname input. */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String host = raw.trim().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return host;
    }

    /** Returns true only for a valid multi-label ASCII DNS hostname (no scheme, port, path, or IP). */
    public static boolean isValid(String raw) {
        if (raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String host = normalize(trimmed);
        if (host.isEmpty() || host.length() > MAX_HOST_LENGTH || host.contains("..")) {
            return false;
        }
        String[] labels = host.split("\\.", -1);
        if (labels.length < 2) {
            return false;
        }
        for (String label : labels) {
            if (!isValidLabel(label)) {
                return false;
            }
        }
        return isValidTld(labels[labels.length - 1]);
    }

    private static boolean isValidLabel(String label) {
        int len = label.length();
        if (len < 1 || len > MAX_LABEL_LENGTH) {
            return false;
        }
        if (label.charAt(0) == '-' || label.charAt(len - 1) == '-') {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = label.charAt(i);
            boolean alnum = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (!alnum && c != '-') {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidTld(String tld) {
        if (tld.length() < 2) {
            return false;
        }
        for (int i = 0; i < tld.length(); i++) {
            char c = tld.charAt(i);
            if (c >= 'a' && c <= 'z') {
                return true;
            }
        }
        return false;
    }
}
