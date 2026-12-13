package com.pulkit.phonelane.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;

/** Boundary for resolving DNS and creating sockets on a chosen network path. */
public interface NetworkBackend {
    boolean isCellularAvailable();

    boolean isWifiAvailable();

    InetAddress[] resolve(RoutePath path, String host) throws IOException;

    Socket createSocket(RoutePath path) throws IOException;
}
