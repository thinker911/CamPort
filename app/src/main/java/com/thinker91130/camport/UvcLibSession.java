package com.thinker91130.camport;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.util.Log;

import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.USBMonitor;
import com.serenegiant.usb.UVCCamera;

import java.nio.ByteBuffer;
import java.util.List;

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
    private volatile String state = "未启动";
    private int reopenCount;

    private long frameCount;
    private Thread statsThread;

    /* 帧回调在库自己的取流线程序上；转换缓冲复用，回调内同步分发给下游（与旧 UvcSession 一致）。 */
    private final Object frameLock = new Object();
    private byte[] nv21Buf;
    private byte[] yuy2Buf;

    public UvcLibSession(Context context, DeviceScanner.Dev target, CamSource.Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.target = target;
        this.listener = listener;
        this.usbDevice = target != null ? target.device : null;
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
                    openCamera(device, ctrlBlock);
                }

                @Override
                public void onDisconnect(UsbDevice device, USBMonitor.UsbControlBlock ctrlBlock) {
                    state = "设备已断开";
                    stopStats();
                    UVCCamera c = camera;
                    camera = null;
                    closeQuietly(c);
                }

                @Override public void onCancel(UsbDevice device) {
                    state = "USB 授权被取消";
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
            cam.open(ctrlBlock);

            final boolean low = Prefs.getString(appCtx, Prefs.RESOLUTION, "auto").contains("low");
            int wantW = low ? 320 : 640;
            int wantH = low ? 240 : 480;
            if (!trySetSize(cam, wantW, wantH)) {
                Size picked = pickSupportedSize(cam, wantW, wantH);
                if (picked != null) {
                    cam.setPreviewSize(picked.width, picked.height);
                    wantW = picked.width;
                    wantH = picked.height;
                } else {
                    cam.setPreviewSize(UVCCamera.DEFAULT_PREVIEW_WIDTH,
                            UVCCamera.DEFAULT_PREVIEW_HEIGHT);
                    wantW = UVCCamera.DEFAULT_PREVIEW_WIDTH;
                    wantH = UVCCamera.DEFAULT_PREVIEW_HEIGHT;
                }
            }

            cam.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21);
            cam.startPreview();

            width = wantW;
            height = wantH;
            state = "UVC 预览中 " + wantW + "×" + wantH;
            Diag.log(appCtx, "libuvc preview started " + wantW + "x" + wantH
                    + (low ? " low" : ""));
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

    private boolean trySetSize(UVCCamera cam, int w, int h) {
        try {
            cam.setPreviewSize(w, h);
            return true;
        } catch (Throwable t) {
            return false;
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
            final int nvLen = w * h * 3 / 2;
            if (buf.remaining() < nvLen) {
                return;
            }
            final CamSource.Listener l = listener;
            synchronized (frameLock) {
                if (nv21Buf == null || nv21Buf.length < nvLen) {
                    nv21Buf = new byte[nvLen];
                    yuy2Buf = new byte[w * h * 2];
                }
                buf.get(nv21Buf, 0, nvLen);
                try {
                    nv21ToYuy2(nv21Buf, yuy2Buf, w, h);
                } catch (ArrayIndexOutOfBoundsException oob) {
                    return;
                }
                frameCount++;
                l.onFrame(yuy2Buf, w * h * 2, w, h);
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

    private static void closeQuietly(UVCCamera c) {
        if (c == null) {
            return;
        }
        try { c.setFrameCallback(null, 0); } catch (Throwable ignored) {}
        try { c.stopPreview(); } catch (Throwable ignored) {}
        try { c.close(); } catch (Throwable ignored) {}
    }

    public static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }
}
