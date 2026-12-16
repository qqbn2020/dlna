package com.tvcast.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.graphics.drawable.Icon
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import com.tvcast.phone.R
import com.tvcast.phone.util.TvLog

/**
 * 录屏前台服务：持有 MediaProjection，启动 MirrorClient 推流。
 * 注意顺序：API 34 要求先 startForeground(MEDIA_PROJECTION) 再 createProjection。
 */
class ProjectionService : Service() {

    private var projection: MediaProjection? = null
    private var client: MirrorClient? = null

    private val clientListener = object : MirrorClient.Listener {
        override fun onConnected() {
            MainActivity.notifyStatus("正在投屏到电视")
        }

        override fun onError(message: String?) {
            MainActivity.notifyStatus("投屏出错: $message")
        }

        override fun onDisconnected() {
            MainActivity.notifyStatus("投屏已断开")
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "屏幕镜像", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val i = intent ?: return START_NOT_STICKY
        if (ACTION_STOP == i.action) {
            client?.stop()
            isActive = false
            MainActivity.notifyStatus(getString(R.string.status_idle))
            stopSelf()
            return START_NOT_STICKY
        }
        if (ACTION_PAUSE == i.action) {
            client?.pause()
            return START_STICKY
        }
        if (ACTION_RESUME == i.action) {
            client?.resume()
            return START_STICKY
        }

        // 先进入前台（API 34 必须在 createProjection 之前）
        startForegroundCompat("正在投屏屏幕到电视")

        val resultCode = i.getIntExtra(EXTRA_RESULT_CODE, -1)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            i.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        val host = i.getStringExtra(EXTRA_HOST)
        if (host.isNullOrEmpty() || resultData == null) {
            MainActivity.notifyStatus("参数缺失，无法投屏")
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mediaProjection = try {
            mpm.getMediaProjection(resultCode, resultData)
        } catch (e: Exception) {
            TvLog.e(TAG, "获取 MediaProjection 失败", e)
            MainActivity.notifyStatus("录屏授权失败")
            stopSelf()
            return START_NOT_STICKY
        }
        if (mediaProjection == null) {
            MainActivity.notifyStatus("录屏授权失败")
            stopSelf()
            return START_NOT_STICKY
        }
        projection = mediaProjection

        val dm = resources.displayMetrics
        var w = dm.widthPixels
        var h = dm.heightPixels
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds
            w = bounds.width()
            h = bounds.height()
        }
        // 限制最大边 1280，宽高取偶（编码器要求）
        val scale = minOf(1f, 1280f / maxOf(w, h))
        w = maxOf(2, (w * scale).toInt() / 2 * 2)
        h = maxOf(2, (h * scale).toInt() / 2 * 2)

        val c = MirrorClient(host, mediaProjection, w, h, dm.densityDpi, clientListener)
        c.start()
        client = c
        isActive = true
        updateNotification("正在投屏到 $host")
        return START_STICKY
    }

    override fun onDestroy() {
        client?.stop()
        client = null
        isActive = false
        super.onDestroy()
    }

    // ---------------- notification ----------------

    private fun startForegroundCompat(text: String) {
        startForeground(NOTIFICATION_ID, buildNotification(text))
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, ProjectionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        b.setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle("TVCast 镜像投屏")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
        b.addAction(buildStopAction(stopPi))
        return b.build()
    }

    private fun buildStopAction(stopPi: PendingIntent): Notification.Action {
        val iconId = android.R.drawable.ic_menu_close_clear_cancel
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Notification.Action.Builder(Icon.createWithResource(this, iconId), "停止", stopPi).build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Action.Builder(iconId, "停止", stopPi).build()
        }
    }

    companion object {
        private const val TAG = "ProjectionService"
        private const val CHANNEL_ID = "tvcast_mirror"
        private const val NOTIFICATION_ID = 2001

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_HOST = "host"
        const val ACTION_STOP = "com.tvcast.phone.STOP"
        const val ACTION_PAUSE = "com.tvcast.phone.PAUSE"
        const val ACTION_RESUME = "com.tvcast.phone.RESUME"

        /** 当前是否有投屏会话，供主界面切换按钮启用态。 */
        @Volatile
        @JvmStatic
        var isActive = false
    }
}
