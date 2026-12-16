package com.tvcast.mirror

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 镜像投屏全屏页：SurfaceView 渲染手机画面。
 * 画面按手机宽高比居中等比缩放；右上角"断开"按钮结束镜像；返回键保持会话但画面暂停渲染。
 */
class MirrorActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var surfaceView: SurfaceView
    private lateinit var container: FrameLayout
    private var surfaceReady = false
    private var width = 1080
    private var height = 1920

    private val listener = object : MirrorServer.Listener {
        override fun onSessionStart(width: Int, height: Int) {
            runOnUiThread {
                this@MirrorActivity.width = width
                this@MirrorActivity.height = height
                applyAspectRatio()
            }
        }

        override fun onSessionEnd() {
            runOnUiThread { finish() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = FrameLayout(this)
        container.setBackgroundColor(0xFF000000.toInt())

        surfaceView = SurfaceView(this)
        container.addView(
            surfaceView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER
            )
        )
        surfaceView.holder.addCallback(this)

        // 顶部提示 + 断开按钮
        val tip = TextView(this)
        tip.text = "手机镜像投屏中"
        tip.setTextColor(0xFFFFFFFF.toInt())
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        val tipLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START
        )
        tipLp.setMargins(dp(24), dp(24), dp(24), dp(24))
        container.addView(tip, tipLp)

        val btnDisconnect = Button(this)
        btnDisconnect.text = "断开镜像"
        val btnLp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        )
        btnLp.setMargins(dp(16), dp(16), dp(16), dp(16))
        btnDisconnect.setOnClickListener { MirrorServer.get().stopSession() }
        container.addView(btnDisconnect, btnLp)

        setContentView(container)

        width = MirrorServer.get().width
        height = MirrorServer.get().height
        MirrorServer.get().setListener(listener)
        MirrorServer.get().setSurfaceProvider { getSurface() }
    }

    private fun getSurface(): Surface? =
        if (surfaceReady) surfaceView.holder.surface else null

    /** 按手机画面宽高比调整 SurfaceView 大小（居中等比缩放）。 */
    private fun applyAspectRatio() {
        if (width <= 0 || height <= 0) return
        val cw = container.width
        val ch = container.height
        if (cw <= 0 || ch <= 0) return
        val scale = minOf(cw.toFloat() / width, ch.toFloat() / height)
        val w = maxOf(1, (width * scale).toInt())
        val h = maxOf(1, (height * scale).toInt())
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        lp.width = w
        lp.height = h
        container.updateViewLayout(surfaceView, lp)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            container.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                )
        }
    }

    // ---------------- SurfaceHolder.Callback ----------------

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        applyAspectRatio()
        MirrorServer.get().tryAttachSurface()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        applyAspectRatio()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        MirrorServer.get().detachSurface()
    }

    override fun onDestroy() {
        MirrorServer.get().detachSurface()
        MirrorServer.get().setSurfaceProvider(null)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()
}
