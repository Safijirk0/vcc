package ru.vcc.remote;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/** Автопоиск агента VCC в локальной сети по UDP broadcast. */
final class Discovery {
    static final int PORT = 8766;

    static final class Result {
        String ip = "";
        String name = "";
        int port = 8765;
    }

    private Discovery() {
    }

    static Result find(int timeoutMs) {
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(300);
            byte[] request = "VCC_DISCOVER_V1".getBytes(StandardCharsets.US_ASCII);
            socket.send(new DatagramPacket(request, request.length,
                    InetAddress.getByName("255.255.255.255"), PORT));

            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buffer = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket response = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(response);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                String text = new String(response.getData(), 0, response.getLength(),
                        StandardCharsets.UTF_8);
                try {
                    JSONObject json = new JSONObject(text);
                    if (!"VCC".equals(json.optString("app"))) continue;
                    Result result = new Result();
                    result.ip = response.getAddress().getHostAddress();
                    result.name = json.optString("name", "");
                    result.port = json.optInt("port", 8765);
                    return result;
                } catch (Exception ignored) {
                    // не наш пакет
                }
            }
        } catch (Exception ignored) {
            // сеть недоступна или broadcast запрещён
        } finally {
            if (socket != null) socket.close();
        }
        return null;
    }
}
