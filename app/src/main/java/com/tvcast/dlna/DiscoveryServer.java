package com.tvcast.dlna;

import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;

/**
 * UDP 自动发现应答服务（端口 49411）。
 * 手机端配套 App 广播 "TVCAST_DISCOVER"，本服务回 JSON：
 * {"name":"设备名","ip":"192.168.1.5","port":"49152"}
 * 让手机端免手输电视 IP。
 */
public final class DiscoveryServer extends Thread {

    private static final String TAG = "DiscoveryServer";
    public static final int PORT = 49411;
    public static final String QUERY = "TVCAST_DISCOVER";

    private volatile boolean running = true;
    private DatagramSocket socket;
    private final String name;
    private final String ip;
    private final String httpPort;

    public DiscoveryServer(String name, String ip, String httpPort) {
        super("DiscoveryServer");
        setDaemon(true);
        this.name = name == null ? "TVCast" : name;
        this.ip = ip == null ? "" : ip;
        this.httpPort = httpPort == null ? "" : httpPort;
    }

    @Override
    public void run() {
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new java.net.InetSocketAddress(PORT));
            socket.setSoTimeout(5000);
        } catch (IOException e) {
            Log.e(TAG, "发现服务端口监听失败: " + e.getMessage());
            return;
        }

        byte[] buf = new byte[512];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String msg = new String(packet.getData(), packet.getOffset(), packet.getLength()).trim();
                if (msg.startsWith(QUERY)) {
                    String reply = "{\"name\":\"" + UpnpXml.escape(name)
                            + "\",\"ip\":\"" + ip
                            + "\",\"port\":\"" + httpPort + "\"}";
                    byte[] data = reply.getBytes("UTF-8");
                    DatagramPacket resp = new DatagramPacket(
                            data, data.length, packet.getAddress(), packet.getPort());
                    socket.send(resp);
                    Log.d(TAG, "应答发现请求: " + packet.getAddress().getHostAddress());
                }
            } catch (SocketTimeoutException e) {
                // 超时继续
            } catch (IOException e) {
                if (running) Log.w(TAG, "发现服务异常", e);
            }
        }
    }

    public void shutdown() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {}
    }
}
