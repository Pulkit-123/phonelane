package com.pulkit.phonelane;

import android.app.Activity;
import android.os.Handler;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.pulkit.phonelane.core.DnsPacket;
import com.pulkit.phonelane.core.DnsProviderStore;
import com.pulkit.phonelane.core.DohClient;
import com.pulkit.phonelane.core.DotClient;
import com.pulkit.phonelane.core.NetworkHealthChecker;
import com.pulkit.phonelane.core.PresetCodec;
import com.pulkit.phonelane.core.RoutePath;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Manages the Settings tab "DNS providers" card: list, Add, Test per row, Remove/Undo. */
final class DnsProvidersHelper {
    private static final long TEST_TIMEOUT_MS = 10_000L;
    private static final String TEST_OK_MSG = "Works on this network";
    private static final String TEST_FAIL_MSG = "Could not reach it on this network.";
    private static final String PRIVACY_LINE =
            "A provider looks up website names for the apps you choose. It learns those names.";

    private final Activity activity;
    private final Handler uiHandler;
    private final Runnable onProvidersChanged;
    private final SecureRandom random = new SecureRandom();
    private final Set<String> testingIds = new HashSet<>();
    private final Map<String, TestResult> testResults = new HashMap<>();

    private LinearLayout cardProvider;
    private TextView cardTitle;
    private LinearLayout listContainer;
    private LinearLayout undoBox;
    private TextView undoText;
    private Button undoBtn;
    private TextView nameLabel;
    private EditText nameInput;
    private TextView addrLabel;
    private EditText addrInput;
    private Button addBtn;
    private TextView errorText;
    private TextView privacyText;
    private Button healthCheckBtn;
    private TextView healthResultText;
    private Button exportPresetBtn;
    private Button importPresetBtn;
    private ThemePalette palette;
    private DnsProviderStore.RemovedProvider lastRemoved;
    private String addError = "";

    private static final class TestResult {
        final boolean ok;
        final String message;

        TestResult(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    DnsProvidersHelper(Activity activity, Handler uiHandler, Runnable onProvidersChanged) {
        this.activity = activity;
        this.uiHandler = uiHandler;
        this.onProvidersChanged = onProvidersChanged;
    }

    void bind(View settingsRoot) {
        cardProvider = settingsRoot.findViewById(R.id.card_provider);
        cardTitle = settingsRoot.findViewById(R.id.vpn_provider_label);
        LinearLayout body = settingsRoot.findViewById(R.id.dns_providers_body);
        body.removeAllViews();

        listContainer = new LinearLayout(activity);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        body.addView(listContainer, matchWrap(dp(8)));

        buildUndoBanner(body);
        buildAddForm(body);
        refresh();
    }

    private void buildUndoBanner(LinearLayout parent) {
        undoBox = new LinearLayout(activity);
        undoBox.setOrientation(LinearLayout.HORIZONTAL);
        undoBox.setGravity(Gravity.CENTER_VERTICAL);
        undoBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        undoBox.setVisibility(View.GONE);

        undoText = new TextView(activity);
        undoText.setTextSize(14);
        undoText.setTypeface(ThemePalette.fontWeight(false));
        undoBox.addView(undoText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        undoBtn = borderlessActionButton("Undo");
        undoBtn.setOnClickListener(v -> onUndoRemove());
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.setMarginStart(dp(8));
        undoBox.addView(undoBtn, btnLp);
        parent.addView(undoBox, matchWrap(dp(8)));
    }

    private void buildAddForm(LinearLayout parent) {
        nameLabel = fieldLabel("Provider name");
        parent.addView(nameLabel, matchWrap(dp(16)));

        nameInput = new EditText(activity);
        nameInput.setId(View.generateViewId());
        nameLabel.setLabelFor(nameInput.getId());
        nameInput.setHint("My DNS");
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        nameInput.setSingleLine(true);
        nameInput.setMinHeight(dp(48));
        nameInput.setPadding(dp(12), 0, dp(12), 0);
        nameInput.setTextSize(14);
        parent.addView(nameInput, matchWrap(dp(4)));

        addrLabel = fieldLabel("Provider address");
        parent.addView(addrLabel, matchWrap(dp(12)));

        addrInput = new EditText(activity);
        addrInput.setId(View.generateViewId());
        addrLabel.setLabelFor(addrInput.getId());
        addrInput.setHint("https://1.1.1.1/dns-query or dns.google");
        addrInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addrInput.setSingleLine(true);
        addrInput.setMinHeight(dp(48));
        addrInput.setPadding(dp(12), 0, dp(12), 0);
        addrInput.setTextSize(14);
        parent.addView(addrInput, matchWrap(dp(4)));

        addBtn = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        addBtn.setText("Add");
        addBtn.setAllCaps(false);
        addBtn.setTextSize(14);
        addBtn.setTypeface(ThemePalette.fontWeight(true));
        addBtn.setMinHeight(dp(48));
        addBtn.setPadding(dp(16), 0, dp(16), 0);
        addBtn.setStateListAnimator(null);
        addBtn.setOnClickListener(v -> onAddProvider());
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        addLp.topMargin = dp(8);
        parent.addView(addBtn, addLp);

        errorText = new TextView(activity);
        errorText.setTextSize(14);
        errorText.setTypeface(ThemePalette.fontWeight(false));
        errorText.setVisibility(View.GONE);
        parent.addView(errorText, matchWrap(dp(6)));

        privacyText = new TextView(activity);
        privacyText.setText(PRIVACY_LINE);
        privacyText.setTextSize(14);
        privacyText.setTypeface(ThemePalette.fontWeight(false));
        parent.addView(privacyText, matchWrap(dp(8)));

        LinearLayout toolsRow = new LinearLayout(activity);
        toolsRow.setOrientation(LinearLayout.HORIZONTAL);
        toolsRow.setGravity(Gravity.CENTER_VERTICAL);
        healthCheckBtn = borderlessActionButton("Check network");
        healthCheckBtn.setOnClickListener(v -> onRunHealthCheck());
        toolsRow.addView(healthCheckBtn);

        exportPresetBtn = borderlessActionButton("Export preset");
        exportPresetBtn.setOnClickListener(v -> onExportPreset());
        LinearLayout.LayoutParams expLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        expLp.setMarginStart(dp(8));
        toolsRow.addView(exportPresetBtn, expLp);

        importPresetBtn = borderlessActionButton("Import");
        importPresetBtn.setOnClickListener(v -> showImportDialog());
        LinearLayout.LayoutParams impLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        impLp.setMarginStart(dp(8));
        toolsRow.addView(importPresetBtn, impLp);
        parent.addView(toolsRow, matchWrap(dp(12)));

        healthResultText = new TextView(activity);
        healthResultText.setTextSize(14);
        healthResultText.setTypeface(ThemePalette.fontWeight(false));
        healthResultText.setVisibility(View.GONE);
        parent.addView(healthResultText, matchWrap(dp(6)));
    }

    private void onRunHealthCheck() {
        healthCheckBtn.setEnabled(false);
        healthCheckBtn.setText("Checking...");
        healthResultText.setText("Running network checks...");
        healthResultText.setVisibility(View.VISIBLE);
        new Thread(() -> {
            NetworkHealthChecker.Report report = NetworkHealthChecker.run(
                    new NetworkHealthChecker.ProbeOps() {
                        @Override
                        public boolean checkPlainDns(String host) {
                            try {
                                return InetAddress.getAllByName(host).length > 0;
                            } catch (IOException e) {
                                return false;
                            }
                        }

                        @Override
                        public boolean checkDot(String host) {
                            try {
                                DnsProviderStore tmp = new DnsProviderStore();
                                String id = tmp.ensureProviderFromLegacy(host);
                                if (id == null) {
                                    return false;
                                }
                                DnsProviderStore.Provider target = tmp.getProviderById(id);
                                return target != null && testWithTimeout(target);
                            } catch (RuntimeException e) {
                                return false;
                            }
                        }

                        @Override
                        public boolean checkDoh(String url) {
                            try {
                                DnsProviderStore tmp = new DnsProviderStore();
                                String id = tmp.ensureProviderFromLegacy(url);
                                DnsProviderStore.Provider target = id != null
                                        ? tmp.getProviderById(id)
                                        : DnsProviderStore.builtinProviders().get(0);
                                return testWithTimeout(target);
                            } catch (RuntimeException e) {
                                return false;
                            }
                        }

                        @Override
                        public boolean checkControlTls(String host) {
                            try (javax.net.ssl.SSLSocket sock = (javax.net.ssl.SSLSocket)
                                    javax.net.ssl.SSLSocketFactory.getDefault().createSocket(host, 443)) {
                                sock.setSoTimeout(5_000);
                                sock.startHandshake();
                                return true;
                            } catch (IOException e) {
                                return false;
                            }
                        }
                    });
            uiHandler.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                healthCheckBtn.setEnabled(true);
                healthCheckBtn.setText("Check network");
                healthResultText.setText(report.toSummaryText());
                healthResultText.setVisibility(View.VISIBLE);
            });
        }, "phonelane-health").start();
    }

    private void onExportPreset() {
        String json = VpnState.exportPresetJson(activity);
        android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(android.content.Intent.EXTRA_TEXT, json);
        activity.startActivity(android.content.Intent.createChooser(send, "Share DNS preset"));
    }

    private void showImportDialog() {
        EditText input = new EditText(activity);
        input.setHint("{\"version\":1,\"name\":\"...\",\"providers\":[...]}");
        input.setMinLines(4);
        input.setTextSize(14);
        new android.app.AlertDialog.Builder(activity)
                .setTitle("Import DNS preset")
                .setView(input)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Import", (d, w) -> {
                    String raw = input.getText() != null ? input.getText().toString() : "";
                    try {
                        PresetCodec.ParsedPreset preset = PresetCodec.parseAndValidate(raw);
                        int added = VpnState.importPreset(activity, preset);
                        addError = "";
                        healthResultText.setText("Imported " + added + " provider(s) from "
                                + preset.name + ".");
                        healthResultText.setVisibility(View.VISIBLE);
                        renderList();
                        onProvidersChanged.run();
                    } catch (IllegalArgumentException e) {
                        addError = e.getMessage() != null ? e.getMessage() : "Invalid preset.";
                        errorText.setText(addError);
                        errorText.setVisibility(View.VISIBLE);
                    }
                })
                .show();
    }

    void applyTheme(ThemePalette p) {
        this.palette = p;
        cardProvider.setBackground(ThemePalette.roundedRect(p.surface, dp(16)));
        cardTitle.setTextColor(p.text);
        nameLabel.setTextColor(p.muted);
        addrLabel.setTextColor(p.muted);
        styleInput(nameInput, p);
        styleInput(addrInput, p);
        addBtn.setBackground(ThemePalette.focusableRect(
                p.surface, p.border, p.accentText, dp(12), dp(1), dp(2)));
        addBtn.setTextColor(p.text);
        errorText.setTextColor(p.errorText);
        privacyText.setTextColor(p.muted);
        healthResultText.setTextColor(p.muted);
        healthCheckBtn.setTextColor(p.text);
        healthCheckBtn.setBackground(ThemePalette.focusableRect(
                p.surface, p.border, p.accentText, dp(8), dp(1), dp(2)));
        exportPresetBtn.setTextColor(p.text);
        exportPresetBtn.setBackground(ThemePalette.focusableRect(
                p.surface, p.border, p.accentText, dp(8), dp(1), dp(2)));
        importPresetBtn.setTextColor(p.text);
        importPresetBtn.setBackground(ThemePalette.focusableRect(
                p.surface, p.border, p.accentText, dp(8), dp(1), dp(2)));
        undoBox.setBackground(ThemePalette.roundedRect(p.surfaceSub, dp(12)));
        undoText.setTextColor(p.text);
        undoBtn.setTextColor(p.accentText);
        undoBtn.setBackground(ThemePalette.focusableRect(
                p.surfaceSub, 0, p.accentText, dp(8), 0, dp(2)));
        renderList();
    }

    void refresh() {
        renderList();
        renderUndo();
        if (addError.isEmpty()) {
            errorText.setVisibility(View.GONE);
        } else {
            errorText.setText(addError);
            errorText.setVisibility(View.VISIBLE);
        }
    }

    private void renderList() {
        if (listContainer == null || palette == null) {
            return;
        }
        listContainer.removeAllViews();
        List<DnsProviderStore.Provider> providers = VpnState.getProviders(activity);
        for (int i = 0; i < providers.size(); i++) {
            View row = buildProviderRow(providers.get(i));
            listContainer.addView(row, matchWrap(i == 0 ? 0 : dp(8)));
        }
    }

    private View buildProviderRow(DnsProviderStore.Provider provider) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(8));
        row.setBackground(ThemePalette.roundedRect(palette.surfaceSub, dp(12)));

        TextView name = new TextView(activity);
        name.setText(provider.name);
        name.setTextSize(16);
        name.setTypeface(ThemePalette.fontWeight(true));
        name.setTextColor(palette.text);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name);

        TextView addr = new TextView(activity);
        String kind = provider.isDoh() ? "HTTPS" : "TLS :853";
        addr.setText(provider.address + " (" + kind + ")");
        addr.setTextSize(14);
        addr.setTypeface(ThemePalette.fontWeight(false));
        addr.setTextColor(palette.muted);
        row.addView(addr, matchWrap(dp(2)));

        boolean isTesting = testingIds.contains(provider.id);
        row.addView(buildActionRow(provider, isTesting), matchWrap(dp(8)));

        TestResult result = testResults.get(provider.id);
        if (result != null && !isTesting) {
            TextView resView = new TextView(activity);
            resView.setText(result.message);
            resView.setTextSize(14);
            resView.setTypeface(ThemePalette.fontWeight(false));
            resView.setTextColor(result.ok ? palette.dotConnected : palette.errorText);
            row.addView(resView, matchWrap(dp(4)));
        }
        return row;
    }

    private LinearLayout buildActionRow(DnsProviderStore.Provider provider, boolean isTesting) {
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        Button testBtn = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        testBtn.setText(isTesting ? "Testing..." : "Test");
        testBtn.setEnabled(!isTesting);
        testBtn.setAlpha(isTesting ? 0.5f : 1f);
        testBtn.setAllCaps(false);
        testBtn.setTextSize(14);
        testBtn.setTypeface(ThemePalette.fontWeight(true));
        testBtn.setTextColor(palette.text);
        testBtn.setMinHeight(dp(48));
        testBtn.setPadding(dp(16), 0, dp(16), 0);
        testBtn.setStateListAnimator(null);
        testBtn.setBackground(ThemePalette.focusableRect(
                palette.surfaceSub, palette.border, palette.accentText, dp(8), dp(1), dp(2)));
        testBtn.setOnClickListener(v -> runProviderTest(provider));
        actions.addView(testBtn);

        if (!provider.builtin) {
            Button removeBtn = borderlessActionButton("Remove");
            removeBtn.setTextColor(palette.errorText);
            removeBtn.setBackground(ThemePalette.focusableRect(
                    palette.surfaceSub, palette.errorText, palette.errorText, dp(8), dp(1), dp(2)));
            LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rmLp.setMarginStart(dp(8));
            removeBtn.setOnClickListener(v -> onRemoveProvider(provider.id));
            actions.addView(removeBtn, rmLp);
        }
        return actions;
    }

    private void onAddProvider() {
        String name = textOf(nameInput);
        String addr = textOf(addrInput);
        try {
            VpnState.addDnsProvider(activity, name, addr);
            addError = "";
            nameInput.setText("");
            addrInput.setText("");
            errorText.setVisibility(View.GONE);
            renderList(); // no app uses it yet, so routing is left alone
        } catch (IllegalArgumentException e) {
            addError = e.getMessage() != null ? e.getMessage() : DnsProviderStore.ERR_INVALID_ADDRESS;
            errorText.setText(addError);
            errorText.setVisibility(View.VISIBLE);
        }
    }

    private void onRemoveProvider(String providerId) {
        try {
            lastRemoved = VpnState.removeDnsProvider(activity, providerId);
            testingIds.remove(providerId);
            testResults.remove(providerId);
            renderList();
            renderUndo();
            notifyIfAppsChanged(lastRemoved);
        } catch (IllegalArgumentException e) {
            addError = e.getMessage() != null ? e.getMessage() : DnsProviderStore.ERR_NOT_FOUND;
            errorText.setText(addError);
            errorText.setVisibility(View.VISIBLE);
        }
    }

    private void onUndoRemove() {
        if (lastRemoved == null) {
            return;
        }
        DnsProviderStore.RemovedProvider toRestore = lastRemoved;
        lastRemoved = null;
        try {
            VpnState.restoreDnsProvider(activity, toRestore);
        } catch (IllegalArgumentException ignored) {
            // Provider cannot be restored.
        }
        renderList();
        renderUndo();
        notifyIfAppsChanged(toRestore);
    }

    /** Rebuilding the tunnel drops live connections, so only do it when an app switch moved. */
    private void notifyIfAppsChanged(DnsProviderStore.RemovedProvider change) {
        if (!change.affectedApps.isEmpty()) {
            onProvidersChanged.run();
        }
    }

    private void renderUndo() {
        if (lastRemoved == null) {
            undoBox.setVisibility(View.GONE);
            return;
        }
        int count = lastRemoved.affectedApps.size();
        String msg;
        if (count == 0) {
            msg = "Removed " + lastRemoved.provider.name + ".";
        } else if (count == 1) {
            msg = "Removed " + lastRemoved.provider.name + ". Private DNS turned off for 1 app.";
        } else {
            msg = "Removed " + lastRemoved.provider.name
                    + ". Private DNS turned off for " + count + " apps.";
        }
        undoText.setText(msg);
        undoBox.setVisibility(View.VISIBLE);
    }

    private void runProviderTest(DnsProviderStore.Provider provider) {
        if (!testingIds.add(provider.id)) {
            return;
        }
        testResults.remove(provider.id);
        renderList();
        new Thread(() -> {
            boolean ok = testWithTimeout(provider);
            uiHandler.post(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                testingIds.remove(provider.id);
                if (VpnState.getProviderById(activity, provider.id) != null) {
                    testResults.put(provider.id, new TestResult(ok, ok ? TEST_OK_MSG : TEST_FAIL_MSG));
                }
                renderList();
            });
        }, "phonelane-dns-test").start();
    }

    private boolean testWithTimeout(DnsProviderStore.Provider provider) {
        AtomicBoolean ok = new AtomicBoolean(false);
        CountDownLatch done = new CountDownLatch(1);
        Thread worker = new Thread(() -> {
            try {
                ok.set(queryExampleCom(provider));
            } catch (IOException | RuntimeException e) {
                ok.set(false);
            } finally {
                done.countDown();
            }
        }, "phonelane-dns-probe");
        worker.setDaemon(true);
        worker.start();
        try {
            if (!done.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                worker.interrupt();
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return ok.get();
    }

    private boolean queryExampleCom(DnsProviderStore.Provider provider) throws IOException {
        int txid = random.nextInt(0x10000);
        byte[] query = DnsPacket.buildQuery("example.com", DnsPacket.TYPE_A, txid);
        DotClient.Transport direct = new DotClient.Transport() {
            @Override
            public InetAddress[] resolve(RoutePath path, String host) throws IOException {
                return InetAddress.getAllByName(host);
            }

            @Override
            public Socket createSocket(RoutePath path) {
                return new Socket();
            }

            @Override
            public int dotPort() {
                return provider.port;
            }
        };
        DotClient.Result res;
        if (provider.isDoh()) {
            try (DohClient doh = new DohClient(direct, System::currentTimeMillis, 5_000, 5_000)) {
                res = doh.query(RoutePath.NORMAL, "test", provider, query);
            }
        } else {
            try (DotClient dot = new DotClient(direct)) {
                res = dot.query(RoutePath.NORMAL, "test", provider.host, query);
            }
        }
        byte[] resp = res.response;
        return resp != null && resp.length >= 12
                && (resp[2] & 0x80) != 0
                && (resp[3] & 0x0F) == 0;
    }

    private TextView fieldLabel(String text) {
        TextView tv = new TextView(activity);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTypeface(ThemePalette.fontWeight(false));
        return tv;
    }

    private Button borderlessActionButton(String text) {
        Button btn = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextSize(14);
        btn.setTypeface(ThemePalette.fontWeight(true));
        btn.setMinHeight(dp(48));
        btn.setPadding(dp(12), 0, dp(12), 0);
        btn.setStateListAnimator(null);
        return btn;
    }

    private void styleInput(EditText input, ThemePalette p) {
        input.setTextColor(p.text);
        input.setHintTextColor(p.muted);
        input.setBackground(ThemePalette.focusableRect(
                p.surfaceSub, p.border, p.accentText, dp(8), dp(1), dp(2)));
    }

    private LinearLayout.LayoutParams matchWrap(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    private static String textOf(EditText input) {
        return input.getText() != null ? input.getText().toString().trim() : "";
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }
}
