package com.pulkit.phonelane.core;

import java.io.IOException;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Open tunnels and when each last carried data. Silent ones are closed so that mobile data
 * can be handed back and the phone can rest; clients simply reconnect.
 */
final class IdleTunnels {
    static final class Tunnel {
        private final Socket client;
        private final Socket upstream;
        private volatile long lastByteMs = System.currentTimeMillis();

        private Tunnel(Socket client, Socket upstream) {
            this.client = client;
            this.upstream = upstream;
        }

        void touch() {
            lastByteMs = System.currentTimeMillis();
        }
    }

    private final Set<Tunnel> open = ConcurrentHashMap.newKeySet();

    Tunnel add(Socket client, Socket upstream) {
        Tunnel tunnel = new Tunnel(client, upstream);
        open.add(tunnel);
        return tunnel;
    }

    void remove(Tunnel tunnel) {
        open.remove(tunnel);
    }

    /** Closes every tunnel silent for at least idleMs and returns how many. */
    int closeSilent(long idleMs) {
        long cutoff = System.currentTimeMillis() - idleMs;
        int closed = 0;
        for (Tunnel tunnel : open) {
            if (tunnel.lastByteMs <= cutoff && open.remove(tunnel)) {
                close(tunnel.upstream);
                close(tunnel.client);
                closed++;
            }
        }
        return closed;
    }

    private static void close(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }
}
