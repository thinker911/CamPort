package com.thinker91130.camport;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 采集过程日志：写到应用私有目录，导出诊断时一起带上，方便没有 adb 时定位问题。 */
public final class Diag {

    private static final String FILE = "session.log";
    private static final long MAX_SIZE = 64 * 1024;

    /* 显示层快照：源尺寸 / 视图尺寸 / 旋转 / 镜像，用来判断“画面不对”出在映射还是采集 */
    public static volatile int frameW;
    public static volatile int frameH;
    public static volatile int viewW;
    public static volatile int viewH;
    public static volatile int rotation;
    public static volatile boolean flipH;
    public static volatile boolean flipV;
    public static volatile long frameCount;
    /** 上报尺寸与数据长度对不上的丢帧数 */
    public static volatile long sizeBad;

    private Diag() {
    }

    public static String display() {
        String aspect = "—";
        if (frameW > 0 && frameH > 0 && viewW > 0 && viewH > 0) {
            float ia = (rotation == 90 || rotation == 270)
                    ? (float) frameH / frameW : (float) frameW / frameH;
            float va = (float) viewW / viewH;
            aspect = String.format(Locale.US, "源 %.3f / 视图 %.3f %s", ia, va,
                    Math.abs(ia - va) < 0.02f ? "一致" : (ia > va ? "上下留黑边" : "左右留黑边"));
        }
        return "源 " + frameW + "x" + frameH + "  视图 " + viewW + "x" + viewH
                + "\n旋转 " + rotation + "°  左右镜像 " + (flipH ? "开" : "关")
                + "  上下镜像 " + (flipV ? "开" : "关")
                + "\n比例 " + aspect + "  已绘帧 " + frameCount
                + (sizeBad > 0 ? "  尺寸不符丢帧 " + sizeBad : "");
    }

    public static void log(Context ctx, String message) {
        if (ctx == null || message == null) {
            return;
        }
        try {
            File dir = ctx.getApplicationContext().getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            File file = new File(dir, FILE);
            if (file.exists() && file.length() > MAX_SIZE) {
                file.delete();
            }
            String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date())
                    + " " + message + "\n";
            try (FileOutputStream fos = new FileOutputStream(file, true)) {
                fos.write(line.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    public static String read(Context ctx) {
        try {
            File dir = ctx.getApplicationContext().getExternalFilesDir(null);
            if (dir == null) {
                return null;
            }
            File file = new File(dir, FILE);
            if (!file.exists() || file.length() == 0) {
                return null;
            }
            byte[] buf = new byte[(int) file.length()];
            try (FileInputStream fis = new FileInputStream(file)) {
                int n = fis.read(buf);
                return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }
}
