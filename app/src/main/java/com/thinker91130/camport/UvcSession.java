package com.thinker91130.camport;

import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;

/**
 * UVC 会话：解析描述符 → 选格式与帧 → claim + probe/commit + setInterface → native 投 URB → 攒帧回调。
 * 接口的 claim / setInterface 走 Java（force claim 才能顶掉内核驱动），native 只负责 URB 收发。
 */
public final class UvcSession implements CamSource {

    private static final String TAG = "CamPortUvc";

    public static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    private final Context context;
    private final DeviceScanner.Dev target;
    private final CamSource.Listener listener;
    /** 当前使用的 USB 设备；USB 复位重枚举后按设备名从 UsbManager 重新取对象 */
    private volatile UsbDevice usbDevice;

    private UsbDeviceConnection connection;
    private UsbInterface streamInterface;
    private UsbInterface altZeroInterface;
    /** 全局会话世代：新会话启动后旧取流线程必须自杀，避免两个线程抢同一个 native 上下文 */
    private static final java.util.concurrent.atomic.AtomicInteger SESSION_GEN =
            new java.util.concurrent.atomic.AtomicInteger();
    private int gen;
    private volatile int urbs;
    private volatile boolean bulkMode;   /* 仅用于诊断行区分通路，不参与取流逻辑 */
    /* 0.3.50：流级重启要用的开流参数（卡死自愈兜底时原样重投） */
    private UsbEndpoint streamEp;
    private int nativeFrameSize;
    private int nativeMaxPayload;
    private int nativePackets;
    private int nativeBulkPayload;
    private volatile int restarts;
    private volatile int lastRestartFrames;
    private volatile long lastRestartAt;
    private Thread worker;
    private volatile boolean running;
    private int width;
    private int height;
    private String state = "";

    /* 0.3.57：只保留用户手动触发的「USB 复位重连」。0.3.56 的开局自动重枚举实测
       在设备不吐帧时连试 2 次仍为 0 帧，已移除；不再有任何常驻/自动重启逻辑。 */
    private final Object lifeLock = new Object();
    private volatile boolean disposed;
    private int reconnectCount;
    private final java.util.concurrent.atomic.AtomicBoolean silentNoted =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicBoolean reconnecting =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public UvcSession(Context context, DeviceScanner.Dev target, CamSource.Listener listener) {
        this.context = context.getApplicationContext();
        this.target = target;
        this.listener = listener;
        this.usbDevice = target.device;
        Diag.autoReopens = 0;
    }

    /** 本次会话已做过的流级重启次数，供状态行显示 */
    public int restarts() {
        return restarts;
    }

    /** 手动 USB 复位重连次数，供状态行/报告显示 */
    public int fullReopens() {
        return reconnectCount;
    }

    public boolean isReconnecting() {
        return reconnecting.get();
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public String state() {
        return state;
    }

    private Failure fail(String message) {
        Diag.log(context, "FAIL " + message);
        return new Failure(message);
    }

    public void start() throws Failure {
        synchronized (lifeLock) {
            try {
                openAndStart();
            } catch (Failure failure) {
                close();
                throw failure;
            }
        }
    }

    private void openAndStart() throws Failure {
        silentNoted.set(false);
        UsbManager manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        UsbDevice device = usbDevice != null ? usbDevice : target.device;
        if (manager == null) {
            throw fail("USB 服务不可用");
        }
        if (!manager.hasPermission(device)) {
            throw fail("设备未授权");
        }

        UsbInterface streamIf = null;
        UsbEndpoint streamEp = null;
        for (int i = 0; i < device.getInterfaceCount() && streamEp == null; i++) {
            UsbInterface itf = device.getInterface(i);
            if (itf.getInterfaceClass() != 14 || itf.getInterfaceSubclass() != 2) {
                continue;
            }
            for (int e = 0; e < itf.getEndpointCount(); e++) {
                UsbEndpoint ep = itf.getEndpoint(e);
                if ((ep.getAddress() & 0x80) == 0) {
                    continue;
                }
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC
                        || ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    streamIf = itf;
                    streamEp = ep;
                    break;
                }
            }
        }
        if (streamIf == null || streamEp == null) {
            throw fail("没有可用的视频流端点");
        }
        boolean bulk = streamEp.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK;

        connection = manager.openDevice(device);
        if (connection == null) {
            throw fail("打开设备失败");
        }

        byte[] raw = null;
        for (int attempt = 0; attempt < 3 && (raw == null || raw.length < 9); attempt++) {
            raw = UvcDescriptors.readConfig(connection);
            if (raw == null || raw.length < 9) {
                try {
                    Thread.sleep(120);
                } catch (InterruptedException ignored) {
                }
            }
        }
        UvcDescriptors.Info info = UvcDescriptors.parse(raw);
        Diag.log(context, "vs=" + info.vsInterface + " alt=" + info.vsAlt + " ep=0x"
                + Integer.toHexString(info.endpointAddress) + " formats=" + info.formats.size()
                + " rawLen=" + (raw == null ? -1 : raw.length));
        if (!info.valid()) {
            throw fail("UVC 描述符解析失败");
        }

        String wantedFormat = Prefs.getString(context, Prefs.FORMAT, "auto");
        UvcDescriptors.Format format = null;
        if ("MJPEG".equalsIgnoreCase(wantedFormat)) {
            for (UvcDescriptors.Format f : info.formats) {
                if (f.mjpeg && !f.frames.isEmpty()) {
                    format = f;
                    break;
                }
            }
            if (format != null) {
                throw fail("MJPEG 解码尚未实现，请把格式切回自动或 YUY2");
            }
        }
        for (UvcDescriptors.Format f : info.formats) {
            if (!f.mjpeg && !f.frames.isEmpty()) {
                format = f;
                break;
            }
        }
        if (format == null) {
            throw fail("设备只提供 MJPEG，解码尚未实现");
        }

        UvcDescriptors.Frame frame = pickFrame(format, bulk);
        if (frame == null) {
            throw fail("没有匹配的画面尺寸");
        }
        int interval = pickInterval(frame);
        width = frame.width;
        height = frame.height;
        int frameSize = width * height * 2;

        /* 0.3.59：横幅先写，保证下面的 pick 行一定落在“当前会话”段里不被截掉 */
        Diag.banner(context, width, height,
                (bulk ? "bulk" : "isoc") + " interval=" + interval);
        Diag.markStreamStart(width, height);
        Diag.log(context, "pick format=" + format.index + (format.mjpeg ? " MJPEG" : " YUY2")
                + " frame=" + frame.index + " " + width + "x" + height + " interval=" + interval
                + " default=" + frame.defaultInterval + " intervals=" + frame.intervals
                + " resPref=" + Prefs.getString(context, Prefs.RESOLUTION, "auto")
                + " fpsPref=" + Prefs.getString(context, Prefs.FPS, "auto"));

        if (!connection.claimInterface(streamIf, true)) {
            throw fail("claim 接口失败（id=" + streamIf.getId() + " alt="
                    + streamIf.getAlternateSetting() + "）");
        }
        streamInterface = streamIf;
        this.streamEp = streamEp;
        altZeroInterface = findAltZero(device, streamIf.getId());
        Diag.log(context, "claim ok id=" + streamIf.getId() + " alt="
                + streamIf.getAlternateSetting());

        /* 0.3.66：把 VideoControl 接口也接管，并尽力打开自动曝光。
           部分廉价模组在“手动曝光/自动曝光关闭”的默认状态下只回零长包、一帧都不出。 */
        claimControl(info);
        enableAutoExposure(info);

        // wMaxPacketSize 的 bit12:11 是每微帧额外的 transaction 数：5120 = 1024 × (1+2) → 实际 3072
        int rawPacket = streamEp.getMaxPacketSize();
        int basePacket = rawPacket & 0x7FF;
        int mult = 1 + ((rawPacket >> 11) & 0x03);
        int maxPayload = bulk ? rawPacket : basePacket * mult;
        int probePayload = bulk ? Math.max(maxPayload, 16384) : maxPayload;
        Diag.log(context, "endpoint raw=" + rawPacket + " base=" + basePacket
                + " mult=" + mult + " payload=" + maxPayload);

        /* 0.3.68：实测这台模组只有 320x240 档真的出数据（640x480 两档全零），
           而且“停流→回 alt0→再 commit”的第二次尝试一律零数据。
           所以探测成功后必须原地接管这同一个流，绝不能再停掉重建。 */
        int packets = bulk ? 0 : 16;
        if (!bulk) {
            if (probeIsocKeepAlive(connection, streamIf, format, frame, interval,
                    maxPayload, probePayload, altZeroInterface, packets)) {
                return;   /* 流已在跑，取流线程由下面统一启动 */
            }
            Diag.log(context, "sweep 全部档位零数据，回落到默认档");
        }

        armNative(connection, streamIf, format, frame, interval, maxPayload, probePayload,
                bulk, packets);
        startWorkerLoop(width * height * 2);
    }

    /** 按候选档位依次真开流探测；第一档有数据就保留这条流并返回 true。 */
    private boolean probeIsocKeepAlive(UsbDeviceConnection conn, UsbInterface streamIf,
                                       UvcDescriptors.Format format, UvcDescriptors.Frame first,
                                       int firstInterval, int maxPayload, int probePayload,
                                       UsbInterface altZero, int packets) {
        java.util.List<Pick> cands = new java.util.ArrayList<>();
        cands.add(new Pick(first, firstInterval, packets));
        addCand(cands, format, 640, 480, 333333);
        addCand(cands, format, 320, 240, 333333);
        addCand(cands, format, 176, 144, 333333);

        for (Pick c : cands) {
            String tag = c.frame.width + "x" + c.frame.height + "@"
                    + Math.round(10000000f / Math.max(1, c.interval)) + "fps p" + c.packets;
            try {
                listener.onState("正在测试 " + tag + "…");
            } catch (Throwable ignored) {
            }
            try {
                armNative(conn, streamIf, format, c.frame, c.interval, maxPayload, probePayload,
                        false, c.packets);
            } catch (Failure failure) {
                Diag.log(context, "sweep " + tag + " 开流失败 " + failure.getMessage());
                try {
                    UvcIsoc.stop();
                } catch (Throwable ignored) {
                }
                backToAltZero(conn, altZero);
                continue;
            }
            long t0 = SystemClock.elapsedRealtime();
            int kb = 0;
            int pk = 0;
            while (SystemClock.elapsedRealtime() - t0 < 1500) {
                SystemClock.sleep(200);
                int[] st = UvcIsoc.stats();
                if (st != null) {
                    kb = at(st, 44);
                    pk = at(st, 13);
                }
                if (kb > 0) {
                    break;
                }
            }
            Diag.log(context, "sweep " + tag + " dataKB=" + kb + " pkts=" + pk
                    + " 用时=" + (SystemClock.elapsedRealtime() - t0) + "ms");
            if (kb > 0) {
                state = "档位 " + tag;
                Diag.log(context, "sweep 选中并保持 " + tag);
                try {
                    listener.onState(state);
                } catch (Throwable ignored) {
                }
                return true;
            }
            /* 零数据：停掉 native，回 alt0，再试下一档 */
            try {
                UvcIsoc.stop();
            } catch (Throwable ignored) {
            }
            backToAltZero(conn, altZero);
        }
        return false;
    }

    /** 协商 + setInterface + native 开流并记录参数；不含取流线程。 */
    private void armNative(UsbDeviceConnection conn, UsbInterface streamIf,
                           UvcDescriptors.Format format, UvcDescriptors.Frame fr, int interval,
                           int maxPayload, int probePayload, boolean bulk, int packets)
            throws Failure {
        int fs = fr.width * fr.height * 2;
        boolean negotiated = negotiate(conn, streamIf.getId(), format.index, fr.index, interval,
                fs, probePayload);
        state = negotiated ? "probe/commit 已提交" : "probe 被拒，仍尝试开流";
        if (conn.setInterface(streamIf)) {
            Diag.log(context, "setInterface alt=" + streamIf.getAlternateSetting() + " ok");
        } else {
            Diag.log(context, "setInterface alt=" + streamIf.getAlternateSetting() + " 失败");
        }

        /* 0.3.60：等时 URB 池只给 16 只（32 只会把主控调度卡死，实测 0 帧）；环靠每只 16 包加深 */
        width = fr.width;
        height = fr.height;
        this.urbs = bulk ? 24 : 16;
        this.bulkMode = bulk;
        this.nativeFrameSize = fs;
        this.nativeMaxPayload = maxPayload;
        this.nativePackets = packets;
        this.nativeBulkPayload = bulk ? negotiatedPayload : 0;
        gen = SESSION_GEN.incrementAndGet();
        /* 新会话：清掉上一次的 native 统计与重启计数，诊断报告不再串味 */
        Diag.nativeStats = null;
        Diag.nativeError = "—";
        restarts = 0;
        lastRestartFrames = 0;
        lastRestartAt = 0;
        Diag.loopLastAt = 0;
        Diag.loopTicks = 0;
        int started = UvcIsoc.start(conn.getFileDescriptor(), streamEp.getAddress(),
                maxPayload, fs, this.urbs, packets, bulk ? negotiatedPayload : 0, bulk);
        if (started <= 0) {
            String err = safeLastError();
            if (!err.isEmpty()) {
                Diag.log(context, "native err " + err);
            }
            close();
            throw fail("native 开流失败（" + started + "）" + (err.isEmpty() ? "" : " " + err));
        }
        Diag.log(context, "started urbs=" + started + " id=" + streamIf.getId() + " alt="
                + streamIf.getAlternateSetting() + " ep=0x"
                + Integer.toHexString(streamEp.getAddress()) + " maxPacket=" + maxPayload
                + " bulk=" + bulk + " frameCap=" + fs);
        Log.i(TAG, "stream started urbs=" + started + " " + width + "x" + height
                + " interval=" + interval);
    }

    private void startWorkerLoop(int loopFrameSize) {
        running = true;
        worker = new Thread(() -> loop(loopFrameSize), "camport-frames");
        worker.start();
    }

    /** 探测结果：真能拿到数据的档位。 */
    private static final class Pick {
        final UvcDescriptors.Frame frame;
        final int interval;
        final int packets;

        Pick(UvcDescriptors.Frame frame, int interval, int packets) {
            this.frame = frame;
            this.interval = interval;
            this.packets = packets;
        }
    }


    private void addCand(java.util.List<Pick> out, UvcDescriptors.Format format,
                         int w, int h, int interval) {
        UvcDescriptors.Frame f = null;
        for (UvcDescriptors.Frame it : format.frames) {
            if (it.width == w && it.height == h) {
                f = it;
                break;
            }
        }
        if (f == null) {
            return;
        }
        if (!f.intervals.isEmpty() && !f.intervals.contains(interval)) {
            /* 离散表里没有就不硬塞，改用设备默认 */
            interval = f.defaultInterval > 0 ? f.defaultInterval : interval;
        }
        for (Pick p : out) {
            if (p.frame == f && p.interval == interval) {
                return;
            }
        }
        out.add(new Pick(f, interval, 16));
    }

    private void backToAltZero(UsbDeviceConnection conn, UsbInterface altZero) {
        if (conn == null || altZero == null) {
            return;
        }
        try {
            conn.setInterface(altZero);
        } catch (Throwable ignored) {
        }
    }

    /** 打开流成功后的空包看门狗：只记录一次，不自动重启。 */
    private void noteSilentIfNeeded(int frames) {
        if (frames > 0 || silentNoted.get()) {
            return;
        }
        silentNoted.set(true);
        Diag.log(context, "2s 内 0 帧：设备已进入流但无数据负载（零长包），"
                + "如换线/换口无效，请先拔插 USB 再看一次");
    }

    /** 让模组真正开始出帧：接管 VideoControl 接口（部分机型/模组的控制请求需要它才生效）。 */
    private void claimControl(UvcDescriptors.Info info) {
        if (connection == null || info == null || info.vcInterface < 0) {
            return;
        }
        try {
            UsbDevice d = usbDevice;
            for (int i = 0; i < d.getInterfaceCount(); i++) {
                UsbInterface itf = d.getInterface(i);
                if (itf.getId() != info.vcInterface || itf.getAlternateSetting() != 0) {
                    continue;
                }
                boolean ok = connection.claimInterface(itf, true);
                Diag.log(context, "claim VC id=" + itf.getId() + (ok ? " ok" : " 失败"));
                return;
            }
        } catch (Throwable t) {
            Diag.log(context, "claim VC 异常 " + t);
        }
    }

    /**
     * 读取并尽量打开自动曝光（UVC CT_AE_MODE，CS=0x02）。
     * 1=手动 2=自动 4=快门优先 8=光圈优先；非手动就保持原状不打扰。
     */
    private void enableAutoExposure(UvcDescriptors.Info info) {
        if (connection == null || info == null) {
            return;
        }
        int u = info.processingUnitId >= 0 ? info.processingUnitId : info.terminalId;
        if (u < 0) {
            return;
        }
        int iface = Math.max(0, info.vcInterface);
        try {
            byte[] cur = new byte[1];
            int rc = connection.controlTransfer(0xA1, 0x81, 0x0200, (u << 8) | iface, cur, 1, 0);
            int mode = rc > 0 ? (cur[0] & 0xFF) : -1;
            Diag.log(context, "AE mode cur=" + mode + " rc=" + rc
                    + " unit=" + u + " iface=" + iface);
            if (mode == 1) {
                byte[] set = {0x08};   // 光圈优先，最接近“自动”
                int src = connection.controlTransfer(0x21, 0x01, 0x0200, (u << 8) | iface,
                        set, 1, 0);
                Diag.log(context, "AE mode set=8 rc=" + src);
                if (src < 0) {
                    byte[] manual = {0x02};
                    int rc2 = connection.controlTransfer(0x21, 0x01, 0x0200, (u << 8) | iface,
                            manual, 1, 0);
                    Diag.log(context, "AE mode set=2 rc=" + rc2);
                }
            }
        } catch (Throwable t) {
            Diag.log(context, "AE 设置异常 " + t);
        }
    }

    public void stop() {
        synchronized (lifeLock) {
            /* 用户/界面主动结束：之后即使重连线程在等锁，也不允许再自动开流 */
            disposed = true;
            teardownLocked(false);
        }
    }

    /** 释放取流线程、native 上下文与 USB 接口/连接；调用方持有 lifeLock。
     * @param resetDevice 关闭前是否发 USBDEVFS_RESET（手动重连时用，接近物理拔插） */
    private void teardownLocked(boolean resetDevice) {
        running = false;
        SESSION_GEN.incrementAndGet();   /* 让本会话的取流线程立刻失效 */
        Thread t = worker;
        worker = null;
        if (t != null) {
            try {
                t.join(1200);
            } catch (InterruptedException ignored) {
            }
            if (t.isAlive()) {
                Diag.log(context, "取流线程未按时退出");
                t.interrupt();
            }
        }
        try {
            UvcIsoc.stop();
        } catch (Throwable ignored) {
        }
        int fd = -1;
        if (connection != null) {
            try {
                fd = connection.getFileDescriptor();
            } catch (Throwable ignored) {
            }
            if (streamInterface != null) {
                try {
                    if (altZeroInterface != null) {
                        connection.setInterface(altZeroInterface);
                    }
                    connection.releaseInterface(streamInterface);
                } catch (Throwable ignored) {
                }
            }
        }
        streamInterface = null;
        altZeroInterface = null;
        if (resetDevice && fd >= 0) {
            try {
                int r = UvcIsoc.resetFd(fd);
                Diag.log(context, "USBDEVFS_RESET fd=" + fd + " ret=" + r);
            } catch (Throwable ex) {
                Diag.log(context, "USBDEVFS_RESET 异常 " + ex);
            }
        }
        close();
        if (resetDevice) {
            /* 等设备重新枚举 / 控制器周期调度清空，再重新 open */
            SystemClock.sleep(800);
        }
    }

    /**
     * 0.3.57：用户手动「重置重连」。后台执行 USB 设备复位 + 彻底重开，
     * 不做任何自动触发与次数上限（只防止并发点击）；用户退出页面即放弃。
     */
    public void reconnectUsb() {
        if (disposed || !reconnecting.compareAndSet(false, true)) {
            return;
        }
        reconnectCount++;
        Diag.autoReopens = reconnectCount;
        final int seq = reconnectCount;
        Diag.log(context, "manual USB reconnect #" + seq);
        try {
            listener.onState("正在重置 USB 设备并重新连接…");
        } catch (Throwable ignored) {
        }
        Thread th = new Thread(() -> {
            String error = null;
            try {
                synchronized (lifeLock) {
                    if (disposed) {
                        return;
                    }
                    teardownLocked(true);
                    if (disposed) {
                        return;
                    }
                    reacquireDevice();
                    try {
                        start();
                        Diag.log(context, "manual USB reconnect #" + seq + " ok");
                    } catch (Failure failure) {
                        error = failure.getMessage() == null ? "打开失败" : failure.getMessage();
                        Diag.log(context, "manual USB reconnect #" + seq + " 失败 " + error);
                    }
                }
            } catch (Throwable t) {
                error = String.valueOf(t);
                Diag.log(context, "manual USB reconnect 异常 " + t);
            } finally {
                reconnecting.set(false);
            }
            final String msg = error;
            try {
                listener.onState(msg == null ? "USB 已重新连接" : "重连失败：" + msg + "（可物理拔插）");
            } catch (Throwable ignored) {
            }
        }, "camport-usb-reset");
        th.setDaemon(true);
        th.start();
    }

    /** USB 复位后按设备路径重新获取 UsbDevice 对象并等待授权写回；最多约 3 秒。 */
    private void reacquireDevice() {
        String name = target.device.getDeviceName();
        UsbManager manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        if (manager == null || name == null) {
            return;
        }
        for (int i = 0; i < 20; i++) {
            UsbDevice d = manager.getDeviceList().get(name);
            if (d != null && manager.hasPermission(d)) {
                usbDevice = d;
                Diag.log(context, "reacquire device ok " + name);
                return;
            }
            SystemClock.sleep(150);
        }
        Diag.log(context, "reacquire device 超时，沿用原 UsbDevice 对象");
    }

    private void close() {
        if (connection != null) {
            try {
                connection.close();
            } catch (Throwable ignored) {
            }
            connection = null;
        }
    }

    private static UsbInterface findAltZero(UsbDevice device, int id) {
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface itf = device.getInterface(i);
            if (itf.getId() == id && itf.getAlternateSetting() == 0) {
                return itf;
            }
        }
        return null;
    }

    private static String safeLastError() {
        try {
            String value = UvcIsoc.lastError();
            return value == null ? "" : value;
        } catch (Throwable t) {
            return "";
        }
    }

    private UvcDescriptors.Frame pickFrame(UvcDescriptors.Format format, boolean bulk) {
        UvcDescriptors.Frame best = null;
        int bestScore = Integer.MAX_VALUE;
        boolean lowRes = !bulk && "low".equals(Prefs.getString(context, Prefs.RESOLUTION, "auto"));
        long targetArea = bulk ? 1920L * 1080L : lowRes ? 320L * 240L : 640L * 480L;
        long maxArea = bulk ? 1920L * 1080L : 1280L * 720L;
        for (UvcDescriptors.Frame f : format.frames) {
            long area = (long) f.width * f.height;
            if (area > maxArea) {
                continue;
            }
            int score = (int) Math.abs(area - targetArea);
            if (score < bestScore) {
                bestScore = score;
                best = f;
            }
        }
        return best;
    }

    /** 帧间隔：优先用户指定；自动时使用合法默认值，固件默认值不在离散表时就近回退。 */
    private int pickInterval(UvcDescriptors.Frame frame) {
        String want = Prefs.getString(context, Prefs.FPS, "auto");
        int targetFps = 0;
        try {
            targetFps = Integer.parseInt(want);
        } catch (Throwable ignored) {
            targetFps = 0;
        }
        if (targetFps > 0 && !frame.intervals.isEmpty()) {
            int best = closestByFps(frame.intervals, targetFps);
            if (best > 0) {
                return best;
            }
        }

        /* 自动：用设备声明的默认帧间隔，即使它不在离散表里也照原样提交。
           这颗 349c:411 的默认 666667(15fps) 才是它真正兑现的节奏；0.3.58 起改成
           “非法就就近回退到 30fps”，结果模组填不满 30fps 周期表，空包过半、
           补投全报 ENOMEM、环从 16 只塌到 3 只 —— 这是 0.3.58~0.3.60 卡和花屏的起点。
           要 30fps 请在设置里手动选，别让它成为默认。 */
        if (frame.defaultInterval > 0) {
            return frame.defaultInterval;
        }
        int longest = 0;
        for (int value : frame.intervals) {
            if (value > longest) {
                longest = value;
            }
        }
        return longest > 0 ? longest : 333333;
    }

    private static boolean containsInterval(List<Integer> intervals, int target) {
        for (int value : intervals) {
            if (Math.abs(value - target) <= 2000) {
                return true;
            }
        }
        return false;
    }

    private static int closestByInterval(List<Integer> intervals, int target) {
        int best = -1;
        long bestDiff = Long.MAX_VALUE;
        for (int value : intervals) {
            if (value <= 0) {
                continue;
            }
            long diff = Math.abs((long) value - target);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = value;
            }
        }
        return best;
    }

    private static int closestByFps(List<Integer> intervals, int targetFps) {
        int best = -1;
        int bestDiff = Integer.MAX_VALUE;
        for (int interval : intervals) {
            if (interval <= 0) {
                continue;
            }
            int fps = (int) Math.round(10000000.0 / interval);
            int diff = Math.abs(fps - targetFps);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = interval;
            }
        }
        return best;
    }

    /** UVC probe/commit，结构 26 字节（UVC 1.0/1.1 到 dwMaxPayloadTransferSize）。 */
    private int negotiatedPayload;

    private boolean negotiate(UsbDeviceConnection conn, int iface, int formatIndex, int frameIndex,
                              int interval, int frameSize, int maxPayload) {
        byte[] probe = new byte[26];
        probe[0] = 0x01; // bmHint: 固定帧间隔
        probe[2] = (byte) formatIndex;
        probe[3] = (byte) frameIndex;
        putInt(probe, 4, interval);
        putInt(probe, 18, frameSize);
        putInt(probe, 22, maxPayload);

        boolean ok = control(conn, 0x21, 0x01, 0x0100, iface, probe);
        byte[] reply = new byte[26];
        boolean read = controlRead(conn, 0xA1, 0x81, 0x0100, iface, reply);
        if (read) {
            System.arraycopy(reply, 0, probe, 0, 26);
        }
        boolean committed = control(conn, 0x21, 0x01, 0x0200, iface, probe);
        int replyPayload = getInt(reply, 22);
        if (replyPayload > 0) {
            negotiatedPayload = replyPayload;
        }
        Diag.log(context, "probe set=" + ok + " get=" + read + " commit=" + committed
                + " replyFrame=" + (reply[3] & 0xFF) + " replyInterval=" + getInt(reply, 4)
                + " replyMaxFrame=" + getInt(reply, 18) + " replyMaxPayload=" + getInt(reply, 22));
        return ok && committed;
    }

    private boolean control(UsbDeviceConnection conn, int requestType, int request, int value,
                            int index, byte[] data) {
        try {
            int r = conn.controlTransfer(requestType, request, value, index, data, data.length, 1000);
            return r >= 0;
        } catch (Throwable t) {
            Diag.log(context, "control 异常 " + t);
            return false;
        }
    }

    private boolean controlRead(UsbDeviceConnection conn, int requestType, int request, int value,
                                int index, byte[] data) {
        try {
            int r = conn.controlTransfer(requestType, request, value, index, data, data.length, 1000);
            return r > 0;
        } catch (Throwable t) {
            Diag.log(context, "control 读异常 " + t);
            return false;
        }
    }

    private static void putInt(byte[] buf, int offset, int value) {
        buf[offset] = (byte) (value & 0xFF);
        buf[offset + 1] = (byte) ((value >> 8) & 0xFF);
        buf[offset + 2] = (byte) ((value >> 16) & 0xFF);
        buf[offset + 3] = (byte) ((value >> 24) & 0xFF);
    }

    private static int getInt(byte[] buf, int offset) {
        return (buf[offset] & 0xFF) | ((buf[offset + 1] & 0xFF) << 8)
                | ((buf[offset + 2] & 0xFF) << 16) | ((buf[offset + 3] & 0xFF) << 24);
    }

    private static int at(int[] a, int i) {
        return a != null && i < a.length ? a[i] : -1;
    }

    /**
     * 0.3.50 兜底：原生侧「排空重投」也救不回来时，把等时端点退回 alt0 再切回 alt1，
     * 然后按原参数重投 URB —— 只重启流，不重建整个会话、不闪屏。
     */
    private boolean restartStream() {
        UsbDeviceConnection conn = connection;
        UsbEndpoint ep = streamEp;
        if (conn == null || streamInterface == null || ep == null) {
            return false;
        }
        try {
            UvcIsoc.stop();
        } catch (Throwable ignored) {
        }
        try {
            if (altZeroInterface != null) {
                conn.setInterface(altZeroInterface);
            }
            if (!conn.setInterface(streamInterface)) {
                Diag.log(context, "restart: setInterface alt 失败");
                return false;
            }
            int started = UvcIsoc.start(conn.getFileDescriptor(), ep.getAddress(),
                    nativeMaxPayload, nativeFrameSize, urbs, nativePackets,
                    nativeBulkPayload, bulkMode);
            if (started <= 0) {
                Diag.log(context, "restart: native 开流失败（" + started + "）");
                return false;
            }
            restarts++;
            Diag.log(context, "restart #" + restarts + " ok urbs=" + started);
            return true;
        } catch (Throwable t) {
            Diag.log(context, "restart 异常 " + t);
            return false;
        }
    }

    private void loop(int frameSize) {
        byte[] buffer = new byte[frameSize];
        int frames = 0;
        long lastFrameAt = SystemClock.elapsedRealtime();
        long lastDiag = SystemClock.elapsedRealtime();
        long windowStart = SystemClock.elapsedRealtime();
        int windowFrames = 0;
        int consecutiveErrors = 0;
        /* 0.3.59：实测码率（KB/s）与上一秒的累计字节，用来区分“设备少发”和“本地漏采” */
        int lastDataKB = -1;
        long lastRateAt = SystemClock.elapsedRealtime();
        boolean zeroLogged = false;
        while (running && gen == SESSION_GEN.get()) {
            try {
                int n = UvcIsoc.poll(buffer);
                long now = SystemClock.elapsedRealtime();
                Diag.loopLastAt = now;
                /* 0.3.55：撤销 0.3.50~0.3.54 的自动流级重启看门狗。
                   实测它在开局环覆盖不足时反复 stop/重投，反而把正常取流节奏打断、
                   出现用户看到的「一直在重开/更卡」。等时传输整体回到 0.3.49 行为：
                   native 自己补投 parked URB，Java 只取帧和记录，不自动重开。 */
                if (now - lastDiag >= 1000) {
                    lastDiag = now;
                    Diag.loopTicks++;
                    int[] st = UvcIsoc.stats();
                    /* 只把统计交给诊断报告用，不参与取流逻辑 */
                    Diag.nativeStats = st;
                    try {
                        String err = UvcIsoc.lastError();
                        Diag.nativeError = err == null || err.isEmpty() ? "—" : err;
                    } catch (Throwable ignored) {
                    }
                    /* 0.3.59：用累计字节差算实测码率，判断设备到底给了多少数据 */
                    int dataKB = at(st, 44);
                    int rateKB = -1;
                    long dtMs = now - lastRateAt;
                    if (lastDataKB >= 0 && dtMs > 0) {
                        rateKB = (int) ((dataKB - lastDataKB) * 1000L / dtMs);
                    }
                    lastDataKB = dataKB;
                    lastRateAt = now;
                    Diag.log(context, "stat frames=" + frames + " " + width + "x" + height + " urbs=" + urbs
                            + " native=" + at(st, 0) + " errors=" + at(st, 1) + " drops=" + at(st, 2)
                            + " pktErr=" + at(st, 3) + " xfer=" + at(st, 4) + "/" + at(st, 5)
                            + " resync=" + at(st, 6) + " hdr=" + at(st, 7)
                            + " rateKB=" + rateKB + "/s fill=" + at(st, 47) + "%"
                            + (bulkMode ? (" stride=" + at(st, 9) + " off=" + at(st, 10)
                            + " score=" + at(st, 11) + " cand=" + Integer.toHexString(at(st, 12))
                            + " tail=" + at(st, 21))
                            : (" pkts=" + at(st, 13) + " empty=" + at(st, 14) + " eof=" + at(st, 15)
                            + " fidTog=" + at(st, 16) + " short=" + at(st, 17)
                            + " shortAvg=" + at(st, 18) + " pktErrX=" + at(st, 19)
                            + " pktErrO=" + at(st, 20)
                            + " ring=" + at(st, 22) + "x" + at(st, 23) + "p"
                            + " subErr=" + at(st, 24) + " resub=" + at(st, 27)
                            + " park=" + at(st, 28) + " gap=" + at(st, 31)
                            + " pad=" + at(st, 32)
                            + " errno P" + at(st, 34) + "/I" + at(st, 35) + "/T" + at(st, 36)
                            + "/EP" + at(st, 37) + "/OV" + at(st, 38) + "/X" + at(st, 39)
                            + "/O" + at(st, 40) + " last=" + at(st, 41)
                            + " urbSt=" + at(st, 42) + "/" + at(st, 43)
                            + " dataKB=" + at(st, 44) + " hdrE=" + at(st, 45)
                            + " hdrB=" + at(st, 46))));
                }
                if (n <= 0) {
                    /* 0.3.60：开流 3 秒仍零帧就写一行，省得下次拿到报告还要猜是不是没数据 */
                    if (frames == 0 && now - windowStart >= 3000) {
                        noteSilentIfNeeded(frames);
                    }
                    if (frames == 0 && !zeroLogged && now - windowStart >= 3000) {
                        zeroLogged = true;
                        int[] zs = UvcIsoc.stats();
                        Diag.log(context, "零帧 3s：native ctx="
                                + (zs != null ? "活" : "空") + " 在环=" + at(zs, 22) + "x"
                                + at(zs, 23) + "p 空包=" + at(zs, 14) + " 错误=" + at(zs, 1)
                                + " 数据KB=" + at(zs, 44));
                    }
                    SystemClock.sleep(2);
                    continue;
                }
                consecutiveErrors = 0;
                if (frames == 0) {
                    Diag.log(context, "first frame bytes=" + n);
                }
                frames++;
                windowFrames++;
                lastFrameAt = now;
                listener.onFrame(buffer, n, width, height);

                if (now - windowStart >= 500) {
                    float fps = windowFrames * 1000f / (now - windowStart);
                    int[] stats = UvcIsoc.stats();
                    int drops = stats != null && stats.length > 2 ? stats[2] : 0;
                    listener.onStats(fps, frames, drops);
                    windowStart = now;
                    windowFrames = 0;
                }
            } catch (Throwable t) {
                /* 渲染/回调侧抛异常不再静默杀死取流线程：记下来、退避，连续太多次才放弃 */
                consecutiveErrors++;
                if (consecutiveErrors <= 3 || consecutiveErrors % 50 == 0) {
                    Diag.log(context, "取流线程异常 #" + consecutiveErrors + " " + t);
                }
                if (consecutiveErrors >= 50) {
                    Diag.log(context, "取流线程连续异常，放弃本轮取流");
                    break;
                }
                SystemClock.sleep(100);
            }
        }
    }
}
