package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure JSON export and validated import for shareable Private DNS provider presets. */
public final class PresetCodec {
    public static final int PRESET_VERSION = 1;
    public static final int MAX_PRESET_BYTES = 131_072;

    /** Validated custom provider entry from an imported preset. */
    public static final class PresetProvider {
        public final String name;
        public final String address;

        public PresetProvider(String name, String address) {
            this.name = name;
            this.address = address;
        }
    }

    /** Validated preset preview before merging into DnsProviderStore. */
    public static final class ParsedPreset {
        public final String name;
        public final List<PresetProvider> providers;
        public final List<String> skipped;

        public ParsedPreset(String name, List<PresetProvider> providers, List<String> skipped) {
            this.name = name;
            this.providers = Collections.unmodifiableList(providers);
            this.skipped = Collections.unmodifiableList(skipped);
        }
    }

    private PresetCodec() {}

    public static String exportJson(String presetName, DnsProviderStore store) {
        String cleanName = (presetName == null || presetName.trim().isEmpty())
                ? "PhoneLane preset"
                : presetName.trim();
        if (cleanName.length() > DnsProviderStore.MAX_NAME_LEN) {
            cleanName = cleanName.substring(0, DnsProviderStore.MAX_NAME_LEN);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"version\":").append(PRESET_VERSION)
                .append(",\"name\":").append(DnsProviderCodec.quoteJson(cleanName))
                .append(",\"providers\":[");
        boolean first = true;
        for (DnsProviderStore.Provider p : store.getAllProviders()) {
            if (p.builtin) {
                continue;
            }
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append("{\"name\":").append(DnsProviderCodec.quoteJson(p.name))
                    .append(",\"address\":").append(DnsProviderCodec.quoteJson(p.address))
                    .append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static ParsedPreset parseAndValidate(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("Paste a preset JSON object first.");
        }
        if (json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_PRESET_BYTES) {
            throw new IllegalArgumentException("Preset is too large (max 128 KB).");
        }
        // DnsProviderCodec.parseJson only parses strings/objects/arrays, so normalize top-level version safely.
        String trimmed = json.trim();
        if (!trimmed.startsWith("{")) {
            throw new IllegalArgumentException("Preset must be a JSON object.");
        }
        String normalized = trimmed.replaceFirst(
                "^(\\{[\\s\\S]{0,80}?\"version\"\\s*:\\s*)1(?![0-9.])", "$1\"1\"");
        Object raw = DnsProviderCodec.parseJson(normalized);
        if (!(raw instanceof Map)) {
            throw new IllegalArgumentException("Invalid JSON preset.");
        }
        Map<String, Object> root = (Map<String, Object>) raw;
        if (!"1".equals(root.get("version"))) {
            throw new IllegalArgumentException("Unsupported preset version (expected 1).");
        }
        Object rawName = root.get("name");
        String name = rawName instanceof String && !((String) rawName).trim().isEmpty()
                ? ((String) rawName).trim()
                : "Imported preset";
        List<PresetProvider> providers = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Set<String> seenAddrs = new LinkedHashSet<>();
        for (DnsProviderStore.Provider b : DnsProviderStore.builtinProviders()) {
            seenAddrs.add(b.address.toLowerCase(java.util.Locale.ROOT));
        }
        Object rawList = root.get("providers");
        if (rawList instanceof List) {
            for (Object item : (List<?>) rawList) {
                if (!(item instanceof Map)) {
                    skipped.add("Skipped non-object provider entry");
                    continue;
                }
                Map<String, Object> entry = (Map<String, Object>) item;
                String pName = strField(entry, "name");
                String pAddr = strField(entry, "address");
                try {
                    String validName = DnsProviderStore.validateName(pName);
                    DnsProviderStore.ParsedAddress pa = DnsProviderStore.parseAddress(pAddr);
                    String key = pa.canonical.toLowerCase(java.util.Locale.ROOT);
                    if (seenAddrs.add(key)) {
                        providers.add(new PresetProvider(validName, pa.canonical));
                    }
                } catch (IllegalArgumentException e) {
                    skipped.add("Skipped invalid provider: " + (pName.isEmpty() ? pAddr : pName));
                }
            }
        }
        return new ParsedPreset(name, providers, skipped);
    }

    /** Merges valid custom providers from a preset into store. Returns count added. */
    public static int mergeInto(DnsProviderStore store, ParsedPreset preset) {
        int added = 0;
        for (PresetProvider p : preset.providers) {
            if (store.findByAddress(p.address) == null) {
                store.addProvider(p.name, p.address);
                added++;
            }
        }
        return added;
    }

    private static String strField(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return val instanceof String ? ((String) val).trim() : "";
    }
}
