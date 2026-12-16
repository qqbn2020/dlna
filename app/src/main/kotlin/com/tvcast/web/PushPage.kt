package com.tvcast.web

import android.content.Context
import com.tvcast.util.TvLog

/**
 * 网页推屏页面：手机扫码后用浏览器打开，输入视频地址即可推送到电视。
 * 页面内容放在 assets/push.html，便于独立修改而不必重新编译 Kotlin。
 */
object PushPage {

    private const val TAG = "PushPage"
    private const val ASSET = "push.html"

    fun load(context: Context): String {
        return try {
            context.assets.open(ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            TvLog.w(TAG, "推屏页资源缺失，使用内置兜底页", e)
            FALLBACK
        }
    }

    private val FALLBACK = """<!DOCTYPE html><html lang="zh"><head><meta charset="utf-8">
<title>TVCast 网页推屏</title></head><body style="background:#101216;color:#eee;font-family:sans-serif;padding:20px">
<h1>TVCast 网页推屏</h1><p>推屏页资源缺失，请重装 TV 端应用。</p></body></html>"""
}
