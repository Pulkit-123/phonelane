package com.pulkit.phonelane;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import com.pulkit.phonelane.core.ReleaseChecker;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Fetches GitHub latest release metadata off the UI thread and opens browser download if newer. */
final class UpdateHelper {
    private static final int MAX_JSON_BYTES = 1024 * 1024;
    private static final int TIMEOUT_MS = 15000;

    private UpdateHelper() {}

    static String installedVersionName(Activity activity) {
        try {
            String name = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0).versionName;
            return name == null ? "1.1" : name;
        } catch (PackageManager.NameNotFoundException e) {
            return "1.1";
        }
    }

    /** True when F-Droid installed the app; F-Droid then handles updates. */
    @SuppressWarnings("deprecation") // getInstallSourceInfo needs API 30; minSdk is 29
    static boolean installedByStore(Activity activity) {
        String installer = activity.getPackageManager().getInstallerPackageName(activity.getPackageName());
        return installer != null && installer.startsWith("org.fdroid.");
    }

    static void checkForUpdates(Activity activity, TextView statusView, View trigger, View spinner) {
        trigger.setEnabled(false);
        spinner.setVisibility(View.VISIBLE);
        statusView.setText("Checking for updates...");
        String currentVersion = installedVersionName(activity);
        Handler uiHandler = new Handler(Looper.getMainLooper());

        new Thread(() -> {
            String message;
            String downloadUrl = null;
            try {
                JSONObject release = fetchLatestRelease();
                String tag = release.optString("tag_name", "").trim();
                if (tag.isEmpty()) {
                    throw new IOException("Release tag missing");
                }
                if (!ReleaseChecker.isNewerVersion(tag, currentVersion)) {
                    message = "Up to date (v" + currentVersion + ")";
                } else {
                    downloadUrl = findApkDownloadUrl(release);
                    message = "Update available: " + tag;
                }
            } catch (IOException | JSONException | IllegalArgumentException e) {
                message = "Update check failed: " + e.getMessage();
            }

            final String finalMsg = message;
            final String finalUrl = downloadUrl;
            uiHandler.post(() -> {
                trigger.setEnabled(true);
                spinner.setVisibility(View.GONE);
                statusView.setText(finalMsg);
                if (finalUrl != null) {
                    openInBrowser(activity, statusView, finalUrl);
                }
            });
        }, "phonelane-update").start();
    }

    private static JSONObject fetchLatestRelease() throws IOException, JSONException {
        HttpsURLConnection conn = null;
        try {
            URL url = new URL(ReleaseChecker.LATEST_RELEASE_URL);
            conn = (HttpsURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("User-Agent", "PhoneLane-Android");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("GitHub returned HTTP " + code);
            }
            byte[] body = readLimited(conn.getInputStream());
            return new JSONObject(new String(body, StandardCharsets.UTF_8));
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static byte[] readLimited(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            total += n;
            if (total > MAX_JSON_BYTES) {
                throw new IOException("Response too large");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String findApkDownloadUrl(JSONObject release) throws IOException {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) {
            throw new IOException("phonelane.apk not found in release");
        }
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.optJSONObject(i);
            if (asset == null || !"phonelane.apk".equals(asset.optString("name"))) {
                continue;
            }
            String url = asset.optString("browser_download_url", "");
            if (!ReleaseChecker.isAllowedDownloadUrl(url)) {
                throw new IOException("Unexpected download URL");
            }
            return url;
        }
        throw new IOException("phonelane.apk not found in release");
    }

    private static void openInBrowser(Activity activity, TextView statusView, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException e) {
            statusView.setText("No browser app found to download update.");
        }
    }
}
