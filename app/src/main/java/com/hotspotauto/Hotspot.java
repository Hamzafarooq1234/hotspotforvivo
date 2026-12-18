package com.hotspotauto;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.ResultReceiver;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Hotspot on/off + connected-client detection for Android 8.x. */
final class Hotspot {

    static volatile String lastError = "";
    static volatile String lastDebug = "";

    private static final class Entry {
        String ip;
        String dev;
        boolean complete;
    }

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

    // ---------------------------------------------------------------- client detection

    /**
     * Number of devices connected to the hotspot, or -1 if the device list could not be read
     * (caller must then assume "still connected").
     *
     * A device counts if it answers a ping OR the kernel's ARP/neighbour entry for it is still
     * valid after we probed it. ARP works even when the phone ignores ping (power save, moving,
     * firewall), so a connected device is no longer reported as gone.
     */
    static int countClients(Context c) {
        List<Entry> first = readAll();
        if (first == null) {
            lastDebug = "cannot read device list";
            return -1;
        }
        String gw = wifiGateway(c);
        Map<String, Entry> cands = new LinkedHashMap<>();
        for (Entry e : first) {
            if (e.ip.equals(gw)) continue;
            if (cands.size() < 10) cands.put(e.ip, e);
        }
        if (cands.isEmpty()) {
            lastDebug = "no devices in neighbour table";
            return 0;
        }

        Set<String> pingOk = new HashSet<>();
        for (String ip : cands.keySet()) {
            if (ping(ip)) pingOk.add(ip);
        }

        Set<String> arpOk = new HashSet<>();
        List<Entry> after = readAll();
        if (after != null) {
            for (Entry e : after) if (e.complete) arpOk.add(e.ip);
        }

        int n = 0;
        StringBuilder sb = new StringBuilder();
        for (Entry e : cands.values()) {
            boolean p = pingOk.contains(e.ip);
            boolean a = arpOk.contains(e.ip);
            if (p || a) n++;
            sb.append(e.ip).append('@').append(e.dev)
                    .append(" ping=").append(p ? "Y" : "N")
                    .append(" arp=").append(a ? "Y" : "N").append("; ");
        }
        lastDebug = n + " client(s): " + sb;
        return n;
    }

    private static boolean eligible(String dev) {
        String d = dev.toLowerCase();
        return !(d.equals("lo") || d.startsWith("rmnet") || d.startsWith("ccmni") || d.startsWith("tun")
                || d.startsWith("dummy") || d.startsWith("ppp") || d.startsWith("v4-") || d.startsWith("clat")
                || d.startsWith("sit") || d.startsWith("ip6") || d.startsWith("rev_rmnet") || d.startsWith("seth"));
    }

    private static List<Entry> readAll() {
        List<Entry> a = readArp();
        if (a != null && !a.isEmpty()) return a;
        List<Entry> n = readIpNeigh();
        if (a == null && n == null) return null;
        if (n == null) return a;
        return n;
    }

    private static List<Entry> readArp() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/net/arp"));
            br.readLine(); // header
            List<Entry> out = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) {
                String[] t = line.trim().split("\\s+");
                if (t.length < 6) continue;
                String dev = t[5];
                if (!eligible(dev)) continue;
                int flags = 0;
                try { flags = Integer.decode(t[2]); } catch (Throwable ignored) {}
                Entry e = new Entry();
                e.ip = t[0];
                e.dev = dev;
                e.complete = (flags & 0x2) != 0 && !"00:00:00:00:00:00".equals(t[3]);
                out.add(e);
            }
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) {}
        }
    }

    private static List<Entry> readIpNeigh() {
        Process p = null;
        BufferedReader br = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"/system/bin/ip", "neigh", "show"});
            br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            List<Entry> out = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) {
                String[] t = line.trim().split("\\s+");
                if (t.length < 4 || t[0].contains(":")) continue; // IPv4 only
                String dev = null;
                boolean lladdr = false;
                for (int i = 0; i < t.length - 1; i++) {
                    if (t[i].equals("dev")) dev = t[i + 1];
                    if (t[i].equals("lladdr")) lladdr = true;
                }
                if (dev == null || !eligible(dev)) continue;
                String state = t[t.length - 1];
                Entry e = new Entry();
                e.ip = t[0];
                e.dev = dev;
                e.complete = lladdr && !state.equals("FAILED") && !state.equals("INCOMPLETE");
                out.add(e);
            }
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) {}
            if (p != null) p.destroy();
        }
    }

    private static String wifiGateway(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int g = wm.getDhcpInfo().gateway;
            if (g == 0) return null;
            return (g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean ping(String ip) {
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"/system/bin/ping", "-c", "1", "-W", "2", ip});
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroy();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Throwable t) {
            try {
                return InetAddress.getByName(ip).isReachable(2000);
            } catch (Throwable t2) {
                return false;
            }
        } finally {
            if (p != null) p.destroy();
        }
    }
}
