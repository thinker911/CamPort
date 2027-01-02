package com.thinker91130.camport;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * YUY2 → H.264 → MP4。
 * 取流线程只做一次拷贝入队，转换和编码都在自己的工作线程里跑，避免拖慢采集；
 * 队列满了直接丢帧，宁可少几帧也不要卡住监看。
 */
public final class Recorder {

    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int QUEUE = 3;

    private static final class Frame {
        byte[] data;
        int len;
    }

    private final ArrayBlockingQueue<Frame> queue = new ArrayBlockingQueue<>(QUEUE);
    private final ArrayBlockingQueue<Frame> spare = new ArrayBlockingQueue<>(QUEUE);
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    private MediaCodec codec;
    private MediaMuxer muxer;
    private MediaSink.Video video;
    private Thread worker;
    private volatile boolean running;
    private int track = -1;
    private boolean muxing;
    private int width;
    private int height;
    private boolean flipVertical;
    private boolean mirrorHorizontal;
    private byte[] nv12;
    private long startUs;
    private long lastPtsUs;
    private long intervalUs;
    private String name;
    private Context appContext;
    private long lastOfferUs;

    public boolean isRunning() {
        return running;
    }

    public String name() {
        return name;
    }

    public void start(Context ctx, int w, int h, int fps, int rotation) throws Exception {
        start(ctx, w, h, fps, rotation, false, false);
    }

    public void start(Context ctx, int w, int h, int fps, int rotation,
                      boolean outputVerticalFlip, boolean outputHorizontalMirror) throws Exception {
        appContext = ctx.getApplicationContext();
        width = w & ~1;
        height = h & ~1;
        flipVertical = outputVerticalFlip;
        mirrorHorizontal = outputHorizontalMirror;
        nv12 = new byte[width * height * 3 / 2];
        name = "CamPort_" + MediaSink.stamp() + ".mp4";
        int rate = Math.max(10, Math.min(30, fps));
        intervalUs = 1_000_000L / rate;

        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, Math.min(16_000_000, width * height * 4));
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, rate);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        codec = MediaCodec.createEncoderByType(MIME);
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();

        video = MediaSink.openVideo(appContext, name);
        if (video == null) {
            throw new IllegalStateException("无法创建视频文件");
        }
        muxer = new MediaMuxer(video.pfd.getFileDescriptor(),
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        int hint = Math.round(rotation / 90f) * 90 % 360;      // MP4 只认 90 的整数倍
        try {
            muxer.setOrientationHint(hint);
        } catch (Throwable ignored) {
        }
        muxing = false;
        track = -1;
        startUs = System.nanoTime() / 1000;
        lastPtsUs = -1;
        running = true;

        worker = new Thread(this::loop, "camport-enc");
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();
    }

    /** 取流线程调用：只拷贝，不编码 */
    public void offer(byte[] src, int len) {
        if (!running || src == null || len <= 0) {
            return;
        }
        /* 60fps 设备上也只按 30fps 收，1080p 每帧 4MB 的拷贝不能白做 */
        long now = System.nanoTime() / 1000;
        if (now - lastOfferUs < intervalUs) {
            return;
        }
        lastOfferUs = now;
        Frame f = spare.poll();
        if (f == null || f.data.length != len) {
            f = new Frame();
            f.data = new byte[len];
        }
        System.arraycopy(src, 0, f.data, 0, Math.min(len, f.data.length));
        f.len = Math.min(len, f.data.length);
        if (!queue.offer(f)) {
            spare.offer(f);
        }
    }

    public String stop() {
        running = false;
        Thread w = worker;
        if (w != null) {
            try {
                w.join(800);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            worker = null;
        }

        final String label = name;
        boolean muxerStopped = false;
        try {
            if (codec != null) {
                /* 必须显式送 EOS，再等编码器吐完尾部；旧代码只把 running 置 false，
                   drain(true) 又在 TRY_AGAIN 时死循环，导致停止按钮/UI 线程永久卡住。 */
                boolean eosQueued = queueEndOfStream();
                boolean eosSeen = eosQueued && drainUntilEos(2500);
                Diag.log(appContext, "record stop eosQueued=" + eosQueued
                        + " eosSeen=" + eosSeen + " muxing=" + muxing
                        + " framesPts=" + lastPtsUs);
            }
        } catch (Throwable t) {
            Diag.log(appContext, "record drain failed: " + t);
        } finally {
            try {
                if (muxer != null && muxing) {
                    muxer.stop();
                    muxerStopped = true;
                }
            } catch (Throwable t) {
                Diag.log(appContext, "record muxer.stop failed: " + t);
            }
            try {
                if (muxer != null) {
                    muxer.release();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (codec != null) {
                    codec.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                if (codec != null) {
                    codec.release();
                }
            } catch (Throwable ignored) {
            }
            if (muxerStopped) {
                MediaSink.finishVideo(appContext, video);
            } else {
                Diag.log(appContext, "record 没有可写入的视频轨，不标记完成: " + label);
            }
            try {
                if (video != null && video.pfd != null) {
                    video.pfd.close();
                }
            } catch (Throwable ignored) {
            }
            codec = null;
            muxer = null;
            video = null;
            muxing = false;
            track = -1;
        }
        queue.clear();
        spare.clear();
        return label;
    }

    private boolean queueEndOfStream() {
        MediaCodec c = codec;
        if (c == null) {
            return false;
        }
        try {
            for (int i = 0; i < 20; i++) {
                int in = c.dequeueInputBuffer(2000);
                if (in >= 0) {
                    long pts = Math.max(0, lastPtsUs);
                    c.queueInputBuffer(in, 0, 0, pts,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    return true;
                }
                SystemClock.sleep(2);
            }
        } catch (Throwable t) {
            Diag.log(appContext, "record queue EOS failed: " + t);
        }
        return false;
    }

    private boolean drainUntilEos(long timeoutMs) {
        final long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            int out;
            try {
                out = codec.dequeueOutputBuffer(info, 10_000);
            } catch (Throwable t) {
                Diag.log(appContext, "record dequeue failed: " + t);
                return false;
            }
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                continue;
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxer != null && !muxing) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxing = true;
                }
            } else if (out >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(out);
                if (buf != null && info.size > 0 && muxing && track >= 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    muxer.writeSampleData(track, buf, info);
                }
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                codec.releaseOutputBuffer(out, false);
                if (eos) {
                    return true;
                }
            } else {
                return false;
            }
        }
        return false;
    }

    private void loop() {
        while (running) {
            Frame f;
            try {
                f = queue.poll(120, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (f == null) {
                continue;
            }
            try {
                encode(f.data, f.len);
            } catch (Throwable ignored) {
            }
            spare.offer(f);
        }
    }

    private void encode(byte[] s, int len) {
        long nowUs = System.nanoTime() / 1000;
        if (lastPtsUs > 0 && nowUs - lastPtsUs < intervalUs) {
            return;
        }
        if (len < width * height * 2 || !toNv12(s)) {
            return;
        }
        int in = codec.dequeueInputBuffer(4000);
        if (in >= 0) {
            ByteBuffer buf = codec.getInputBuffer(in);
            if (buf != null) {
                buf.clear();
                buf.put(nv12);
                codec.queueInputBuffer(in, 0, nv12.length, nowUs - startUs, 0);
                lastPtsUs = nowUs;
            } else {
                codec.queueInputBuffer(in, 0, 0, nowUs - startUs, 0);
            }
        }
        drain(false);
    }

    private void drain(boolean end) {
        while (true) {
            int out;
            try {
                out = codec.dequeueOutputBuffer(info, end ? 8000 : 0);
            } catch (Throwable t) {
                return;
            }
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!end) {
                    return;
                }
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (muxer != null && !muxing) {
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    muxing = true;
                }
            } else if (out >= 0) {
                ByteBuffer buf = codec.getOutputBuffer(out);
                if (buf != null && info.size > 0 && muxing && track >= 0
                        && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    buf.position(info.offset);
                    buf.limit(info.offset + info.size);
                    muxer.writeSampleData(track, buf, info);
                }
                codec.releaseOutputBuffer(out, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    return;
                }
            } else {
                return;
            }
        }
    }

    /** YUY2 → NV12：Y 全量取，色度取偶数行，U/V 交织 */
    private boolean toNv12(byte[] s) {
        int w = width;
        int h = height;
        int ySize = w * h;
        int rowBytes = w * 2;
        int idx = 0;
        for (int y = 0; y < h; y++) {
            int sourceY = flipVertical ? h - 1 - y : y;
            int base = sourceY * rowBytes;
            for (int x = 0; x < w; x += 2) {
                int p = mirrorHorizontal
                        ? base + (w - 2 - x) * 2
                        : base + x * 2;
                if (mirrorHorizontal) {
                    /* 镜像后输出左像素来自源宏块的第二个 Y。 */
                    nv12[idx++] = s[p + 2];
                    nv12[idx++] = s[p];
                } else {
                    nv12[idx++] = s[p];
                    nv12[idx++] = s[p + 2];
                }
            }
        }
        int uv = ySize;
        int uvEnd = uv + (ySize / 2);
        for (int y = 0; y < h && uv < uvEnd; y += 2) {
            /* 4:2:0 每个输出色度行对应一对 Y 行；翻转时取底部对应源行的 YUY2 色度。 */
            int sourceChromaY = flipVertical ? h - 1 - y : y;
            int base = sourceChromaY * rowBytes;
            for (int x = 0; x < w; x += 2) {
                int p = mirrorHorizontal
                        ? base + (w - 2 - x) * 2
                        : base + x * 2;
                if (uv + 2 > nv12.length) {
                    return true;
                }
                /* 水平镜像只交换像素位置，不交换 U/V 色度通道。 */
                nv12[uv++] = s[p + 1];
                nv12[uv++] = s[p + 3];
            }
        }
        return true;
    }
}
