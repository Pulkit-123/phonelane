package com.pulkit.phonelane;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;

/** Detects Android's own hostname-mode Private DNS and shows the Start warning dialog. */
final class PrivateDnsWarning {
    static final String WARNING_TEXT =
            "Android Private DNS is set to a hostname; per-app choices may not apply. "
                    + "Set it to Automatic in Android settings.";

    private PrivateDnsWarning() {}

    static boolean isAndroidHostnameMode(Context context) {
        try {
            String mode = Settings.Global.getString(
                    context.getContentResolver(), "private_dns_mode");
            return "hostname".equals(mode);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void showStartDialog(
            Activity activity, ThemePalette palette, Runnable onStartAnyway) {
        LinearLayout box = LaptopRowHelper.buildDialogBox(
                activity, palette, "Android Private DNS is on", WARNING_TEXT);
        AlertDialog dialog = new AlertDialog.Builder(activity).setView(box).create();

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setGravity(Gravity.END);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = dp(activity, 16);

        Button openBtn = LaptopRowHelper.buildFilledDialogButton(
                activity, palette, "Open settings", palette.primary, palette.onPrimary);
        openBtn.setOnClickListener(v -> {
            dialog.dismiss();
            openAndroidSettings(activity);
        });
        actions.addView(openBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button anywayBtn = LaptopRowHelper.buildCancelDialogButton(activity, palette);
        anywayBtn.setText("Start anyway");
        anywayBtn.setTextColor(palette.text);
        anywayBtn.setBackground(ThemePalette.focusableRect(
                palette.surface, palette.border, palette.accentText,
                dp(activity, 12), dp(activity, 1), dp(activity, 2)));
        LinearLayout.LayoutParams anywayLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        anywayLp.topMargin = dp(activity, 8);
        anywayBtn.setOnClickListener(v -> {
            dialog.dismiss();
            onStartAnyway.run();
        });
        actions.addView(anywayBtn, anywayLp);

        box.addView(actions, actLp);
        LaptopRowHelper.showTransparentDialog(dialog);
    }

    private static void openAndroidSettings(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
        } catch (ActivityNotFoundException e) {
            try {
                activity.startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (ActivityNotFoundException ignored) {
                // No settings activity available on this device.
            }
        }
    }

    private static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }
}
