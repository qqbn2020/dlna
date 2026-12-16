package com.tvcast.phone.util

import android.util.Log
import com.tvcast.phone.BuildConfig

/** 手机端统一日志入口：release 包关闭调试日志。 */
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
