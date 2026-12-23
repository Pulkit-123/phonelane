package com.pulkit.phonelane;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** First-run and Settings-accessible explanation of local VPN, data, probes, and notifications. */
final class FirstRunDialog {
    private FirstRunDialog() {}

    static void show(Activity activity, ThemePalette palette, Runnable onAccepted) {
        showInternal(activity, palette, false, onAccepted);
    }

    static void showReadOnly(Activity activity, ThemePalette palette) {
        showInternal(activity, palette, true, null);
    }

    private static Dialog shown;

    private static void showInternal(
            Activity activity, ThemePalette palette, boolean readOnly, Runnable onAccepted) {
        // Rapid taps must not stack the sheet: a leftover copy could record a choice after routing started.
        if (shown != null && shown.isShowing()) {
            return;
        }
        Dialog dialog = new Dialog(activity);
        shown = dialog;
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(readOnly);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 24);
        box.setPadding(p, p, p, p);
        box.setBackground(ThemePalette.roundedRect(palette.surface, dp(activity, 16)));

        TextView title = new TextView(activity);
        title.setText("How PhoneLane works");
        title.setTextSize(20);
        title.setTypeface(ThemePalette.fontWeight(true));
        title.setTextColor(palette.text);
        box.addView(title);

        addItem(activity, box, palette, "What it does",
                "Shares mobile data with your paired laptop, and optionally routes selected phone apps through Private DNS or mobile data when Wi-Fi blocks them.");
        addItem(activity, box, palette, "Local VPN, no server",
                "Phone routing uses Android's VPN permission locally on your phone. Traffic goes straight to the destination with no PhoneLane server.");
        addItem(activity, box, palette, "What it reads",
                "Reads destination hostnames and IP addresses to choose Wi-Fi or mobile data, never your encrypted message or page contents.");
        addItem(activity, box, palette, "Mobile data and test connections",
                "Fallback routing and Private DNS over cellular use your mobile data plan and may cost money. For fallback apps, PhoneLane may make brief TLS test connections (no app data) to check if Wi-Fi is blocking a site.");
        addItem(activity, box, palette, "Notifications",
                "Used to keep routing active in the background and alert you if routing stops or hits your monthly limit.");
        addItem(activity, box, palette, "Limits",
                "Phone routing cannot run alongside another VPN, does not route IPv6, and cannot spot a block page sent with a valid certificate. Plain http:// pages are not encrypted, so they pass through readable. Laptop sharing switches itself off after a spell without use (10 minutes unless changed from the laptop). There has been no independent security audit.");
        addItem(activity, box, palette, "Uninstalling",
                activity.getString(R.string.about_uninstall));

        if (readOnly) {
            addCloseButton(activity, box, palette, dialog);
        } else {
            addButtons(activity, box, palette, dialog, onAccepted);
        }
        scroll.addView(box);
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.CENTER);
        }
        dialog.setOnDismissListener(d -> shown = null);
        dialog.show();
    }

    private static void addCloseButton(
            Activity activity, LinearLayout box, ThemePalette palette, Dialog dialog) {
        Button close = new Button(activity);
        close.setText("Got it");
        close.setAllCaps(false);
        close.setTextSize(16);
        close.setTypeface(ThemePalette.fontWeight(true));
        close.setMinimumHeight(dp(activity, 48));
        close.setStateListAnimator(null);
        close.setBackground(ThemePalette.focusableRect(
                palette.primary, 0, palette.text, dp(activity, 12), 0, dp(activity, 3)));
        close.setTextColor(palette.onPrimary);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 16);
        close.setOnClickListener(v -> dialog.dismiss());
        box.addView(close, lp);
    }

    private static void addButtons(
            Activity activity, LinearLayout box, ThemePalette palette, Dialog dialog, Runnable onAccepted) {
        Button accept = new Button(activity);
        accept.setText("Allow and continue");
        accept.setAllCaps(false);
        accept.setTextSize(16);
        accept.setTypeface(ThemePalette.fontWeight(true));
        accept.setMinimumHeight(dp(activity, 48));
        accept.setStateListAnimator(null);
        accept.setBackground(ThemePalette.focusableRect(
                palette.primary, 0, palette.text, dp(activity, 12), 0, dp(activity, 3)));
        accept.setTextColor(palette.onPrimary);
        LinearLayout.LayoutParams acceptLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        acceptLp.topMargin = dp(activity, 16);
        accept.setOnClickListener(v -> {
            VpnState.setFirstRunDecision(activity, true);
            dialog.dismiss();
            if (onAccepted != null) {
                onAccepted.run();
            }
        });
        box.addView(accept, acceptLp);

        Button decline = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        decline.setText("Use laptop sharing only");
        decline.setAllCaps(false);
        decline.setTextSize(14);
        decline.setTypeface(ThemePalette.fontWeight(false));
        decline.setMinimumHeight(dp(activity, 48));
        decline.setStateListAnimator(null);
        decline.setBackground(ThemePalette.focusableRect(
                palette.surface, 0, palette.accentText, dp(activity, 12), 0, dp(activity, 2)));
        decline.setTextColor(palette.muted);
        LinearLayout.LayoutParams declineLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        declineLp.topMargin = dp(activity, 8);
        decline.setOnClickListener(v -> {
            VpnState.setFirstRunDecision(activity, false);
            dialog.dismiss();
        });
        box.addView(decline, declineLp);
    }

    private static void addItem(
            Activity activity, LinearLayout parent, ThemePalette palette, String heading, String body) {
        TextView h = new TextView(activity);
        h.setText(heading);
        h.setTextSize(14);
        h.setTypeface(ThemePalette.fontWeight(true));
        h.setTextColor(palette.text);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.topMargin = dp(activity, 12);
        parent.addView(h, hLp);

        TextView b = new TextView(activity);
        b.setText(body);
        b.setTextSize(14);
        b.setTypeface(ThemePalette.fontWeight(false));
        b.setTextColor(palette.muted);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(activity, 4);
        parent.addView(b, bLp);
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
