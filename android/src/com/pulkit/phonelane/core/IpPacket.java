package com.pulkit.phonelane.core;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** Pure Java IPv4, UDP, and TCP packet parser, builder, and checksum helper. */
public final class IpPacket {
    public static final int PROTO_TCP = 6;
    public static final int PROTO_UDP = 17;
    public static final int TCP_FIN = 0x01;
    public static final int TCP_SYN = 0x02;
    public static final int TCP_RST = 0x04;
    public static final int TCP_PSH = 0x08;
    public static final int TCP_ACK = 0x10;

    private IpPacket() {}

    /** Immutable 4-tuple identifying an IPv4 transport flow. */
    public static final class FlowKey {
        public final int srcIp;
        public final int dstIp;
        public final int srcPort;
        public final int dstPort;

        public FlowKey(int srcIp, int dstIp, int srcPort, int dstPort) {
            this.srcIp = srcIp;
            this.dstIp = dstIp;
            this.srcPort = srcPort;
            this.dstPort = dstPort;
        }

        public FlowKey reversed() {
            return new FlowKey(dstIp, srcIp, dstPort, srcPort);
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof FlowKey)) {
                return false;
            }
            FlowKey other = (FlowKey) o;
            return srcIp == other.srcIp && dstIp == other.dstIp
                    && srcPort == other.srcPort && dstPort == other.dstPort;
        }

        @Override
        public int hashCode() {
            int h = srcIp;
            h = 31 * h + dstIp;
            h = 31 * h + srcPort;
            return 31 * h + dstPort;
        }
    }

    /** Parsed IPv4 + UDP/TCP header fields and payload slice. */
    public static final class Parsed {
        public final int protocol;
        public final FlowKey flow;
        public final int payloadOffset;
        public final int payloadLen;
        public final long tcpSeq;
        public final long tcpAck;
        public final int tcpFlags;
        public final int tcpWindow;

        Parsed(
                int protocol,
                FlowKey flow,
                int payloadOffset,
                int payloadLen,
                long tcpSeq,
                long tcpAck,
                int tcpFlags,
                int tcpWindow) {
            this.protocol = protocol;
            this.flow = flow;
            this.payloadOffset = payloadOffset;
            this.payloadLen = payloadLen;
            this.tcpSeq = tcpSeq;
            this.tcpAck = tcpAck;
            this.tcpFlags = tcpFlags;
            this.tcpWindow = tcpWindow;
        }

        public byte[] copyPayload(byte[] packet) {
            return Arrays.copyOfRange(packet, payloadOffset, payloadOffset + payloadLen);
        }
    }

    public static Parsed parse(byte[] buf, int len) {
        if (buf == null || len < 20 || len > buf.length) {
            return null;
        }
        int version = (buf[0] >>> 4) & 0x0F;
        int ihl = (buf[0] & 0x0F) * 4;
        if (version != 4 || ihl < 20 || len < ihl) {
            return null;
        }
        int totalLen = readU16(buf, 2);
        if (totalLen < ihl || totalLen > len || (readU16(buf, 6) & 0x3FFF) != 0) {
            return null;
        }
        int proto = buf[9] & 0xFF;
        int srcIp = readI32(buf, 12);
        int dstIp = readI32(buf, 16);
        if (proto == PROTO_UDP) {
            return parseUdp(buf, ihl, totalLen, srcIp, dstIp);
        }
        if (proto == PROTO_TCP) {
            return parseTcp(buf, ihl, totalLen, srcIp, dstIp);
        }
        return null;
    }

    private static Parsed parseUdp(byte[] buf, int ihl, int totalLen, int srcIp, int dstIp) {
        if (totalLen < ihl + 8) {
            return null;
        }
        int srcPort = readU16(buf, ihl);
        int dstPort = readU16(buf, ihl + 2);
        int udpLen = readU16(buf, ihl + 4);
        if (udpLen < 8 || ihl + udpLen > totalLen) {
            return null;
        }
        FlowKey flow = new FlowKey(srcIp, dstIp, srcPort, dstPort);
        return new Parsed(PROTO_UDP, flow, ihl + 8, udpLen - 8, 0L, 0L, 0, 0);
    }

    private static Parsed parseTcp(byte[] buf, int ihl, int totalLen, int srcIp, int dstIp) {
        if (totalLen < ihl + 20) {
            return null;
        }
        int srcPort = readU16(buf, ihl);
        int dstPort = readU16(buf, ihl + 2);
        long seq = readU32(buf, ihl + 4);
        long ack = readU32(buf, ihl + 8);
        int dataOff = ((buf[ihl + 12] >>> 4) & 0x0F) * 4;
        if (dataOff < 20 || ihl + dataOff > totalLen) {
            return null;
        }
        int flags = buf[ihl + 13] & 0xFF;
        int window = readU16(buf, ihl + 14);
        FlowKey flow = new FlowKey(srcIp, dstIp, srcPort, dstPort);
        return new Parsed(PROTO_TCP, flow, ihl + dataOff, totalLen - ihl - dataOff, seq, ack, flags, window);
    }

    public static byte[] buildUdp(FlowKey flow, byte[] payload) {
        int payLen = payload == null ? 0 : payload.length;
        int totalLen = 28 + payLen;
        if (totalLen > 65535) {
            throw new IllegalArgumentException("UDP packet too large: " + totalLen);
        }
        byte[] pkt = new byte[totalLen];
        writeIpv4Header(pkt, totalLen, PROTO_UDP, flow.srcIp, flow.dstIp);
        writeU16(pkt, 20, flow.srcPort);
        writeU16(pkt, 22, flow.dstPort);
        writeU16(pkt, 24, 8 + payLen);
        if (payLen > 0) {
            System.arraycopy(payload, 0, pkt, 28, payLen);
        }
        int udpSum = transportChecksum(flow.srcIp, flow.dstIp, PROTO_UDP, pkt, 20, 8 + payLen);
        writeU16(pkt, 26, udpSum == 0 ? 0xFFFF : udpSum);
        return pkt;
    }

    public static byte[] buildTcp(
            FlowKey flow, long seq, long ack, int flags, int window, byte[] payload) {
        int payLen = payload == null ? 0 : payload.length;
        int totalLen = 40 + payLen;
        if (totalLen > 65535) {
            throw new IllegalArgumentException("TCP packet too large: " + totalLen);
        }
        byte[] pkt = new byte[totalLen];
        writeIpv4Header(pkt, totalLen, PROTO_TCP, flow.srcIp, flow.dstIp);
        writeU16(pkt, 20, flow.srcPort);
        writeU16(pkt, 22, flow.dstPort);
        writeI32(pkt, 24, (int) seq);
        writeI32(pkt, 28, (int) ack);
        pkt[32] = (byte) (5 << 4);
        pkt[33] = (byte) (flags & 0x3F);
        writeU16(pkt, 34, window & 0xFFFF);
        if (payLen > 0) {
            System.arraycopy(payload, 0, pkt, 40, payLen);
        }
        int tcpSum = transportChecksum(flow.srcIp, flow.dstIp, PROTO_TCP, pkt, 20, 20 + payLen);
        writeU16(pkt, 36, tcpSum);
        return pkt;
    }

    private static void writeIpv4Header(byte[] pkt, int totalLen, int proto, int srcIp, int dstIp) {
        pkt[0] = 0x45;
        writeU16(pkt, 2, totalLen);
        pkt[8] = 64;
        pkt[9] = (byte) proto;
        writeI32(pkt, 12, srcIp);
        writeI32(pkt, 16, dstIp);
        writeU16(pkt, 10, checksum(pkt, 0, 20));
    }

    public static int checksum(byte[] buf, int off, int len) {
        long sum = sumBytes(0L, buf, off, len);
        return finishChecksum(sum);
    }

    public static int transportChecksum(
            int srcIp, int dstIp, int proto, byte[] buf, int off, int len) {
        long sum = 0L;
        sum += (srcIp >>> 16) & 0xFFFFL;
        sum += srcIp & 0xFFFFL;
        sum += (dstIp >>> 16) & 0xFFFFL;
        sum += dstIp & 0xFFFFL;
        sum += proto & 0xFFL;
        sum += len & 0xFFFFL;
        sum = sumBytes(sum, buf, off, len);
        return finishChecksum(sum);
    }

    private static long sumBytes(long sum, byte[] buf, int off, int len) {
        int i = off;
        int end = off + len;
        while (i + 1 < end) {
            sum += ((buf[i] & 0xFF) << 8) | (buf[i + 1] & 0xFF);
            i += 2;
        }
        if (i < end) {
            sum += (buf[i] & 0xFF) << 8;
        }
        return sum;
    }

    private static int finishChecksum(long sum) {
        while ((sum >>> 16) != 0) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (~(int) sum) & 0xFFFF;
    }

    public static int ipv4ToInt(String ip) {
        if (ip == null) {
            throw new IllegalArgumentException("Null IPv4");
        }
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("Invalid IPv4: " + ip);
        }
        int out = 0;
        for (String p : parts) {
            int octet = parseOctet(p, ip);
            out = (out << 8) | octet;
        }
        return out;
    }

    private static int parseOctet(String part, String ip) {
        if (part.isEmpty() || part.length() > 3) {
            throw new IllegalArgumentException("Invalid IPv4 octet: " + ip);
        }
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("Invalid IPv4 octet: " + ip);
            }
        }
        int octet = Integer.parseInt(part);
        if (octet > 255) {
            throw new IllegalArgumentException("Invalid IPv4 octet: " + ip);
        }
        return octet;
    }

    public static String intToIpv4(int ip) {
        return ((ip >>> 24) & 0xFF) + "."
                + ((ip >>> 16) & 0xFF) + "."
                + ((ip >>> 8) & 0xFF) + "."
                + (ip & 0xFF);
    }

    public static InetAddress intToAddress(int ip) throws UnknownHostException {
        byte[] raw = new byte[] {
            (byte) ((ip >>> 24) & 0xFF),
            (byte) ((ip >>> 16) & 0xFF),
            (byte) ((ip >>> 8) & 0xFF),
            (byte) (ip & 0xFF)
        };
        return InetAddress.getByAddress(raw);
    }

    public static int bytesToInt(byte[] raw) {
        return readI32(raw, 0);
    }

    private static int readU16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static int readI32(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24)
                | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8)
                | (buf[off + 3] & 0xFF);
    }

    private static long readU32(byte[] buf, int off) {
        return readI32(buf, off) & 0xFFFFFFFFL;
    }

    private static void writeU16(byte[] buf, int off, int val) {
        buf[off] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 1] = (byte) (val & 0xFF);
    }

    private static void writeI32(byte[] buf, int off, int val) {
        buf[off] = (byte) ((val >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 3] = (byte) (val & 0xFF);
    }
}
