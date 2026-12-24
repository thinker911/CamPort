/*
 * CamPort UVC 采集：Java 的 UsbDeviceConnection 不支持等时端点，
 * 这里直接用 usbfs ioctl 提交环形 URB，按 UVC payload header 拼帧后交给 Java 轮询取走。
 * 接口的 claim / setInterface 由 Java 侧完成（force claim），native 只负责 URB 收发。
 */
#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include <linux/usbdevice_fs.h>

#define TAG "CamPortUvc"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

typedef struct {
    int fd;
    int ep;
    int maxPacket;
    int numUrbs;
    int packets;
    int frameCap;
    int bulk;
    struct usbdevfs_urb **urbs;
    unsigned char **buffers;
    unsigned char *pending;
    int pendingLen;
    int lastFid;
    int hasFid;
    unsigned char *ready;
    int readyLen;
    volatile int running;
    pthread_t thread;
    int threadStarted;
    int mutexReady;
    pthread_mutex_t lock;
    int frames;
    int errors;
    int drops;
    int aligned;
    int bulkPayload;
    unsigned char *stage;
    int stageLen;
    int stageCap;
    int pktErr;
    int strictEof;
    int resync;      /* 传输首字节不是合法头、被当作上条数据续传的次数 */
    int loose;       /* 同上但累计总字节数用途的计数（保留给诊断） */
    int bulkHdr;     /* 实测到的 payload 头长 */
    int xferCount;
    long long xferSum;
    int xferMax;
    /* --- 批量专用：按固定步长切分 payload --- */
    int stride;      /* 一条 payload 在端点上的总长（含头），默认 15720 */
    int bulkOff;     /* 首条传输里第一个 payload 边界的偏移 */
    int strideScore; /* 步长自校验的命中数 / 最多可校验数 */
    int candScore[5];/* 各候选步长的命中数，打包进诊断 */
    int scanDone;
    int xferSeen;
} uvc_t;

static uvc_t *g_ctx = NULL;
static char g_lastError[256];
static void release_ctx(uvc_t *c);

static void set_error(const char *where) {
    int e = errno;
    snprintf(g_lastError, sizeof(g_lastError), "%s: %s (%d)", where, strerror(e), e);
}

/* 一帧拼好后交给 Java */
static void publish_frame(uvc_t *c) {
    pthread_mutex_lock(&c->lock);
    if (c->readyLen > 0) {
        c->drops++;
    }
    if (c->pendingLen > 0 && c->pendingLen <= c->frameCap) {
        memcpy(c->ready, c->pending, (size_t) c->pendingLen);
        c->readyLen = c->pendingLen;
        c->frames++;
    }
    pthread_mutex_unlock(&c->lock);
    c->pendingLen = 0;
}

/* ---------------- 帧拼装 ----------------
   规则：一帧固定 frameCap 字节；只有攒满整帧才发布，残帧一律丢弃。
   起点对齐靠 payload header 的 EOF 位：EOF 之后即为帧首。 */

static void push_bytes(uvc_t *c, const unsigned char *p, int n) {
    while (n > 0) {
        int room = c->frameCap - c->pendingLen;
        int take = n < room ? n : room;
        if (take > 0) {
            memcpy(c->pending + c->pendingLen, p, (size_t) take);
            c->pendingLen += take;
            p += take;
            n -= take;
        }
        if (c->pendingLen >= c->frameCap) {
            if (c->strictEof) {
                break;   /* 等 EOF 确认帧尾，多余字节丢弃 */
            }
            publish_frame(c);
        } else {
            break;
        }
    }
}

/* 一个 payload（已剥头）到达：负责 FID 换帧检测与 EOF 收尾 */
static void accept_payload(uvc_t *c, const unsigned char *data, int len, int fid, int eof) {
    if (!c->aligned) {
        /* 起点未对齐：只等某个 payload 的 EOF 出现，之后从帧首开始收 */
        if (eof) {
            c->aligned = 1;
            c->hasFid = 1;
            c->lastFid = fid;
            c->pendingLen = 0;
        }
        return;
    }

    if (c->hasFid && fid != c->lastFid && c->pendingLen > 0) {
        /* FID 变了但上一帧没收满：残帧丢弃 */
        c->drops++;
        c->pendingLen = 0;
    }
    c->hasFid = 1;
    c->lastFid = fid;

    push_bytes(c, data, len);

    if (eof) {
        if (c->pendingLen == c->frameCap) {
            publish_frame(c);
        } else if (c->pendingLen > 0) {
            /* 字节数不对说明中途丢了包：整帧丢弃，宁可不刷新也不要画出错位画面 */
            c->drops++;
            c->pendingLen = 0;
        }
    } else if (!c->strictEof && c->pendingLen >= c->frameCap) {
        publish_frame(c);
    }
}

/* 解析 2..12 字节的 payload header */
static int parse_header(const unsigned char *p, int len, int *fid, int *eof) {
    if (len < 2) {
        return 0;
    }
    int hl = p[0];
    if (hl < 2 || hl > 12 || hl > len) {
        hl = 2;
    }
    unsigned char info = p[1];
    *fid = info & 0x01;
    *eof = (info & 0x02) != 0;
    return hl;
}

/* 等时：每个 iso 包自带 header */
static void feed(uvc_t *c, const unsigned char *data, int len) {
    int fid = 0;
    int eof = 0;
    int hl = parse_header(data, len, &fid, &eof);
    if (hl <= 0) {
        return;
    }
    accept_payload(c, data + hl, len - hl, fid, eof);
}

/* 批量：一颗 payload 在端点上的总长是固定的（实测 125,760 = 15,720 × 8，
   即一条传输正好装 8 条 payload、每条 15,720 字节）。所以按固定步长切分：
   每条头长从 p[0] 读，数据 = 步长 − 头长；帧尾那条只取剩余量。
   步长不靠推算：开流后用首条大传输自校验（看第 k 个步长起点是否也像头），
   把 stride / off / 分数 打进诊断；自校验不成立也照默认步长走，报告里能看到真实候选。 */
static const int kStrideCand[5] = {15720, 15732, 15372, 15360, 15376};
#define BULK_STRIDE_DEFAULT 15720
#define BULK_BUF_SIZE 131072
#define BULK_STAGE_CAP (BULK_STRIDE_DEFAULT + 64)

static void feed_bulk_group(uvc_t *c, const unsigned char *p, int n) {
    if (n < 2) {
        return;
    }
    int raw = p[0];
    if (raw >= 2 && raw <= 12 && raw < n) {
        int fid = 0;
        int eof = 0;
        int hl = parse_header(p, n, &fid, &eof);
        if (c->bulkHdr == 0) {
            c->bulkHdr = hl;
        }
        int remaining = c->frameCap - c->pendingLen;
        int dataLen = n - hl;
        if (dataLen > remaining) {
            dataLen = remaining;      /* 帧尾那条只取剩余量 */
        }
        if (dataLen > 0) {
            accept_payload(c, p + hl, dataLen, fid, eof);
        }
        return;
    }
    /* 这一组的起点不像头：按上一组被截断处理，整组当续传数据 */
    c->resync++;
    int remaining = c->frameCap - c->pendingLen;
    int dataLen = n < remaining ? n : remaining;
    if (dataLen > 0) {
        push_bytes(c, p, dataLen);
    }
}

/* 用首条大传输给候选步长打分：起点像头、且每隔一个步长的位置也像头，才算对 */
static void bulk_scan(uvc_t *c, const unsigned char *p, int n) {
    int bestS = 0;
    int bestOff = 0;
    int bestScore = -1;
    int i;
    for (i = 0; i < 5; i++) {
        int S = kStrideCand[i];
        int maxK = 0;
        for (int k = 1; k <= 8; k++) {
            if ((long long) k * S < n) {
                maxK = k;
            }
        }
        int cBest = -1;
        int cOff = 0;
        if (maxK >= 4) {
            int lim = S < 3072 ? S : 3072;   /* 起点只可能落在第一个步长内 */
            for (int off = 0; off < lim; off++) {
                unsigned char b = p[off];
                if (b < 2 || b > 12) {
                    continue;
                }
                int s = 0;
                for (int k = 1; k <= maxK; k++) {
                    long long idx = (long long) off + (long long) k * S;
                    if (idx >= n) {
                        break;
                    }
                    unsigned char q = p[idx];
                    if (q >= 2 && q <= 12) {
                        s++;
                    }
                }
                if (s > cBest) {
                    cBest = s;
                    cOff = off;
                }
            }
        }
        c->candScore[i] = cBest > 0 ? cBest : 0;
        if (cBest > bestScore) {
            bestScore = cBest;
            bestS = S;
            bestOff = cOff;
        }
    }
    c->scanDone = 1;
    if (bestS > 0 && bestOff < bestS && bestScore >= 5) {
        c->stride = bestS;
        c->bulkOff = bestOff;
    } else {
        c->stride = BULK_STRIDE_DEFAULT;
        c->bulkOff = 0;
    }
    c->strideScore = bestScore < 0 ? 0 : bestScore;
    LOGI("bulk scan stride=%d off=%d score=%d cand=%d/%d/%d/%d/%d",
         c->stride, c->bulkOff, c->strideScore,
         c->candScore[0], c->candScore[1], c->candScore[2], c->candScore[3], c->candScore[4]);
}

static void feed_bulk_transfer(uvc_t *c, const unsigned char *p, int n) {
    if (n < 2) {
        return;
    }
    c->xferSeen++;
    if (!c->scanDone) {
        /* 攒到能覆盖 6 个步长的传输再定步长；连着 3 条都太短就直接用默认步长开跑 */
        if (n >= c->stride * 6) {
            bulk_scan(c, p, n);
        } else if (c->xferSeen >= 3) {
            c->scanDone = 1;
            c->stride = BULK_STRIDE_DEFAULT;
            c->bulkOff = 0;
            c->strideScore = -1;
        } else {
            return;
        }
        /* 扫描用的这条：跳过边界之前的残字节，从第一个 payload 边界开始收 */
        if (c->bulkOff > 0) {
            if (c->bulkOff >= n) {
                return;
            }
            p += c->bulkOff;
            n -= c->bulkOff;
        }
    }
    /* 按步长推进；跨传输的那条留在 stage 里等下一段补齐 */
    while (n > 0) {
        int room = c->stride - c->stageLen;
        if (room <= 0) {
            room = 1;
        }
        int take = n < room ? n : room;
        if (c->stage != NULL && c->stageLen + take <= c->stageCap) {
            memcpy(c->stage + c->stageLen, p, (size_t) take);
            c->stageLen += take;
        }
        p += take;
        n -= take;
        if (c->stageLen >= c->stride) {
            if (c->stage != NULL) {
                feed_bulk_group(c, c->stage, c->stride);
            }
            c->stageLen = 0;
        }
    }
}

static void reset_urb(uvc_t *c, struct usbdevfs_urb *u) {
    u->status = 0;
    u->actual_length = 0;
    u->start_frame = 0;
    u->error_count = 0;
    if (u->type == USBDEVFS_URB_TYPE_ISO) {
        u->number_of_packets = c->packets;
        for (int i = 0; i < c->packets; i++) {
            u->iso_frame_desc[i].status = 0;
            u->iso_frame_desc[i].actual_length = 0;
            u->iso_frame_desc[i].length = (unsigned int) c->maxPacket;
        }
    }
}

static void *uvc_thread(void *arg) {
    uvc_t *c = (uvc_t *) arg;
    while (c->running) {
        struct usbdevfs_urb *u = NULL;
        int r = ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &u);
        if (r < 0) {
            if (errno == EAGAIN) {
                usleep(1000);
                continue;
            }
            c->errors++;
            usleep(2000);
            continue;
        }
        if (u == NULL) {
            continue;
        }
        if (u->status != 0) {
            c->errors++;
        } else if (u->type == USBDEVFS_URB_TYPE_ISO) {
            for (int i = 0; i < u->number_of_packets; i++) {
                if (u->iso_frame_desc[i].status != 0) {
                    c->pktErr++;
                    continue;
                }
                int actual = (int) u->iso_frame_desc[i].actual_length;
                if (actual <= 0) {
                    continue;
                }
                /* Android 的 usbdevfs_iso_packet_desc 没有 offset 字段，按等长包推算 */
                int offset = i * c->maxPacket;
                if (offset + actual > (int) u->buffer_length) {
                    continue;
                }
                feed(c, u->buffer + offset, actual);
            }
        } else if (u->actual_length > 0) {
            int actual = (int) u->actual_length;
            c->xferCount++;
            c->xferSum += actual;
            if (actual > c->xferMax) {
                c->xferMax = actual;
            }
            feed_bulk_transfer(c, u->buffer, actual);
        }
        reset_urb(c, u);
        if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) < 0) {
            c->errors++;
            usleep(2000);
        }
    }
    return NULL;
}

static void free_urbs(uvc_t *c) {
    if (c->urbs == NULL) {
        return;
    }
    for (int i = 0; i < c->numUrbs; i++) {
        if (c->urbs[i] != NULL) {
            ioctl(c->fd, USBDEVFS_DISCARDURB, c->urbs[i]);
        }
    }
    struct usbdevfs_urb *u = NULL;
    while (ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &u) == 0 && u != NULL) {
        /* 排空 */
    }
    for (int i = 0; i < c->numUrbs; i++) {
        free(c->urbs[i]);
        free(c->buffers[i]);
        c->urbs[i] = NULL;
        c->buffers[i] = NULL;
    }
}

static int alloc_and_submit(uvc_t *c, int packets, int numUrbs) {
    c->packets = packets;
    c->numUrbs = numUrbs;
    c->urbs = (struct usbdevfs_urb **) calloc((size_t) numUrbs, sizeof(struct usbdevfs_urb *));
    c->buffers = (unsigned char **) calloc((size_t) numUrbs, sizeof(unsigned char *));
    if (c->urbs == NULL || c->buffers == NULL) {
        return -1;
    }

    int urbSize;
    int bufSize;
    if (c->bulk) {
        urbSize = (int) sizeof(struct usbdevfs_urb);
        /* 这颗采集卡不接受小缓冲（15,376 时每次传输只回 12 字节、URB 大面积报错），
           必须用 128KB：实测一次传输 ≈125,760 = 15,720 × 8，靠步长切分处理跨传输的残段 */
        bufSize = BULK_BUF_SIZE;
    } else {
        urbSize = (int) (sizeof(struct usbdevfs_urb)
                         + sizeof(struct usbdevfs_iso_packet_desc) * (size_t) packets);
        bufSize = c->maxPacket * packets;
    }

    int submitted = 0;
    for (int i = 0; i < numUrbs; i++) {
        struct usbdevfs_urb *u = (struct usbdevfs_urb *) calloc(1, (size_t) urbSize);
        unsigned char *buf = (unsigned char *) malloc((size_t) bufSize);
        if (u == NULL || buf == NULL) {
            free(u);
            free(buf);
            break;
        }
        u->endpoint = (unsigned char) c->ep;
        u->buffer = buf;
        u->buffer_length = (unsigned int) bufSize;
        if (c->bulk) {
            u->type = USBDEVFS_URB_TYPE_BULK;
            u->number_of_packets = 0;
        } else {
            u->type = USBDEVFS_URB_TYPE_ISO;
            u->flags = USBDEVFS_URB_ISO_ASAP;
            u->number_of_packets = packets;
            for (int k = 0; k < packets; k++) {
                u->iso_frame_desc[k].length = (unsigned int) c->maxPacket;
            }
        }
        c->urbs[i] = u;
        c->buffers[i] = buf;
        if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) < 0) {
            set_error("submit urb");
            LOGE("submit urb %d (packets=%d) failed: %s", i, packets, strerror(errno));
            break;
        }
        submitted++;
    }
    return submitted;
}

static void release_ctx(uvc_t *c) {
    if (c == NULL) {
        return;
    }
    c->running = 0;
    if (c->threadStarted) {
        pthread_join(c->thread, NULL);
        c->threadStarted = 0;
    }
    free_urbs(c);
    free(c->urbs);
    free(c->buffers);
    free(c->pending);
    free(c->stage);
    free(c->ready);
    if (c->mutexReady) {
        pthread_mutex_destroy(&c->lock);
    }
    free(c);
}

JNIEXPORT jint JNICALL
Java_com_thinker91130_camport_UvcIsoc_start(JNIEnv *env, jclass clz,
                                            jint fd, jint ep, jint maxPacket,
                                            jint frameCap, jint numUrbs, jint packets,
                                            jint bulkPayload, jboolean bulk) {
    (void) env;
    (void) clz;
    if (g_ctx != NULL) {
        /* 上一会话没来得及收尾：强制回收，避免 fd 已关还继续投 URB */
        LOGE("previous session still alive, force releasing");
        uvc_t *old = g_ctx;
        g_ctx = NULL;
        release_ctx(old);
    }
    if (fd < 0 || maxPacket <= 0 || frameCap <= 0) {
        return -2;
    }

    uvc_t *c = (uvc_t *) calloc(1, sizeof(uvc_t));
    if (c == NULL) {
        return -5;
    }
    pthread_mutex_init(&c->lock, NULL);
    c->mutexReady = 1;
    c->fd = fd;
    c->ep = ep;
    c->maxPacket = maxPacket;
    c->frameCap = frameCap;
    c->bulk = bulk ? 1 : 0;
    c->bulkPayload = bulkPayload;
    /* 批量端点可靠且有序：开局即认为已对齐，避免一直等 EOF 导致迟迟不出帧 */
    c->aligned = c->bulk ? 1 : 0;
    c->strictEof = c->bulk ? 0 : 1;
    c->pending = (unsigned char *) malloc((size_t) frameCap);
    c->ready = (unsigned char *) malloc((size_t) frameCap);
    if (c->pending == NULL || c->ready == NULL) {
        release_ctx(c);
        return -6;
    }
    if (c->bulk) {
        c->stride = BULK_STRIDE_DEFAULT;
        c->stageCap = BULK_STAGE_CAP;
        c->stageLen = 0;
        c->stage = (unsigned char *) malloc((size_t) c->stageCap);
        if (c->stage == NULL) {
            release_ctx(c);
            return -6;
        }
    }

    /* 带宽/内存不足时逐级退让：包数、URB 数逐级减半再试 */
    int attempts = 0;
    int submitted = 0;
    int packetsTry[4] = {packets, packets / 2, 2, 1};
    int urbsTry[4] = {numUrbs, numUrbs / 2, 4, 2};
    for (int i = 0; i < 4 && submitted <= 0; i++) {
        int p = packetsTry[i] > 0 ? packetsTry[i] : 1;
        int n = urbsTry[i] > 0 ? urbsTry[i] : 1;
        attempts++;
        submitted = alloc_and_submit(c, p, n);
        if (submitted <= 0) {
            free_urbs(c);
            free(c->urbs);
            free(c->buffers);
            c->urbs = NULL;
            c->buffers = NULL;
        }
    }
    if (submitted <= 0) {
        if (g_lastError[0] == '\0') {
            set_error("submit urb");
        }
        release_ctx(c);
        return -7;
    }

    c->running = 1;
    if (pthread_create(&c->thread, NULL, uvc_thread, c) != 0) {
        c->running = 0;
        release_ctx(c);
        return -8;
    }
    c->threadStarted = 1;
    g_ctx = c;
    LOGI("started ep=0x%02x packet=%d urbs=%d packets=%d bulk=%d attempts=%d",
         ep, maxPacket, submitted, c->packets, c->bulk, attempts);
    return submitted;
}

JNIEXPORT jint JNICALL
Java_com_thinker91130_camport_UvcIsoc_poll(JNIEnv *env, jclass clz, jbyteArray out) {
    (void) clz;
    if (g_ctx == NULL || out == NULL) {
        return 0;
    }
    uvc_t *c = g_ctx;
    int copied = 0;
    pthread_mutex_lock(&c->lock);
    if (c->readyLen > 0) {
        int cap = (*env)->GetArrayLength(env, out);
        copied = c->readyLen < cap ? c->readyLen : cap;
        (*env)->SetByteArrayRegion(env, out, 0, copied, (const jbyte *) c->ready);
        c->readyLen = 0;
    }
    pthread_mutex_unlock(&c->lock);
    return copied;
}

JNIEXPORT jintArray JNICALL
Java_com_thinker91130_camport_UvcIsoc_stats(JNIEnv *env, jclass clz) {
    (void) clz;
    jint values[13] = {0};
    if (g_ctx != NULL) {
        values[0] = g_ctx->frames;
        values[1] = g_ctx->errors;
        values[2] = g_ctx->drops;
        values[3] = g_ctx->pktErr;
        values[4] = g_ctx->xferCount > 0 ? (int) (g_ctx->xferSum / g_ctx->xferCount) : 0;
        values[5] = g_ctx->xferMax;
        values[6] = g_ctx->resync;
        values[7] = g_ctx->bulkHdr;
        values[8] = g_ctx->loose;
        values[9] = g_ctx->stride;
        values[10] = g_ctx->bulkOff;
        values[11] = g_ctx->strideScore;
        /* 五个候选步长的命中数打包（每个 4 bit），便于一行看清真实步长 */
        int packed = 0;
        for (int i = 0; i < 5; i++) {
            int s = g_ctx->candScore[i];
            if (s < 0) {
                s = 0;
            }
            if (s > 15) {
                s = 15;
            }
            packed |= s << (i * 4);
        }
        values[12] = packed;
    }
    jintArray arr = (*env)->NewIntArray(env, 13);
    (*env)->SetIntArrayRegion(env, arr, 0, 13, values);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_thinker91130_camport_UvcIsoc_lastError(JNIEnv *env, jclass clz) {
    (void) clz;
    if (g_lastError[0] == '\0') {
        return (*env)->NewStringUTF(env, "");
    }
    return (*env)->NewStringUTF(env, g_lastError);
}

JNIEXPORT void JNICALL
Java_com_thinker91130_camport_UvcIsoc_stop(JNIEnv *env, jclass clz) {
    (void) env;
    (void) clz;
    if (g_ctx == NULL) {
        return;
    }
    uvc_t *c = g_ctx;
    g_ctx = NULL;
    LOGI("stopping, frames=%d errors=%d drops=%d", c->frames, c->errors, c->drops);
    release_ctx(c);
}
