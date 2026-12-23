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

    private Diag() {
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
