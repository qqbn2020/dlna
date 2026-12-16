package com.tvcast.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.tvcast.R
import com.tvcast.dlna.DlnaService
import com.tvcast.dlna.EventSubscribers
import com.tvcast.dlna.UpnpHttpServer
import com.tvcast.dlna.UpnpXml
import com.tvcast.player.PlayerManager
import com.tvcast.util.NetworkUtil
import com.tvcast.util.Settings

/** 待机主界面：设备名/IP、网页推屏二维码、投屏服务开关与当前播放状态。 */
class MainActivity : Activity() {

    private lateinit var tvDeviceName: TextView
    private lateinit var tvIp: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvService: TextView
    private lateinit var tvDetail: TextView
    private lateinit var ivQrcode: ImageView
    private lateinit var btnToggle: Button
    private lateinit var btnOverlay: Button
    private var serviceRunning = false
    private var lastQrUrl: String? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val periodicRefresh = object : Runnable {
        override fun run() {
            refreshInfo()
            uiHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    private val uiListener = object : PlayerManager.Listener {
        override fun onTransportStateChanged(state: String, title: String) {
            runOnUiThread { refreshInfo() }
        }

        override fun onLaunchPlayback() { /* 播放页由服务拉起 */ }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceName = findViewById(R.id.tv_device_name)
        tvIp = findViewById(R.id.tv_ip)
        tvStatus = findViewById(R.id.tv_status)
        tvService = findViewById(R.id.tv_service)
        tvDetail = findViewById(R.id.tv_detail)
        ivQrcode = findViewById(R.id.iv_qrcode)
        btnToggle = findViewById(R.id.btn_toggle)
        btnOverlay = findViewById(R.id.btn_overlay)

        // 点击设备名改名
        tvDeviceName.setOnClickListener { showRenameDialog() }

        // 悬浮窗权限引导（Android 10+ 后台弹界面需要）
        btnOverlay.setOnClickListener {
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                } catch (ignored: Exception) {
                }
            }
        }

        PlayerManager.get().init(application)
        PlayerManager.get().addListener(uiListener)

        // 端口就绪/失效由服务器主动通知，替代固定延时猜测（开机自启时网络可能晚 5 分钟才就绪）
        UpnpHttpServer.onPortChanged = { runOnUiThread { refreshInfo() } }

        btnToggle.setOnClickListener {
            if (serviceRunning) {
                stopService(Intent(this, DlnaService::class.java))
            } else {
                startCastService()
            }
            refreshInfo()
        }

        startCastService()
    }

    override fun onResume() {
        super.onResume()
        refreshInfo()
        uiHandler.postDelayed(periodicRefresh, REFRESH_INTERVAL_MS)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(periodicRefresh)
        super.onPause()
    }

    override fun onDestroy() {
        PlayerManager.get().removeListener(uiListener)
        UpnpHttpServer.onPortChanged = null
        super.onDestroy()
    }

    private fun startCastService() {
        val intent = Intent(this, DlnaService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
        else startService(intent)
    }

    private fun refreshInfo() {
        tvDeviceName.text = Settings.getDeviceName(this)

        val ip = NetworkUtil.getLocalIp()
        tvIp.text = if (ip != null) getString(R.string.ip_prefix, ip.hostAddress)
        else getString(R.string.ip_offline)

        val pm = PlayerManager.get()
        val title = pm.currentTitle
        val suffix = if (title.isEmpty()) "" else "：$title"
        tvStatus.text = when (pm.transportState) {
            "PLAYING" -> getString(R.string.status_playing) + suffix
            "PAUSED_PLAYBACK" -> getString(R.string.status_paused) + suffix
            "TRANSITIONING" -> getString(R.string.status_transitioning)
            else -> getString(R.string.status_idle)
        }

        serviceRunning = DlnaService.isRunning
        tvService.text = getString(if (serviceRunning) R.string.service_on else R.string.service_off)
        btnToggle.text = getString(if (serviceRunning) R.string.btn_stop_service else R.string.btn_start_service)

        val subscribers = EventSubscribers.get().totalSubscriberCount()
        val port = UpnpHttpServer.activePort
        tvDetail.text = if (port > 0) {
            getString(
                R.string.status_detail, subscribers,
                UpnpXml.formatTime(pm.position), UpnpXml.formatTime(pm.duration), port
            )
        } else {
            getString(R.string.status_detail_no_port, subscribers)
        }

        // Android 10+ 后台启动 Activity 需要悬浮窗权限
        btnOverlay.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
            && !android.provider.Settings.canDrawOverlays(this)
        ) View.VISIBLE else View.GONE

        // 网页推屏二维码（端口就绪回调触发本方法，无需猜时机）
        if (ip != null && port > 0) {
            val url = "http://${ip.hostAddress}:$port/push"
            if (url != lastQrUrl) {
                lastQrUrl = url
                // 按视图实际像素生成，避免位图被缩放后边缘发虚
                val px = resources.getDimensionPixelSize(R.dimen.qr_size).coerceAtLeast(256)
                val qr = generateQr(url, px)
                if (qr != null) ivQrcode.setImageBitmap(qr)
            }
        } else {
            lastQrUrl = null
            ivQrcode.setImageDrawable(null)
        }
    }

    /** 点击设备名弹窗改名（参照 MiracastReceiver Issue #33 的交互）。 */
    private fun showRenameDialog() {
        val input = EditText(this)
        input.setText(Settings.getDeviceName(this))
        input.setSelection(input.text.length)
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(input)
            .setPositiveButton(R.string.rename_ok) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty() && name != Settings.getDeviceName(this)) {
                    Settings.setDeviceName(this, name)
                    // 重启服务以刷新 AirPlay/mDNS 广播名（DLNA 描述页是动态生成的，无需重启，但统一起见）
                    stopService(Intent(this, DlnaService::class.java))
                    startCastService()
                }
            }
            .setNegativeButton(R.string.rename_cancel, null)
            .show()
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 2000L

        private fun generateQr(content: String, size: Int): Bitmap? {
            return try {
                val hints = HashMap<EncodeHintType, Any>()
                hints[EncodeHintType.MARGIN] = 1
                val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                val pixels = IntArray(size * size)
                for (y in 0 until size) {
                    for (x in 0 until size) {
                        if (matrix.get(x, y)) pixels[y * size + x] = Color.BLACK
                    }
                }
                bmp.setPixels(pixels, 0, size, 0, 0, size, size)
                bmp
            } catch (e: Exception) {
                null
            }
        }
    }
}
