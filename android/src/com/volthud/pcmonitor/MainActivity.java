package com.volthud.pcmonitor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public final class MainActivity extends Activity implements NetClient.Listener, DashboardView.Callbacks {
    private static final String PREFS = "volthud_prefs";
    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_THEME = "theme";
    private static final String KEY_KEEP_ON = "keep_on";

    private SharedPreferences prefs;
    private TelemetryState state;
    private NetClient client;
    private DashboardView dashboard;
    private WifiManager.MulticastLock multicastLock;

    private int themeIdx = 0;
    private boolean keepScreenOn = true;
    private boolean immersive = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        themeIdx = prefs.getInt(KEY_THEME, 0) % ThemePalette.ALL.length;
        keepScreenOn = prefs.getBoolean(KEY_KEEP_ON, true);
        String savedHost = prefs.getString(KEY_HOST, "");
        int savedPort = prefs.getInt(KEY_PORT, NetClient.DEFAULT_PORT);

        state = new TelemetryState();
        dashboard = new DashboardView(this, state, this);
        dashboard.setTheme(ThemePalette.ALL[themeIdx]);
        setContentView(dashboard);

        applyKeepScreenOn();
        applyImmersive();

        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("volthud-discovery");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }

        client = new NetClient(state, this);
        client.start(savedHost, savedPort);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersive();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && immersive) {
            applyImmersive();
        }
    }

    @Override
    protected void onDestroy() {
        if (client != null) client.stop();
        if (multicastLock != null && multicastLock.isHeld()) {
            try {
                multicastLock.release();
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    private void applyKeepScreenOn() {
        if (keepScreenOn) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @SuppressWarnings("deprecation")
    private void applyImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ctl = getWindow().getInsetsController();
            if (ctl != null) {
                if (immersive) {
                    ctl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                    ctl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    ctl.show(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                }
            }
        } else {
            View decor = getWindow().getDecorView();
            if (immersive) {
                decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                );
            } else {
                decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
        }
    }

    // -----------------------------------------------------------------------
    // NetClient Callbacks
    // -----------------------------------------------------------------------

    @Override
    public void onConnectionChanged(boolean connected, String status) {
        runOnUiThread(() -> {
            if (connected) {
                dashboard.setForceOverlay(false);
            }
        });
    }

    @Override
    public void onHostDiscovered(String name, String ip, int port) {
        runOnUiThread(() -> dashboard.invalidate());
    }

    // -----------------------------------------------------------------------
    // Dashboard Touch Callbacks
    // -----------------------------------------------------------------------

    @Override
    public void onCycleTheme() {
        themeIdx = (themeIdx + 1) % ThemePalette.ALL.length;
        ThemePalette next = ThemePalette.ALL[themeIdx];
        prefs.edit().putInt(KEY_THEME, themeIdx).apply();
        dashboard.setTheme(next);
        Toast.makeText(this, "Theme: " + next.name, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onToggleFullscreen() {
        immersive = !immersive;
        applyImmersive();
    }

    @Override
    public void onVolumeSet(int value) {
        client.sendVolumeSet(value);
    }

    @Override
    public void onVolumeDelta(int delta) {
        client.sendVolumeDelta(delta);
    }

    @Override
    public void onMuteToggle() {
        client.sendMuteToggle();
    }

    @Override
    public void onConnectDiscovered(String ip, int port) {
        prefs.edit().putString(KEY_HOST, ip).putInt(KEY_PORT, port).apply();
        dashboard.setForceOverlay(false);
        client.connectTo(ip, port);
        Toast.makeText(this, "Connecting to " + ip + ":" + port, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onOpenConnect() {
        client.triggerProbeNow();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 28, 48, 12);

        TextView hint = new TextView(this);
        hint.setText("Enter your Arch Linux PC LAN IP (shown by run_server.sh):");
        hint.setTextColor(Color.parseColor("#B0C2DE"));
        hint.setTextSize(14f);
        hint.setPadding(0, 0, 0, 14);
        box.addView(hint);

        final EditText ipInput = new EditText(this);
        ipInput.setHint("e.g. 192.168.1.42");
        ipInput.setText(prefs.getString(KEY_HOST, ""));
        ipInput.setSingleLine(true);
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(ipInput);

        final EditText portInput = new EditText(this);
        portInput.setHint("Port (default 8765)");
        portInput.setText(String.valueOf(prefs.getInt(KEY_PORT, NetClient.DEFAULT_PORT)));
        portInput.setSingleLine(true);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(portInput);

        List<TelemetryState.DiscoveredHost> found = state.getDiscoveredSnapshot();
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Connect to PC")
            .setView(box)
            .setPositiveButton("Connect", (d, w) -> {
                String ip = ipInput.getText().toString().trim();
                int p = NetClient.DEFAULT_PORT;
                try {
                    p = Integer.parseInt(portInput.getText().toString().trim());
                } catch (NumberFormatException ignored) {
                }
                if (!ip.isEmpty()) {
                    onConnectDiscovered(ip, p);
                } else {
                    prefs.edit().remove(KEY_HOST).apply();
                    client.connectTo("", p);
                }
            })
            .setNegativeButton("Cancel", null);

        if (!found.isEmpty()) {
            TelemetryState.DiscoveredHost dh = found.get(0);
            b.setNeutralButton("Use " + dh.name, (d, w) -> onConnectDiscovered(dh.ip, dh.port));
        }

        b.show();
    }

    @Override
    public void onOpenSettings() {
        String[] items = new String[] {
            "Connect / Change PC IP",
            "Theme: " + ThemePalette.ALL[themeIdx].name + "  (tap to cycle)",
            "Keep Screen On: " + (keepScreenOn ? "ON" : "OFF"),
            "Fullscreen Mode: " + (immersive ? "ON" : "OFF"),
            "Auto-Scan LAN for PC",
            "Dismiss Dashboard Overlay"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("VoltHUD Settings")
            .setItems(items, (d, which) -> {
                switch (which) {
                    case 0:
                        onOpenConnect();
                        break;
                    case 1:
                        onCycleTheme();
                        break;
                    case 2:
                        keepScreenOn = !keepScreenOn;
                        prefs.edit().putBoolean(KEY_KEEP_ON, keepScreenOn).apply();
                        applyKeepScreenOn();
                        break;
                    case 3:
                        onToggleFullscreen();
                        break;
                    case 4:
                        prefs.edit().remove(KEY_HOST).apply();
                        client.connectTo("", NetClient.DEFAULT_PORT);
                        client.triggerProbeNow();
                        Toast.makeText(this, "Scanning LAN...", Toast.LENGTH_SHORT).show();
                        break;
                    case 5:
                        dashboard.setForceOverlay(false);
                        break;
                }
            })
            .setNegativeButton("Close", null)
            .show();
    }
}
