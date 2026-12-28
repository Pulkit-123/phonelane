package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Pure saved Private DNS provider list, per-app mapping, undo support, and migration. */
public final class DnsProviderStore {
    public static final String CLOUDFLARE_ID = "cloudflare";
    public static final String GOOGLE_ID = "google";
    public static final String QUAD9_ID = "quad9";
    public static final int DOT_PORT = 853;
    public static final int DOH_DEFAULT_PORT = 443;
    public static final int MAX_NAME_LEN = 60;
    public static final int MAX_ADDR_LEN = 512;

    public static final String ERR_INVALID_ADDRESS =
            "Enter a name such as dns.google, or an https:// address.";
    public static final String ERR_EMPTY_NAME = "Enter a name for this provider.";
    public static final String ERR_NAME_TOO_LONG =
            "Provider name must be at most " + MAX_NAME_LEN + " characters.";
    public static final String ERR_DUPLICATE_ADDRESS =
            "A provider with this address is already saved.";
    public static final String ERR_REMOVE_BUILTIN = "Built-in providers cannot be removed.";
    public static final String ERR_NOT_FOUND = "Provider not found.";

    public enum Kind {
        DOH,
        DOT
    }

    /** Immutable saved provider entry with parsed transport target. */
    public static final class Provider {
        public final String id;
        public final String name;
        public final String address;
        public final Kind kind;
        public final String host;
        public final int port;
        public final String path;
        public final boolean builtin;

        Provider(String id, String name, ParsedAddress parsed, boolean builtin) {
            this.id = id;
            this.name = name;
            this.address = parsed.canonical;
            this.kind = parsed.kind;
            this.host = parsed.host;
            this.port = parsed.port;
            this.path = parsed.path;
            this.builtin = builtin;
        }

        public boolean isDoh() {
            return kind == Kind.DOH;
        }

        public String failureTargetKey() {
            return (isDoh() ? "doh:" : "dot:") + address.toLowerCase(Locale.ROOT);
        }
    }

    /** Parsed and normalized provider address. */
    public static final class ParsedAddress {
        public final Kind kind;
        public final String host;
        public final int port;
        public final String path;
        public final String canonical;

        ParsedAddress(Kind kind, String host, int port, String path, String canonical) {
            this.kind = kind;
            this.host = host;
            this.port = port;
            this.path = path;
            this.canonical = canonical;
        }
    }

    /** Snapshot returned by removeProvider so Undo restores both provider and app switches. */
    public static final class RemovedProvider {
        public final Provider provider;
        public final List<String> affectedApps;

        RemovedProvider(Provider provider, List<String> affectedApps) {
            this.provider = provider;
            this.affectedApps = Collections.unmodifiableList(affectedApps);
        }
    }

    private static final List<Provider> BUILTINS = buildBuiltins();

    private final List<Provider> customProviders = new ArrayList<>();
    private final Map<String, String> appProviders = new LinkedHashMap<>();
    private String lastPickedProviderId = "";

    private static List<Provider> buildBuiltins() {
        List<Provider> list = new ArrayList<>();
        list.add(new Provider(
                CLOUDFLARE_ID, "Cloudflare", parseAddress("https://1.1.1.1/dns-query"), true));
        list.add(new Provider(
                GOOGLE_ID, "Google", parseAddress("https://8.8.8.8/dns-query"), true));
        list.add(new Provider(
                QUAD9_ID, "Quad9", parseAddress("dns.quad9.net"), true));
        return Collections.unmodifiableList(list);
    }

    public static List<Provider> builtinProviders() {
        return BUILTINS;
    }

    public static String validateName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException(ERR_EMPTY_NAME);
        }
        String name = raw.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException(ERR_EMPTY_NAME);
        }
        if (name.length() > MAX_NAME_LEN) {
            throw new IllegalArgumentException(ERR_NAME_TOO_LONG);
        }
        return name;
    }

    /**
     * Validates https://host-or-ip/path (DoH) or bare hostname (DoT :853).
     * Bare IP addresses are refused per the phone specification.
     */
    public static ParsedAddress parseAddress(String raw) {
        return DnsProviderCodec.parseAddress(raw);
    }

    public static boolean isIpLiteral(String host) {
        return DnsProviderCodec.isIpLiteral(host);
    }

    public List<Provider> getAllProviders() {
        List<Provider> all = new ArrayList<>(BUILTINS.size() + customProviders.size());
        all.addAll(BUILTINS);
        all.addAll(customProviders);
        return all;
    }

    public Provider getProviderById(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        for (Provider p : BUILTINS) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        for (Provider p : customProviders) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        return null;
    }

    public Provider findByAddress(String canonicalAddress) {
        if (canonicalAddress == null || canonicalAddress.isEmpty()) {
            return null;
        }
        for (Provider p : getAllProviders()) {
            if (p.address.equalsIgnoreCase(canonicalAddress)) {
                return p;
            }
        }
        return null;
    }

    public Provider addProvider(String rawName, String rawAddress) {
        String name = validateName(rawName);
        ParsedAddress parsed = parseAddress(rawAddress);
        if (findByAddress(parsed.canonical) != null) {
            throw new IllegalArgumentException(ERR_DUPLICATE_ADDRESS);
        }
        String id = "p_" + UUID.randomUUID().toString().substring(0, 8);
        Provider provider = new Provider(id, name, parsed, false);
        customProviders.add(provider);
        return provider;
    }

    public RemovedProvider removeProvider(String providerId) {
        String id = providerId == null ? "" : providerId.trim();
        if (isBuiltinId(id)) {
            throw new IllegalArgumentException(ERR_REMOVE_BUILTIN);
        }
        Provider removed = null;
        for (int i = 0; i < customProviders.size(); i++) {
            if (customProviders.get(i).id.equals(id)) {
                removed = customProviders.remove(i);
                break;
            }
        }
        if (removed == null) {
            throw new IllegalArgumentException(ERR_NOT_FOUND);
        }
        List<String> affected = new ArrayList<>();
        for (Map.Entry<String, String> entry : new ArrayList<>(appProviders.entrySet())) {
            if (id.equals(entry.getValue())) {
                appProviders.remove(entry.getKey());
                affected.add(entry.getKey());
            }
        }
        if (id.equals(lastPickedProviderId)) {
            lastPickedProviderId = "";
        }
        return new RemovedProvider(removed, affected);
    }

    public Provider restoreProvider(RemovedProvider removed) {
        if (removed == null || removed.provider == null || isBuiltinId(removed.provider.id)) {
            throw new IllegalArgumentException(ERR_NOT_FOUND);
        }
        Provider p = removed.provider;
        if (getProviderById(p.id) == null) {
            // The same address may have been added again since; a second copy would be lost on reload.
            Provider same = findByAddress(p.address);
            if (same != null) {
                p = same;
            } else {
                ParsedAddress parsed = parseAddress(p.address);
                customProviders.add(new Provider(p.id, validateName(p.name), parsed, false));
            }
        }
        for (String pkg : removed.affectedApps) {
            if (pkg != null && !pkg.isEmpty() && !appProviders.containsKey(pkg)) {
                appProviders.put(pkg, p.id);
            }
        }
        return getProviderById(p.id);
    }

    public String getDefaultProviderId() {
        if (!lastPickedProviderId.isEmpty() && getProviderById(lastPickedProviderId) != null) {
            return lastPickedProviderId;
        }
        return CLOUDFLARE_ID;
    }

    public String getLastPickedProviderId() {
        return lastPickedProviderId;
    }

    public boolean isAppEnabled(String pkg) {
        return pkg != null && appProviders.containsKey(pkg);
    }

    /** One uid can own several packages; the one with Private DNS on decides for all of them. */
    public String packageForDns(String[] uidPackages) {
        if (uidPackages == null || uidPackages.length == 0) {
            return null;
        }
        for (String pkg : uidPackages) {
            if (isAppEnabled(pkg)) {
                return pkg;
            }
        }
        return uidPackages[0];
    }

    public String getAppProviderId(String pkg) {
        return pkg == null ? null : appProviders.get(pkg);
    }

    public Provider getAppProvider(String pkg) {
        String id = getAppProviderId(pkg);
        return id == null ? null : getProviderById(id);
    }

    public void setAppProvider(String pkg, String providerId) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        String id = providerId == null ? "" : providerId.trim();
        if (id.isEmpty()) {
            appProviders.remove(pkg);
            return;
        }
        if (getProviderById(id) == null) {
            throw new IllegalArgumentException(ERR_NOT_FOUND);
        }
        appProviders.put(pkg, id);
        lastPickedProviderId = id;
    }

    public Set<String> getEnabledApps() {
        return new LinkedHashSet<>(appProviders.keySet());
    }

    public boolean hasAnyEnabledApp(String excludePkg) {
        for (String pkg : appProviders.keySet()) {
            if (!pkg.equals(excludePkg)) {
                return true;
            }
        }
        return false;
    }

    /** Returns the first provider in list order that is used by any enabled app, or null. */
    public Provider firstActiveProviderInListOrder(String excludePkg) {
        Set<String> activeIds = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : appProviders.entrySet()) {
            if (!entry.getKey().equals(excludePkg)) {
                activeIds.add(entry.getValue());
            }
        }
        if (activeIds.isEmpty()) {
            return null;
        }
        for (Provider p : getAllProviders()) {
            if (activeIds.contains(p.id)) {
                return p;
            }
        }
        return null;
    }

    /**
     * Returns true iff every app in the tunnel has the exact same DNS choice
     * (all plain DNS, or all using the same provider ID).
     */
    public boolean hasUniformDnsChoice(Set<String> tunnelApps) {
        if (tunnelApps == null || tunnelApps.size() <= 1) {
            return true;
        }
        String firstChoice = null;
        for (String pkg : tunnelApps) {
            String pid = appProviders.get(pkg);
            String choice = pid == null ? "" : pid;
            if (firstChoice == null) {
                firstChoice = choice;
            } else if (!firstChoice.equals(choice)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Migrates legacy single-provider settings: merges only on identical canonical address,
     * otherwise keeps the old hostname as a saved provider named after its hostname.
     */
    public static DnsProviderStore migrateLegacy(
            String legacyProviderAddress, Set<String> legacyDnsApps) {
        DnsProviderStore store = new DnsProviderStore();
        String migratedId = store.ensureProviderFromLegacy(legacyProviderAddress);
        if (migratedId != null && legacyDnsApps != null) {
            for (String pkg : legacyDnsApps) {
                if (pkg != null && !pkg.isEmpty()) {
                    store.appProviders.put(pkg, migratedId);
                }
            }
        }
        return store;
    }

    /** Adds a hostname or https:// address if valid and not already saved; returns its ID or null. */
    public String ensureProviderFromLegacy(String rawAddress) {
        if (rawAddress == null || rawAddress.trim().isEmpty()) {
            return null;
        }
        ParsedAddress parsed;
        try {
            parsed = parseAddress(rawAddress);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Provider existing = findByAddress(parsed.canonical);
        if (existing != null) {
            return existing.id;
        }
        String displayName = parsed.canonical.length() > MAX_NAME_LEN
                ? parsed.canonical.substring(0, MAX_NAME_LEN)
                : parsed.canonical;
        return addProvider(displayName, parsed.canonical).id;
    }

    private static boolean isBuiltinId(String id) {
        for (Provider p : BUILTINS) {
            if (p.id.equals(id)) {
                return true;
            }
        }
        return false;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"lastPicked\":").append(DnsProviderCodec.quoteJson(lastPickedProviderId));
        sb.append(",\"providers\":[");
        for (int i = 0; i < customProviders.size(); i++) {
            Provider p = customProviders.get(i);
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"id\":").append(DnsProviderCodec.quoteJson(p.id))
                    .append(",\"name\":").append(DnsProviderCodec.quoteJson(p.name))
                    .append(",\"address\":").append(DnsProviderCodec.quoteJson(p.address))
                    .append('}');
        }
        sb.append("],\"apps\":{");
        boolean first = true;
        for (Map.Entry<String, String> e : appProviders.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(DnsProviderCodec.quoteJson(e.getKey()))
                    .append(':')
                    .append(DnsProviderCodec.quoteJson(e.getValue()));
        }
        sb.append("}}");
        return sb.toString();
    }

    public static DnsProviderStore fromJson(String json) {
        DnsProviderStore store = new DnsProviderStore();
        if (json == null || json.trim().isEmpty()) {
            return store;
        }
        Object parsed = DnsProviderCodec.parseJson(json);
        if (!(parsed instanceof Map)) {
            return store;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) parsed;
        Object lp = root.get("lastPicked");
        if (lp instanceof String) {
            store.lastPickedProviderId = (String) lp;
        }
        loadCustomProviders(store, root.get("providers"));
        loadAppMappings(store, root.get("apps"));
        return store;
    }

    private static void loadCustomProviders(DnsProviderStore store, Object rawList) {
        if (!(rawList instanceof List)) {
            return;
        }
        for (Object item : (List<?>) rawList) {
            if (!(item instanceof Map)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> entry = (Map<String, Object>) item;
            String id = strField(entry, "id");
            String name = strField(entry, "name");
            String addr = strField(entry, "address");
            if (id.isEmpty() || name.isEmpty() || addr.isEmpty() || isBuiltinId(id)) {
                continue;
            }
            try {
                ParsedAddress pa = parseAddress(addr);
                if (store.getProviderById(id) == null && store.findByAddress(pa.canonical) == null) {
                    store.customProviders.add(new Provider(id, validateName(name), pa, false));
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private static void loadAppMappings(DnsProviderStore store, Object rawApps) {
        if (!(rawApps instanceof Map)) {
            return;
        }
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) rawApps).entrySet()) {
            if (entry.getKey() instanceof String && entry.getValue() instanceof String) {
                String pkg = (String) entry.getKey();
                String pid = (String) entry.getValue();
                if (!pkg.isEmpty() && !pid.isEmpty()) {
                    store.appProviders.put(pkg, pid);
                }
            }
        }
    }

    private static String strField(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return val instanceof String ? ((String) val).trim() : "";
    }
}
