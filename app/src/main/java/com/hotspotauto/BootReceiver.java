package com.hotspotauto;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Watchdog.isEnabled(context)) {
            Watchdog.schedule(context);
            Watchdog.startService(context);
        }
    }
}
