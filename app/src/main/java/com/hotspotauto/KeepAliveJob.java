package com.hotspotauto;

import android.app.job.JobParameters;
import android.app.job.JobService;

public class KeepAliveJob extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        if (Watchdog.isEnabled(this)) {
            Watchdog.scheduleIn(this, 60000);
            Watchdog.startService(this);
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
