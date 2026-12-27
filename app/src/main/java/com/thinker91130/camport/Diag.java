package com.thinker91130.camport;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;

/** 采集过程日志：写到应用私有目录，导出诊断时一起带上，方便没有 adb 时定位问题。 */
public final class Diag {

    private static final String FILE = "session.log";
    private static final long MAX_SIZE = 64 * 1024;
    /** 每次开流写入的会话分隔横幅前缀；导出报告时只保留最后一次横幅之后的内容 */
    public static final String BANNER_MARK = "================ 会话开始";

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

    /* 会话快照：开流成功/失败/停止时由 MainActivity 写进来，导出报告时附上 */
    public static volatile boolean sessionActive;
    public static volatile String sessionLabel = "—";
    public static volatile String sessionKind = "—";
    public static volatile int sessionW;
    public static volatile int sessionH;
    public static volatile String sessionState = "—";
    public static volatile long sessionSince;
    public static volatile int sessionAttempts;

    /* native 最近一次统计与错误，由取流线程每秒刷新 */
    public static volatile int[] nativeStats;
    public static volatile String nativeError = "—";

    /* 取流线程存活信号：最后一次循环的时刻、累计 tick、日志写入失败次数 */
    public static volatile long loopLastAt;
    public static volatile int loopTicks;
    public static volatile int logFailures;

    /* 0.3.56：开局残环自动整体重枚举次数（由 UvcSession 写入，报告里可见） */
    public static volatile int autoReopens;

    private Diag() {
    }

    public static void snapshotSession(boolean active, String label, String kind, int w, int h,
                                       String state, int attempts) {
        sessionActive = active;
        sessionLabel = label == null ? "—" : label;
        sessionKind = kind == null ? "—" : kind;
        sessionW = w;
        sessionH = h;
        sessionState = state == null ? "—" : state;
        sessionAttempts = attempts;
        sessionSince = active ? SystemClock.elapsedRealtime() : 0;
    }

    /** 会话内部重连（不经过 MainActivity）后刷新尺寸与计时，避免报告里的“已持续”还是首次开流时间。 */
    public static void markStreamStart(int w, int h) {
        sessionActive = true;
        sessionW = w;
        sessionH = h;
        sessionSince = SystemClock.elapsedRealtime();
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

    /** 会话状态一行：在跑/未开流 + 设备、分辨率、状态、已持续时长、重试次数、native 统计。 */
    public static String sessionReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("会话 ").append(sessionActive ? "进行中" : "未开流").append('\n');
        sb.append("设备 ").append(sessionLabel).append("  判定 ").append(sessionKind).append('\n');
        sb.append("分辨率 ").append(sessionW).append("x").append(sessionH)
                .append("  状态 ").append(sessionState)
                .append("  重试 ").append(sessionAttempts);
        if (sessionActive && sessionSince > 0) {
            sb.append("  已持续 ").append((SystemClock.elapsedRealtime() - sessionSince) / 1000)
                    .append("s");
        }
        sb.append('\n');
        /* 现取一次 native 统计：卡死发生在一秒内时，这里的数字才是真的；静态那份可能是上一会话残留 */
        int[] live = null;
        try {
            live = UvcIsoc.stats();
        } catch (Throwable ignored) {
        }
        sb.append("native ctx ").append(live == null ? "已释放" : "存活");
        int[] st = live != null ? live : nativeStats;
        if (st != null) {
            int inflight = st.length > 22 ? st[22] : -1;
            int perUrb = st.length > 23 ? st[23] : -1;
            sb.append("  帧数=").append(st.length > 0 ? st[0] : -1)
                    .append(" 错误=").append(st.length > 1 ? st[1] : -1)
                    .append(" 丢帧=").append(st.length > 2 ? st[2] : -1)
                    .append(" 在环=").append(inflight);
            if (perUrb > 0) {
                sb.append('x').append(perUrb).append('p');
            }
            sb.append(" 环深=").append(st.length > 48 ? st[48] : -1).append("uf")
                    .append(" 短帧=").append(st.length > 17 ? st[17] : -1)
                    .append(" 数据包=").append(st.length > 13 ? st[13] : -1)
                    .append(" 空包=").append(st.length > 14 ? st[14] : -1)
                    .append(" EOF=").append(st.length > 15 ? st[15] : -1)
                    .append(" FID跳变=").append(st.length > 16 ? st[16] : -1)
                    .append(" 数据KB=").append(st.length > 44 ? st[44] : -1)
                    .append(" 头错=").append(st.length > 45 ? st[45] : -1)
                    .append(" 可疑头=").append(st.length > 46 ? st[46] : -1)
                    .append(" 补投失败=").append(st.length > 27 ? st[27] : -1)
                    .append(" 停放=").append(st.length > 28 ? st[28] : -1)
                    .append(" 坏帧弃=").append(st.length > 49 ? st[49] : -1)
                    .append(" 重连=").append(autoReopens);
        }
        sb.append('\n');
        long since = loopLastAt == 0 ? -1 : (SystemClock.elapsedRealtime() - loopLastAt);
        sb.append("取流循环 ").append(since < 0 ? "未启动" : ("最后 " + since + "ms 前"))
                .append("  tick=").append(loopTicks)
                .append("  日志写入失败=").append(logFailures).append('\n');
        sb.append("native 最近错误 ").append(nativeError);
        return sb.toString();
    }

    /** 偏好快照：把 SharedPreferences 里的键值全列出来，复现问题时知道当前配置。 */
    public static String prefsReport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            Map<String, ?> all = ctx.getSharedPreferences("camport",
                    Context.MODE_PRIVATE).getAll();
            if (all.isEmpty()) {
                return "（无保存的偏好）";
            }
            for (Map.Entry<String, ?> e : all.entrySet()) {
                sb.append("  ").append(e.getKey()).append(" = ").append(e.getValue()).append('\n');
            }
        } catch (Throwable t) {
            sb.append("读取失败 ").append(t);
        }
        return sb.toString();
    }

    /** 运行时环境：进程、内存、磁盘、线程、ABI、权限等，用于区分“设备问题”还是“App 状态问题”。 */
    public static String runtimeReport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append("进程 pid=").append(Process.myPid())
                    .append("  存活 ").append(SystemClock.elapsedRealtime() / 1000).append("s")
                    .append("  线程数 ").append(Thread.activeCount()).append('\n');
            Runtime rt = Runtime.getRuntime();
            long maxMb = rt.maxMemory() / 1024 / 1024;
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024;
            long freeMb = rt.freeMemory() / 1024 / 1024;
            sb.append("内存 已用 ").append(usedMb).append("MB / 最大 ").append(maxMb)
                    .append("MB  空闲 ").append(freeMb).append("MB").append('\n');
            File dir = ctx.getExternalFilesDir(null);
            if (dir != null) {
                long freeKb = dir.getFreeSpace() / 1024;
                sb.append("存储 可用 ").append(freeKb / 1024).append("MB  目录 ")
                        .append(dir.getAbsolutePath()).append('\n');
            }
            String abi = Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                    ? Build.SUPPORTED_ABIS[0] : "?";
            sb.append("ABI ").append(abi)
                    .append("  语言 ").append(Locale.getDefault().toLanguageTag())
                    .append("  厂商 ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append("  Android ").append(Build.VERSION.RELEASE)
                    .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            int cam = ctx.checkSelfPermission(Manifest.permission.CAMERA);
            sb.append("CAMERA 权限 ").append(cam == PackageManager.PERMISSION_GRANTED
                    ? "已授权" : "未授权");
        } catch (Throwable t) {
            sb.append("读取失败 ").append(t);
        }
        return sb.toString();
    }

    public static void log(Context ctx, String message) {
        if (ctx == null || message == null) {
            return;
        }
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date())
                + " " + message + "\n";
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        Context app = ctx.getApplicationContext();
        if (!append(app, app.getExternalFilesDir(null), bytes)) {
            /* 外部目录写不动（可能被存储状态影响）就退到内部目录，别再静默丢日志 */
            if (!append(app, app.getFilesDir(), bytes)) {
                logFailures++;
            }
        }
    }

    private static boolean append(Context app, File dir, byte[] bytes) {
        if (dir == null) {
            return false;
        }
        try {
            File file = new File(dir, FILE);
            if (file.exists() && file.length() > MAX_SIZE) {
                /* 轮转而不是整份删除：删掉会把上一轮现场一起弄丢 */
                File old = new File(dir, FILE + ".1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                if (!file.renameTo(old)) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
            try (FileOutputStream fos = new FileOutputStream(file, true)) {
                fos.write(bytes);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 0.3.56：开流分隔横幅。外部目录写失败时日志会落到内部目录，
     * 没有明确分隔会让报告把几小时前的旧会话当成当前现场（0.3.55 报告就是这样）。
     */
    public static void banner(Context ctx, int w, int h, String extra) {
        String version = "?";
        try {
            version = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
        }
        log(ctx, "================ 会话开始 CamPort " + version
                + " " + w + "x" + h + (extra == null ? "" : " " + extra) + " ================");
    }

    /** 外部/内部两个目录都可能有 session.log，取内容非空且修改时间最新的那份，避免旧文件遮住新日志。 */
    private static File newestLogFile(Context app) {
        File extDir = app.getExternalFilesDir(null);
        File inDir = app.getFilesDir();
        File ext = extDir == null ? null : new File(extDir, FILE);
        File internal = new File(inDir, FILE);
        boolean extOk = ext != null && ext.exists() && ext.length() > 0;
        boolean inOk = internal.exists() && internal.length() > 0;
        if (extOk && inOk) {
            return ext.lastModified() >= internal.lastModified() ? ext : internal;
        }
        if (extOk) {
            return ext;
        }
        if (inOk) {
            return internal;
        }
        return null;
    }

    /** 报告入口：只导出最后一次「会话开始」横幅之后的日志，避免几小时前的旧会话被拼进来。 */
    public static String read(Context ctx) {
        String merged = readMerged(ctx);
        if (merged == null || merged.isEmpty()) {
            return merged;
        }
        int idx = merged.lastIndexOf(BANNER_MARK);
        if (idx >= 0) {
            return merged.substring(idx);
        }
        /* 旧版本没写横幅：只保留最后 120 行，尽量不把上一轮现场带进报告 */
        String[] lines = merged.split("\n");
        if (lines.length <= 120) {
            return merged;
        }
        StringBuilder sb = new StringBuilder();
        for (int k = lines.length - 120; k < lines.length; k++) {
            sb.append(lines[k]).append('\n');
        }
        return sb.toString();
    }

    private static String readMerged(Context ctx) {
        try {
            Context app = ctx.getApplicationContext();
            File cur = newestLogFile(app);
            if (cur == null) {
                return null;
            }
            String now = readFile(cur.getParentFile(), FILE);
            if (now == null || now.isEmpty()) {
                return null;
            }
            /* 轮转后当前文件可能只有几行（刚切过），把同目录 .1 的尾部拼上来，
               否则现场只剩最后两秒的统计，判断不了开局 */
            int lines = countLines(now);
            if (lines >= 200) {
                return now;
            }
            String prev = readFile(cur.getParentFile(), FILE + ".1");
            if (prev == null || prev.isEmpty()) {
                File otherDir = app.getExternalFilesDir(null);
                if (otherDir != null && !otherDir.equals(cur.getParentFile())) {
                    prev = readFile(otherDir, FILE + ".1");
                } else if (!app.getFilesDir().equals(cur.getParentFile())) {
                    prev = readFile(app.getFilesDir(), FILE + ".1");
                }
            }
            if (prev == null || prev.isEmpty()) {
                return now;
            }
            String[] old = prev.split("\n");
            int keep = Math.min(old.length, 200 - lines);
            StringBuilder sb = new StringBuilder();
            for (int k = old.length - keep; k < old.length; k++) {
                if (k >= 0) {
                    sb.append(old[k]).append('\n');
                }
            }
            sb.append(now);
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readFile(File dir, String name) {
        if (dir == null) {
            return null;
        }
        try {
            File file = new File(dir, name);
            if (!file.exists() || file.length() == 0) {
                return null;
            }
            byte[] buf = new byte[(int) file.length()];
            try (FileInputStream fis = new FileInputStream(file)) {
                int n = fis.read(buf);
                return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : null;
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static int countLines(String text) {
        int n = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                n++;
            }
        }
        return n;
    }
}
