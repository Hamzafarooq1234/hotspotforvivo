package com.hotspotauto;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    static final String PREFS = "cfg";

    private SharedPreferences prefs;
    private EditText idleInput, graceInput, coolInput;
    private TextView statusView, permView;
    private Button toggleBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateUi();
            ui.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        ScrollView sv = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root);

        TextView title = new TextView(this);
        title.setText("Hotspot Auto");
        title.setTextSize(24);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Wi-Fi connected: does nothing. Wi-Fi lost: turns the hotspot on, keeps it on while a device is connected, "
                + "and turns it off after no device is seen for the time below. Set your hotspot name/password in Android settings first.");
        hint.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(hint);

        idleInput = addField(root, "Turn hotspot off after no device for (minutes)",
                String.valueOf(prefs.getFloat("idle_min", 3f)), true);
        graceInput = addField(root, "Wait after Wi-Fi drops before starting hotspot (seconds)",
                String.valueOf(prefs.getInt("grace_s", 10)), false);
        coolInput = addField(root, "After hotspot off, give Wi-Fi this long to reconnect (seconds)",
                String.valueOf(prefs.getInt("cool_s", 30)), false);

        Button save = new Button(this);
        save.setText("Save settings");
        save.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { save(true); }
        });
        root.addView(save);

        toggleBtn = new Button(this);
        toggleBtn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { toggle(); }
        });
        root.addView(toggleBtn);

        permView = new TextView(this);
        permView.setPadding(0, pad, 0, 0);
        root.addView(permView);

        Button perm = new Button(this);
        perm.setText("1) Allow 'Modify system settings' (required)");
        perm.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            }
        });
        root.addView(perm);

        Button batt = new Button(this);
        batt.setText("2) Disable battery optimisation (recommended)");
        batt.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable t) {
                    startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                }
            }
        });
        root.addView(batt);

        statusView = new TextView(this);
        statusView.setTextSize(18);
        statusView.setPadding(0, pad, 0, 0);
        root.addView(statusView);

        setContentView(sv);
    }

    private EditText addField(LinearLayout root, String label, String value, boolean decimal) {
        TextView l = new TextView(this);
        l.setText(label);
        l.setPadding(0, 16, 0, 0);
        root.addView(l);
        EditText e = new EditText(this);
        e.setInputType(decimal ? (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL)
                : InputType.TYPE_CLASS_NUMBER);
        e.setText(value);
        root.addView(e);
        return e;
    }

    private void save(boolean toast) {
        float idle = 3f;
        int grace = 10, cool = 30;
        try { idle = Float.parseFloat(idleInput.getText().toString().trim()); } catch (Throwable ignored) {}
        try { grace = Integer.parseInt(graceInput.getText().toString().trim()); } catch (Throwable ignored) {}
        try { cool = Integer.parseInt(coolInput.getText().toString().trim()); } catch (Throwable ignored) {}
        if (idle < 0.1f) idle = 0.1f;
        if (grace < 0) grace = 0;
        if (cool < 5) cool = 5;
        prefs.edit().putFloat("idle_min", idle).putInt("grace_s", grace).putInt("cool_s", cool).apply();
        if (toast) Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show();
    }

    private void toggle() {
        save(false);
        boolean enabled = prefs.getBoolean("enabled", false);
        if (enabled) {
            prefs.edit().putBoolean("enabled", false).apply();
            stopService(new Intent(this, MonitorService.class));
        } else {
            if (!Settings.System.canWrite(this)) {
                Toast.makeText(this, "Allow 'Modify system settings' first", Toast.LENGTH_LONG).show();
                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                return;
            }
            prefs.edit().putBoolean("enabled", true).apply();
            startForegroundService(new Intent(this, MonitorService.class));
        }
        updateUi();
    }

    private void updateUi() {
        boolean enabled = prefs.getBoolean("enabled", false);
        toggleBtn.setText(enabled ? "STOP monitoring" : "START monitoring");
        permView.setText("Modify system settings: " + (Settings.System.canWrite(this) ? "ALLOWED" : "NOT allowed yet"));
        statusView.setText("Status: " + MonitorService.status);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresh);
    }
}
