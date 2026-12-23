package com.thinker91130.camport;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;
import android.util.Log;

import java.util.List;

/**
 * UVC 会话：解析描述符 → 选格式与帧 → probe/commit → 交给 native 开流 → 攒帧回调。
 * 目前只走 YUY2（等时或批量），MJPEG 尚未接解码。
 */
public final class UvcSession {

    private static final String TAG = "CamPortUvc";

    public interface Listener {
        void onFrame(byte[] data, int length, int width, int height);

        void onStats(float fps, int frames, int drops);

        void onState(String message);
    }

    private final Context context;
    private final DeviceScanner.Dev target;
    private final Listener listener;

    private UsbDeviceConnection connection;
    private Thread worker;
    private volatile boolean running;
    private int width;
    private int height;
    private String state = "";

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

    /** 开流失败时给出原因，便于界面提示。 */
    public static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    private Failure fail(String message) {
        Diag.log(context, "FAIL " + message);
        return new Failure(message);
    }

    public void start() throws Failure {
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
                if (ep.getType() == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_ISOC
                        || ep.getType() == android.hardware.usb.UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    streamIf = itf;
                    streamEp = ep;
                    break;
                }
            }
        }
        if (streamIf == null || streamEp == null) {
            throw fail("没有可用的视频流端点");
        }

        byte[] raw = UvcDescriptors.readConfig(manager, device);
        UvcDescriptors.Info info = UvcDescriptors.parse(raw);
        Diag.log(context, "vs=" + info.vsInterface + " alt=" + info.vsAlt + " ep=0x"
                + Integer.toHexString(info.endpointAddress) + " formats=" + info.formats.size()
                + " rawLen=" + (raw == null ? -1 : raw.length));
        if (!info.valid()) {
            throw fail("UVC 描述符解析失败");
        }

        UvcDescriptors.Format format = null;
        for (UvcDescriptors.Format f : info.formats) {
            if (!f.mjpeg && !f.frames.isEmpty()) {
                format = f;
                break;
            }
        }
        if (format == null) {
            throw fail("设备只提供 MJPEG，解码尚未实现");
        }

        UvcDescriptors.Frame frame = pickFrame(format);
        if (frame == null) {
            throw fail("没有匹配的画面尺寸");
        }

        int interval = pickInterval(frame);
        width = frame.width;
        height = frame.height;
        int frameSize = width * height * 2;

        connection = manager.openDevice(device);
        if (connection == null) {
            throw fail("打开设备失败");
        }

        Diag.log(context, "pick format=" + format.index + (format.mjpeg ? " MJPEG" : " YUY2")
                + " frame=" + frame.index + " " + width + "x" + height + " interval=" + interval);

        int maxPayload = streamEp.getMaxPacketSize();
        boolean negotiated = negotiate(connection, streamIf.getId(), format.index, frame.index,
                interval, frameSize, maxPayload);
        state = negotiated ? "probe 已提交" : "probe 被拒，仍尝试开流";

        int urbs = 12;
        int packets = 8;
        int started = UvcIsoc.start(connection.getFileDescriptor(), streamIf.getId(),
                streamIf.getAlternateSetting(), streamEp.getAddress(), maxPayload,
                frameSize, urbs, packets);
        if (started <= 0) {
            close();
            throw fail("native 开流失败（" + started + "）");
        }
        Diag.log(context, "started urbs=" + started + " iface=" + streamIf.getId() + " alt="
                + streamIf.getAlternateSetting() + " ep=0x"
                + Integer.toHexString(streamEp.getAddress()) + " maxPacket=" + maxPayload
                + " frameCap=" + frameSize);
        Log.i(TAG, "stream started urbs=" + started + " " + width + "x" + height
                + " interval=" + interval);

        running = true;
        worker = new Thread(() -> loop(frameSize), "camport-frames");
        worker.start();
    }

    public void stop() {
        running = false;
        Thread t = worker;
        worker = null;
        if (t != null) {
            try {
                t.join(600);
            } catch (InterruptedException ignored) {
            }
        }
        UvcIsoc.stop();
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

    private UvcDescriptors.Frame pickFrame(UvcDescriptors.Format format) {
        UvcDescriptors.Frame best = null;
        int bestScore = Integer.MAX_VALUE;
        for (UvcDescriptors.Frame f : format.frames) {
            long area = (long) f.width * f.height;
            if (area > 1920L * 1080L) {
                continue;
            }
            int score = (int) Math.abs(area - 640L * 480L);
            if (score < bestScore) {
                bestScore = score;
                best = f;
            }
        }
        return best;
    }

    private int pickInterval(UvcDescriptors.Frame frame) {
        for (int value : frame.intervals) {
            if (value > 0 && value <= 333333) {
                return value;
            }
        }
        return frame.defaultInterval > 0 ? frame.defaultInterval : 333333;
    }

    /** UVC probe/commit，结构 26 字节（UVC 1.0/1.1 到 dwMaxPayloadTransferSize）。 */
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
        if (controlRead(conn, 0xA1, 0x81, 0x0100, iface, reply)) {
            Log.i(TAG, "probe cur frame=" + (reply[3] & 0xFF)
                    + " interval=" + getInt(reply, 4) + " maxFrame=" + getInt(reply, 18)
                    + " maxPayload=" + getInt(reply, 22));
            System.arraycopy(reply, 0, probe, 0, 26);
        }
        boolean committed = control(conn, 0x21, 0x01, 0x0200, iface, probe);
        Diag.log(context, "probe set=" + ok + " commit=" + committed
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
            Log.w(TAG, "control failed " + t);
            return false;
        }
    }

    private boolean controlRead(UsbDeviceConnection conn, int requestType, int request, int value,
                                int index, byte[] data) {
        try {
            int r = conn.controlTransfer(requestType, request, value, index, data, data.length, 1000);
            return r > 0;
        } catch (Throwable t) {
            Log.w(TAG, "control read failed " + t);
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

    private void loop(int frameSize) {
        byte[] buffer = new byte[frameSize];
        int frames = 0;
        long windowStart = SystemClock.elapsedRealtime();
        int windowFrames = 0;
        int lastReported = 0;
        while (running) {
            int n = UvcIsoc.poll(buffer);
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

            long now = SystemClock.elapsedRealtime();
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
