/*
 * celld.c —— 5G 邻区守护进程
 *
 * 职责：以 DCI 客户端身份从基带取 0xB97F（NR 测量数据库），解出邻区
 *       （NR-ARFCN / PCI / SSB / RSRP / RSRQ），通过抽象 socket 供上层读取。
 *
 * 设计要点：
 *   - 邻区表动态容量（默认 256），不沿用参考实现的 48 硬上限
 *   - 0xB97F 的位域偏移取自 qcom-band-menu（GPLv3）的实测布局表，
 *     本文件为独立实现，整体按 GPLv3 发布
 *   - 只读：仅订阅日志，不改掩码、不切模式、不碰射频
 *
 * 编译：见 build-celld.sh
 * 运行：需 root（能 dlopen /vendor/lib64/libdiag.so）
 */

#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <errno.h>
#include <unistd.h>
#include <signal.h>
#include <pthread.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>
#include <time.h>

/* ───────────────────────────── 配置 ───────────────────────────── */

#define SOCK_NAME   "qnrnb"          /* 抽象 socket 名 */
#define NB_CAP      256              /* 邻区表容量（协议上限 255/层） */
#define MAX_LAYERS  8
#define DCI_OK      1001             /* DIAG_DCI_NO_ERROR */

/* 主通道是抽象 socket（@qnrnb），模块直接连，零磁盘 I/O。
 * 快照文件仅作调试兜底：只有启动时显式传了路径才会写。 */
#define OUT_PATH_DEFAULT ""          /* 空 = 不写文件 */
#define OUT_UID      3452            /* com.android.phone */
#define OUT_GID      3452

#define DIAG_PROC_MSM 0
#define DIAG_CON_MPSS (1 << 1)

static const unsigned short SUB_CODES[] = {
    0xB97F,  /* NR 测量数据库 —— 邻区来源 */
    0xB96A,  /* NR ML1 波束测量 —— 邻区 SS-SINR 的唯一来源 */
    0xB8DD,  /* NR 服务小区 SNR（X65 起替代 B8D8） */
    0xB8D8,  /* NR 服务小区 SNR（老版本） */
    0xB8A7,  /* NR MAC CSF 报告 —— RI/CQI */
    0xB883,  /* NR RRC */
    0xB887,  /* NR 状态 */
    0xB821,  /* NR RRC OTA —— 服务小区 PCI/ARFCN、SIB1 带宽 */
    0xB823,  /* NR 服务小区 */
};
#define NCODES ((int)(sizeof(SUB_CODES) / sizeof(SUB_CODES[0])))

/* 摸底用的候选码（QNR_SCAN=1 才订阅）：
 *   0xB88A —— NR RACH 尝试，带 timing advance（服务小区的 TA 来源）
 *   0xB96B..0xB970 —— B96A 的邻居，X75 上若换码可能落在这一带 */
static const unsigned short SCAN_CODES[] = {
    0xB88A, 0xB96B, 0xB96C, 0xB96D, 0xB96E, 0xB96F, 0xB970, 0xB8DD,
};

/* ───────────────────────────── 位读取 ───────────────────────────── */

struct pos { int off, bits; };

/* LSB-first 位域读取（Qualcomm ICD 约定） */
static uint32_t getbits(const uint8_t *p, int n, struct pos f)
{
    if (f.bits <= 0) return 0;
    if ((f.off + f.bits + 7) / 8 > n) return 0;
    uint32_t v = 0;
    for (int i = 0; i < f.bits; i++) {
        int b = f.off + i;
        v |= (uint32_t)((p[b >> 3] >> (b & 7)) & 1) << i;
    }
    return v;
}

static double q7(int32_t v) { return v / 128.0; }

/* ─────────────────────── 0xB97F 布局表 ─────────────────────── */

/* 一个载波层里：arfcn / cc / ncell / spci
 * 一个小区里：pci / nbeam / rsrp / rsrq
 * 层记录固定长度 cells_at/8，小区记录 beams_at/8，波束记录 beam_bits/8 */
struct b97f_layout {
    uint32_t ver;
    struct pos layer_count;
    int layers_at;                        /* bit */
    int cells_at, beams_at, beam_bits;    /* bit */
    struct pos arfcn, cc, ncell, spci;
    struct pos pci, nbeam, rsrp, rsrq;
    struct pos nb_sci, nb_sssb, nb_ssb, nb_rsrp, nb_rsrq;   /* 邻区波束字段 */
};

/* 目前只收录实测确认的 0x2000a（X75 / 本机）。
 * 新机型若版本不同，在这里加一行即可，字段偏移需用真实包比对。 */
static const struct b97f_layout LAYOUTS[] = {
    { 0x2000a, { 64, 8 }, 160, 256, 128, 672,
      { 0, 32 }, { 32, 8 }, { 40, 8 }, { 48, 16 },
      { 0, 16 }, { 32, 8 }, { 64, 32 }, { 96, 32 },
      { 64, 8 }, { 72, 8 }, { 0, 16 }, { 544, 32 }, { 576, 32 } },
};

static const struct b97f_layout *find_layout(uint32_t ver)
{
    for (size_t i = 0; i < sizeof LAYOUTS / sizeof LAYOUTS[0]; i++)
        if (LAYOUTS[i].ver == ver) return &LAYOUTS[i];
    return NULL;
}

/* NR 日志版本：minor(16) | major(16)<<16 */
static uint32_t nr_ver(const uint8_t *p)
{
    return (uint32_t)p[0] | (uint32_t)p[1] << 8 |
           ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

/* ───────────────────────────── 邻区表 ───────────────────────────── */

struct nb_entry {
    uint32_t arfcn;
    int pci, ssb, serving, sub;
    double rsrp, rsrq;
};

/* 双卡：DCI 扩展头里的订阅号（本机是 0/1），最多按 4 个算 */
#define SUB_MAX 4

/* DCI 订阅状态。设置界面关掉"celld 数据通道"时，模块会发 'p' 让我们退订，
 * 这样不注入的时候基带侧也不再往上传日志，省电。'r' 恢复。 */
typedef int (*fn_cfg_g)(int, int, unsigned short *, int);
static fn_cfg_g g_cfg;
static int g_client = 0;
static unsigned short *g_codes;
static int g_ncodes;
static volatile int g_dci_on = 1;

/* 每个小区最近一次的 SS-SINR（来自 0xB96A）。
 * 邻区不一定总在测 SINR，超时没刷新就当"没有"，上层留空。 */
#define SNR_CAP     128
#define SNR_TTL_MS  10000

struct snr_entry {
    uint32_t arfcn;
    int pci;
    double snr;
    long long at_ms;
};

static struct {
    pthread_mutex_t lock;
    struct nb_entry e[NB_CAP];
    int n;
    int layers;
    long long updated_ms;
    unsigned long packets;
    uint32_t last_ver;
    /* 服务小区：按订阅号分开记，双 5G 时各卡各的 */
    struct { uint32_t arfcn; int pci, valid; } srv[SUB_MAX];
    /* 每个订阅号收到多少包，用来确认双卡日志是否真的分开发上来 */
    unsigned long sub_packets[SUB_MAX];
    /* 最近若干包的 (日志码, 扩展头里的原始订阅字段)，摸清这个字段到底是什么 */
    struct { unsigned short code; uint32_t raw; } tail[12];
    int ntail;
    /* 邻区 SINR */
    struct snr_entry snr[SNR_CAP];
    int nsnr;
    unsigned long b96a_packets;
    uint32_t b96a_ver;
    /* 每个订阅日志码的收包统计，用来判断某个码到底有没有上来 */
    struct { unsigned short code; unsigned long n; uint32_t ver; } cs[24];
    int ncs;
} g = { .lock = PTHREAD_MUTEX_INITIALIZER };

/** 记一笔某个日志码的收包（调用方持锁） */
static void note_code(unsigned short code, const uint8_t *pl, int pn)
{
    int i;
    for (i = 0; i < g.ncs; i++)
        if (g.cs[i].code == code) break;
    if (i == g.ncs) {
        if (g.ncs >= (int)(sizeof g.cs / sizeof g.cs[0])) return;
        g.cs[i].code = code;
        g.cs[i].n = 0;
        g.ncs++;
    }
    g.cs[i].n++;
    if (pn >= 4) g.cs[i].ver = nr_ver(pl);
}

static long long now_ms(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (long long)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void nb_put(struct nb_entry *dst, int *cnt, int sub, uint32_t arfcn, int pci,
                   int ssb, double rsrp, double rsrq, int serving)
{
    if (*cnt >= NB_CAP) return;
    /* 同 (订阅, arfcn, pci, ssb) 覆盖，避免重复 */
    for (int i = 0; i < *cnt; i++) {
        if (dst[i].sub == sub && dst[i].arfcn == arfcn &&
            dst[i].pci == pci && dst[i].ssb == ssb) {
            dst[i].rsrp = rsrp;
            dst[i].rsrq = rsrq;
            dst[i].serving = serving;
            return;
        }
    }
    dst[*cnt].sub = sub;
    dst[*cnt].arfcn = arfcn;
    dst[*cnt].pci = pci;
    dst[*cnt].ssb = ssb;
    dst[*cnt].rsrp = rsrp;
    dst[*cnt].rsrq = rsrq;
    dst[*cnt].serving = serving;
    (*cnt)++;
}

/* ─────────────────────── 0xB97F 解码 ─────────────────────── */

static void decode_b97f(const uint8_t *p, int n, int sub)
{
    if (n < 8) return;
    uint32_t ver = nr_ver(p);
    const struct b97f_layout *L = find_layout(ver);
    if (!L) {
        pthread_mutex_lock(&g.lock);
        g.last_ver = ver;
        pthread_mutex_unlock(&g.lock);
        return;
    }

    int layers = (int)getbits(p, n, L->layer_count);
    if (layers < 0 || layers > MAX_LAYERS) layers = MAX_LAYERS;

    int layer_bytes = L->cells_at / 8;
    int cell_bytes  = L->beams_at / 8;
    int beam_bytes  = L->beam_bits / 8;
    int pos = L->layers_at / 8;

    struct nb_entry tmp[NB_CAP];
    int cnt = 0;
    uint32_t srv_arfcn = 0;
    int srv_pci = -1, srv_found = 0;

    for (int l = 0; l < layers; l++) {
        if (pos + layer_bytes > n) break;
        const uint8_t *Ly = p + pos;
        uint32_t arfcn = getbits(Ly, layer_bytes, L->arfcn);
        int ncell = (int)getbits(Ly, layer_bytes, L->ncell);
        int spci  = (int)getbits(Ly, layer_bytes, L->spci);
        int sci   = (int)getbits(Ly, layer_bytes, L->nb_sci);
        int sssb  = (int)getbits(Ly, layer_bytes, L->nb_sssb);
        pos += layer_bytes;

        for (int c = 0; c < ncell; c++) {
            if (pos + cell_bytes > n) break;
            const uint8_t *C = p + pos;
            int pci   = (int)getbits(C, cell_bytes, L->pci);
            int nbeam = (int)getbits(C, cell_bytes, L->nbeam);
            int32_t cr = (int32_t)getbits(C, cell_bytes, L->rsrp);
            int32_t cq = (int32_t)getbits(C, cell_bytes, L->rsrq);
            double cell_rsrp = q7(cr), cell_rsrq = q7(cq);

            /* 小区级有效性过滤：与参考实现一致，排除全零占位记录 */
            int valid = (cell_rsrp > -150 && cell_rsrp < -1 && cell_rsrq > -40 && cell_rsrq < 20);

            if (valid) {
                for (int b = 0; b < nbeam; b++) {
                    int boff = pos + cell_bytes + b * beam_bytes;
                    if (boff + beam_bytes > n) break;
                    const uint8_t *B = p + boff;
                    int ssb = (int)getbits(B, beam_bytes, L->nb_ssb);
                    int32_t br = (int32_t)getbits(B, beam_bytes, L->nb_rsrp);
                    int32_t bq = (int32_t)getbits(B, beam_bytes, L->nb_rsrq);
                    double rsrp = q7(br), rsrq = q7(bq);
                    if (!(rsrp > -150 && rsrp < -20)) continue;
                    if (!(rsrq > -40 && rsrq < 20)) continue;

                    int is_srv = (sci != 255 && pci == spci &&
                                  (sssb > 254 || sssb == ssb));
                    if (is_srv) {
                        srv_arfcn = arfcn;
                        srv_pci = pci;
                        srv_found = 1;
                    }
                    nb_put(tmp, &cnt, sub, arfcn, pci, ssb, rsrp, rsrq, is_srv);
                }
            }
            pos += cell_bytes + nbeam * beam_bytes;
        }
    }

    pthread_mutex_lock(&g.lock);
    memcpy(g.e, tmp, sizeof(struct nb_entry) * (size_t)cnt);
    g.n = cnt;
    g.layers = layers;
    g.packets++;
    g.last_ver = ver;
    g.updated_ms = now_ms();
    if (srv_found && sub >= 0 && sub < SUB_MAX) {
        g.srv[sub].arfcn = srv_arfcn;
        g.srv[sub].pci = srv_pci;
        g.srv[sub].valid = 1;
    }
    pthread_mutex_unlock(&g.lock);
}

/* ─────────────────────── 0xB96A 波束测量（邻区 SINR） ───────────────────────
 *
 * 为什么不用 0xB8D8：那是"服务小区"的 SNR，每条载波 4 条 RX 链，
 * 里面没有邻区。0xB97F 又只有 RSRP/RSRQ，压根没有 SINR 字段。
 * 真正带邻区 SINR 的是 0xB96A（ML1 波束测量）：
 *
 *   payload
 *     [parent_count 个 parent]，每个 parent 里 group_count 个 group
 *     每个 group 头：ssb_arfcn(32) + beam_count(6)
 *     每个 beam：pci(10) + 2 条链的 RSRP(Q7 dB) + 2 条链的 SNR(Q7 dB)
 *
 * 取每个 (arfcn,pci) 里 RSRP 最强那条波束的 SNR —— 和 3GPP 定义一致：
 * 小区级 SS-SINR 就是各波束里最好的那个。
 */

struct b96a_layout {
    uint32_t ver;
    struct pos pci;                              /* 整包 PCI；有的版本没有，PCI 在 beam 里 */
    int groups_at, group_bits, beam_bits;        /* bit */
    struct pos g_arfcn, g_count;                 /* group 头 */
    struct pos rsrp[2], snr[2];                  /* beam 里，每条 RX 链一份 Q7 dB */
    struct pos parent_count;                     /* 位宽 0 = 没有 parent 层，group 铺到载荷末尾 */
    int parents_at, parent_bits;
    struct pos group_count, beam_pci;
};

static const struct b96a_layout B96A_LAYOUTS[] = {
    { 0x20006, { 0, 0 }, 384, 64, 256, { 0, 32 }, { 36, 6 },
      { { 64, 16 }, { 80, 16 } }, { { 96, 16 }, { 112, 16 } },
      { 128, 3 }, 192, 192, { 182, 3 }, { 16, 10 } },
    { 0x20008, { 0, 0 }, 384, 64, 256, { 0, 32 }, { 36, 6 },
      { { 64, 16 }, { 80, 16 } }, { { 96, 16 }, { 112, 16 } },
      { 128, 3 }, 192, 192, { 182, 3 }, { 16, 10 } },
    { 0x2000a, { 0, 0 }, 384, 64, 256, { 0, 32 }, { 36, 6 },
      { { 64, 16 }, { 80, 16 } }, { { 96, 16 }, { 112, 16 } },
      { 128, 3 }, 192, 192, { 182, 3 }, { 16, 10 } },
    { 0x2000d, { 0, 0 }, 384, 64, 256, { 0, 32 }, { 36, 6 },
      { { 64, 16 }, { 80, 16 } }, { { 96, 16 }, { 112, 16 } },
      { 128, 3 }, 192, 192, { 182, 3 }, { 16, 10 } },
    { 0x2000e, { 141, 10 }, 384, 64, 288, { 0, 32 }, { 36, 4 },
      { { 64, 16 }, { 80, 16 } }, { { 96, 16 }, { 112, 16 } },
      { 0, 0 }, 0, 0, { 0, 0 }, { 0, 0 } },
    { 0x2000f, { 141, 10 }, 384, 64, 288, { 0, 32 }, { 36, 4 },
      { { 64, 16 }, { 80, 16 } }, { { 96, 16 }, { 112, 16 } },
      { 0, 0 }, 0, 0, { 0, 0 }, { 0, 0 } },
};

/* 下面两个都要求调用方已持 g.lock */
static void snr_put(uint32_t arfcn, int pci, double snr, long long now)
{
    int w = 0;
    for (int i = 0; i < g.nsnr; i++)
        if (now - g.snr[i].at_ms <= SNR_TTL_MS) g.snr[w++] = g.snr[i];
    g.nsnr = w;

    for (int i = 0; i < g.nsnr; i++) {
        if (g.snr[i].arfcn == arfcn && g.snr[i].pci == pci) {
            g.snr[i].snr = snr;
            g.snr[i].at_ms = now;
            return;
        }
    }
    if (g.nsnr < SNR_CAP) {
        g.snr[g.nsnr].arfcn = arfcn;
        g.snr[g.nsnr].pci = pci;
        g.snr[g.nsnr].snr = snr;
        g.snr[g.nsnr].at_ms = now;
        g.nsnr++;
    }
}

static int snr_get(uint32_t arfcn, int pci, double *out, long long now)
{
    for (int i = 0; i < g.nsnr; i++) {
        if (g.snr[i].arfcn == arfcn && g.snr[i].pci == pci) {
            if (now - g.snr[i].at_ms > SNR_TTL_MS) return 0;
            *out = g.snr[i].snr;
            return 1;
        }
    }
    return 0;
}

static void decode_b96a(const uint8_t *p, int n)
{
    if (n < 8) return;
    uint32_t ver = nr_ver(p);
    const struct b96a_layout *L = NULL;
    for (size_t i = 0; i < sizeof B96A_LAYOUTS / sizeof B96A_LAYOUTS[0]; i++)
        if (B96A_LAYOUTS[i].ver == ver) { L = &B96A_LAYOUTS[i]; break; }

    if (!L) {
        pthread_mutex_lock(&g.lock);
        g.b96a_ver = ver;
        pthread_mutex_unlock(&g.lock);
        return;
    }

    int legacy = L->parent_count.bits != 0;
    int group_bytes = L->group_bits / 8;
    int beam_bytes = L->beam_bits / 8;
    int pos = (legacy ? L->parents_at : L->groups_at) / 8;
    int parents = legacy ? (int)getbits(p, n, L->parent_count) : 1;
    int pkt_pci = L->pci.bits ? (int)getbits(p, n, L->pci) : 0;
    if (parents < 0 || parents > 8) return;

    /* 局部聚合：每个 (arfcn,pci) 只留 RSRP 最强的那条波束 */
    struct { uint32_t arfcn; int pci; double rsrp, snr; } best[NB_CAP];
    int nb = 0;

    for (int pa = 0; pa < parents; pa++) {
        int groups = -1;
        if (legacy) {
            int pb = L->parent_bits / 8;
            if (pos + pb > n) return;
            groups = (int)getbits(p + pos, n - pos, L->group_count);
            pos += pb;
            if (groups < 0 || groups > 32) return;
        }
        for (int gi = 0; legacy ? gi < groups : pos < n; gi++) {
            if (pos + group_bytes > n) break;
            const uint8_t *h = p + pos;
            int beams = (int)getbits(h, group_bytes, L->g_count);
            uint32_t arfcn = getbits(h, group_bytes, L->g_arfcn);
            pos += group_bytes;
            if (beams <= 0 || beams > 128 || pos + beams * beam_bytes > n) break;

            for (int b = 0; b < beams; b++) {
                const uint8_t *bm = p + pos + b * beam_bytes;
                int bpci = L->beam_pci.bits
                           ? (int)getbits(bm, beam_bytes, L->beam_pci) : pkt_pci;
                if (bpci < 0 || bpci > 1007) continue;

                double rsrp = -1e9, snr = -1e9;
                for (int c = 0; c < 2; c++) {
                    double pw = (int16_t)getbits(bm, beam_bytes, L->rsrp[c]) / 128.0;
                    double sn = (int16_t)getbits(bm, beam_bytes, L->snr[c]) / 128.0;
                    if (pw > rsrp) rsrp = pw;
                    if (sn > snr) snr = sn;
                }
                if (!(rsrp > -160 && rsrp < -20)) continue;
                if (!(snr > -30 && snr < 60)) continue;

                int j;
                for (j = 0; j < nb; j++)
                    if (best[j].arfcn == arfcn && best[j].pci == bpci) break;
                if (j == nb) {
                    if (nb >= NB_CAP) continue;
                    best[nb].arfcn = arfcn;
                    best[nb].pci = bpci;
                    best[nb].rsrp = rsrp;
                    best[nb].snr = snr;
                    nb++;
                } else if (rsrp > best[j].rsrp) {
                    best[j].rsrp = rsrp;
                    best[j].snr = snr;
                }
            }
            pos += beams * beam_bytes;
        }
    }

    long long now = now_ms();
    pthread_mutex_lock(&g.lock);
    for (int i = 0; i < nb; i++) snr_put(best[i].arfcn, best[i].pci, best[i].snr, now);
    g.b96a_packets++;
    pthread_mutex_unlock(&g.lock);
}

/* ─────────────────────── 0xB821 头部 ─────────────────────── */

/* 只取服务小区的 PCI/ARFCN 作为兜底；RRC 载荷留给后续 ASN.1 解码 */
static void decode_b821_head(const uint8_t *p, int n, int sub)
{
    if (n < 24) return;
    uint32_t ver = nr_ver(p);
    const uint8_t *h = p + 4;
    int pci;
    uint32_t arfcn;
    if (ver == 9) {
        pci = h[3] | h[4] << 8;
        arfcn = (uint32_t)(h[5] | h[6] << 8) | ((uint32_t)(h[7] | h[8] << 8) << 16);
    } else if (ver >= 16) {
        pci = h[3] | h[4] << 8;
        arfcn = (uint32_t)(h[13] | h[14] << 8) | ((uint32_t)(h[15] | h[16] << 8) << 16);
    } else {
        pci = h[3] | h[4] << 8;
        arfcn = (uint32_t)(h[5] | h[6] << 8) | ((uint32_t)(h[7] | h[8] << 8) << 16);
    }
    if (pci > 1007 || arfcn == 0) return;
    if (sub < 0 || sub >= SUB_MAX) return;
    pthread_mutex_lock(&g.lock);
    if (!g.srv[sub].valid) {
        g.srv[sub].arfcn = arfcn;
        g.srv[sub].pci = pci;
        g.srv[sub].valid = 1;
    }
    pthread_mutex_unlock(&g.lock);
}

/* ─────────────────────── DCI 回调 ─────────────────────── */

static void on_log(unsigned char *ptr, int len)
{
    if (len < 24) return;

    /* DCI 扩展头（diag_dci_set_version(client,1) 才有）：
     *   [4..7]=订阅号  [8..11]=0xFFFFFFFF  [12..13]=长度
     * 双卡时靠它区分这条日志是哪张卡上来的。没有扩展头就当订阅 0。 */
    int sub = 0;
    uint32_t sub_raw = 0xFFFFFFFF;
    if ((int32_t)((uint32_t)ptr[8] | (uint32_t)ptr[9] << 8 |
                  (uint32_t)ptr[10] << 16 | (uint32_t)ptr[11] << 24) == -1) {
        int reclen = ptr[12] | ptr[13] << 8;
        if (reclen + 12 != len) return;
        sub_raw = (uint32_t)ptr[4] | (uint32_t)ptr[5] << 8 |
                  (uint32_t)ptr[6] << 16 | (uint32_t)ptr[7] << 24;
        sub = (int)sub_raw;
        ptr += 12;
        len -= 12;
    }
    if (sub < 0 || sub >= SUB_MAX) sub = 0;

    if (len < 14) return;
    unsigned short code = (unsigned short)(ptr[2] | ptr[3] << 8);
    const uint8_t *pl = ptr + 12;
    int pn = len - 12;
    if (pn <= 0) return;

    if (code == 0xB97F) decode_b97f(pl, pn, sub);
    else if (code == 0xB96A) decode_b96a(pl, pn);
    else if (code == 0xB821) decode_b821_head(pl, pn, sub);

    pthread_mutex_lock(&g.lock);
    note_code(code, pl, pn);
    if (code == 0xB97F) g.sub_packets[sub]++;
    g.tail[g.ntail] .code = code;
    g.tail[g.ntail].raw = sub_raw;
    if (g.ntail < 11) g.ntail++;
    pthread_mutex_unlock(&g.lock);
}

static void on_event(unsigned char *p, int len) { (void)p; (void)len; }

/* ─────────────────────── 快照文件 ─────────────────────── */

static const char *g_out_path = OUT_PATH_DEFAULT;

static int g_test_nb;   /* 环境变量 QNR_TEST_NB=1 时追加一条异频假邻区 */

/**
 * 由 NR-ARFCN 猜频段。只用于展示，猜不准就返回 0（未知）。
 * 频段范围有重叠（n38/n41、n7/n41、n77/n78），落在重叠区就判为未知，
 * 宁可空着也不给错值。
 */
static int band_of(uint32_t arfcn)
{
    static const struct { uint32_t lo, hi; int band; } T[] = {
        {151600, 160600, 28}, {158200, 164200, 20}, {173800, 178800, 5},
        {185000, 192000, 8},  {361000, 376000, 3},  {386000, 398000, 2},
        {422000, 434000, 1},  {460000, 480000, 40}, {499200, 537999, 41},
        {514000, 524000, 38}, {524000, 538000, 7},  {620000, 653333, 78},
        {653334, 680000, 77}, {693334, 733333, 79},
    };
    int hit = 0, hits = 0;
    for (size_t i = 0; i < sizeof T / sizeof T[0]; i++) {
        if (arfcn >= T[i].lo && arfcn <= T[i].hi) { hit = T[i].band; hits++; }
    }
    return hits == 1 ? hit : 0;
}

/**
 * 文本快照格式（模块直接按空白切分即可，不需要 JSON 库）：
 *   #srv <sub> <arfcn> <pci> <valid>        —— 每个有服务的订阅一行
 *   #dbg ...  #codes ...  #subs ...
 *   <arfcn> <pci> <ssb> <rsrp> <rsrq> <serving> <band> <sub> [sinr]
 *
 * sub 是 DCI 扩展头里的订阅号，模块据此只把邻区给对应的那张卡。
 * 第 9 个字段 sinr 只在 0xB96A 里确实测到该小区时才出现，
 * 没有就整段省略，上层据此留空而不是填 0。
 */
static int build_text(char *out, size_t cap)
{
    int k = 0;
    long long now = now_ms();

    /* 同一个小区会以多个 SSB 波束出现（PCI 相同、ssb 不同）。
     * 上层 App 是按"小区"显示的，所以先按 (订阅, arfcn, pci) 聚合：
     * RSRP/RSRQ 取最强波束，serving 取"任一波束是服务波束"。
     * 聚合键带上订阅号 —— 两张卡测到同一个小区时要各算各的。 */
    struct nb_entry agg[NB_CAP];
    int an = 0;

    pthread_mutex_lock(&g.lock);
    for (int i = 0; i < g.n; i++) {
        struct nb_entry *s = &g.e[i];
        int j;
        for (j = 0; j < an; j++)
            if (agg[j].sub == s->sub && agg[j].arfcn == s->arfcn &&
                agg[j].pci == s->pci) break;
        if (j == an) {
            agg[an++] = *s;
        } else {
            if (s->rsrp > agg[j].rsrp) {
                agg[j].rsrp = s->rsrp;
                agg[j].rsrq = s->rsrq;
                agg[j].ssb = s->ssb;
            }
            if (s->serving) agg[j].serving = 1;
        }
    }

    /* 只报"确实在跑 NR"的订阅：判据是该订阅有 0xB97F 测量包上来。
     * 0xB821（RRC OTA）偶尔会带一个不正确的订阅字段，光凭它会把
     * 纯 LTE 的卡也标上一个服务小区，上层就没法按订阅分配邻区了。 */
    for (int i = 0; i < SUB_MAX && (size_t)k + 40 < cap; i++) {
        if (!g.sub_packets[i]) continue;
        k += snprintf(out + k, cap - (size_t)k, "#srv %d %u %d %d\n",
                      i, g.srv[i].arfcn, g.srv[i].pci, g.srv[i].valid ? 1 : 0);
    }
    /* 调试行：各日志码的收包数与版本，用来判断某个码到底有没有上来。
     * 以 '#' 开头，旧解析器会直接忽略。 */
    k += snprintf(out + k, cap - (size_t)k,
                  "#dbg b97f=%lu/%x b96a=%lu/%x snr=%d dci=%d\n",
                  g.packets, g.last_ver, g.b96a_packets, g.b96a_ver, g.nsnr, g_dci_on);
    k += snprintf(out + k, cap - (size_t)k, "#subs");
    for (int i = 0; i < SUB_MAX && (size_t)k + 24 < cap; i++)
        k += snprintf(out + k, cap - (size_t)k, " %d=%lu", i, g.sub_packets[i]);
    k += snprintf(out + k, cap - (size_t)k, "\n#tail");
    for (int i = 0; i < g.ntail && (size_t)k + 24 < cap; i++)
        k += snprintf(out + k, cap - (size_t)k, " %x:%x",
                      g.tail[i].code, g.tail[i].raw);
    k += snprintf(out + k, cap - (size_t)k, "\n#codes");
    for (int i = 0; i < g.ncs && (size_t)k + 32 < cap; i++)
        k += snprintf(out + k, cap - (size_t)k, " %x=%lu/%x",
                      g.cs[i].code, g.cs[i].n, g.cs[i].ver);
    k += snprintf(out + k, cap - (size_t)k, "\n");

    for (int i = 0; i < an && (size_t)k + 96 < cap; i++) {
        int sb = agg[i].sub;
        /* 服务小区不往上报：框架自己会给，重复注入反而会把它顶掉。
         * 两个判据都用上 —— 0xB97F 里的 serving 标记，以及 0xB821 给该订阅的 srv。 */
        if (agg[i].serving) continue;
        if (sb >= 0 && sb < SUB_MAX && g.sub_packets[sb] && g.srv[sb].valid &&
            agg[i].arfcn == g.srv[sb].arfcn && agg[i].pci == g.srv[sb].pci) continue;

        double sv;
        if (snr_get(agg[i].arfcn, agg[i].pci, &sv, now))
            k += snprintf(out + k, cap - (size_t)k,
                          "%u %d %d %.2f %.2f %d %d %d %.2f\n",
                          agg[i].arfcn, agg[i].pci, agg[i].ssb,
                          agg[i].rsrp, agg[i].rsrq, agg[i].serving,
                          band_of(agg[i].arfcn), sb, sv);
        else
            k += snprintf(out + k, cap - (size_t)k,
                          "%u %d %d %.2f %.2f %d %d %d\n",
                          agg[i].arfcn, agg[i].pci, agg[i].ssb,
                          agg[i].rsrp, agg[i].rsrq, agg[i].serving,
                          band_of(agg[i].arfcn), sb);
    }
    /* 调试用：QNR_TEST_NB=1 时额外塞一条异频假邻区（n41/504990/PCI 999），
     * 用来区分"App 按频率去重"还是"App 根本不显示邻区"。 */
    if (g_test_nb)
        k += snprintf(out + k, cap - (size_t)k,
                      "152650 999 3 -95.00 -12.00 0 28 1\n");
    pthread_mutex_unlock(&g.lock);
    return k;
}

static void *writer_thread(void *arg)
{
    (void)arg;
    static char buf[32 * 1024];
    static char last[32 * 1024];
    static int last_n = -1;
    char tmp[256];
    snprintf(tmp, sizeof tmp, "%s.tmp", g_out_path);

    for (;;) {
        int n = build_text(buf, sizeof buf);
        /* 只在内容变化时落盘：邻区集合通常几秒到几分钟才变一次，
         * 无脑每秒重写会白白产生大量元数据事务。 */
        if (n != last_n || memcmp(buf, last, (size_t)n) != 0) {
            int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
            if (fd >= 0) {
                ssize_t off = 0;
                while (off < n) {
                    ssize_t w = write(fd, buf + off, (size_t)(n - off));
                    if (w <= 0) break;
                    off += w;
                }
                close(fd);
                if (rename(tmp, g_out_path) == 0) {
                    chmod(g_out_path, 0644);
                    chown(g_out_path, OUT_UID, OUT_GID);
                }
            }
            memcpy(last, buf, (size_t)n);
            last_n = n;
        }
        sleep(1);
    }
    return NULL;
}

/* ─────────────────────── socket 服务 ─────────────────────── */

static void *server_thread(void *arg)
{
    (void)arg;
    int lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (lfd < 0) { perror("socket"); return NULL; }

    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    memcpy(a.sun_path + 1, SOCK_NAME, strlen(SOCK_NAME));
    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(SOCK_NAME));

    if (bind(lfd, (struct sockaddr *)&a, alen) < 0) { perror("bind"); close(lfd); return NULL; }
    if (listen(lfd, 4) < 0) { perror("listen"); close(lfd); return NULL; }
    fprintf(stderr, "celld: listening @%s\n", SOCK_NAME);

    static char out[64 * 1024];
    for (;;) {
        int cfd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) { if (errno == EINTR) continue; break; }
        /* 请求首字节是命令：
         *   'q'（或不认识）= 取快照
         *   'p' = 暂停：退订 DCI，基带不再上传日志
         *   'r' = 恢复：重新订阅 */
        char req[256];
        ssize_t r = read(cfd, req, sizeof req - 1);
        if (r > 0 && g_cfg) {
            if (req[0] == 'p' && g_dci_on) {
                g_cfg(g_client, 0, g_codes, g_ncodes);
                g_dci_on = 0;
                fprintf(stderr, "celld: 按请求暂停 DCI 订阅\n");
                const char *m = "paused\n";
                (void)!write(cfd, m, strlen(m));
                close(cfd);
                continue;
            }
            if (req[0] == 'r' && !g_dci_on) {
                g_cfg(g_client, 1, g_codes, g_ncodes);
                g_dci_on = 1;
                fprintf(stderr, "celld: 按请求恢复 DCI 订阅\n");
                const char *m = "running\n";
                (void)!write(cfd, m, strlen(m));
                close(cfd);
                continue;
            }
        }
        if (r > 0) {
            int n = build_text(out, sizeof out);
            ssize_t off = 0;
            while (off < n) {
                ssize_t w = write(cfd, out + off, (size_t)(n - off));
                if (w <= 0) break;
                off += w;
            }
        }
        close(cfd);
    }
    close(lfd);
    return NULL;
}

/* ─────────────────────── 主流程 ─────────────────────── */

typedef unsigned char boolean;
typedef boolean (*fn_init_t)(unsigned char *);
typedef int (*fn_reg_t)(int *, uint16_t *, int, void *);
typedef int (*fn_stream_t)(int, void (*)(unsigned char *, int), void (*)(unsigned char *, int));
typedef int (*fn_ver_t)(int, int);
typedef int (*fn_cfg_t)(int, int, unsigned short *, int);
typedef int (*fn_rel_t)(int *);

static volatile sig_atomic_t g_stop;


static void on_sig(int s) { (void)s; g_stop = 1; }

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);
    signal(SIGINT, on_sig);
    signal(SIGTERM, on_sig);
    signal(SIGPIPE, SIG_IGN);

    if (argc > 1 && argv[1][0]) g_out_path = argv[1];
    if (getenv("QNR_TEST_NB")) g_test_nb = 1;

    void *h = dlopen("/vendor/lib64/libdiag.so", RTLD_NOW);
    if (!h) { fprintf(stderr, "celld: dlopen libdiag: %s\n", dlerror()); return 1; }

    fn_init_t   init   = (fn_init_t)  dlsym(h, "Diag_LSM_Init");
    fn_reg_t    reg    = (fn_reg_t)   dlsym(h, "diag_register_dci_client");
    fn_stream_t stream = (fn_stream_t)dlsym(h, "diag_register_dci_stream_proc");
    fn_ver_t    ver    = (fn_ver_t)   dlsym(h, "diag_dci_set_version");
    fn_cfg_t    cfg    = (fn_cfg_t)   dlsym(h, "diag_log_stream_config");
    fn_rel_t    rel    = (fn_rel_t)   dlsym(h, "diag_release_dci_client");

    if (!init || !reg || !stream || !cfg) {
        fprintf(stderr, "celld: libdiag 缺少必要符号\n");
        return 1;
    }
    if (!init(NULL)) { fprintf(stderr, "celld: Diag_LSM_Init 失败\n"); return 1; }

    uint16_t periph = DIAG_CON_MPSS;
    int sig = SIGCONT, client = 0;
    int r = reg(&client, &periph, DIAG_PROC_MSM, &sig);
    if (r != DCI_OK) { fprintf(stderr, "celld: DCI 注册失败 rc=%d\n", r); return 1; }

    if (ver) ver(client, 1);                       /* 扩展头：区分双卡 */
    r = stream(client, on_log, on_event);
    if (r != DCI_OK) { fprintf(stderr, "celld: 回调注册失败 rc=%d\n", r); return 1; }

    /* QNR_SCAN=1 时额外订阅一批候选码，用快照里的 #codes 行看谁真的有包。
     * 只用于摸底新机型（比如 X75 上 0xB96A 没包，找它的替代码）。 */
    static unsigned short codes[64];
    int nc = 0;
    for (int i = 0; i < NCODES && nc < 64; i++) codes[nc++] = SUB_CODES[i];
    if (getenv("QNR_SCAN")) {
        for (size_t i = 0; i < sizeof SCAN_CODES / sizeof SCAN_CODES[0] && nc < 64; i++)
            codes[nc++] = SCAN_CODES[i];
    }

    g_cfg = cfg;
    g_client = client;
    g_codes = codes;
    g_ncodes = nc;

    r = cfg(client, 1, codes, nc);
    if (r != DCI_OK) { fprintf(stderr, "celld: 订阅失败 rc=%d\n", r); return 1; }

    fprintf(stderr, "celld: DCI 就绪，订阅 %d 个日志码\n", nc);

    pthread_t th, tw;
    pthread_create(&th, NULL, server_thread, NULL);
    if (g_out_path && g_out_path[0]) {
        pthread_create(&tw, NULL, writer_thread, NULL);
        fprintf(stderr, "celld: 快照写入 %s（仅内容变化时落盘）\n", g_out_path);
    }

    while (!g_stop) sleep(1);

    cfg(client, 0, codes, nc);   /* 退订 */
    if (rel) rel(&client);
    fprintf(stderr, "celld: 已退出\n");
    return 0;
}
