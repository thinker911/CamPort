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
    int scanPass;     /* 步长已独立量了几条传输（要求两次一致才采用） */
    int scanS1;
    unsigned char *fbuf;   /* 批量：帧数据连续缓冲（帧尾按 EOF 定位） */
    int fbufLen;
    int fbufCap;
    long long acc;        /* 从开流起累计收到的帧数据字节，用来算帧尾落在 payload 内的位置 */
    int eofTail;          /* 诊断：帧尾那条 payload 里属于下一帧的尾巴长度 */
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
    /* --- 0.3.47：环自愈 + 帧容错（等时专用，批量路径行为保持原样） --- */
    unsigned char *parked;   /* 1 = 该 URB 已分配但当前不在环里（提交失败过） */
    int parkedCount;         /* 不在环里的 URB 数 */
    int urbsReal;            /* 当前真正在环里的 URB 数（诊断） */
    int submitErrno;         /* 最近一次提交失败的 errno */
    int errResubmit;         /* 提交/补投失败次数 */
    int gapFill;             /* 因 iso 包报错补零的字节数 */
    int padFrames;           /* 帧尾不满、补黑后照样发布的帧数 */
    long long padBytes;
    /* 0.3.49-errdiag：iso 包错误按内核 errno 分类（status 是负值 errno） */
    int ieProto;             /* -EPROTO(71) */
    int ieIlseq;             /* -EILSEQ(84) */
    int ieTime;              /* -ETIME(62) */
    int iePipe;              /* -EPIPE(32) */
    int ieOverflow;          /* -EOVERFLOW(75) */
    int ieExdev2;            /* -EXDEV(18) */
    int ieOther;
    int ieLast;              /* 最近一次 iso 包 status 原值（负 errno） */
    int urbStCnt;            /* URB 整体 status!=0 的次数 */
    int urbStLast;           /* 最近一次 URB status */
    /* 0.3.50：环上限 + 卡死自愈 */
    int urbCap;              /* 在环 URB 上限（实测稳定值，超过会给控制器塞爆周期表） */
    long long lastReapMs;    /* 最近一次成功回收到 URB 的时刻 */
    int recyclePending;      /* 已经排空重投过一次，等它是否恢复 */
    int stalls;              /* 判定为「环停止回收」的次数 */
    int recycles;            /* 排空重投次数 */
    int needRestart;         /* 排空重投也救不回来，交给 Java 做流级重启 */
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
        c->fidTog++;
        c->drops++;
        c->pendingLen = 0;
    }
    c->hasFid = 1;
    c->lastFid = fid;

    push_bytes(c, data, len);

    if (eof) {
        c->eofSeen++;
        if (c->pendingLen == c->frameCap) {
            publish_frame(c);
        } else if (!c->bulk && c->pendingLen > 0
                   && (long long) c->pendingLen * 3 >= (long long) c->frameCap * 2) {
            /* 0.3.47：帧内丢包让帧尾凑不满时不再整帧扔掉，缺口补黑照常发布。
               数据是行主序的，缺的都在帧尾，观感上是底部一条黑边，而不是整屏卡住。 */
            int miss = c->frameCap - c->pendingLen;
            memset(c->pending + c->pendingLen, 0, (size_t) miss);
            c->pendingLen = c->frameCap;
            c->padFrames++;
            c->padBytes += miss;
            publish_frame(c);
        } else if (c->pendingLen > 0) {
            /* 字节数差太多说明中途丢了包：整帧丢弃，宁可不刷新也不要画出错位画面 */
            c->shortCnt++;
            c->shortSum += (long long) (c->frameCap - c->pendingLen);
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
#define BULK_STAGE_CAP (2 * 16384 + 512)

/* payload 头判定：首字节是头长（2..12），第二字节是 info，UVC 规定只有低 2 位有效 */
static int is_payload_header(const unsigned char *p) {
    unsigned char b = p[0];
    if (b < 2 || b > 12) {
        return 0;
    }
    return (p[1] & 0xFC) == 0;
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

/* 这条 payload 带 EOF：帧的最后一字节在它内部第 r 个数据字节处（开流即帧首，按累计量取模算）。
   d 是这条 payload 的数据长度；返回 1 表示收了一帧。 */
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
    if (maxK < 4) {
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
    for (int S = 15000; S <= 16384; S++) {
        int maxK = 0;
        for (int k = 1; k <= 8; k++) {
            if ((long long) k * S < n) {
                maxK = k;
            }
        }
        if (maxK < 5) {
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
        c->stride = BULK_STRIDE_DEFAULT;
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

    if (!c->scanDone) {
        int big = n >= c->stride * 6;
        if (!big) {
            if (c->xferSeen < 100) {
                /* 开流前的小探测包定不出步长，但它们本来就是无效数据，直接丢 */
                return;
            }
            c->scanDone = 1;
            c->stride = BULK_STRIDE_DEFAULT;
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
        int rTmp = -1;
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
            int eof = (base[1] & 0x02) != 0;
            int end = c->stride;
            int trimmed = 0;
            if (eof) {
                /* 帧尾那条按规范会比标准步长短：用它后面那条 payload 的起点定真实长度 */
                int f = find_next_header(base, left, hl, c->stride);
                if (f == -2) {
                    break;
                }
                if (f > hl && f < end) {
                    end = f;
                    trimmed = 1;
                }
            }
            if (end <= hl) {
                end = hl + 1;
            }
            if (left < end) {
                break;                         /* 等后面的传输补齐 */
            }
            bulk_append(c, base + hl, end - hl);
            c->acc += end - hl;
            if (eof) {
                bulk_close_frame(c, end - hl, trimmed, &rTmp);
            }
            off += end;
        }
        if (off > 0) {
            c->stageLen -= off;
            if (c->stageLen > 0) {
                memmove(c->stage, c->stage + off, (size_t) c->stageLen);
            }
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

/* 0.3.47：iso 包报错（数据其实丢了）时按一个包的长度补零，
   保证后面的行不会整体上移 —— 只在帧中间补，帧首的错包补了反而会错位 */
static void feed_gap(uvc_t *c, int len) {
    if (c->bulk || !c->aligned || len <= 0) {
        return;
    }
    if (c->pendingLen <= 0 || c->pendingLen >= c->frameCap) {
        return;
    }
    int room = c->frameCap - c->pendingLen;
    int n = len < room ? len : room;
    memset(c->pending + c->pendingLen, 0, (size_t) n);
    c->pendingLen += n;
    c->gapFill += n;
}

/* 找到这只 URB 在环里的下标（补投时要标记它是否已回到环里） */
static int urb_index(uvc_t *c, struct usbdevfs_urb *u) {
    if (c->urbs == NULL) {
        return -1;
    }
    for (int i = 0; i < c->numUrbs; i++) {
        if (c->urbs[i] == u) {
            return i;
        }
    }
    return -1;
}

/* 投一只 URB：失败就挂成 parked（不再丢 URB，等会儿再补） */
static int submit_one(uvc_t *c, struct usbdevfs_urb *u, int idx) {
    reset_urb(c, u);
    if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) < 0) {
        c->submitErrno = errno;
        c->errResubmit++;
        if (c->parked != NULL && idx >= 0 && !c->parked[idx]) {
            c->parked[idx] = 1;
            c->parkedCount++;
        }
        return -1;
    }
    if (c->parked != NULL && idx >= 0 && c->parked[idx]) {
        c->parked[idx] = 0;
        c->parkedCount--;
    }
    return 0;
}

/* 单调时钟毫秒，只给卡死判定用 */
static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long) ts.tv_sec * 1000LL + (long long) (ts.tv_nsec / 1000000);
}

/* 把 parked 的 URB 补回环里，但**最多补到 urbCap 只**。
   实测把这颗内窥镜的在环 URB 推过 16 只（32×16 包 = 64ms 周期预算）后，
   主机控制器会直接停掉该端点的周期调度（帧数冻结、park=0、零传输错误），
   所以这里宁可空着也不越界；一遇到 ENOMEM 就停手，下一轮再试。 */
static int refill_ring(uvc_t *c) {
    int ok = 0;
    if (c->parked == NULL) {
        return 0;
    }
    int inFlight = c->numUrbs - c->parkedCount;
    for (int i = 0; i < c->numUrbs && inFlight < c->urbCap; i++) {
        if (!c->parked[i]) {
            continue;
        }
        if (c->urbs[i] == NULL) {
            continue;
        }
        if (submit_one(c, c->urbs[i], i) == 0) {
            ok++;
            inFlight++;
        } else {
            usleep(1000);
            break;
        }
    }
    c->urbsReal = c->numUrbs - c->parkedCount;
    return ok;
}

/* 整环排空后重投：主机控制器不再回收时，把在环 URB 全撤下、收齐完成队列，再按上限投一批。
   DISCARDURB 是异步的 —— 撤下的 URB 必须真的从完成队列回来才能重新提交，
   所以这里带 200ms 超时循环 drain；收不回来就别假装成功，直接升级给 Java 流级重启
   （stop 会 join 原生线程并彻底释放所有 URB，比在环里空转可靠）。 */
static void recycle_ring(uvc_t *c) {
    int inflight = c->numUrbs - c->parkedCount;
    if (inflight <= 0) {
        c->lastReapMs = now_ms();
        c->recyclePending = 1;
        return;
    }
    for (int i = 0; i < c->numUrbs; i++) {
        if (c->urbs[i] != NULL && !c->parked[i]) {
            ioctl(c->fd, USBDEVFS_DISCARDURB, c->urbs[i]);
        }
    }
    int recovered = 0;
    long long deadline = now_ms() + 200;
    while (recovered < inflight && now_ms() < deadline) {
        int got = 0;
        struct usbdevfs_urb *u = NULL;
        while (ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &u) == 0 && u != NULL) {
            int idx = urb_index(c, u);
            if (idx >= 0 && !c->parked[idx]) {
                c->parked[idx] = 1;
                c->parkedCount++;
                recovered++;
            }
            got++;
            if (got > c->numUrbs) {
                break;
            }
        }
        if (recovered < inflight) {
            usleep(200);
        }
    }
    c->recycles++;
    c->lastReapMs = now_ms();
    if (recovered < inflight) {
        /* 有 URB 撤不回来：环已经不可信，别重投（会把还在内核手里的 URB 顶成 EBUSY），
           直接把重启请求交给 Java；Java 那边不再有「必须出过 25 帧」的门槛 */
        c->needRestart = 1;
        c->recyclePending = 0;
        LOGI("recycle #%d: only %d/%d urb recovered -> ask restart", c->recycles,
             recovered, inflight);
        return;
    }
    refill_ring(c);
    c->recyclePending = 1;
    LOGI("recycle ring #%d: recovered=%d inflight=%d parked=%d", c->recycles,
         recovered, c->numUrbs - c->parkedCount, c->parkedCount);
}

static void *uvc_thread(void *arg) {
    uvc_t *c = (uvc_t *) arg;
    /* 批量线路保持 1ms 空闲节拍（行为与 0.3.23 一致）；等时降到 200µs，
       因为每只 URB 只覆盖 2ms 的流，1ms 的空闲等待就吃掉半个环的时间轴 */
    const int idleUs = c->bulk ? 1000 : 200;
    while (c->running) {
        int progress = 0;
        /* 一次醒来连续回收多只，避免「收一只、投一只、再睡 1ms」的低效节奏 */
        for (int burst = 0; burst < 32 && c->running; burst++) {
            struct usbdevfs_urb *u = NULL;
            if (ioctl(c->fd, USBDEVFS_REAPURBNDELAY, &u) < 0) {
                if (errno == EAGAIN) {
                    break;
                }
                c->errors++;
                usleep(1000);
                break;
            }
            if (u == NULL) {
                break;
            }
            progress = 1;
            int idx = urb_index(c, u);
            if (u->status != 0) {
                c->errors++;
                c->urbStCnt++;
                c->urbStLast = u->status;
            } else if (u->type == USBDEVFS_URB_TYPE_ISO) {
                for (int i = 0; i < u->number_of_packets; i++) {
                    if (u->iso_frame_desc[i].status != 0) {
                        int st = u->iso_frame_desc[i].status;
                        int code = st < 0 ? -st : st;
                        c->pktErr++;
                        c->ieLast = st;
                        if (st == -EXDEV) {
                            c->pktErrExdev++;
                            c->ieExdev2++;
                        } else {
                            c->pktErrOther++;
                            switch (code) {
                                case EPROTO:    c->ieProto++; break;
                                case EILSEQ:    c->ieIlseq++; break;
                                case ETIME:     c->ieTime++; break;
                                case EPIPE:     c->iePipe++; break;
                                case EOVERFLOW: c->ieOverflow++; break;
                                default:        c->ieOther++; break;
                            }
                        }
                        feed_gap(c, c->maxPacket);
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
            if (idx < 0) {
                reset_urb(c, u);
                if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) < 0) {
                    c->errors++;
                    usleep(1000);
                }
            } else if (submit_one(c, u, idx) < 0) {
                usleep(200);
            }
        }
        if (c->parkedCount > 0) {
            refill_ring(c);
        } else {
            c->urbsReal = c->numUrbs;
        }
        if (progress) {
            c->lastReapMs = now_ms();
            c->recyclePending = 0;
        } else if (!c->bulk) {
            /* 300ms 一只都不回收、环里还有 URB：判定为「环停止回收」（实测表现为帧数冻结、
               park=0、零传输错误），先排空重投；重投后再 700ms 仍无回收才请 Java 流级重启 */
            long long t = now_ms();
            int inFlight = c->numUrbs - c->parkedCount;
            long long quiet = t - c->lastReapMs;
            if (c->needRestart == 0 && inFlight > 0 && quiet >= 300) {
                if (!c->recyclePending) {
                    c->stalls++;
                    recycle_ring(c);
                } else if (quiet >= 700) {
                    c->needRestart = 1;
                    c->recyclePending = 0;
                    c->lastReapMs = t;
                    LOGI("ring still dead after recycle, ask java restart (stalls=%d)", c->stalls);
                }
            }
        }
        if (!progress) {
            usleep((useconds_t) idleUs);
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
    c->parkedCount = 0;
    c->urbs = (struct usbdevfs_urb **) calloc((size_t) numUrbs, sizeof(struct usbdevfs_urb *));
    c->buffers = (unsigned char **) calloc((size_t) numUrbs, sizeof(unsigned char *));
    c->parked = (unsigned char *) calloc((size_t) numUrbs, sizeof(unsigned char));
    if (c->urbs == NULL || c->buffers == NULL || c->parked == NULL) {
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
        /* 0.3.50：开流时也只投到 urbCap，剩余的挂 parked 等取流线程按需补，
           避免一上来就把整圈 32 只塞进控制器的周期表（那正是卡死触发点） */
        if (submitted >= c->urbCap) {
            c->parked[i] = 1;
            c->parkedCount++;
            continue;
        }
        if (ioctl(c->fd, USBDEVFS_SUBMITURB, u) != 0) {
            /* 0.3.47：投失败不再 break 丢 URB，先挂 parked 继续试后面的；
               循环里 refill_ring 会一直补，环能自己长回来 */
            set_error("submit urb");
            c->submitErrno = errno;
            c->errResubmit++;
            c->parked[i] = 1;
            c->parkedCount++;
            usleep(200);
            continue;
        }
        submitted++;
    }
    c->urbsReal = submitted;
    LOGI("submit %d/%d urbs (packets=%d) parked=%d errno=%d",
         submitted, numUrbs, packets, c->parkedCount, c->submitErrno);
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
    free(c->parked);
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
    /* 等时靠启动时等一个 EOF 对齐；批量也走同一规则（用 payload 的 EOF 位定帧边界） */
    c->aligned = 0;
    c->strictEof = c->bulk ? 0 : 1;
    /* 等时环上限：实测 16 只 × 16 包（≈32ms 覆盖）稳定，推过 16 只控制器就停调度 */
    c->urbCap = c->bulk ? numUrbs : (numUrbs > 16 ? 16 : numUrbs);
    c->lastReapMs = now_ms();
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

    /* 带宽不足时逐级退让。0.3.47 先试「包数更多、URB 更少」的组合：
       实测 32×16 只能投进 16 只（约 32ms 的环），用 32 包/只可以在同样带宽下
       把补投次数减半；投不进的 URB 挂 parked，由取流线程持续补回。 */
    int attempts = 0;
    int submitted = 0;
    int packetsTry[5] = {packets * 2, packets, packets, packets / 2, 2};
    int urbsTry[5] = {16, numUrbs, numUrbs / 2, numUrbs / 2, 4};
    for (int i = 0; i < 5 && submitted <= 0; i++) {
        int p = packetsTry[i] > 0 ? packetsTry[i] : 1;
        int n = urbsTry[i] > 0 ? urbsTry[i] : 1;
        attempts++;
        submitted = alloc_and_submit(c, p, n);
        if (submitted <= 0) {
            free_urbs(c);
            free(c->urbs);
            free(c->buffers);
            free(c->parked);
            c->parked = NULL;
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
    /* 阶梯提交时的 ENOMEM 只要最终开流成功就不是当前错误，清掉避免报告一直显示旧 errno；
       运行中再次提交失败会重新 set_error */
    g_lastError[0] = '\0';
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
    jint values[48] = {0};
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
        /* 0.3.47 环自愈 / 帧容错体检 */
        values[22] = g_ctx->urbsReal;
        values[23] = g_ctx->packets;
        values[24] = g_ctx->submitErrno;
        values[27] = g_ctx->errResubmit;
        values[28] = g_ctx->parkedCount;
        values[31] = g_ctx->gapFill;
        values[32] = g_ctx->padFrames;
        /* 0.3.49-errdiag：iso 错误 errno 分类 */
        values[34] = g_ctx->ieProto;
        values[35] = g_ctx->ieIlseq;
        values[36] = g_ctx->ieTime;
        values[37] = g_ctx->iePipe;
        values[38] = g_ctx->ieOverflow;
        values[39] = g_ctx->ieExdev2;
        values[40] = g_ctx->ieOther;
        values[41] = g_ctx->ieLast;
        values[42] = g_ctx->urbStCnt;
        values[43] = g_ctx->urbStLast;
        values[44] = g_ctx->needRestart;      /* Java 读它决定是否流级重启（读完清零） */
        values[45] = g_ctx->stalls;
        values[46] = g_ctx->recycles;
        values[47] = g_ctx->urbCap;
    }
    jintArray arr = (*env)->NewIntArray(env, 44);
    (*env)->SetIntArrayRegion(env, arr, 0, 44, values);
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

/* 0.3.50：Java 重启流之前先把 needRestart 消费掉，避免重启完又被同一个标志再触发一次 */
JNIEXPORT jint JNICALL
Java_com_thinker91130_camport_UvcIsoc_clearRestart(JNIEnv *env, jclass clz) {
    (void) env;
    (void) clz;
    if (g_ctx == NULL) {
        return 0;
    }
    int v = g_ctx->needRestart;
    g_ctx->needRestart = 0;
    return v;
}
