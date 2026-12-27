package com.thinker91130.camport;

/** native 等时采集的 JNI 入口，实现见 cpp/uvc_isoc.c。 */
public final class UvcIsoc {

    static {
        System.loadLibrary("camport_uvc");
    }

    private UvcIsoc() {
    }

    /**
     * @return 成功提交的 URB 数量（>0 即已开流），失败返回负数
     */
    public static native int start(int fd, int endpoint, int maxPacket, int frameCapacity,
                                   int numUrbs, int packetsPerUrb, int bulkPayload, boolean bulk);

    /** 取一帧，返回字节数，0 表示还没攒够一帧 */
    public static native int poll(byte[] out);

    public static native void stop();

    /** {帧数, 错误数, 丢弃数} */
    public static native int[] stats();

    /** 最近一次 usbfs ioctl 的错误（含 errno），供排查 */
    public static native String lastError();

    /** 原生判定「排空重投也没救回来」，返回并清零重启请求；>0 表示需要流级重启 */
    public static native int clearRestart();

    /** 0.3.57：对已打开的 usbfs fd 发 USBDEVFS_RESET（设备级复位，接近物理拔插）；0 成功 */
    public static native int resetFd(int fd);
}
