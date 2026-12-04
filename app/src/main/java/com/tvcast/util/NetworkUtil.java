package com.tvcast.util;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

public final class NetworkUtil {

    private NetworkUtil() {}

    /** 获取本机局域网 IPv4 地址（优先 wlan0/eth0）。 */
    public static InetAddress getLocalIp() {
        try {
            List<NetworkInterface> ifaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            InetAddress fallback = null;
            for (NetworkInterface ni : ifaces) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName().toLowerCase();
                List<InetAddress> addrs = Collections.list(ni.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) {
                            return addr;
                        }
                        if (fallback == null) fallback = addr;
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    /** 获取 IP 的原始字节数组（用于 SSdp）。 */
    public static byte[] ipBytes(InetAddress addr) {
        return addr == null ? new byte[4] : addr.getAddress();
    }

    /** 获取组播锁（部分路由器/系统需要）。 */
    public static WifiManager.MulticastLock acquireMulticastLock(Context ctx) {
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return null;
        WifiManager.MulticastLock lock = wm.createMulticastLock("tvcast_ssdp");
        lock.setReferenceCounted(false);
        lock.acquire();
        return lock;
    }
}
