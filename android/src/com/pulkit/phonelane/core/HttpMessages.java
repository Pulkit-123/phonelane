package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure HTTP request parsing and response formatting helpers. */
public final class HttpMessages {
    private static final int MAX_HEADER_BYTES = 16384;

    private HttpMessages() {}

    public static final class ParsedRequest {
        public final String method;
        public final String target;
        public final String version;
        public final Map<String, String> headers;
        public final Map<String, String> rawHeaderNames;

        public ParsedRequest(
                String method,
                String target,
                String version,
                Map<String, String> headers,
                Map<String, String> rawHeaderNames) {
            this.method = method;
            this.target = target;
            this.version = version;
            this.headers = headers;
            this.rawHeaderNames = rawHeaderNames;
        }
    }

    public static final class HostPort {
        public final String host;
        public final int port;
        public final String originTarget;

        public HostPort(String host, int port, String originTarget) {
            this.host = host;
            this.port = port;
            this.originTarget = originTarget;
        }
    }

    public static ParsedRequest readRequest(InputStream in) throws IOException {
        String headerBlock = readHeaderBlock(in);
        if (headerBlock == null) {
            return null;
        }
        String[] lines = headerBlock.split("\r\n");
        if (lines.length == 0 || lines[0].isEmpty()) {
            return null;
        }
        String[] parts = lines[0].split(" ", 3);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty()
                || !parts[2].startsWith("HTTP/") || hasCrOrLf(lines[0])) {
            throw new IOException("Malformed request line");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        Map<String, String> rawNames = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (hasCrOrLf(line)) {
                throw new IOException("Invalid CR/LF in header");
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            String lower = name.toLowerCase(Locale.ROOT);
            headers.put(lower, value);
            rawNames.put(lower, name);
        }
        return new ParsedRequest(parts[0], parts[1], parts[2], headers, rawNames);
    }

    private static boolean hasCrOrLf(String s) {
        return s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0;
    }

    private static String readHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        while (buf.size() < MAX_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                if (buf.size() == 0) {
                    return null;
                }
                throw new IOException("Truncated HTTP headers");
            }
            buf.write(b);
            state = nextCrlfState(state, b);
            if (state == 4) {
                String raw = buf.toString(StandardCharsets.ISO_8859_1);
                return raw.substring(0, raw.length() - 4);
            }
        }
        throw new IOException("HTTP headers too large");
    }

    private static int nextCrlfState(int state, int b) {
        if ((state == 0 || state == 2) && b == '\r') {
            return state + 1;
        }
        if ((state == 1 || state == 3) && b == '\n') {
            return state + 1;
        }
        return b == '\r' ? 1 : 0;
    }

    public static HostPort parseConnectTarget(String target) {
        if (target == null || target.isEmpty()) {
            return null;
        }
        if (target.startsWith("[")) {
            int close = target.indexOf(']');
            if (close < 0 || close + 2 >= target.length() || target.charAt(close + 1) != ':') {
                return null;
            }
            String host = target.substring(1, close);
            if (host.isEmpty() || hasControlOrSpace(host)) {
                return null;
            }
            Integer port = parsePort(target.substring(close + 2));
            return port == null ? null : new HostPort(host, port, target);
        }
        int colon = target.lastIndexOf(':');
        if (colon <= 0 || colon + 1 >= target.length()) {
            return null;
        }
        String host = target.substring(0, colon);
        if (hasControlOrSpace(host)) {
            return null;
        }
        Integer port = parsePort(target.substring(colon + 1));
        return port == null ? null : new HostPort(host, port, target);
    }

    private static boolean hasControlOrSpace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) <= ' ') {
                return true;
            }
        }
        return false;
    }

    public static HostPort parsePlainHttpTarget(String target) {
        if (target == null || !target.toLowerCase(Locale.ROOT).startsWith("http://")) {
            return null;
        }
        try {
            URI uri = URI.create(target);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return null;
            }
            int port = uri.getPort() == -1 ? 80 : uri.getPort();
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            if (uri.getRawQuery() != null) {
                path = path + "?" + uri.getRawQuery();
            }
            return new HostPort(host, port, path);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Integer parsePort(String text) {
        try {
            int port = Integer.parseInt(text);
            return (port >= 1 && port <= 65535) ? port : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static boolean isTokenEqual(String expected, String actual) {
        if (expected == null || expected.isEmpty() || actual == null || actual.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    public static String extractProxyAuthPassword(Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        String auth = headers.get("proxy-authorization");
        if (auth == null || !auth.toLowerCase(Locale.ROOT).startsWith("basic ")) {
            return null;
        }
        String b64 = auth.substring(6).trim();
        try {
            String decoded = new String(Base64.getDecoder().decode(b64), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon < 0) {
                return null;
            }
            return decoded.substring(colon + 1);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static boolean hasValidProxyAuth(Map<String, String> headers, String expectedToken) {
        if (expectedToken == null || expectedToken.isEmpty()) {
            return false;
        }
        return isTokenEqual(expectedToken, extractProxyAuthPassword(headers));
    }

    public static void sendResponse(
            OutputStream out, int code, String reason, String extraHeader, String body)
            throws IOException {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: text/plain; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        if (extraHeader != null && !extraHeader.isEmpty()) {
            sb.append(extraHeader).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes);
        out.flush();
    }

    public static void sendJson(OutputStream out, int code, String reason, String json)
            throws IOException {
        byte[] bodyBytes = json.getBytes(StandardCharsets.UTF_8);
        String header =
                "HTTP/1.1 "
                        + code
                        + " "
                        + reason
                        + "\r\n"
                        + "Content-Type: application/json; charset=utf-8\r\n"
                        + "Content-Length: "
                        + bodyBytes.length
                        + "\r\n"
                        + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.ISO_8859_1));
        out.write(bodyBytes);
        out.flush();
    }

    public static String formatStatusJson(ProxyConfig config, NetworkBackend backend) {
        return formatStatusJson(config, backend, null);
    }

    public static String formatStatusJson(
            ProxyConfig config, NetworkBackend backend, PairedLaptop laptop) {
        int hostCount = laptop != null && !laptop.getCustomMobileHosts().isEmpty()
                ? laptop.getCustomMobileHosts().size()
                : config.getCustomMobileHosts().size();
        StringBuilder sb = new StringBuilder();
        sb.append('{')
                .append("\"routingOn\":").append(config.isRoutingOn())
                .append(",\"cellularAvailable\":").append(backend.isCellularAvailable())
                .append(",\"wifiAvailable\":").append(backend.isWifiAvailable())
                .append(",\"cellularConnections\":").append(config.getCellularConnections())
                .append(",\"cellularBytes\":").append(config.getCellularBytes())
                .append(",\"normalConnections\":").append(config.getNormalConnections())
                .append(",\"normalBytes\":").append(config.getNormalBytes())
                .append(",\"proxyPort\":").append(config.getProxyPort())
                .append(",\"resetTimeoutSec\":").append(config.getIdleTimeoutMs() / 1000L)
                .append(",\"customHostCount\":").append(hostCount);
        if (laptop != null) {
            boolean limitReached = config.isLimitReached(laptop);
            long friendMb = config.getFriendLimitMb();
            long limitBytes = (laptop.isOwner() || friendMb <= 0L)
                    ? 0L
                    : (friendMb >= Long.MAX_VALUE / LaptopStore.BYTES_PER_MB
                            ? Long.MAX_VALUE
                            : friendMb * LaptopStore.BYTES_PER_MB);
            sb.append(",\"limitReached\":").append(limitReached)
                    .append(",\"laptopBytesToday\":").append(laptop.getBytesToday())
                    .append(",\"laptopLimitBytes\":").append(limitBytes)
                    .append(",\"isOwner\":").append(laptop.isOwner())
                    .append(",\"laptopName\":\"").append(LaptopStore.escapeJson(laptop.displayName())).append('"');
        }
        sb.append('}');
        return sb.toString();
    }

    public static final class ConfigUpdate {
        public final Integer resetTimeoutSec;
        public final List<String> hosts;
        public final String laptopName;

        public ConfigUpdate(Integer resetTimeoutSec, List<String> hosts) {
            this(resetTimeoutSec, hosts, null);
        }

        public ConfigUpdate(Integer resetTimeoutSec, List<String> hosts, String laptopName) {
            this.resetTimeoutSec = resetTimeoutSec;
            this.hosts = hosts;
            this.laptopName = laptopName;
        }
    }

    public static String readBody(InputStream in, Map<String, String> headers, int maxBytes)
            throws IOException {
        String lenStr = headers.get("content-length");
        if (lenStr == null || lenStr.isEmpty()) {
            return "";
        }
        int len;
        try {
            len = Integer.parseInt(lenStr.trim());
        } catch (NumberFormatException e) {
            throw new IOException("Invalid Content-Length");
        }
        if (len < 0 || len > maxBytes) {
            throw new IOException("Body length out of range");
        }
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("Unexpected EOF in request body");
            }
            off += n;
        }
        return new String(buf, StandardCharsets.UTF_8);
    }

    private static final Pattern RESET_TIMEOUT_PATTERN =
            Pattern.compile("\"resetTimeoutSec\"\\s*:\\s*(\\d+)");
    private static final Pattern HOSTS_ARRAY_PATTERN =
            Pattern.compile("\"hosts\"\\s*:\\s*\\[(.*?)]", Pattern.DOTALL);
    private static final Pattern LAPTOP_NAME_PATTERN =
            Pattern.compile("\"laptopName\"\\s*:\\s*\"([^\"]*)\"");
    private static final Pattern STRING_ITEM_PATTERN =
            Pattern.compile("\"([^\"]*)\"");

    public static ConfigUpdate parseConfigRequest(String json) {
        if (json == null || json.isEmpty()) {
            return new ConfigUpdate(null, null, null);
        }
        Integer resetSec = null;
        Matcher mReset = RESET_TIMEOUT_PATTERN.matcher(json);
        if (mReset.find()) {
            try {
                resetSec = Integer.parseInt(mReset.group(1));
            } catch (NumberFormatException ignored) {
                resetSec = null;
            }
        }
        List<String> hosts = null;
        Matcher mHosts = HOSTS_ARRAY_PATTERN.matcher(json);
        if (mHosts.find()) {
            hosts = new ArrayList<>();
            Matcher mItem = STRING_ITEM_PATTERN.matcher(mHosts.group(1));
            while (mItem.find()) {
                String h = mItem.group(1).trim();
                if (!h.isEmpty()) {
                    hosts.add(h);
                }
            }
        }
        String laptopName = null;
        Matcher mName = LAPTOP_NAME_PATTERN.matcher(json);
        if (mName.find()) {
            String trimmed = mName.group(1).trim();
            if (!trimmed.isEmpty()) {
                laptopName = trimmed;
            }
        }
        return new ConfigUpdate(resetSec, hosts, laptopName);
    }

    public static String toLowerHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toLowerHex(md.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String hmacSha256Hex(String secret, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toLowerHex(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
