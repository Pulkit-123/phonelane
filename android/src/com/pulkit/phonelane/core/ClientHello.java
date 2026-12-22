package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Parses the start of a TLS stream far enough to read the server name (SNI). */
final class ClientHello {
    enum Status {
        /** Could still become a ClientHello; wait for more bytes. */
        NEED_MORE,
        NOT_HELLO,
        COMPLETE
    }

    private static final int TYPE_HANDSHAKE = 22;
    private static final int MAX_RECORD_BYTES = 16_384 + 256;
    private static final int MAX_HANDSHAKE_BYTES = 65_536;
    private static final int MAX_HOST_CHARS = 253;

    final Status status;
    /** Lower-case server name, or null when absent or unusable. */
    final String sni;

    private ClientHello(Status status, String sni) {
        this.status = status;
        this.sni = sni;
    }

    private static final ClientHello MORE = new ClientHello(Status.NEED_MORE, null);
    private static final ClientHello NO = new ClientHello(Status.NOT_HELLO, null);

    static ClientHello parse(byte[] data) {
        if (data == null) {
            return NO;
        }
        ByteArrayOutputStream handshake = new ByteArrayOutputStream();
        byte[] hsHead = new byte[4];
        int hsHeadLen = 0;
        int pos = 0;
        while (pos < data.length) {
            int recordStatus = checkRecordHeader(data, pos);
            if (recordStatus != 0) {
                return recordStatus < 0 ? NO : MORE;
            }
            int len = ((data[pos + 3] & 0xFF) << 8) | (data[pos + 4] & 0xFF);
            int available = Math.min(len, data.length - pos - 5);
            hsHeadLen = copyHead(data, pos + 5, available, hsHead, hsHeadLen);
            if (!appendRecord(handshake, data, pos + 5, available, hsHead, hsHeadLen)) {
                return NO;
            }
            if (available < len) {
                return MORE;
            }
            pos += 5 + len;
            ClientHello done = checkComplete(handshake, hsHead, hsHeadLen);
            if (done != null) {
                return done;
            }
        }
        return MORE;
    }

    private static ClientHello checkComplete(
            ByteArrayOutputStream handshake, byte[] hsHead, int hsHeadLen) {
        if (hsHeadLen < 4) {
            return null;
        }
        int needed = 4 + handshakeLength(hsHead);
        if (needed > MAX_HANDSHAKE_BYTES + 4) {
            return NO;
        }
        return handshake.size() >= needed ? readHandshake(handshake.toByteArray()) : null;
    }

    private static int checkRecordHeader(byte[] data, int pos) {
        if (data[pos] != TYPE_HANDSHAKE || (pos + 1 < data.length && data[pos + 1] != 3)) {
            return -1;
        }
        if (pos + 5 > data.length) {
            return 1;
        }
        int len = ((data[pos + 3] & 0xFF) << 8) | (data[pos + 4] & 0xFF);
        return (len == 0 || len > MAX_RECORD_BYTES) ? -1 : 0;
    }

    private static boolean appendRecord(
            ByteArrayOutputStream handshake, byte[] data, int off, int available, byte[] hsHead, int hsHeadLen) {
        if ((hsHeadLen > 0 && hsHead[0] != 1) || handshake.size() + available > MAX_HANDSHAKE_BYTES) {
            return false;
        }
        handshake.write(data, off, available);
        return true;
    }

    private static int copyHead(byte[] src, int off, int len, byte[] head, int headLen) {
        int take = Math.min(len, head.length - headLen);
        if (take > 0) {
            System.arraycopy(src, off, head, headLen, take);
            headLen += take;
        }
        return headLen;
    }

    private static int handshakeLength(byte[] hs) {
        return ((hs[1] & 0xFF) << 16) | ((hs[2] & 0xFF) << 8) | (hs[3] & 0xFF);
    }

    private static ClientHello readHandshake(byte[] hs) {
        if (hs.length > 0 && hs[0] != 1) {
            return NO;
        }
        if (hs.length < 4) {
            return MORE;
        }
        int len = ((hs[1] & 0xFF) << 16) | ((hs[2] & 0xFF) << 8) | (hs[3] & 0xFF);
        if (hs.length < 4 + len) {
            return MORE;
        }
        try {
            return new ClientHello(Status.COMPLETE, readSni(ByteBuffer.wrap(hs, 4, len).slice()));
        } catch (BufferUnderflowException | IllegalArgumentException malformed) {
            return NO;
        }
    }

    private static String readSni(ByteBuffer body) {
        skip(body, 2 + 32);
        skip(body, body.get() & 0xFF);
        skip(body, body.getShort() & 0xFFFF);
        skip(body, body.get() & 0xFF);
        if (!body.hasRemaining()) {
            return null;
        }
        ByteBuffer extensions = take(body, body.getShort() & 0xFFFF);
        while (extensions.hasRemaining()) {
            int type = extensions.getShort() & 0xFFFF;
            ByteBuffer value = take(extensions, extensions.getShort() & 0xFFFF);
            if (type == 0) {
                return readHostName(take(value, value.getShort() & 0xFFFF));
            }
        }
        return null;
    }

    private static String readHostName(ByteBuffer list) {
        while (list.hasRemaining()) {
            int nameType = list.get() & 0xFF;
            ByteBuffer name = take(list, list.getShort() & 0xFFFF);
            if (nameType == 0) {
                String host = StandardCharsets.US_ASCII.decode(name).toString().toLowerCase(java.util.Locale.ROOT);
                boolean usable = host.length() <= MAX_HOST_CHARS
                        && host.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*");
                return usable ? host : null;
            }
        }
        return null;
    }

    private static void skip(ByteBuffer buf, int count) {
        take(buf, count);
    }

    /** Consumes {@code count} bytes and returns them as their own buffer. */
    private static ByteBuffer take(ByteBuffer buf, int count) {
        if (count > buf.remaining()) {
            throw new BufferUnderflowException();
        }
        ByteBuffer part = buf.slice();
        part.limit(count);
        buf.position(buf.position() + count);
        return part;
    }
}
