package com.pulkit.phonelane;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import com.pulkit.phonelane.core.LaptopStore;
import com.pulkit.phonelane.core.PairedLaptop;
import com.pulkit.phonelane.core.ProxyConfig;
import com.pulkit.phonelane.core.UiFormat;
import java.util.List;
import java.util.regex.Pattern;

/** Binds and renders the Laptops tab and handles pairing deep links for MainActivity. */
final class LaptopsTabHelper {
    interface Host {
        void onToggleService();

        void selectTab(String tab);

        void refreshUi();

        void ensureTheme();
    }

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)(\\.(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)){3}$");
    private static final Pattern TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{8,128}$");

    private final Activity activity;
    private final Handler uiHandler;
    private final Host host;
    private LinearLayout cardStatus;
    private LinearLayout cardUsage;
    private LinearLayout cardLaptops;
    private View statusDot;
    private TextView stateText;
    private TextView stateDetailText;
    private Button toggleBtn;
    private TextView dataUsedLabel;
    private TextView bytesText;
    private Switch routingSwitch;
    private TextView routingSwitchSubtitle;
    private LinearLayout friendLimitRow;
    private TextView friendLimitLabel;
    private EditText friendLimitInput;
    private Button saveLimitBtn;
    private TextView friendLimitHintText;
    private TextView laptopsHeader;
    private LinearLayout laptopsListContainer;
    private TextView pairStatusText;
    private View laptopHelp;
    private Button sendLinkBtn;
    private ThemePalette palette;
    private String lastRenderKey = "";
    private boolean limitErrorShown;

    LaptopsTabHelper(Activity activity, Handler uiHandler, Host host) {
        this.activity = activity;
        this.uiHandler = uiHandler;
        this.host = host;
    }

    void bind() {
        cardStatus = activity.findViewById(R.id.card_status);
        cardUsage = activity.findViewById(R.id.card_usage);
        cardLaptops = activity.findViewById(R.id.card_laptops);
        statusDot = activity.findViewById(R.id.status_dot);
        stateText = activity.findViewById(R.id.state_text);
        stateDetailText = activity.findViewById(R.id.state_detail_text);
        toggleBtn = activity.findViewById(R.id.toggle_service_btn);
        dataUsedLabel = activity.findViewById(R.id.data_used_label);
        bytesText = activity.findViewById(R.id.bytes_text);
        routingSwitch = activity.findViewById(R.id.routing_switch);
        routingSwitchSubtitle = activity.findViewById(R.id.routing_switch_subtitle);
        friendLimitRow = activity.findViewById(R.id.friend_limit_row);
        friendLimitLabel = activity.findViewById(R.id.friend_limit_label);
        friendLimitInput = activity.findViewById(R.id.friend_limit_input);
        saveLimitBtn = activity.findViewById(R.id.save_limit_btn);
        friendLimitHintText = activity.findViewById(R.id.friend_limit_hint_text);
        laptopsHeader = activity.findViewById(R.id.laptops_header);
        laptopsListContainer = activity.findViewById(R.id.laptops_list_container);
        pairStatusText = activity.findViewById(R.id.pair_status_text);
        laptopHelp = activity.findViewById(R.id.laptop_help);
        sendLinkBtn = activity.findViewById(R.id.send_link_btn);
        sendLinkBtn.setOnClickListener(v -> sendLaptopLink());

        routingSwitch.setChecked(AppState.getConfig().isRoutingOn());
        routingSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
            AppState.saveRoutingOn(activity, isChecked);
            notifyServiceIfRunning();
            host.refreshUi();
        });
        long limitMb = AppState.getConfig().getFriendLimitMb();
        friendLimitInput.setText(limitMb > 0L ? String.valueOf(limitMb) : "");
        saveLimitBtn.setOnClickListener(v -> saveFriendLimit());
        toggleBtn.setOnClickListener(v -> host.onToggleService());
    }

    void applyTheme(ThemePalette p) {
        palette = p;
        float cardRadius = dp(16);
        cardStatus.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardUsage.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));
        cardLaptops.setBackground(ThemePalette.roundedRect(palette.surface, cardRadius));

        stateText.setTextColor(palette.text);
        dataUsedLabel.setTextColor(palette.muted);
        bytesText.setTextColor(palette.text);
        routingSwitch.setTextColor(palette.text);
        routingSwitchSubtitle.setTextColor(palette.muted);
        LaptopRowHelper.tintSwitch(routingSwitch, palette);
        friendLimitLabel.setTextColor(palette.muted);
        friendLimitInput.setTextColor(palette.text);
        friendLimitInput.setHintTextColor(palette.muted);
        friendLimitInput.setBackground(ThemePalette.focusableRect(
                palette.surfaceSub, palette.border, palette.accentText, dp(8), dp(1), dp(2)));
        saveLimitBtn.setBackground(ThemePalette.focusableRect(
                palette.surface, palette.border, palette.accentText, dp(12), dp(1), dp(2)));
        saveLimitBtn.setTextColor(palette.accentText);
        friendLimitHintText.setTextColor(limitErrorShown ? palette.errorText : palette.muted);
        laptopsHeader.setTextColor(palette.text);
        pairStatusText.setTextColor(palette.muted);
        ((TextView) activity.findViewById(R.id.laptop_help_text)).setTextColor(palette.muted);
        ((TextView) activity.findViewById(R.id.laptop_download_url)).setTextColor(palette.text);
        sendLinkBtn.setBackground(ThemePalette.focusableRect(
                palette.surface, palette.border, palette.accentText, dp(12), dp(1), dp(2)));
        sendLinkBtn.setTextColor(palette.accentText);
        lastRenderKey = "";
    }

    private void sendLaptopLink() {
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, activity.getString(R.string.laptop_download_url));
        activity.startActivity(Intent.createChooser(send, activity.getString(R.string.send_link)));
    }

    void refresh() {
        ProxyConfig config = AppState.getConfig();
        long nowMs = System.currentTimeMillis();
        renderStatus(config, AppState.isServiceRunning(), config.getConnectedCount(nowMs));
        if (!limitErrorShown) {
            updateFriendLimitHint(config.getFriendLimitMb());
        }

        List<PairedLaptop> laptops = config.getLaptops();
        friendLimitRow.setVisibility(laptops.isEmpty() ? View.GONE : View.VISIBLE);
        laptopHelp.setVisibility(laptops.isEmpty() ? View.VISIBLE : View.GONE);
        laptopsHeader.setText("Paired laptops (" + laptops.size() + " of " + LaptopStore.MAX_LAPTOPS + " max)");
        String renderKey = LaptopRowHelper.buildRenderKey(config, laptops, nowMs);
        if (!renderKey.equals(lastRenderKey)) {
            lastRenderKey = renderKey;
            LaptopRowHelper.renderLaptops(
                    activity, laptopsListContainer, config, palette, nowMs,
                    new LaptopRowHelper.Listener() {
                        @Override
                        public void onToggleOwner(String laptopId, boolean isOwner) {
                            AppState.setLaptopOwner(activity, laptopId, isOwner);
                            lastRenderKey = "";
                            host.refreshUi();
                        }

                        @Override
                        public void onRemoveLaptop(String laptopId) {
                            LaptopRowHelper.showRemoveConfirmDialog(activity, palette, () -> {
                                AppState.removeLaptop(activity, laptopId);
                                pairStatusText.setText("Laptop removed and disconnected.");
                                lastRenderKey = "";
                                notifyServiceIfRunning();
                                host.refreshUi();
                            });
                        }
                    });
        }
    }

    private void renderStatus(ProxyConfig config, boolean running, int connectedCount) {
        boolean routingOn = config.isRoutingOn();
        String lastError = AppState.getLastError();
        int dotColor;
        int detailColor = palette.muted;
        if (!running) {
            stateText.setText("Stopped");
            if (lastError.isEmpty()) {
                dotColor = palette.dotStopped;
                stateDetailText.setText("Tap Start to accept laptop connections.");
            } else {
                dotColor = palette.dotError;
                detailColor = palette.errorText;
                stateDetailText.setText(lastError);
            }
        } else if (connectedCount > 0) {
            stateText.setText("Connected");
            dotColor = palette.dotConnected;
            String countText = connectedCount == 1 ? "1 laptop connected" : connectedCount + " laptops connected";
            stateDetailText.setText(countText + (routingOn ? ", routing over mobile data." : ", normal network mode."));
        } else {
            stateText.setText("Waiting");
            dotColor = palette.dotWaiting;
            stateDetailText.setText("Waiting for a paired laptop to connect.");
        }
        statusDot.setBackground(ThemePalette.oval(dotColor));
        stateDetailText.setTextColor(detailColor);
        toggleBtn.setText(running ? R.string.stop_service : R.string.start_service);
        int fill = running ? palette.stopBg : palette.primary;
        toggleBtn.setBackground(ThemePalette.focusableRect(fill, 0, palette.text, dp(12), 0, dp(3)));
        toggleBtn.setTextColor(running ? palette.onStop : palette.onPrimary);
        bytesText.setText(UiFormat.formatBytes(config.getTotalBytesToday()));
    }

    private void updateFriendLimitHint(long limitMb) {
        friendLimitHintText.setTextColor(palette.muted);
        friendLimitHintText.setText(limitMb <= 0L
                ? activity.getString(R.string.no_limit)
                : "Each one pauses at " + limitMb + " MB a day. Empty means no limit.");
    }

    private void notifyServiceIfRunning() {
        if (AppState.isServiceRunning()) {
            activity.startService(new Intent(activity, ProxyService.class)
                    .setAction(ProxyService.ACTION_REFRESH_NOTIFICATION));
        }
    }

    private void saveFriendLimit() {
        String raw = friendLimitInput.getText() != null ? friendLimitInput.getText().toString().trim() : "";
        long limitMb = 0L;
        if (!raw.isEmpty()) {
            try {
                limitMb = Math.max(0L, Long.parseLong(raw));
            } catch (NumberFormatException e) {
                limitErrorShown = true;
                friendLimitHintText.setTextColor(palette.errorText);
                friendLimitHintText.setText("Enter a whole number of MB, or leave empty for no limit.");
                return;
            }
        }
        limitErrorShown = false;
        AppState.saveFriendLimitMb(activity, limitMb);
        friendLimitInput.setText(limitMb > 0L ? String.valueOf(limitMb) : "");
        updateFriendLimitHint(limitMb);
        lastRenderKey = "";
        host.refreshUi();
    }

    void handlePairingIntent(Intent intent) {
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
            host.ensureTheme();
        }
        if (LaptopStore.wouldExceedLimit(AppState.getConfig().getLaptops(), mac, token)) {
            pairStatusText.setText("Maximum 3 laptops paired. Remove one first.");
            LaptopRowHelper.showLimitFullDialog(activity, palette);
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
                activity,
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
        LaptopStore.AddResult res = AppState.addOrUpdatePairing(activity, mac, port, token, name);
        if (res.status == LaptopStore.AddStatus.LIMIT_FULL) {
            pairStatusText.setText("Maximum 3 laptops paired. Remove one first.");
            LaptopRowHelper.showLimitFullDialog(activity, palette);
            return;
        }
        activity.startForegroundService(new Intent(activity, ProxyService.class));
        String label = name.isEmpty() ? mac + ":" + port : name + " (" + mac + ":" + port + ")";
        pairStatusText.setText("Pairing with " + label + "...");
        lastRenderKey = "";
        host.selectTab(MainActivity.TAB_LAPTOP);
        host.refreshUi();

        new Thread(() -> {
            String result = LaptopRowHelper.postPairedCallback(mac, port, token, label);
            uiHandler.post(() -> {
                boolean failed = result.startsWith("Pairing failed");
                if (failed && res.status == LaptopStore.AddStatus.ADDED) {
                    AppState.removeLaptop(activity, res.laptop.getId());
                }
                pairStatusText.setText(failed
                        ? result + ". Check both are on the same Wi-Fi, then scan the QR code again."
                        : result);
                notifyServiceIfRunning();
                lastRenderKey = "";
                host.refreshUi();
            });
        }, "phonelane-pair").start();
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
