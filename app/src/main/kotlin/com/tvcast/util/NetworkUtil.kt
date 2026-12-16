package com.tvcast.util

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections

object NetworkUtil {

    /** 获取本机局域网 IPv4 地址（优先 wlan0/eth0）。 */
    fun getLocalIp(): InetAddress? {
        return try {
            val ifaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            var fallback: InetAddress? = null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val name = ni.name.lowercase()
                val addrs = Collections.list(ni.inetAddresses)
                for (addr in addrs) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) {
                            return addr
                        }
                        if (fallback == null) fallback = addr
                    }
                }
            }
            fallback
        } catch (e: Exception) {
            null
        }
    }

    /** 获取 IP 的原始字节数组（用于 SSdp）。 */
    fun ipBytes(addr: InetAddress?): ByteArray = addr?.address ?: ByteArray(4)

    /** 获取组播锁（部分路由器/系统需要）。 */
    fun acquireMulticastLock(ctx: Context): WifiManager.MulticastLock? {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return null
        val lock = wm.createMulticastLock("tvcast_ssdp")
        lock.setReferenceCounted(false)
        lock.acquire()
        return lock
    }
}
