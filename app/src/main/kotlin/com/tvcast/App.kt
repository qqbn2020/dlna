package com.tvcast

import android.app.Application
import com.tvcast.player.PlayerManager

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        // 提前初始化播放内核，任何线程调用 DLNA 控制指令都安全
        PlayerManager.get().init(this)
    }
}
