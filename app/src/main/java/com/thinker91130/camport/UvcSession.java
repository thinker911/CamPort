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

        /** 开流成功但端点不再出数据（热插拔后控制器没调度端点），交给上层拆解重开 */
        void onStall();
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
    private Thread worker;
    private volatile boolean running;
    private int width;
    private int height;
    private String state = "";
    /** 开流前是否先做设备级复位：热插拔/上次异常退出后必须做一次 */
    private boolean resetFirst;
    /** 开流前的额外等待：软重开时给设备一点时间把端点放干净，不做复位 */
    private int settleMs;

    public UvcSession startMode(int mode) {
        /* 0 正常；1 软重开（多等一会，不复位）；2 硬复位（USBDEVFS_RESET）
           复位能清掉控制器上残留的等时预约，但也会让个别设备进入降级出流状态，
           所以只在确实提交失败/彻底没包时才用，别每轮都复位。 */
        resetFirst = mode >= 2;
        settleMs = mode == 1 ? 320 : 0;
        return this;
    }

    public UvcSession(Context context, DeviceScanner.Dev target, Listener listener) {
        this.context = context.getApplicationContext();
        this.target = target;
        this.listener = listener;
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
        try {
            openAndStart();
        } catch (Failure failure) {
            close();
            throw failure;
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

        if (connection != null) {
            throw fail("会话已存在，拒绝重复开流");
        }
        connection = manager.openDevice(device);
        if (connection == null) {
            throw fail("打开设备失败");
        }

        /* 必须在 claim 之前复位：复位会清掉配置与端点状态（含上一次挂死没释放的等时预约）。
           复位后设备要重新把配置挂回去，等一小段再读描述符/claim，否则控制传输容易超时。 */
        if (settleMs > 0) {
            SystemClock.sleep(settleMs);
        }
        if (resetFirst && !bulk) {
            int rc = -1;
            try {
                rc = UvcIsoc.resetDevice(connection.getFileDescriptor());
            } catch (Throwable t) {
                Diag.log(context, "reset 异常 " + t);
            }
            Diag.log(context, "reset device rc=" + rc);
            if (rc == 0) {
                SystemClock.sleep(260);
            }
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

        if (!connection.claimInterface(streamIf, true)) {
            throw fail("claim 接口失败（id=" + streamIf.getId() + " alt="
                    + streamIf.getAlternateSetting() + "）");
        }
        streamInterface = streamIf;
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
        /* 上一次会话可能把设备停在 alt=1 上（进程被杀、拔线重连都收不到 stop），
           那样再来一次 setInterface(alt=1) 等于什么都没做，设备不会重新起流。
           先无条件退回 alt=0，让设备回到未配置状态，再走 probe/commit → alt=1。 */
        if (altZeroInterface != null && connection.setInterface(altZeroInterface)) {
            Diag.log(context, "reset alt=0 ok");
        } else {
            Diag.log(context, "reset alt=0 skipped");
        }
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
        gen = SESSION_GEN.incrementAndGet();
        /* 一帧覆盖的微帧数（125us 一格），native 用它算「覆盖一帧」的最少包数 */
        int microFrames = bulk ? 0 : (int) Math.ceil(Math.max(1, interval) / 1250.0);
        Diag.log(context, "coverage microFrames=" + microFrames + " urbs=" + urbs
                + " packets=" + packets + " maxPacket=" + maxPayload);
        int started = UvcIsoc.start0(connection.getFileDescriptor(), streamEp.getAddress(),
                maxPayload, frameSize, urbs, packets, bulk ? negotiatedPayload : 0, bulk,
                microFrames);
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

        /* 首投的真实档位：包数被 native 降级过就说明 16 包那一档被控制器拒了（ENOMEM） */
        try {
            int[] st = UvcIsoc.stats();
            Diag.log(context, "start queue=" + at(st, 22) + "x" + at(st, 23) + "p submitErr="
                    + at(st, 24) + " reset=" + (resetFirst ? 1 : 0)
                    + (settleMs > 0 ? " settle=1" : ""));
        } catch (Throwable ignored) {
        }

        running = true;
        worker = new Thread(() -> loop(frameSize), "camport-frames");
        worker.start();
    }

    public void stop() {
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
        /* 顺序：先让端点停发（alt=0），再把在飞的 URB 收回来。
           反过来会让残余 URB 还挂在 alt=1 的端点上被作废，下一轮开流容易 ENOMEM */
        if (connection != null && altZeroInterface != null) {
            try {
                connection.setInterface(altZeroInterface);
                Diag.log(context, "setInterface alt=0 ok");
            } catch (Throwable e2) {
                Diag.log(context, "setInterface alt=0 err " + e2);
            }
        }
        try {
            UvcIsoc.stop();
        } catch (Throwable ignored) {
        }
        if (connection != null && streamInterface != null) {
            try {
                connection.releaseInterface(streamInterface);
            } catch (Throwable ignored) {
            }
        }
        streamInterface = null;
        altZeroInterface = null;
        close();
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

    private void loop(int frameSize) {
        byte[] buffer = new byte[frameSize];
        int frames = 0;
        long lastDiag = SystemClock.elapsedRealtime();
        long windowStart = SystemClock.elapsedRealtime();
        int windowFrames = 0;
        /* 存活看门狗：等时端点若被控制器停了调度，URB 既不完成也不报错，
           数字会整屏冻结、画面停在最后一帧。这里按「包数是否还在涨」判停滞。 */
        long lastCheck = SystemClock.elapsedRealtime();
        long lastMove = lastCheck;
        long startedAt = lastCheck;
        int seenPkts = -1;
        int seenFrames = -1;
        boolean stallReported = false;
        while (running && gen == SESSION_GEN.get()) {
            int n = UvcIsoc.poll(buffer);
            long now = SystemClock.elapsedRealtime();
            if (!bulkMode && now - lastCheck >= 250) {
                lastCheck = now;
                int[] ws = UvcIsoc.stats();
                int pkts = at(ws, 13);
                int nativeFrames = at(ws, 0);
                if (pkts != seenPkts || nativeFrames != seenFrames) {
                    seenPkts = pkts;
                    seenFrames = nativeFrames;
                    lastMove = now;
                } else if (!stallReported && now - lastMove > 800) {
                    stallReported = true;
                    Diag.log(context, "stall pkts=" + pkts + " frames=" + nativeFrames
                            + " queue=" + at(ws, 22) + "x" + at(ws, 23) + "p");
                    listener.onStall();
                }
                /* 包在涨但一帧也拼不出来：以前会一直黑屏刷数据，这里同样交出去重开 */
                if (!stallReported && nativeFrames == 0 && now - startedAt > 2200) {
                    stallReported = true;
                    Diag.log(context, "stall no-frame pkts=" + pkts + " bytes=" + at(ws, 34));
                    listener.onStall();
                }
            }
            if (now - lastDiag >= 1000) {
                lastDiag = now;
                int[] st = UvcIsoc.stats();
                Diag.log(context, "stat frames=" + frames + " " + width + "x" + height + " urbs=" + urbs
                        + " native=" + at(st, 0) + " errors=" + at(st, 1) + " drops=" + at(st, 2)
                        + " pktErr=" + at(st, 3) + " xfer=" + at(st, 4) + "/" + at(st, 5)
                        + " resync=" + at(st, 6) + " hdr=" + at(st, 7)
                        + (bulkMode ? (" stride=" + at(st, 9) + " off=" + at(st, 10)
                        + " score=" + at(st, 11) + " cand=" + Integer.toHexString(at(st, 12))
                        + " tail=" + at(st, 21) + " infoOr=0x" + Integer.toHexString(at(st, 33))
                        + " fidT=" + at(st, 16) + " eofD1=" + at(st, 15)
                        + " loose=" + at(st, 8))
                        : (" pkts=" + at(st, 13) + " empty=" + at(st, 14) + " bytes=" + at(st, 34)
                        + " eof=" + at(st, 15)
                        + " fidTog=" + at(st, 16) + " short=" + at(st, 17)
                        + " shortAvg=" + at(st, 18) + " pktErrX=" + at(st, 19)
                        + " pktErrO=" + at(st, 20)
                        + " queue=" + at(st, 22) + "x" + at(st, 23) + "p"
                        + " submitErr=" + at(st, 24) + " reapErr=" + at(st, 25)
                        + " stErr=" + at(st, 26) + " reErr=" + at(st, 27)
                        + " lost=" + at(st, 28) + " lastSt=" + at(st, 29)
                        + " reErrno=" + at(st, 30) + " shrink=" + at(st, 31)
                        + " minP=" + at(st, 32))));
                if (bulkMode) {
                    String dump = null;
                    try {
                        dump = UvcIsoc.hexDump();
                    } catch (Throwable ignored) {
                    }
                    if (dump != null && !dump.isEmpty()) {
                        Diag.log(context, "bulk head " + dump.trim());
                    }
                }
            }
            if (n <= 0) {
                SystemClock.sleep(2);
                continue;
            }
            if (frames == 0) {
                Diag.log(context, "first frame bytes=" + n);
            }
            frames++;
            windowFrames++;
            listener.onFrame(buffer, n, width, height);

            if (now - windowStart >= 500) {
                float fps = windowFrames * 1000f / (now - windowStart);
                int[] stats = UvcIsoc.stats();
                int drops = stats != null && stats.length > 2 ? stats[2] : 0;
                listener.onStats(fps, frames, drops);
                windowStart = now;
                windowFrames = 0;
            }
        }
    }
}
