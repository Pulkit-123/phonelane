package com.pulkit.phonelane.core;

/** Pure version comparison and release URL validation for PhoneLane updates. */
public final class ReleaseChecker {
    public static final String LATEST_RELEASE_URL =
            "https://api.github.com/repos/Pulkit-123/phonelane/releases/latest";
    public static final String ALLOWED_DOWNLOAD_PREFIX =
            "https://github.com/Pulkit-123/phonelane/";

    private ReleaseChecker() {}

    public static int[] parseVersion(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("Empty version");
        }
        String text = raw.trim();
        if (text.startsWith("v") || text.startsWith("V")) {
            text = text.substring(1);
        }
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Empty version");
        }
        String[] parts = text.split("\\.", -1);
        int[] nums = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            nums[i] = parseSegment(parts[i], raw);
        }
        return nums;
    }

    private static int parseSegment(String part, String raw) {
        if (part.isEmpty()) {
            throw new IllegalArgumentException("Invalid version: " + raw);
        }
        for (int j = 0; j < part.length(); j++) {
            if (!Character.isDigit(part.charAt(j))) {
                throw new IllegalArgumentException("Invalid version: " + raw);
            }
        }
        return Integer.parseInt(part);
    }

    public static int compareVersions(String left, String right) {
        int[] a = parseVersion(left);
        int[] b = parseVersion(right);
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int va = i < a.length ? a[i] : 0;
            int vb = i < b.length ? b[i] : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return 0;
    }

    public static boolean isNewerVersion(String latest, String current) {
        return compareVersions(latest, current) > 0;
    }

    public static boolean isAllowedDownloadUrl(String url) {
        return url != null && url.startsWith(ALLOWED_DOWNLOAD_PREFIX);
    }
}
