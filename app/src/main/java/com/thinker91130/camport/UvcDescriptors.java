package com.thinker91130.camport;

import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析 UVC 描述符：VC 里的终端/处理单元 ID，VS 里的格式与帧尺寸。
 * 通过 GET_DESCRIPTOR(CONFIGURATION) 读回原始描述符自己解析（Android 的 UsbDevice 不暴露 class-specific 描述符）。
 */
public final class UvcDescriptors {

    public static final class Frame {
        public final int index;
        public final int width;
        public final int height;
        public final int maxBitRate;
        public final int maxFrameSize;
        public final int defaultInterval;
        public final int intervalType;
        public final List<Integer> intervals = new ArrayList<>();

        Frame(int index, int width, int height, int maxBitRate, int maxFrameSize,
              int defaultInterval, int intervalType) {
            this.index = index;
            this.width = width;
            this.height = height;
            this.maxBitRate = maxBitRate;
            this.maxFrameSize = maxFrameSize;
            this.defaultInterval = defaultInterval;
            this.intervalType = intervalType;
        }

        public int fps() {
            return defaultInterval > 0 ? Math.round(10000000f / defaultInterval) : 0;
        }
    }

    public static final class Format {
        public final int index;
        public final boolean mjpeg;
        public final int bitsPerPixel;
        public final int defaultFrameIndex;
        public final List<Frame> frames = new ArrayList<>();

        Format(int index, boolean mjpeg, int bitsPerPixel, int defaultFrameIndex) {
            this.index = index;
            this.mjpeg = mjpeg;
            this.bitsPerPixel = bitsPerPixel;
            this.defaultFrameIndex = defaultFrameIndex;
        }

        public String name() {
            return mjpeg ? "MJPEG" : "YUY2";
        }
    }

    public static final class Info {
        public int vcInterface = -1;
        public int vsInterface = -1;
        public int vsAlt = -1;
        public int bcdUVC;
        public int terminalId = -1;
        public int terminalType;
        public int processingUnitId = -1;
        public int processingSourceId = -1;
        public int streamLink = -1;
        public int endpointAddress;
        public int endpointMaxPacket;
        public final List<Format> formats = new ArrayList<>();

        public boolean valid() {
            return vsInterface >= 0 && !formats.isEmpty();
        }
    }

    private UvcDescriptors() {
    }

    // ---------------- 读取 ----------------

    public static byte[] readConfig(UsbManager manager, UsbDevice device) {
        UsbDeviceConnection conn = null;
        try {
            conn = manager.openDevice(device);
            if (conn == null) {
                return null;
            }
            return readConfig(conn);
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) {
                conn.close();
            }
        }
    }

    /** 读设备描述符里的 bcdUSB（版本号），失败返回 0。用于判断设备是全速/高速/超速。 */
    public static int readBcdUSB(UsbManager manager, UsbDevice device) {
        UsbDeviceConnection conn = null;
        try {
            conn = manager.openDevice(device);
            if (conn == null) {
                return 0;
            }
            byte[] d = new byte[18];
            int n = conn.controlTransfer(0x80, 0x06, 0x0100, 0, d, d.length, 1000);
            if (n < 3) {
                return 0;
            }
            return (d[2] & 0xFF) | ((d[3] & 0xFF) << 8);
        } catch (Throwable t) {
            return 0;
        } finally {
            if (conn != null) {
                conn.close();
            }
        }
    }

    /** 复用已经打开的连接读配置描述符，避免在开流时再开一个 handle 抢设备 */
    public static byte[] readConfig(UsbDeviceConnection conn) {
        try {
            if (conn == null) {
                return null;
            }
            byte[] head = new byte[9];
            int n = conn.controlTransfer(0x80, 0x06, 0x0200, 0, head, head.length, 1000);
            if (n < 9) {
                return null;
            }
            int total = (head[2] & 0xFF) | ((head[3] & 0xFF) << 8);
            if (total < 9 || total > 65535) {
                return null;
            }
            byte[] data = new byte[total];
            n = conn.controlTransfer(0x80, 0x06, 0x0200, 0, data, total, 2000);
            return n >= 9 ? data : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ---------------- 解析 ----------------

    public static Info parse(byte[] data) {
        Info info = new Info();
        if (data == null || data.length < 9) {
            return info;
        }
        int curClass = -1;
        int curSub = -1;
        Format lastFormat = null;

        int i = 0;
        while (i + 1 < data.length) {
            int len = data[i] & 0xFF;
            if (len == 0 || i + len > data.length) {
                break;
            }
            int type = data[i + 1] & 0xFF;

            if (type == 0x04 && len >= 9) {
                int number = data[i + 2] & 0xFF;
                int alt = data[i + 3] & 0xFF;
                int numEp = data[i + 4] & 0xFF;
                curClass = data[i + 5] & 0xFF;
                curSub = data[i + 6] & 0xFF;
                if (curClass == 14 && curSub == 1) {
                    info.vcInterface = number;
                } else if (curClass == 14 && curSub == 2) {
                    if (numEp > 0) {
                        info.vsInterface = number;
                        info.vsAlt = alt;
                    } else if (info.vsInterface < 0) {
                        info.vsInterface = number;
                        info.vsAlt = alt;
                    }
                }
            } else if (type == 0x05 && len >= 7) {
                if (curClass == 14 && curSub == 2) {
                    int addr = data[i + 2] & 0xFF;
                    if ((addr & 0x80) != 0) {
                        info.endpointAddress = addr;
                        info.endpointMaxPacket = (data[i + 4] & 0xFF) | ((data[i + 5] & 0xFF) << 8);
                    }
                }
            } else if (type == 0x24 && len >= 3) {
                int sub = data[i + 2] & 0xFF;
                if (curClass == 14 && curSub == 1) {
                    parseControl(data, i, len, sub, info);
                } else if (curClass == 14 && curSub == 2) {
                    lastFormat = parseStreaming(data, i, len, sub, info, lastFormat);
                }
            }

            i += len;
        }
        return info;
    }

    private static void parseControl(byte[] d, int i, int len, int sub, Info info) {
        switch (sub) {
            case 0x01: // VC interface header
                if (len >= 13) {
                    info.bcdUVC = u16(d, i + 3);
                }
                break;
            case 0x02: // input terminal
                if (len >= 8 && info.terminalId < 0) {
                    info.terminalId = d[i + 3] & 0xFF;
                    info.terminalType = u16(d, i + 4);
                }
                break;
            case 0x04: // camera terminal
                if (len >= 8) {
                    info.terminalId = d[i + 3] & 0xFF;
                    info.terminalType = u16(d, i + 4);
                }
                break;
            case 0x05: // processing unit
                if (len >= 8) {
                    info.processingUnitId = d[i + 3] & 0xFF;
                    info.processingSourceId = d[i + 4] & 0xFF;
                }
                break;
            default:
                break;
        }
    }

    private static Format parseStreaming(byte[] d, int i, int len, int sub, Info info, Format last) {
        switch (sub) {
            case 0x01: // VS input header
                if (len >= 13) {
                    info.streamLink = d[i + 8] & 0xFF;
                    int addr = d[i + 6] & 0xFF;
                    if (info.endpointAddress == 0 && addr != 0) {
                        info.endpointAddress = addr;
                    }
                }
                break;
            case 0x04: // uncompressed format
                if (len >= 27) {
                    Format f = new Format(d[i + 3] & 0xFF, false, d[i + 21] & 0xFF, d[i + 22] & 0xFF);
                    info.formats.add(f);
                    return f;
                }
                break;
            case 0x05: // uncompressed frame
                if (last != null && !last.mjpeg && len >= 26) {
                    addFrame(last, d, i, 26, true);
                }
                break;
            case 0x06: // mjpeg format
                if (len >= 11) {
                    Format f = new Format(d[i + 3] & 0xFF, true, 0, d[i + 6] & 0xFF);
                    info.formats.add(f);
                    return f;
                }
                break;
            case 0x07: // mjpeg frame（与未压缩同样带 dwMaxVideoFrameBufferSize）
                if (last != null && last.mjpeg && len >= 26) {
                    addFrame(last, d, i, 26, true);
                }
                break;
            default:
                break;
        }
        return last;
    }

    private static void addFrame(Format format, byte[] d, int i, int intervalOffset, boolean uncompressed) {
        int index = d[i + 3] & 0xFF;
        int width = u16(d, i + 5);
        int height = u16(d, i + 7);
        int minRate = u32(d, i + 9);
        int maxRate = u32(d, i + 13);
        int maxFrameSize = uncompressed ? u32(d, i + 17) : minRate;
        int defInterval = uncompressed ? u32(d, i + 21) : u32(d, i + 17);
        int typeOffset = uncompressed ? 25 : 21;
        int intervalType = d[i + typeOffset] & 0xFF;

        Frame frame = new Frame(index, width, height, maxRate, maxFrameSize, defInterval, intervalType);
        int count = intervalType == 0 ? 3 : intervalType;
        int p = i + intervalOffset;
        for (int k = 0; k < count; k++, p += 4) {
            if (p + 4 > d.length) {
                break;
            }
            frame.intervals.add(u32(d, p));
        }
        format.frames.add(frame);
    }

    private static int u16(byte[] d, int p) {
        if (p + 2 > d.length) {
            return 0;
        }
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8);
    }

    private static int u32(byte[] d, int p) {
        if (p + 4 > d.length) {
            return 0;
        }
        return (d[p] & 0xFF) | ((d[p + 1] & 0xFF) << 8)
                | ((d[p + 2] & 0xFF) << 16) | ((d[p + 3] & 0xFF) << 24);
    }

    // ---------------- 报告 ----------------

    public static String report(Info info) {
        if (info == null) {
            return "描述符读取失败\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("VC 接口 ").append(info.vcInterface)
                .append("   UVC ").append((info.bcdUVC >> 8) & 0xFF).append('.')
                .append(String.format("%02d", info.bcdUVC & 0xFF)).append('\n');
        sb.append("  终端 id=").append(info.terminalId)
                .append(" type=0x").append(Integer.toHexString(info.terminalType));
        if (info.processingUnitId >= 0) {
            sb.append("   处理单元 id=").append(info.processingUnitId)
                    .append(" src=").append(info.processingSourceId);
        }
        sb.append('\n');
        sb.append("VS 接口 ").append(info.vsInterface)
                .append(" alt=").append(info.vsAlt)
                .append("  流端点=0x").append(Integer.toHexString(info.endpointAddress))
                .append(" maxPacket=").append(info.endpointMaxPacket)
                .append("  streamLink=").append(info.streamLink).append('\n');

        for (Format f : info.formats) {
            sb.append("  格式 bFormatIndex=").append(f.index).append(' ').append(f.name());
            if (!f.mjpeg) {
                sb.append(" bpp=").append(f.bitsPerPixel);
            }
            sb.append(" 默认帧=").append(f.defaultFrameIndex).append('\n');
            for (Frame fr : f.frames) {
                sb.append("    帧 bFrameIndex=").append(fr.index)
                        .append(' ').append(fr.width).append('x').append(fr.height)
                        .append(" 默认 ").append(fr.fps()).append("fps");
                if (fr.maxBitRate > 0) {
                    sb.append(" maxRate=").append(fr.maxBitRate / 1000000).append("Mbps");
                }
                if (!fr.intervals.isEmpty()) {
                    sb.append(" 可选");
                    for (int interval : fr.intervals) {
                        sb.append(' ').append(interval > 0 ? Math.round(10000000f / interval) : 0).append("fps");
                    }
                }
                sb.append('\n');
            }
        }
        if (!info.valid()) {
            sb.append("  （未解析到可用格式）\n");
        }
        return sb.toString();
    }
}
