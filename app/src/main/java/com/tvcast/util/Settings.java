package com.tvcast.util;

import android.content.Context;
import android.os.Build;

import java.util.UUID;

public final class Settings {

    private static final String PREFS = "tvcast";
    private static final String KEY_UDN = "udn";
    private static final String KEY_NAME = "device_name";

    private Settings() {}

    /** 获取（并首次生成）设备 UDN，形如 uuid:xxxx。 */
    public static String getUdn(Context ctx) {
        android.content.SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String udn = sp.getString(KEY_UDN, null);
        if (udn != null && !udn.isEmpty()) return udn;
        String seed = android.provider.Settings.Secure.getString(
                ctx.getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
        String uuid = UUID.nameUUIDFromBytes((seed + Build.MODEL).getBytes()).toString();
        udn = "uuid:" + uuid;
        sp.edit().putString(KEY_UDN, udn).apply();
        return udn;
    }

    public static String getDeviceName(Context ctx) {
        String name = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_NAME, null);
        return name != null && !name.isEmpty() ? name : ("TVCast-" + Build.MODEL);
    }

    public static void setDeviceName(Context ctx, String name) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_NAME, name).apply();
    }
}
