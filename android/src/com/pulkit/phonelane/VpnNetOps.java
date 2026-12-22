package com.pulkit.phonelane;

import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.os.Process;
import android.system.OsConstants;
import com.pulkit.phonelane.core.DnsForwarder;
import com.pulkit.phonelane.core.DotClient;
import com.pulkit.phonelane.core.IpPacket;
import com.pulkit.phonelane.core.RoutePath;
import com.pulkit.phonelane.core.TcpForwarder;
import com.pulkit.phonelane.core.TunRouter;
import com.pulkit.phonelane.core.UdpNatForwarder;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;

/** Bridges PhoneVpnService, AndroidNetworkBackend, and VpnState to pure-Java core interfaces. */
final class VpnNetOps {
    private final PhoneVpnService service;
    private final ConnectivityManager cm;
    private final AndroidNetworkBackend backend;
    private final Runnable onCellularUsed;
    private final Runnable onLimitReached;

    VpnNetOps(
            PhoneVpnService service,
            ConnectivityManager cm,
            AndroidNetworkBackend backend,
            Runnable onCellularUsed,
            Runnable onLimitReached) {
        this.service = service;
        this.cm = cm;
        this.backend = backend;
        this.onCellularUsed = onCellularUsed;
        this.onLimitReached = onLimitReached;
    }

    DotClient.Transport dotTransport() {
        return new DotClient.Transport() {
            @Override
            public InetAddress[] resolve(RoutePath path, String host) throws IOException {
                if (path == RoutePath.CELLULAR && VpnState.isMonthlyLimitReachedFast()) {
                    throw new IOException("Monthly mobile data limit reached");
                }
                markCellularIfUsed(path);
                return backend.resolve(path, host);
            }

            @Override
            public Socket createSocket(RoutePath path) throws IOException {
                if (path == RoutePath.CELLULAR && VpnState.isMonthlyLimitReachedFast()) {
                    throw new IOException("Monthly mobile data limit reached");
                }
                markCellularIfUsed(path);
                Socket s = backend.createSocket(path);
                if (!service.protect(s)) {
                    s.close();
                    throw new IOException("Failed to protect DoT socket");
                }
                return s;
            }
        };
    }

    DnsForwarder.NetworkOps dnsNetOps() {
        return new DnsForwarder.NetworkOps() {
            @Override
            public boolean isWifiAvailable() {
                return backend.isWifiAvailable();
            }

            @Override
            public boolean isCellularAvailable() {
                return backend.isCellularAvailable() && !VpnState.isMonthlyLimitReachedFast();
            }

            @Override
            public String currentWifiKey() {
                return backend.getCurrentWifiKey();
            }

            @Override
            public byte[] forwardPlainDns(byte[] query) throws IOException {
                return sendPlainUdpDns(query);
            }

            @Override
            public void recordCellularBytes(long bytes) {
                VpnState.recordDnsCellularBytesFast(bytes);
                if (VpnState.isMonthlyLimitReachedFast()) {
                    onLimitReached.run();
                }
            }
        };
    }

    TunRouter.DnsPolicyLookup dnsPolicyLookup() {
        return new TunRouter.DnsPolicyLookup() {
            @Override
            public boolean shouldUsePrivateDns(IpPacket.FlowKey flow) {
                String pkg = resolvePackage(OsConstants.IPPROTO_UDP, flow);
                if (pkg == null) {
                    return VpnState.hasAnyPrivateDnsApp(service);
                }
                return VpnState.isPrivateDnsApp(service, pkg);
            }

            @Override
            public String providerHost() {
                return VpnState.getProviderHost(service);
            }
        };
    }

    TcpForwarder.NetworkOps tcpNetOps() {
        return new TcpForwarder.NetworkOps() {
            @Override
            public boolean isWifiAvailable() {
                return backend.isWifiAvailable();
            }

            @Override
            public boolean isCellularAvailable() {
                return backend.isCellularAvailable() && !VpnState.isMonthlyLimitReachedFast();
            }

            @Override
            public String currentWifiKey() {
                return backend.getCurrentWifiKey();
            }

            @Override
            public Socket createSocket(RoutePath path) throws IOException {
                if (path == RoutePath.CELLULAR && VpnState.isMonthlyLimitReachedFast()) {
                    throw new IOException("Monthly mobile data limit reached");
                }
                markCellularIfUsed(path);
                Socket s = backend.createSocket(path);
                if (!service.protect(s)) {
                    s.close();
                    throw new IOException("Failed to protect TCP socket");
                }
                return s;
            }

            @Override
            public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey flow) {
                String pkg = resolvePackage(OsConstants.IPPROTO_TCP, flow);
                boolean fb = pkg != null && VpnState.isFallbackApp(service, pkg);
                return new TcpForwarder.AppPolicy(pkg == null ? "" : pkg, fb);
            }

            @Override
            public void recordBytes(String pkg, RoutePath path, long bytes) {
                markCellularIfUsed(path);
                VpnState.getStats().record(pkg, path, bytes);
                VpnState.recordAppBytesFast(pkg, path, bytes);
                if (path == RoutePath.CELLULAR && VpnState.isMonthlyLimitReachedFast()) {
                    onLimitReached.run();
                }
            }

            @Override
            public void recordBlock(String host) {
                VpnState.getStats().recordBlock(host);
            }
        };
    }

    UdpNatForwarder.NetworkOps udpNetOps() {
        return new UdpNatForwarder.NetworkOps() {
            @Override
            public DatagramSocket createDatagramSocket() throws IOException {
                DatagramSocket s = new DatagramSocket();
                if (!service.protect(s)) {
                    s.close();
                    throw new IOException("Failed to protect UDP socket");
                }
                return s;
            }

            @Override
            public TcpForwarder.AppPolicy policyForFlow(IpPacket.FlowKey flow) {
                String pkg = resolvePackage(OsConstants.IPPROTO_UDP, flow);
                boolean fb = pkg != null && VpnState.isFallbackApp(service, pkg);
                return new TcpForwarder.AppPolicy(pkg == null ? "" : pkg, fb);
            }

            @Override
            public void recordBytes(String pkg, RoutePath path, long bytes) {
                VpnState.getStats().record(pkg, path, bytes);
                VpnState.recordAppBytesFast(pkg, path, bytes);
            }
        };
    }

    private byte[] sendPlainUdpDns(byte[] query) throws IOException {
        Network active = cm != null ? cm.getActiveNetwork() : null;
        InetAddress dnsAddr = findDnsServer(active);
        if (dnsAddr == null) {
            throw new IOException("No active DNS server");
        }
        try (DatagramSocket sock = new DatagramSocket()) {
            if (!service.protect(sock)) {
                throw new IOException("Failed to protect DNS socket");
            }
            if (active != null) {
                active.bindSocket(sock);
            }
            sock.setSoTimeout(3_000);
            sock.send(new DatagramPacket(query, query.length, dnsAddr, 53));
            byte[] buf = new byte[2048];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            sock.receive(resp);
            return Arrays.copyOf(resp.getData(), resp.getLength());
        }
    }

    private InetAddress findDnsServer(Network network) {
        if (cm == null || network == null) {
            return null;
        }
        LinkProperties props = cm.getLinkProperties(network);
        if (props == null) {
            return null;
        }
        List<InetAddress> servers = props.getDnsServers();
        for (InetAddress addr : servers) {
            if (addr instanceof Inet4Address) {
                return addr;
            }
        }
        return servers.isEmpty() ? null : servers.get(0);
    }

    private String resolvePackage(int proto, IpPacket.FlowKey flow) {
        if (cm == null) {
            return null;
        }
        try {
            InetSocketAddress local =
                    new InetSocketAddress(IpPacket.intToAddress(flow.srcIp), flow.srcPort);
            InetSocketAddress remote =
                    new InetSocketAddress(IpPacket.intToAddress(flow.dstIp), flow.dstPort);
            int uid = cm.getConnectionOwnerUid(proto, local, remote);
            if (uid == Process.INVALID_UID) {
                return null;
            }
            String[] pkgs = service.getPackageManager().getPackagesForUid(uid);
            return (pkgs != null && pkgs.length > 0) ? pkgs[0] : null;
        } catch (Exception e) {
            return null;
        }
    }

    private void markCellularIfUsed(RoutePath path) {
        if (path == RoutePath.CELLULAR) {
            onCellularUsed.run();
        }
    }
}
