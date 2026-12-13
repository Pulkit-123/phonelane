package com.pulkit.phonelane;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.LaptopStore;
import com.pulkit.phonelane.core.PairedLaptop;
import com.pulkit.phonelane.core.ProxyConfig;
import com.pulkit.phonelane.core.ThemeMode;
import com.pulkit.phonelane.core.UiFormat;
import java.util.List;
import java.util.regex.Pattern;

/** Main control screen and deep-link pairing handler for PhoneLane. */
public final class MainActivity extends Activity {
    private static final int REQ_POST_NOTIFICATIONS = 42;
    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)(\\.(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)){3}$");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{8,128}$");

    private ScrollView rootScroll;
    private LinearLayout contentContainer;
    private TextView appTitle;
    private LinearLayout cardStatus;
    private LinearLayout cardUsage;
    private LinearLayout cardLaptops;
    private LinearLayout cardSettings;
    private View statusDot;
    private TextView stateText;
    private TextView stateDetailText;
    private Button toggleBtn;
    private TextView dataUsedLabel;
    private TextView bytesText;
    private TextView laptopsHeader;
    private TextView friendLimitLabel;
    private EditText friendLimitInput;
    private Button saveLimitBtn;
    private LinearLayout laptopsListContainer;
    private TextView pairStatusText;
    private Switch routingSwitch;
    private TextView themeLabel;
    private LinearLayout themePickerRow;
    private Button[] themeButtons;
    private TextView versionText;
    private Button checkUpdateBtn;
    private TextView updateStatusText;
    private Button quitBtn;
    private ThemePalette palette;
    private String lastLaptopsRenderKey = "";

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
        enableEdgeToEdge();
        setContentView(R.layout.activity_main);
        bindViews();
        applyWindowInsets();
        setupListeners();
        applyTheme();
        requestNotificationsIfNeeded();
        handlePairingIntent(getIntent());
        refreshUi();
    }

    private void bindViews() {
        rootScroll = findViewById(R.id.root_scroll);
        contentContainer = findViewById(R.id.content_container);
        appTitle = findViewById(R.id.app_title);
        cardStatus = findViewById(R.id.card_status);
        cardUsage = findViewById(R.id.card_usage);
        cardLaptops = findViewById(R.id.card_laptops);
        cardSettings = findViewById(R.id.card_settings);
        statusDot = findViewById(R.id.status_dot);
        stateText = findViewById(R.id.state_text);
        stateDetailText = findViewById(R.id.state_detail_text);
        toggleBtn = findViewById(R.id.toggle_service_btn);
        dataUsedLabel = findViewById(R.id.data_used_label);
        bytesText = findViewById(R.id.bytes_text);
        laptopsHeader = findViewById(R.id.laptops_header);
        friendLimitLabel = findViewById(R.id.friend_limit_label);
        friendLimitInput = findViewById(R.id.friend_limit_input);
        saveLimitBtn = findViewById(R.id.save_limit_btn);
        laptopsListContainer = findViewById(R.id.laptops_list_container);
        pairStatusText = findViewById(R.id.pair_status_text);
        routingSwitch = findViewById(R.id.routing_switch);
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
        routingSwitch.setChecked(AppState.getConfig().isRoutingOn());
        routingSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            AppState.saveRoutingOn(this, isChecked);
            notifyServiceIfRunning();
            refreshUi();
        });
        friendLimitInput.setText(String.valueOf(AppState.getConfig().getFriendLimitMb()));
        saveLimitBtn.setOnClickListener(v -> onSaveFriendLimit());
        toggleBtn.setOnClickListener(v -> onToggleService());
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

    private void onSaveFriendLimit() {
        String raw = friendLimitInput.getText().toString().trim();
        long limitMb = LaptopStore.DEFAULT_FRIEND_LIMIT_MB;
        if (!raw.isEmpty()) {
            try {
                limitMb = Math.max(0L, Long.parseLong(raw));
            } catch (NumberFormatException e) {
                pairStatusText.setText("Enter a valid number of MB.");
                return;
            }
        }
        AppState.saveFriendLimitMb(this, limitMb);
        friendLimitInput.setText(String.valueOf(limitMb));
        pairStatusText.setText(limitMb == 0
                ? "Friend daily limit disabled."
                : "Friend daily limit set to " + limitMb + " MB.");
        lastLaptopsRenderKey = "";
        refreshUi();
    }

    @SuppressWarnings("deprecation")
    private void enableEdgeToEdge() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        if (Build.VERSION.SDK_INT < 35) {
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
        }
    }

    @SuppressWarnings("deprecation")
    private void applyWindowInsets() {
        final int base = dp(20);
        rootScroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = sys.left;
                top = sys.top;
                right = sys.right;
                bottom = sys.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            contentContainer.setPadding(base + left, base + top, base + right, base + bottom);
            return insets;
        });
    }

    @SuppressWarnings("deprecation")
    private void applySystemBarAppearance(boolean dark) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
            }
            return;
        }
        View decor = getWindow().getDecorView();
        int flags = decor.getSystemUiVisibility();
        int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        decor.setSystemUiVisibility(dark ? (flags & ~lightFlags) : (flags | lightFlags));
    }

    private void applyTheme() {
        ThemeMode selected = AppState.getThemeMode();
        palette = ThemePalette.resolve(this, selected);
        applySystemBarAppearance(palette.isDark);

        rootScroll.setBackgroundColor(palette.bg);
        appTitle.setTextColor(palette.text);
        float cardRadius = dp(24);
        cardStatus.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardUsage.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardLaptops.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardSettings.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));

        stateText.setTextColor(palette.text);
        stateDetailText.setTextColor(palette.muted);
        dataUsedLabel.setTextColor(palette.muted);
        bytesText.setTextColor(palette.text);
        laptopsHeader.setTextColor(palette.text);
        friendLimitLabel.setTextColor(palette.muted);
        friendLimitInput.setTextColor(palette.text);
        friendLimitInput.setBackground(ThemePalette.roundedRect(palette.surfaceSub, dp(10)));
        saveLimitBtn.setTextColor(palette.primary);
        pairStatusText.setTextColor(palette.muted);
        routingSwitch.setTextColor(palette.text);
        LaptopRowHelper.tintSwitch(routingSwitch, palette);
        themeLabel.setTextColor(palette.muted);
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
        lastLaptopsRenderKey = "";
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePairingIntent(intent);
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
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyTheme();
        refreshUi();
    }

    private void requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
        }
    }

    private void notifyServiceIfRunning() {
        if (AppState.isServiceRunning()) {
            startService(new Intent(this, ProxyService.class).setAction(ProxyService.ACTION_REFRESH_NOTIFICATION));
        }
    }

    private void onToggleService() {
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
        finishAndRemoveTask();
    }

    private void refreshUi() {
        if (palette == null) {
            applyTheme();
        }
        ProxyConfig config = AppState.getConfig();
        boolean running = AppState.isServiceRunning();
        boolean routingOn = config.isRoutingOn();
        String lastError = AppState.getLastError();
        long nowMs = System.currentTimeMillis();
        int connectedCount = config.getConnectedCount(nowMs);

        int dotColor;
        if (!running) {
            stateText.setText("Stopped");
            dotColor = palette.dotStopped;
            stateDetailText.setText(lastError.isEmpty() ? "Tap Start to accept laptop connections." : lastError);
        } else if (connectedCount > 0) {
            stateText.setText("Connected");
            dotColor = palette.dotConnected;
            String countText = connectedCount == 1 ? "1 laptop connected" : connectedCount + " laptops connected";
            stateDetailText.setText(countText + (routingOn ? " \u00b7 Routing over mobile data." : " \u00b7 Normal network mode."));
        } else {
            stateText.setText("Waiting");
            dotColor = palette.dotWaiting;
            stateDetailText.setText("Waiting for a paired laptop to connect.");
        }
        statusDot.setBackground(ThemePalette.oval(dotColor));

        toggleBtn.setText(running ? R.string.stop_service : R.string.start_service);
        toggleBtn.setBackground(ThemePalette.roundedRect(running ? palette.stopBg : palette.primary, dp(28)));
        toggleBtn.setTextColor(running ? palette.onStop : palette.onPrimary);

        bytesText.setText(UiFormat.formatBytes(config.getTotalBytesToday()));

        List<PairedLaptop> laptops = config.getLaptops();
        laptopsHeader.setText("Paired laptops (" + laptops.size() + "/" + LaptopStore.MAX_LAPTOPS + ")");
        String renderKey = LaptopRowHelper.buildRenderKey(config, laptops, nowMs);
        if (!renderKey.equals(lastLaptopsRenderKey)) {
            lastLaptopsRenderKey = renderKey;
            LaptopRowHelper.renderLaptops(
                    this, laptopsListContainer, config, palette, nowMs,
                    new LaptopRowHelper.Listener() {
                        @Override
                        public void onToggleOwner(String laptopId, boolean isOwner) {
                            AppState.setLaptopOwner(MainActivity.this, laptopId, isOwner);
                            lastLaptopsRenderKey = "";
                            refreshUi();
                        }

                        @Override
                        public void onRemoveLaptop(String laptopId) {
                            AppState.removeLaptop(MainActivity.this, laptopId);
                            pairStatusText.setText("Laptop removed and disconnected.");
                            lastLaptopsRenderKey = "";
                            notifyServiceIfRunning();
                            refreshUi();
                        }
                    });
        }
    }

    private void handlePairingIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) {
            return;
        }
        Uri data = intent.getData();
        if (data == null || !"phonelane".equals(data.getScheme()) || !"pair".equals(data.getHost())) {
            return;
        }
        String mac = data.getQueryParameter("mac");
        String portStr = data.getQueryParameter("port");
        String token = data.getQueryParameter("k");
        String name = data.getQueryParameter("name");
        Integer port = parseValidPort(portStr);
        if (mac == null || !IPV4_PATTERN.matcher(mac).matches()
                || port == null
                || token == null || !TOKEN_PATTERN.matcher(token).matches()) {
            pairStatusText.setText("Invalid pairing link values.");
            return;
        }
        if (palette == null) {
            applyTheme();
        }
        if (LaptopStore.wouldExceedLimit(AppState.getConfig().getLaptops(), mac, token)) {
            pairStatusText.setText("Maximum 3 laptops paired. Remove one first.");
            LaptopRowHelper.showLimitFullDialog(this, palette);
            return;
        }
        showThemedPairingDialog(mac, port, token, name == null ? "" : name.trim());
    }

    private void showThemedPairingDialog(String mac, int port, String token, String name) {
        boolean known = LaptopStore.findMatching(AppState.getConfig().getLaptops(), mac, token) != null;
        String label = name.isEmpty() ? mac + ":" + port : name + " (" + mac + ":" + port + ")";
        String titleText = known ? "Update paired laptop?" : "Add laptop?";
        String bodyText = known
                ? "Update pairing for " + label + "?"
                : "Allow " + label + " to use PhoneLane?";
        LaptopRowHelper.showPairingDialog(
                this,
                palette,
                titleText,
                bodyText,
                () -> pairStatusText.setText("Pairing cancelled."),
                () -> completePairing(mac, port, token, name));
    }

    private static Integer parseValidPort(String portStr) {
        if (portStr == null) {
            return null;
        }
        try {
            int p = Integer.parseInt(portStr);
            return (p >= 1 && p <= 65535) ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void completePairing(String mac, int port, String token, String name) {
        LaptopStore.AddResult res = AppState.addOrUpdatePairing(this, mac, port, token, name);
        if (res.status == LaptopStore.AddStatus.LIMIT_FULL) {
            pairStatusText.setText("Maximum 3 laptops paired. Remove one first.");
            LaptopRowHelper.showLimitFullDialog(this, palette);
            return;
        }
        startForegroundService(new Intent(this, ProxyService.class));
        String label = name.isEmpty() ? mac + ":" + port : name + " (" + mac + ":" + port + ")";
        pairStatusText.setText("Pairing with " + label + "...");
        lastLaptopsRenderKey = "";
        refreshUi();

        new Thread(() -> {
            String result = LaptopRowHelper.postPairedCallback(mac, port, token, label);
            uiHandler.post(() -> {
                pairStatusText.setText(result);
                notifyServiceIfRunning();
                lastLaptopsRenderKey = "";
                refreshUi();
            });
        }, "phonelane-pair").start();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
