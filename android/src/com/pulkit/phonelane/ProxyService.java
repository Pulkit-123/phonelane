package com.pulkit.phonelane;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import com.pulkit.phonelane.core.ProxyServer;
import com.pulkit.phonelane.core.RoutingRules;
import com.pulkit.phonelane.core.TargetPolicy;
import com.pulkit.phonelane.core.UiFormat;
import java.io.IOException;
import java.security.GeneralSecurityException;
import javax.net.ssl.SSLContext;

/** Foreground service hosting the TLS PhoneLane proxy, NSD, and idle timeout. */
public final class ProxyService extends Service {
    private static final String CHANNEL_ID = "phonelane_proxy";
    private static final int NOTIF_ID = 1001;
    private static final int IDLE_REQ_CODE = 2001;
    private static final int STOP_REQ_CODE = 2002;
    private static final String ACTION_IDLE_CHECK = "com.pulkit.phonelane.IDLE_CHECK";
    public static final String ACTION_STOP = "com.pulkit.phonelane.STOP";
    public static final String ACTION_REFRESH_NOTIFICATION = "com.pulkit.phonelane.REFRESH_NOTIFICATION";

    private final Object wakeLockGuard = new Object();
    private AndroidNetworkBackend backend;
    private ProxyServer proxyServer;
    private PowerManager.WakeLock wakeLock;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;
    private volatile boolean nsdRegistered;
    private volatile boolean destroyed;
    private volatile String lastNotifKey = "";
    private static final long WAKE_HOLD_MS = 45_000L;
    private static final long WAKE_RENEW_EVERY_MS = 15_000L;
    private volatile long lastWakeRenewMs;
    private static final long CELLULAR_LINGER_MS = 30_000L;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable releaseCellularTask = this::releaseCellularIfIdle;

    @Override
    public void onCreate() {
        super.onCreate();
        AppState.ensureLoaded(this);
        AppState.getConfig().recordAuthActivity();
        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification(computeNotifSpec()));
        initWakeLock();

        backend = new AndroidNetworkBackend(this);
        backend.start();
        try {
            SSLContext sslContext = TlsIdentity.createSslContext();
            proxyServer = new ProxyServer(
                    AppState.getConfig(),
                    backend,
                    TargetPolicy.DEFAULT,
                    RoutingRules::isAllowedPort,
                    sslContext.getServerSocketFactory(),
                    this::onActiveConnectionsChanged);
            proxyServer.start();
            AppState.setLastError("");
            AppState.setServiceRunning(true);
            registerNsdService();
            AppState.getConfig().setTrafficListener(this::onTraffic);
            AppState.getConfig().setConfigChangeListener(
                    () -> scheduleIdleCheck(AppState.getConfig().getIdleTimeoutMs()));
            scheduleIdleCheck(AppState.getConfig().getIdleTimeoutMs());
        } catch (IOException | GeneralSecurityException e) {
            String reason = e.getMessage() != null && !e.getMessage().isEmpty()
                    ? e.getMessage()
                    : e.getClass().getSimpleName();
            AppState.setLastError("Could not start TLS proxy on port " + AppState.PROXY_PORT + ": " + reason);
            AppState.setServiceRunning(false);
            stopSelf();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopEverything();
            return START_NOT_STICKY;
        }
        if (ACTION_IDLE_CHECK.equals(action)) {
            handleIdleCheck();
        } else if (ACTION_REFRESH_NOTIFICATION.equals(action)) {
            updateNotificationIfChanged();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        stopEverything();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        AppState.persistUsage(this);
        AppState.setServiceRunning(false);
        AppState.getConfig().setConfigChangeListener(null);
        AppState.getConfig().setTrafficListener(null);
        handler.removeCallbacks(releaseCellularTask);
        cancelIdleCheck();
        unregisterNsdService();
        if (proxyServer != null) {
            proxyServer.close();
            proxyServer = null;
        }
        if (backend != null) {
            backend.stop();
            backend = null;
        }
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopEverything() {
        cancelIdleCheck();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void handleIdleCheck() {
        if (proxyServer != null) {
            proxyServer.closeIdleTunnels();
        }
        int active = AppState.getConfig().getActiveConnections();
        long timeoutMs = AppState.getConfig().getIdleTimeoutMs();
        long idleMs = System.currentTimeMillis() - AppState.getConfig().getLastAuthActivityMs();
        if (active == 0 && idleMs >= timeoutMs) {
            stopEverything();
            return;
        }
        long delayMs = active > 0
                ? Math.min(timeoutMs, ProxyServer.SILENT_TUNNEL_MS)
                : Math.max(5_000L, timeoutMs - idleMs);
        scheduleIdleCheck(delayMs);
    }

    private PendingIntent idlePendingIntent() {
        Intent intent = new Intent(this, ProxyService.class).setAction(ACTION_IDLE_CHECK);
        return PendingIntent.getService(
                this,
                IDLE_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void scheduleIdleCheck(long delayMs) {
        if (destroyed) {
            return;
        }
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) {
            long triggerAt = SystemClock.elapsedRealtime() + delayMs;
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, idlePendingIntent());
        }
    }

    private void cancelIdleCheck() {
        AlarmManager am = getSystemService(AlarmManager.class);
        if (am != null) {
            am.cancel(idlePendingIntent());
        }
    }

    private void initWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneLane::ProxyWakeLock");
            wakeLock.setReferenceCounted(false);
        }
    }

    /** Called as data flows; keeps the CPU awake only while bytes are moving. */
    private void onTraffic() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeRenewMs < WAKE_RENEW_EVERY_MS) {
            return;
        }
        synchronized (wakeLockGuard) {
            if (wakeLock != null && wakeLock.isHeld()) {
                lastWakeRenewMs = now;
                wakeLock.acquire(WAKE_HOLD_MS);
            }
        }
    }

    private void onActiveConnectionsChanged(int activeCount) {
        int currentActive;
        synchronized (wakeLockGuard) {
            currentActive = AppState.getConfig().getActiveConnections();
            if (wakeLock != null && !destroyed) {
                if (currentActive > 0 && !wakeLock.isHeld()) {
                    wakeLock.acquire(WAKE_HOLD_MS);
                } else if (currentActive <= 0) {
                    // Stay awake just long enough to hand mobile data back.
                    wakeLock.acquire(CELLULAR_LINGER_MS + 5_000L);
                }
            }
        }
        handler.removeCallbacks(releaseCellularTask);
        if (currentActive <= 0 && !destroyed) {
            handler.postDelayed(releaseCellularTask, CELLULAR_LINGER_MS);
        }
        if (currentActive <= 0) {
            AppState.persistUsage(this);
        }
        updateNotificationIfChanged();
    }

    private void releaseCellularIfIdle() {
        AndroidNetworkBackend b = backend;
        if (b != null && AppState.getConfig().getActiveConnections() == 0) {
            b.releaseCellular();
        }
    }

    private void releaseWakeLock() {
        synchronized (wakeLockGuard) {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        }
    }

    private void registerNsdService() {
        NsdManager manager = (NsdManager) getSystemService(NSD_SERVICE);
        if (manager == null) {
            return;
        }
        NsdServiceInfo serviceInfo = new NsdServiceInfo();
        serviceInfo.setServiceName("PhoneLane");
        serviceInfo.setServiceType("_phonelane._tcp.");
        serviceInfo.setPort(AppState.PROXY_PORT);
        NsdManager.RegistrationListener listener = new NsdManager.RegistrationListener() {
            @Override
            public void onServiceRegistered(NsdServiceInfo info) {}

            @Override
            public void onRegistrationFailed(NsdServiceInfo info, int errorCode) {
                nsdRegistered = false;
            }

            @Override
            public void onServiceUnregistered(NsdServiceInfo info) {
                nsdRegistered = false;
            }

            @Override
            public void onUnregistrationFailed(NsdServiceInfo info, int errorCode) {}
        };
        nsdManager = manager;
        nsdListener = listener;
        nsdRegistered = true;
        try {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (IllegalArgumentException e) {
            nsdRegistered = false;
        }
    }

    private void unregisterNsdService() {
        if (nsdManager != null && nsdListener != null && nsdRegistered) {
            nsdRegistered = false;
            try {
                nsdManager.unregisterService(nsdListener);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered or registration never completed.
            }
        }
        nsdListener = null;
        nsdManager = null;
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "PhoneLane Proxy", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Keeps the PhoneLane proxy running");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setShowBadge(false);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(channel);
        }
    }

    private static final class NotifSpec {
        final String title;
        final String text;
        final int accent;
        final String key;

        NotifSpec(String title, String text, int accent) {
            this.title = title;
            this.text = text;
            this.accent = accent;
            this.key = title + "|" + text + "|" + accent;
        }
    }

    private NotifSpec computeNotifSpec() {
        boolean routingOn = AppState.getConfig().isRoutingOn();
        int connectedCount = AppState.getConfig().getConnectedCount(System.currentTimeMillis());
        String title = UiFormat.notificationTitle(routingOn, connectedCount);
        String text = UiFormat.notificationBody(routingOn, AppState.getConfig().getTotalBytesToday());
        int accent = routingOn ? (connectedCount > 0 ? 0xFF188038 : 0xFFB23C17) : 0xFF5F6368;
        return new NotifSpec(title, text, accent);
    }

    private Notification buildNotification(NotifSpec spec) {
        lastNotifKey = spec.key;

        PendingIntent openPending = PendingIntent.getActivity(
                this,
                0,
                new Intent(this, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopPending = PendingIntent.getService(
                this,
                STOP_REQ_CODE,
                new Intent(this, ProxyService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Action stopAction = new Notification.Action.Builder(
                (Icon) null, getString(R.string.stop_service), stopPending).build();

        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(spec.title)
                .setContentText(spec.text)
                .setSmallIcon(R.drawable.ic_stat_phonelane)
                .setColor(spec.accent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openPending)
                .addAction(stopAction)
                .build();
    }

    private void updateNotificationIfChanged() {
        if (!AppState.isServiceRunning()) {
            return;
        }
        NotifSpec spec = computeNotifSpec();
        if (spec.key.equals(lastNotifKey)) {
            return;
        }
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(spec));
        }
    }
}
