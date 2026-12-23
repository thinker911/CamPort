/*
 * CamPort UVC 等时采集：Java 的 UsbDeviceConnection 不支持等时端点，
 * 这里直接用 usbfs ioctl 提交环形 URB，按 UVC payload header 拼帧后交给 Java 轮询取走。
 */
#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <pthread.h>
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
    int iface;
    int alt;
    int ep;
    int maxPacket;
    int numUrbs;
    int packets;
    int frameCap;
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
} uvc_t;

static uvc_t *g_ctx = NULL;
static char g_lastError[256];

static void set_error(const char *where) {
    int e = errno;
    snprintf(g_lastError, sizeof(g_lastError), "%s: %s (%d)", where, strerror(e), e);
}


/* 一帧拼好后交给 Java：ready 缓冲被整体替换 */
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

/* 解析 UVC payload header（UVC 1.0/1.1：2 字节头，bit0 FID，bit1 EOF），一个等时包按一个 payload 处理 */
static void feed(uvc_t *c, const unsigned char *data, int len) {
    if (len < 2) {
        return;
    }
    int headerLen = data[0];
    unsigned char info = data[1];
    if (headerLen < 2 || headerLen > len) {
        headerLen = 2;
    }
    int payloadLen = len - headerLen;
    int fid = info & 0x01;
    int eof = (info & 0x02) != 0;

    if (!c->hasFid) {
        c->hasFid = 1;
        c->lastFid = fid;
    } else if (fid != c->lastFid) {
        if (c->pendingLen > 0) {
            c->drops++;
        }
        c->pendingLen = 0;
        c->lastFid = fid;
    }

    if (payloadLen > 0) {
        int room = c->frameCap - c->pendingLen;
        if (payloadLen > room) {
            payloadLen = room;
        }
        if (payloadLen > 0) {
            memcpy(c->pending + c->pendingLen, data + headerLen, (size_t) payloadLen);
            c->pendingLen += payloadLen;
        }
    }

    if (eof || c->pendingLen >= c->frameCap) {
        publish_frame(c);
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
            feed(c, u->buffer, (int) u->actual_length);
        }

        /* 复位并重新入队 */
        u->status = 0;
        u->actual_length = 0;
        u->start_frame = 0;
        u->error_count = 0;
        if (u->type == USBDEVFS_URB_TYPE_ISO) {
            u->number_of_packets = c->packets;
            for (int i = 0; i < c->packets; i++) {
                u->iso_frame_desc[i].status = 0;
                u->iso_frame_desc[i].actual_length = 0;
                u->iso_frame_desc[i].length = c->maxPacket;
            }
        }
        if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) < 0) {
            c->errors++;
            usleep(2000);
        }
    }
    return NULL;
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

    if (c->urbs != NULL) {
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
        }
        free(c->urbs);
        free(c->buffers);
    }
    free(c->pending);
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
                                            jboolean bulk) {
    (void) env;
    (void) clz;
    if (g_ctx != NULL) {
        LOGE("already running");
        return -1;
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
    c->numUrbs = numUrbs > 0 ? numUrbs : 8;
    c->packets = packets > 0 ? packets : 8;
    c->frameCap = frameCap;
    c->urbs = (struct usbdevfs_urb **) calloc((size_t) c->numUrbs, sizeof(struct usbdevfs_urb *));
    c->buffers = (unsigned char **) calloc((size_t) c->numUrbs, sizeof(unsigned char *));
    c->pending = (unsigned char *) malloc((size_t) frameCap);
    c->ready = (unsigned char *) malloc((size_t) frameCap);
    if (c->urbs == NULL || c->buffers == NULL || c->pending == NULL || c->ready == NULL) {
        release_ctx(c);
        return -6;
    }


    int urbSize;
    int bufSize;
    if (bulk) {
        c->packets = 0;
        urbSize = (int) sizeof(struct usbdevfs_urb);
        bufSize = 32768;
        c->frameCap = frameCap;
    } else {
        urbSize = (int) (sizeof(struct usbdevfs_urb)
                         + sizeof(struct usbdevfs_iso_packet_desc) * (size_t) c->packets);
        bufSize = c->maxPacket * c->packets;
    }
    int submitted = 0;
    for (int i = 0; i < c->numUrbs; i++) {
        struct usbdevfs_urb *u = (struct usbdevfs_urb *) calloc(1, (size_t) urbSize);
        unsigned char *buf = (unsigned char *) malloc((size_t) bufSize);
        if (u == NULL || buf == NULL) {
            free(u);
            free(buf);
            break;
        }
        if (bulk) {
            u->type = USBDEVFS_URB_TYPE_BULK;
            u->endpoint = (unsigned char) ep;
            u->buffer = buf;
            u->buffer_length = (unsigned int) bufSize;
            u->number_of_packets = 0;
        } else {
            u->type = USBDEVFS_URB_TYPE_ISO;
            u->endpoint = (unsigned char) ep;
            u->flags = USBDEVFS_URB_ISO_ASAP;
            u->buffer = buf;
            u->buffer_length = (unsigned int) bufSize;
            u->number_of_packets = c->packets;
            for (int k = 0; k < c->packets; k++) {
                u->iso_frame_desc[k].length = (unsigned int) c->maxPacket;
            }
        }
        c->urbs[i] = u;
        c->buffers[i] = buf;
        if (ioctl(fd, USBDEVFS_SUBMITURB, u) < 0) {
            set_error("submit urb");
            LOGE("submit urb %d failed: %s", i, strerror(errno));
            c->errors++;
            continue;
        }
        submitted++;
    }
    if (submitted == 0) {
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
    LOGI("started ep=0x%02x packet=%d urbs=%d bulk=%d", ep, maxPacket, submitted, (int) bulk);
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
    jint values[3] = {0, 0, 0};
    if (g_ctx != NULL) {
        values[0] = g_ctx->frames;
        values[1] = g_ctx->errors;
        values[2] = g_ctx->drops;
    }
    jintArray arr = (*env)->NewIntArray(env, 3);
    (*env)->SetIntArrayRegion(env, arr, 0, 3, values);
    return arr;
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

JNIEXPORT jstring JNICALL
Java_com_thinker91130_camport_UvcIsoc_lastError(JNIEnv *env, jclass clz) {
    (void) clz;
    if (g_lastError[0] == '\0') {
        return (*env)->NewStringUTF(env, "");
    }
    return (*env)->NewStringUTF(env, g_lastError);
}
