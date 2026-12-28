package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Pure per-domain DNS provider override store with most-specific subdomain matching. */
public final class DomainRuleStore {
    public static final int MAX_RULES = 200;

    /** Immutable per-domain routing override. */
    public static final class Rule {
        public final String domain;
        public final String providerId;

        public Rule(String domain, String providerId) {
            this.domain = domain;
            this.providerId = providerId;
        }
    }

    private final Map<String, Rule> rules = new LinkedHashMap<>();

    public static String normalizeDomain(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Enter a domain name such as example.com.");
        }
        String clean = raw.trim().toLowerCase(Locale.ROOT);
        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.isEmpty() || clean.contains("/") || clean.contains(":")
                || !DnsHostname.isValid(clean)) {
            throw new IllegalArgumentException("Enter a valid domain name such as example.com.");
        }
        return clean;
    }

    public void setRule(String rawDomain, String providerId) {
        String domain = normalizeDomain(rawDomain);
        String pid = providerId == null ? "" : providerId.trim();
        if (pid.isEmpty()) {
            rules.remove(domain);
            return;
        }
        if (!rules.containsKey(domain) && rules.size() >= MAX_RULES) {
            throw new IllegalArgumentException("At most " + MAX_RULES + " domain rules allowed.");
        }
        rules.put(domain, new Rule(domain, pid));
    }

    public boolean removeRule(String rawDomain) {
        if (rawDomain == null || rawDomain.trim().isEmpty()) {
            return false;
        }
        try {
            return rules.remove(normalizeDomain(rawDomain)) != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public int removeRulesForProvider(String providerId) {
        if (providerId == null || providerId.isEmpty()) {
            return 0;
        }
        int removed = 0;
        for (Map.Entry<String, Rule> e : new ArrayList<>(rules.entrySet())) {
            if (providerId.equals(e.getValue().providerId)) {
                rules.remove(e.getKey());
                removed++;
            }
        }
        return removed;
    }

    /** Returns the most specific matching rule for qname (exact or parent domain), or null. */
    public Rule match(String qname) {
        if (qname == null || qname.isEmpty() || rules.isEmpty()) {
            return null;
        }
        String host = qname.trim().toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        Rule best = null;
        for (Rule rule : rules.values()) {
            if (host.equals(rule.domain) || host.endsWith("." + rule.domain)) {
                if (best == null || rule.domain.length() > best.domain.length()) {
                    best = rule;
                }
            }
        }
        return best;
    }

    public List<Rule> getAllRules() {
        return Collections.unmodifiableList(new ArrayList<>(rules.values()));
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append('{');
        boolean first = true;
        for (Rule r : rules.values()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(DnsProviderCodec.quoteJson(r.domain))
                    .append(':')
                    .append(DnsProviderCodec.quoteJson(r.providerId));
        }
        sb.append('}');
        return sb.toString();
    }

    public static DomainRuleStore fromJson(String json) {
        DomainRuleStore store = new DomainRuleStore();
        if (json == null || json.trim().isEmpty()) {
            return store;
        }
        Object parsed = DnsProviderCodec.parseJson(json);
        if (!(parsed instanceof Map)) {
            return store;
        }
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) parsed).entrySet()) {
            if (entry.getKey() instanceof String && entry.getValue() instanceof String) {
                try {
                    store.setRule((String) entry.getKey(), (String) entry.getValue());
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return store;
    }
}
