package com.pulkit.phonelane;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.DnsProviderStore;
import com.pulkit.phonelane.core.UiFormat;
import java.util.ArrayList;
import java.util.List;

/** Per-app bottom sheet: Private DNS switch + provider drop-down, and Mobile-data fallback. */
final class AppSheetDialog {
    private static final class Option {
        final String id;
        final String label;
        final boolean missing;

        Option(String id, String label, boolean missing) {
            this.id = id;
            this.label = label;
            this.missing = missing;
        }
    }

    private AppSheetDialog() {}

    static void show(
            Activity activity,
            ThemePalette palette,
            AppListHelper.AppEntry app,
            Runnable onChanged,
            Runnable onDismissed) {
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(buildContent(activity, palette, dialog, app, onChanged));
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        dialog.setOnDismissListener(d -> onDismissed.run());
        dialog.show();
    }

    private static LinearLayout buildContent(
            Activity activity,
            ThemePalette palette,
            Dialog dialog,
            AppListHelper.AppEntry app,
            Runnable onChanged) {
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(activity, 24), dp(activity, 24), dp(activity, 24), dp(activity, 24));
        sheet.setBackground(ThemePalette.roundedRect(palette.surface, dp(activity, 24)));

        sheet.addView(buildHeader(activity, palette, app));
        addUsageLine(activity, sheet, palette, app.packageName);
        if (!VpnState.isRunning()) {
            addNote(activity, sheet, palette, "Applies when you press Start", palette.muted);
        }
        if (PrivateDnsWarning.isAndroidHostnameMode(activity)) {
            addNote(activity, sheet, palette, PrivateDnsWarning.WARNING_TEXT, palette.errorText);
        }
        addPrivateDnsControls(activity, sheet, palette, app.packageName, onChanged);
        addFallbackSwitch(activity, sheet, palette, app.packageName, onChanged);

        Button done = LaptopRowHelper.buildCancelDialogButton(activity, palette);
        done.setText("Done");
        done.setTextColor(palette.accentText);
        done.setBackground(ThemePalette.focusableRect(
                palette.surface, palette.border, palette.accentText,
                dp(activity, 8), dp(activity, 1), dp(activity, 2)));
        done.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48));
        doneLp.topMargin = dp(activity, 16);
        sheet.addView(done, doneLp);
        return sheet;
    }

    private static LinearLayout buildHeader(
            Activity activity, ThemePalette palette, AppListHelper.AppEntry app) {
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(app.icon);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                dp(activity, 40), dp(activity, 40));
        iconLp.setMarginEnd(dp(activity, 12));
        header.addView(icon, iconLp);

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(activity);
        name.setText(app.label);
        name.setTextSize(20);
        name.setTypeface(ThemePalette.fontWeight(true));
        name.setTextColor(palette.text);
        titles.addView(name);

        TextView pkg = new TextView(activity);
        pkg.setText(app.packageName);
        pkg.setTextSize(14);
        pkg.setTypeface(ThemePalette.fontWeight(false));
        pkg.setTextColor(palette.muted);
        titles.addView(pkg);
        header.addView(titles, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return header;
    }

    private static void addUsageLine(
            Activity activity, LinearLayout sheet, ThemePalette palette, String pkg) {
        long mobile = VpnState.getAppMonthlyMobileBytes(activity, pkg);
        long wifi = VpnState.getAppMonthlyWifiBytes(activity, pkg);
        addNote(activity, sheet, palette,
                "This month: Mobile " + UiFormat.formatBytes(mobile)
                        + ", Wi-Fi " + UiFormat.formatBytes(wifi),
                palette.muted);
    }

    private static void addPrivateDnsControls(
            Activity activity,
            LinearLayout sheet,
            ThemePalette palette,
            String pkg,
            Runnable onChanged) {
        String currentId = VpnState.getAppProviderId(activity, pkg);
        boolean isOn = currentId != null && !currentId.isEmpty();
        List<Option> options = buildOptions(activity, currentId);

        LinearLayout pickerBox = new LinearLayout(activity);
        pickerBox.setOrientation(LinearLayout.VERTICAL);
        pickerBox.setVisibility(isOn ? View.VISIBLE : View.GONE);
        Spinner spinner = buildProviderSpinner(
                activity, palette, pkg, currentId, isOn, options, onChanged);
        TextView pickerLabel = createPickerLabel(activity, palette, spinner);
        pickerBox.addView(pickerLabel);
        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        spLp.topMargin = dp(activity, 4);
        pickerBox.addView(spinner, spLp);

        Switch sw = createSwitch(activity, palette, "Private DNS", isOn);
        sw.setOnCheckedChangeListener((b, checked) ->
                onTogglePrivateDns(activity, pkg, checked, options, spinner, pickerBox, onChanged));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.topMargin = dp(activity, 16);
        sheet.addView(sw, swLp);

        addDesc(activity, sheet, palette,
                "Send website name lookups through the provider you pick. "
                        + "Lookups for this app may also go over mobile data.");
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.topMargin = dp(activity, 8);
        sheet.addView(pickerBox, boxLp);
    }

    private static TextView createPickerLabel(
            Activity activity, ThemePalette palette, Spinner spinner) {
        TextView pickerLabel = new TextView(activity);
        pickerLabel.setText("Provider");
        pickerLabel.setTextSize(14);
        pickerLabel.setTypeface(ThemePalette.fontWeight(false));
        pickerLabel.setTextColor(palette.muted);
        pickerLabel.setLabelFor(spinner.getId());
        return pickerLabel;
    }

    private static Spinner buildProviderSpinner(
            Activity activity,
            ThemePalette palette,
            String pkg,
            String currentId,
            boolean isOn,
            List<Option> options,
            Runnable onChanged) {
        Spinner spinner = new Spinner(activity);
        spinner.setId(View.generateViewId());
        spinner.setMinimumHeight(dp(activity, 48));
        spinner.setBackground(ThemePalette.focusableRect(
                palette.surfaceSub, palette.border, palette.accentText,
                dp(activity, 8), dp(activity, 1), dp(activity, 2)));
        spinner.setPopupBackgroundDrawable(ThemePalette.roundedRect(palette.surface, dp(activity, 12)));
        spinner.setAdapter(new OptionAdapter(activity, palette, options, spinner));
        int initialIndex = findIndex(options, isOn ? currentId : VpnState.getDefaultProviderId(activity));
        if (initialIndex >= 0) {
            spinner.setSelection(initialIndex, false);
        }
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                Option opt = options.get(pos);
                String stored = VpnState.getAppProviderId(activity, pkg);
                if (!opt.missing && stored != null && !opt.id.equals(stored)) {
                    VpnState.setAppProvider(activity, pkg, opt.id);
                    onChanged.run();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        return spinner;
    }

    private static void onTogglePrivateDns(
            Activity activity,
            String pkg,
            boolean checked,
            List<Option> options,
            Spinner spinner,
            LinearLayout pickerBox,
            Runnable onChanged) {
        if (checked) {
            String existing = VpnState.getAppProviderId(activity, pkg);
            String targetId = (existing != null && !existing.isEmpty())
                    ? existing
                    : VpnState.getDefaultProviderId(activity);
            if (VpnState.getProviderById(activity, targetId) != null) {
                VpnState.setAppProvider(activity, pkg, targetId);
            }
            int idx = findIndex(options, targetId);
            if (idx >= 0) {
                spinner.setSelection(idx, false);
            }
            pickerBox.setVisibility(View.VISIBLE);
        } else {
            VpnState.setAppProvider(activity, pkg, "");
            pickerBox.setVisibility(View.GONE);
        }
        onChanged.run();
    }

    private static void addFallbackSwitch(
            Activity activity,
            LinearLayout sheet,
            ThemePalette palette,
            String pkg,
            Runnable onChanged) {
        Switch sw = createSwitch(
                activity, palette, "Mobile-data fallback", VpnState.isFallbackApp(activity, pkg));
        sw.setOnCheckedChangeListener((b, checked) -> {
            VpnState.setFallbackApp(activity, pkg, checked);
            onChanged.run();
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.topMargin = dp(activity, 16);
        sheet.addView(sw, swLp);

        addDesc(activity, sheet, palette,
                "Retry on mobile data if Wi-Fi blocks or drops connections. "
                        + "Lookups for this app may also go over mobile data.");
    }

    private static List<Option> buildOptions(Activity activity, String currentId) {
        List<Option> options = new ArrayList<>();
        List<DnsProviderStore.Provider> providers = VpnState.getProviders(activity);
        boolean foundCurrent = currentId == null || currentId.isEmpty();
        for (DnsProviderStore.Provider p : providers) {
            options.add(new Option(p.id, p.name, false));
            if (p.id.equals(currentId)) {
                foundCurrent = true;
            }
        }
        if (!foundCurrent) {
            options.add(0, new Option(currentId, "Missing provider", true));
        }
        return options;
    }

    private static int findIndex(List<Option> options, String id) {
        if (id == null) {
            return -1;
        }
        for (int i = 0; i < options.size(); i++) {
            if (id.equals(options.get(i).id)) {
                return i;
            }
        }
        return -1;
    }

    private static Switch createSwitch(
            Activity activity, ThemePalette palette, String title, boolean checked) {
        Switch sw = new Switch(activity);
        sw.setText(title);
        sw.setTextSize(16);
        sw.setTypeface(ThemePalette.fontWeight(false));
        sw.setTextColor(palette.text);
        sw.setChecked(checked);
        sw.setMinHeight(dp(activity, 48));
        LaptopRowHelper.tintSwitch(sw, palette);
        return sw;
    }

    private static void addNote(
            Activity activity, LinearLayout parent, ThemePalette palette, String text, int color) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTypeface(ThemePalette.fontWeight(false));
        tv.setTextColor(color);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(activity, 12);
        parent.addView(tv, lp);
    }

    private static void addDesc(
            Activity activity, LinearLayout parent, ThemePalette palette, String text) {
        TextView desc = new TextView(activity);
        desc.setText(text);
        desc.setTextSize(14);
        desc.setTypeface(ThemePalette.fontWeight(false));
        desc.setTextColor(palette.muted);
        parent.addView(desc);
    }

    private static final class OptionAdapter extends BaseAdapter {
        private final Activity activity;
        private final ThemePalette palette;
        private final List<Option> options;
        private final Spinner spinner;

        OptionAdapter(Activity activity, ThemePalette palette, List<Option> options, Spinner spinner) {
            this.activity = activity;
            this.palette = palette;
            this.options = options;
            this.spinner = spinner;
        }

        @Override
        public int getCount() {
            return options.size();
        }

        @Override
        public Option getItem(int position) {
            return options.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            TextView tv = convertView instanceof TextView
                    ? (TextView) convertView : new TextView(activity);
            Option opt = options.get(position);
            tv.setText(opt.label);
            tv.setTextSize(14);
            tv.setTypeface(ThemePalette.fontWeight(false));
            tv.setTextColor(opt.missing ? palette.errorText : palette.text);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setMinHeight(dp(activity, 48));
            tv.setPadding(dp(activity, 12), 0, dp(activity, 12), 0);
            android.graphics.drawable.Drawable arrow =
                    activity.getDrawable(android.R.drawable.arrow_down_float);
            if (arrow != null) {
                arrow = arrow.mutate();
                arrow.setTint(palette.muted);
                tv.setCompoundDrawablesWithIntrinsicBounds(null, null, arrow, null);
                tv.setCompoundDrawablePadding(dp(activity, 8));
            }
            return tv;
        }

        @Override
        public View getDropDownView(int position, View convertView, ViewGroup parent) {
            TextView tv = convertView instanceof TextView
                    ? (TextView) convertView : new TextView(activity);
            Option opt = options.get(position);
            boolean selected = spinner.getSelectedItemPosition() == position;
            int tint = (palette.accentText & 0x00FFFFFF) | 0x33000000;
            tv.setText(opt.label);
            tv.setTextSize(16);
            tv.setTypeface(ThemePalette.fontWeight(selected));
            tv.setTextColor(opt.missing ? palette.errorText : palette.text);
            tv.setBackgroundColor(selected ? tint : palette.surface);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setMinHeight(dp(activity, 48));
            tv.setPadding(dp(activity, 16), dp(activity, 8), dp(activity, 16), dp(activity, 8));
            return tv;
        }
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
