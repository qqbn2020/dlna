package com.tvcast.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.tvcast.phone.R

/** 手机端主界面：输入电视 IP → 申请录屏权限 → 启动推流服务。 */
class MainActivity : Activity() {

    private lateinit var etIp: EditText
    private lateinit var tvStatus: TextView
    private lateinit var btnPause: Button
    private lateinit var btnResume: Button
    private lateinit var btnStop: Button
    private var pendingHost: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etIp = findViewById(R.id.et_ip)
        tvStatus = findViewById(R.id.tv_status)
        btnPause = findViewById(R.id.btn_pause)
        btnResume = findViewById(R.id.btn_resume)
        btnStop = findViewById(R.id.btn_stop)
        val btnStart: Button = findViewById(R.id.btn_start)

        val sp = getSharedPreferences("tvcast_phone", Context.MODE_PRIVATE)
        etIp.setText(sp.getString("host", ""))

        if (statusSnapshot == "未投屏") statusSnapshot = getString(R.string.status_idle)
        tvStatus.text = statusSnapshot
        updateButtons()

        // 自动发现电视（UDP 广播）
        val btnDiscover: Button = findViewById(R.id.btn_discover)
        btnDiscover.setOnClickListener {
            notifyStatus(getString(R.string.status_searching))
            Thread({
                val devices = DiscoverClient.discover(2500)
                runOnUiThread {
                    if (devices.isEmpty()) {
                        notifyStatus(getString(R.string.status_not_found))
                        return@runOnUiThread
                    }
                    showDevicePicker(devices)
                }
            }, "Discover").start()
        }

        btnStart.setOnClickListener {
            val host = etIp.text.toString().trim()
            if (host.isEmpty()) {
                Toast.makeText(this, R.string.toast_ip_required, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            sp.edit().putString("host", host).apply()
            pendingHost = host
            // Android 13+ 通知权限：先申请，拿到结果后再申请录屏授权
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            } else {
                requestCapture(host)
            }
        }

        btnPause.setOnClickListener { sendAction(ProjectionService.ACTION_PAUSE) }
        btnResume.setOnClickListener { sendAction(ProjectionService.ACTION_RESUME) }
        btnStop.setOnClickListener {
            val intent = Intent(this, ProjectionService::class.java)
            intent.action = ProjectionService.ACTION_STOP
            startService(intent)
            updateButtons()
        }
    }

    private fun requestCapture(host: String) {
        pendingHost = host
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    private fun sendAction(action: String) {
        val intent = Intent(this, ProjectionService::class.java)
        intent.action = action
        startService(intent)
    }

    /** 无会话时禁用控制按钮，避免用户误触。 */
    private fun updateButtons() {
        val active = ProjectionService.isActive
        btnPause.isEnabled = active
        btnResume.isEnabled = active
        btnStop.isEnabled = active
    }

    /** 搜索结果多台电视时弹窗选择。 */
    private fun showDevicePicker(devices: List<DiscoverClient.Device>) {
        val labels = Array(devices.size) { i ->
            val d = devices[i]
            d.name + "  (" + d.ip + ")"
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.status_picker_title)
            .setItems(labels) { _, which ->
                val d = devices[which]
                etIp.setText(d.ip)
                notifyStatus(getString(R.string.status_selected, d.name))
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF) {
            // 无论是否授权都继续申请录屏授权，通知被拒仅影响前台服务通知显示
            pendingHost?.let { requestCapture(it) }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE && resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, ProjectionService::class.java)
            intent.putExtra(ProjectionService.EXTRA_RESULT_CODE, resultCode)
            intent.putExtra(ProjectionService.EXTRA_RESULT_DATA, data)
            intent.putExtra(ProjectionService.EXTRA_HOST, pendingHost)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
            notifyStatus(getString(R.string.status_connecting))
        } else if (requestCode == REQ_CAPTURE) {
            notifyStatus(getString(R.string.status_cancel))
        }
    }

    override fun onResume() {
        super.onResume()
        instance = this
        tvStatus.text = statusSnapshot
        updateButtons()
    }

    override fun onPause() {
        if (instance === this) instance = null
        super.onPause()
    }

    companion object {
        private const val REQ_CAPTURE = 1001
        private const val REQ_NOTIF = 1002

        private val MAIN = Handler(Looper.getMainLooper())

        @Volatile
        private var statusSnapshot = "未投屏"
        private var instance: MainActivity? = null

        fun notifyStatus(text: String) {
            statusSnapshot = text
            MAIN.post {
                // 广播给当前活动的 Activity 实例
                instance?.takeIf { !it.isFinishing }?.let {
                    it.tvStatus.text = text
                    it.updateButtons()
                }
            }
        }
    }
}
