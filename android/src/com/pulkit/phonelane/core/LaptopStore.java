package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure logic for multi-laptop pairing list, migration, limits, auth, and serialization. */
public final class LaptopStore {
    public static final int MAX_LAPTOPS = 3;
    public static final long DEFAULT_FRIEND_LIMIT_MB = 500L;
    public static final long BYTES_PER_MB = 1024L * 1024L;

    public enum AddStatus {
        ADDED,
        UPDATED,
        LIMIT_FULL
    }

    public static final class AddResult {
        public final AddStatus status;
        public final PairedLaptop laptop;

        public AddResult(AddStatus status, PairedLaptop laptop) {
            this.status = status;
            this.laptop = laptop;
        }
    }

    private LaptopStore() {}

    public static PairedLaptop findMatching(List<PairedLaptop> laptops, String ip, String token) {
        if (laptops == null) {
            return null;
        }
        if (token != null && !token.isEmpty()) {
            for (PairedLaptop item : laptops) {
                if (HttpMessages.isTokenEqual(item.getToken(), token)) {
                    return item;
                }
            }
        }
        String normIp = normalizeIp(ip);
        if (!normIp.isEmpty()) {
            for (PairedLaptop item : laptops) {
                // Same address alone must never take over the owner's entry.
                if (!item.isOwner() && normalizeIp(item.getIp()).equals(normIp)) {
                    return item;
                }
            }
        }
        return null;
    }

    public static boolean wouldExceedLimit(List<PairedLaptop> laptops, String ip, String token) {
        if (laptops == null || laptops.size() < MAX_LAPTOPS) {
            return false;
        }
        return findMatching(laptops, ip, token) == null;
    }

    public static AddResult addOrUpdate(
            List<PairedLaptop> laptops, String ip, int port, String token, String name) {
        PairedLaptop existing = findMatching(laptops, ip, token);
        if (existing != null) {
            existing.updateEndpoint(ip, port, token, name);
            return new AddResult(AddStatus.UPDATED, existing);
        }
        if (laptops.size() >= MAX_LAPTOPS) {
            return new AddResult(AddStatus.LIMIT_FULL, null);
        }
        boolean firstLaptop = laptops.isEmpty();
        String id = UUID.randomUUID().toString();
        PairedLaptop created = new PairedLaptop(id, ip, port, token, name, firstLaptop);
        laptops.add(created);
        return new AddResult(AddStatus.ADDED, created);
    }

    public static List<PairedLaptop> migrateLegacy(
            String legacyIp, int legacyPort, String legacyToken) {
        List<PairedLaptop> result = new ArrayList<>();
        if (legacyIp == null || legacyIp.isEmpty() || legacyToken == null || legacyToken.isEmpty()) {
            return result;
        }
        result.add(new PairedLaptop(
                UUID.randomUUID().toString(), legacyIp, legacyPort, legacyToken, "", true));
        return result;
    }

    public static String normalizeIp(String addr) {
        if (addr == null) {
            return "";
        }
        String clean = addr.trim();
        if (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        if (clean.startsWith("::ffff:") || clean.startsWith("::FFFF:")) {
            clean = clean.substring(7);
        }
        int pct = clean.indexOf('%');
        if (pct >= 0) {
            clean = clean.substring(0, pct);
        }
        return clean;
    }

    public static PairedLaptop authenticate(
            List<PairedLaptop> laptops, String token, String clientIp, boolean enforceSourceIp) {
        if (laptops == null || token == null || token.isEmpty()) {
            return null;
        }
        String normClient = normalizeIp(clientIp);
        for (PairedLaptop laptop : laptops) {
            if (!HttpMessages.isTokenEqual(laptop.getToken(), token)) {
                continue;
            }
            if (!enforceSourceIp) {
                return laptop;
            }
            String normAllowed = normalizeIp(laptop.getIp());
            if (!normAllowed.isEmpty() && normAllowed.equals(normClient)) {
                return laptop;
            }
        }
        return null;
    }

    public static boolean isFriendLimitReached(PairedLaptop laptop, long friendLimitMb) {
        if (laptop == null || laptop.isOwner() || friendLimitMb <= 0L
                || friendLimitMb >= Long.MAX_VALUE / BYTES_PER_MB) {
            return false;
        }
        return laptop.getBytesToday() >= friendLimitMb * BYTES_PER_MB;
    }

    public static String rolloverDayIfNeeded(
            List<PairedLaptop> laptops, String currentDayKey, String newDayKey) {
        if (newDayKey == null || newDayKey.isEmpty()) {
            return currentDayKey == null ? "" : currentDayKey;
        }
        if (newDayKey.equals(currentDayKey)) {
            return currentDayKey;
        }
        if (laptops != null) {
            for (PairedLaptop laptop : laptops) {
                laptop.resetBytesToday();
            }
        }
        return newDayKey;
    }

    public static String toJson(List<PairedLaptop> laptops) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        if (laptops != null) {
            for (int i = 0; i < laptops.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                appendLaptopJson(sb, laptops.get(i));
            }
        }
        sb.append(']');
        return sb.toString();
    }

    private static void appendLaptopJson(StringBuilder sb, PairedLaptop item) {
        sb.append('{');
        sb.append("\"id\":\"").append(escapeJson(item.getId())).append('"');
        sb.append(",\"ip\":\"").append(escapeJson(item.getIp())).append('"');
        sb.append(",\"port\":").append(item.getPort());
        sb.append(",\"token\":\"").append(escapeJson(item.getToken())).append('"');
        sb.append(",\"name\":\"").append(escapeJson(item.getName())).append('"');
        sb.append(",\"owner\":").append(item.isOwner());
        sb.append(",\"bytesToday\":").append(item.getBytesToday());
        sb.append('}');
    }

    public static List<PairedLaptop> fromJson(String json) {
        List<PairedLaptop> list = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return list;
        }
        for (String obj : splitJsonObjects(json)) {
            PairedLaptop parsed = parseLaptopObject(obj);
            if (parsed != null) {
                list.add(parsed);
            }
        }
        return list;
    }

    private static PairedLaptop parseLaptopObject(String obj) {
        String ip = extractJsonString(obj, "ip");
        String token = extractJsonString(obj, "token");
        if (ip.isEmpty() || token.isEmpty()) {
            return null;
        }
        String id = extractJsonString(obj, "id");
        if (id.isEmpty()) {
            id = UUID.randomUUID().toString();
        }
        long rawPort = extractJsonLong(obj, "port", 8766L);
        int port = (rawPort >= 1L && rawPort <= 65535L) ? (int) rawPort : 8766;
        String name = extractJsonString(obj, "name");
        boolean owner = extractJsonBool(obj, "owner", false);
        long bytesToday = extractJsonLong(obj, "bytesToday", 0L);
        return new PairedLaptop(id, ip, port, token, name, owner, bytesToday);
    }

    private static List<String> splitJsonObjects(String json) {
        List<String> objs = new ArrayList<>();
        int i = 0;
        while (i < json.length()) {
            int start = json.indexOf('{', i);
            if (start < 0) {
                break;
            }
            int end = findObjectEnd(json, start);
            if (end < 0) {
                break;
            }
            objs.add(json.substring(start, end + 1));
            i = end + 1;
        }
        return objs;
    }

    private static int findObjectEnd(String json, int start) {
        int depth = 0;
        boolean inStr = false;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inStr) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inStr = false;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static String extractJsonString(String obj, String key) {
        Pattern p = Pattern.compile(
                "\"" + Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher m = p.matcher(obj);
        return m.find() ? unescapeJson(m.group(1)) : "";
    }

    private static long extractJsonLong(String obj, String key, long def) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)");
        Matcher m = p.matcher(obj);
        if (!m.find()) {
            return def;
        }
        try {
            return Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean extractJsonBool(String obj, String key, boolean def) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)");
        Matcher m = p.matcher(obj);
        return m.find() ? Boolean.parseBoolean(m.group(1)) : def;
    }

    public static String escapeJson(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || i + 1 >= s.length()) {
                sb.append(c);
                continue;
            }
            char next = s.charAt(++i);
            switch (next) {
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                default -> sb.append(next);
            }
        }
        return sb.toString();
    }
}
