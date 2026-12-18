package com.hotspotauto;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

/**
 * Keeps the monitor alive. The running service keeps pushing a "revive" alarm 60s into the
 * future every few seconds, so the alarm only ever fires if the service died or froze
 * (Vivo killing it, Doze, crash). A persisted job is a second, independent safety net.
 */
final class Watchdog {

    static final int JOB_ID = 4242;
    static final String ACTION = "com.hotspotauto.WATCHDOG";

    private Watchdog() {}

    static boolean isEnabled(Context c) {
        return c.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false);
    }

    static void schedule(Context c) {
        scheduleIn(c, 60000);
        ensureJob(c);
    }

    static void scheduleIn(Context c, long ms) {
        try {
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + ms, pi(c));
        } catch (Throwable ignored) {
        }
    }

    static void cancel(Context c) {
        try {
            ((AlarmManager) c.getSystemService(Context.ALARM_SERVICE)).cancel(pi(c));
        } catch (Throwable ignored) {
        }
        try {
            ((JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE)).cancel(JOB_ID);
        } catch (Throwable ignored) {
        }
    }

    static void startService(Context c) {
        try {
            c.startForegroundService(new Intent(c, MonitorService.class));
        } catch (Throwable t) {
            scheduleIn(c, 15000); // not allowed right now, try again shortly
        }
    }

    private static void ensureJob(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js.getPendingJob(JOB_ID) == null) {
                JobInfo ji = new JobInfo.Builder(JOB_ID, new ComponentName(c, KeepAliveJob.class))
                        .setPeriodic(15 * 60 * 1000L)
                        .setPersisted(true)
                        .build();
                js.schedule(ji);
            }
        } catch (Throwable ignored) {
        }
    }

    private static PendingIntent pi(Context c) {
        Intent i = new Intent(c, WatchdogReceiver.class);
        i.setAction(ACTION);
        return PendingIntent.getBroadcast(c, 1, i, PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
