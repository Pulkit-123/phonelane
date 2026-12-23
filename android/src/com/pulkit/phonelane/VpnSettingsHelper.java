package com.pulkit.phonelane;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.pulkit.phonelane.core.UiFormat;

/** Manages the Phone routing monthly usage, mobile data limit, and privacy card in Settings. */
final class VpnSettingsHelper {
    private final Activity activity;
    private LinearLayout cardVpnSettings;
    private TextView sectionLabel;
    private TextView monthlyUsageText;
    private TextView limitLabel;
    private EditText limitInput;
    private Button saveLimitBtn;
    private TextView limitHintText;
    private TextView privacyInfoBtn;
    private ThemePalette palette;
    private boolean limitErrorShown;

    VpnSettingsHelper(Activity activity) {
        this.activity = activity;
    }

    void bind(View root, Runnable onOpenPrivacyInfo) {
        cardVpnSettings = root.findViewById(R.id.card_vpn_settings);
        sectionLabel = root.findViewById(R.id.vpn_settings_label);
        monthlyUsageText = root.findViewById(R.id.vpn_monthly_usage_text);
        limitLabel = root.findViewById(R.id.vpn_monthly_limit_label);
        limitInput = root.findViewById(R.id.vpn_monthly_limit_input);
        saveLimitBtn = root.findViewById(R.id.vpn_save_limit_btn);
        limitHintText = root.findViewById(R.id.vpn_monthly_limit_hint_text);
        privacyInfoBtn = root.findViewById(R.id.vpn_privacy_info_btn);

        long limit = VpnState.getMonthlyLimitMb(activity);
        limitInput.setText(limit > 0L ? String.valueOf(limit) : "");
        saveLimitBtn.setOnClickListener(v -> onSaveLimit());
        privacyInfoBtn.setOnClickListener(v -> onOpenPrivacyInfo.run());
        refresh();
    }

    void applyTheme(ThemePalette p) {
        this.palette = p;
        cardVpnSettings.setBackground(ThemePalette.roundedRect(p.surface, dp(16)));
        sectionLabel.setTextColor(p.text);
        monthlyUsageText.setTextColor(p.text);
        limitLabel.setTextColor(p.muted);
        limitInput.setTextColor(p.text);
        limitInput.setBackground(ThemePalette.focusableRect(
                p.surfaceSub, p.border, p.accentText, dp(8), dp(1), dp(2)));
        saveLimitBtn.setBackground(ThemePalette.focusableRect(
                p.surface, p.border, p.accentText, dp(12), dp(1), dp(2)));
        saveLimitBtn.setTextColor(p.text);
        limitHintText.setTextColor(limitErrorShown ? p.errorText : p.muted);
        privacyInfoBtn.setBackground(ThemePalette.focusableRect(
                p.surface, 0, p.accentText, dp(8), 0, dp(2)));
        privacyInfoBtn.setTextColor(p.text);
        privacyInfoBtn.setCompoundDrawableTintList(ColorStateList.valueOf(p.muted));
    }

    void refresh() {
        long mobile = VpnState.getTotalMonthlyMobileBytes(activity);
        long wifi = VpnState.getTotalMonthlyWifiBytes(activity);
        monthlyUsageText.setText("This month: Mobile " + UiFormat.formatBytes(mobile)
                + ", Wi-Fi " + UiFormat.formatBytes(wifi));
        if (limitErrorShown) {
            return;
        }
        if (palette != null) {
            limitHintText.setTextColor(palette.muted);
        }
        long limit = VpnState.getMonthlyLimitMb(activity);
        if (limit <= 0L) {
            limitHintText.setText(R.string.no_limit);
        } else if (VpnState.isMonthlyLimitReached(activity)) {
            limitHintText.setText("Limit of " + limit + " MB reached. Mobile data pauses until next month.");
        } else {
            limitHintText.setText("Mobile data pauses at " + limit + " MB this month.");
        }
    }

    private void onSaveLimit() {
        String raw = limitInput.getText() != null ? limitInput.getText().toString().trim() : "";
        long parsed = 0L;
        if (!raw.isEmpty()) {
            try {
                parsed = Math.max(0L, Long.parseLong(raw));
            } catch (NumberFormatException e) {
                limitErrorShown = true;
                limitHintText.setText("Enter a whole number of MB, or leave empty for no limit.");
                if (palette != null) {
                    limitHintText.setTextColor(palette.errorText);
                }
                return;
            }
        }
        limitErrorShown = false;
        VpnState.setMonthlyLimitMb(activity, parsed);
        limitInput.setText(parsed > 0L ? String.valueOf(parsed) : "");
        refresh();
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
