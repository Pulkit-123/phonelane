package com.pulkit.phonelane.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/** Pure Java DNS wire-format parser, query/SERVFAIL builder, A extractor, and TTL rewriter. */
public final class DnsPacket {
    public static final int TYPE_A = 1;
    public static final int TYPE_OPT = 41;
    public static final int CLASS_IN = 1;
    public static final int RCODE_SERVFAIL = 2;

    private DnsPacket() {}

    /** Parsed question summary from a DNS query. */
    public static final class QueryInfo {
        public final int id;
        public final String qname;
        public final int qtype;
        public final int questionEndOffset;

        QueryInfo(int id, String qname, int qtype, int questionEndOffset) {
            this.id = id;
            this.qname = qname;
            this.qtype = qtype;
            this.questionEndOffset = questionEndOffset;
        }
    }

    /** Extracted IPv4 A record with TTL in seconds. */
    public static final class ARecord {
        public final int ipv4;
        public final long ttlSeconds;

        ARecord(int ipv4, long ttlSeconds) {
            this.ipv4 = ipv4;
            this.ttlSeconds = ttlSeconds;
        }
    }

    public static QueryInfo parseQuery(byte[] pkt) {
        if (pkt == null || pkt.length < 12) {
            return null;
        }
        int id = readU16(pkt, 0);
        int qdCount = readU16(pkt, 4);
        if (qdCount < 1) {
            return null;
        }
        StringBuilder name = new StringBuilder();
        int pos = readName(pkt, 12, name);
        if (pos < 0 || pos + 4 > pkt.length) {
            return null;
        }
        int qtype = readU16(pkt, pos);
        return new QueryInfo(id, name.toString().toLowerCase(Locale.ROOT), qtype, pos + 4);
    }

    public static byte[] buildServfail(byte[] query) {
        if (query == null || query.length < 12) {
            byte[] empty = new byte[12];
            empty[2] = (byte) 0x80;
            empty[3] = (byte) RCODE_SERVFAIL;
            return empty;
        }
        QueryInfo info = parseQuery(query);
        int copyLen = info != null ? info.questionEndOffset : 12;
        byte[] resp = Arrays.copyOf(query, copyLen);
        resp[2] = (byte) (0x80 | (query[2] & 0x01));
        resp[3] = (byte) RCODE_SERVFAIL;
        resp[4] = 0;
        resp[5] = (byte) (info != null ? 1 : 0);
        for (int i = 6; i < 12; i++) {
            resp[i] = 0;
        }
        return resp;
    }

    /** Builds a recursive RFC 1035 DNS query packet (e.g. for testing a provider). */
    public static byte[] buildQuery(String domain, int qtype, int id) {
        String clean = domain == null ? "" : domain.trim().toLowerCase(Locale.ROOT);
        while (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        String[] labels = clean.split("\\.", -1);
        int qnameLen = 1;
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 63) {
                throw new IllegalArgumentException("Invalid domain name");
            }
            qnameLen += 1 + label.length();
        }
        byte[] out = new byte[12 + qnameLen + 4];
        out[0] = (byte) ((id >>> 8) & 0xFF);
        out[1] = (byte) (id & 0xFF);
        out[2] = 0x01; // RD=1
        out[5] = 0x01; // QDCOUNT=1
        int pos = 12;
        for (String label : labels) {
            out[pos++] = (byte) label.length();
            for (int i = 0; i < label.length(); i++) {
                out[pos++] = (byte) (label.charAt(i) & 0x7F);
            }
        }
        out[pos++] = 0;
        out[pos++] = (byte) ((qtype >>> 8) & 0xFF);
        out[pos++] = (byte) (qtype & 0xFF);
        out[pos++] = (byte) ((CLASS_IN >>> 8) & 0xFF);
        out[pos] = (byte) (CLASS_IN & 0xFF);
        return out;
    }

    /**
     * Returns a copy of a DNS response with TTLs set to 0 on every resource record
     * (Answer, Authority, Additional) except EDNS0 OPT pseudo-records (TYPE 41).
     * Never throws; malformed or non-response packets are returned safely.
     */
    public static byte[] zeroAnswerTtls(byte[] resp) {
        if (resp == null || resp.length < 12 || (resp[2] & 0x80) == 0) {
            return resp;
        }
        int qdCount = readU16(resp, 4);
        int rrCount = readU16(resp, 6) + readU16(resp, 8) + readU16(resp, 10);
        if (rrCount == 0) {
            return Arrays.copyOf(resp, resp.length);
        }
        int pos = skipQuestions(resp, 12, qdCount);
        if (pos < 0) {
            return Arrays.copyOf(resp, resp.length);
        }
        byte[] out = Arrays.copyOf(resp, resp.length);
        for (int i = 0; i < rrCount && pos < out.length; i++) {
            pos = zeroOneRecordTtl(out, pos);
            if (pos < 0) {
                break;
            }
        }
        return out;
    }

    private static int zeroOneRecordTtl(byte[] pkt, int pos) {
        pos = skipNameStrict(pkt, pos);
        if (pos < 0 || pos + 10 > pkt.length) {
            return -1;
        }
        int type = readU16(pkt, pos);
        int rdLen = readU16(pkt, pos + 8);
        int rdataEnd = pos + 10 + rdLen;
        if (rdataEnd > pkt.length) {
            return -1;
        }
        if (type != TYPE_OPT) {
            pkt[pos + 4] = 0;
            pkt[pos + 5] = 0;
            pkt[pos + 6] = 0;
            pkt[pos + 7] = 0;
        }
        return rdataEnd;
    }

    private static int skipNameStrict(byte[] pkt, int pos) {
        int cur = pos;
        int steps = 0;
        while (cur < pkt.length && steps++ < 128) {
            int len = pkt[cur] & 0xFF;
            if (len == 0) {
                return cur + 1;
            }
            if ((len & 0xC0) == 0xC0) {
                return cur + 1 < pkt.length ? cur + 2 : -1;
            }
            if ((len & 0xC0) != 0 || cur + 1 + len > pkt.length) {
                return -1;
            }
            cur += 1 + len;
        }
        return -1;
    }

    public static List<ARecord> extractARecords(byte[] resp) {
        List<ARecord> out = new ArrayList<>();
        if (resp == null || resp.length < 12) {
            return out;
        }
        int rcode = resp[3] & 0x0F;
        if (rcode != 0) {
            return out;
        }
        int qdCount = readU16(resp, 4);
        int anCount = readU16(resp, 6);
        int pos = skipQuestions(resp, 12, qdCount);
        if (pos < 0) {
            return out;
        }
        for (int i = 0; i < anCount && pos < resp.length; i++) {
            pos = readAnswerRecord(resp, pos, out);
            if (pos < 0) {
                break;
            }
        }
        return out;
    }

    private static int skipQuestions(byte[] pkt, int pos, int qdCount) {
        for (int i = 0; i < qdCount; i++) {
            pos = skipName(pkt, pos);
            if (pos < 0 || pos + 4 > pkt.length) {
                return -1;
            }
            pos += 4;
        }
        return pos;
    }

    private static int readAnswerRecord(byte[] resp, int pos, List<ARecord> out) {
        pos = skipName(resp, pos);
        if (pos < 0 || pos + 10 > resp.length) {
            return -1;
        }
        int type = readU16(resp, pos);
        int clazz = readU16(resp, pos + 2);
        long ttl = readU32(resp, pos + 4);
        int rdLen = readU16(resp, pos + 8);
        int rdataPos = pos + 10;
        if (rdataPos + rdLen > resp.length) {
            return -1;
        }
        if (type == TYPE_A && clazz == 1 && rdLen == 4) {
            int ip = ((resp[rdataPos] & 0xFF) << 24)
                    | ((resp[rdataPos + 1] & 0xFF) << 16)
                    | ((resp[rdataPos + 2] & 0xFF) << 8)
                    | (resp[rdataPos + 3] & 0xFF);
            out.add(new ARecord(ip, ttl));
        }
        return rdataPos + rdLen;
    }

    private static int readName(byte[] pkt, int pos, StringBuilder out) {
        int cur = pos;
        int jumps = 0;
        int steps = 0;
        int after = -1;
        while (cur < pkt.length && steps++ < 128) {
            int len = pkt[cur] & 0xFF;
            if (len == 0) {
                return after >= 0 ? after : cur + 1;
            }
            if ((len & 0xC0) == 0xC0) {
                int target = readPointerTarget(pkt, cur, ++jumps);
                if (target < 0) {
                    return -1;
                }
                if (after < 0) {
                    after = cur + 2;
                }
                cur = target;
                continue;
            }
            if ((len & 0xC0) != 0 || !appendLabel(pkt, cur + 1, len, out)) {
                return -1;
            }
            cur += 1 + len;
        }
        return -1;
    }

    private static int readPointerTarget(byte[] pkt, int cur, int jumps) {
        if (cur + 1 >= pkt.length || jumps > 16) {
            return -1;
        }
        int target = ((pkt[cur] & 0x3F) << 8) | (pkt[cur + 1] & 0xFF);
        return (target >= 12 && target < cur) ? target : -1;
    }

    private static boolean appendLabel(byte[] pkt, int start, int len, StringBuilder out) {
        int sep = out.length() > 0 ? 1 : 0;
        if (start + len > pkt.length || out.length() + sep + len > 253) {
            return false;
        }
        if (sep > 0) {
            out.append('.');
        }
        for (int i = 0; i < len; i++) {
            out.append((char) (pkt[start + i] & 0xFF));
        }
        return true;
    }

    private static int skipName(byte[] pkt, int pos) {
        int cur = pos;
        int steps = 0;
        while (cur < pkt.length && steps++ < 128) {
            int len = pkt[cur] & 0xFF;
            if (len == 0) {
                return cur + 1;
            }
            if ((len & 0xC0) == 0xC0) {
                return cur + 1 < pkt.length ? cur + 2 : -1;
            }
            if ((len & 0xC0) != 0 || cur + 1 + len >= pkt.length) {
                return -1;
            }
            cur += 1 + len;
        }
        return -1;
    }

    private static int readU16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static long readU32(byte[] buf, int off) {
        return ((buf[off] & 0xFFL) << 24)
                | ((buf[off + 1] & 0xFFL) << 16)
                | ((buf[off + 2] & 0xFFL) << 8)
                | (buf[off + 3] & 0xFFL);
    }
}
