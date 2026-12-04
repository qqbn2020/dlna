package com.tvcast.dlna;

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * SSDP 组播服务：
 * 1. 监听 239.255.255.250:1900 的 M-SEARCH 并应答（让手机 App 能"搜到"这台电视）；
 * 2. 周期性发送 ssdp:alive NOTIFY（兜底发现）；
 * 3. 关闭时发送 ssdp:byebye。
 */
public final class SsdpServer extends Thread {

    private static final String TAG = "SsdpServer";
    public static final String SSDP_ADDR = "239.255.255.250";
    public static final int SSDP_PORT = 1900;
    private static final int MAX_AGE = 1800;

    private volatile boolean running = true;
    private MulticastSocket socket;
    private final String locationBase; // http://ip:port
    private final String udn;
    private ScheduledExecutorService aliveTimer;

    public SsdpServer(String locationBase, String udn) {
        super("SsdpServer");
        setDaemon(true);
        this.locationBase = locationBase;
        this.udn = udn;
    }

    @Override
    public void run() {
        try {
            socket = new MulticastSocket(new InetSocketAddress(SSDP_PORT));
            socket.setReuseAddress(true);
            socket.setTimeToLive(4);
            InetAddress group = InetAddress.getByName(SSDP_ADDR);
            socket.joinGroup(group);
        } catch (IOException e) {
            Log.e(TAG, "SSDP 启动失败（1900 端口占用或无网络权限）", e);
            return;
        }

        startAliveTimer();

        byte[] buf = new byte[2048];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String msg = new String(packet.getData(), packet.getOffset(), packet.getLength());
                if (msg.startsWith("M-SEARCH")) {
                    handleSearch(msg, packet.getAddress(), packet.getPort());
                }
            } catch (IOException e) {
                if (running) Log.w(TAG, "SSDP 接收异常", e);
            }
        }
    }

    private void handleSearch(String msg, InetAddress addr, int port) {
        String st = extractHeader(msg, "ST");
        if (st == null) return;
        st = st.trim();

        String[][] targets = {
                {"ssdp:all", null},
                {"upnp:rootdevice", "upnp:rootdevice"},
                {"uuid:" + udn.replace("uuid:", ""), udn},
                {"urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1"},
                {"urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1"},
                {"urn:schemas-upnp-org:service:RenderingControl:1", "urn:schemas-upnp-org:service:RenderingControl:1"},
                {"urn:schemas-upnp-org:service:ConnectionManager:1", "urn:schemas-upnp-org:service:ConnectionManager:1"},
        };

        for (String[] t : targets) {
            if (!t[0].equalsIgnoreCase(st)) continue;
            if ("ssdp:all".equalsIgnoreCase(st)) {
                // 应答所有 ST
                respond(addr, port, "upnp:rootdevice", "upnp:rootdevice");
                respond(addr, port, udn, udn);
                respond(addr, port, "urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1");
                respond(addr, port, "urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1");
                respond(addr, port, "urn:schemas-upnp-org:service:RenderingControl:1", "urn:schemas-upnp-org:service:RenderingControl:1");
                respond(addr, port, "urn:schemas-upnp-org:service:ConnectionManager:1", "urn:schemas-upnp-org:service:ConnectionManager:1");
            } else {
                respond(addr, port, st, t[1]);
            }
            // M-SEARCH 通常只对一个 ST 应答
            if (!"ssdp:all".equalsIgnoreCase(st)) break;
        }
    }

    private void respond(InetAddress addr, int port, String st, String usn) {
        String resp = "HTTP/1.1 200 OK\r\n"
                + "CACHE-CONTROL: max-age=" + MAX_AGE + "\r\n"
                + "EXT:\r\n"
                + "LOCATION: " + locationBase + "/description.xml\r\n"
                + "SERVER: Android UPnP/1.0 TVCast/1.0\r\n"
                + "ST: " + st + "\r\n"
                + "USN: " + udn + (st.equals(udn) ? "" : "::" + st) + "\r\n"
                + "\r\n";
        send(resp.getBytes(), addr, port);
    }

    private void sendAlive() {
        String base = "NOTIFY * HTTP/1.1\r\n"
                + "HOST: " + SSDP_ADDR + ":" + SSDP_PORT + "\r\n"
                + "CACHE-CONTROL: max-age=" + MAX_AGE + "\r\n"
                + "LOCATION: " + locationBase + "/description.xml\r\n"
                + "NTS: ssdp:alive\r\n"
                + "SERVER: Android UPnP/1.0 TVCast/1.0\r\n";
        String[][] pairs = {
                {"upnp:rootdevice", "upnp:rootdevice"},
                {udn, udn},
                {"urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1"},
                {"urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1"},
                {"urn:schemas-upnp-org:service:RenderingControl:1", "urn:schemas-upnp-org:service:RenderingControl:1"},
                {"urn:schemas-upnp-org:service:ConnectionManager:1", "urn:schemas-upnp-org:service:ConnectionManager:1"},
        };
        for (String[] p : pairs) {
            String usn = p[1].equals(udn) ? udn : (udn + "::" + p[1]);
            String msg = base + "NT: " + p[0] + "\r\nUSN: " + usn + "\r\n\r\n";
            try {
                send(msg.getBytes(), InetAddress.getByName(SSDP_ADDR), SSDP_PORT);
            } catch (IOException ignored) {}
        }
    }

    private void sendByebye() {
        String[][] pairs = {
                {"upnp:rootdevice", "upnp:rootdevice"},
                {udn, udn},
                {"urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:MediaRenderer:1"},
                {"urn:schemas-upnp-org:service:AVTransport:1", "urn:schemas-upnp-org:service:AVTransport:1"},
        };
        for (String[] p : pairs) {
            String usn = p[1].equals(udn) ? udn : (udn + "::" + p[1]);
            String msg = "NOTIFY * HTTP/1.1\r\n"
                    + "HOST: " + SSDP_ADDR + ":" + SSDP_PORT + "\r\n"
                    + "NT: " + p[0] + "\r\n"
                    + "NTS: ssdp:byebye\r\n"
                    + "USN: " + usn + "\r\n\r\n";
            try {
                send(msg.getBytes(), InetAddress.getByName(SSDP_ADDR), SSDP_PORT);
            } catch (IOException ignored) {}
        }
    }

    private void send(byte[] data, InetAddress addr, int port) {
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.bind(null);
            DatagramPacket p = new DatagramPacket(data, data.length, addr, port);
            s.send(p);
            s.close();
        } catch (IOException e) {
            Log.w(TAG, "SSDP 发送失败", e);
        }
    }

    private void startAliveTimer() {
        aliveTimer = Executors.newSingleThreadScheduledExecutor();
        // 启动时连发 3 次，之后每 600s 一次（MAX_AGE=1800 有三倍冗余）
        for (int i = 0; i < 3; i++) {
            aliveTimer.execute(this::sendAlive);
        }
        aliveTimer.scheduleWithFixedDelay(this::sendAlive, 300, 600, TimeUnit.SECONDS);
    }

    private static String extractHeader(String msg, String name) {
        for (String line : msg.split("\r\n|\n")) {
            int idx = line.indexOf(':');
            if (idx > 0 && line.substring(0, idx).trim().equalsIgnoreCase(name)) {
                return line.substring(idx + 1);
            }
        }
        return null;
    }

    /** 停止服务并发送 byebye。 */
    public void shutdown() {
        running = false;
        try {
            if (aliveTimer != null) aliveTimer.shutdownNow();
            sendByebye();
            if (socket != null) socket.close();
        } catch (Exception ignored) {}
    }
}
