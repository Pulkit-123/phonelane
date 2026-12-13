package com.pulkit.phonelane.core;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Pure routing and port-filtering rules for PhoneLane. */
public final class RoutingRules {
    private static final String[] CLAUDE_DOMAINS = {
        "anthropic.com",
        "claude.ai",
        "claude.com",
        "claudeusercontent.com"
    };

    private RoutingRules() {}

    private static String normalizeHost(String host) {
        if (host == null || host.isEmpty()) {
            return "";
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static boolean matchesDomain(String normalizedHost, String domain) {
        return normalizedHost.equals(domain) || normalizedHost.endsWith("." + domain);
    }

    public static boolean isClaudeHost(String host) {
        String normalized = normalizeHost(host);
        if (normalized.isEmpty()) {
            return false;
        }
        for (String domain : CLAUDE_DOMAINS) {
            if (matchesDomain(normalized, domain)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isMobileHost(String host, Set<String> customHosts) {
        String normalized = normalizeHost(host);
        if (normalized.isEmpty()) {
            return false;
        }
        for (String domain : CLAUDE_DOMAINS) {
            if (matchesDomain(normalized, domain)) {
                return true;
            }
        }
        if (customHosts != null) {
            for (String custom : customHosts) {
                if (custom != null && !custom.isEmpty() && matchesDomain(normalized, custom)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static Set<String> normalizeHosts(Iterable<String> hosts) {
        if (hosts == null) {
            return Collections.emptySet();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String h : hosts) {
            if (h == null) {
                continue;
            }
            String clean = normalizeHost(h.trim());
            if (!clean.isEmpty()) {
                normalized.add(clean);
            }
        }
        return normalized.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(normalized);
    }

    public static boolean isAllowedPort(int port) {
        return port == 443 || port == 80;
    }

    public static RoutePath decideRoute(String host, boolean routingOn) {
        return decideRoute(host, routingOn, null);
    }

    public static RoutePath decideRoute(String host, boolean routingOn, Set<String> customHosts) {
        if (routingOn && isMobileHost(host, customHosts)) {
            return RoutePath.CELLULAR;
        }
        return RoutePath.NORMAL;
    }
}
