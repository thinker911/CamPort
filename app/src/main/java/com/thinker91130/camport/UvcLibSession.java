package com.thinker91130.camport;

import android.content.Context;
import android.graphics.PixelFormat;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.USBMonitor;
import com.serenegiant.usb.UVCCamera;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

/**
 * 基于成熟 libuvc（org.uvccamera:lib，经典 saki UVCCamera 栈）的 UVC 取流源。
 *
 * 自研 usbfs 等时栈在部分新机主机控制器上协商成功却收不到等时数据；libuvc 走经过大量
 * 设备验证的原生取流路径。这里只负责：USB 授权/连接、选分辨率、让库回调 NV21，再转成
 * 现有渲染与录像链路使用的 YUY2。采集卡 bulk 通路仍由 {@link UvcSession} 负责，不在此列。
 */
public final class UvcLibSession implements CamSource {

    private static final String TAG = "CamPortUvcLib";

    private final Context appCtx;
    private final DeviceScanner.Dev target;
    private final CamSource.Listener listener;

    private volatile UsbDevice usbDevice;
    private volatile UVCCamera camera;
    private volatile USBMonitor monitor;

    private volatile boolean running;
    private volatile int width;
    private volatile int height;
    private volatile boolean nv21Callback;
    /** 仅特定采集棒的 MJPEG/NV21 输出需要按行翻转；摄像头/YUYV 已验证路径保持 false。 */
    private final boolean verticalFlip;
    private volatile String state = "未启动";
    private int reopenCount;

    private long frameCount;
    private volatile boolean firstFrameLogged;
    private volatile boolean noFrameWarned;
    private volatile boolean badLenLogged;
    private volatile boolean earlyLogDumped;
    private volatile long streamStartedAt;
    private Thread statsThread;

    /* 帧回调在库自己的取流线程序上；转换缓冲复用，回调内同步分发给下游（与旧 UvcSession 一致）。 */
    private final Object frameLock = new Object();
    private byte[] nv21Buf;
    private byte[] yuy2Buf;
    private byte[] flipRowBuf;

    /*
     * 0.3.72：这个 fork 的 UVCPreview.startPreview() 只有在 mPreviewWindow != null 时才创建
     * 取流线程；只注册 IFrameCallback 而不挂预览 Surface，nativeStartPreview 会直接失败且
     * Java 层 startPreview() 不检查返回值，表现为“协商/启动成功但永远没有帧”。
     * 用 ImageReader 当一个不可见的预览出口，并持续 drain，避免 BufferQueue 占满阻塞取流线。
     */
    private ImageReader previewSinkReader;
    private Surface previewSinkSurface;

    public UvcLibSession(Context context, DeviceScanner.Dev target, CamSource.Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.target = target;
        this.listener = listener;
        this.usbDevice = target != null ? target.device : null;
        this.verticalFlip = isUpsideDownCapture(target);
    }

    /** MACROSILICON 345f:2130 的 MJPEG 解码帧在真机上为上下颠倒；只对这颗设备补偿。 */
    private static boolean isUpsideDownCapture(DeviceScanner.Dev dev) {
        return dev != null && dev.kind == DeviceScanner.Kind.CAPTURE
                && dev.device != null
                && dev.device.getVendorId() == 0x345f
                && dev.device.getProductId() == 0x2130;
    }

    @Override public int width() { return width; }
    @Override public int height() { return height; }
    @Override public String state() { return state; }
    @Override public int fullReopens() { return reopenCount; }

    @Override
    public void start() throws Failure {
        if (running) {
            return;
        }
        if (target == null || target.device == null) {
            throw new Failure("没有可打开的 USB 设备");
        }
        UsbManager um = (UsbManager) appCtx.getSystemService(Context.USB_SERVICE);
        if (um == null || !um.hasPermission(target.device)) {
            throw new Failure("未获得 USB 授权");
        }

        running = true;
        frameCount = 0;
        width = 0;
        height = 0;
        state = "正在打开 UVC…";
        Diag.banner(appCtx, 0, 0, "libuvc start");
        Diag.log(appCtx, "libuvc start vid=0x"
                + Integer.toHexString(target.device.getVendorId())
                + " pid=0x" + Integer.toHexString(target.device.getProductId())
                + " perm=" + um.hasPermission(target.device));

        final USBMonitor m = new USBMonitor(appCtx, connectListener);
        monitor = m;
        try {
            m.register();
        } catch (Throwable t) {
            /* 注册热插拔广播失败不影响已授权设备的直接打开 */
            Log.w(TAG, "USBMonitor.register failed", t);
        }

        UsbDevice match = findDevice(m);
        if (match == null) {
            match = target.device;
        }
        usbDevice = match;
        try {
            Diag.log(appCtx, "libuvc requestPermission " + match.getDeviceName());
            m.requestPermission(match);
        } catch (Throwable t) {
            running = false;
            throw new Failure("申请打开 UVC 失败：" + t.getMessage());
        }
        startStats();
    }

    private UsbDevice findDevice(USBMonitor m) {
        try {
            List<UsbDevice> list = m.getDeviceList();
            if (list == null) {
                return null;
            }
            String wantName = target.device.getDeviceName();
            int vid = target.device.getVendorId();
            int pid = target.device.getProductId();
            UsbDevice fallback = null;
            for (UsbDevice d : list) {
                if (wantName != null && wantName.equals(d.getDeviceName())) {
                    return d;
                }
                if (d.getVendorId() == vid && d.getProductId() == pid) {
                    if (fallback == null) {
                        fallback = d;
                    }
                }
            }
            return fallback;
        } catch (Throwable t) {
            return null;
        }
    }

    private final USBMonitor.OnDeviceConnectListener connectListener =
            new USBMonitor.OnDeviceConnectListener() {
                @Override public void onAttach(UsbDevice device) { }

                @Override public void onDettach(UsbDevice device) {
                    state = "设备已拔出";
                    stopStats();
                }

                @Override
                public void onConnect(UsbDevice device, USBMonitor.UsbControlBlock ctrlBlock,
                                      boolean createNew) {
                    Diag.log(appCtx, "libuvc onConnect " + device.getDeviceName()
                            + " createNew=" + createNew);
                    openCamera(device, ctrlBlock);
                }

                @Override
                public void onDisconnect(UsbDevice device, USBMonitor.UsbControlBlock ctrlBlock) {
                    state = "设备已断开";
                    Diag.log(appCtx, "libuvc onDisconnect");
                    stopStats();
                    UVCCamera c = camera;
                    camera = null;
                    closeQuietly(c);
                }

                @Override public void onCancel(UsbDevice device) {
                    state = "USB 授权被取消";
                    Diag.log(appCtx, "libuvc permission onCancel");
                    stopStats();
                }
            };

    private void openCamera(UsbDevice device, USBMonitor.UsbControlBlock ctrlBlock) {
        if (!running) {
            return;
        }
        final UVCCamera cam = new UVCCamera();
        camera = cam;
        try {
            Diag.log(appCtx, "libuvc camera.open…");
            cam.open(ctrlBlock);
            Diag.log(appCtx, "libuvc camera.open ok");

            /* 关键：库默认 mCurrentFrameFormat=MJPEG(1)，getSupportedSizeList() 会按
               type=6(MJPEG) 过滤；这颗只有 YUY2(type=4)，所以在显式选成 YUYV 之前
               枚举结果必然为空——0.0.13 “枚举为空/读不到描述符”是这个过滤造成的假象。
               先把 native 原始 JSON（含全部 format type）打进诊断，再逐档协商。 */
            logRawSupported(cam);

            final boolean low = Prefs.getString(appCtx, Prefs.RESOLUTION, "auto").contains("low");
            final boolean capture = target != null
                    && target.kind == DeviceScanner.Kind.CAPTURE;
            Diag.log(appCtx, "libuvc path capture=" + capture
                    + " verticalFlip=" + verticalFlip);

            int wantW = 0;
            int wantH = 0;
            int wantFormat = -1;

            if (capture) {
                /* MACROSILICON 这类采集卡默认走 MJPEG 高分辨率；YUY2 1080p60 在 USB2 带宽下
                   基本不可用，旧自研栈又不支持 MJPEG 解码。libuvc 可在内部解 MJPEG→NV21。 */
                int[][] mjpegCandidates = low
                        ? new int[][]{{1280, 720}, {720, 480}, {640, 480}}
                        : new int[][]{{1920, 1080}, {1280, 720}, {720, 480}, {640, 480}};
                for (int[] c : mjpegCandidates) {
                    if (trySetSize(cam, c[0], c[1], UVCCamera.FRAME_FORMAT_MJPEG)) {
                        wantW = c[0];
                        wantH = c[1];
                        wantFormat = UVCCamera.FRAME_FORMAT_MJPEG;
                        break;
                    }
                }
                if (wantW == 0) {
                    int[][] yuyCandidates = {{640, 480}, {720, 480}, {1280, 720}};
                    for (int[] c : yuyCandidates) {
                        if (trySetSize(cam, c[0], c[1], UVCCamera.FRAME_FORMAT_YUYV)) {
                            wantW = c[0];
                            wantH = c[1];
                            wantFormat = UVCCamera.FRAME_FORMAT_YUYV;
                            break;
                        }
                    }
                }
            } else {
                /* 廉价内窥镜：优先低带宽档。320x240 是自研栈唯一短暂收到过负载的档，176 兜底。 */
                int[][] candidates = low
                        ? new int[][]{{320, 240}, {176, 144}}
                        : new int[][]{{320, 240}, {176, 144}, {640, 480},
                                      {640, 360}, {480, 360}, {352, 288}};
                for (int[] c : candidates) {
                    if (trySetSize(cam, c[0], c[1], UVCCamera.FRAME_FORMAT_YUYV)) {
                        wantW = c[0];
                        wantH = c[1];
                        wantFormat = UVCCamera.FRAME_FORMAT_YUYV;
                        break;
                    }
                }
            }

            if (wantW == 0 || wantFormat < 0) {
                throw new IllegalStateException(capture
                        ? "没有可协商的采集卡分辨率（MJPEG/YUYV 均失败）"
                        : "没有可协商的 YUYV 分辨率");
            }
            final boolean mjpeg = wantFormat == UVCCamera.FRAME_FORMAT_MJPEG;
            Diag.log(appCtx, "libuvc setPreviewSize(" + (mjpeg ? "MJPEG" : "YUYV")
                    + ") ok " + wantW + "x" + wantH);
            logSupportedSizes(cam, mjpeg);

            width = wantW;
            height = wantH;
            nv21Callback = mjpeg;
            firstFrameLogged = false;
            noFrameWarned = false;
            badLenLogged = false;
            earlyLogDumped = false;

            preparePreviewSink(wantW, wantH);
            cam.setPreviewDisplay(previewSinkSurface);
            Diag.log(appCtx, "libuvc preview sink=ImageReader " + wantW + "x" + wantH);

            final int callbackFormat = mjpeg
                    ? UVCCamera.PIXEL_FORMAT_NV21
                    : UVCCamera.PIXEL_FORMAT_RAW;
            cam.setFrameCallback(frameCallback, callbackFormat);
            Diag.log(appCtx, "libuvc frameCallback=" + (mjpeg ? "NV21(from MJPEG)" : "RAW(YUY2)")
                    + ", startPreview…");
            int startRet = startPreviewLogged(cam);
            Diag.log(appCtx, "libuvc nativeStartPreview ret=" + startRet);

            streamStartedAt = SystemClock.elapsedRealtime();
            state = "UVC 预览中 " + wantW + "×" + wantH;
            Diag.log(appCtx, "libuvc preview started " + wantW + "x" + wantH
                    + (low ? " low" : "") + (capture ? " capture" : " camera"));
        } catch (Throwable t) {
            Log.e(TAG, "openCamera failed", t);
            state = "UVC 打开失败：" + t.getMessage();
            Diag.log(appCtx, "libuvc open failed: " + t);
            closeQuietly(cam);
            if (camera == cam) {
                camera = null;
            }
            stopStats();
            listener.onState(state);
        }
    }

    /** 按指定 UVC 帧格式协商；min/max fps 给宽范围，让库选择合适间隔。 */
    private boolean trySetSize(UVCCamera cam, int w, int h, int frameFormat) {
        final String label = frameFormat == UVCCamera.FRAME_FORMAT_MJPEG ? "MJPEG" : "YUYV";
        try {
            cam.setPreviewSize(w, h, 1, 30, frameFormat, 1.0f);
            return true;
        } catch (Throwable t) {
            Diag.log(appCtx, "libuvc setPreviewSize(" + label + ") " + w + "x" + h
                    + " 失败: " + t.getMessage());
            return false;
        }
    }

    /** 建一个只负责被 native 预览线程填充的 ImageReader，并立刻取走图像防止缓冲队列堵死。 */
    private void preparePreviewSink(int w, int h) {
        releasePreviewSink();
        final ImageReader reader = ImageReader.newInstance(
                Math.max(1, w), Math.max(1, h), PixelFormat.RGBA_8888, 3);
        reader.setOnImageAvailableListener(r -> {
            Image image = null;
            try {
                image = r.acquireLatestImage();
            } catch (Throwable ignored) {
            } finally {
                if (image != null) {
                    try { image.close(); } catch (Throwable ignored) {}
                }
            }
        }, new Handler(Looper.getMainLooper()));
        previewSinkReader = reader;
        previewSinkSurface = reader.getSurface();
    }

    private void releasePreviewSink() {
        Surface s = previewSinkSurface;
        previewSinkSurface = null;
        if (s != null) {
            try { s.release(); } catch (Throwable ignored) {}
        }
        ImageReader r = previewSinkReader;
        previewSinkReader = null;
        if (r != null) {
            try { r.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 这个版本 UVCCamera.startPreview() 是 void，会吞掉 nativeStartPreview 的错误码；
     * 测试包直接反射调 native 方法，把返回值写进诊断。反射失败时退回公开 API。
     */
    private int startPreviewLogged(UVCCamera cam) {
        try {
            Field ptrField = UVCCamera.class.getDeclaredField("mNativePtr");
            ptrField.setAccessible(true);
            long ptr = ptrField.getLong(cam);
            Method m = UVCCamera.class.getDeclaredMethod(
                    "nativeStartPreview", long.class);
            m.setAccessible(true);
            Object ret = m.invoke(null, ptr);
            return ret instanceof Integer ? (Integer) ret : -998;
        } catch (Throwable t) {
            Diag.log(appCtx, "libuvc 反射 start 失败，退回公开 startPreview: " + t);
            try {
                cam.startPreview();
                return -1;
            } catch (Throwable t2) {
                Diag.log(appCtx, "libuvc startPreview 异常: " + t2);
                return -999;
            }
        }
    }

    /** native 直接给出的 JSON，包含所有格式（type=4 通常是 YUYV，6 是 MJPEG），不做过滤。 */
    private void logRawSupported(UVCCamera cam) {
        try {
            String raw = cam.getSupportedSize();
            if (raw == null || raw.isEmpty()) {
                Diag.log(appCtx, "libuvc raw supported=null/empty");
            } else {
                Diag.log(appCtx, "libuvc raw supported=" + raw);
            }
        } catch (Throwable t) {
            Diag.log(appCtx, "libuvc raw enum failed: " + t.getMessage());
        }
    }

    /** 必须在成功 setPreviewSize 之后调用：库会按当前 MJPEG/YUYV 格式过滤列表。 */
    private void logSupportedSizes(UVCCamera cam, boolean mjpeg) {
        try {
            List<Size> sizes = cam.getSupportedSizeList();
            if (sizes == null) {
                Diag.log(appCtx, "libuvc sizes=null " + (mjpeg ? "MJPEG" : "YUYV"));
                return;
            }
            StringBuilder sb = new StringBuilder("libuvc "
                    + (mjpeg ? "mjpeg" : "yuyv") + " sizes(" + sizes.size() + "):");
            for (Size s : sizes) {
                sb.append(' ').append(s.width).append('x').append(s.height)
                        .append("/ft").append(s.frame_type)
                        .append("/fps").append(java.util.Arrays.toString(s.fps));
            }
            Diag.log(appCtx, sb.toString());
        } catch (Throwable t) {
            Diag.log(appCtx, "libuvc enum sizes failed: " + t.getMessage());
        }
    }

    /** 在库枚举到的分辨率里选最接近目标 4:3 档的一项；优先 YUYV（frame_type 对应 YUYV）。 */
    private Size pickSupportedSize(UVCCamera cam, int wantW, int wantH) {
        try {
            List<Size> sizes = cam.getSupportedSizeList();
            if (sizes == null || sizes.isEmpty()) {
                return null;
            }
            Size best = null;
            int bestDist = Integer.MAX_VALUE;
            for (Size s : sizes) {
                if (s.width <= 0 || s.height <= 0) {
                    continue;
                }
                int dist = Math.abs(s.width - wantW) + Math.abs(s.height - wantH);
                if (dist < bestDist) {
                    bestDist = dist;
                    best = s;
                }
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    private final IFrameCallback frameCallback = new IFrameCallback() {
        @Override
        public void onFrame(ByteBuffer buf) {
            if (!running || buf == null || width <= 0 || height <= 0) {
                return;
            }
            final int w = width;
            final int h = height;
            final boolean nv21 = nv21Callback;
            final int yuyLen = w * h * 2;
            final int nvLen = w * h * 3 / 2;
            final int expectLen = nv21 ? nvLen : yuyLen;
            final int bufRem = buf.remaining();
            if (!firstFrameLogged) {
                firstFrameLogged = true;
                Diag.log(appCtx, "libuvc first " + (nv21 ? "NV21" : "RAW")
                        + " callback " + w + "x" + h
                        + " remaining=" + bufRem + " expect=" + expectLen);
            }
            if (bufRem < expectLen) {
                if (!badLenLogged) {
                    badLenLogged = true;
                    Diag.log(appCtx, "libuvc 帧长度不足 remaining=" + bufRem
                            + " 需要=" + expectLen + "(" + (nv21 ? "NV21" : "YUY2") + ")");
                }
                return;
            }
            final CamSource.Listener l = listener;
            synchronized (frameLock) {
                if (yuy2Buf == null || yuy2Buf.length < yuyLen) {
                    yuy2Buf = new byte[yuyLen];
                }
                if (nv21) {
                    if (nv21Buf == null || nv21Buf.length < nvLen) {
                        nv21Buf = new byte[nvLen];
                    }
                    buf.get(nv21Buf, 0, nvLen);
                    nv21ToYuy2(nv21Buf, yuy2Buf, w, h);
                } else {
                    buf.get(yuy2Buf, 0, yuyLen);
                }
                if (verticalFlip) {
                    flipYuy2Rows(yuy2Buf, w, h);
                }
                frameCount++;
                l.onFrame(yuy2Buf, yuyLen, w, h);
            }
        }
    };

    /**
     * NV21（Y 平面 + VU 交错色度，4:2:0）转 YUY2/YUYV（Y0 U Y1 V，4:2:2）。
     * 色度在垂直方向上两行共享；水平方向每两个 Y 共享一组 U/V。
     */
    private static void nv21ToYuy2(byte[] nv21, byte[] yuy2, int w, int h) {
        final int ySize = w * h;
        for (int row = 0; row < h; row++) {
            int yRow = row * w;
            int outRow = row * w * 2;
            int chromaRow = (row >> 1) * w; // NV21 色度平面每行 w 字节（V,U 对）
            for (int x = 0; x < w; x += 2) {
                int y0 = nv21[yRow + x] & 0xff;
                int y1 = nv21[yRow + x + 1] & 0xff;
                int c = ySize + chromaRow + x;
                int v = nv21[c] & 0xff;       // NV21: V 在前
                int u = nv21[c + 1] & 0xff;   // U 在后
                int o = outRow + x * 2;
                yuy2[o] = (byte) y0;
                yuy2[o + 1] = (byte) u;
                yuy2[o + 2] = (byte) y1;
                yuy2[o + 3] = (byte) v;
            }
        }
    }

    /** YUY2 按行上下翻转；整行搬运可保留行内 Y/U/V 字节顺序。仅特定采集棒调用。 */
    private void flipYuy2Rows(byte[] yuy2, int w, int h) {
        final int rowBytes = w * 2;
        if (flipRowBuf == null || flipRowBuf.length < rowBytes) {
            flipRowBuf = new byte[rowBytes];
        }
        for (int top = 0, bottom = (h - 1) * rowBytes;
             top < bottom;
             top += rowBytes, bottom -= rowBytes) {
            System.arraycopy(yuy2, top, flipRowBuf, 0, rowBytes);
            System.arraycopy(yuy2, bottom, yuy2, top, rowBytes);
            System.arraycopy(flipRowBuf, 0, yuy2, bottom, rowBytes);
        }
    }

    private void startStats() {
        stopStats();
        statsThread = new Thread(() -> {
            long lastFrames = 0;
            long lastAt = SystemClock.elapsedRealtime();
            while (running) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
                if (!running) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                long f = frameCount;
                float fps = (f - lastFrames) * 1000f / Math.max(1, now - lastAt);
                lastFrames = f;
                lastAt = now;
                if (f == 0 && streamStartedAt > 0 && !earlyLogDumped
                        && now - streamStartedAt > 5000) {
                    earlyLogDumped = true;
                    dumpNativeLogs("5s无帧");
                }
                if (f == 0 && streamStartedAt > 0 && !noFrameWarned
                        && now - streamStartedAt > 8000) {
                    noFrameWarned = true;
                    state = "已连接但暂无视频数据，建议拔插摄像头后重试";
                    Diag.log(appCtx, "libuvc 8s 无有效帧 " + width + "x" + height
                            + "：协商成功但无回调，多为设备流状态卡死/带宽或厂商私有使能，需物理重插或对照原厂App");
                    try {
                        listener.onState(state);
                    } catch (Throwable ignored) {
                    }
                }
                try {
                    listener.onStats(fps, (int) Math.min(Integer.MAX_VALUE, f), 0);
                } catch (Throwable ignored) {
                }
            }
        }, "camport-uvc-lib-stats");
        statsThread.setPriority(Thread.NORM_PRIORITY - 1);
        statsThread.start();
    }

    private void stopStats() {
        Thread t = statsThread;
        statsThread = null;
        if (t != null) {
            t.interrupt();
        }
    }

    /**
     * 不接 ADB 时，把本进程能读到的 logcat 里 UVC/USB/native 关键行落进诊断报告。
     * 多数 Android 版本只允许普通应用读自己进程的日志；若系统直接拒绝，也把异常写进报告。
     */
    private void dumpNativeLogs(final String reason) {
        Thread t = new Thread(() -> {
            Process p = null;
            try {
                p = new ProcessBuilder("logcat", "-d", "-v", "brief", "-t", "1200")
                        .redirectErrorStream(true)
                        .start();
                final Deque<String> tail = new ArrayDeque<>();
                final java.util.ArrayList<String> matched = new java.util.ArrayList<>();
                int total = 0;
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        total++;
                        tail.addLast(line);
                        while (tail.size() > 40) {
                            tail.removeFirst();
                        }
                        String low = line.toLowerCase(Locale.ROOT);
                        if (low.contains("uvc") || low.contains("usb") || low.contains("isoc")
                                || low.contains("libusb") || low.contains("campport")
                                || low.contains("camport") || low.contains("uvccamera")
                                || low.contains("usbdevice") || low.contains("bulk")) {
                            if (matched.size() < 120) {
                                matched.add(line);
                            }
                        }
                    }
                }
                int code = p.waitFor();
                Diag.log(appCtx, "libuvc logcat[" + reason + "] exit=" + code
                        + " total=" + total + " matched=" + matched.size());
                if (matched.isEmpty()) {
                    Diag.log(appCtx, "libuvc logcat 无 UVC 关键行，附最后最多40行：");
                    for (String s : tail) {
                        Diag.log(appCtx, "  | " + s);
                    }
                } else {
                    for (String s : matched) {
                        Diag.log(appCtx, "  | " + s);
                    }
                }
            } catch (Throwable e) {
                Diag.log(appCtx, "libuvc logcat 读取失败[" + reason + "]: " + e);
            } finally {
                if (p != null) {
                    try { p.destroy(); } catch (Throwable ignored) {}
                }
            }
        }, "camport-logcat-dump");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void stop() {
        running = false;
        stopStats();
        UVCCamera c = camera;
        camera = null;
        closeQuietly(c);
        USBMonitor m = monitor;
        monitor = null;
        if (m != null) {
            try { m.unregister(); } catch (Throwable ignored) {}
            try { m.destroy(); } catch (Throwable ignored) {}
        }
        state = "已停止";
    }

    @Override
    public void reconnectUsb() {
        reopenCount++;
        Diag.log(appCtx, "libuvc manual reconnect #" + reopenCount);
        final int seq = reopenCount;
        Thread t = new Thread(() -> {
            running = false;
            stopStats();
            UVCCamera c = camera;
            camera = null;
            closeQuietly(c);
            USBMonitor m = monitor;
            monitor = null;
            if (m != null) {
                try { m.unregister(); } catch (Throwable ignored) {}
                try { m.destroy(); } catch (Throwable ignored) {}
            }
            SystemClock.sleep(800);
            try {
                start();
            } catch (Exception e) {
                state = "重连失败：" + e.getMessage();
                Diag.log(appCtx, "libuvc reconnect #" + seq + " failed: " + e);
                listener.onState(state);
            }
        }, "camport-uvc-reopen");
        t.start();
    }

    private void closeQuietly(UVCCamera c) {
        if (c != null) {
            try { c.setFrameCallback(null, 0); } catch (Throwable ignored) {}
            try { c.stopPreview(); } catch (Throwable ignored) {}
            try { c.close(); } catch (Throwable ignored) {}
        }
        releasePreviewSink();
    }

    public static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }
}
