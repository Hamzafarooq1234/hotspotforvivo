package com.hotspotauto;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.ResultReceiver;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Hotspot on/off + connected-client detection for Android 8.x. */
final class Hotspot {

    static volatile String lastError = "";

    private Hotspot() {}

    static boolean isApOn(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            Method m = WifiManager.class.getDeclaredMethod("isWifiApEnabled");
            m.setAccessible(true);
            return (Boolean) m.invoke(wm);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean setEnabled(Context c, boolean on) {
        lastError = "";
        if (tether(c, on)) return true;
        return legacy(c, on);
    }

    /** Android 8.x: call IConnectivityManager.start/stopTethering (needs Modify system settings). */
    private static boolean tether(Context c, boolean on) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Field f = ConnectivityManager.class.getDeclaredField("mService");
            f.setAccessible(true);
            Object svc = f.get(cm);
            String name = on ? "startTethering" : "stopTethering";
            Method target = null;
            for (Method m : svc.getClass().getMethods()) {
                if (m.getName().equals(name)) {
                    if (target == null || m.getParameterTypes().length > target.getParameterTypes().length) {
                        target = m;
                    }
                }
            }
            if (target == null) {
                lastError = name + " not found";
                return false;
            }
            Class<?>[] types = target.getParameterTypes();
            Object[] args = new Object[types.length];
            boolean intUsed = false;
            for (int i = 0; i < types.length; i++) {
                Class<?> t = types[i];
                if (t == int.class) {
                    args[i] = 0; // TETHERING_WIFI
                    intUsed = true;
                } else if (t == boolean.class) {
                    args[i] = false;
                } else if (t == String.class) {
                    args[i] = c.getPackageName();
                } else if (ResultReceiver.class.isAssignableFrom(t)) {
                    args[i] = new ResultReceiver(null);
                } else {
                    args[i] = null;
                }
            }
            if (!intUsed) {
                lastError = "unexpected tethering signature";
                return false;
            }
            target.invoke(svc, args);
            return true;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            lastError = cause.getClass().getSimpleName() + ": " + cause.getMessage();
            return false;
        } catch (Throwable t) {
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            return false;
        }
    }

    /** Fallback for older/vendor builds. */
    private static boolean legacy(Context c, boolean on) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            Method m = WifiManager.class.getMethod("setWifiApEnabled", WifiConfiguration.class, boolean.class);
            Object r = m.invoke(wm, null, on);
            return r instanceof Boolean ? (Boolean) r : true;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            lastError = lastError + " | legacy " + cause.getClass().getSimpleName();
            return false;
        } catch (Throwable t) {
            lastError = lastError + " | legacy " + t.getClass().getSimpleName();
            return false;
        }
    }

    /**
     * Counts devices actually connected to the hotspot: neighbours in the ARP table
     * that also answer a ping (so stale ARP entries of devices that left don't count).
     */
    static int countClients() {
        List<String> ips = new ArrayList<>();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/net/arp"));
            br.readLine(); // header
            String line;
            while ((line = br.readLine()) != null) {
                String[] t = line.trim().split("\\s+");
                if (t.length < 6) continue;
                String ip = t[0];
                String flags = t[2];
                String mac = t[3];
                String dev = t[5];
                if (!"0x2".equals(flags)) continue;
                if ("00:00:00:00:00:00".equals(mac)) continue;
                if (!(dev.startsWith("wlan") || dev.startsWith("ap") || dev.startsWith("swlan")
                        || dev.startsWith("softap") || dev.startsWith("rndis") || dev.startsWith("p2p"))) continue;
                ips.add(ip);
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) {}
        }
        int count = 0;
        for (String ip : ips) {
            if (alive(ip)) count++;
        }
        return count;
    }

    private static boolean alive(String ip) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"/system/bin/ping", "-c", "2", "-W", "1", ip});
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroy();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Throwable t) {
            try {
                return InetAddress.getByName(ip).isReachable(1500);
            } catch (Throwable t2) {
                return false;
            }
        } finally {
            if (p != null) p.destroy();
        }
    }
}
