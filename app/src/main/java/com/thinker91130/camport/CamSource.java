package com.thinker91130.camport;

/**
 * 统一取流源接口：自研 usbfs 会话（采集卡 bulk）与成熟 libuvc 会话（UVC 摄像头）
 * 都产出 YUY2 帧并回调同一组状态，UI/录像/拍照链路无需感知底层实现。
 */
public interface CamSource {

    interface Listener {
        /** data 为 YUY2（YUYV）紧密排列帧，length = width*height*2 */
        void onFrame(byte[] data, int length, int width, int height);

        void onStats(float fps, int frames, int drops);

        void onState(String message);
    }

    void start() throws Exception;

    void stop();

    int width();

    int height();

    String state();

    /** 手动 USB 重连次数（状态行展示用），不支持自动重连的实现返回 0。 */
    int fullReopens();

    /** 手动复位/重新打开设备；不支持时可退化为 stop+start。 */
    void reconnectUsb();

    /** 是否正处于手动重连过程中（仅旧 usbfs 实现有重连锁）。 */
    default boolean isReconnecting() {
        return false;
    }
}
