package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;

/**
 * What one Wi-Fi flow has sent before the server answered. Exists only until then
 * ({@code TcpSession.guard} becomes null). Every method is called with the session lock held.
 */
final class EarlyGuard {
    static final int HOLD_CAP_BYTES = 16 * 1024;

    final String wifiKey;
    private final ByteArrayOutputStream held = new ByteArrayOutputStream();
    /** How much of {@code held} has gone to the current socket. */
    int sent;
    /** A probe or a second connection is in progress: keep holding. */
    boolean paused;
    /** The before-forwarding check is over (or never applies). */
    boolean checked;
    /** Now on mobile data because the Wi-Fi connection died. */
    boolean retried;
    /** When the complete ClientHello went out; 0 while the silence timer is off. */
    long helloSentAtMs;
    String sni;

    EarlyGuard(String wifiKey) {
        this.wifiKey = wifiKey;
    }

    void add(byte[] data) {
        held.write(data, 0, data.length);
    }

    byte[] bytes() {
        return held.toByteArray();
    }

    int size() {
        return held.size();
    }

    /** Sends what the current socket has not had yet, then passes on the app's FIN if it sent one. */
    void flush(TcpSession session, TcpForwarder.NetworkOps ops, long nowMs) {
        Socket sock = session.socket;
        byte[] all = held.toByteArray();
        if (sent < all.length) {
            try {
                sock.getOutputStream().write(all, sent, all.length - sent);
                sock.getOutputStream().flush();
                ops.recordBytes(session.packageName, session.activePath, all.length - sent);
            } catch (IOException deadSocket) {
                // The reader of this socket sees the failure and decides whether to replay.
            }
            sent = all.length;
            ClientHello hello = ClientHello.parse(all);
            if (helloSentAtMs == 0 && hello.status == ClientHello.Status.COMPLETE) {
                helloSentAtMs = nowMs;
                sni = hello.sni;
            }
        }
        if (session.clientFinSeen) {
            session.shutdownOutput();
        }
    }
}
