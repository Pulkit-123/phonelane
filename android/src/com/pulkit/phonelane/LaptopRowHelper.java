package com.pulkit.phonelane;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.HttpMessages;
import com.pulkit.phonelane.core.LaptopStore;
import com.pulkit.phonelane.core.PairedLaptop;
import com.pulkit.phonelane.core.ProxyConfig;
import com.pulkit.phonelane.core.UiFormat;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;

/** Builds themed laptop rows and confirmation dialogs for MainActivity. */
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
            empty.setTextSize(14);
            empty.setTypeface(ThemePalette.fontWeight(false));
            empty.setTextColor(palette.muted);
            container.addView(empty);
            return;
        }
        for (int i = 0; i < laptops.size(); i++) {
            View row = buildRow(ctx, config, laptops.get(i), palette, nowMs, listener);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                lp.topMargin = dp(ctx, 12);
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
        int pad = dp(ctx, 12);
        card.setPadding(pad, pad, pad, pad);
        card.setBackground(ThemePalette.roundedRect(palette.surfaceSub, dp(ctx, 12)));

        card.addView(buildHeaderLine(ctx, config, laptop, palette, nowMs));
        card.addView(buildDetailLine(ctx, config, laptop, palette));
        card.addView(buildActionsLine(ctx, laptop, palette, listener));
        return card;
    }

    private static LinearLayout buildHeaderLine(
            Context ctx, ProxyConfig config, PairedLaptop laptop, ThemePalette palette, long nowMs) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP); // the dot and status stay with the first line of the name

        boolean connected = laptop.isConnected(nowMs);
        boolean limitReached = config.isLimitReached(laptop);
        int dotColor = connected ? palette.dotConnected : (limitReached ? palette.dotError : palette.dotStopped);
        View dot = new View(ctx);
        int dotSize = dp(ctx, 12);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotSize, dotSize);
        dotLp.setMarginEnd(dp(ctx, 8));
        dot.setBackground(ThemePalette.oval(dotColor));
        row.addView(dot, dotLp);

        TextView title = new TextView(ctx);
        title.setText(laptop.displayName());
        title.setTextSize(16);
        title.setTypeface(ThemePalette.fontWeight(true));
        title.setTextColor(palette.text);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setOnClickListener(v -> showFullName(ctx, palette, laptop.displayName()));
        dotLp.topMargin = Math.max(0, (title.getLineHeight() - dotSize) / 2);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(title, titleLp);

        TextView status = new TextView(ctx);
        status.setText(connected ? "Connected" : "Not connected");
        status.setTextSize(14);
        status.setTypeface(ThemePalette.fontWeight(false));
        status.setTextColor(connected ? palette.dotConnected : (limitReached ? palette.errorText : palette.muted));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.setMarginStart(dp(ctx, 8));
        if (isTight(ctx)) {
            // Narrow screen with large text: the status goes under the name instead of squeezing it.
            LinearLayout stack = new LinearLayout(ctx);
            stack.setOrientation(LinearLayout.VERTICAL);
            row.removeView(title);
            // Explicit widths: the side-by-side "0 wide, take the rest" rule would hide the name here.
            stack.addView(title, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            stack.addView(status);
            row.addView(stack, titleLp);
        } else {
            row.addView(status, stLp);
        }
        return row;
    }

    private static boolean isTight(Context ctx) {
        android.content.res.Configuration c = ctx.getResources().getConfiguration();
        return c.screenWidthDp / c.fontScale < 300;
    }

    private static TextView buildDetailLine(
            Context ctx, ProxyConfig config, PairedLaptop laptop, ThemePalette palette) {
        String addr = laptop.getIp() + (laptop.getPort() > 0 ? ":" + laptop.getPort() : "");
        String usage = "Mobile data today: " + UiFormat.formatBytes(laptop.getBytesToday());
        if (!laptop.isOwner() && config.getFriendLimitMb() > 0) {
            usage += " of " + config.getFriendLimitMb() + " MB";
        }
        boolean limitReached = config.isLimitReached(laptop);
        String text = laptop.getName().isEmpty() ? usage : addr + "\n" + usage;
        if (limitReached) {
            text += "\nDaily limit reached. New connections refused.";
        }
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTypeface(ThemePalette.fontWeight(false));
        tv.setTextColor(limitReached ? palette.errorText : palette.muted);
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
        ownerSwitch.setTextSize(14);
        ownerSwitch.setTypeface(ThemePalette.fontWeight(false));
        ownerSwitch.setTextColor(palette.text);
        ownerSwitch.setChecked(laptop.isOwner());
        ownerSwitch.setMinHeight(dp(ctx, 48));
        tintSwitch(ownerSwitch, palette);
        ownerSwitch.setOnCheckedChangeListener(
                (btn, checked) -> listener.onToggleOwner(laptop.getId(), checked));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(ownerSwitch, swLp);

        Button removeBtn = new Button(ctx, null, android.R.attr.borderlessButtonStyle);
        removeBtn.setText(R.string.remove_laptop);
        removeBtn.setAllCaps(false);
        removeBtn.setTextSize(14);
        removeBtn.setTypeface(ThemePalette.fontWeight(true));
        removeBtn.setTextColor(palette.errorText);
        removeBtn.setBackground(ThemePalette.focusableRect(
                palette.surfaceSub, palette.errorText, palette.errorText, dp(ctx, 8), dp(ctx, 1), dp(ctx, 2)));
        removeBtn.setPadding(dp(ctx, 12), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8));
        removeBtn.setMinHeight(dp(ctx, 48));
        removeBtn.setStateListAnimator(null);
        removeBtn.setOnClickListener(v -> listener.onRemoveLaptop(laptop.getId()));
        LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rmLp.setMarginStart(dp(ctx, 8));
        row.addView(removeBtn, rmLp);
        if (isTight(ctx)) {
            row.setOrientation(LinearLayout.VERTICAL);
            row.setGravity(Gravity.START);
            swLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            swLp.weight = 0;
            rmLp.setMarginStart(0);
        }
        return row;
    }

    /** Own drawables: the system track is drawn so faintly that the off state disappears. */
    static void tintSwitch(Switch sw, ThemePalette palette) {
        Context ctx = sw.getContext();
        StateListDrawable thumb = new StateListDrawable();
        thumb.addState(new int[] {android.R.attr.state_checked}, switchThumb(ctx, palette.surface));
        thumb.addState(new int[0], switchThumb(ctx, palette.border));
        StateListDrawable track = new StateListDrawable();
        track.addState(new int[] {android.R.attr.state_checked},
                switchTrack(ctx, palette.accentText, palette.accentText));
        track.addState(new int[0], switchTrack(ctx, palette.surface, palette.border));
        sw.setThumbDrawable(thumb);
        sw.setTrackDrawable(track);
        sw.setSwitchMinWidth(dp(ctx, 48));
        sw.refreshDrawableState(); // an already-checked switch would keep the off colours
    }

    private static Drawable switchThumb(Context ctx, int color) {
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        // Layer insets, not InsetDrawable: Switch reads padding and pushes the thumb past the track.
        LayerDrawable thumb = new LayerDrawable(new Drawable[] {dot});
        thumb.setLayerSize(0, dp(ctx, 16), dp(ctx, 16));
        thumb.setLayerInset(0, dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4));
        return thumb;
    }

    private static Drawable switchTrack(Context ctx, int fill, int stroke) {
        GradientDrawable pill = ThemePalette.roundedRect(fill, dp(ctx, 12));
        pill.setStroke(dp(ctx, 2), stroke);
        pill.setSize(dp(ctx, 48), dp(ctx, 24));
        return pill;
    }

    static void showLimitFullDialog(Context ctx, ThemePalette palette) {
        LinearLayout box = buildDialogBox(ctx, palette,
                "3 laptops already paired",
                "PhoneLane supports up to " + LaptopStore.MAX_LAPTOPS
                        + " paired laptops at once. Remove one from the list first, then scan again.");
        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(box).create();
        LinearLayout actions = buildDialogActions(ctx);
        Button okBtn = buildFilledDialogButton(ctx, palette, "OK", palette.primary, palette.onPrimary);
        okBtn.setOnClickListener(v -> dialog.dismiss());
        actions.addView(okBtn);
        box.addView(actions);
        showTransparentDialog(dialog);
    }

    private static void showFullName(Context ctx, ThemePalette palette, String name) {
        LinearLayout box = buildDialogBox(ctx, palette, "Laptop name", name);
        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(box).create();
        LinearLayout actions = buildDialogActions(ctx);
        Button close = buildCancelDialogButton(ctx, palette);
        close.setText("Close");
        close.setOnClickListener(v -> dialog.dismiss());
        actions.addView(close);
        box.addView(actions);
        showTransparentDialog(dialog);
    }

    static void showQuitConfirmDialog(Context ctx, ThemePalette palette, Runnable onConfirm) {
        showDestructiveDialog(ctx, palette, "Quit PhoneLane?",
                "This stops laptop sharing and phone routing until you open PhoneLane again.",
                "Quit", onConfirm);
    }

    static void showRemoveConfirmDialog(Context ctx, ThemePalette palette, Runnable onConfirm) {
        showDestructiveDialog(ctx, palette, "Remove this laptop?",
                "It is disconnected now and has to scan the QR code again to come back.",
                "Remove", onConfirm);
    }

    private static void showDestructiveDialog(Context ctx, ThemePalette palette,
            String title, String body, String action, Runnable onConfirm) {
        LinearLayout box = buildDialogBox(ctx, palette, title, body);
        AlertDialog dialog = new AlertDialog.Builder(ctx).setView(box).create();
        LinearLayout actions = buildDialogActions(ctx);

        Button cancelBtn = buildCancelDialogButton(ctx, palette);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        actions.addView(cancelBtn);

        Button quitBtn = buildFilledDialogButton(ctx, palette, action, palette.stopBg, palette.onStop);
        LinearLayout.LayoutParams quitLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        quitLp.setMarginStart(dp(ctx, 8));
        quitBtn.setOnClickListener(v -> {
            dialog.dismiss();
            onConfirm.run();
        });
        actions.addView(quitBtn, quitLp);
        box.addView(actions);
        showTransparentDialog(dialog);
    }

    static LinearLayout buildDialogBox(
            Context ctx, ThemePalette palette, String titleText, String bodyText) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(ctx, 24);
        box.setPadding(pad, pad, pad, dp(ctx, 16));
        box.setBackground(ThemePalette.roundedRect(palette.surface, dp(ctx, 16)));

        TextView title = new TextView(ctx);
        title.setText(titleText);
        title.setTextSize(20);
        title.setTypeface(ThemePalette.fontWeight(true));
        title.setTextColor(palette.text);
        box.addView(title);

        TextView msg = new TextView(ctx);
        msg.setText(bodyText);
        msg.setTextSize(14);
        msg.setTypeface(ThemePalette.fontWeight(false));
        msg.setTextColor(palette.muted);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.topMargin = dp(ctx, 8);
        box.addView(msg, msgLp);
        return box;
    }

    private static LinearLayout buildDialogActions(Context ctx) {
        LinearLayout actions = new LinearLayout(ctx);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(ctx, 16);
        actions.setLayoutParams(actLp);
        return actions;
    }

    static Button buildCancelDialogButton(Context ctx, ThemePalette palette) {
        Button cancelBtn = new Button(ctx, null, android.R.attr.borderlessButtonStyle);
        cancelBtn.setText("Cancel");
        cancelBtn.setAllCaps(false);
        cancelBtn.setTextSize(14);
        cancelBtn.setTypeface(ThemePalette.fontWeight(false));
        cancelBtn.setTextColor(palette.muted);
        cancelBtn.setBackground(ThemePalette.focusableRect(
                palette.surface, 0, palette.accentText, dp(ctx, 12), 0, dp(ctx, 2)));
        cancelBtn.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8));
        cancelBtn.setMinHeight(dp(ctx, 48));
        cancelBtn.setStateListAnimator(null);
        return cancelBtn;
    }

    static Button buildFilledDialogButton(
            Context ctx, ThemePalette palette, String label, int bgColor, int fgColor) {
        Button btn = new Button(ctx);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(14);
        btn.setTypeface(ThemePalette.fontWeight(true));
        btn.setTextColor(fgColor);
        btn.setBackground(ThemePalette.focusableRect(
                bgColor, 0, palette.text, dp(ctx, 12), 0, dp(ctx, 3)));
        btn.setStateListAnimator(null);
        btn.setMinHeight(dp(ctx, 48));
        btn.setPadding(dp(ctx, 16), dp(ctx, 8), dp(ctx, 16), dp(ctx, 8));
        return btn;
    }

    // Rapid taps used to stack the same dialog several times: while one is showing, ignore the next.
    private static WeakReference<AlertDialog> shownDialog;

    static void showTransparentDialog(AlertDialog dialog) {
        AlertDialog open = shownDialog == null ? null : shownDialog.get();
        if (open != null && open.isShowing()) return;
        shownDialog = new WeakReference<>(dialog);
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
        LinearLayout actions = buildDialogActions(ctx);

        Button cancelBtn = buildCancelDialogButton(ctx, palette);
        cancelBtn.setOnClickListener(v -> {
            onCancel.run();
            dialog.dismiss();
        });
        actions.addView(cancelBtn);

        Button pairBtn = buildFilledDialogButton(ctx, palette, "Pair", palette.primary, palette.onPrimary);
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
