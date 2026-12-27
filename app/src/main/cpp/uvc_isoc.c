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
#include <sys/resource.h>
#include <sys/syscall.h>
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
    int frameBad;            /* 0.3.63：当前帧是否出现过 iso 错误包 / UVC 头 ERR / 非法头 */
    int corruptDrop;         /* 因传输错误且不完整而丢弃（不上屏）的帧数 */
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
    /* 0.3.58：实际收到的字节总量(KiB)、UVC 头 ERR 位、可疑/非法头长度 */
    unsigned long long dataBytes;
    int hdrErr;
    int hdrBad;
    /* 0.3.59：已出帧的平均填充率（收到字节 / 整帧字节），用来看“是设备少发还是我们漏采” */
    unsigned long long fillSum;
    int fillCnt;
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
    if (c->pendingLen > 0) {
        c->fillSum += (unsigned long long) c->pendingLen;
        c->fillCnt++;
    }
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

/* YUY2 补黑：偶数位是 Y=0，奇数位是 U/V=128（中性色度）。
   直接 memset(0) 会把色度也写成 0，缺数据的宏块被解成刺眼的亮绿条。 */
static void fill_black_yuy2(uvc_t *c, int from, int miss) {
    for (int i = 0; i < miss; i++) {
        int pos = from + i;
        c->pending[pos] = (pos & 1) ? (unsigned char) 0x80 : (unsigned char) 0x00;
    }
}

/* 丢弃当前残帧时统一记账：宁可停在上一张完整帧，也不把错位/缺块画成花屏。 */
static void drop_partial(uvc_t *c, int corrupt) {
    if (c->pendingLen > 0) {
        c->fillSum += (unsigned long long) c->pendingLen;
        c->fillCnt++;
        c->shortCnt++;
        c->shortSum += (long long) (c->frameCap - c->pendingLen);
    }
    c->drops++;
    if (corrupt) {
        c->corruptDrop++;
    }
    c->pendingLen = 0;
}

/* 一个 payload（已剥头）到达：负责 FID 换帧检测与 EOF 收尾。
   payloadBad=该 payload 自身带 UVC ERR 位或非法头；iso 包级错误由取流线程置 frameBad。 */
static void accept_payload(uvc_t *c, const unsigned char *data, int len,
                           int fid, int eof, int payloadBad) {
    if (!c->aligned) {
        /* 起点未对齐：只等某个 payload 的 EOF 出现，之后从帧首开始收 */
        if (eof) {
            c->aligned = 1;
            c->hasFid = 1;
            c->lastFid = fid;
            c->pendingLen = 0;
            c->frameBad = 0;
        }
        return;
    }

    if (c->hasFid && fid != c->lastFid && c->pendingLen > 0) {
        /* FID 翻转意味着新帧开始。旧帧只有在“没检测到传输错误”且收到 2/3 以上时
           才补黑发布；一旦本帧丢过 iso 包/带 ERR 位，字节流已经错位，补尾也修不好
           中间的行偏移，直接丢弃，画面停在上一张完整帧，避免绿条和斜移花屏。 */
        c->fidTog++;
        int oldBad = c->frameBad;
        if (!c->bulk && !oldBad && c->pendingLen * 3 >= c->frameCap * 2) {
            int miss = c->frameCap - c->pendingLen;
            fill_black_yuy2(c, c->pendingLen, miss);
            c->pendingLen = c->frameCap;
            c->padFrames++;
            c->padBytes += miss;
            publish_frame(c);
        } else {
            drop_partial(c, oldBad);
        }
        /* 当前 payload 属于新帧，它自身的错误标记不能算到旧帧头上 */
        c->frameBad = payloadBad;
    } else {
        c->frameBad |= payloadBad;
    }
    c->hasFid = 1;
    c->lastFid = fid;

    push_bytes(c, data, len);

    if (eof) {
        c->eofSeen++;
        int bad = c->frameBad;
        if (c->pendingLen == c->frameCap) {
            /* 长度正好说明没有整段丢失，几何对齐是对的；即使个别 payload 带 ERR，
               也只是局部宏块瑕疵，照常发布。 */
            publish_frame(c);
        } else if (!c->bulk && !bad && c->pendingLen > 0
                   && (long long) c->pendingLen * 3 >= (long long) c->frameCap * 2) {
            /* 无包错误却差少量尾字节（设备正常短收尾）：补中性黑，底部一条黑边。 */
            int miss = c->frameCap - c->pendingLen;
            fill_black_yuy2(c, c->pendingLen, miss);
            c->pendingLen = c->frameCap;
            c->padFrames++;
            c->padBytes += miss;
            publish_frame(c);
        } else if (c->pendingLen > 0) {
            /* 差太多，或中途确实丢过包：整帧丢弃，不画错位画面 */
            drop_partial(c, bad);
        }
        c->frameBad = 0;
    } else if (!c->strictEof && c->pendingLen >= c->frameCap) {
        publish_frame(c);
        c->frameBad = 0;
    }
}

/* 解析 2..12 字节的 payload header；非法长度时按最小 2 字节兜底，保持旧行为。 */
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

/* 等时：每个 iso 包通常是一条 UVC payload；统计头错误位和明显非法头长度。 */
static void feed(uvc_t *c, const unsigned char *data, int len) {
    if (len < 2) {
        c->hdrBad++;
        return;
    }
    int rawHl = data[0];
    int payloadBad = 0;
    if (rawHl < 2 || rawHl > 12 || rawHl > len) {
        c->hdrBad++;
        payloadBad = 1;
    }
    if (data[1] & 0x40) {
        c->hdrErr++;
        payloadBad = 1;
    }
    int fid = 0;
    int eof = 0;
    int hl = parse_header(data, len, &fid, &eof);
    if (hl <= 0) {
        return;
    }
    accept_payload(c, data + hl, len - hl, fid, eof, payloadBad);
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

/* 把 parked 的 URB 全部补回环里；一遇到 ENOMEM 就停手，下一轮再试。
   0.3.23 原来是「提交失败 → errors++ → URB 永久丢失」，环只会越跑越小。
   0.3.61：失败后按指数退避，别让补投在 ENOMEM 上空转成千次/秒（实测 15 秒刷了
   1.4 万次补投，把取流线程的 CPU 全吃掉，环却一只都没补回来）。 */
static int refill_ring(uvc_t *c) {
    static int fails = 0;
    int ok = 0;
    if (c->parked == NULL) {
        return 0;
    }
    for (int i = 0; i < c->numUrbs; i++) {
        if (!c->parked[i]) {
            continue;
        }
        if (c->urbs[i] == NULL) {
            continue;
        }
        if (submit_one(c, c->urbs[i], i) == 0) {
            ok++;
        } else {
            if (fails < 6) {
                fails++;
            }
            usleep((useconds_t) (500u << (fails - 1 > 4 ? 4 : fails - 1)));
            break;
        }
    }
    if (ok > 0) {
        fails = 0;
    }
    c->urbsReal = c->numUrbs - c->parkedCount;
    return ok;
}

/* 0.3.59：取流线程必须比 UI/GL 更早拿到 CPU。环一空掉的就是帧头，
   所以这里尝试把自身 nice 提到 -16；app 无权限时静默失败，只记日志。 */
static void boost_reap_thread(void) {
    pid_t tid = (pid_t) syscall(SYS_gettid);
    errno = 0;
    int rc = setpriority(PRIO_PROCESS, (id_t) tid, -16);
    if (rc == 0) {
        LOGI("reap thread priority=-16 ok tid=%d", (int) tid);
    } else {
        LOGI("reap thread priority boost failed errno=%d tid=%d", errno, (int) tid);
    }
}

static void *uvc_thread(void *arg) {
    uvc_t *c = (uvc_t *) arg;
    boost_reap_thread();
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
                        /* 0.3.63：丢包会让帧内字节出现空洞、行偏移，标记当前帧损坏，
                           拼帧层据此丢弃残帧而不是补绿条上屏 */
                        c->frameBad = 1;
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
                        /* 0.3.58：错误包实际丢失长度未知，不再按 maxPacket 盲目补零；
                           交给 FID/EOF 与 2/3 残帧策略重新对齐，避免补多后冲乱帧尾。 */
                        continue;
                    }
                    int actual = (int) u->iso_frame_desc[i].actual_length;
                    if (actual <= 0) {
                        c->isoZero++;
                        continue;
                    }
                    c->isoPkts++;
                    c->dataBytes += (unsigned long long) actual;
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

    /* 0.3.60：真机对照结论（同一台手机、同一根线）：
       URB 池 32 只时，环转完约 7 圈（0.2s）后再没有任何 URB 完成回调，帧数恒为 0
       —— 0.3.56 与 0.3.59 都是这个形态；URB 池 16 只则能稳定出流（0.3.57/0.3.58）。
       所以 URB 数固定 16 只，靠加大每只 URB 的包数来加深环覆盖：
       首档 16 包/只 = 2ms/只 → 32ms 覆盖；不满 3/4 视为没投够，退到 8 包/只（16ms）。 */
    int attempts = 0;
    int submitted = 0;
    int packetsTry[5];
    int urbsTry[5];
    if (c->bulk) {
        /* 采集卡 bulk 线路保持 0.3.49 原档位，不随等时调优改动 */
        int bp[5] = {packets * 2, packets, packets, packets / 2, 2};
        int bn[5] = {16, numUrbs, numUrbs / 2, numUrbs / 2, 4};
        memcpy(packetsTry, bp, sizeof(bp));
        memcpy(urbsTry, bn, sizeof(bn));
    } else {
        /* 0.3.62：不再按顺序试档。真机数据表明「内核这条端点最多能挂多少包」是浮动的
           （同一份代码 0.3.60 时 16×32p 全进，0.3.61 时只进 2 只），所以开流前
           直接把 8/16/32 包各实测一遍，按实际拿到的环深（已投 URB × 每只包数）取最大。
           环深按「微帧数」算：每 1 包 = 125us，640x480 一帧 614400 字节 ≈ 200 微帧 = 25ms，
           环深不够就是一帧永远拼不完整 —— 不是带宽问题，是覆盖时长问题。 */
        int candP[3] = {8, 16, 32};
        int bestP = 8;
        int bestCov = -1;
        for (int k = 0; k < 3; k++) {
            int s = alloc_and_submit(c, candP[k], 16);
            int cov = (s > 0 ? s : 0) * candP[k];
            LOGI("probe %dx%dp submitted=%d coverage=%duf", 16, candP[k], s, cov);
            if (cov > bestCov) {
                bestCov = cov;
                bestP = candP[k];
            }
            free_urbs(c);
            free(c->urbs);
            free(c->buffers);
            free(c->parked);
            c->parked = NULL;
            c->urbs = NULL;
            c->buffers = NULL;
        }
        LOGI("ring chosen 16x%dp coverage=%duf", bestP, bestCov);
        attempts = 3;
        submitted = alloc_and_submit(c, bestP, 16);
    }
    if (c->bulk) {
        for (int i = 0; i < 5; i++) {
            if (packetsTry[i] <= 0 || urbsTry[i] <= 0) {
                break;
            }
            attempts++;
            submitted = alloc_and_submit(c, packetsTry[i], urbsTry[i]);
            if (submitted > 0) {
                break;
            }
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
    jint values[50] = {0};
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
        /* 0.3.58：累计接收 KiB（32 位也可连续计数很久）、UVC 头错误位/可疑头 */
        values[44] = (jint) (g_ctx->dataBytes / 1024ULL);
        values[45] = g_ctx->hdrErr;
        values[46] = g_ctx->hdrBad;
        /* 0.3.59：已出帧平均填充率（%），配合 dataKB 判断丢的是设备数据还是本地漏采 */
        values[47] = g_ctx->fillCnt > 0 && g_ctx->frameCap > 0
                     ? (jint) ((g_ctx->fillSum / (unsigned long long) g_ctx->fillCnt) * 100ULL
                               / (unsigned long long) g_ctx->frameCap)
                     : 0;
        /* 0.3.62：环深（微帧数）。每 1 包 = 125us，640x480 一帧 614400 字节 ≈ 200 微帧；
           环深不够 200 就意味着这一帧永远拼不完整，报告里一眼能看出来 */
        values[48] = g_ctx->numUrbs * g_ctx->packets;
        values[49] = g_ctx->corruptDrop;
    }
    jintArray arr = (*env)->NewIntArray(env, 50);
    (*env)->SetIntArrayRegion(env, arr, 0, 50, values);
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

/* 0.3.57：手动重连前的设备级 USB 复位。必须在 URB 全部回收、接口释放后、close 前调用；
   返回 ioctl 结果（0 成功，-1 失败且 errno 保留）。 */
JNIEXPORT jint JNICALL
Java_com_thinker91130_camport_UvcIsoc_resetFd(JNIEnv *env, jclass clz, jint fd) {
    (void) env;
    (void) clz;
    if (fd < 0) {
        return -1;
    }
    int rc = ioctl(fd, USBDEVFS_RESET, 0);
    int savedErrno = errno;
    LOGI("USBDEVFS_RESET fd=%d rc=%d errno=%d", fd, rc, savedErrno);
    if (rc < 0) {
        errno = savedErrno;
    }
    return rc == 0 ? 0 : -savedErrno;
}
