package com.tvcast.phone;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 电视自动发现客户端：向局域网广播 UDP 探测，收集 TVCast 设备应答。
 * 应答格式（TV 端 DiscoveryServer）：{"name":"..","ip":"..","port":".."}
 */
public final class DiscoverClient {

    public static final int PORT = 49411;
    private static final String QUERY = "TVCAST_DISCOVER";

    public static class Device {
        public final String name;
        public final String ip;
        public final String port;
        Device(String name, String ip, String port) { this.name = name; this.ip = ip; this.port = port; }
    }

    private DiscoverClient() {}

    /** 阻塞式发现（调用方放子线程），约 2.5 秒。 */
    public static List<Device> discover(int timeoutMs) {
        List<Device> devices = new ArrayList<>();
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            socket.setSoTimeout(250);
            byte[] query = QUERY.getBytes("UTF-8");
            // 广播 255.255.255.255 及通用子网广播
            InetAddress broadcast = InetAddress.getByName("255.255.255.255");
            for (int i = 0; i < 3; i++) {
                socket.send(new DatagramPacket(query, query.length, broadcast, PORT));
            }

            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[1024];
            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    socket.receive(packet);
                    String msg = new String(packet.getData(), packet.getOffset(), packet.getLength()).trim();
                    Device d = parse(msg, packet.getAddress().getHostAddress());
                    if (d != null && !contains(devices, d)) devices.add(d);
                } catch (SocketTimeoutException ignored) {}
            }
        } catch (Exception ignored) {
        } finally {
            if (socket != null) socket.close();
        }
        return devices;
    }

    private static Device parse(String json, String fallbackIp) {
        if (json == null || !json.contains("\"ip\"")) return null;
        String name = str(json, "name");
        String ip = str(json, "ip");
        String port = str(json, "port");
        if (ip == null || ip.isEmpty()) ip = fallbackIp;
        return new Device(name == null || name.isEmpty() ? "TVCast" : name, ip, port == null ? "" : port);
    }

    private static String str(String json, String key) {
        Matcher m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static boolean contains(List<Device> list, Device d) {
        for (Device x : list) if (x.ip.equals(d.ip)) return true;
        return false;
    }
}
