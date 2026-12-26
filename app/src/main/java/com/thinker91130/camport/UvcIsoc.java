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
    public static int start(int fd, int endpoint, int maxPacket, int frameCapacity,
                            int numUrbs, int packetsPerUrb, int bulkPayload, boolean bulk) {
        return start0(fd, endpoint, maxPacket, frameCapacity, numUrbs, packetsPerUrb,
                bulkPayload, bulk, 0);
    }

    /** microFramesPerFrame：帧周期对应的微帧数，仅用于原生层诊断，不强制扩张 URB 队列。 */
    public static native int start0(int fd, int endpoint, int maxPacket, int frameCapacity,
                                    int numUrbs, int packetsPerUrb, int bulkPayload, boolean bulk,
                                    int microFramesPerFrame);

    /** 取一帧，返回字节数，0 表示还没攒够一帧 */
    public static native int poll(byte[] out);

    public static native void stop();

    /** {帧数, 错误数, 丢弃数} */
    public static native int[] stats();

    /** 最近一次 usbfs ioctl 的错误（含 errno），供排查 */
    public static native String lastError();

    /** 采集卡首条大传输前 32 字节的十六进制，只返回一次（拿不到返回 null） */
    public static native String hexDump();
}
