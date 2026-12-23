package com.pulkit.phonelane;

import android.app.Activity;
import android.os.Build;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * Takes system Back on Android 13+ only while another tab is showing, so that on the first tab
 * Back still leaves the app. Older versions use {@code Activity.onBackPressed}.
 */
final class BackToFirstTab {
    private final Activity activity;
    private final Runnable goBack;
    private Object callback; // OnBackInvokedCallback; that type does not exist before API 33

    BackToFirstTab(Activity activity, Runnable goBack) {
        this.activity = activity;
        this.goBack = goBack;
    }

    void setActive(boolean active) {
        if (Build.VERSION.SDK_INT < 33 || active == (callback != null)) {
            return;
        }
        if (active) {
            OnBackInvokedCallback added = goBack::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, added);
            callback = added;
        } else {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (OnBackInvokedCallback) callback);
            callback = null;
        }
    }
}
