package com.tvcast.ui

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.media3.ui.PlayerView
import com.tvcast.R
import com.tvcast.player.PlayerManager

/**
 * 全屏播放页：
 *  - PlayerView 带媒体3遥控条，遥控器 OK 键呼出，左右键快进快退；
 *  - 右上角「停止投屏」按钮结束本次投屏（会同步状态给手机端）；
 *  - 返回键退出页面但播放不中断（投屏继续，回到待机页）。
 */
class PlayerActivity : Activity() {

    private lateinit var playerView: PlayerView
    private lateinit var tvTitle: TextView
    private lateinit var tvHint: TextView
    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideHint = Runnable { if (::tvHint.isInitialized) tvHint.visibility = View.GONE }

    private val uiListener = object : PlayerManager.Listener {
        override fun onTransportStateChanged(state: String, title: String) {
            runOnUiThread {
                val t = PlayerManager.get().currentTitle
                tvTitle.text = if (t.isEmpty()) getString(R.string.player_title) else t
            }
        }

        override fun onLaunchPlayback() {}
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        tvTitle = findViewById(R.id.tv_title)
        tvHint = findViewById(R.id.tv_hint)
        val btnStop: Button = findViewById(R.id.btn_stop)
        // 播放期间保持屏幕常亮
        playerView.keepScreenOn = true
        PlayerManager.get().addListener(uiListener)

        btnStop.setOnClickListener {
            PlayerManager.get().stopAndClear()
            finish()
        }
        uiHandler.postDelayed(hideHint, HINT_DELAY_MS)
    }

    override fun onResume() {
        super.onResume()
        val pm = PlayerManager.get()
        pm.init(application)
        playerView.player = pm.player
        val t = pm.currentTitle
        tvTitle.text = if (t.isEmpty()) getString(R.string.player_title) else t
    }

    override fun onPause() {
        // 解绑视图但不停播放：后台继续投屏
        playerView.player = null
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacks(hideHint)
        PlayerManager.get().removeListener(uiListener)
        super.onDestroy()
    }

    companion object {
        private const val HINT_DELAY_MS = 6000L
    }
}
