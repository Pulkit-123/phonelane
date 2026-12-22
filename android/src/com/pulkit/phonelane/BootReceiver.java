package com.pulkit.phonelane;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import com.pulkit.phonelane.core.VpnLifecyclePolicy;

/** Restarts phone routing after device reboot if it was active and VPN consent is held. */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        VpnState.ensureLoaded(context);
        boolean wasOn = VpnState.wasRoutingEnabled(context);
        boolean hasApps = !VpnState.getAllowedApps(context).isEmpty();
        boolean hasConsent = VpnService.prepare(context) == null;
        boolean firstRunAccepted = VpnState.isFirstRunAccepted(context);

        VpnLifecyclePolicy.BootAction action =
                VpnLifecyclePolicy.decideOnBoot(wasOn, hasApps, hasConsent, firstRunAccepted);
        if (action == VpnLifecyclePolicy.BootAction.START_VPN) {
            context.startForegroundService(new Intent(context, PhoneVpnService.class));
        } else if (action == VpnLifecyclePolicy.BootAction.NOTIFY_NEEDS_CONSENT) {
            VpnNotifications.notifyBootNeedsConsent(context);
        }
    }
}
