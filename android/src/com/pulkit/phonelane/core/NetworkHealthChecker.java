package com.pulkit.phonelane.core;

/** Pure network health check logic: plain DNS, DoT (:853), DoH (:443), and TLS check. */
public final class NetworkHealthChecker {
    public static final String CONTROL_HOST = "connectivitycheck.gstatic.com";
    public static final String DEFAULT_DOH = "https://1.1.1.1/dns-query";
    public static final String DEFAULT_DOT = "one.one.one.one";

    /** Injectable network probes so diagnostics are testable on the JVM. */
    public interface ProbeOps {
        boolean checkPlainDns(String host);

        boolean checkDot(String host);

        boolean checkDoh(String url);

        boolean checkControlTls(String host);
    }

    /** Immutable result of a single health check run. */
    public static final class Report {
        public final boolean plainDnsOk;
        public final boolean dotOk;
        public final boolean dohOk;
        public final boolean controlTlsOk;
        public final String verdict;

        public Report(
                boolean plainDnsOk,
                boolean dotOk,
                boolean dohOk,
                boolean controlTlsOk,
                String verdict) {
            this.plainDnsOk = plainDnsOk;
            this.dotOk = dotOk;
            this.dohOk = dohOk;
            this.controlTlsOk = controlTlsOk;
            this.verdict = verdict;
        }

        public String toSummaryText() {
            return verdict + "\n"
                    + "Plain DNS: " + (plainDnsOk ? "OK" : "No reply") + "\n"
                    + "DNS over TLS (:853): " + (dotOk ? "OK" : "Blocked") + "\n"
                    + "DNS over HTTPS: " + (dohOk ? "OK" : "Blocked") + "\n"
                    + "HTTPS handshake: " + (controlTlsOk ? "Verified" : "Failed");
        }
    }

    private NetworkHealthChecker() {}

    public static Report run(ProbeOps ops) {
        boolean plainOk = ops.checkPlainDns("example.com");
        boolean dotOk = ops.checkDot(DEFAULT_DOT);
        boolean dohOk = ops.checkDoh(DEFAULT_DOH);
        boolean tlsOk = ops.checkControlTls(CONTROL_HOST);
        return new Report(plainOk, dotOk, dohOk, tlsOk, buildVerdict(plainOk, dotOk, dohOk, tlsOk));
    }

    public static String buildVerdict(
            boolean plainDnsOk, boolean dotOk, boolean dohOk, boolean controlTlsOk) {
        if (!controlTlsOk) {
            return "TLS looks blocked or intercepted on this network. Use Mobile data.";
        }
        if (dohOk && !dotOk) {
            return "Port 853 (DNS over TLS) is blocked. Use an https:// DoH provider.";
        }
        if (dotOk && !dohOk) {
            return "DoH could not be reached, but DNS over TLS works. Use a bare hostname provider.";
        }
        if (!dohOk && !dotOk) {
            if (plainDnsOk) {
                return "Private DNS (DoH and DoT) appears blocked. Use Mobile data for blocked sites.";
            }
            return "No DNS path responded. Check your connection or switch to Mobile data.";
        }
        return "Network looks healthy: DoH, DoT, and TLS all work.";
    }
}
