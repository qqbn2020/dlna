package com.tvcast.util

import android.util.Log
import com.tvcast.BuildConfig

/**
 * 统一日志入口：release 包自动关闭 debug/info 日志，避免泄露播放 URL、请求头等信息。
 * warn/error 始终保留，便于线上排查。
 */
object TvLog {

    @JvmStatic
    val debugEnabled: Boolean = BuildConfig.DEBUG

    fun d(tag: String, msg: String) {
        if (debugEnabled) Log.d(tag, msg)
    }

    fun i(tag: String, msg: String) {
        if (debugEnabled) Log.i(tag, msg)
    }

    fun w(tag: String, msg: String, t: Throwable? = null) {
        if (t == null) Log.w(tag, msg) else Log.w(tag, msg, t)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        if (t == null) Log.e(tag, msg) else Log.e(tag, msg, t)
    }
}
