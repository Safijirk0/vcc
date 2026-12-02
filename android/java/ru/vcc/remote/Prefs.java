package ru.vcc.remote;

import android.content.Context;
import android.content.SharedPreferences;

/** Настройки подключения к агенту VCC. */
final class Prefs {
    private static final String FILE = "vcc";
    private final SharedPreferences sp;

    Prefs(Context context) {
        Context app = context.getApplicationContext();
        sp = (app != null ? app : context).getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    String host() {
        return sp.getString("host", "").trim();
    }

    int port() {
        return sp.getInt("port", 8765);
    }

    String token() {
        return sp.getString("token", "").trim().toUpperCase();
    }

    String mac() {
        return sp.getString("mac", "").trim().toUpperCase();
    }

    String broadcast() {
        return sp.getString("broadcast", "").trim();
    }

    String displayName() {
        return sp.getString("name", "").trim();
    }

    String language() {
        return sp.getString("language", "").trim();
    }

    void setLanguage(String language) {
        sp.edit().putString("language", language == null ? "" : language.trim()).apply();
    }

    void save(String host, int port, String token, String mac, String broadcast, String name) {
        sp.edit()
                .putString("host", host.trim())
                .putInt("port", port)
                .putString("token", token.trim().toUpperCase())
                .putString("mac", mac.trim().toUpperCase())
                .putString("broadcast", broadcast.trim())
                .putString("name", name.trim())
                .apply();
    }

    boolean isConfigured() {
        return !host().isEmpty() && !token().isEmpty();
    }

    String baseUrl() {
        return "http://" + host() + ":" + port();
    }

    static String normalizeMac(String raw) {
        String hex = raw == null ? "" : raw.replaceAll("[^0-9A-Fa-f]", "").toUpperCase();
        if (hex.length() != 12) {
            return raw == null ? "" : raw.trim().toUpperCase();
        }
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 12; i += 2) {
            if (i > 0) sb.append(':');
            sb.append(hex, i, i + 2);
        }
        return sb.toString();
    }

    static boolean isValidMac(String mac) {
        return mac != null && mac.matches("^([0-9A-F]{2}:){5}[0-9A-F]{2}$");
    }

    static boolean isValidIpv4(String value) {
        if (value == null || !value.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) return false;
        String[] parts = value.split("\\.");
        for (String part : parts) {
            try {
                int n = Integer.parseInt(part);
                if (n < 0 || n > 255) return false;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }
}
