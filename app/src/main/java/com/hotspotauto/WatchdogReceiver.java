package com.hotspotauto;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class WatchdogReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (!Watchdog.isEnabled(context)) return;
        Watchdog.scheduleIn(context, 60000);
        Watchdog.startService(context);
    }
}
