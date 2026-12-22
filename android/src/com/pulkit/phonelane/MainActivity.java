package com.pulkit.phonelane;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.pulkit.phonelane.core.ThemeMode;

/** Single-screen 3-tab control activity and deep-link pairing handler for PhoneLane. */
public final class MainActivity extends Activity implements AppsTabHelper.Host, LaptopsTabHelper.Host {
    public static final String EXTRA_TAB = "tab";
    public static final String TAB_LAPTOP = "laptop";
    public static final String TAB_APPS = "apps";
    public static final String TAB_SETTINGS = "settings";
    private static final String STATE_TAB = "selected_tab";
    private static final int REQ_POST_NOTIFICATIONS = 42;
    private static final int REQ_VPN_CONSENT = 77;

    private LinearLayout rootContainer;
    private ScrollView tabLaptop;
    private LinearLayout laptopContentContainer;
    private LinearLayout tabApps;
    private ScrollView tabSettings;
    private LinearLayout settingsContentContainer;
    private LinearLayout bottomBar;
    private View bottomBarDivider;
    private ImageView navLaptopIcon;
    private TextView navLaptopLabel;
    private ImageView navAppsIcon;
    private TextView navAppsLabel;
    private ImageView navSettingsIcon;
    private TextView navSettingsLabel;

    private TextView appTitle;

    private TextView settingsTitle;
    private LinearLayout cardProvider;
    private LinearLayout cardAppearance;
    private LinearLayout cardAbout;
    private TextView providerLabel;
    private EditText providerInput;
    private Button saveProviderBtn;
    private TextView providerHintText;
    private TextView themeLabel;
    private LinearLayout themePickerRow;
    private Button[] themeButtons;
    private TextView versionText;
    private Button checkUpdateBtn;
    private TextView updateStatusText;
    private Button quitBtn;

    private AppsTabHelper appsTab;
    private LaptopsTabHelper laptopsTab;
    private VpnSettingsHelper vpnSettings;
    private ThemePalette palette;
    private String selectedTab = TAB_LAPTOP;
    private boolean pendingStartVpnAfterNotif;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Runnable refreshTask = new Runnable() {
        @Override
        public void run() {
            refreshUi();
            uiHandler.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppState.ensureLoaded(this);
        VpnState.ensureLoaded(this);
        if (savedInstanceState != null) {
            selectedTab = normalizeTab(savedInstanceState.getString(STATE_TAB, TAB_LAPTOP));
        }
        applyTabFromIntent(getIntent());
        ThemePalette.enableEdgeToEdge(this);
        setContentView(R.layout.activity_main);
        bindViews();
        appsTab = new AppsTabHelper(this, uiHandler, this);
        appsTab.bind(tabApps);
        laptopsTab = new LaptopsTabHelper(this, uiHandler, this);
        laptopsTab.bind();
        vpnSettings = new VpnSettingsHelper(this);
        vpnSettings.bind(tabSettings, this::showPrivacyInfoReadOnly);
        applyWindowInsets();
        setupListeners();
        applyTheme();
        selectTab(selectedTab);
        if (!VpnState.isFirstRunShown(this)) {
            showFirstRunExplanation(false);
        }
        laptopsTab.handlePairingIntent(getIntent());
        refreshUi();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString(STATE_TAB, selectedTab);
    }

    private void bindViews() {
        rootContainer = findViewById(R.id.root_container);
        tabLaptop = findViewById(R.id.tab_laptop);
        laptopContentContainer = findViewById(R.id.laptop_content_container);
        tabApps = findViewById(R.id.tab_apps);
        tabSettings = findViewById(R.id.tab_settings);
        settingsContentContainer = findViewById(R.id.settings_content_container);
        bottomBar = findViewById(R.id.bottom_bar);
        bottomBarDivider = findViewById(R.id.bottom_bar_divider);
        navLaptopIcon = findViewById(R.id.nav_laptop_icon);
        navLaptopLabel = findViewById(R.id.nav_laptop_label);
        navAppsIcon = findViewById(R.id.nav_apps_icon);
        navAppsLabel = findViewById(R.id.nav_apps_label);
        navSettingsIcon = findViewById(R.id.nav_settings_icon);
        navSettingsLabel = findViewById(R.id.nav_settings_label);

        appTitle = findViewById(R.id.app_title);

        settingsTitle = findViewById(R.id.settings_title);
        cardProvider = findViewById(R.id.card_provider);
        cardAppearance = findViewById(R.id.card_appearance);
        cardAbout = findViewById(R.id.card_about);
        providerLabel = findViewById(R.id.vpn_provider_label);
        providerInput = findViewById(R.id.vpn_provider_input);
        saveProviderBtn = findViewById(R.id.vpn_save_provider_btn);
        providerHintText = findViewById(R.id.vpn_provider_hint_text);
        themeLabel = findViewById(R.id.theme_label);
        themePickerRow = findViewById(R.id.theme_picker_row);
        themeButtons = new Button[] {
            findViewById(R.id.theme_system),
            findViewById(R.id.theme_light),
            findViewById(R.id.theme_sepia),
            findViewById(R.id.theme_dark)
        };
        versionText = findViewById(R.id.version_text);
        checkUpdateBtn = findViewById(R.id.check_update_btn);
        updateStatusText = findViewById(R.id.update_status_text);
        quitBtn = findViewById(R.id.quit_btn);
    }

    private void setupListeners() {
        findViewById(R.id.nav_laptop).setOnClickListener(v -> selectTab(TAB_LAPTOP));
        findViewById(R.id.nav_apps).setOnClickListener(v -> selectTab(TAB_APPS));
        findViewById(R.id.nav_settings).setOnClickListener(v -> selectTab(TAB_SETTINGS));

        providerInput.setText(VpnState.getProviderHost(this));
        updateProviderHint(VpnState.getProviderHost(this));
        saveProviderBtn.setOnClickListener(v -> onSaveProvider());

        versionText.setText("Version " + UpdateHelper.installedVersionName(this));
        checkUpdateBtn.setOnClickListener(v -> UpdateHelper.checkForUpdates(this, updateStatusText, checkUpdateBtn));
        quitBtn.setOnClickListener(v -> onQuitApp());

        ThemeMode[] modes = {ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.SEPIA, ThemeMode.DARK};
        for (int i = 0; i < themeButtons.length; i++) {
            ThemeMode mode = modes[i];
            themeButtons[i].setOnClickListener(v -> {
                AppState.saveThemeMode(this, mode);
                applyTheme();
                refreshUi();
            });
        }
    }

    @Override
    public void selectTab(String tab) {
        selectedTab = normalizeTab(tab);
        tabLaptop.setVisibility(TAB_LAPTOP.equals(selectedTab) ? View.VISIBLE : View.GONE);
        tabApps.setVisibility(TAB_APPS.equals(selectedTab) ? View.VISIBLE : View.GONE);
        tabSettings.setVisibility(TAB_SETTINGS.equals(selectedTab) ? View.VISIBLE : View.GONE);
        styleBottomBar();
        if (TAB_APPS.equals(selectedTab)) {
            appsTab.refreshStatus();
            appsTab.refreshListAndCounts();
        } else if (TAB_SETTINGS.equals(selectedTab)) {
            vpnSettings.refresh();
        }
    }

    private static String normalizeTab(String tab) {
        if (TAB_APPS.equals(tab) || TAB_SETTINGS.equals(tab)) {
            return tab;
        }
        return TAB_LAPTOP;
    }

    private void applyTabFromIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String tab = intent.getStringExtra(EXTRA_TAB);
        if (tab != null) {
            selectedTab = normalizeTab(tab);
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (!TAB_LAPTOP.equals(selectedTab)) {
            selectTab(TAB_LAPTOP);
            return;
        }
        super.onBackPressed();
    }

    private void onSaveProvider() {
        String host = providerInput.getText().toString().trim();
        VpnState.setProviderHost(this, host);
        providerInput.setText(host);
        updateProviderHint(host);
        appsTab.refreshListAndCounts();
    }

    private void updateProviderHint(String host) {
        providerHintText.setText(host.isEmpty()
                ? "Set a DNS-over-TLS hostname (e.g. dns.google) to enable Private DNS."
                : "Using DNS-over-TLS on " + host + ":853");
    }

    @Override
    public void onToggleVpn() {
        if (VpnState.isRunning()) {
            startService(new Intent(this, PhoneVpnService.class).setAction(PhoneVpnService.ACTION_STOP));
            uiHandler.postDelayed(() -> appsTab.refreshStatus(), 200);
            return;
        }
        if (!VpnState.isFirstRunAccepted(this)) {
            showFirstRunExplanation(true);
            return;
        }
        startVpnWithConsent();
    }

    private void startVpnWithConsent() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                && !VpnState.wasNotificationPromptedOnStart(this)) {
            VpnState.markNotificationPromptedOnStart(this);
            pendingStartVpnAfterNotif = true;
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
            return;
        }
        proceedStartVpnWithConsent();
    }

    private void proceedStartVpnWithConsent() {
        Intent consent = VpnService.prepare(this);
        if (consent != null) {
            startActivityForResult(consent, REQ_VPN_CONSENT);
        } else {
            startForegroundService(new Intent(this, PhoneVpnService.class));
            uiHandler.postDelayed(() -> appsTab.refreshStatus(), 200);
        }
    }

    private void showFirstRunExplanation(boolean startVpnAfterAccept) {
        ensureTheme();
        FirstRunDialog.show(this, palette, () -> {
            if (startVpnAfterAccept) {
                startVpnWithConsent();
            }
        });
    }

    private void showPrivacyInfoReadOnly() {
        ensureTheme();
        FirstRunDialog.showReadOnly(this, palette);
    }

    @Override
    public void onRebuildVpnIfRunning() {
        if (VpnState.isRunning()) {
            startService(new Intent(this, PhoneVpnService.class).setAction(PhoneVpnService.ACTION_REBUILD));
        }
    }

    @Override
    public void onOpenSettingsForDns() {
        selectTab(TAB_SETTINGS);
        providerInput.requestFocus();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN_CONSENT && resultCode == RESULT_OK) {
            startForegroundService(new Intent(this, PhoneVpnService.class));
            uiHandler.postDelayed(() -> appsTab.refreshStatus(), 200);
        }
    }

    private void applyWindowInsets() {
        final int base = dp(20);
        rootContainer.setOnApplyWindowInsetsListener((v, insets) -> {
            int[] sys = ThemePalette.systemInsets(insets);
            laptopContentContainer.setPadding(base + sys[0], base + sys[1], base + sys[2], base);
            tabApps.setPadding(base + sys[0], base + sys[1], base + sys[2], dp(8));
            settingsContentContainer.setPadding(base + sys[0], base + sys[1], base + sys[2], base);
            bottomBar.setPadding(sys[0], 0, sys[2], sys[3]);
            return insets;
        });
    }

    private void applyTheme() {
        ThemeMode selected = AppState.getThemeMode();
        palette = ThemePalette.resolve(this, selected);
        ThemePalette.applySystemBarAppearance(this, palette.isDark);

        rootContainer.setBackgroundColor(palette.bg);
        float cardRadius = dp(24);
        cardProvider.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardAppearance.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardAbout.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));

        appTitle.setTextColor(palette.text);
        laptopsTab.applyTheme(palette);

        ((TextView) findViewById(R.id.apps_title)).setTextColor(palette.text);
        settingsTitle.setTextColor(palette.text);
        providerLabel.setTextColor(palette.text);
        providerInput.setTextColor(palette.text);
        providerInput.setHintTextColor(palette.muted);
        providerInput.setBackground(ThemePalette.roundedRect(palette.surfaceSub, dp(10)));
        saveProviderBtn.setTextColor(palette.primary);
        providerHintText.setTextColor(palette.muted);
        themeLabel.setTextColor(palette.text);
        versionText.setTextColor(palette.muted);
        checkUpdateBtn.setTextColor(palette.primary);
        updateStatusText.setTextColor(palette.muted);
        quitBtn.setTextColor(palette.muted);

        themePickerRow.setBackground(ThemePalette.roundedRect(palette.surfaceSub, dp(14)));
        ThemeMode[] modes = {ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.SEPIA, ThemeMode.DARK};
        for (int i = 0; i < themeButtons.length; i++) {
            boolean active = modes[i] == selected;
            Button b = themeButtons[i];
            b.setBackground(active ? ThemePalette.roundedRect(palette.surface, dp(10)) : null);
            b.setTextColor(active ? palette.text : palette.muted);
            b.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        }
        bottomBar.setBackgroundColor(palette.surface);
        bottomBarDivider.setBackgroundColor(palette.surfaceSub);
        styleBottomBar();
        appsTab.applyTheme(palette);
        vpnSettings.applyTheme(palette);
    }

    private void styleBottomBar() {
        if (palette == null) {
            return;
        }
        styleNavTab(navLaptopIcon, navLaptopLabel, TAB_LAPTOP.equals(selectedTab));
        styleNavTab(navAppsIcon, navAppsLabel, TAB_APPS.equals(selectedTab));
        styleNavTab(navSettingsIcon, navSettingsLabel, TAB_SETTINGS.equals(selectedTab));
    }

    private void styleNavTab(ImageView icon, TextView label, boolean active) {
        int color = active ? palette.primary : palette.muted;
        icon.setColorFilter(color);
        label.setTextColor(color);
        label.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyTabFromIntent(intent);
        selectTab(selectedTab);
        laptopsTab.handlePairingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyTheme();
        uiHandler.post(refreshTask);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(refreshTask);
        VpnState.flushUsageIfDirty(this);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyTheme();
        refreshUi();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST_NOTIFICATIONS && pendingStartVpnAfterNotif) {
            pendingStartVpnAfterNotif = false;
            proceedStartVpnWithConsent();
        }
    }

    @Override
    public void onToggleService() {
        Intent serviceIntent = new Intent(this, ProxyService.class);
        if (AppState.isServiceRunning()) {
            stopService(serviceIntent);
        } else {
            startForegroundService(serviceIntent);
        }
        uiHandler.postDelayed(this::refreshUi, 200);
    }

    private void onQuitApp() {
        stopService(new Intent(this, ProxyService.class));
        startService(new Intent(this, PhoneVpnService.class).setAction(PhoneVpnService.ACTION_STOP));
        finishAndRemoveTask();
    }

    @Override
    public void ensureTheme() {
        if (palette == null) {
            applyTheme();
        }
    }

    @Override
    public void refreshUi() {
        ensureTheme();
        laptopsTab.refresh();
        if (TAB_APPS.equals(selectedTab)) {
            appsTab.refreshStatus();
        } else if (TAB_SETTINGS.equals(selectedTab)) {
            vpnSettings.refresh();
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
