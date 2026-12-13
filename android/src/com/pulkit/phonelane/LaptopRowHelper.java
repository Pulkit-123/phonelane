package com.pulkit.phonelane;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.HttpMessages;
import com.pulkit.phonelane.core.LaptopStore;
import com.pulkit.phonelane.core.PairedLaptop;
import com.pulkit.phonelane.core.ProxyConfig;
import com.pulkit.phonelane.core.UiFormat;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;

/** Builds themed laptop rows and pairing/limit dialogs for MainActivity. */
final class LaptopRowHelper {
    interface Listener {
        void onToggleOwner(String laptopId, boolean isOwner);

        void onRemoveLaptop(String laptopId);
    }

    private LaptopRowHelper() {}

    static String buildRenderKey(ProxyConfig config, List<PairedLaptop> laptops, long nowMs) {
        StringBuilder sb = new StringBuilder();
        sb.append(config.getFriendLimitMb()).append('|');
        for (PairedLaptop item : laptops) {
            sb.append(item.getId()).append(',')
                    .append(item.displayName()).append(',')
                    .append(item.getIp()).append(':')
                    .append(item.getPort()).append(',')
                    .append(item.isConnected(nowMs)).append(',')
                    .append(item.getBytesToday()).append(',')
                    .append(item.isOwner()).append(',')
                    .append(config.isLimitReached(item)).append(';');
        }
        return sb.toString();
    }

    static void renderLaptops(
            Context ctx,
            LinearLayout container,
            ProxyConfig config,
            ThemePalette palette,
            long nowMs,
            Listener listener) {
        List<PairedLaptop> laptops = config.getLaptops();
        container.removeAllViews();
        if (laptops.isEmpty()) {
            TextView empty = new TextView(ctx);
            empty.setText("No laptops paired yet. Scan a laptop's QR code to add it.");
            empty.setTextSize(13);
            empty.setTextColor(palette.muted);
            container.addView(empty);
            return;
        }
        for (int i = 0; i < laptops.size(); i++) {
            View row = buildRow(ctx, config, laptops.get(i), palette, nowMs, listener);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                lp.topMargin = dp(ctx, 10);
            }
            container.addView(row, lp);
        }
    }

    private static View buildRow(
            Context ctx,
            ProxyConfig config,
            PairedLaptop laptop,
            ThemePalette palette,
            long nowMs,
            Listener listener) {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(ctx, 14);
        card.setPadding(pad, pad, pad, pad);
        card.setBackground(ThemePalette.roundedRect(palette.surfaceSub, dp(ctx, 16)));

        card.addView(buildHeaderLine(ctx, laptop, palette, nowMs));
        card.addView(buildDetailLine(ctx, config, laptop, palette));
        card.addView(buildActionsLine(ctx, laptop, palette, listener));
        return card;
    }

    private static LinearLayout buildHeaderLine(
            Context ctx, PairedLaptop laptop, ThemePalette palette, long nowMs) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        boolean connected = laptop.isConnected(nowMs);
        View dot = new View(ctx);
        int dotSize = dp(ctx, 9);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dotLp.setMarginEnd(dp(ctx, 8));
        dot.setBackground(ThemePalette.oval(connected ? palette.dotConnected : palette.dotWaiting));
        row.addView(dot, dotLp);

        TextView title = new TextView(ctx);
        title.setText(laptop.displayName());
        title.setTextSize(15);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(palette.text);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(title, titleLp);

        TextView status = new TextView(ctx);
        status.setText(connected ? "Connected" : "Not connected");
        status.setTextSize(12);
        status.setTextColor(connected ? palette.dotConnected : palette.muted);
        row.addView(status);
        return row;
    }

    private static TextView buildDetailLine(
            Context ctx, ProxyConfig config, PairedLaptop laptop, ThemePalette palette) {
        String addr = laptop.getIp() + (laptop.getPort() > 0 ? ":" + laptop.getPort() : "");
        String usage = "Mobile data today: " + UiFormat.formatBytes(laptop.getBytesToday());
        if (!laptop.isOwner() && config.getFriendLimitMb() > 0) {
            usage += " / " + config.getFriendLimitMb() + " MB";
        }
        boolean limitReached = config.isLimitReached(laptop);
        String text = laptop.getName().isEmpty() ? usage : addr + " \u00b7 " + usage;
        if (limitReached) {
            text += "\nDaily limit reached \u2014 new connections refused";
        }
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(limitReached ? palette.dotStopped : palette.muted);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, 4);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static LinearLayout buildActionsLine(
            Context ctx, PairedLaptop laptop, ThemePalette palette, Listener listener) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(ctx, 8);
        row.setLayoutParams(rowLp);

        Switch ownerSwitch = new Switch(ctx);
        ownerSwitch.setText(R.string.my_laptop);
        ownerSwitch.setTextSize(13);
        ownerSwitch.setTextColor(palette.text);
        ownerSwitch.setChecked(laptop.isOwner());
        tintSwitch(ownerSwitch, palette);
        ownerSwitch.setOnCheckedChangeListener(
                (btn, checked) -> listener.onToggleOwner(laptop.getId(), checked));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(ownerSwitch, swLp);

        Button removeBtn = new Button(ctx, null, android.R.attr.borderlessButtonStyle);
        removeBtn.setText(R.string.remove_laptop);
        removeBtn.setAllCaps(false);
        removeBtn.setTextSize(13);
        removeBtn.setTextColor(palette.dotStopped);
        removeBtn.setMinHeight(dp(ctx, 36));
        removeBtn.setOnClickListener(v -> listener.onRemoveLaptop(laptop.getId()));
        row.addView(removeBtn);
        return row;
    }

    static void tintSwitch(Switch sw, ThemePalette palette) {
        int[][] states = {{android.R.attr.state_checked}, {}};
        int trackOn = (palette.primary & 0x00FFFFFF) | 0x55000000;
        sw.setThumbTintList(new ColorStateList(states, new int[] {palette.primary, palette.muted}));
        sw.setTrackTintList(new ColorStateList(states, new int[] {trackOn, palette.surfaceSub}));
    }

    static void showLimitFullDialog(Context ctx, ThemePalette palette) {
        LinearLayout box = buildDialogBox(ctx, palette,
                "3 laptops already paired",
                "PhoneLane supports up to " + LaptopStore.MAX_LAPTOPS
                        + " paired laptops at once. Remove one from the list first, then scan again.");
        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(box).create();
        LinearLayout actions = new LinearLayout(ctx);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(ctx, 18);
        actions.setLayoutParams(actLp);

        Button okBtn = buildPrimaryDialogButton(ctx, palette, "OK");
        okBtn.setOnClickListener(v -> dialog.dismiss());
        actions.addView(okBtn);
        box.addView(actions);
        showTransparentDialog(dialog);
    }

    static LinearLayout buildDialogBox(
            Context ctx, ThemePalette palette, String titleText, String bodyText) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(ctx, 24);
        box.setPadding(pad, pad, pad, dp(ctx, 18));
        box.setBackground(ThemePalette.roundedRect(palette.surface, dp(ctx, 24)));

        TextView title = new TextView(ctx);
        title.setText(titleText);
        title.setTextSize(20);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(palette.text);
        box.addView(title);

        TextView msg = new TextView(ctx);
        msg.setText(bodyText);
        msg.setTextSize(14);
        msg.setTextColor(palette.muted);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(ctx, 10);
        box.addView(msg, msgLp);
        return box;
    }

    static Button buildPrimaryDialogButton(Context ctx, ThemePalette palette, String label) {
        Button btn = new Button(ctx);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTypeface(null, Typeface.BOLD);
        btn.setTextColor(palette.onPrimary);
        btn.setBackground(ThemePalette.roundedRect(palette.primary, dp(ctx, 20)));
        btn.setStateListAnimator(null);
        btn.setPadding(dp(ctx, 20), dp(ctx, 8), dp(ctx, 20), dp(ctx, 8));
        return btn;
    }

    static void showTransparentDialog(AlertDialog dialog) {
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
    }

    static void showPairingDialog(
            Context ctx,
            ThemePalette palette,
            String titleText,
            String bodyText,
            Runnable onCancel,
            Runnable onConfirm) {
        LinearLayout box = buildDialogBox(ctx, palette, titleText, bodyText);
        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(box).create();

        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(ctx, 20);
        actions.setLayoutParams(actLp);

        Button cancelBtn = new Button(ctx, null, android.R.attr.borderlessButtonStyle);
        cancelBtn.setText("Cancel");
        cancelBtn.setAllCaps(false);
        cancelBtn.setTextColor(palette.muted);
        cancelBtn.setOnClickListener(v -> {
            onCancel.run();
            dialog.dismiss();
        });
        actions.addView(cancelBtn);

        Button pairBtn = buildPrimaryDialogButton(ctx, palette, "Pair");
        LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        pairLp.setMarginStart(dp(ctx, 8));
        pairBtn.setOnClickListener(v -> {
            dialog.dismiss();
            onConfirm.run();
        });
        actions.addView(pairBtn, pairLp);
        box.addView(actions);
        showTransparentDialog(dialog);
    }

    static String postPairedCallback(String mac, int port, String token, String label) {
        HttpURLConnection conn = null;
        try {
            String certFp = TlsIdentity.getCertFingerprintHex();
            String macSig = HttpMessages.hmacSha256Hex(token, certFp + "|" + AppState.PROXY_PORT);
            URL url = new URL("http://" + mac + ":" + port + "/api/paired");
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            String payload = "{\"proxy_port\":" + AppState.PROXY_PORT
                    + ",\"cert_fp\":\"" + certFp + "\""
                    + ",\"hmac\":\"" + macSig + "\"}";
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                return "Paired successfully with " + label;
            }
            return "Pairing failed: laptop returned HTTP " + code;
        } catch (IOException | GeneralSecurityException e) {
            return "Pairing failed: " + e.getMessage();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }
}
