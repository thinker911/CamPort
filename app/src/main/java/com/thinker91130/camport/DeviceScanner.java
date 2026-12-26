package com.thinker91130.camport;

import android.content.Context;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 扫描 USB 设备并判定类型：只有视频接口的当作摄像头（竖屏），带音频或名称像采集卡的当作采集卡（横屏）。
 */
public final class DeviceScanner {

    public enum Kind {CAMERA, CAPTURE}

    public static final class Dev {
        public final UsbDevice device;
        public final Kind kind;
        public final String label;
        public final boolean hasIsoVideo;
        public final boolean hasBulkVideo;
        public final int bulkMaxPacket;

        Dev(UsbDevice device, Kind kind, String label, boolean isoTx, boolean bulk, int maxPacket) {
            this.device = device;
            this.kind = kind;
            this.label = label;
            this.hasIsoVideo = isoTx;
            this.hasBulkVideo = bulk;
            this.bulkMaxPacket = maxPacket;
        }

        public boolean isIso() {
            return hasIsoVideo && !hasBulkVideo;
        }
    }

    private DeviceScanner() {
    }

    public static List<Dev> scan(Context ctx) {
        List<Dev> result = new ArrayList<>();
        UsbManager manager = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (manager == null) {
            return result;
        }
        for (UsbDevice device : manager.getDeviceList().values()) {
            Dev dev = classify(device);
            if (dev != null) {
                result.add(dev);
            }
        }
        return result;
    }

    public static Dev primary(Context ctx) {
        List<Dev> list = scan(ctx);
        return list.isEmpty() ? null : list.get(0);
    }

    private static Dev classify(UsbDevice device) {
        boolean video = false;
        boolean audio = false;
        boolean iso = false;
        boolean bulk = false;
        int bulkPacket = 0;

        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface itf = device.getInterface(i);
            int cls = itf.getInterfaceClass();
            if (cls == UsbConstants.USB_CLASS_VIDEO) {
                video = true;
            }
            if (cls == UsbConstants.USB_CLASS_AUDIO) {
                audio = true;
            }
            for (int e = 0; e < itf.getEndpointCount(); e++) {
                UsbEndpoint ep = itf.getEndpoint(e);
                if (cls != UsbConstants.USB_CLASS_VIDEO || (ep.getAddress() & 0x80) == 0) {
                    continue;
                }
                if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_ISOC) {
                    iso = true;
                } else if (ep.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    bulk = true;
                    bulkPacket = Math.max(bulkPacket, ep.getMaxPacketSize());
                }
            }
        }

        if (!video) {
            return null;
        }

        String name = safe(device.getProductName());
        String maker = safe(device.getManufacturerName());
        String joined = (name + " " + maker).toLowerCase(Locale.US);
        boolean nameLooksCapture = joined.contains("capture")
                || joined.contains("video")
                || joined.contains("hdmi")
                || joined.contains("macro")
                || joined.contains("grabber");

        /* Bulk-only UVC video endpoints are treated as HDMI/capture devices even
           when a generic adapter exposes neither an audio interface nor a useful USB name. */
        Kind kind = (audio || nameLooksCapture || (bulk && !iso))
                ? Kind.CAPTURE : Kind.CAMERA;
        String label = name.isEmpty() ? "USB 设备" : name;
        return new Dev(device, kind, label, iso, bulk, bulkPacket);
    }

    private static String safe(String value) {
        try {
            return value == null ? "" : value;
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------- 诊断报告 ----------------

    public static String buildReport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("CamPort 诊断报告\n");
        sb.append("时间 ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("版本 ").append(BuildConfig.VERSION_NAME)
                .append(" (versionCode ").append(BuildConfig.VERSION_CODE)
                .append(")  包名 ").append(ctx.getPackageName()).append('\n');
        sb.append(Diag.runtimeReport(ctx)).append('\n');

        sb.append("==== 一、偏好设置 ====\n");
        sb.append(Diag.prefsReport(ctx)).append('\n');

        sb.append("==== 二、Camera2 相机 ====\n");
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        try {
            String[] ids = cm.getCameraIdList();
            sb.append("数量 ").append(ids.length).append('\n');
            for (String id : ids) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                sb.append("id=").append(id).append("  facing=").append(facing == null ? "?" : facing).append('\n');
            }
        } catch (Throwable t) {
            sb.append("读取失败 ").append(t).append('\n');
        }

        sb.append("\n==== 三、USB 设备 ====\n");
        UsbManager um = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        if (um == null || um.getDeviceList().isEmpty()) {
            sb.append("未发现设备\n");
        } else {
            for (UsbDevice device : um.getDeviceList().values()) {
                try {
                    sb.append("设备 ").append(device.getDeviceName()).append('\n');
                    sb.append("  VID=0x").append(Integer.toHexString(device.getVendorId()))
                            .append(" PID=0x").append(Integer.toHexString(device.getProductId()))
                            .append(" class=").append(device.getDeviceClass()).append('\n');
                    sb.append("  产品 ").append(safeOr(device.getProductName()))
                            .append(" | 厂商 ").append(safeOr(device.getManufacturerName()))
                            .append(" | 已授权 ").append(um.hasPermission(device) ? "是" : "否").append('\n');
                    int bcd = UvcDescriptors.readBcdUSB(um, device);
                    if (bcd != 0) {
                        sb.append("  USB 版本 ").append((bcd >> 8) & 0xFF).append('.')
                                .append(String.format(Locale.US, "%02d", bcd & 0xFF)).append('\n');
                    }
                    for (int i = 0; i < device.getInterfaceCount(); i++) {
                        UsbInterface itf = device.getInterface(i);
                        sb.append("  接口 id=").append(itf.getId())
                                .append(" alt=").append(itf.getAlternateSetting())
                                .append(" class=").append(itf.getInterfaceClass())
                                .append(" sub=").append(itf.getInterfaceSubclass())
                                .append(" 端点数=").append(itf.getEndpointCount()).append('\n');
                        for (int e = 0; e < itf.getEndpointCount(); e++) {
                            UsbEndpoint ep = itf.getEndpoint(e);
                            sb.append("    端点 0x").append(Integer.toHexString(ep.getAddress()))
                                    .append((ep.getAddress() & 0x80) != 0 ? " IN" : " OUT")
                                    .append(" type=").append(typeName(ep.getType()))
                                    .append(" maxPacket=").append(ep.getMaxPacketSize())
                                    .append(" interval=").append(ep.getInterval()).append('\n');
                        }
                    }
                    Dev dev = classify(device);
                    if (dev != null) {
                        sb.append("  判定 ").append(dev.kind == Kind.CAPTURE ? "采集卡（横屏）" : "摄像头（竖屏）")
                                .append(dev.isIso() ? " 等时传输" : " 批量传输").append('\n');
                    }
                    if (um.hasPermission(device)) {
                        byte[] raw = UvcDescriptors.readConfig(um, device);
                        UvcDescriptors.Info uvc = UvcDescriptors.parse(raw);
                        sb.append("  UVC 描述符:\n");
                        for (String line : UvcDescriptors.report(uvc).split("\n")) {
                            sb.append("    ").append(line).append('\n');
                        }
                        int epRaw = uvc.endpointMaxPacket;
                        if (epRaw > 0) {
                            int base = epRaw & 0x7FF;
                            int mult = 1 + ((epRaw >> 11) & 3);
                            sb.append("  端点解码 raw=").append(epRaw)
                                    .append(" base=").append(base)
                                    .append(" mult=").append(mult)
                                    .append(" payload=").append(base * mult).append('\n');
                        }
                        sb.append("  原始描述符 hex (").append(raw == null ? 0 : raw.length)
                                .append(" 字节):\n");
                        for (String line : hexDump(raw).split("\n")) {
                            sb.append("    ").append(line).append('\n');
                        }
                    } else {
                        sb.append("  （未授权，跳读 UVC 描述符）\n");
                    }
                } catch (Throwable t) {
                    sb.append("  读取失败 ").append(t).append('\n');
                }
                sb.append('\n');
            }
        }

        sb.append("\n==== 四、会话状态 ====\n");
        sb.append(Diag.sessionReport()).append('\n');

        String session = Diag.read(ctx);
        if (session != null) {
            sb.append("==== 五、采集日志 ====\n");
            String[] lines = session.split("\n");
            sb.append("（共 ").append(lines.length).append(" 行，附最近 200 行）\n");
            int from = Math.max(0, lines.length - 200);
            for (int k = from; k < lines.length; k++) {
                sb.append(lines[k]).append('\n');
            }
            sb.append('\n');
        }

        String crash = CrashLog.read(ctx);
        if (crash != null) {
            sb.append("==== 六、上次崩溃 ====\n");
            int n = 0;
            for (String line : crash.split("\n")) {
                if (n++ >= 40) {
                    sb.append("    …（栈已截断，完整见私有目录 ").append(CrashLog.class.getSimpleName()).append("）\n");
                    break;
                }
                sb.append(line).append('\n');
            }
        }
        sb.append("==== 七、显示 ====\n");
        sb.append(Diag.display()).append('\n');
        return sb.toString();
    }

    private static String hexDump(byte[] data) {
        if (data == null || data.length == 0) {
            return "（读取失败）";
        }
        int limit = data.length;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            sb.append(String.format(Locale.US, "%02X", data[i]));
            if ((i & 15) == 15) {
                sb.append('\n');
            } else {
                sb.append(' ');
            }
        }
        if (data.length > limit) {
            sb.append("… 共 ").append(data.length).append(" 字节");
        }
        return sb.toString();
    }

    private static String safeOr(String value) {
        return value == null || value.isEmpty() ? "—" : value;
    }

    private static String typeName(int type) {
        switch (type) {
            case UsbConstants.USB_ENDPOINT_XFER_CONTROL:
                return "CONTROL(0)";
            case UsbConstants.USB_ENDPOINT_XFER_ISOC:
                return "ISOC(1)";
            case UsbConstants.USB_ENDPOINT_XFER_BULK:
                return "BULK(2)";
            case UsbConstants.USB_ENDPOINT_XFER_INT:
                return "INT(3)";
            default:
                return String.valueOf(type);
        }
    }
}
