package com.tvcast.dlna

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.tvcast.airplay.AirplayServer
import com.tvcast.cast.CastServer
import com.tvcast.miracast.MiracastServer
import com.tvcast.mirror.MirrorActivity
import com.tvcast.mirror.MirrorServer
import com.tvcast.player.PlayerManager
import com.tvcast.ui.ImageActivity
import com.tvcast.ui.MainActivity
import com.tvcast.ui.PlayerActivity
import com.tvcast.util.NetworkUtil
import com.tvcast.util.Settings
import com.tvcast.util.TvLog
import java.net.InetAddress
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 投屏前台服务：保活 SSDP 发现 + UPnP HTTP 服务器 + 播放器。
 * 收到新投屏请求时自动拉起全屏播放页。
 */
class DlnaService : Service() {

    private var httpServer: UpnpHttpServer? = null
    private var ssdpServer: SsdpServer? = null
    private var airplayServer: AirplayServer? = null
    private var miracastServer: MiracastServer? = null
    private var castServer: CastServer? = null
    private var discoveryServer: DiscoveryServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var started = false

    @Volatile
    private var currentIpStr = ""
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val startupExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private val mirrorListener = object : MirrorServer.Listener {
        override fun onSessionStart(width: Int, height: Int) {
            val intent = Intent(this@DlnaService, MirrorActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
        }

        override fun onSessionEnd() {}
    }

    private val playerListener = object : PlayerManager.Listener {
        override fun onTransportStateChanged(state: String, title: String) {
            updateNotification(state, title)
        }

        override fun onLaunchPlayback() {
            val intent = Intent(this@DlnaService, PlayerActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
        }

        override fun onLaunchImage() {
            val intent = Intent(this@DlnaService, ImageActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(intent)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        PlayerManager.get().init(application)
        PlayerManager.get().addListener(playerListener)
        // 镜像服务：监听 TCP 49410 并在会话开始时拉起镜像页
        MirrorServer.get().setListener(mirrorListener)
        MirrorServer.get().start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundWithNotification()
        isRunning = true
        if (!started) {
            // 网络服务器启动必须在子线程：ServerSocket 绑定/JmDNS 在主线程会触发 NetworkOnMainThreadException
            startupExecutor.execute {
                // 等待局域网 IP 就绪（开机自启时网络可能晚几秒才通），最多等 5 分钟
                var ip: InetAddress? = null
                var attempts = 0
                while (attempts < 60) {
                    ip = NetworkUtil.getLocalIp()
                    if (ip != null) break
                    attempts++
                    try {
                        Thread.sleep(5000)
                    } catch (e: InterruptedException) {
                        return@execute
                    }
                }
                if (ip == null) {
                    TvLog.e(TAG, "无可用局域网 IP，投屏服务未启动")
                    stopSelf()
                    return@execute
                }
                try {
                    startCast(ip)
                    started = true
                    registerNetworkWatcher()
                } catch (e: Exception) {
                    TvLog.e(TAG, "投屏服务启动失败", e)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    @Throws(Exception::class)
    private fun startCast(ip: InetAddress) {
        val deviceName = Settings.getDeviceName(this)
        val udn = Settings.getUdn(this)
        val ipStr = ip.hostAddress ?: ""

        // HTTP 端口从 49152 起尝试绑定，避免"先探测后绑定"的竞态
        val http = startHttpServer()
        httpServer = http
        val locationBase = "http://$ipStr:${http.port}"
        currentIpStr = ipStr
        EventSubscribers.get().setLocationBase(locationBase)

        val ssdp = SsdpServer(locationBase, udn)
        ssdp.start()
        ssdpServer = ssdp

        // AirPlay 基础接收（实验性）：失败不影响 DLNA 主链路
        try {
            val airplay = AirplayServer(this)
            airplay.start()
            airplayServer = airplay
        } catch (e: Exception) {
            TvLog.w(TAG, "AirPlay 服务启动失败（端口占用或 mDNS 异常）", e)
            airplayServer = null
        }

        // Miracast WFD Sink（实验性，需 root/系统权限广播 WFD IE）：失败不影响主链路
        try {
            if (miracastServer == null) miracastServer = MiracastServer(this)
            miracastServer?.start()
        } catch (e: Exception) {
            TvLog.w(TAG, "Miracast 服务启动失败", e)
        }

        // Google Cast 基础接收（实验性）：失败不影响主链路
        try {
            if (castServer == null) castServer = CastServer(this)
            castServer?.start()
        } catch (e: Exception) {
            TvLog.w(TAG, "Google Cast 服务启动失败", e)
            castServer = null
        }

        multicastLock = NetworkUtil.acquireMulticastLock(this)
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        if (pm != null) {
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvcast:stream")
            lock.acquire(WAKELOCK_TIMEOUT_MS)
            wakeLock = lock
        }

        // UDP 自动发现应答（手机端配套 App 免手输 IP）
        val discovery = DiscoveryServer(deviceName, ipStr, http.port.toString())
        discovery.start()
        discoveryServer = discovery

        TvLog.i(TAG, "投屏服务已启动: $deviceName @$locationBase UDN=$udn")
    }

    /** 逐个端口尝试绑定，返回已启动的 HTTP 服务器。 */
    @Throws(Exception::class)
    private fun startHttpServer(): UpnpHttpServer {
        var lastError: Exception? = null
        for (p in HTTP_PORT_BASE until HTTP_PORT_BASE + PORT_RETRY_COUNT) {
            val http = UpnpHttpServer(this, p)
            try {
                http.start()
                return http
            } catch (e: Exception) {
                http.shutdown() // 回收该实例的线程池
                lastError = e
                TvLog.w(TAG, "端口 $p 不可用，尝试下一个")
            }
        }
        throw lastError ?: Exception("无可用 HTTP 端口")
    }

    /** 监听网络变化：IP 变化（换 Wi-Fi/网线插拔）后自动重建服务器并重新广播。 */
    private fun registerNetworkWatcher() {
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    checkIpChange()
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    checkIpChange()
                }
            }
            netCallback = cb
            cm.registerNetworkCallback(request, cb)
        } catch (e: Exception) {
            TvLog.w(TAG, "网络监听注册失败", e)
        }
    }

    /** 单线程 executor 上检查 IP 是否变化，变了就完整重建所有协议服务。 */
    private fun checkIpChange() {
        if (!started) return
        startupExecutor.execute {
            val newIp = NetworkUtil.getLocalIp() ?: return@execute
            val newIpStr = newIp.hostAddress ?: return@execute
            if (newIpStr == currentIpStr) return@execute
            TvLog.i(TAG, "检测到 IP 变化: $currentIpStr -> $newIpStr，重启投屏服务")
            try {
                stopCastServers()
                startCast(newIp)
                EventSubscribers.get().purgeExpired()
            } catch (e: Exception) {
                TvLog.e(TAG, "网络变化后重启失败", e)
            }
        }
    }

    /**
     * 关闭全部协议服务并清空引用：Miracast/Cast 的 shutdown 会终止其内部线程池，
     * 必须置 null 让 startCast 重新构造，否则 IP 变化后它们会停留在旧地址。
     */
    private fun stopCastServers() {
        ssdpServer?.shutdown(); ssdpServer = null
        httpServer?.shutdown(); httpServer = null
        airplayServer?.shutdown(); airplayServer = null
        miracastServer?.shutdown(); miracastServer = null
        castServer?.shutdown(); castServer = null
        discoveryServer?.shutdown(); discoveryServer = null
        multicastLock?.let { try { it.release() } catch (ignored: Exception) {} }
        multicastLock = null
        wakeLock?.let { try { it.release() } catch (ignored: Exception) {} }
        wakeLock = null
    }

    override fun onDestroy() {
        started = false
        isRunning = false
        PlayerManager.get().removeListener(playerListener)
        netCallback?.let { cb ->
            try {
                val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            } catch (ignored: Exception) {
            }
            netCallback = null
        }
        stopCastServers()
        MirrorServer.get().setListener(null)
        MirrorServer.get().shutdown()
        startupExecutor.shutdownNow()
        TvLog.i(TAG, "投屏服务已停止")
        super.onDestroy()
    }

    // ---------------- notification ----------------

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
        startForegroundCompat(buildNotification("运行中", Settings.getDeviceName(this)))
    }

    private fun updateNotification(state: String, title: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val text = when (state) {
            "PLAYING" -> "正在播放: " + (if (title.isEmpty()) "投屏内容" else title)
            "PAUSED_PLAYBACK" -> "已暂停: " + (if (title.isEmpty()) "投屏内容" else title)
            "STOPPED" -> "待机中，等待手机投屏…"
            else -> "运行中"
        }
        nm.notify(NOTIFICATION_ID, buildNotification(text, Settings.getDeviceName(this)))
    }

    private fun buildNotification(text: String, deviceName: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else Notification.Builder(this)
        b.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(deviceName)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
        return b.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "DlnaService"
        private const val CHANNEL_ID = "tvcast_cast"
        private const val NOTIFICATION_ID = 1001
        private const val HTTP_PORT_BASE = 49152
        private const val PORT_RETRY_COUNT = 64
        private const val WAKELOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L

        /** 服务运行状态，替代已弃用的 ActivityManager.getRunningServices。 */
        @Volatile
        @JvmStatic
        var isRunning = false
    }
}
