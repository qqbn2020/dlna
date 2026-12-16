package com.tvcast.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.tvcast.dlna.DlnaService
import com.tvcast.util.TvLog

/**
 * 开机自启：系统启动完成后拉起投屏前台服务。
 * 服务内部会等待局域网 IP 就绪后再启动 SSDP 广播（避免绑错地址）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (Intent.ACTION_BOOT_COMPLETED != action
            && "android.intent.action.QUICKBOOT_POWERON" != action
        ) {
            return
        }
        TvLog.i(TAG, "开机自启投屏服务")
        val service = Intent(context, DlnaService::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(service)
        } else {
            context.startService(service)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
