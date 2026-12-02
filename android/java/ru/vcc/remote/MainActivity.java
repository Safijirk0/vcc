package ru.vcc.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private Prefs prefs;
    private ExecutorService io;
    private Handler ui;

    private boolean polling;
    private volatile boolean inFlight;
    private boolean busy;
    private boolean waking;
    private long wakeUntil;
    private boolean destroyed;
    private boolean firstRunPrompted;
    private boolean authPromptShown;
    private String appliedLanguage = "";

    private JSONObject status;
    private long latency;
    private String lastError = "";
    private int lastErrorCode;

    private View statusDot;
    private TextView statusText;
    private TextView latencyText;
    private TextView hostText;
    private TextView metaText;
    private FrameLayout powerRing;
    private ImageButton btnPower;
    private TextView powerLabel;
    private TextView powerHint;
    private LinearLayout pendingCard;
    private TextView pendingTitle;
    private TextView pendingText;
    private Button btnCancel;
    private LinearLayout btnRestart;
    private LinearLayout btnSleep;
    private LinearLayout btnLock;
    private LinearLayout btnScreen;
    private TextView versionText;

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!polling) return;
            fetchStatus();
            ui.postDelayed(this, waking ? 2000 : 5000);
        }
    };

    private final Runnable fetchRunnable = new Runnable() {
        @Override
        public void run() {
            fetchStatus();
        }
    };

    private final Runnable openSettingsRunnable = new Runnable() {
        @Override
        public void run() {
            if (!prefs.isConfigured()) openSettings();
        }
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = new Prefs(this);
        appliedLanguage = prefs.language();
        io = Executors.newSingleThreadExecutor();
        ui = new Handler(Looper.getMainLooper());

        statusDot = findViewById(R.id.statusDot);
        statusText = (TextView) findViewById(R.id.statusText);
        latencyText = (TextView) findViewById(R.id.latencyText);
        hostText = (TextView) findViewById(R.id.hostText);
        metaText = (TextView) findViewById(R.id.metaText);
        powerRing = (FrameLayout) findViewById(R.id.powerRing);
        btnPower = (ImageButton) findViewById(R.id.btnPower);
        powerLabel = (TextView) findViewById(R.id.powerLabel);
        powerHint = (TextView) findViewById(R.id.powerHint);
        pendingCard = (LinearLayout) findViewById(R.id.pendingCard);
        pendingTitle = (TextView) findViewById(R.id.pendingTitle);
        pendingText = (TextView) findViewById(R.id.pendingText);
        btnCancel = (Button) findViewById(R.id.btnCancel);
        btnRestart = (LinearLayout) findViewById(R.id.btnRestart);
        btnSleep = (LinearLayout) findViewById(R.id.btnSleep);
        btnLock = (LinearLayout) findViewById(R.id.btnLock);
        btnScreen = (LinearLayout) findViewById(R.id.btnScreen);
        versionText = (TextView) findViewById(R.id.versionText);

        findViewById(R.id.btnSettings).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSettings();
            }
        });

        btnPower.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPowerClick();
            }
        });

        btnRestart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (status == null || busy) return;
                confirm(getString(R.string.confirm_restart_title),
                        getString(R.string.confirm_restart_msg),
                        getString(R.string.action_restart),
                        R.color.danger,
                        new Runnable() {
                            @Override
                            public void run() {
                                doAction("restart");
                            }
                        });
            }
        });

        btnSleep.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (status == null || busy) return;
                confirm(getString(R.string.confirm_sleep_title),
                        getString(R.string.confirm_sleep_msg),
                        getString(R.string.action_sleep),
                        R.color.amber,
                        new Runnable() {
                            @Override
                            public void run() {
                                doAction("sleep");
                            }
                        });
            }
        });

        btnLock.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (status == null || busy) return;
                confirm(getString(R.string.confirm_lock_title),
                        getString(R.string.confirm_lock_msg),
                        getString(R.string.action_lock),
                        R.color.accent,
                        new Runnable() {
                            @Override
                            public void run() {
                                doAction("lock");
                            }
                        });
            }
        });

        btnCancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy) return;
                doAction("cancel");
            }
        });

        btnScreen.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (busy || status == null) return;
                startActivity(new Intent(MainActivity.this, ScreenshotActivity.class));
            }
        });

        versionText.setText(R.string.version_text);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!appliedLanguage.equals(prefs.language())) {
            recreate();
            return;
        }
        polling = true;
        ui.removeCallbacks(pollRunnable);
        ui.post(pollRunnable);

        if (!prefs.isConfigured() && !firstRunPrompted) {
            firstRunPrompted = true;
            ui.postDelayed(openSettingsRunnable, 350);
        }
    }

    @Override
    protected void onPause() {
        polling = false;
        ui.removeCallbacks(pollRunnable);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        polling = false;
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroy();
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    private void onPowerClick() {
        if (busy) return;
        if (!prefs.isConfigured()) {
            openSettings();
            return;
        }
        if (status != null) {
            confirmShutdown();
            return;
        }
        if (lastErrorCode == 401) {
            openSettings();
            return;
        }
        if (lastErrorCode != 0) {
            toast(lastError.isEmpty() ? getString(R.string.meta_offline) : lastError);
            return;
        }
        if (waking) {
            toast(getString(R.string.wake_already_sent));
            return;
        }
        wake();
    }

    private void confirmShutdown() {
        int delay = status != null ? status.optInt("shutdown_delay", 15) : 15;
        confirm(getString(R.string.confirm_shutdown_title),
                getString(R.string.confirm_shutdown_msg, delay),
                getString(R.string.power_off),
                R.color.danger,
                new Runnable() {
                    @Override
                    public void run() {
                        doAction("shutdown");
                    }
                });
    }

    private void confirm(String title, String message, String positive,
                         int positiveColor, final Runnable action) {
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(positive, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        action.run();
                    }
                })
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                ((AlertDialog) d).getButton(AlertDialog.BUTTON_POSITIVE)
                        .setTextColor(getResources().getColor(positiveColor));
            }
        });
        dialog.show();
    }

    private void doAction(final String action) {
        if (busy) return;
        busy = true;
        render();
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject result = Api.power(prefs, action);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            busy = false;
                            toast(commandMessage(action));
                            render();
                            ui.postDelayed(fetchRunnable, 900);
                        }
                    });
                } catch (final Api.ApiError e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            busy = false;
                            toast(Api.message(MainActivity.this, e));
                            render();
                        }
                    });
                }
            }
        });
    }

    private void wake() {
        final String mac = prefs.mac();
        if (!Prefs.isValidMac(mac)) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.mac_needed_title)
                    .setMessage(R.string.mac_needed_msg)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.settings, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            openSettings();
                        }
                    })
                    .show();
            return;
        }

        waking = true;
        wakeUntil = System.currentTimeMillis() + 60000L;
        render();
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Wol.send(mac, prefs.host(), prefs.broadcast());
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            toast(getString(R.string.wake_sent));
                            render();
                            ui.postDelayed(fetchRunnable, 2500);
                        }
                    });
                } catch (final Exception e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            waking = false;
                            toast(getString(R.string.wake_failed, e.getMessage() == null ? "" : e.getMessage()));
                            render();
                        }
                    });
                }
            }
        });
    }

    private void fetchStatus() {
        if (!prefs.isConfigured()) {
            status = null;
            lastError = "";
            lastErrorCode = 0;
            authPromptShown = false;
            render();
            return;
        }
        if (inFlight) return;
        inFlight = true;
        final long started = System.currentTimeMillis();

        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject data = Api.status(prefs);
                    final long elapsed = System.currentTimeMillis() - started;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            boolean wasWaking = waking;
                            status = data;
                            latency = elapsed;
                            lastError = "";
                            lastErrorCode = 0;
                            authPromptShown = false;
                            waking = false;
                            render();
                            if (wasWaking) toast(getString(R.string.wake_success));
                        }
                    });
                } catch (final Api.ApiError e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            status = null;
                            lastError = Api.message(MainActivity.this, e);
                            lastErrorCode = e.code;
                            if (e.code == 401 && !authPromptShown) {
                                authPromptShown = true;
                                toast(lastError);
                                openSettings();
                            }
                            if (waking && System.currentTimeMillis() > wakeUntil) {
                                waking = false;
                                toast(getString(R.string.wake_timeout));
                            }
                            render();
                        }
                    });
                } finally {
                    inFlight = false;
                }
            }
        });
    }

    private void render() {
        boolean configured = prefs.isConfigured();
        boolean online = status != null;
        boolean wakeMode = waking && !online;
        int accent = getResources().getColor(R.color.accent);
        int blue = getResources().getColor(R.color.blue);

        if (!configured) {
            statusDot.setBackgroundResource(R.drawable.bg_dot_off);
            statusText.setText(R.string.status_not_configured);
            latencyText.setText("");
            hostText.setText(R.string.host_not_configured);
            metaText.setText(R.string.meta_not_configured);
            powerLabel.setText(R.string.power_setup);
            powerHint.setText(R.string.hint_not_configured);
        } else if (online) {
            statusDot.setBackgroundResource(R.drawable.bg_dot_on);
            statusText.setText(R.string.status_online);
            latencyText.setText(getString(R.string.latency_ms, latency));
            String name = status.optString("name", getString(R.string.pc_fallback));
            String ip = primaryIp(status);
            hostText.setText(ip.isEmpty() ? name : name + " · " + ip);
            String os = shortOs(status.optString("os", ""));
            long uptime = status.optLong("uptime_sec", 0);
            String meta = "";
            if (!os.isEmpty()) meta = os;
            if (uptime > 0) {
                if (!meta.isEmpty()) meta += " · ";
                meta += getString(R.string.uptime_prefix, formatUptime(uptime));
            }
            metaText.setText(meta);
            powerLabel.setText(R.string.power_off);
            powerHint.setText(getString(R.string.hint_online, status.optInt("shutdown_delay", 15)));
        } else if (wakeMode) {
            statusDot.setBackgroundResource(R.drawable.bg_dot_checking);
            statusText.setText(R.string.status_waking);
            latencyText.setText("");
            hostText.setText(prefs.host() + ":" + prefs.port());
            metaText.setText(R.string.meta_waking);
            powerLabel.setText(R.string.power_waking);
            powerHint.setText(R.string.hint_waking);
        } else {
            statusDot.setBackgroundResource(R.drawable.bg_dot_off);
            statusText.setText(R.string.status_offline);
            latencyText.setText("");
            hostText.setText(prefs.host() + ":" + prefs.port());
            metaText.setText(lastError.isEmpty() ? getString(R.string.meta_offline) : lastError);
            powerLabel.setText(R.string.power_on);
            powerHint.setText(Prefs.isValidMac(prefs.mac())
                    ? R.string.hint_wake
                    : R.string.hint_no_mac);
        }

        powerRing.setBackgroundResource(online ? R.drawable.bg_power_ring : R.drawable.bg_power_ring_off);
        btnPower.setBackgroundResource(online ? R.drawable.bg_power_button : R.drawable.bg_power_button_off);
        btnPower.setColorFilter(online ? accent : blue);

        boolean powerEnabled = !busy && !wakeMode;
        btnPower.setEnabled(powerEnabled);
        btnPower.setAlpha(powerEnabled ? 1f : 0.72f);

        boolean actionsEnabled = online && !busy;
        LinearLayout[] cards = new LinearLayout[]{btnRestart, btnSleep, btnLock, btnScreen};
        for (LinearLayout card : cards) {
            card.setEnabled(actionsEnabled);
            card.setAlpha(actionsEnabled ? 1f : 0.38f);
        }

        JSONObject pending = online ? status.optJSONObject("pending") : null;
        if (pending != null) {
            pendingCard.setVisibility(View.VISIBLE);
            pendingTitle.setText(actionLabel(pending.optString("action", "shutdown")));
            int left = pending.optInt("seconds_left", 0);
            pendingText.setText(left > 0 ? getString(R.string.pending_seconds, left)
                    : getString(R.string.pending_now));
            btnCancel.setEnabled(!busy);
            btnCancel.setAlpha(busy ? 0.6f : 1f);
        } else {
            pendingCard.setVisibility(View.GONE);
        }

        if (online) {
            String version = status.optString("version", "");
            versionText.setText(version.isEmpty() ? getString(R.string.version_text)
                    : getString(R.string.version_agent, version));
        } else {
            versionText.setText(R.string.version_text);
        }
    }

    private String primaryIp(JSONObject data) {
        JSONArray macs = data.optJSONArray("macs");
        if (macs != null && macs.length() > 0) {
            for (int i = 0; i < macs.length(); i++) {
                JSONObject item = macs.optJSONObject(i);
                if (item != null && item.optBoolean("primary")) {
                    return item.optString("ip", "");
                }
            }
            JSONObject first = macs.optJSONObject(0);
            if (first != null) return first.optString("ip", "");
        }
        return "";
    }

    private String shortOs(String os) {
        if (os == null || os.isEmpty()) return "";
        if (os.startsWith("Windows-")) {
            String[] parts = os.split("-");
            return parts.length > 1 ? "Windows " + parts[1] : "Windows";
        }
        int dash = os.indexOf('-');
        return dash > 0 ? os.substring(0, dash) : os;
    }

    private String actionLabel(String action) {
        switch (action) {
            case "restart":
                return getString(R.string.action_restart);
            case "sleep":
                return getString(R.string.action_sleep);
            case "lock":
                return getString(R.string.action_lock);
            case "shutdown":
            default:
                return getString(R.string.action_shutdown);
        }
    }

    private String commandMessage(String action) {
        switch (action) {
            case "shutdown":
                return getString(R.string.command_shutdown_sent);
            case "restart":
                return getString(R.string.command_restart_sent);
            case "sleep":
                return getString(R.string.command_sleep_sent);
            case "lock":
                return getString(R.string.command_lock_sent);
            case "cancel":
                return getString(R.string.command_cancelled);
            default:
                return getString(R.string.command_sent);
        }
    }

    private String formatUptime(long seconds) {
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;
        if (days > 0) return getString(R.string.uptime_days_hours, days, hours);
        if (hours > 0) return getString(R.string.uptime_hours_minutes, hours, minutes);
        return getString(R.string.uptime_minutes, minutes);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
