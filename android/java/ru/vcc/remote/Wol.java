package ru.vcc.remote;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.LinkedHashSet;
import java.util.Set;

/** Отправка magic packet Wake-on-LAN. */
final class Wol {
    private Wol() {
    }

    static byte[] buildPacket(String mac) {
        String hex = mac == null ? "" : mac.replaceAll("[^0-9A-Fa-f]", "").toUpperCase();
        if (hex.length() != 12) {
            throw new IllegalArgumentException("Неверный MAC-адрес");
        }
        byte[] macBytes = new byte[6];
        for (int i = 0; i < 6; i++) {
            macBytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        byte[] packet = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) packet[i] = (byte) 0xFF;
        for (int repeat = 0; repeat < 16; repeat++) {
            System.arraycopy(macBytes, 0, packet, 6 + repeat * 6, 6);
        }
        return packet;
    }

    static void send(String mac, String ip, String broadcastOverride) throws Exception {
        byte[] packet = buildPacket(mac);

        Set<String> targets = new LinkedHashSet<>();
        targets.add("255.255.255.255");
        if (broadcastOverride != null && !broadcastOverride.trim().isEmpty()) {
            targets.add(broadcastOverride.trim());
        } else if (Prefs.isValidIpv4(ip)) {
            targets.add(subnetBroadcast24(ip));
        }
        if (Prefs.isValidIpv4(ip)) {
            targets.add(ip);
        }

        DatagramSocket socket = new DatagramSocket();
        Exception lastError = null;
        int sent = 0;
        try {
            socket.setBroadcast(true);
            for (String target : targets) {
                try {
                    InetAddress address = InetAddress.getByName(target);
                    for (int port : new int[]{9, 7}) {
                        socket.send(new DatagramPacket(packet, packet.length, address, port));
                        sent++;
                    }
                } catch (Exception e) {
                    lastError = e;
                }
            }
        } finally {
            socket.close();
        }
        if (sent == 0 && lastError != null) {
            throw lastError;
        }
    }

    static String subnetBroadcast24(String ip) {
        if (!Prefs.isValidIpv4(ip)) return "255.255.255.255";
        String[] parts = ip.split("\\.");
        return parts[0] + "." + parts[1] + "." + parts[2] + ".255";
    }
}
