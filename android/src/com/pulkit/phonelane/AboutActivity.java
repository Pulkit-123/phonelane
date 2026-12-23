package com.pulkit.phonelane;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

/** The About screen: version, update check, project links and the maker. Back returns to Settings. */
public final class AboutActivity extends Activity {
    private static final String REPO_URL = "https://github.com/Pulkit-123/phonelane";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppState.ensureLoaded(this);
        ThemePalette.enableEdgeToEdge(this);
        setContentView(R.layout.activity_about);
        findViewById(R.id.about_root).setOnApplyWindowInsetsListener((v, insets) -> {
            int[] sys = ThemePalette.systemInsets(insets);
            v.setPadding(sys[0], sys[1], sys[2], sys[3]);
            return insets;
        });
        bind();
        applyTheme(ThemePalette.resolve(this, AppState.getThemeMode()));
    }

    private void bind() {
        findViewById(R.id.about_back).setOnClickListener(v -> finish());
        ((TextView) findViewById(R.id.about_version))
                .setText("Version " + UpdateHelper.installedVersionName(this));
        TextView status = findViewById(R.id.update_status_text);
        View update = findViewById(R.id.about_update);
        update.setOnClickListener(v -> {
            status.setVisibility(View.VISIBLE);
            UpdateHelper.checkForUpdates(this, status, update, findViewById(R.id.update_spinner));
        });
        if (UpdateHelper.installedByStore(this)) { // a GitHub APK could not install over the store's signature
            update.setVisibility(View.GONE);
        }
        TextView error = findViewById(R.id.link_error);
        link(error, R.id.source_row, REPO_URL);
        link(error, R.id.licence_row, REPO_URL + "/blob/main/LICENSE");
        link(error, R.id.privacy_row, REPO_URL + "/blob/main/PRIVACY.md");
        link(error, R.id.donate_row, "https://github.com/sponsors/Pulkit-123");
        link(error, R.id.contact_row, REPO_URL + "/issues");
    }

    /** Problems opening a link are shown in {@code error}, under the links. */
    private void link(TextView error, int rowId, String url) {
        findViewById(rowId).setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (ActivityNotFoundException e) {
                error.setText("No browser app found. The page is " + url);
                error.setVisibility(View.VISIBLE);
            }
        });
    }

    private void applyTheme(ThemePalette palette) {
        float density = getResources().getDisplayMetrics().density;
        ThemePalette.applySystemBarAppearance(this, palette.isDark);
        findViewById(R.id.about_root).setBackgroundColor(palette.bg);
        ImageButton back = findViewById(R.id.about_back);
        back.setColorFilter(palette.text);
        back.setBackground(ThemePalette.focusableRect(palette.bg, 0, palette.accentText,
                24 * density, 0, Math.round(2 * density)));
        ((TextView) findViewById(R.id.about_name)).setTextColor(palette.text);
        ((TextView) findViewById(R.id.about_what)).setTextColor(palette.text);
        for (int id : new int[] {R.id.about_version, R.id.update_status_text,
                R.id.about_uninstall, R.id.link_error}) {
            ((TextView) findViewById(id)).setTextColor(palette.muted);
        }
        ((TextView) findViewById(R.id.update_title)).setTextColor(palette.text);
        ((ProgressBar) findViewById(R.id.update_spinner))
                .setIndeterminateTintList(ColorStateList.valueOf(palette.muted));
        View update = findViewById(R.id.about_update);
        update.setBackground(ThemePalette.focusableRect(palette.surface, 0, palette.accentText,
                16 * density, 0, Math.round(2 * density)));
        styleRows(this, findViewById(R.id.about_links), palette);
        ((ImageView) findViewById(R.id.about_lockup))
                .setImageResource(palette.isDark ? R.drawable.pka_lockup_dark : R.drawable.pka_lockup);
    }

    /** One rounded card of full-width rows with hairlines between them; also used for the Settings row. */
    static void styleRows(Activity activity, ViewGroup card, ThemePalette palette) {
        float density = activity.getResources().getDisplayMetrics().density;
        card.setBackground(ThemePalette.roundedRect(palette.surface, 16 * density));
        card.setClipToOutline(true);
        for (int i = 0; i < card.getChildCount(); i++) {
            View child = card.getChildAt(i);
            if (child instanceof TextView) {
                TextView row = (TextView) child;
                row.setTextColor(palette.text);
                row.setCompoundDrawableTintList(ColorStateList.valueOf(palette.muted));
                row.setBackground(ThemePalette.focusableRect(palette.surface, 0, palette.accentText,
                        16 * density, 0, Math.round(2 * density)));
            } else {
                child.setBackgroundColor(palette.surfaceSub);
            }
        }
    }
}
