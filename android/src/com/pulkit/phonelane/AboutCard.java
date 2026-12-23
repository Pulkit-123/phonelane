package com.pulkit.phonelane;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.widget.Button;
import android.widget.TextView;

/** The text and links of the About card in Settings. */
final class AboutCard {
    private static final String REPO_URL = "https://github.com/Pulkit-123/phonelane";

    private AboutCard() {}

    /** Problems opening a link are shown in {@code status}, which sits on the same card. */
    static void bind(Activity activity, TextView status) {
        link(activity, status, R.id.source_btn, REPO_URL);
        link(activity, status, R.id.privacy_btn, REPO_URL + "/blob/main/PRIVACY.md");
        link(activity, status, R.id.licence_btn, REPO_URL + "/blob/main/LICENSE");
        link(activity, status, R.id.donate_btn, "https://github.com/sponsors/Pulkit-123");
    }

    static void applyTheme(Activity activity, ThemePalette palette) {
        float density = activity.getResources().getDisplayMetrics().density;
        ((TextView) activity.findViewById(R.id.about_title)).setTextColor(palette.text);
        ((TextView) activity.findViewById(R.id.about_by_text)).setTextColor(palette.muted);
        ((TextView) activity.findViewById(R.id.uninstall_text)).setTextColor(palette.muted);
        for (int id : new int[] {R.id.source_btn, R.id.privacy_btn, R.id.licence_btn, R.id.donate_btn}) {
            Button button = activity.findViewById(id);
            button.setBackground(ThemePalette.focusableRect(palette.surface, palette.border, palette.accentText,
                    12 * density, Math.round(density), Math.round(2 * density)));
            button.setTextColor(palette.accentText);
        }
    }

    private static void link(Activity activity, TextView status, int buttonId, String url) {
        activity.findViewById(buttonId).setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException e) {
                status.setText("No browser app found. The page is " + url);
            }
        });
    }
}
