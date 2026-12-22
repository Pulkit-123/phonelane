package com.pulkit.phonelane.core;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Decides which held client bytes may be sent a second time, and reads HTTP status lines. */
final class ReplayGuard {
    private static final int TYPE_CHANGE_CIPHER_SPEC = 20;
    private static final int TYPE_HANDSHAKE = 22;
    private static final int STATUS_LINE_BYTES = 12;

    private ReplayGuard() {}

    /**
     * True only for bytes that are safe to repeat: TLS handshake or change-cipher-spec records
     * (never application data, so no 0-RTT), or complete body-less HTTP GET/HEAD requests.
     */
    static boolean isReplayable(byte[] held) {
        return isTlsHandshakeOnly(held) || isHttpGetOrHead(held);
    }

    private static boolean isTlsHandshakeOnly(byte[] data) {
        if (data.length < 6 || data[0] != TYPE_HANDSHAKE || data[5] != 1) {
            return false;
        }
        int pos = 0;
        while (pos < data.length) {
            if (data[pos] != TYPE_HANDSHAKE && data[pos] != TYPE_CHANGE_CIPHER_SPEC) {
                return false;
            }
            if (pos + 1 < data.length && data[pos + 1] != 3) {
                return false;
            }
            if (pos + 5 > data.length) {
                return true;
            }
            pos += 5 + (((data[pos + 3] & 0xFF) << 8) | (data[pos + 4] & 0xFF));
        }
        return true;
    }

    static boolean isHttpGetOrHead(byte[] data) {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        int pos = 0;
        do {
            if (!text.startsWith("GET ", pos) && !text.startsWith("HEAD ", pos)) {
                return false;
            }
            int end = text.indexOf("\r\n\r\n", pos);
            if (end < 0) {
                return false;
            }
            String head = text.substring(pos, end).toLowerCase(Locale.ROOT);
            // A bare newline could end the request early on a lenient server and hide a second one.
            if (head.replace("\r\n", "").indexOf('\n') >= 0
                    || head.contains("\ncontent-length:")
                    || head.contains("\ntransfer-encoding:")) {
                return false;
            }
            pos = end + 4;
        } while (pos < text.length());
        return true;
    }

    /** True while the bytes could still turn into an HTTP status line that is not all there yet. */
    static boolean isPartialStatusLine(byte[] response) {
        if (response.length >= STATUS_LINE_BYTES) {
            return false;
        }
        String text = new String(response, StandardCharsets.ISO_8859_1);
        return "HTTP/1.".startsWith(text) || text.startsWith("HTTP/1.");
    }

    /** The HTTP/1.x status code, or -1 when the bytes do not start with one. */
    static int httpStatus(byte[] response) {
        if (response.length < STATUS_LINE_BYTES) {
            return -1;
        }
        String line = new String(response, 0, STATUS_LINE_BYTES, StandardCharsets.ISO_8859_1);
        return line.matches("HTTP/1\\.\\d \\d{3}") ? Integer.parseInt(line.substring(9)) : -1;
    }
}
