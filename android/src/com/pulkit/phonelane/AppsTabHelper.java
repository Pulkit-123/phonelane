package com.pulkit.phonelane;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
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
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.DnsHostname;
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
    private TextView searchLabel;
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
        searchLabel = root.findViewById(R.id.vpn_app_search_label);
        searchInput = root.findViewById(R.id.vpn_app_search);
        listView = root.findViewById(R.id.apps_list_view);
        emptyText = root.findViewById(R.id.apps_empty_text);

        scrollHeaderWithList((ViewGroup) root);
        listView.setAdapter(adapter);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(dp(8));
        listView.setOnItemClickListener((parent, view, pos, id) -> {
            int index = pos - listView.getHeaderViewsCount();
            if (index >= 0 && index < visibleApps.size()) {
                showAppSheet(visibleApps.get(index));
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

    /**
     * Moves everything above the list into its header, so it scrolls away with the apps.
     * With large text on a small screen a fixed header leaves the list no height at all.
     */
    private void scrollHeaderWithList(ViewGroup root) {
        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.VERTICAL);
        while (root.getChildAt(0) != listView) {
            View child = root.getChildAt(0);
            root.removeViewAt(0);
            header.addView(child, child.getLayoutParams());
        }
        root.removeView(emptyText);
        header.addView(emptyText, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        emptyText.setPadding(0, dp(24), 0, dp(24));
        ((ViewGroup.MarginLayoutParams) listView.getLayoutParams()).topMargin = 0;
        listView.setItemsCanFocus(true);
        listView.addHeaderView(header, null, false);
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
        cardStatus.setBackground(ThemePalette.roundedRect(p.surface, dp(16)));
        stateText.setTextColor(p.text);
        detailText.setTextColor(p.muted);
        summaryText.setTextColor(p.muted);
        searchLabel.setTextColor(p.muted);
        searchInput.setTextColor(p.text);
        searchInput.setBackground(ThemePalette.focusableRect(
                p.surface, p.border, p.accentText, dp(8), dp(1), dp(2)));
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
        palette.styleChoice(btn, active, dp(16), activity.getResources().getDisplayMetrics().density);
    }

    void refreshStatus() {
        if (palette == null) {
            return;
        }
        boolean running = VpnState.isRunning();
        String err = VpnState.getLastError();
        boolean hasError = !running && !err.isEmpty();
        int dotColor = running ? palette.dotConnected : (hasError ? palette.dotError : palette.dotStopped);
        statusDot.setBackground(ThemePalette.oval(dotColor));
        stateText.setText(running ? "Running" : "Stopped");
        if (hasError) {
            detailText.setText(err);
            detailText.setTextColor(palette.errorText);
        } else {
            long mobileBytes = VpnState.getTotalDnsCellularBytes(activity)
                    + VpnState.getStats().getTotalCellularBytes();
            long wifiBytes = VpnState.getStats().getTotalWifiBytes();
            detailText.setText(buildStatusDetail(mobileBytes, wifiBytes));
            detailText.setTextColor(palette.muted);
        }
        toggleBtn.setText(running ? R.string.stop_service : R.string.start_service);
        int fill = running ? palette.stopBg : palette.primary;
        toggleBtn.setBackground(ThemePalette.focusableRect(fill, 0, palette.text, dp(12), 0, dp(3)));
        toggleBtn.setTextColor(running ? palette.onStop : palette.onPrimary);
    }

    private String buildStatusDetail(long mobileBytes, long wifiBytes) {
        StringBuilder sb = new StringBuilder();
        if (VpnState.isRunning()) {
            String path = VpnState.getLastDnsPath();
            sb.append("Site lookups: ").append("Idle".equals(path) ? "none yet" : path).append('\n');
        }
        sb.append("Mobile: ").append(UiFormat.formatBytes(mobileBytes))
                .append(", Wi-Fi: ").append(UiFormat.formatBytes(wifiBytes));
        int blocks = VpnState.getStats().getBlockCount();
        if (blocks > 0) {
            sb.append("\nBlocks: ").append(blocks)
                    .append(" (last ").append(VpnState.getStats().getLastBlockedHost()).append(")");
        }
        if (VpnState.isMonthlyLimitReached(activity)) {
            sb.append("\nMobile limit reached");
        }
        return sb.toString();
    }

    void refreshListAndCounts() {
        int onCount = AppListHelper.countAppsOn(activity, allApps);
        if (!appsLoaded) {
            summaryText.setText("Loading apps...");
            filterOnBtn.setText("On (0)");
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText("Loading apps...");
            return;
        }
        if (onCount == 0) {
            summaryText.setText("Nothing turned on yet");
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
            emptyText.setVisibility(View.VISIBLE);
            emptyText.setText(filterOnlyOn && query.trim().isEmpty()
                    ? "Nothing turned on yet."
                    : "No matching apps.");
        } else {
            emptyText.setVisibility(View.GONE);
        }
    }

    private void showAppSheet(AppListHelper.AppEntry app) {
        if (palette == null) {
            return;
        }
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll = new ScrollView(activity); // large text can make the sheet taller than the screen
        scroll.addView(buildSheetContent(dialog, app));
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT);
            w.setGravity(Gravity.BOTTOM);
        }
        dialog.setOnDismissListener(d -> {
            refreshStatus();
            refreshListAndCounts();
        });
        dialog.show();
    }

    private LinearLayout buildSheetContent(Dialog dialog, AppListHelper.AppEntry app) {
        LinearLayout sheet = new LinearLayout(activity);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setPadding(dp(24), dp(24), dp(24), dp(24));
        sheet.setBackground(ThemePalette.roundedRect(palette.surface, dp(24)));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(activity);
        icon.setImageDrawable(app.icon);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        iconLp.setMarginEnd(dp(12));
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
        sheet.addView(header);
        addSheetUsageLine(sheet, app.packageName);

        String hostName = VpnState.getProviderHost(activity);
        boolean providerSet = !hostName.isEmpty() && DnsHostname.isValid(hostName);
        addSheetSwitch(sheet, "Private DNS",
                "Send this app's DNS lookups over encrypted Private DNS.",
                VpnState.isPrivateDnsApp(activity, app.packageName),
                providerSet,
                checked -> {
                    VpnState.setPrivateDnsApp(activity, app.packageName, checked);
                    refreshStatus();
                    host.onRebuildVpnIfRunning();
                });

        if (!providerSet) {
            Button goSettings = new Button(activity, null, android.R.attr.borderlessButtonStyle);
            goSettings.setText("Set Private DNS provider in Settings");
            goSettings.setAllCaps(false);
            goSettings.setTextSize(14);
            goSettings.setTypeface(ThemePalette.fontWeight(true));
            goSettings.setTextColor(palette.accentText);
            goSettings.setBackground(ThemePalette.focusableRect(
                    palette.surface, 0, palette.accentText, dp(8), 0, dp(2)));
            goSettings.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            goSettings.setPadding(0, dp(4), dp(12), dp(4));
            goSettings.setMinHeight(dp(48));
            goSettings.setStateListAnimator(null);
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
                    refreshStatus();
                    host.onRebuildVpnIfRunning();
                });
        Button done = LaptopRowHelper.buildCancelDialogButton(activity, palette);
        done.setText("Done");
        done.setTextColor(palette.accentText);
        done.setBackground(ThemePalette.focusableRect(
                palette.surface, palette.border, palette.accentText, dp(8), dp(1), dp(2)));
        done.setOnClickListener(v -> dialog.dismiss());
        sheet.addView(done, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        return sheet;
    }

    private void addSheetUsageLine(LinearLayout sheet, String packageName) {
        long mobile = VpnState.getAppMonthlyMobileBytes(activity, packageName);
        long wifi = VpnState.getAppMonthlyWifiBytes(activity, packageName);
        TextView usage = new TextView(activity);
        usage.setText("This month: Mobile " + UiFormat.formatBytes(mobile)
                + ", Wi-Fi " + UiFormat.formatBytes(wifi));
        usage.setTextSize(14);
        usage.setTypeface(ThemePalette.fontWeight(false));
        usage.setTextColor(palette.muted);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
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
        sw.setTextSize(16);
        sw.setTypeface(ThemePalette.fontWeight(false));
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
        desc.setTextSize(14);
        desc.setTypeface(ThemePalette.fontWeight(false));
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
            View row = convertView != null ? convertView : createRowView();
            ViewHolder vh = (ViewHolder) row.getTag();
            AppListHelper.AppEntry app = visibleApps.get(position);
            vh.icon.setImageDrawable(app.icon);
            vh.name.setText(app.label);
            if (palette != null) {
                row.setBackground(ThemePalette.focusableRect(
                        palette.surface, 0, palette.accentText, dp(12), 0, dp(2)));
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
            row.setMinimumHeight(dp(48));
            row.setPadding(dp(12), dp(8), dp(12), dp(8));

            ImageView icon = new ImageView(activity);
            LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            iconLp.setMarginEnd(dp(12));
            row.addView(icon, iconLp);

            TextView name = new TextView(activity);
            name.setTextSize(16);
            name.setTypeface(ThemePalette.fontWeight(false));
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(name, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView dnsBadge = createBadge("DNS");
            TextView dataBadge = createBadge("Fallback");
            LinearLayout.LayoutParams dnsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dnsLp.setMarginStart(dp(8));
            row.addView(dnsBadge, dnsLp);

            LinearLayout.LayoutParams dataLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dataLp.setMarginStart(dp(4));
            row.addView(dataBadge, dataLp);

            // Says "this row opens something"; without it the list reads as plain text.
            TextView chevron = new TextView(activity);
            chevron.setText("\u203a");
            chevron.setTextSize(20);
            chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            if (palette != null) {
                chevron.setTextColor(palette.muted);
            }
            LinearLayout.LayoutParams chevronLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chevronLp.setMarginStart(dp(12));
            row.addView(chevron, chevronLp);

            row.setTag(new ViewHolder(icon, name, dnsBadge, dataBadge));
            return row;
        }

        private TextView createBadge(String text) {
            TextView badge = new TextView(activity);
            badge.setText(text);
            badge.setTextSize(14);
            badge.setTypeface(ThemePalette.fontWeight(true));
            badge.setPadding(dp(8), dp(4), dp(8), dp(4));
            return badge;
        }

        private void styleBadge(TextView badge) {
            badge.setBackground(ThemePalette.strokedRect(
                    palette.surface, palette.accentText, dp(8), dp(1)));
            badge.setTextColor(palette.accentText);
        }
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
