package com.pulkit.phonelane;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import com.pulkit.phonelane.core.VpnLifecyclePolicy;

/** Quick Settings tile to toggle phone routing or open PhoneLane when setup is missing. */
public final class PhoneTileService extends TileService {
    static void requestSync(Context context) {
        try {
            requestListeningState(
                    context.getApplicationContext(),
                    new ComponentName(context.getApplicationContext(), PhoneTileService.class));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        VpnState.ensureLoaded(this);
        updateTileState(VpnState.isRunning());
    }

    @Override
    public void onClick() {
        super.onClick();
        VpnState.ensureLoaded(this);
        boolean running = VpnState.isRunning();
        boolean hasApps = !VpnState.getAllowedApps(this).isEmpty();
        boolean hasConsent = VpnService.prepare(this) == null;
        boolean firstRunAccepted = VpnState.isFirstRunAccepted(this);

        VpnLifecyclePolicy.TileAction action = VpnLifecyclePolicy.decideOnTileClick(
                running, hasApps, hasConsent, firstRunAccepted);
        if (action == VpnLifecyclePolicy.TileAction.TURN_OFF) {
            startService(new Intent(this, PhoneVpnService.class).setAction(PhoneVpnService.ACTION_STOP));
        } else if (action == VpnLifecyclePolicy.TileAction.TURN_ON) {
            if (PrivateDnsWarning.isAndroidHostnameMode(this)) {
                openAppsTab(true);
                return;
            }
            try {
                startForegroundService(new Intent(this, PhoneVpnService.class));
            } catch (RuntimeException e) {
                VpnState.setLastError("Could not start phone routing.");
                VpnState.setRunning(false);
                updateTileState(false);
            }
        } else {
            openAppsTab(false);
        }
    }

    private void updateTileState(boolean active) {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(getString(R.string.tile_label));
        tile.setSubtitle(active ? "On" : "Off");
        tile.updateTile();
    }

    @SuppressWarnings("deprecation")
    private void openAppsTab(boolean showPrivateDnsWarning) {
        Intent intent = new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_APPS)
                .putExtra(MainActivity.EXTRA_SHOW_PRIVATE_DNS_WARNING, showPrivateDnsWarning)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(
                    this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapse(intent);
        }
    }
}
