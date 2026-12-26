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
#include <time.h>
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
    int bulkHdr;     /* bulk payload 头命中数 */
    int infoOr;      /* 见过的 bmHeaderInfo 按位或，用来确认帧尾标志位 */
    int xferCount;
    long long xferSum;
    int xferMax;
    /* --- 批量专用：按固定步长切分 payload --- */
    int stride;      /* 一条 payload 在端点上的总长（含头），默认 15720 */
    int bulkOff;     /* 首条传输里第一个 payload 边界的偏移 */
    int strideScore; /* 步长自校验的命中数 / 最多可校验数 */
    int candScore[5];/* 各候选步长的命中数，打包进诊断 */
    int scanDone;
    int scanPass;     /* 步长已独立量了几条传输（要求两次一致才采用） */
    int scanS1;
    unsigned char *fbuf;   /* 批量：帧数据连续缓冲（帧尾按 EOF 定位） */
    int fbufLen;
    int fbufCap;
    long long acc;        /* 从开流起累计收到的帧数据字节，用来算帧尾落在 payload 内的位置 */
    int eofTail;          /* 诊断：帧尾那条 payload 里属于下一帧的尾巴长度 */
    int dumpDone;         /* 诊断：首条大传输的 hex 是否已抓 */
    int xferSeen;
    /* --- 等时体检计数（只用于弄清丢帧发生在哪一步，不参与逻辑） --- */
    int isoPkts;     /* 真正收到数据的 iso 包 */
    int isoZero;     /* 长度 0 的空微帧包 */
    int eofSeen;     /* 带 EOF 位的 payload 数（≈ 帧边界数） */
    int fidTog;      /* 因 FID 变化丢弃残帧的次数 */
    int shortCnt;    /* 帧尾字节数不对被丢的帧数 */
    long long shortSum; /* 这些帧一共缺了多少字节 */
    int pktErrExdev;
    int pktErrOther;
    /* 等时提交/回收体检：实际队列深度、每 URB 包数、各类失败与丢失的 URB 数 */
    int urbsReal;
    int packetsReal;
    int submitErrno;
    int errReap;
    int errStatus;
    int errResubmit;
    int urbsLost;
    int lastStatus;
    int resubmitErrno;
    int urbPkts[64];        /* 每只在飞 URB 实际用的包数（可能被重投降级过） */
    int shrinkCount;        /* 触发降级的次数 */
    int minPkts;            /* 队列里当前最小的包数 */
    /* 重投失败的 URB 不丢，先存起来，每 200ms 再试着投回去（丢了队列深度就再也补不回来） */
    struct usbdevfs_urb *parkedUrbs[64];
    int parkedPkts[64];
    int parkedCount;
    long long parkedRetryAt;
    /* 等时环卡死自愈：URB 长时间一只都不回收、也没有错误上报时，
       多半是控制器把端点停掉了（周期环欠载/漏服务后被 xHCI 停掉）。
       这时 DISCARD 收回在飞的 URB、对端点 CLEAR_HALT、再整批重投。 */
    long long lastReapMs;
    long long beatMs;
    int reapCount;
    int quietRecover;      /* 卡死自愈次数（诊断） */
    int quietDiscard;      /* 最近一次自愈收回的 URB 数（诊断） */
} uvc_t;

static uvc_t *g_ctx = NULL;
static char g_lastError[256];
static char g_bulkDump[256];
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
    /* FID 翻转表示新帧开始。上一帧收满就发布；未收满则丢弃残帧并重新对齐。
       部分 UVC 内窥镜在运行中不会稳定置 EOF 位，不能把 EOF 作为唯一帧边界。 */
    if (c->hasFid && fid != c->lastFid) {
        if (c->pendingLen == c->frameCap) {
            publish_frame(c);
        } else if (c->pendingLen > 0) {
            c->fidTog++;
            c->shortCnt++;
            c->shortSum += (long long) (c->frameCap - c->pendingLen);
            c->drops++;
        }
        c->pendingLen = 0;
        c->aligned = 1;
    }
    c->hasFid = 1;
    c->lastFid = fid;

    if (!c->aligned) {
        c->aligned = 1;
        c->pendingLen = 0;
    }

    push_bytes(c, data, len);

    if (eof) {
        c->eofSeen++;
        if (c->pendingLen == c->frameCap) {
            publish_frame(c);
        } else if (c->pendingLen > 0) {
            c->shortCnt++;
            c->shortSum += (long long) (c->frameCap - c->pendingLen);
            c->drops++;
            c->pendingLen = 0;
        }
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
#define BULK_STAGE_CAP (2 * 16384 + 512)

/* payload 头判定。
   实测这颗 MS2130 的 bulk 头是 12 字节：0C | 8C | PTS(4) | SCR(6)，后面直接是 YUY2。
   bmHeaderInfo = 0x8C → D7=EOH、D3=SCR、D2=PTS、D0=FID 都会置位，所以"低 5 位必须为 0"
   这类判据全都不成立。这里用 UVC 规范的头长自洽做强校验：
   bHeaderLength 必须等于 2 + 4(PTS,D2) + 6(SCR,D3)，即 2 / 6 / 12；
   再排除 D5（Still Image 位，视频流通常为 0）。随机像素很难同时满足长度与位掩码。 */
static int is_payload_header(const unsigned char *p) {
    int hl = p[0];
    int info = p[1];
    if (hl != 2 && hl != 6 && hl != 12) {
        return 0;
    }
    int expect = 2 + ((info & 0x04) ? 4 : 0) + ((info & 0x08) ? 6 : 0);
    if (hl != expect) {
        return 0;
    }
    return (info & 0x20) == 0;
}

/* 从 base[from] 起找「下一条 payload 的起点」：该位置像头，且隔一个标准步长的位置也像头。
   两处同时像头的概率极低，可排除数据里偶然相似的字节。
   返回 >=0 位置，-1 已确定没有，-2 数据还不够判断。 */
static int find_next_header(const unsigned char *base, int left, int from, int stride) {
    int lim = from + stride;
    if (lim > left - 1) {
        lim = left - 1;
    }
    for (int i = from; i < lim; i++) {
        if (i + stride + 2 > left) {
            return -2;
        }
        if (!is_payload_header(base + i)) {
            continue;
        }
        if (is_payload_header(base + i + stride)) {
            return i;
        }
    }
    return -1;
}

/* 批量数据接进来：数据按到达顺序连续累积，帧边界只由 payload 的 EOF 位决定 */
static void bulk_append(uvc_t *c, const unsigned char *p, int n) {
    if (c->fbuf == NULL || n <= 0) {
        return;
    }
    if (c->fbufLen + n > c->fbufCap) {
        int drop = c->fbufLen + n - c->fbufCap;
        if (drop >= c->fbufLen) {
            c->fbufLen = 0;
        } else {
            memmove(c->fbuf, c->fbuf + drop, (size_t) (c->fbufLen - drop));
            c->fbufLen -= drop;
        }
        if (n > c->fbufCap) {
            p += (n - c->fbufCap);
            n = c->fbufCap;
        }
    }
    memcpy(c->fbuf + c->fbufLen, p, (size_t) n);
    c->fbufLen += n;
}

static void bulk_publish(uvc_t *c, const unsigned char *src) {
    pthread_mutex_lock(&c->lock);
    if (c->readyLen > 0) {
        c->drops++;
    }
    memcpy(c->ready, src, (size_t) c->frameCap);
    c->readyLen = c->frameCap;
    c->frames++;
    pthread_mutex_unlock(&c->lock);
}

/* EOF 精切旧路径：当前采集卡不置 EOF(D1)，主路径改为按 frameCap 定长截断；
   保留给 EOF 正常的其它 bulk 设备后续接入，暂不调用。 */
__attribute__((unused))
static int bulk_close_frame(uvc_t *c, int d, int trimmed, int *outR) {
    int r = -1;
    if (c->fbuf == NULL || d <= 0) {
        return 0;
    }
    if (trimmed) {
        r = d;                                 /* 这条正好结束在帧尾 */
    } else {
        long long m = (c->acc - d) % c->frameCap;
        if (m < 0) {
            m += c->frameCap;
        }
        if (m + d >= c->frameCap) {
            r = (int) (c->frameCap - m);       /* 帧尾在这条数据里第 r 个字节之后 */
        }
    }
    *outR = r;
    if (r < 0 || r > d) {
        c->resync++;
        return 0;
    }
    int end = c->fbufLen - d + r;              /* 帧尾在缓冲里的绝对位置 */
    if (end >= c->frameCap) {
        bulk_publish(c, c->fbuf + end - c->frameCap);
        c->eofTail = d - r;
    } else {
        c->shortCnt++;
        c->drops++;
        return 0;
    }
    /* 帧尾之后的字节是下一帧的开头，留在缓冲里 */
    int keep = c->fbufLen - end;
    if (keep > 0) {
        memmove(c->fbuf, c->fbuf + end, (size_t) keep);
    }
    c->fbufLen = keep;
    return 1;
}

/* 给某个步长打分：起点像头、且每隔一个步长的位置也像头，命中几个就有几分 */
static int score_stride(const unsigned char *p, int n, int S, int *outOff, int *outMaxK) {
    int maxK = 0;
    for (int k = 1; k <= 8; k++) {
        if ((long long) k * S < n) {
            maxK = k;
        }
    }
    if (outMaxK != NULL) {
        *outMaxK = maxK;
    }
    if (maxK < 2) {
        return -1;
    }
    int cBest = -1;
    int cOff = 0;
    for (int off = 0; off < S; off++) {
        if (!is_payload_header(p + off)) {
            continue;
        }
        int s = 0;
        for (int k = 1; k <= maxK; k++) {
            long long idx = (long long) off + (long long) k * S;
            if (idx >= n) {
                break;
            }
            if (!is_payload_header(p + idx)) {
                break;
            }
            s++;
        }
        if (s > cBest) {
            cBest = s;
            cOff = off;
        }
    }
    if (outOff != NULL) {
        *outOff = cOff;
    }
    return cBest;
}

/* 用首条大传输实测整条 payload 的标准长度：15,000..16,384 全区间逐个试 */
static void bulk_scan(uvc_t *c, const unsigned char *p, int n) {
    int bestS = 0;
    int bestOff = 0;
    int bestScore = -1;
    int bestK = 0;

    /* 设备在 probe/commit 里声明的最大 payload（实测 15,360，正好 4,147,200 / 270）
       是比盲扫更可信的步长，而且 4,147,200 = 270 × 15,360 是整数关系。
       先用它打分，能对上就直接采用，对不上也先用它，再让诊断里的 score 反映真实情况。 */
    if (c->bulkPayload >= 1024) {
        int uo = 0;
        int uk = 0;
        int us = score_stride(p, n, c->bulkPayload, &uo, &uk);
        c->stride = c->bulkPayload;
        c->bulkOff = uo >= 0 ? uo : 0;
        c->strideScore = us > 0 ? us : 0;
        c->scanDone = 1;
        LOGI("bulk scan use payload=%d off=%d score=%d/%d",
             c->stride, c->bulkOff, c->strideScore, uk);
        return;
    }
    for (int S = 15000; S <= 16384; S++) {
        int maxK = 0;
        for (int k = 1; k <= 8; k++) {
            if ((long long) k * S < n) {
                maxK = k;
            }
        }
        if (maxK < 2) {
            continue;
        }
        int off = 0;
        int sc = score_stride(p, n, S, &off, &maxK);
        if (sc > bestScore) {
            bestScore = sc;
            bestS = S;
            bestOff = off;
            bestK = maxK;
        }
    }
    for (int i = 0; i < 5; i++) {
        int off = 0;
        int maxK = 0;
        int sc = score_stride(p, n, kStrideCand[i], &off, &maxK);
        c->candScore[i] = sc > 0 ? sc : 0;
    }
    c->scanDone = 1;
    if (bestS > 0 && bestScore >= 5 && bestScore >= bestK - 1) {
        c->stride = bestS;
        c->bulkOff = bestOff;
        c->strideScore = bestScore;
    } else {
        c->stride = c->bulkPayload >= 1024 ? c->bulkPayload : BULK_STRIDE_DEFAULT;
        c->bulkOff = 0;
        c->strideScore = bestScore > 0 ? bestScore : 0;
    }
    LOGI("bulk scan stride=%d off=%d score=%d cand=%d/%d/%d/%d/%d",
         c->stride, c->bulkOff, c->strideScore,
         c->candScore[0], c->candScore[1], c->candScore[2], c->candScore[3], c->candScore[4]);
}

static void feed_bulk_transfer(uvc_t *c, const unsigned char *p, int n) {
    if (n < 2) {
        return;
    }
    c->xferSeen++;

    if (!c->dumpDone && n >= 32) {
        /* 万一颗卡发的根本不是标准 UVC 头，这份 hex 能一次定论 */
        c->dumpDone = 1;
        int m = n < 32 ? n : 32;
        int w = 0;
        for (int i = 0; i < m && w < (int) sizeof(g_bulkDump) - 4; i++) {
            w += snprintf(g_bulkDump + w, sizeof(g_bulkDump) - w, "%02X ", p[i]);
        }
        LOGI("bulk first %d bytes: %s", m, g_bulkDump);
    }

    if (!c->scanDone) {
        int big = n >= c->stride * 6;
        if (!big) {
            if (c->xferSeen < 100) {
                /* 开流前的小探测包定不出步长，但它们本来就是无效数据，直接丢 */
                return;
            }
            c->scanDone = 1;
            c->stride = c->bulkPayload >= 1024 ? c->bulkPayload : BULK_STRIDE_DEFAULT;
            c->bulkOff = 0;
            c->strideScore = -1;
        } else if (c->scanPass == 0) {
            bulk_scan(c, p, n);
            c->scanS1 = c->stride;
            c->scanPass = 1;
        } else {
            bulk_scan(c, p, n);
            c->scanPass = 2;
            c->scanDone = 1;
        }
        if (c->bulkOff > 0) {
            if (c->bulkOff >= n) {
                return;
            }
            p += c->bulkOff;
            n -= c->bulkOff;
        }
    }

    while (n > 0) {
        if (c->stage == NULL) {
            break;
        }
        int room = c->stageCap - c->stageLen;
        if (room <= 0) {
            break;
        }
        int take = n < room ? n : room;
        memcpy(c->stage + c->stageLen, p, (size_t) take);
        c->stageLen += take;
        p += take;
        n -= take;

        int off = 0;
        while (c->stageLen - off >= 2) {
            unsigned char *base = c->stage + off;
            int left = c->stageLen - off;
            if (!is_payload_header(base)) {
                int f = find_next_header(base, left, 1, c->stride);
                if (f == -2) {
                    break;
                }
                if (f > 0) {
                    c->loose++;                 /* 偏移自纠次数 */
                    off += f;
                } else {
                    c->resync++;
                    off += 1;
                }
                continue;
            }

            int hl = base[0];
            int info = base[1] & 0xFF;
            int fid = info & 0x01;              /* D0：同一帧内恒定，换帧翻转 */
            int eof = (info & 0x02) != 0;      /* D1：规范 EOF；本采集卡不置位，仅计数 */
            c->bulkHdr++;
            c->infoOr |= info;
            if (c->hasFid && c->lastFid != fid) {
                c->fidTog++;
            }
            c->lastFid = fid;
            c->hasFid = 1;
            if (eof) {
                c->eofSeen++;
            }

            if (c->frameCap <= 0) {
                /* 没有协商出定长帧时的兜底：仍按固定步长推进 */
                int end = c->stride;
                if (end <= hl) {
                    end = hl + 1;
                }
                if (left < end) {
                    break;
                }
                bulk_append(c, base + hl, end - hl);
                c->acc += end - hl;
                off += end;
                continue;
            }

            /* 定长 YUY2 帧：帧内 payload 等距 stride，每包净 stride-hl 字节。
               最后一个 payload 是短包，只补足 frameCap-fbufLen，处理完即到下一帧头；
               不能再按 stride 整步跨过去，否则会把下一帧的 12 字节头当像素数据，
               每帧在尾部累积固定错位，表现为画面持续水平/垂直滚动。 */
            int avail = c->stride - hl;
            if (avail <= 0) {
                avail = 1;
            }
            if (c->fbufLen >= c->frameCap) {
                bulk_publish(c, c->fbuf);
                int keep0 = c->fbufLen - c->frameCap;
                if (keep0 > 0) {
                    memmove(c->fbuf, c->fbuf + c->frameCap, (size_t) keep0);
                }
                c->fbufLen = keep0;
                c->acc = keep0;
            }
            int need = c->frameCap - c->fbufLen;
            int d = avail;
            int lastInFrame = 0;
            if (need <= avail) {
                d = need;
                lastInFrame = 1;
            }
            if (d <= 0) {
                d = avail;
                lastInFrame = 0;
            }
            int blockLen = hl + d;
            if (left < blockLen) {
                break;                         /* 等后续传输把这一包补齐 */
            }
            bulk_append(c, base + hl, d);
            c->acc += d;
            off += blockLen;
            if (lastInFrame || c->fbufLen >= c->frameCap) {
                bulk_publish(c, c->fbuf);
                int keep = c->fbufLen - c->frameCap;
                if (keep > 0) {
                    memmove(c->fbuf, c->fbuf + c->frameCap, (size_t) keep);
                }
                c->fbufLen = keep;
                c->acc = keep;
                c->eofTail = d;               /* 最近帧尾包的净数据长度（诊断） */
            }
        }
        if (off > 0) {
            c->stageLen -= off;
            if (c->stageLen > 0) {
                memmove(c->stage, c->stage + off, (size_t) c->stageLen);
            }
        }
    }
}

static void reset_urb(uvc_t *c, struct usbdevfs_urb *u, int pkts) {
    u->status = 0;
    u->actual_length = 0;
    u->start_frame = 0;
    u->error_count = 0;
    if (u->type == USBDEVFS_URB_TYPE_ISO) {
        int p = pkts > 0 ? pkts : c->packets;
        if (p > c->packets) {
            p = c->packets;
        }
        u->flags = USBDEVFS_URB_ISO_ASAP;     /* 重投也必须走 ASAP，否则按过期的 start_frame 排期 */
        u->number_of_packets = p;
        for (int i = 0; i < p; i++) {
            u->iso_frame_desc[i].status = 0;
            u->iso_frame_desc[i].actual_length = 0;
            u->iso_frame_desc[i].length = (unsigned int) c->maxPacket;
        }
    }
}

/* 在队列里找某只 URB 的下标（32 项线性扫，代价可忽略）；找不到返回 -1 */
static int urb_index(uvc_t *c, struct usbdevfs_urb *u) {
    for (int i = 0; i < c->numUrbs; i++) {
        if (c->urbs[i] == u) {
            return i;
        }
    }
    return -1;
}

/* 把一只 URB 的包数改成 p（buffer 足够大，只需改 number_of_packets 与各包 length） */
static void shrink_urb(uvc_t *c, struct usbdevfs_urb *u, int p) {
    if (p < 1) {
        p = 1;
    }
    u->flags = USBDEVFS_URB_ISO_ASAP;
    u->number_of_packets = p;
    for (int i = 0; i < p; i++) {
        u->iso_frame_desc[i].status = 0;
        u->iso_frame_desc[i].actual_length = 0;
        u->iso_frame_desc[i].length = (unsigned int) c->maxPacket;
    }
}

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* 单只 URB 重投：ENOMEM 时逐级减半，宁可个别 URB 变小，也不让队列闭死 */
static int resubmit_one(uvc_t *c, struct usbdevfs_urb *u, int p, int *outPkts) {
    for (int t = 0; t < 6; t++) {
        if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) == 0) {
            if (outPkts != NULL) {
                *outPkts = p;
            }
            return 1;
        }
        if (errno == ENOMEM && p > 1 && u->type == USBDEVFS_URB_TYPE_ISO) {
            p /= 2;
            shrink_urb(c, u, p);
            c->shrinkCount++;
            if (c->resubmitErrno == 0) {
                c->resubmitErrno = ENOMEM;
            }
            continue;
        }
        if (c->resubmitErrno == 0) {
            c->resubmitErrno = errno;
        }
        usleep(500);
    }
    return 0;
}

/* 等时环卡死自愈：一只 URB 都不完成、也没有错误上报时，把在飞的 URB 全部
   DISCARD 收回，对端点做 CLEAR_HALT 把被控制器停掉的端点重新起来，再整批重投。
   只在等时通路上做；bulk 采集卡不走这里。 */
static void quiet_recover(uvc_t *c) {
    int discarded = 0;
    for (int i = 0; i < c->numUrbs; i++) {
        struct usbdevfs_urb *u = c->urbs != NULL ? c->urbs[i] : NULL;
        if (u == NULL) {
            continue;
        }
        if (ioctl(c->fd, USBDEVFS_DISCARDURB, u) == 0) {
            discarded++;
        }
    }
    struct usbdevfs_urb *drain = NULL;
    int drained = 0;
    while (ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &drain) == 0 && drain != NULL) {
        drained++;
    }
    int ep = c->ep;
    int clearRc = ioctl(c->fd, USBDEVFS_CLEAR_HALT, &ep);
    int submitted = 0;
    for (int i = 0; i < c->numUrbs; i++) {
        struct usbdevfs_urb *u = c->urbs != NULL ? c->urbs[i] : NULL;
        if (u == NULL) {
            continue;
        }
        int p = (c->urbPkts[i] > 0) ? c->urbPkts[i] : c->packets;
        reset_urb(c, u, p);
        int got = p;
        if (resubmit_one(c, u, p, &got)) {
            c->urbPkts[i] = got;
            submitted++;
        } else if (c->parkedCount < 64) {
            c->parkedPkts[c->parkedCount] = got;
            c->parkedUrbs[c->parkedCount++] = u;
        } else {
            c->urbsLost++;
        }
    }
    c->quietRecover++;
    c->quietDiscard = drained;
    LOGI("quiet recover #%d discarded=%d drained=%d clear_halt=%d(%s) submitted=%d/%d",
         c->quietRecover, discarded, drained, clearRc,
         clearRc == 0 ? "ok" : strerror(errno), submitted, c->numUrbs);
}

static void *uvc_thread(void *arg) {
    uvc_t *c = (uvc_t *) arg;
    c->lastReapMs = now_ms();
    c->beatMs = c->lastReapMs;
    while (c->running) {
        struct usbdevfs_urb *u = NULL;
        int r = ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &u);
        if (r < 0) {
            if (errno == EAGAIN) {
                long long now = now_ms();
                if (c->parkedCount > 0 && now >= c->parkedRetryAt) {
                    c->parkedRetryAt = now + 200;
                    for (int k = 0; k < c->parkedCount; ) {
                        if (ioctl(c->fd, USBDEVFS_SUBMITURB, c->parkedUrbs[k]) == 0) {
                            c->parkedUrbs[k] = c->parkedUrbs[--c->parkedCount];
                            c->parkedPkts[k] = c->parkedPkts[c->parkedCount];
                        } else {
                            k++;
                        }
                    }
                }
                /* 等时环卡死：250ms 一只都不完成也没有错误 → 收回重投 + 端点 CLEAR_HALT。
                   每只 URB 只覆盖 8 个微帧，整个环不过 32ms，控制器偶发欠载就会把端点停掉，
                   端点一停就再也不回收，表现为「数字全 0、帧数不动」。 */
                if (!c->bulk && c->reapCount > 0
                    && now - c->lastReapMs > 250 && c->quietRecover < 64) {
                    quiet_recover(c);
                    c->lastReapMs = now_ms();
                }
                if (now - c->beatMs >= 1000) {
                    c->beatMs = now;
                    LOGI("hb reaps=%d quietAgo=%lldms recover=%d frames=%d",
                         c->reapCount, now - c->lastReapMs, c->quietRecover, c->frames);
                }
                usleep(1000);
                continue;
            }
            c->errors++;
            c->errReap++;
            usleep(2000);
            continue;
        }
        if (u == NULL) {
            continue;
        }
        if (u->status != 0) {
            c->errors++;
            c->errStatus++;
            c->lastStatus = u->status;      /* -EXDEV / -EPROTO / -ENOENT / -ESHUTDOWN */
        } else if (u->type == USBDEVFS_URB_TYPE_ISO) {
            for (int i = 0; i < u->number_of_packets; i++) {
                if (u->iso_frame_desc[i].status != 0) {
                    c->pktErr++;
                    if (u->iso_frame_desc[i].status == -EXDEV) {
                        c->pktErrExdev++;
                    } else {
                        c->pktErrOther++;
                    }
                    continue;
                }
                int actual = (int) u->iso_frame_desc[i].actual_length;
                if (actual <= 0) {
                    c->isoZero++;
                    continue;
                }
                c->isoPkts++;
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
        int idx = urb_index(c, u);
        int p = (idx >= 0 && c->urbPkts[idx] > 0) ? c->urbPkts[idx] : c->packets;
        reset_urb(c, u, p);
        c->reapCount++;
        c->lastReapMs = now_ms();
        /* 重投失败不能把 URB 丢掉，否则队列只会越来越浅（0.3.23 就是塌到 1 只）。
           ENOMEM 的来源是 xHCI 要为一整批 iso 描述符扩环，同一时刻重排的太多就失败：
           逐级把这只 URB 的包数减半再投，宁可个别 URB 变小，也不让队列闭死。 */
        int got = p;
        int back = resubmit_one(c, u, p, &got);
        if (back) {
            if (idx >= 0) {
                c->urbPkts[idx] = got;
            }
            if (got < c->minPkts) {
                c->minPkts = got;
            }
        } else {
            c->errors++;
            c->errResubmit++;
            if (c->parkedCount < 64) {
                c->parkedPkts[c->parkedCount] = got;
                c->parkedUrbs[c->parkedCount++] = u;
            } else {
                c->urbsLost++;          /* 暂存也满了，这只 URB 只能放弃 */
            }
        }
    }
    return NULL;
}

static void free_urbs(uvc_t *c) {
    if (c->urbs == NULL && c->buffers == NULL) {
        return;
    }
    for (int i = 0; i < c->numUrbs; i++) {
        struct usbdevfs_urb *u = c->urbs != NULL ? c->urbs[i] : NULL;
        if (u != NULL) {
            ioctl(c->fd, USBDEVFS_DISCARDURB, u);
        }
    }
    /* 无论 DISCARD 是否成功，都要排空已完成/已取消队列中的 URB，
       否则可能在内核仍持有 buffer 时释放用户态缓冲区。 */
    struct usbdevfs_urb *u = NULL;
    while (ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &u) == 0 && u != NULL) {
        /* 排空 */
    }
    for (int i = 0; i < c->numUrbs; i++) {
        if (c->urbs != NULL) {
            free(c->urbs[i]);
            c->urbs[i] = NULL;
        }
        if (c->buffers != NULL) {
            free(c->buffers[i]);
            c->buffers[i] = NULL;
        }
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
        c->urbPkts[i] = packets;
        if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) != 0) {
            if (c->submitErrno == 0) {
                c->submitErrno = errno;
            }
            set_error("submit urb");
            LOGE("submit urb %d (packets=%d) failed: %s", i, packets, strerror(errno));
            break;
        }
        submitted++;
    }
    c->minPkts = packets;
    c->urbsReal = submitted;
    c->packetsReal = packets;
    if (!c->bulk) {
        LOGI("submit try packets=%d urbs=%d ok=%d errno=%d(%s)",
             packets, numUrbs, submitted, c->submitErrno,
             c->submitErrno ? strerror(c->submitErrno) : "-");
    }
    /* 部分提交不能算成功：否则队列深度低于所选档位，且不会触发下一档退让。
       由调用方统一 DISCARD/REAP 已提交的 URB，再尝试更保守的完整档位。 */
    if (submitted != numUrbs) {
        LOGE("partial URB queue rejected: submitted=%d requested=%d",
             submitted, numUrbs);
        return 0;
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
    free(c->fbuf);
    free(c->ready);
    if (c->mutexReady) {
        pthread_mutex_destroy(&c->lock);
    }
    free(c);
}

JNIEXPORT jint JNICALL
Java_com_thinker91130_camport_UvcIsoc_start0(JNIEnv *env, jclass clz,
                                             jint fd, jint ep, jint maxPacket,
                                             jint frameCap, jint numUrbs, jint packets,
                                             jint bulkPayload, jboolean bulk,
                                             jint microFrames) {
    (void) env;
    (void) clz;
    if (g_ctx != NULL) {
        /* 上一会话没来得及收尾：强制回收，避免 fd 已关还继续投 URB */
        LOGE("previous session still alive, force releasing");
        uvc_t *old = g_ctx;
        g_ctx = NULL;
        release_ctx(old);
    }
    g_lastError[0] = '\0';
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
    /* 从第一包开始累计；等时帧边界同时参考固定帧长与 FID，不依赖设备必须发送 EOF。 */
    c->aligned = 1;
    c->strictEof = 0;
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
        c->fbufCap = frameCap + 2 * BULK_STRIDE_DEFAULT + 64;
        c->fbuf = (unsigned char *) malloc((size_t) c->fbufCap);
        c->fbufLen = 0;
        c->acc = 0;
        c->eofTail = 0;
        if (c->stage == NULL || c->fbuf == NULL) {
            release_ctx(c);
            return -6;
        }
    }

    /* 退让档位：
       - microFrames 仅作诊断。URB 是持续回收并重投的环形队列，不能仅因队列窗口短于一帧
         就断言会断流；也不能为凑足一帧微帧数盲目增加描述符，避免 xHCI ENOMEM。
       - 等时资源不足时按预设档位逐级降低包数/URB 数；每个档位必须完整提交才算成功。
       - 批量没有微帧概念，沿用原档位。 */
    int attempts = 0;
    int submitted = 0;
    int packetsTry[5];
    int urbsTry[5];
    /* 退让只做「减」：包数和 URB 数逐级减半，总 iso 描述符数随档位下降。
       实测把包数往上抬（32×17）会让首次回收后的重投全部 ENOMEM（xHCI 扩环失败），
       所以覆盖一帧只作为诊断信息打出来，不再拿它抬高包数。 */
    int halfP = packets / 2 > 0 ? packets / 2 : 1;
    int quarterP = packets / 4 > 0 ? packets / 4 : 1;
    if (c->bulk) {
        packetsTry[0] = packets;      packetsTry[1] = halfP;
        packetsTry[2] = 2;            packetsTry[3] = 1;
        packetsTry[4] = 1;
        urbsTry[0] = numUrbs;         urbsTry[1] = numUrbs;
        urbsTry[2] = numUrbs;         urbsTry[3] = numUrbs / 2;
        urbsTry[4] = numUrbs / 4;
    } else {
        int u2 = numUrbs / 2 > 0 ? numUrbs / 2 : numUrbs;
        int u4 = numUrbs / 4 > 0 ? numUrbs / 4 : 1;
        packetsTry[0] = packets;      urbsTry[0] = numUrbs;
        packetsTry[1] = halfP;        urbsTry[1] = numUrbs;
        packetsTry[2] = packets;      urbsTry[2] = u2;
        packetsTry[3] = halfP;        urbsTry[3] = u2;
        packetsTry[4] = quarterP;     urbsTry[4] = u4;
        int micro = microFrames > 0 ? microFrames : 0;
        LOGI("isoc coverage microFrames=%d (info only) %dx%d -> %dx%d -> %dx%d -> %dx%d -> %dx%d",
             micro,
             urbsTry[0], packetsTry[0], urbsTry[1], packetsTry[1], urbsTry[2], packetsTry[2],
             urbsTry[3], packetsTry[3], urbsTry[4], packetsTry[4]);
    }
    for (int i = 0; i < 5 && submitted <= 0; i++) {
        int p = packetsTry[i] > 0 ? packetsTry[i] : 1;
        int n = urbsTry[i] > 0 ? urbsTry[i] : 1;
        attempts++;
        LOGI("start attempt %d packets=%d urbs=%d", i + 1, p, n);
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
    jint values[34] = {0};
    if (g_ctx != NULL) {
        values[0] = g_ctx->frames;
        values[1] = g_ctx->errors;
        values[2] = g_ctx->drops;
        values[3] = g_ctx->pktErr;
        values[4] = g_ctx->xferCount > 0 ? (int) (g_ctx->xferSum / g_ctx->xferCount) : 0;
        values[5] = g_ctx->xferMax;
        values[6] = g_ctx->resync;
        values[7] = g_ctx->bulkHdr;
        values[8] = g_ctx->bulk ? g_ctx->loose : g_ctx->quietRecover;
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
        /* 等时体检：收到数据的包数 / 空微帧 / 帧边界数 / FID 换帧丢帧 / 帧尾不满的帧数与平均缺口 */
        values[13] = g_ctx->isoPkts;
        values[14] = g_ctx->isoZero;
        values[15] = g_ctx->eofSeen;
        values[16] = g_ctx->fidTog;
        values[17] = g_ctx->shortCnt;
        values[18] = g_ctx->shortCnt > 0 ? (int) (g_ctx->shortSum / g_ctx->shortCnt) : 0;
        values[19] = g_ctx->pktErrExdev;
        values[20] = g_ctx->pktErrOther;
        values[21] = g_ctx->eofTail;
        /* 等时队列体检：实际提交的 URB 数 / 每 URB 包数 / 提交与回收各阶段失败数 */
        values[22] = g_ctx->urbsReal;
        values[23] = g_ctx->packetsReal;
        values[24] = g_ctx->submitErrno;
        values[25] = g_ctx->errReap;
        values[26] = g_ctx->errStatus;
        values[27] = g_ctx->errResubmit;
        values[28] = g_ctx->parkedCount + g_ctx->urbsLost;   /* 当前没在飞的 URB 数 */
        values[29] = g_ctx->lastStatus;
        values[30] = g_ctx->resubmitErrno;
        values[31] = g_ctx->shrinkCount;
        values[32] = g_ctx->minPkts;
        values[33] = g_ctx->infoOr;
    }
    jintArray arr = (*env)->NewIntArray(env, 34);
    (*env)->SetIntArrayRegion(env, arr, 0, 34, values);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_thinker91130_camport_UvcIsoc_hexDump(JNIEnv *env, jclass clz) {
    (void) clz;
    if (g_bulkDump[0] == 0) {
        return NULL;
    }
    jstring out = (*env)->NewStringUTF(env, g_bulkDump);
    g_bulkDump[0] = 0;          /* 只交出去一次 */
    return out;
}

JNIEXPORT jint JNICALL
Java_com_thinker91130_camport_UvcIsoc_resetDevice(JNIEnv *env, jclass clz, jint fd) {
    (void) env;
    (void) clz;
    if (fd < 0) {
        return -1;
    }
    /* 设备级复位：清掉上一次挂死没释放的等时预约与端点状态。只在 claim 之前调用。 */
    if (ioctl(fd, USBDEVFS_RESET, 0) != 0) {
        set_error("USBDEVFS_RESET");
        LOGE("USBDEVFS_RESET fd=%d failed: %s", fd, strerror(errno));
        return -errno;
    }
    LOGI("USBDEVFS_RESET fd=%d ok", fd);
    return 0;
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
