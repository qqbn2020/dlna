package com.tvcast.util

import android.content.Context
import android.os.Build
import java.util.UUID

object Settings {

    private const val PREFS = "tvcast"
    private const val KEY_UDN = "udn"
    private const val KEY_NAME = "device_name"

    /** 获取（并首次生成）设备 UDN，形如 uuid:xxxx。 */
    fun getUdn(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = sp.getString(KEY_UDN, null)
        if (!saved.isNullOrEmpty()) return saved
        val seed = android.provider.Settings.Secure.getString(
            ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID
        ) ?: ""
        val uuid = UUID.nameUUIDFromBytes((seed + Build.MODEL).toByteArray()).toString()
        val udn = "uuid:$uuid"
        sp.edit().putString(KEY_UDN, udn).apply()
        return udn
    }

    fun getDeviceName(ctx: Context): String {
        val name = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_NAME, null)
        return if (!name.isNullOrEmpty()) name else "TVCast-${Build.MODEL}"
    }

    fun setDeviceName(ctx: Context, name: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_NAME, name).apply()
    }
}
