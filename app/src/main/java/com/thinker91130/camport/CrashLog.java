package com.thinker91130.camport;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 崩溃自记录：异常栈写入应用私有目录，下次启动可读出来附在诊断报告里。 */
public final class CrashLog {

    private static final String FILE = "last-crash.txt";

    private CrashLog() {
    }

    public static void install(Context ctx) {
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                File dir = app.getExternalFilesDir(null);
                if (dir != null) {
                    StringWriter sw = new StringWriter();
                    String when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                            .format(new Date());
                    sw.append("崩溃时间 ").append(when)
                            .append("  线程 ").append(thread.getName()).append('\n');
                    throwable.printStackTrace(new PrintWriter(sw));
                    try (FileOutputStream fos = new FileOutputStream(new File(dir, FILE))) {
                        fos.write(sw.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (Throwable ignored) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            }
        });
    }

    public static String read(Context ctx) {
        try {
            File dir = ctx.getExternalFilesDir(null);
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

    public static void clear(Context ctx) {
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir != null) {
                new File(dir, FILE).delete();
            }
        } catch (Throwable ignored) {
        }
    }
}
