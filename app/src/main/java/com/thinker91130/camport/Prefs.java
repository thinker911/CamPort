package com.thinker91130.camport;

import android.content.Context;
import android.content.SharedPreferences;

/** 轻量偏好存储，键名集中在这里，避免散落。 */
public final class Prefs {

    private static final String FILE = "camport";

    public static final String ORIENTATION = "orientation";   // 0 自动 1 竖屏 2 横屏
    public static final String FPS = "fps";                   // auto / 5 / 30（旧值可能为 15/60）
    public static final String RESOLUTION = "resolution";     // auto / low
    public static final String FORMAT = "format";             // MJPEG YUY2
    public static final String RECORD = "record";
    public static final String MIRROR = "mirror";
    public static final String MIRROR_MODE = "mirror_mode";   // -1 自动 0 手动
    public static final String MIRROR_H = "mirror_h";
    public static final String MIRROR_V = "mirror_v";
    public static final String ROTATION = "rotation";   // 0..270，5° 一档
    public static final String WATERMARK = "watermark";
    public static final String AUTO_RECONNECT = "auto_reconnect";
    public static final String STATS = "stats";               // 左上角帧率信息常显

    private Prefs() {
    }

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static int getInt(Context ctx, String key, int def) {
        return sp(ctx).getInt(key, def);
    }

    public static void setInt(Context ctx, String key, int value) {
        sp(ctx).edit().putInt(key, value).apply();
    }

    public static boolean getBool(Context ctx, String key, boolean def) {
        return sp(ctx).getBoolean(key, def);
    }

    public static void setBool(Context ctx, String key, boolean value) {
        sp(ctx).edit().putBoolean(key, value).apply();
    }

    public static String getString(Context ctx, String key, String def) {
        return sp(ctx).getString(key, def);
    }

    public static void setString(Context ctx, String key, String value) {
        sp(ctx).edit().putString(key, value).apply();
    }
}
