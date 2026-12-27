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

/**
 * UVC 会话：解析描述符 → 选格式与帧 → claim + probe/commit + setInterface → native 投 URB → 攒帧回调。
 * 接口的 claim / setInterface 走 Java（force claim 才能顶掉内核驱动），native 只负责 URB 收发。
 */
public final class UvcSession {

    private static final String TAG = "CamPortUvc";

    public interface Listener {
        void onFrame(byte[] data, int length, int width, int height);

        void onStats(float fps, int frames, int drops);

        void onState(String message);
    }

    public static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    private final Context context;
    private final DeviceScanner.Dev target;
    private final Listener listener;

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

    /* 0.3.56：开局残环时的「整体重新枚举」（彻底关连接再开，等价软件拔插）。
       与 0.3.50~0.3.54 的常驻看门狗不同：只在开局判定一次、每会话最多 2 次。 */
    private final Object lifeLock = new Object();
    private volatile boolean disposed;
    private int fullReopens;
    private final java.util.concurrent.atomic.AtomicBoolean reopenQueued =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final int MAX_FULL_REOPENS = 2;
    /** 覆盖包数低于该值（约 12ms）视为环覆盖不足 */
    private static final int MIN_COVERAGE_PACKETS = 96;

    public UvcSession(Context context, DeviceScanner.Dev target, Listener listener) {
        this.context = context.getApplicationContext();
        this.target = target;
        this.listener = listener;
        Diag.autoReopens = 0;
    }

    /** 本次会话已做过的流级重启次数，供状态行显示 */
    public int restarts() {
        return restarts;
    }

    /** 0.3.56 整体重新枚举次数，供状态行/报告显示 */
    public int fullReopens() {
        return fullReopens;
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
        UsbManager manager = (UsbManager) context.getSystemService(Context.USB_SERVICE);
        UsbDevice device = target.device;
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

        Diag.log(context, "pick format=" + format.index + (format.mjpeg ? " MJPEG" : " YUY2")
                + " frame=" + frame.index + " " + width + "x" + height + " interval=" + interval);
        Diag.banner(context, width, height,
                (bulk ? "bulk" : "isoc") + " interval=" + interval);

        if (!connection.claimInterface(streamIf, true)) {
            throw fail("claim 接口失败（id=" + streamIf.getId() + " alt="
                    + streamIf.getAlternateSetting() + "）");
        }
        streamInterface = streamIf;
        this.streamEp = streamEp;
        altZeroInterface = findAltZero(device, streamIf.getId());
        Diag.log(context, "claim ok id=" + streamIf.getId() + " alt="
                + streamIf.getAlternateSetting());

        // wMaxPacketSize 的 bit12:11 是每微帧额外的 transaction 数：5120 = 1024 × (1+2) → 实际 3072
        int rawPacket = streamEp.getMaxPacketSize();
        int basePacket = rawPacket & 0x7FF;
        int mult = 1 + ((rawPacket >> 11) & 0x03);
        int maxPayload = bulk ? rawPacket : basePacket * mult;
        int probePayload = bulk ? Math.max(maxPayload, 16384) : maxPayload;
        Diag.log(context, "endpoint raw=" + rawPacket + " base=" + basePacket
                + " mult=" + mult + " payload=" + maxPayload);
        boolean negotiated = negotiate(connection, streamIf.getId(), format.index, frame.index,
                interval, frameSize, probePayload);
        state = negotiated ? "probe/commit 已提交" : "probe 被拒，仍尝试开流";

        if (connection.setInterface(streamIf)) {
            Diag.log(context, "setInterface alt=" + streamIf.getAlternateSetting() + " ok");
        } else {
            Diag.log(context, "setInterface alt=" + streamIf.getAlternateSetting() + " 失败");
        }

        int urbs = bulk ? 24 : 32;
        int packets = bulk ? 0 : 16;
        this.urbs = urbs;
        this.bulkMode = bulk;
        this.nativeFrameSize = frameSize;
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
        int started = UvcIsoc.start(connection.getFileDescriptor(), streamEp.getAddress(),
                maxPayload, frameSize, urbs, packets, bulk ? negotiatedPayload : 0, bulk);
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
                + " bulk=" + bulk + " frameCap=" + frameSize);
        Log.i(TAG, "stream started urbs=" + started + " " + width + "x" + height
                + " interval=" + interval);

        running = true;
        worker = new Thread(() -> loop(frameSize), "camport-frames");
        worker.start();
    }

    public void stop() {
        synchronized (lifeLock) {
            /* 用户/界面主动结束：之后即使重枚举线程在等锁，也不允许再自动开流 */
            disposed = true;
            teardownLocked();
        }
    }

    /** 释放取流线程、native 上下文与 USB 接口/连接；调用方持有 lifeLock。 */
    private void teardownLocked() {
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
        if (connection != null && streamInterface != null) {
            try {
                if (altZeroInterface != null) {
                    connection.setInterface(altZeroInterface);
                }
                connection.releaseInterface(streamInterface);
            } catch (Throwable ignored) {
            }
        }
        streamInterface = null;
        altZeroInterface = null;
        close();
    }

    /**
     * 0.3.56：开局环覆盖不足、丢帧严重时，由取流线程请求一次「整体重新枚举」。
     * 在独立线程里彻底关闭连接再重新 open/probe/commit（等价软件拔插），
     * 不阻塞取流线程；每会话最多 {@link #MAX_FULL_REOPENS} 次，不做常驻看门狗。
     */
    private void requestFullReopen(String reason) {
        if (disposed || bulkMode || fullReopens >= MAX_FULL_REOPENS) {
            return;
        }
        if (!reopenQueued.compareAndSet(false, true)) {
            return;
        }
        fullReopens++;
        Diag.autoReopens = fullReopens;
        Diag.log(context, "auto full reopen #" + fullReopens + " reason=" + reason);
        try {
            listener.onState("USB 开局缓冲不足，正在重新枚举…");
        } catch (Throwable ignored) {
        }
        Thread reopen = new Thread(() -> {
            SystemClock.sleep(400);
            try {
                synchronized (lifeLock) {
                    if (disposed) {
                        return;
                    }
                    teardownLocked();
                    if (disposed) {
                        return;
                    }
                    try {
                        start();
                        Diag.log(context, "auto full reopen #" + fullReopens + " ok");
                    } catch (Failure failure) {
                        String msg = failure.getMessage() == null ? "打开失败" : failure.getMessage();
                        Diag.log(context, "auto full reopen #" + fullReopens + " 失败 " + msg);
                        try {
                            listener.onState("重新枚举失败：" + msg + "（可手动拔插）");
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } finally {
                reopenQueued.set(false);
            }
        }, "camport-reopen");
        reopen.setDaemon(true);
        reopen.start();
    }

    /** 开局 4 秒时判定一次：环覆盖不足且确实丢帧/出帧慢，才整体重枚举，避免误触发。 */
    private void maybeReopenAtStartup(int[] st, int deliveredFrames, long elapsedMs) {
        if (bulkMode || disposed || fullReopens >= MAX_FULL_REOPENS || reopenQueued.get()) {
            return;
        }
        if (elapsedMs < 4000) {
            return;
        }
        int inflight = at(st, 22);
        int perUrb = at(st, 23);
        int drops = at(st, 2);
        int shorts = at(st, 17);
        int coverage = inflight > 0 && perUrb > 0 ? inflight * perUrb : 0;
        boolean starved = coverage > 0 && coverage < MIN_COVERAGE_PACKETS;
        boolean lossy = drops >= 20
                || (deliveredFrames > 0 && drops > deliveredFrames / 2);
        boolean slowStart = deliveredFrames < 30;
        boolean nearlyNoFrames = deliveredFrames < 10;
        boolean bad = nearlyNoFrames
                || ((starved || lossy) && (lossy || slowStart));
        if (bad) {
            requestFullReopen("cover=" + coverage + " inflight=" + inflight + "x" + perUrb
                    + " drops=" + drops + " short=" + shorts + " frames=" + deliveredFrames);
        }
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
        long targetArea = bulk ? 1920L * 1080L : 640L * 480L;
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

    /** 帧间隔：自动用设备默认；指定帧率时挑最接近的可用档位 */
    private int pickInterval(UvcDescriptors.Frame frame) {
        String want = Prefs.getString(context, Prefs.FPS, "auto");
        int targetFps = 0;
        try {
            targetFps = Integer.parseInt(want);
        } catch (Throwable ignored) {
            targetFps = 0;
        }
        if (targetFps > 0 && !frame.intervals.isEmpty()) {
            int best = -1;
            int bestDiff = Integer.MAX_VALUE;
            for (int interval : frame.intervals) {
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
            if (best > 0) {
                return best;
            }
        }
        /* 自动：用设备声明的默认帧间隔。拉到最高帧率会把等时带宽打满，
           内核开始丢 iso 包（pktErr 飙升），画面就会卡和花 */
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
        long lastRestartCheck = SystemClock.elapsedRealtime();
        /* 起步要等一个 EOF 对齐，首帧宽限 5 秒，避免看门狗在开流阶段就反复重启 */
        long watchdogGraceUntil = SystemClock.elapsedRealtime() + 5000;
        int consecutiveErrors = 0;
        /* 0.3.56：只在开局判定一次是否需要整体重新枚举 */
        final long loopStartedAt = SystemClock.elapsedRealtime();
        boolean startupChecked = false;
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
                    Diag.log(context, "stat frames=" + frames + " " + width + "x" + height + " urbs=" + urbs
                            + " native=" + at(st, 0) + " errors=" + at(st, 1) + " drops=" + at(st, 2)
                            + " pktErr=" + at(st, 3) + " xfer=" + at(st, 4) + "/" + at(st, 5)
                            + " resync=" + at(st, 6) + " hdr=" + at(st, 7)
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
                            + " urbSt=" + at(st, 42) + "/" + at(st, 43))));
                    if (!startupChecked && now - loopStartedAt >= 4000) {
                        startupChecked = true;
                        maybeReopenAtStartup(st, frames, now - loopStartedAt);
                    }
                }
                if (n <= 0) {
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
