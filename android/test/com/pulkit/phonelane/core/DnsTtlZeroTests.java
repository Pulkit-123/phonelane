package com.pulkit.phonelane.core;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** JVM tests for DnsPacket.zeroAnswerTtls and TunRouter mixed-choice TTL-0 rewriting. */
public final class DnsTtlZeroTests {
    private DnsTtlZeroTests() {}

    public static void runAll() throws Exception {
        testZerosAllSectionsExceptOpt();
        testCompressedAndMixedNames();
        testMalformedAndQueriesSafe();
        testTunRouterZerosOnlyWhenMixed();
    }

    private static void testZerosAllSectionsExceptOpt() {
        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        // Header: ID=0x1122, QR=1 RD=1 RA=1, QD=1, AN=1, NS=1, AR=2 (one TXT + one OPT)
        writeU16(pkt, 0x1122);
        writeU16(pkt, 0x8180);
        writeU16(pkt, 1);
        writeU16(pkt, 1);
        writeU16(pkt, 1);
        writeU16(pkt, 2);
        // Question: example.com A IN (starts at 12)
        byte[] qname = {7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0};
        pkt.write(qname, 0, qname.length);
        writeU16(pkt, 1);
        writeU16(pkt, 1);

        int anTtlOff = pkt.size() + 2 + 4; // compressed ptr (2) + type/class (4)
        writeRr(pkt, new byte[] {(byte) 0xC0, 12}, 1, 1, 300, new byte[] {1, 2, 3, 4});
        int nsTtlOff = pkt.size() + 2 + 4;
        writeRr(pkt, new byte[] {(byte) 0xC0, 12}, 2, 1, 600, new byte[] {(byte) 0xC0, 12});
        int addATtlOff = pkt.size() + 2 + 4;
        writeRr(pkt, new byte[] {(byte) 0xC0, 12}, 1, 1, 120, new byte[] {5, 6, 7, 8});
        int optTtlOff = pkt.size() + 1 + 4; // root name (1) + type/class (4)
        writeRr(pkt, new byte[] {0}, DnsPacket.TYPE_OPT, 4096, 0x01028000, new byte[0]);

        byte[] orig = pkt.toByteArray();
        byte[] zeroed = DnsPacket.zeroAnswerTtls(orig);

        // Input must not be mutated.
        CoreTestRunner.assertEquals(300L, readU32(orig, anTtlOff), "original answer TTL untouched");
        CoreTestRunner.assertEquals(0L, readU32(zeroed, anTtlOff), "answer TTL zeroed");
        CoreTestRunner.assertEquals(0L, readU32(zeroed, nsTtlOff), "authority TTL zeroed");
        CoreTestRunner.assertEquals(0L, readU32(zeroed, addATtlOff), "additional A TTL zeroed");
        CoreTestRunner.assertEquals(0x01028000L, readU32(zeroed, optTtlOff), "OPT pseudo-record kept");
    }

    private static void testCompressedAndMixedNames() {
        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        writeU16(pkt, 0x3344);
        writeU16(pkt, 0x8180);
        writeU16(pkt, 1);
        writeU16(pkt, 2);
        writeU16(pkt, 0);
        writeU16(pkt, 0);
        byte[] qname = {7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0};
        pkt.write(qname, 0, qname.length);
        writeU16(pkt, 1);
        writeU16(pkt, 1);

        // Answer 1: label + compression pointer ("www" + ptr to 12)
        byte[] mixedName = {3, 'w', 'w', 'w', (byte) 0xC0, 12};
        int ttl1 = pkt.size() + mixedName.length + 4;
        writeRr(pkt, mixedName, 1, 1, 90, new byte[] {9, 9, 9, 9});
        // Answer 2: uncompressed name
        byte[] fullName = {3, 'a', 'p', 'i', 7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'c', 'o', 'm', 0};
        int ttl2 = pkt.size() + fullName.length + 4;
        writeRr(pkt, fullName, 1, 1, 450, new byte[] {8, 8, 8, 8});

        byte[] zeroed = DnsPacket.zeroAnswerTtls(pkt.toByteArray());
        CoreTestRunner.assertEquals(0L, readU32(zeroed, ttl1), "label+ptr TTL zeroed");
        CoreTestRunner.assertEquals(0L, readU32(zeroed, ttl2), "uncompressed TTL zeroed");
    }

    private static void testMalformedAndQueriesSafe() {
        CoreTestRunner.assertTrue(DnsPacket.zeroAnswerTtls(null) == null, "null safe");
        byte[] tiny = new byte[5];
        CoreTestRunner.assertTrue(Arrays.equals(tiny, DnsPacket.zeroAnswerTtls(tiny)), "tiny safe");

        byte[] query = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x0101);
        CoreTestRunner.assertTrue(Arrays.equals(query, DnsPacket.zeroAnswerTtls(query)), "query untouched");

        // Truncated RR after header
        byte[] trunc = {0, 1, (byte) 0x81, (byte) 0x80, 0, 1, 0, 1, 0, 0, 0, 0, 1, 'a', 0, 0, 1, 0, 1, (byte) 0xC0};
        DnsPacket.zeroAnswerTtls(trunc);

        // Self-referencing pointer must not loop
        byte[] loop = {0, 1, (byte) 0x81, (byte) 0x80, 0, 1, 0, 1, 0, 0, 0, 0, (byte) 0xC0, 12, 0, 1, 0, 1};
        DnsPacket.zeroAnswerTtls(loop);

        Random rnd = new Random(99);
        for (int i = 0; i < 1000; i++) {
            byte[] buf = new byte[rnd.nextInt(300)];
            rnd.nextBytes(buf);
            DnsPacket.zeroAnswerTtls(buf);
        }
    }

    private static void testTunRouterZerosOnlyWhenMixed() throws Exception {
        byte[] query = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, 0x7777);
        byte[] answer = buildSimpleAnswer(query, 300);
        DnsForwarder.NetworkOps ops = new DnsForwarder.NetworkOps() {
            @Override public boolean isWifiAvailable() { return true; }
            @Override public boolean isCellularAvailable() { return false; }
            @Override public String currentWifiKey() { return "w"; }
            @Override public byte[] forwardPlainDns(byte[] q) { return answer; }
        };
        DnsCache cache = new DnsCache();
        DnsForwarder fwd = new DnsForwarder(null, null, new FailureMemory(), cache, ops);
        ExecutorService exec = Executors.newSingleThreadExecutor();
        BlockingQueue<byte[]> out = new LinkedBlockingQueue<>();
        IpPacket.FlowKey flow = new IpPacket.FlowKey(
                IpPacket.ipv4ToInt("10.77.0.1"), TunRouter.VPN_DNS_IP, 50000, TunRouter.DNS_PORT);
        byte[] udp = IpPacket.buildUdp(flow, query);
        try {
            TunRouter uniform = new TunRouter(fwd, policy(true), null, null, out::offer, exec, false);
            uniform.routePacket(udp, udp.length);
            byte[] rawUniform = out.poll(2, TimeUnit.SECONDS);
            CoreTestRunner.assertTrue(rawUniform != null, "uniform response sent");
            List<DnsPacket.ARecord> uRecs =
                    DnsPacket.extractARecords(IpPacket.parse(rawUniform, rawUniform.length).copyPayload(rawUniform));
            CoreTestRunner.assertEquals(300L, uRecs.get(0).ttlSeconds, "uniform keeps TTL");

            TunRouter mixed = new TunRouter(fwd, policy(false), null, null, out::offer, exec, false);
            mixed.routePacket(udp, udp.length);
            byte[] rawMixed = out.poll(2, TimeUnit.SECONDS);
            CoreTestRunner.assertTrue(rawMixed != null, "mixed response sent");
            List<DnsPacket.ARecord> mRecs =
                    DnsPacket.extractARecords(IpPacket.parse(rawMixed, rawMixed.length).copyPayload(rawMixed));
            CoreTestRunner.assertEquals(0L, mRecs.get(0).ttlSeconds, "mixed zeros TTL");
            CoreTestRunner.assertEquals(
                    "example.com",
                    cache.lookupHost(IpPacket.ipv4ToInt("93.184.216.34")),
                    "DnsCache kept mapping");
        } finally {
            exec.shutdownNow();
        }
    }

    private static TunRouter.DnsPolicyLookup policy(boolean uniform) {
        return new TunRouter.DnsPolicyLookup() {
            @Override public boolean shouldUsePrivateDns(IpPacket.FlowKey flow) { return false; }
            @Override public String providerHost() { return ""; }
            @Override public TunRouter.DnsQueryDecision decideQuery(IpPacket.FlowKey flow) {
                return new TunRouter.DnsQueryDecision(false, null);
            }
            @Override public boolean hasUniformChoice() { return uniform; }
        };
    }

    private static byte[] buildSimpleAnswer(byte[] query, int ttl) {
        ByteArrayOutputStream pkt = new ByteArrayOutputStream();
        pkt.write(query, 0, query.length);
        writeRr(pkt, new byte[] {(byte) 0xC0, 12}, 1, 1, ttl, new byte[] {93, (byte) 184, (byte) 216, 34});
        byte[] out = pkt.toByteArray();
        out[2] = (byte) 0x81;
        out[3] = (byte) 0x80;
        out[7] = 1;
        return out;
    }

    private static void writeRr(
            ByteArrayOutputStream out, byte[] name, int type, int clazz, int ttl, byte[] rdata) {
        out.write(name, 0, name.length);
        writeU16(out, type);
        writeU16(out, clazz);
        writeU32(out, ttl);
        writeU16(out, rdata.length);
        out.write(rdata, 0, rdata.length);
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static long readU32(byte[] buf, int off) {
        return ((buf[off] & 0xFFL) << 24)
                | ((buf[off + 1] & 0xFFL) << 16)
                | ((buf[off + 2] & 0xFFL) << 8)
                | (buf[off + 3] & 0xFFL);
    }
}
