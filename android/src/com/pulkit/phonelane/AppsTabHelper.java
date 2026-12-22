package com.pulkit.phonelane;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.UiFormat;
import java.util.ArrayList;
import java.util.List;

/** Manages the Apps tab: status row, filters, async-loaded ListView, and per-app sheet. */
final class AppsTabHelper {
    interface Host {
        void onToggleVpn();

        void onRebuildVpnIfRunning();

        void onOpenSettingsForDns();
    }

    private final Activity activity;
    private final Handler uiHandler;
    private final Host host;
    private LinearLayout cardStatus;
    private View statusDot;
    private TextView stateText;
    private Button toggleBtn;
    private TextView detailText;
    private TextView summaryText;
    private Button filterAllBtn;
    private Button filterOnBtn;
    private EditText searchInput;
    private ListView listView;
    private TextView emptyText;
    private ThemePalette palette;
    private List<AppListHelper.AppEntry> allApps = new ArrayList<>();
    private List<AppListHelper.AppEntry> visibleApps = new ArrayList<>();
    private boolean appsLoaded;
    private boolean filterOnlyOn;
    private final AppAdapter adapter = new AppAdapter();

    AppsTabHelper(Activity activity, Handler uiHandler, Host host) {
        this.activity = activity;
        this.uiHandler = uiHandler;
        this.host = host;
    }

    void bind(View root) {
        cardStatus = root.findViewById(R.id.vpn_card_status);
        statusDot = root.findViewById(R.id.vpn_status_dot);
        stateText = root.findViewById(R.id.vpn_state_text);
        toggleBtn = root.findViewById(R.id.vpn_toggle_btn);
        detailText = root.findViewById(R.id.vpn_detail_text);
        summaryText = root.findViewById(R.id.apps_summary_text);
        filterAllBtn = root.findViewById(R.id.filter_all_btn);
        filterOnBtn = root.findViewById(R.id.filter_on_btn);
        searchInput = root.findViewById(R.id.vpn_app_search);
        listView = root.findViewById(R.id.apps_list_view);
        emptyText = root.findViewById(R.id.apps_empty_text);

        listView.setAdapter(adapter);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(dp(6));
        listView.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos >= 0 && pos < visibleApps.size()) {
                showAppSheet(visibleApps.get(pos));
            }
        });

        toggleBtn.setOnClickListener(v -> host.onToggleVpn());
        filterAllBtn.setOnClickListener(v -> setFilter(false));
        filterOnBtn.setOnClickListener(v -> setFilter(true));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                refreshListAndCounts();
            }
        });
        loadAppsAsync();
    }

    private void setFilter(boolean onlyOn) {
        if (filterOnlyOn == onlyOn) {
            return;
        }
        filterOnlyOn = onlyOn;
        applyChipStyles();
        refreshListAndCounts();
    }

    private void loadAppsAsync() {
        new Thread(() -> {
            List<AppListHelper.AppEntry> loaded = AppListHelper.loadLauncherApps(activity);
            uiHandler.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                allApps = loaded;
                appsLoaded = true;
                refreshListAndCounts();
            });
        }, "phonelane-apps").start();
    }

    void applyTheme(ThemePalette p) {
        this.palette = p;
        cardStatus.setBackground(ThemePalette.roundedRect(p.surface, dp(20)));
        stateText.setTextColor(p.text);
        detailText.setTextColor(p.muted);
        summaryText.setTextColor(p.muted);
        searchInput.setTextColor(p.text);
        searchInput.setHintTextColor(p.muted);
        searchInput.setBackground(ThemePalette.roundedRect(p.surface, dp(14)));
        emptyText.setTextColor(p.muted);
        applyChipStyles();
        adapter.notifyDataSetChanged();
    }

    private void applyChipStyles() {
        if (palette == null) {
            return;
        }
        styleChip(filterAllBtn, !filterOnlyOn);
        styleChip(filterOnBtn, filterOnlyOn);
    }

    private void styleChip(Button btn, boolean active) {
        btn.setBackground(ThemePalette.roundedRect(
                active ? palette.primary : palette.surfaceSub, dp(18)));
        btn.setTextColor(active ? palette.onPrimary : palette.muted);
        btn.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
    }

    void refreshStatus() {
        if (palette == null) {
            return;
        }
        boolean running = VpnState.isRunning();
        String err = VpnState.getLastError();
        statusDot.setBackground(ThemePalette.oval(running ? palette.dotConnected : palette.dotStopped));
        stateText.setText(running ? "Running" : "Stopped");
        long mobileBytes = VpnState.getTotalDnsCellularBytes(activity)
                + VpnState.getStats().getTotalCellularBytes();
        long wifiBytes = VpnState.getStats().getTotalWifiBytes();
        if (!running && !err.isEmpty()) {
            detailText.setText(err);
        } else {
            String limitNote = VpnState.isMonthlyLimitReached(activity) ? " \u00b7 Mobile limit reached" : "";
            detailText.setText("Last DNS: " + VpnState.getLastDnsPath()
                    + " \u00b7 Mobile: " + UiFormat.formatBytes(mobileBytes)
                    + " \u00b7 Wi-Fi: " + UiFormat.formatBytes(wifiBytes)
                    + blockSummary() + limitNote);
        }
        toggleBtn.setText(running ? R.string.stop_service : R.string.start_service);
        toggleBtn.setBackground(ThemePalette.roundedRect(
                running ? palette.stopBg : palette.primary, dp(20)));
        toggleBtn.setTextColor(running ? palette.onStop : palette.onPrimary);
    }

    private static String blockSummary() {
        int blocks = VpnState.getStats().getBlockCount();
        return blocks == 0 ? "" : " \u00b7 Blocks: " + blocks
                + " (last " + VpnState.getStats().getLastBlockedHost() + ")";
    }

    void refreshListAndCounts() {
        int onCount = AppListHelper.countAppsOn(activity, allApps);
        if (!appsLoaded) {
            summaryText.setText("Loading apps...");
            filterOnBtn.setText("On (0)");
            listView.setVisibility(View.GONE);
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText("Loading apps...");
            return;
        }
        if (onCount == 0) {
            summaryText.setText("No apps on yet");
        } else if (onCount == 1) {
            summaryText.setText("1 app on");
        } else {
            summaryText.setText(onCount + " apps on");
        }
        filterOnBtn.setText("On (" + onCount + ")");
        String query = searchInput.getText() != null ? searchInput.getText().toString() : "";
        visibleApps = AppListHelper.filterApps(activity, allApps, filterOnlyOn, query);
        adapter.notifyDataSetChanged();
        if (visibleApps.isEmpty()) {
            listView.setVisibility(View.GONE);
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText(filterOnlyOn && query.trim().isEmpty()
                    ? "No apps turned on yet."
                    : "No matching apps.");
        } else {
            emptyText.setVisibility(View.GONE);
            listView.setVisibility(View.VISIBLE);
        }
    }

    private void showAppSheet(AppListHelper.AppEntry app) {
        if (palette == null) {
            return;
        }
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout sheet = buildSheetContent(dialog, app);
        dialog.setContentView(sheet);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        dialog.setOnDismissListener(d -> refreshListAndCounts());
        dialog.show();
    }

    private LinearLayout buildSheetContent(Dialog dialog, AppListHelper.AppEntry app) {
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(22), dp(22), dp(22), dp(28));
        sheet.setBackground(ThemePalette.roundedRect(palette.surface, dp(24)));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(app.icon);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        iconLp.setMarginEnd(dp(14));
        header.addView(icon, iconLp);

        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(activity);
        name.setText(app.label);
        name.setTextSize(18);
        name.setTypeface(null, Typeface.BOLD);
        name.setTextColor(palette.text);
        titles.addView(name);

        TextView pkg = new TextView(activity);
        pkg.setText(app.packageName);
        pkg.setTextSize(12);
        pkg.setTextColor(palette.muted);
        titles.addView(pkg);
        header.addView(titles, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sheet.addView(header);
        addSheetUsageLine(sheet, app.packageName);

        boolean providerSet = !VpnState.getProviderHost(activity).isEmpty();
        addSheetSwitch(sheet, "Private DNS",
                "Send this app's DNS lookups over encrypted Private DNS.",
                VpnState.isPrivateDnsApp(activity, app.packageName),
                providerSet,
                checked -> {
                    VpnState.setPrivateDnsApp(activity, app.packageName, checked);
                    host.onRebuildVpnIfRunning();
                });

        if (!providerSet) {
            Button goSettings = new Button(activity, null, android.R.attr.borderlessButtonStyle);
            goSettings.setText("Set DNS provider in Settings");
            goSettings.setAllCaps(false);
            goSettings.setTextSize(13);
            goSettings.setTypeface(null, Typeface.BOLD);
            goSettings.setTextColor(palette.primary);
            goSettings.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            goSettings.setPadding(0, dp(4), dp(12), dp(4));
            goSettings.setMinHeight(dp(48));
            goSettings.setOnClickListener(v -> {
                dialog.dismiss();
                host.onOpenSettingsForDns();
            });
            sheet.addView(goSettings);
        }

        addSheetSwitch(sheet, "Mobile-data fallback",
                "Retry on mobile data if Wi-Fi blocks or drops connections.",
                VpnState.isFallbackApp(activity, app.packageName),
                true,
                checked -> {
                    VpnState.setFallbackApp(activity, app.packageName, checked);
                    host.onRebuildVpnIfRunning();
                });
        return sheet;
    }

    private void addSheetUsageLine(LinearLayout sheet, String packageName) {
        long wifi = VpnState.getAppMonthlyWifiBytes(activity, packageName);
        long mobile = VpnState.getAppMonthlyMobileBytes(activity, packageName);
        TextView usage = new TextView(activity);
        usage.setText("This month: Wi-Fi " + UiFormat.formatBytes(wifi)
                + " \u00b7 Mobile " + UiFormat.formatBytes(mobile));
        usage.setTextSize(12);
        usage.setTextColor(palette.muted);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        sheet.addView(usage, lp);
    }

    private interface SwitchHandler {
        void onToggle(boolean checked);
    }

    private void addSheetSwitch(
            LinearLayout parent,
            String title,
            String explanation,
            boolean checked,
            boolean enabled,
            SwitchHandler handler) {
        Switch sw = new Switch(activity);
        sw.setText(title);
        sw.setTextSize(15);
        sw.setTextColor(enabled ? palette.text : palette.muted);
        sw.setEnabled(enabled);
        sw.setChecked(checked);
        sw.setMinHeight(dp(48));
        LaptopRowHelper.tintSwitch(sw, palette);
        sw.setOnCheckedChangeListener((b, isChecked) -> handler.onToggle(isChecked));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.topMargin = dp(16);
        parent.addView(sw, swLp);

        TextView desc = new TextView(activity);
        desc.setText(explanation);
        desc.setTextSize(12);
        desc.setTextColor(palette.muted);
        parent.addView(desc);
    }

    private static final class ViewHolder {
        final ImageView icon;
        final TextView name;
        final TextView dnsBadge;
        final TextView dataBadge;

        ViewHolder(ImageView icon, TextView name, TextView dnsBadge, TextView dataBadge) {
            this.icon = icon;
            this.name = name;
            this.dnsBadge = dnsBadge;
            this.dataBadge = dataBadge;
        }
    }

    private final class AppAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return visibleApps.size();
        }

        @Override
        public AppListHelper.AppEntry getItem(int position) {
            return visibleApps.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            ViewHolder vh;
            if (row == null) {
                row = createRowView();
                vh = (ViewHolder) row.getTag();
            } else {
                vh = (ViewHolder) row.getTag();
            }
            AppListHelper.AppEntry app = visibleApps.get(position);
            vh.icon.setImageDrawable(app.icon);
            vh.name.setText(app.label);
            if (palette != null) {
                row.setBackground(ThemePalette.roundedRect(palette.surface, dp(14)));
                vh.name.setTextColor(palette.text);
                styleBadge(vh.dnsBadge);
                styleBadge(vh.dataBadge);
            }
            vh.dnsBadge.setVisibility(
                    VpnState.isPrivateDnsApp(activity, app.packageName) ? View.VISIBLE : View.GONE);
            vh.dataBadge.setVisibility(
                    VpnState.isFallbackApp(activity, app.packageName) ? View.VISIBLE : View.GONE);
            return row;
        }

        private View createRowView() {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(56));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));

            ImageView icon = new ImageView(activity);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(36), dp(36));
            iconLp.setMarginEnd(dp(12));
            row.addView(icon, iconLp);

            TextView name = new TextView(activity);
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(name, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView dnsBadge = createBadge("DNS");
            TextView dataBadge = createBadge("Data");
            LinearLayout.LayoutParams dnsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dnsLp.setMarginStart(dp(8));
            row.addView(dnsBadge, dnsLp);

            LinearLayout.LayoutParams dataLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dataLp.setMarginStart(dp(6));
            row.addView(dataBadge, dataLp);

            row.setTag(new ViewHolder(icon, name, dnsBadge, dataBadge));
            return row;
        }

        private TextView createBadge(String text) {
            TextView badge = new TextView(activity);
            badge.setText(text);
            badge.setTextSize(11);
            badge.setTypeface(null, Typeface.BOLD);
            badge.setPadding(dp(8), dp(3), dp(8), dp(3));
            return badge;
        }

        private void styleBadge(TextView badge) {
            int bg = (palette.primary & 0x00FFFFFF) | 0x22000000;
            badge.setBackground(ThemePalette.roundedRect(bg, dp(8)));
            badge.setTextColor(palette.primary);
        }
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
