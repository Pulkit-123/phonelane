package com.pulkit.phonelane;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.pulkit.phonelane.core.BugReport;
import java.io.IOException;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/** "Report a bug": shows exactly what would leave the phone, then copies it or (once set up) sends it. */
final class BugReportDialog {
    private BugReportDialog() {}

    static void show(Activity activity, ThemePalette palette) {
        boolean canSend = !BugReport.ENDPOINT.isEmpty();
        float density = activity.getResources().getDisplayMetrics().density;
        LinearLayout box = LaptopRowHelper.buildDialogBox(activity, palette, "Report a bug",
                "Only the text below leaves your phone. Addresses, links, emails and keys are removed, and no "
                        + "site names, app list or laptop names are included. Check your note for people's names.");

        EditText note = new EditText(activity);
        note.setHint("What went wrong?");
        note.setContentDescription("What went wrong?");
        note.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        note.setMinLines(3);
        note.setFilters(new InputFilter[] {new InputFilter.LengthFilter(BugReport.MAX_NOTE)});
        note.setTextSize(14);
        note.setTextColor(palette.text);
        note.setHintTextColor(palette.muted);
        note.setBackground(ThemePalette.focusableRect(palette.surface, palette.border, palette.accentText,
                8 * density, Math.round(density), Math.round(2 * density)));
        int pad = Math.round(12 * density);
        note.setPadding(pad, pad, pad, pad);
        add(box, note, density);

        String id = newId();
        TextView preview = new TextView(activity);
        preview.setTextSize(14);
        preview.setTextColor(palette.muted);
        preview.setTextIsSelectable(true);
        preview.setText(report(activity, id, ""));
        add(box, preview, density);
        note.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                preview.setText(report(activity, id, s.toString()));
            }
        });

        TextView status = new TextView(activity);
        status.setTextSize(14);
        status.setTextColor(palette.text);
        add(box, status, density);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(box);
        AlertDialog dialog = new AlertDialog.Builder(activity).setView(scroll).create();

        if (canSend) {
            TextView relayNote = new TextView(activity);
            relayNote.setText("Send report goes through a Cloudflare relay into the developer's private "
                    + "GitHub repository. The relay sees your IP address.");
            relayNote.setTextSize(14);
            relayNote.setTextColor(palette.muted);
            add(box, relayNote, density);
            Button send = LaptopRowHelper.buildFilledDialogButton(
                    activity, palette, "Send report", palette.primary, palette.onPrimary);
            send.setOnClickListener(v -> send(preview.getText().toString(), send, status));
            add(box, send, density);
        }
        TextView publicNote = new TextView(activity);
        publicNote.setText((canSend ? "Or use GitHub. " : "PhoneLane can't send reports yet. Use GitHub. ")
                + "Issues there are public and need a GitHub account. The text above reaches GitHub "
                + "as soon as the page opens. A very long report is cut short there; Copy report has all of it.");
        publicNote.setTextSize(14);
        publicNote.setTextColor(palette.muted);
        add(box, publicNote, density);
        Button issues = canSend ? outlined(activity, palette, "Open GitHub issue")
                : LaptopRowHelper.buildFilledDialogButton(
                        activity, palette, "Open GitHub issue", palette.primary, palette.onPrimary);
        issues.setOnClickListener(v -> {
            try {
                activity.startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse(BugReport.issueUrl(preview.getText().toString()))));
            } catch (ActivityNotFoundException e) {
                status.setText("No browser app found. Copy the report instead.");
            }
        });
        add(box, issues, density);
        Button copy = outlined(activity, palette, "Copy report");
        copy.setOnClickListener(v -> {
            ClipboardManager clip = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            clip.setPrimaryClip(ClipData.newPlainText("PhoneLane bug report", preview.getText()));
            status.setText("Copied.");
        });
        add(box, copy, density);
        Button close = LaptopRowHelper.buildCancelDialogButton(activity, palette);
        close.setText("Close");
        close.setOnClickListener(v -> dialog.dismiss());
        add(box, close, density);
        LaptopRowHelper.showTransparentDialog(dialog);
    }

    private static Button outlined(Activity activity, ThemePalette palette, String label) {
        float density = activity.getResources().getDisplayMetrics().density;
        Button button = LaptopRowHelper.buildFilledDialogButton(
                activity, palette, label, palette.surface, palette.accentText);
        button.setBackground(ThemePalette.focusableRect(palette.surface, palette.border, palette.accentText,
                12 * density, Math.round(density), Math.round(3 * density)));
        return button;
    }

    private static void add(LinearLayout box, android.view.View view, float density) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Math.round(8 * density);
        box.addView(view, lp);
    }

    private static String report(Activity activity, String id, String note) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("laptop_sharing", AppState.isServiceRunning());
        state.put("app_routing", VpnState.isRunning());
        state.put("paired_laptops", AppState.getConfig().getLaptops().size());
        state.put("apps_on", VpnState.getAllowedApps(activity).size());
        state.put("private_dns_set", !VpnState.getProviderHost(activity).isEmpty());
        state.put("sharing_error", AppState.getLastError());
        state.put("routing_error", VpnState.getLastError());
        return BugReport.toJson(id, UpdateHelper.installedVersionName(activity),
                "Android " + Build.VERSION.RELEASE + ", " + Build.MANUFACTURER + " " + Build.MODEL, note, state);
    }

    private static String newId() {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss-", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        StringBuilder id = new StringBuilder(format.format(new Date()));
        SecureRandom random = new SecureRandom();
        for (int i = 0; i < 4; i++) {
            id.append("abcdefghijklmnopqrstuvwxyz0123456789".charAt(random.nextInt(36)));
        }
        return id.toString();
    }

    /** Says "Sent" only when the relay accepted it. */
    private static void send(String report, Button button, TextView status) {
        button.setEnabled(false);
        button.setAlpha(0.5f); // the filled style has no disabled look of its own
        status.setText("Sending...");
        Handler ui = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            String result = "Sent.";
            boolean sent = true;
            try {
                BugReport.send(BugReport.ENDPOINT, report);
            } catch (IOException e) {
                sent = false;
                result = "Not sent: " + e.getMessage() + ". You can copy it instead.";
            }
            String message = result;
            boolean done = sent;
            ui.post(() -> {
                status.setText(message);
                button.setEnabled(!done);
                button.setAlpha(done ? 0.5f : 1f);
            });
        }, "phonelane-report").start();
    }
}
