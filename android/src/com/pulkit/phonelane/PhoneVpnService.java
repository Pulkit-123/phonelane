package com.pulkit.phonelane;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.ConnectivityManager;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import com.pulkit.phonelane.core.DnsCache;
import com.pulkit.phonelane.core.DnsForwarder;
import com.pulkit.phonelane.core.DohClient;
import com.pulkit.phonelane.core.DotClient;
import com.pulkit.phonelane.core.FailureMemory;
import com.pulkit.phonelane.core.TcpForwarder;
import com.pulkit.phonelane.core.TunRouter;
import com.pulkit.phonelane.core.UdpNatForwarder;
import com.pulkit.phonelane.core.UiFormat;
import com.pulkit.phonelane.core.VpnLifecyclePolicy;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Local per-app VpnService for Private DNS (Phase A) and mobile-data fallback (Phase B). */
public final class PhoneVpnService extends VpnService {
    private static final String CHANNEL_ID = "phonelane_vpn";
    private static final int NOTIF_ID = 1002;
    private static final int STOP_REQ_CODE = 2003;
    private static final int OPEN_REQ_CODE = 2004;
    private static final long CELLULAR_LINGER_MS = 30_000L;
    private static final int TUN_MTU = 1500;
    public static final String ACTION_STOP = "com.pulkit.phonelane.VPN_STOP";
    public static final String ACTION_REBUILD = "com.pulkit.phonelane.VPN_REBUILD";

    private final Object tunWriteLock = new Object();
    private ConnectivityManager cm;
    private AndroidNetworkBackend backend;
    private VpnNetOps netOps;
    private DotClient dotClient;
    private DohClient dohClient;
    private FailureMemory failureMemory;
    private DnsCache dnsCache;
    private DnsForwarder dnsForwarder;
    private TcpForwarder tcpForwarder;
    private UdpNatForwarder udpForwarder;
    private TunRouter tunRouter;
    private ExecutorService workerPool;
    private ScheduledExecutorService maintenancePool;
    private ParcelFileDescriptor tunFd;
    private FileOutputStream tunOut;
    private Thread tunReaderThread;
    private volatile boolean running;
    private volatile boolean userInitiatedStop;
    private volatile long lastCellularUseMs;
    private volatile String lastNotifBody = "";

    @Override
    public void onCreate() {
        super.onCreate();
        VpnState.ensureLoaded(this);
        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Starting..."));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            userInitiatedStop = true;
            VpnState.setRoutingEnabled(this, false);
            stopVpn();
            return START_NOT_STICKY;
        }
        if (ACTION_REBUILD.equals(action) && running) {
            stopPipeline();
            startPipeline();
            return START_NOT_STICKY;
        }
        if (!running) {
            startPipeline();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onRevoke() {
        if (VpnLifecyclePolicy.decideOnRevoke(userInitiatedStop)
                == VpnLifecyclePolicy.RevokeAction.NOTIFY_REVOKED) {
            VpnState.setRoutingEnabled(this, false);
            VpnNotifications.notifyVpnRevoked(this);
        }
        stopVpn();
    }

    @Override
    public void onDestroy() {
        stopPipeline();
        VpnState.commitSessionDnsBytes(this);
        VpnState.flushUsage(this);
        VpnState.setRunning(false);
        PhoneTileService.requestSync(this);
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private void stopVpn() {
        stopPipeline();
        VpnState.commitSessionDnsBytes(this);
        VpnState.flushUsage(this);
        VpnState.setRunning(false);
        PhoneTileService.requestSync(this);
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void startPipeline() {
        Set<String> allowed = VpnState.getAllowedApps(this);
        // A tunnel with no application listed would capture every app on the phone.
        allowed.removeIf(pkg -> !isInstalled(pkg));
        if (allowed.isEmpty()) {
            VpnState.setLastError(VpnState.ERR_NO_APPS_SELECTED);
            stopVpn();
            return;
        }
        boolean routeAll = VpnState.hasAnyFallbackApp(this);
        ParcelFileDescriptor fd = establishTun(allowed, routeAll);
        if (fd == null) {
            VpnState.setLastError("Could not establish VPN tunnel.");
            stopVpn();
            return;
        }
        initComponents(fd, routeAll);
        userInitiatedStop = false;
        VpnState.setLastError("");
        VpnState.setRoutingEnabled(this, true);
        VpnState.setRunning(true);
        running = true;
        PhoneTileService.requestSync(this);
        final ParcelFileDescriptor localFd = tunFd;
        final TunRouter localRouter = tunRouter;
        tunReaderThread = new Thread(() -> readTunLoop(localFd, localRouter), "phonelane-tun");
        tunReaderThread.start();
        updateNotification();
    }

    private boolean isInstalled(String pkg) {
        try {
            getPackageManager().getApplicationInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException gone) {
            return false;
        }
    }

    private ParcelFileDescriptor establishTun(Set<String> allowed, boolean routeAll) {
        VpnService.Builder builder = new VpnService.Builder();
        builder.setSession("PhoneLane");
        builder.setMtu(TUN_MTU);
        builder.addAddress("10.77.0.1", 32);
        builder.addDnsServer("10.77.0.2");
        if (routeAll) {
            builder.addRoute("0.0.0.0", 0);
        } else {
            builder.addRoute("10.77.0.2", 32);
        }
        for (String pkg : allowed) {
            try {
                builder.addAllowedApplication(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        try {
            return builder.establish();
        } catch (SecurityException | IllegalStateException e) {
            return null;
        }
    }

    private void initComponents(ParcelFileDescriptor fd, boolean routeAll) {
        tunFd = fd;
        tunOut = new FileOutputStream(fd.getFileDescriptor());
        backend = new AndroidNetworkBackend(this);
        backend.start();
        netOps = new VpnNetOps(this, cm, backend,
                () -> lastCellularUseMs = SystemClock.elapsedRealtime(),
                this::enforceMonthlyLimitSoon);
        failureMemory = new FailureMemory();
        dnsCache = new DnsCache();
        workerPool = Executors.newCachedThreadPool();
        maintenancePool = Executors.newSingleThreadScheduledExecutor();
        dotClient = new DotClient(netOps.dotTransport());
        dohClient = new DohClient(netOps.dotTransport());
        dnsForwarder = new DnsForwarder(
                dotClient, dohClient, failureMemory, dnsCache, netOps.dnsNetOps());
        TcpForwarder.PacketSink sink = this::writeTunPacket;
        if (routeAll) {
            tcpForwarder = new TcpForwarder(
                    sink, netOps.tcpNetOps(), failureMemory, dnsCache, workerPool);
            udpForwarder = new UdpNatForwarder(sink, netOps.udpNetOps(), workerPool);
        }
        tunRouter = new TunRouter(
                dnsForwarder, netOps.dnsPolicyLookup(), tcpForwarder, udpForwarder,
                sink, workerPool, routeAll);
        maintenancePool.scheduleWithFixedDelay(this::runMaintenance, 1, 1, TimeUnit.SECONDS);
    }

    private void readTunLoop(ParcelFileDescriptor fd, TunRouter router) {
        if (fd == null || router == null) {
            return;
        }
        byte[] buf = new byte[TUN_MTU + 64];
        try (FileInputStream in = new FileInputStream(fd.getFileDescriptor())) {
            while (running) {
                int n = in.read(buf);
                if (n < 0) {
                    break;
                }
                if (n > 0) {
                    router.routePacket(buf, n);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private void writeTunPacket(byte[] packet) {
        if (!running) {
            return;
        }
        synchronized (tunWriteLock) {
            FileOutputStream out = tunOut;
            if (!running || out == null) {
                return;
            }
            try {
                out.write(packet);
            } catch (IOException ignored) {
            }
        }
    }

    private void runMaintenance() {
        if (!running) {
            return;
        }
        if (dotClient != null) {
            dotClient.closeIdleConnections();
        }
        if (dohClient != null) {
            dohClient.closeIdleConnections();
        }
        if (tcpForwarder != null) {
            tcpForwarder.retransmitAndCleanup();
        }
        if (udpForwarder != null) {
            udpForwarder.closeIdle();
        }
        if (backend != null && SystemClock.elapsedRealtime() - lastCellularUseMs >= CELLULAR_LINGER_MS) {
            backend.releaseCellular();
        }
        if (dnsForwarder != null) {
            VpnState.setLastDnsPath(dnsForwarder.getLastPath());
            VpnState.setSessionDnsCellularBytes(dnsForwarder.getCellularBytes());
        }
        VpnState.flushUsageIfDirty(this);
        if (VpnState.isMonthlyLimitReachedFast()) {
            enforceMonthlyLimit();
        }
        updateNotification();
    }

    /** Byte counting runs under a connection's lock, so closing connections must move off it. */
    private void enforceMonthlyLimitSoon() {
        ScheduledExecutorService pool = maintenancePool;
        if (pool == null) {
            return;
        }
        try {
            pool.execute(this::enforceMonthlyLimit);
        } catch (RejectedExecutionException stopping) {
            // The pipeline is closing every connection anyway.
        }
    }

    private void enforceMonthlyLimit() {
        if (tcpForwarder != null) {
            tcpForwarder.closeCellularSessions();
        }
        if (dotClient != null) {
            dotClient.closeCellularConnections();
        }
        if (dohClient != null) {
            dohClient.closeCellularConnections();
        }
        if (backend != null) {
            backend.releaseCellular();
        }
        if (VpnState.consumeLimitNotification(this)) {
            VpnNotifications.notifyLimitReached(this, VpnState.getMonthlyLimitMb(this));
        }
    }

    private void stopPipeline() {
        running = false;
        lastNotifBody = "";
        if (maintenancePool != null) {
            maintenancePool.shutdownNow();
            maintenancePool = null;
        }
        closeConnectionsOffMainThread();
        if (tunFd != null) {
            try {
                tunFd.close();
            } catch (IOException ignored) {
            }
            tunFd = null;
        }
        tunOut = null;
        if (tunReaderThread != null) {
            tunReaderThread.interrupt();
            tunReaderThread = null;
        }
        if (workerPool != null) {
            workerPool.shutdownNow();
            workerPool = null;
        }
        if (backend != null) {
            backend.stop();
            backend = null;
        }
    }

    /** Stop runs on Android's main thread, where closing a secure connection crashes the app. */
    private void closeConnectionsOffMainThread() {
        TcpForwarder tcp = tcpForwarder;
        UdpNatForwarder udp = udpForwarder;
        DotClient dot = dotClient;
        DohClient doh = dohClient;
        tcpForwarder = null;
        udpForwarder = null;
        dotClient = null;
        dohClient = null;
        new Thread(() -> {
            if (tcp != null) {
                tcp.close();
            }
            if (udp != null) {
                udp.close();
            }
            if (dot != null) {
                dot.close();
            }
            if (doh != null) {
                doh.close();
            }
        }, "phonelane-close").start();
    }

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "Phone routing VPN", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.createNotificationChannel(ch);
        }
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null || !running) {
            return;
        }
        String body = "Site lookups: " + VpnState.getLastDnsPath()
                + ", Mobile: " + UiFormat.formatBytes(
                        VpnState.getTotalDnsCellularBytes(this)
                                + VpnState.getStats().getTotalCellularBytes());
        if (body.equals(lastNotifBody)) {
            return;
        }
        lastNotifBody = body;
        nm.notify(NOTIF_ID, buildNotification(body));
    }

    private Notification buildNotification(String body) {
        Intent openIntent = new Intent(this, MainActivity.class)
                .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_APPS);
        PendingIntent openPi = PendingIntent.getActivity(
                this, OPEN_REQ_CODE, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stopIntent = new Intent(this, PhoneVpnService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, STOP_REQ_CODE, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("PhoneLane - Phone routing")
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_stat_phonelane)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_phonelane),
                        "Stop", stopPi).build())
                .build();
    }
}
