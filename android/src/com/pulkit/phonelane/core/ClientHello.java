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
        ByteArrayOutputStream handshake = new ByteArrayOutputStream();
        int pos = 0;
        while (true) {
            if (pos < data.length && data[pos] != TYPE_HANDSHAKE) {
                return NO;
            }
            if (pos + 1 < data.length && data[pos + 1] != 3) {
                return NO;
            }
            if (pos + 5 > data.length) {
                return MORE;
            }
            int len = ((data[pos + 3] & 0xFF) << 8) | (data[pos + 4] & 0xFF);
            if (len == 0 || len > MAX_RECORD_BYTES) {
                return NO;
            }
            int available = Math.min(len, data.length - pos - 5);
            handshake.write(data, pos + 5, available);
            ClientHello done = readHandshake(handshake.toByteArray());
            // The whole record must be in before the hello counts as complete.
            if (done.status == Status.NOT_HELLO || available < len) {
                return done.status == Status.NOT_HELLO ? done : MORE;
            }
            if (done.status == Status.COMPLETE) {
                return done;
            }
            pos += 5 + len;
        }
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
