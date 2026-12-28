package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Pure address validation, IP literal checks, and minimal JSON codec for DnsProviderStore. */
final class DnsProviderCodec {
    private static final int MAX_ADDR_LEN = DnsProviderStore.MAX_ADDR_LEN;
    private static final String ERR_ADDR = DnsProviderStore.ERR_INVALID_ADDRESS;

    private DnsProviderCodec() {}

    static DnsProviderStore.ParsedAddress parseAddress(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
        String text = raw.trim();
        if (text.isEmpty() || text.length() > MAX_ADDR_LEN) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
        if (text.regionMatches(true, 0, "https://", 0, 8)) {
            return parseDohAddress(text);
        }
        return parseDotAddress(text);
    }

    private static DnsProviderStore.ParsedAddress parseDohAddress(String text) {
        requirePrintableAsciiNoSpace(text);
        String rest = text.substring(8);
        if (rest.indexOf('#') >= 0) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
        int authEnd = minPositive(rest.indexOf('/'), rest.indexOf('?'), rest.length());
        String authority = rest.substring(0, authEnd);
        if (authority.isEmpty() || authority.indexOf('@') >= 0) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
        String[] hostPort = splitHostAndPort(authority);
        String host = normalizeHostOrIp(hostPort[0]);
        int port = parseOptionalPort(hostPort[1]);
        String path = normalizeDohPath(rest.substring(authEnd));
        String displayHost = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        String portPart = port == DnsProviderStore.DOH_DEFAULT_PORT ? "" : ":" + port;
        String canonical = "https://" + displayHost + portPart + path;
        return new DnsProviderStore.ParsedAddress(
                DnsProviderStore.Kind.DOH, host, port, path, canonical);
    }

    private static DnsProviderStore.ParsedAddress parseDotAddress(String text) {
        if (text.contains("/") || text.contains("?") || text.contains("#")
                || text.contains("://") || hasWhitespace(text) || !DnsHostname.isValid(text)) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
        String host = DnsHostname.normalize(text);
        return new DnsProviderStore.ParsedAddress(
                DnsProviderStore.Kind.DOT, host, DnsProviderStore.DOT_PORT, "", host);
    }

    private static String[] splitHostAndPort(String authority) {
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException(ERR_ADDR);
            }
            String after = authority.substring(close + 1);
            if (after.isEmpty()) {
                return new String[] {authority.substring(1, close), ""};
            }
            if (!after.startsWith(":") || after.length() == 1) {
                throw new IllegalArgumentException(ERR_ADDR);
            }
            return new String[] {authority.substring(1, close), after.substring(1)};
        }
        int colon = authority.indexOf(':');
        if (colon < 0) {
            return new String[] {authority, ""};
        }
        if (authority.indexOf(':', colon + 1) >= 0 || colon == 0 || colon == authority.length() - 1) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
        return new String[] {authority.substring(0, colon), authority.substring(colon + 1)};
    }

    private static String normalizeHostOrIp(String rawHost) {
        String clean = rawHost.trim().toLowerCase(Locale.ROOT);
        if (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (isValidIpv4(clean) || isValidIpv6(clean) || DnsHostname.isValid(clean)) {
            return clean;
        }
        throw new IllegalArgumentException(ERR_ADDR);
    }

    private static int parseOptionalPort(String rawPort) {
        if (rawPort.isEmpty()) {
            return DnsProviderStore.DOH_DEFAULT_PORT;
        }
        for (int i = 0; i < rawPort.length(); i++) {
            char c = rawPort.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException(ERR_ADDR);
            }
        }
        try {
            int port = Integer.parseInt(rawPort);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException(ERR_ADDR);
            }
            return port;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(ERR_ADDR);
        }
    }

    private static String normalizeDohPath(String rawPathAndQuery) {
        if (rawPathAndQuery.isEmpty()) {
            return "/";
        }
        return rawPathAndQuery.startsWith("?") ? "/" + rawPathAndQuery : rawPathAndQuery;
    }

    private static void requirePrintableAsciiNoSpace(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x20 || c >= 0x7F) {
                throw new IllegalArgumentException(ERR_ADDR);
            }
        }
    }

    private static boolean hasWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static int minPositive(int a, int b, int fallback) {
        int res = fallback;
        if (a >= 0 && a < res) {
            res = a;
        }
        if (b >= 0 && b < res) {
            res = b;
        }
        return res;
    }

    static boolean isIpLiteral(String host) {
        return host != null && !host.isEmpty() && (isValidIpv4(host) || isValidIpv6(host));
    }

    static boolean isValidIpv4(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (!isValidOctet(part)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidOctet(String part) {
        if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
            return false;
        }
        int val = 0;
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            val = val * 10 + (c - '0');
        }
        return val <= 255;
    }

    static boolean isValidIpv6(String s) {
        if (s == null || s.length() < 2 || s.indexOf(':') < 0) {
            return false;
        }
        int doubleColon = s.indexOf("::");
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 1) >= 0) {
            return false;
        }
        String[] sides = doubleColon >= 0
                ? new String[] {s.substring(0, doubleColon), s.substring(doubleColon + 2)}
                : new String[] {s};
        int groups = countIpv6Groups(sides);
        if (groups < 0) {
            return false;
        }
        return doubleColon >= 0 ? groups < 8 : groups == 8;
    }

    private static int countIpv6Groups(String[] sides) {
        int groups = 0;
        for (int idx = 0; idx < sides.length; idx++) {
            if (sides[idx].isEmpty()) {
                continue;
            }
            String[] parts = sides[idx].split(":", -1);
            for (int i = 0; i < parts.length; i++) {
                boolean allowV4 = (idx == sides.length - 1) && (i == parts.length - 1);
                if (allowV4 && parts[i].indexOf('.') >= 0) {
                    if (!isValidIpv4(parts[i])) {
                        return -1;
                    }
                    groups += 2;
                } else if (isValidHexGroup(parts[i])) {
                    groups += 1;
                } else {
                    return -1;
                }
            }
        }
        return groups;
    }

    private static boolean isValidHexGroup(String group) {
        if (group.isEmpty() || group.length() > 4) {
            return false;
        }
        for (int i = 0; i < group.length(); i++) {
            char c = group.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    static String quoteJson(String raw) {
        String s = raw == null ? "" : raw;
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else if (c == '\n') {
                sb.append("\\n");
            } else if (c == '\r') {
                sb.append("\\r");
            } else if (c == '\t') {
                sb.append("\\t");
            } else if (c < 0x20) {
                sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    static Object parseJson(String src) {
        try {
            JsonParser p = new JsonParser(src);
            Object v = p.readValue();
            p.skipWs();
            return p.pos == p.src.length() ? v : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static final class JsonParser {
        private final String src;
        private int pos;

        JsonParser(String src) {
            this.src = src;
        }

        Object readValue() {
            skipWs();
            if (pos >= src.length()) {
                throw new IllegalArgumentException("eof");
            }
            char c = src.charAt(pos);
            if (c == '{') {
                return readObject();
            }
            if (c == '[') {
                return readArray();
            }
            if (c == '"') {
                return readString();
            }
            throw new IllegalArgumentException("unexpected");
        }

        private Map<String, Object> readObject() {
            pos++;
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                String key = readString();
                skipWs();
                expect(':');
                map.put(key, readValue());
                skipWs();
                char next = nextChar();
                if (next == '}') {
                    return map;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("expected comma");
                }
            }
        }

        private List<Object> readArray() {
            pos++;
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(readValue());
                skipWs();
                char next = nextChar();
                if (next == ']') {
                    return list;
                }
                if (next != ',') {
                    throw new IllegalArgumentException("expected comma");
                }
            }
        }

        private String readString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                sb.append(c == '\\' ? readEscape() : c);
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private char readEscape() {
            char esc = nextChar();
            switch (esc) {
                case '"':
                case '\\':
                case '/':
                    return esc;
                case 'n':
                    return '\n';
                case 'r':
                    return '\r';
                case 't':
                    return '\t';
                case 'u':
                    if (pos + 4 > src.length()) {
                        throw new IllegalArgumentException("bad unicode");
                    }
                    String hex = src.substring(pos, pos + 4);
                    pos += 4;
                    return (char) Integer.parseInt(hex, 16);
                default:
                    throw new IllegalArgumentException("bad escape");
            }
        }

        private void expect(char ch) {
            if (nextChar() != ch) {
                throw new IllegalArgumentException("expected " + ch);
            }
        }

        private char nextChar() {
            if (pos >= src.length()) {
                throw new IllegalArgumentException("eof");
            }
            return src.charAt(pos++);
        }

        void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }
    }
}
