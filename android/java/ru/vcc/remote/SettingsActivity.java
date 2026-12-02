package ru.vcc.remote;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SettingsActivity extends Activity {
    private Prefs prefs;
    private ExecutorService io;
    private Handler ui;

    private EditText editHost;
    private EditText editPort;
    private EditText editToken;
    private EditText editMac;
    private EditText editBroadcast;
    private Spinner spinnerLanguage;
    private TextView txtResult;
    private Button btnDiscover;
    private Button btnTest;

    private String discoveredName = "";
    private boolean destroyed;

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        prefs = new Prefs(this);
        io = Executors.newSingleThreadExecutor();
        ui = new Handler(Looper.getMainLooper());

        editHost = (EditText) findViewById(R.id.editHost);
        editPort = (EditText) findViewById(R.id.editPort);
        editToken = (EditText) findViewById(R.id.editToken);
        editMac = (EditText) findViewById(R.id.editMac);
        editBroadcast = (EditText) findViewById(R.id.editBroadcast);
        spinnerLanguage = (Spinner) findViewById(R.id.spinnerLanguage);
        txtResult = (TextView) findViewById(R.id.txtResult);
        btnDiscover = (Button) findViewById(R.id.btnDiscover);
        btnTest = (Button) findViewById(R.id.btnTest);

        editHost.setText(prefs.host());
        editPort.setText(String.valueOf(prefs.port()));
        editToken.setText(prefs.token());
        editMac.setText(prefs.mac());
        editBroadcast.setText(prefs.broadcast());
        discoveredName = prefs.displayName();

        ArrayAdapter<CharSequence> languages = ArrayAdapter.createFromResource(
                this, R.array.language_names, android.R.layout.simple_spinner_item);
        languages.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerLanguage.setAdapter(languages);
        String language = prefs.language();
        spinnerLanguage.setSelection("ru".equals(language) ? 1 : "en".equals(language) ? 2 : 0, false);

        findViewById(R.id.btnBack).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        btnDiscover.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                discover();
            }
        });

        btnTest.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                testConnection();
            }
        });

        findViewById(R.id.btnSave).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                save();
            }
        });

        result(getString(R.string.settings_hint), R.color.dim);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        ui.removeCallbacksAndMessages(null);
        io.shutdownNow();
        super.onDestroy();
    }

    private void discover() {
        btnDiscover.setEnabled(false);
        btnDiscover.setText(R.string.discovering);
        result(getString(R.string.discovery_wait), R.color.muted);

        io.execute(new Runnable() {
            @Override
            public void run() {
                final Discovery.Result found = Discovery.find(2600);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        btnDiscover.setEnabled(true);
                        btnDiscover.setText(R.string.btn_discover);
                        if (found == null) {
                            result(getString(R.string.discovery_not_found), R.color.danger);
                            return;
                        }
                        editHost.setText(found.ip);
                        editPort.setText(String.valueOf(found.port));
                        if (!found.name.isEmpty()) discoveredName = found.name;
                        String name = found.name.isEmpty() ? found.ip : found.name + " (" + found.ip + ")";
                        result(getString(R.string.discovery_found, name), R.color.accent);
                        if (!editToken.getText().toString().trim().isEmpty()) {
                            testConnection();
                        }
                    }
                });
            }
        });
    }

    private void testConnection() {
        final String host = normalizedHost();
        final int port = parsePort();
        final String token = editToken.getText().toString().trim().toUpperCase();

        if (!isValidHost(host)) {
            result(getString(R.string.err_host), R.color.danger);
            return;
        }
        if (port < 1) {
            result(getString(R.string.err_port), R.color.danger);
            return;
        }
        if (token.length() < 4) {
            result(getString(R.string.err_token), R.color.danger);
            return;
        }

        editHost.setText(host);
        editToken.setText(token);
        btnTest.setEnabled(false);
        btnTest.setText(R.string.testing);
        result(getString(R.string.testing_wait), R.color.muted);

        final String baseUrl = "http://" + host + ":" + port;
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject data = Api.status(baseUrl, token);
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            btnTest.setEnabled(true);
                            btnTest.setText(R.string.btn_test);

                            String name = data.optString("name", host);
                            discoveredName = name;
                            String mac = extractMac(data);
                            if (editMac.getText().toString().trim().isEmpty() && !mac.isEmpty()) {
                                editMac.setText(mac);
                            }
                            String broadcast = extractBroadcast(data);
                            if (editBroadcast.getText().toString().trim().isEmpty()
                                    && !broadcast.isEmpty()) {
                                editBroadcast.setText(broadcast);
                            }
                            String ip = extractPrimaryIp(data);
                            String shown = name + (ip.isEmpty() ? "" : " · " + ip);
                            String extra = mac.isEmpty() ? "" : "\nMAC: " + mac;
                            result(getString(R.string.test_ok, shown) + extra, R.color.accent);
                        }
                    });
                } catch (final Api.ApiError e) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroyed) return;
                            btnTest.setEnabled(true);
                            btnTest.setText(R.string.btn_test);
                            result(Api.message(SettingsActivity.this, e), R.color.danger);
                        }
                    });
                }
            }
        });
    }

    private void save() {
        String host = normalizedHost();
        int port = parsePort();
        String token = editToken.getText().toString().trim().toUpperCase();
        String mac = Prefs.normalizeMac(editMac.getText().toString());
        String broadcast = editBroadcast.getText().toString().trim();

        if (!isValidHost(host)) {
            result(getString(R.string.err_host), R.color.danger);
            return;
        }
        if (port < 1) {
            result(getString(R.string.err_port), R.color.danger);
            return;
        }
        if (token.length() < 4) {
            result(getString(R.string.err_token), R.color.danger);
            return;
        }
        if (!mac.isEmpty() && !Prefs.isValidMac(mac)) {
            result(getString(R.string.err_mac), R.color.danger);
            return;
        }
        if (!broadcast.isEmpty() && !Prefs.isValidIpv4(broadcast)) {
            result(getString(R.string.err_broadcast), R.color.danger);
            return;
        }

        int languagePosition = spinnerLanguage.getSelectedItemPosition();
        String language = languagePosition == 1 ? "ru" : languagePosition == 2 ? "en" : "";
        prefs.setLanguage(language);
        prefs.save(host, port, token, mac, broadcast, discoveredName);
        Toast.makeText(this, R.string.saved, Toast.LENGTH_SHORT).show();
        finish();
    }

    private String normalizedHost() {
        String host = editHost.getText().toString().trim();
        host = host.replaceFirst("(?i)^https?://", "");
        int slash = host.indexOf('/');
        if (slash >= 0) host = host.substring(0, slash);
        if (host.matches("^[A-Za-z0-9.\\-]+:\\d{1,5}$")) {
            String[] parts = host.split(":");
            host = parts[0];
            editPort.setText(parts[1]);
        }
        return host;
    }

    private int parsePort() {
        try {
            int port = Integer.parseInt(editPort.getText().toString().trim());
            return port >= 1 && port <= 65535 ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private boolean isValidHost(String host) {
        return host != null && !host.isEmpty()
                && host.matches("[A-Za-z0-9.\\-]+")
                && !host.startsWith(".")
                && !host.endsWith(".");
    }

    private String extractMac(JSONObject data) {
        JSONArray macs = data.optJSONArray("macs");
        if (macs == null || macs.length() == 0) return "";
        JSONObject first = macs.optJSONObject(0);
        for (int i = 0; i < macs.length(); i++) {
            JSONObject item = macs.optJSONObject(i);
            if (item != null && item.optBoolean("primary")) {
                first = item;
                break;
            }
        }
        return first == null ? "" : first.optString("mac", "");
    }

    private String extractPrimaryIp(JSONObject data) {
        JSONArray macs = data.optJSONArray("macs");
        if (macs == null || macs.length() == 0) return "";
        JSONObject first = macs.optJSONObject(0);
        for (int i = 0; i < macs.length(); i++) {
            JSONObject item = macs.optJSONObject(i);
            if (item != null && item.optBoolean("primary")) {
                first = item;
                break;
            }
        }
        return first == null ? "" : first.optString("ip", "");
    }

    private String extractBroadcast(JSONObject data) {
        JSONArray broadcasts = data.optJSONArray("broadcasts");
        if (broadcasts != null && broadcasts.length() > 0) {
            return broadcasts.optString(0, "");
        }
        return "";
    }

    private void result(String text, int colorRes) {
        txtResult.setText(text);
        txtResult.setTextColor(getResources().getColor(colorRes));
    }
}
