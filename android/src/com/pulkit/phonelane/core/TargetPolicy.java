package com.pulkit.phonelane.core;

import java.net.Inet6Address;
import java.net.InetAddress;

/** Policy deciding whether a resolved target IP address must be refused. */
public interface TargetPolicy {
    boolean isBlockedAddress(InetAddress address);

    TargetPolicy DEFAULT = address -> {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int b0 = raw[0] & 0xFF;
            int b1 = raw[1] & 0xFF;
            return b0 == 100 && b1 >= 64 && b1 <= 127;
        }
        if (address instanceof Inet6Address && raw.length == 16) {
            return (raw[0] & 0xFE) == 0xFC;
        }
        return false;
    };
}
