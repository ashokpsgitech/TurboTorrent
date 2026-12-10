package com.turbotorrent.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class TorrentService extends Service {

    public static final String ACTION_STOP_SERVICE = "com.turbotorrent.ACTION_STOP_SERVICE";
    public static final String BROADCAST_STOPPED = "com.turbotorrent.BROADCAST_STOPPED";
    private static final String CHANNEL_ID = "turbotorrent_service_channel";
    private static final int NOTIF_ID = 1001;

    private final IBinder binder = new LocalBinder();
    private TorrentEngine engine;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private ScheduledExecutorService ticker;
    private volatile boolean stopping = false;

    public class LocalBinder extends Binder {
        public TorrentService getService() {
            return TorrentService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        installCrashHandler();
        createNotificationChannel();
        engine = new TorrentEngine(this);
        engine.start();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TurboTorrent::EngineWakeLock");
            wakeLock.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "TurboTorrent::WifiLock");
            wifiLock.acquire();
        }

        Notification notif = buildNotification("Turbo engine active · Ready");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        ticker = Executors.newSingleThreadScheduledExecutor();
        ticker.scheduleWithFixedDelay(this::updateNotificationLoop, 1, 2, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP_SERVICE.equals(intent.getAction())) {
            stopServiceCompletely();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public TorrentEngine getEngine() {
        return engine;
    }

    public void stopServiceCompletely() {
        if (stopping) return;
        stopping = true;
        sendBroadcast(new Intent(BROADCAST_STOPPED).setPackage(getPackageName()));
        new Thread(() -> {
            if (ticker != null) {
                ticker.shutdownNow();
            }
            if (engine != null) {
                engine.shutdown();
            }
            releaseLocks();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
            stopSelf();
        }, "turbotorrent-stop").start();
    }

    private void installCrashHandler() {
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                e.printStackTrace(new java.io.PrintWriter(sw));
                java.io.File f = new java.io.File(getFilesDir(), "last_crash.txt");
                try (java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
                    out.write((t.getName() + ": " + sw).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    private void updateNotificationLoop() {
        if (stopping || engine == null) return;
        try {
            JSONObject snap = engine.getSnapshot();
            JSONObject g = snap.optJSONObject("global");
            if (g == null) return;
            long down = g.optLong("download_rate", 0);
            long up = g.optLong("upload_rate", 0);
            int active = g.optInt("active_torrents", 0);
            int total = g.optInt("total_torrents", 0);
            String text = String.format(
                    Locale.US,
                    "↓ %s  ·  ↑ %s  ·  %d/%d active",
                    fmtSpeed(down), fmtSpeed(up), active, total
            );
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotification(text));
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent stopIntent = new Intent(this, TorrentService.class);
        stopIntent.setAction(ACTION_STOP_SERVICE);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("TurboTorrent")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_turbo)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Service", stopPi)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "TurboTorrent Background Engine",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Keeps high-speed torrent downloads running reliably");
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onDestroy() {
        if (ticker != null) ticker.shutdownNow();
        if (engine != null && !stopping) engine.shutdown();
        releaseLocks();
        super.onDestroy();
    }

    private static String fmtSpeed(long bps) {
        if (bps <= 0) return "0 B/s";
        String[] units = {"B/s", "KB/s", "MB/s", "GB/s"};
        double val = bps;
        int i = 0;
        while (val >= 1024 && i < units.length - 1) {
            val /= 1024.0;
            i++;
        }
        return String.format(Locale.US, i == 0 ? "%.0f %s" : "%.2f %s", val, units[i]);
    }
}
