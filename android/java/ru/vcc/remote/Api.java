package ru.vcc.remote;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Минимальный HTTP-клиент для API агента VCC. */
final class Api {
    static final class ApiError extends Exception {
        final int code;

        ApiError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private Api() {
    }

    static JSONObject status(Prefs prefs) throws ApiError {
        return status(prefs.baseUrl(), prefs.token());
    }

    static JSONObject status(String baseUrl, String token) throws ApiError {
        return request(baseUrl, token, "GET", "/api/status", null);
    }

    static JSONObject power(Prefs prefs, String action) throws ApiError {
        return power(prefs.baseUrl(), prefs.token(), action);
    }

    static byte[] screenshot(Prefs prefs) throws ApiError {
        return requestBytes(prefs.baseUrl(), prefs.token(), "/api/screenshot");
    }

    static JSONObject power(String baseUrl, String token, String action) throws ApiError {
        JSONObject body = new JSONObject();
        try {
            body.put("action", action);
        } catch (Exception ignored) {
            // org.json.put(String, Object) не бросает исключений для строки
        }
        return request(baseUrl, token, "POST", "/api/power", body.toString());
    }

    private static JSONObject request(String baseUrl, String token, String method,
                                      String path, String body) throws ApiError {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(baseUrl + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(5000);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("X-VCC-Token", token);

            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = connection.getOutputStream();
                try {
                    os.write(bytes);
                } finally {
                    os.close();
                }
            }

            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream();
            String text = readAll(stream);
            JSONObject json = null;
            if (text != null && !text.isEmpty()) {
                try {
                    json = new JSONObject(text);
                } catch (Exception ignored) {
                    json = null;
                }
            }

            if (code == 401) {
                throw new ApiError(401, "Неверный код доступа");
            }
            if (code == 429) {
                throw new ApiError(429, "Слишком много попыток. Подождите минуту.");
            }
            if (code < 200 || code >= 300) {
                String message = json != null ? json.optString("error", "") : "";
                if (message.isEmpty()) message = "Агент ответил ошибкой " + code;
                throw new ApiError(code, message);
            }
            if (json == null) {
                throw new ApiError(code, "Некорректный ответ агента");
            }
            if (!json.optBoolean("ok", false)) {
                throw new ApiError(code, json.optString("error", "Команда не выполнена"));
            }
            return json;
        } catch (ApiError e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiError(0, "Агент не отвечает. Проверьте, что ПК включён.");
        } catch (Exception e) {
            throw new ApiError(0, "Нет связи с агентом VCC");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static byte[] requestBytes(String baseUrl, String token, String path) throws ApiError {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(baseUrl + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(20000);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "image/jpeg");
            connection.setRequestProperty("X-VCC-Token", token);

            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                String message = "";
                try {
                    String text = readAll(connection.getErrorStream());
                    if (text != null && !text.isEmpty()) {
                        JSONObject json = new JSONObject(text);
                        message = json.optString("error", "");
                    }
                } catch (Exception ignored) {
                    message = "";
                }
                throw new ApiError(code, message);
            }

            String type = connection.getContentType();
            if (type == null || !type.toLowerCase(Locale.US).startsWith("image/")) {
                throw new ApiError(0, "bad content type");
            }

            InputStream stream = connection.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int read;
                int total = 0;
                while ((read = stream.read(buffer)) > 0) {
                    total += read;
                    if (total > 12 * 1024 * 1024) {
                        throw new ApiError(0, "image too large");
                    }
                    out.write(buffer, 0, read);
                }
                return out.toByteArray();
            } finally {
                stream.close();
            }
        } catch (ApiError e) {
            throw e;
        } catch (SocketTimeoutException e) {
            throw new ApiError(0, "timeout");
        } catch (Exception e) {
            throw new ApiError(0, "network");
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static String message(Context context, ApiError error) {
        if (error == null) return "";
        switch (error.code) {
            case 0:
                return context.getString(R.string.err_network);
            case 400:
                return context.getString(R.string.err_bad_request);
            case 401:
                return context.getString(R.string.err_auth);
            case 403:
                return context.getString(R.string.err_forbidden);
            case 404:
                return context.getString(R.string.err_not_found);
            case 409:
                return context.getString(R.string.err_conflict);
            case 429:
                return context.getString(R.string.err_rate);
            default:
                if (error.code >= 500) {
                    return context.getString(R.string.err_server);
                }
                return context.getString(R.string.err_unknown);
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = stream.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        stream.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
