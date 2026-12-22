package com.pulkit.phonelane;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.SystemClock;
import com.pulkit.phonelane.core.NetworkBackend;
import com.pulkit.phonelane.core.RoutePath;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

/** Android ConnectivityManager-backed network resolver and socket factory. */
public final class AndroidNetworkBackend implements NetworkBackend {
    private final ConnectivityManager cm;
    private volatile Network cellularNetwork;
    private volatile Network wifiNetwork;
    private static final long CELLULAR_WAIT_MS = 8_000L;
    private final Object cellLock = new Object();
    private boolean cellRequested;
    private long cellRequestedAtMs;

    private final ConnectivityManager.NetworkCallback cellularCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    synchronized (cellLock) {
                        cellularNetwork = network;
                        cellLock.notifyAll();
                    }
                }

                @Override
                public void onLost(Network network) {
                    synchronized (cellLock) {
                        if (network.equals(cellularNetwork)) {
                            cellularNetwork = null;
                        }
                    }
                }
            };

    private final ConnectivityManager.NetworkCallback wifiCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    wifiNetwork = network;
                }

                @Override
                public void onLost(Network network) {
                    if (network.equals(wifiNetwork)) {
                        wifiNetwork = null;
                    }
                }
            };

    public AndroidNetworkBackend(Context context) {
        this.cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    public void start() {
        if (cm == null) {
            return;
        }
        NetworkRequest wifiReq = new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
        cm.registerNetworkCallback(wifiReq, wifiCallback);
    }

    /** Mobile data is requested only when a tunnel needs it, so the modem can rest. */
    public void acquireCellular() {
        synchronized (cellLock) {
            if (cellRequested || cm == null) {
                return;
            }
            NetworkRequest cellReq = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.requestNetwork(cellReq, cellularCallback);
            cellRequested = true;
            cellRequestedAtMs = SystemClock.elapsedRealtime();
        }
    }

    public void releaseCellular() {
        synchronized (cellLock) {
            if (!cellRequested) {
                return;
            }
            if (cm != null) {
                try {
                    cm.unregisterNetworkCallback(cellularCallback);
                } catch (IllegalArgumentException ignored) {
                    // Already unregistered.
                }
            }
            cellRequested = false;
            cellularNetwork = null;
            cellLock.notifyAll();
        }
    }

    private Network awaitCellular() throws IOException {
        acquireCellular();
        long deadline = SystemClock.elapsedRealtime() + CELLULAR_WAIT_MS;
        synchronized (cellLock) {
            while (cellularNetwork == null) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) {
                    throw new IOException("Cellular network unavailable");
                }
                try {
                    cellLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for mobile data");
                }
            }
            return cellularNetwork;
        }
    }

    public void stop() {
        releaseCellular();
        if (cm != null) {
            try {
                cm.unregisterNetworkCallback(wifiCallback);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
        }
        wifiNetwork = null;
    }

    @Override
    public boolean isCellularAvailable() {
        // Not asked for yet (or still connecting) counts as available; a real
        // failure shows up as a timeout in awaitCellular.
        synchronized (cellLock) {
            return cellularNetwork != null
                    || !cellRequested
                    || SystemClock.elapsedRealtime() - cellRequestedAtMs < CELLULAR_WAIT_MS;
        }
    }

    @Override
    public boolean isWifiAvailable() {
        return wifiNetwork != null;
    }

    public String getCurrentWifiKey() {
        Network wifi = wifiNetwork;
        return wifi != null ? "wifi:" + wifi.getNetworkHandle() : "wifi:none";
    }

    @Override
    public InetAddress[] resolve(RoutePath path, String host) throws IOException {
        if (path == RoutePath.CELLULAR) {
            return awaitCellular().getAllByName(host);
        }
        Network wifi = wifiNetwork;
        if (wifi != null) {
            return wifi.getAllByName(host);
        }
        return InetAddress.getAllByName(host);
    }

    @Override
    public Socket createSocket(RoutePath path) throws IOException {
        if (path == RoutePath.CELLULAR) {
            return awaitCellular().getSocketFactory().createSocket();
        }
        Network wifi = wifiNetwork;
        if (wifi != null) {
            return wifi.getSocketFactory().createSocket();
        }
        // VpnService.protect() fails on a socket with no file descriptor yet; binding creates one.
        Socket socket = new Socket();
        socket.bind(null);
        return socket;
    }
}
