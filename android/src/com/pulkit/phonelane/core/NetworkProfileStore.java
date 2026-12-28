package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Pure named network profile store (optional SSID matching, zero permissions needed manually). */
public final class NetworkProfileStore {
    public static final int MAX_PROFILES = 20;

    /** Immutable named routing profile snapshot. */
    public static final class Profile {
        public final String name;
        public final String ssid;
        public final String defaultProviderId;

        public Profile(String name, String ssid, String defaultProviderId) {
            this.name = name;
            this.ssid = ssid == null ? "" : ssid;
            this.defaultProviderId = defaultProviderId == null ? "" : defaultProviderId;
        }
    }

    private final List<Profile> profiles = new ArrayList<>();

    public void saveProfile(String rawName, String rawSsid, String rawProviderId) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty() || name.length() > 40) {
            throw new IllegalArgumentException("Enter a profile name (1-40 characters).");
        }
        String ssid = rawSsid == null ? "" : rawSsid.trim();
        String providerId = rawProviderId == null ? "" : rawProviderId.trim();
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).name.equalsIgnoreCase(name)) {
                profiles.set(i, new Profile(name, ssid, providerId));
                return;
            }
        }
        if (profiles.size() >= MAX_PROFILES) {
            throw new IllegalArgumentException("At most " + MAX_PROFILES + " profiles allowed.");
        }
        profiles.add(new Profile(name, ssid, providerId));
    }

    public boolean deleteProfile(String rawName) {
        String name = rawName == null ? "" : rawName.trim();
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).name.equalsIgnoreCase(name)) {
                profiles.remove(i);
                return true;
            }
        }
        return false;
    }

    public Profile matchBySsid(String rawSsid) {
        String clean = rawSsid == null ? "" : rawSsid.trim().toLowerCase(Locale.ROOT);
        if (clean.isEmpty()) {
            return null;
        }
        for (Profile p : profiles) {
            if (!p.ssid.isEmpty() && p.ssid.toLowerCase(Locale.ROOT).equals(clean)) {
                return p;
            }
        }
        return null;
    }

    public List<Profile> getAll() {
        return Collections.unmodifiableList(new ArrayList<>(profiles));
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        for (int i = 0; i < profiles.size(); i++) {
            Profile p = profiles.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"name\":").append(DnsProviderCodec.quoteJson(p.name))
                    .append(",\"ssid\":").append(DnsProviderCodec.quoteJson(p.ssid))
                    .append(",\"provider\":").append(DnsProviderCodec.quoteJson(p.defaultProviderId))
                    .append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    public static NetworkProfileStore fromJson(String json) {
        NetworkProfileStore store = new NetworkProfileStore();
        if (json == null || json.trim().isEmpty()) {
            return store;
        }
        Object parsed = DnsProviderCodec.parseJson(json);
        if (!(parsed instanceof List)) {
            return store;
        }
        for (Object item : (List<?>) parsed) {
            if (!(item instanceof Map)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) item;
            Object n = m.get("name");
            Object s = m.get("ssid");
            Object p = m.get("provider");
            if (n instanceof String) {
                try {
                    store.saveProfile(
                            (String) n,
                            s instanceof String ? (String) s : "",
                            p instanceof String ? (String) p : "");
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        return store;
    }
}
