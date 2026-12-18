package com.hotspotauto;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

public class MonitorService extends Service {

    static volatile String status = "Stopped";
    static volatile boolean running = false;

    private static final String CHANNEL = "hotspot_auto";
    private static final int NOTIF_ID = 1;
    private static final long TICK_MS = 5000;

    private static final int ST_WIFI = 0;
    private static final int ST_HOTSPOT = 1;
    private static final int ST_COOLDOWN = 2;

    private HandlerThread thread;
    private Handler handler;
    private PowerManager.WakeLock wakeLock;

    private int state = ST_WIFI;
    private long wifiLostSince = -1;
    private long hotspotStartedAt = 0;
    private long lastClientSeen = 0;
    private long cooldownUntil = 0;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            try {
                step();
            } catch (Throwable t) {
                status = "Error: " + t.getClass().getSimpleName() + " " + t.getMessage();
            }
            try {
                updateNotification();
                Watchdog.scheduleIn(MonitorService.this, 60000); // push the revive alarm out
                if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
            } catch (Throwable ignored) {
            }
            if (running) handler.postDelayed(this, TICK_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Hotspot Auto", NotificationManager.IMPORTANCE_LOW));

        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    if (Watchdog.isEnabled(getApplicationContext())) {
                        Watchdog.scheduleIn(getApplicationContext(), 2000);
                    }
                } catch (Throwable ignored) {
                }
                if (prev != null) prev.uncaughtException(t, e);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotification(running ? status : "Starting..."));

        if (!Watchdog.isEnabled(this)) {
            // User switched it off manually.
            stopSelf();
            return START_NOT_STICKY;
        }

        Watchdog.schedule(this);

        if (!running) {
            running = true;
            state = ST_WIFI;
            wifiLostSince = -1;
            status = "Started";
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hotspotauto:monitor");
            wakeLock.acquire();
            thread = new HandlerThread("hotspot-monitor");
            thread.start();
            handler = new Handler(thread.getLooper());
            handler.post(tick);
        } else if (handler != null) {
            // Revived by the watchdog: run a check right now.
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // App swiped away from recents: come straight back unless the user stopped it.
        if (Watchdog.isEnabled(this)) Watchdog.scheduleIn(this, 1500);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (Watchdog.isEnabled(this)) {
            status = "Restarting...";
            Watchdog.scheduleIn(this, 2000); // killed by the system, not by the user
        } else {
            status = "Stopped";
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void step() {
        SharedPreferences p = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        long idleMs = (long) (p.getFloat("idle_min", 3f) * 60000f);
        long graceMs = p.getInt("grace_s", 10) * 1000L;
        long coolMs = p.getInt("cool_s", 30) * 1000L;
        long now = SystemClock.elapsedRealtime();

        boolean wifi = wifiConnected();
        boolean ap = Hotspot.isApOn(this);

        switch (state) {
            case ST_WIFI:
                if (ap) {
                    // Hotspot already on (e.g. service restarted): manage it.
                    state = ST_HOTSPOT;
                    hotspotStartedAt = now - 20000;
                    lastClientSeen = now;
                    status = "Hotspot already on - watching";
                    break;
                }
                if (wifi) {
                    wifiLostSince = -1;
                    status = "Wi-Fi connected - doing nothing";
                    break;
                }
                if (wifiLostSince < 0) wifiLostSince = now;
                long left = graceMs - (now - wifiLostSince);
                if (left > 0) {
                    status = "Wi-Fi lost - hotspot in " + (left / 1000) + "s";
                } else {
                    boolean ok = Hotspot.setEnabled(this, true);
                    if (ok) {
                        state = ST_HOTSPOT;
                        hotspotStartedAt = now;
                        lastClientSeen = now;
                        status = "Turning hotspot on...";
                    } else {
                        wifiLostSince = now; // retry after another grace period
                        status = "Cannot start hotspot (" + Hotspot.lastError + "). Grant 'Modify system settings'.";
                    }
                }
                break;

            case ST_HOTSPOT:
                if (!ap) {
                    if (now - hotspotStartedAt < 20000) {
                        status = "Hotspot starting...";
                        break;
                    }
                    // Switched off by someone else.
                    state = ST_WIFI;
                    wifiLostSince = -1;
                    status = "Hotspot was turned off";
                    break;
                }
                int clients = Hotspot.countClients(this);
                if (clients != 0) {
                    // >0 = device(s) connected, -1 = could not read the list: assume connected.
                    lastClientSeen = now;
                    status = clients > 0 ? "Hotspot ON - " + clients + " device(s) connected"
                            : "Hotspot ON - cannot read device list, keeping it on";
                    break;
                }
                long remain = idleMs - (now - lastClientSeen);
                if (remain > 0) {
                    status = "Hotspot ON - no device, off in " + (remain / 1000) + "s";
                    break;
                }
                // Timer ran out: re-check 3 more times before switching off.
                int again = 0;
                for (int i = 0; i < 3 && again == 0; i++) {
                    SystemClock.sleep(3000);
                    again = Hotspot.countClients(this);
                }
                if (again != 0) {
                    lastClientSeen = SystemClock.elapsedRealtime();
                    status = "Hotspot ON - device found again";
                    break;
                }
                Hotspot.setEnabled(this, false);
                enableWifi();
                state = ST_COOLDOWN;
                cooldownUntil = SystemClock.elapsedRealtime() + coolMs;
                status = "Hotspot OFF (no device) - trying Wi-Fi";
                break;

            case ST_COOLDOWN:
                if (wifi) {
                    state = ST_WIFI;
                    wifiLostSince = -1;
                    status = "Wi-Fi connected - doing nothing";
                } else if (now >= cooldownUntil) {
                    state = ST_WIFI;
                    wifiLostSince = now;
                    status = "Wi-Fi still down - hotspot soon";
                } else {
                    enableWifi();
                    status = "Waiting for Wi-Fi to reconnect (" + ((cooldownUntil - now) / 1000) + "s)";
                }
                break;
        }
    }

    private boolean wifiConnected() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo ni = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
        return ni != null && ni.isConnected();
    }

    private void enableWifi() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (!wm.isWifiEnabled()) wm.setWifiEnabled(true);
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Hotspot Auto")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotification(status));
    }
}
