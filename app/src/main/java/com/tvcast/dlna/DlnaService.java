package com.tvcast.dlna;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.tvcast.R;
import com.tvcast.player.PlayerManager;
import com.tvcast.ui.MainActivity;
import com.tvcast.ui.PlayerActivity;
import com.tvcast.util.NetworkUtil;
import com.tvcast.util.Settings;

import java.net.InetAddress;

/**
 * 投屏前台服务：保活 SSDP 发现 + UPnP HTTP 服务器 + 播放器。
 * 收到新投屏请求时自动拉起全屏播放页。
 */
public class DlnaService extends Service {

    private static final String TAG = "DlnaService";
    private static final String CHANNEL_ID = "tvcast_cast";
    private static final int NOTIFICATION_ID = 1001;
    private static final int HTTP_PORT_BASE = 49152;

    private UpnpHttpServer httpServer;
    private SsdpServer ssdpServer;
    private com.tvcast.mirror.MirrorServer mirrorServer;
    private com.tvcast.airplay.AirplayServer airplayServer;
    private com.tvcast.miracast.MiracastServer miracastServer;
    private com.tvcast.cast.CastServer castServer;
    private DiscoveryServer discoveryServer;
    private android.net.wifi.WifiManager.MulticastLock multicastLock;
    private android.os.PowerManager.WakeLock wakeLock;
    private volatile boolean started = false;
    private volatile String currentIpStr = "";
    private android.net.ConnectivityManager.NetworkCallback netCallback;
    private final java.util.concurrent.ExecutorService startupExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private final com.tvcast.mirror.MirrorServer.Listener mirrorListener = new com.tvcast.mirror.MirrorServer.Listener() {
        @Override
        public void onSessionStart(int width, int height) {
            Intent intent = new Intent(DlnaService.this, com.tvcast.mirror.MirrorActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        }

        @Override
        public void onSessionEnd() { }
    };

    private final PlayerManager.Listener playerListener = new PlayerManager.Listener() {
        @Override
        public void onTransportStateChanged(String state, String title) {
            updateNotification(state, title);
        }

        @Override
        public void onLaunchPlayback() {
            Intent intent = new Intent(DlnaService.this, PlayerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        }

        @Override
        public void onLaunchImage() {
            Intent intent = new Intent(DlnaService.this, com.tvcast.ui.ImageActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        }
    };

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        PlayerManager.get().init(getApplication());
        PlayerManager.get().addListener(playerListener);
        // 镜像服务：监听 TCP 49410 并在会话开始时拉起镜像页
        com.tvcast.mirror.MirrorServer.get().setListener(mirrorListener);
        com.tvcast.mirror.MirrorServer.get().start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundWithNotification();
        if (!started) {
            // 网络服务器启动必须在子线程：ServerSocket 绑定/JmDNS 在主线程会触发 NetworkOnMainThreadException
            startupExecutor.execute(() -> {
                // 等待局域网 IP 就绪（开机自启时网络可能晚几秒才通），最多等 5 分钟
                InetAddress ip = null;
                int attempts = 0;
                while (attempts < 60) {
                    ip = NetworkUtil.getLocalIp();
                    if (ip != null) break;
                    attempts++;
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (ip == null) {
                    Log.e(TAG, "无可用局域网 IP，投屏服务未启动");
                    stopSelf();
                    return;
                }
                try {
                    startCast(ip);
                    started = true;
                    registerNetworkWatcher();
                } catch (Exception e) {
                    Log.e(TAG, "投屏服务启动失败", e);
                    stopSelf();
                }
            });
        }
        return START_STICKY;
    }

    private void startCast(InetAddress ip) throws Exception {
        String deviceName = Settings.getDeviceName(this);
        String udn = Settings.getUdn(this);
        String ipStr = ip.getHostAddress();

        // HTTP 端口：从 49152 起寻找空闲端口
        int port = findFreePort();
        String locationBase = "http://" + ipStr + ":" + port;
        currentIpStr = ipStr;

        httpServer = new UpnpHttpServer(this, port);
        httpServer.start();
        EventSubscribers.get().setLocationBase(locationBase);

        ssdpServer = new SsdpServer(locationBase, udn);
        ssdpServer.start();

        // AirPlay 基础接收（实验性）：失败不影响 DLNA 主链路
        try {
            airplayServer = new com.tvcast.airplay.AirplayServer(this);
            airplayServer.start();
        } catch (Exception e) {
            Log.w(TAG, "AirPlay 服务启动失败（端口占用或 mDNS 异常）", e);
            airplayServer = null;
        }

        // Miracast WFD Sink（实验性，需 root/系统权限广播 WFD IE）：失败不影响主链路
        try {
            if (miracastServer == null) miracastServer = new com.tvcast.miracast.MiracastServer(this);
            miracastServer.start();
        } catch (Exception e) {
            Log.w(TAG, "Miracast 服务启动失败", e);
        }

        // Google Cast 基础接收（实验性）：失败不影响主链路
        try {
            if (castServer == null) castServer = new com.tvcast.cast.CastServer(this);
            castServer.start();
        } catch (Exception e) {
            Log.w(TAG, "Google Cast 服务启动失败", e);
            castServer = null;
        }

        multicastLock = NetworkUtil.acquireMulticastLock(this);
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "tvcast:stream");
            wakeLock.acquire();
        }

        // UDP 自动发现应答（手机端配套 App 免手输 IP）
        if (discoveryServer != null) discoveryServer.shutdown();
        discoveryServer = new DiscoveryServer(deviceName, ipStr, String.valueOf(port));
        discoveryServer.start();

        Log.i(TAG, "投屏服务已启动: " + deviceName + " @" + locationBase + " UDN=" + udn);
    }

    /** 监听网络变化：IP 变化（换 Wi-Fi/网线插拔）后自动重建服务器并重新广播。 */
    private void registerNetworkWatcher() {
        try {
            android.net.ConnectivityManager cm =
                    (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return;
            android.net.NetworkRequest request = new android.net.NetworkRequest.Builder()
                    .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            netCallback = new android.net.ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(android.net.Network network) {
                    checkIpChange();
                }

                @Override
                public void onCapabilitiesChanged(android.net.Network network,
                                                  android.net.NetworkCapabilities capabilities) {
                    checkIpChange();
                }
            };
            cm.registerNetworkCallback(request, netCallback);
        } catch (Exception e) {
            Log.w(TAG, "网络监听注册失败", e);
        }
    }

    /** 单线程 executor 上检查 IP 是否变化，变了就重启服务器。 */
    private void checkIpChange() {
        if (!started) return;
        startupExecutor.execute(() -> {
            InetAddress newIp = NetworkUtil.getLocalIp();
            if (newIp == null) return;
            String newIpStr = newIp.getHostAddress();
            if (newIpStr.equals(currentIpStr)) return;
            Log.i(TAG, "检测到 IP 变化: " + currentIpStr + " -> " + newIpStr + "，重启投屏服务");
            try {
                if (ssdpServer != null) ssdpServer.shutdown();
                if (httpServer != null) httpServer.shutdown();
                if (airplayServer != null) airplayServer.shutdown();
                if (discoveryServer != null) discoveryServer.shutdown();
                startCast(newIp);
                EventSubscribers.get().purgeExpired();
            } catch (Exception e) {
                Log.e(TAG, "网络变化后重启失败", e);
            }
        });
    }

    private int findFreePort() {
        for (int p = HTTP_PORT_BASE; p < HTTP_PORT_BASE + 64; p++) {
            try (java.net.ServerSocket probe = new java.net.ServerSocket(p)) {
                return p;
            } catch (Exception ignored) {}
        }
        return HTTP_PORT_BASE;
    }

    @Override
    public void onDestroy() {
        started = false;
        PlayerManager.get().removeListener(playerListener);
        if (netCallback != null) {
            try {
                android.net.ConnectivityManager cm =
                        (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(netCallback);
            } catch (Exception ignored) {}
            netCallback = null;
        }
        if (ssdpServer != null) ssdpServer.shutdown();
        if (httpServer != null) httpServer.shutdown();
        if (airplayServer != null) airplayServer.shutdown();
        if (miracastServer != null) miracastServer.shutdown();
        if (castServer != null) castServer.shutdown();
        if (discoveryServer != null) discoveryServer.shutdown();
        com.tvcast.mirror.MirrorServer.get().shutdown();
        if (multicastLock != null) { try { multicastLock.release(); } catch (Exception ignored) {} }
        if (wakeLock != null) { try { wakeLock.release(); } catch (Exception ignored) {} }
        Log.i(TAG, "投屏服务已停止");
        super.onDestroy();
    }

    // ---------------- notification ----------------

    private void startForegroundWithNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        startForegroundCompat(buildNotification("运行中", Settings.getDeviceName(this)));
    }

    private void updateNotification(String state, String title) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        String text;
        switch (state) {
            case "PLAYING": text = "正在播放: " + (title.isEmpty() ? "投屏内容" : title); break;
            case "PAUSED_PLAYBACK": text = "已暂停: " + (title.isEmpty() ? "投屏内容" : title); break;
            case "STOPPED": text = "待机中，等待手机投屏…"; break;
            default: text = "运行中"; break;
        }
        nm.notify(NOTIFICATION_ID, buildNotification(text, Settings.getDeviceName(this)));
    }

    private Notification buildNotification(String text, String deviceName) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(deviceName)
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }

    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }
}
