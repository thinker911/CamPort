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
    int resync;
    int bulkHdr;      /* 实测到的 payload 头长度，0 = 还没锁定 */
    int loose;        /* 锁不住对齐点时被迫宽松推进的次数 */
    int subErr;       /* 首次提交 URB 失败的 errno */
    int lockTries;    /* bulk 对齐锁定失败的次数 */
    int isoPkts;      /* 等时收到的包数 */
    long long isoBytes;
    int eofs;         /* 见到的 EOF 个数 */
    int relaxed;      /* 等时长时间不出帧后是否已放宽 EOF 约束 */
    int lastDropPending; /* 上次因字节数不符丢帧时的 pendingLen */
    int xferCount;
    long long xferSum;
    int xferMax;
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
    if (eof) {
        c->eofs++;
    }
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
            c->lastDropPending = c->pendingLen;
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

/* 批量：一个传输里可能塞多个 payload，也可能把一个 payload 截断到两个传输。
   头和数据的长度都不能靠猜：先用「同长度头 + 固定步长 3 连」把对齐点锁住，
   锁定后按实测的头长推进；锁不住时记 loose 并宽松推进，保证有画面可用于诊断。 */
static int bulk_lock_at(uvc_t *c, int off) {
    /* 返回该位置是否为一个可信的 payload 头：连续 3 个头都在同一 stride 上 */
    int hl = c->stage[off];
    if (hl < 2 || hl > 12) {
        return 0;
    }
    int stride = hl + c->bulkPayload;
    long p1 = (long) off + stride;
    if (p1 + 1 >= c->stageLen) {
        return -1;                    /* 数据还不够判断，等下一批 */
    }
    if (c->stage[p1] != hl) {
        return 0;
    }
    long p2 = p1 + stride;
    if (p2 + 1 < c->stageLen && c->stage[p2] != hl) {
        return 0;
    }
    return 1;
}

static void drain_bulk(uvc_t *c) {
    int off = 0;
    while (c->stageLen - off >= 2) {
        unsigned char *p = c->stage + off;

        if (c->bulkHdr == 0) {
            /* 还没锁定头长：在当前位置附近找一个 3 连可信头 */
            int locked = 0;
            for (int k = 0; k <= 4096 && off + k + 1 < c->stageLen; k++) {
                int r = bulk_lock_at(c, off + k);
                if (r < 0) {
                    break;            /* 等更多数据 */
                }
                if (r == 1) {
                    off += k;
                    c->bulkHdr = c->stage[off];
                    c->pendingLen = 0;
                    c->hasFid = 0;
                    locked = 1;
                    break;
                }
            }
            if (!locked) {
                c->lockTries++;
                if (c->stageLen - off > (c->bulkPayload + 12) * 2 || c->lockTries > 6) {
                    /* 迟迟锁不住：先宽松推进，保证有画面可用于诊断 */
                    c->loose++;
                    int guess = c->stage[off];
                    c->bulkHdr = (guess >= 2 && guess <= 12) ? guess : 2;
                    c->pendingLen = 0;
                    c->hasFid = 0;
                    continue;
                }
                break;
            }
            continue;
        }

        int hl = p[0];
        if (hl != c->bulkHdr) {
            /* 头长对不上：可能是被截断的残 payload 或错位，向后重找对齐点 */
            int relocked = 0;
            for (int k = 1; k <= 4096 && off + k + 1 < c->stageLen; k++) {
                int r = bulk_lock_at(c, off + k);
                if (r < 0) {
                    break;
                }
                if (r == 1) {
                    c->resync++;
                    c->pendingLen = 0;
                    c->hasFid = 0;
                    off += k;
                    relocked = 1;
                    break;
                }
            }
            if (relocked) {
                continue;
            }
            if (c->stageLen - off < (c->bulkPayload + 12) * 4) {
                break;                /* 等更多数据再判断 */
            }
            /* 长时间锁不住：宽松推进，保证还能出画面 */
            c->loose++;
            hl = (c->bulkHdr >= 2 && c->bulkHdr <= 12) ? c->bulkHdr : 2;
        }

        int fid = 0;
        int eof = 0;
        int hlen = parse_header(p, c->stageLen - off, &fid, &eof);
        if (hl != c->bulkHdr) {
            hlen = hl;
        }
        int avail = c->stageLen - off - hlen;
        int remaining = c->frameCap - c->pendingLen;
        int per = remaining < c->bulkPayload ? remaining : c->bulkPayload;
        if (avail < per) {
            break;                    /* 这个 payload 还没收全 */
        }
        accept_payload(c, p + hlen, per, fid, eof);
        off += hlen + per;
    }
    if (off > 0) {
        c->stageLen -= off;
        if (c->stageLen > 0) {
            memmove(c->stage, c->stage + off, (size_t) c->stageLen);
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
                c->isoPkts++;
                c->isoBytes += actual;
                feed(c, u->buffer + offset, actual);
            }
        } else if (u->actual_length > 0) {
            int actual = (int) u->actual_length;
            c->xferCount++;
            c->xferSum += actual;
            if (actual > c->xferMax) {
                c->xferMax = actual;
            }
            if (c->stageLen + actual > c->stageCap) {
                int cap = c->stageCap > 0 ? c->stageCap : 131072;
                while (cap < c->stageLen + actual) {
                    cap *= 2;
                }
                unsigned char *grown = (unsigned char *) realloc(c->stage, (size_t) cap);
                if (grown == NULL) {
                    c->stageLen = 0;
                    continue;
                }
                c->stage = grown;
                c->stageCap = cap;
            }
            memcpy(c->stage + c->stageLen, u->buffer, (size_t) actual);
            c->stageLen += actual;
            drain_bulk(c);
        }

        /* 等时兜底：数据一直在来却一帧都没成，先放宽 EOF 约束把画面放出来 */
        if (!c->bulk && !c->relaxed && c->frames == 0 && c->isoBytes > (long long) c->frameCap * 2) {
            c->relaxed = 1;
            c->strictEof = 0;
            LOGE("iso relaxed (bytes=%lld pkts=%d eofs=%d pending=%d dropPend=%d)",
                 c->isoBytes, c->isoPkts, c->eofs, c->pendingLen, c->lastDropPending);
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
        /* 设备会把 URB 填满、一个传输里可能含多个 payload，
           由 stage 暂存区按 payload 长度切分，这里保持较大缓冲减少取数次数 */
        bufSize = 131072;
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
            if (c->subErr == 0) {
                c->subErr = errno;
            }
            set_error("submit urb");
            LOGE("submit urb %d/%d (packets=%d, len=%d) failed: %s", i, numUrbs, packets,
                 bufSize, strerror(errno));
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

    /* 带宽/内存不足时逐级退让：包数、URB 数逐级减半再试 */
    int attempts = 0;
    int submitted = 0;
    int best = 0;
    int packetsTry[5] = {packets, packets / 2, packets / 2, packets / 4, 2};
    int urbsTry[5] = {numUrbs, numUrbs, numUrbs / 2, 4, 2};
    for (int i = 0; i < 5; i++) {
        int p = packetsTry[i] > 0 ? packetsTry[i] : 1;
        int n = urbsTry[i] > 0 ? urbsTry[i] : 1;
        attempts++;
        submitted = alloc_and_submit(c, p, n);
        if (submitted == n) {
            break;                    /* 整批提交成功 */
        }
        if (submitted > best) {
            best = submitted;
        }
        /* 不完整的提交没意义（等时带宽不够等于没画面），整批退掉重试 */
        free_urbs(c);
        free(c->urbs);
        free(c->buffers);
        c->urbs = NULL;
        c->buffers = NULL;
        submitted = 0;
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
    LOGI("started ep=0x%02x packet=%d urbs=%d packets=%d bulk=%d attempts=%d subErr=%d",
         ep, maxPacket, submitted, c->packets, c->bulk, attempts, c->subErr);
    (void) best;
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
    jint values[18] = {0};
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
        values[9] = g_ctx->subErr;
        values[10] = g_ctx->isoPkts;
        values[11] = (jint) (g_ctx->isoBytes >> 10);
        values[12] = g_ctx->eofs;
        values[13] = g_ctx->aligned;
        values[14] = g_ctx->pendingLen;
        values[15] = g_ctx->lastDropPending;
        values[16] = g_ctx->stageLen;
        values[17] = g_ctx->relaxed;
    }
    jintArray arr = (*env)->NewIntArray(env, 18);
    (*env)->SetIntArrayRegion(env, arr, 0, 18, values);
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
