/*
 * diagprobe.c —— DCI 端到端验证：注册 + 回调 + 收包 + 转储
 *
 * 从 diag_dci_sample 反汇编还原的完整 API：
 *   diag_register_dci_client(int *handle, void *client_info,
 *                            int peripheral, void *params)   -> 1001 成功
 *   diag_register_dci_signal_data(handle, SIGRTMIN+15)       -> 1001
 *   diag_register_dci_stream_proc(handle, log_cb, event_cb)  -> 1001  ← 关键
 *   diag_get_dci_support_list_proc(peripheral, &u16mask)
 *   diag_dci_set_version(handle, 1)
 *   diag_log_stream_config(client_id, n, codes, mode)
 *
 * 0x3E9 (1001) = DIAG_DCI_NO_ERROR
 *
 * 编译: ./build.sh /d/soft/android-ndk-r27c
 * 运行: adb shell su -c '/data/local/tmp/diagprobe'
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <unistd.h>
#include <dlfcn.h>

#define DCI_OK 1001

/* 处理器与 peripheral 常量，取自 qcom-band-menu 的实测值 */
#define DIAG_PROC_MSM 0          /* SoC 内置基带 */
#define DIAG_PROC_MDM 1          /* 外挂基带（如 X55） */
#define DIAG_CON_MPSS (1 << 1)   /* = 2 */

static unsigned short codes[] = {
    0xB821,  /* NR RRC OTA —— 邻区在 SIB2/SIB4 与 MeasurementReport */
    0xB825,  /* NR RRC config —— 载波 / band / bandwidth / SCS */
    0xB97F,  /* NR 测量 —— SS-RSRP / SS-RSRQ */
    0xB8D8,  /* NR SNR —— SS-SINR */
    0xB823,  /* NR 服务小区 —— PCI / ARFCN / band */
    0xB193,  /* LTE 服务小区测量 —— 每载波 RSRP/RSRQ/SINR */
    0xB184,  /* LTE CA metrics —— PCell/SCell 的 PCI/band/bandwidth */
    0xB179,  /* LTE 同频测量 —— 未激活 SCell */
};
#define NCODES ((int)(sizeof(codes) / sizeof(codes[0])))

typedef unsigned char boolean;

typedef boolean (*fn_init_t)(unsigned char *);
typedef int (*fn_reg_t)(int *, void *, int, void *);
typedef int (*fn_sig_t)(int, int);
typedef int (*fn_stream_t)(int, void *, void *);
typedef int (*fn_sup_t)(int, void *);
typedef int (*fn_ver_t)(int, int);
typedef int (*fn_cfg_t)(unsigned char, int, unsigned short *, int);

static volatile int g_pkts;
static volatile int g_logs;
static volatile long g_bytes;
static unsigned char g_first[4][64];
static int g_first_len[4];
static FILE *g_raw;

static void dump(const char *tag, unsigned char *b, int n)
{
    printf("    %s len=%d :", tag, n);
    int i, lim = n < 24 ? n : 24;
    for (i = 0; i < lim; i++) printf(" %02X", b[i]);
    printf("\n");
}

static void keep(unsigned char *b, int n)
{
    /* 落盘格式：4 字节小端长度 + 原始包，便于离线切分 */
    if (g_raw && n > 0) {
        unsigned char hdr[4];
        hdr[0] = (unsigned char)(n & 0xFF);
        hdr[1] = (unsigned char)((n >> 8) & 0xFF);
        hdr[2] = (unsigned char)((n >> 16) & 0xFF);
        hdr[3] = (unsigned char)((n >> 24) & 0xFF);
        fwrite(hdr, 1, 4, g_raw);
        fwrite(b, 1, n, g_raw);
    }
    if (g_pkts < 4 && n > 0) {
        int c = n < 64 ? n : 64;
        memcpy(g_first[g_pkts], b, c);
        g_first_len[g_pkts] = c;
        dump(g_pkts == 0 ? "首包" : "样本", b, c);
    }
    g_pkts++;
    g_bytes += n;
}

/* 日志回调：buf 前两字节小端即为 log code */
static void on_log(unsigned char *b, int n)
{
    g_logs++;
    keep(b, n);
}

static void on_event(unsigned char *b, int n)
{
    keep(b, n);
}

int main(int argc, char **argv)
{
    setvbuf(stdout, NULL, _IONBF, 0);

    int secs = (argc > 1) ? atoi(argv[1]) : 5;
    if (secs < 1 || secs > 600) secs = 5;

    printf("=== 加载 libdiag ===\n");
    void *lib = dlopen("/vendor/lib64/libdiag.so", RTLD_NOW);
    if (!lib) { printf("  失败: %s\n", dlerror()); return 1; }

    fn_init_t   init   = (fn_init_t)  dlsym(lib, "Diag_LSM_Init");
    fn_reg_t    reg    = (fn_reg_t)   dlsym(lib, "diag_register_dci_client");
    fn_stream_t stream = (fn_stream_t)dlsym(lib, "diag_register_dci_stream_proc");
    fn_ver_t    ver    = (fn_ver_t)   dlsym(lib, "diag_dci_set_version");
    fn_cfg_t    cfg    = (fn_cfg_t)   dlsym(lib, "diag_log_stream_config");

    if (!init || !reg || !stream) {
        printf("  关键符号缺失\n");
        return 2;
    }

    printf("\n=== 建立 DCI 会话 ===\n");
    if (!init(NULL)) { printf("  Init 失败\n"); return 3; }

    /* 真实 ABI（对齐 qcom-band-menu 与 diag_dci_sample 反汇编）：
     *   reg(int *handle, uint16_t *periph, int proc, int *sig)
     *   periph = DIAG_CON_MPSS (1<<1)，proc = DIAG_PROC_MSM (0)，sig 初值 SIGCONT (18) */
    unsigned short periph = DIAG_CON_MPSS;
    int sig = SIGCONT;
    int h = 0, rc;

    rc = reg(&h, &periph, DIAG_PROC_MSM, &sig);
    printf("  register_dci_client   rc=%d handle=%d\n", rc, h);
    if (rc != DCI_OK) { printf("  注册失败\n"); return 4; }

    rc = stream(h, (void *)on_log, (void *)on_event);
    printf("  register_stream_proc  rc=%d %s\n", rc, rc == DCI_OK ? "<== 回调已接上" : "");
    if (rc != DCI_OK) { printf("  回调注册失败\n"); return 5; }

    rc = ver(h, 1);
    printf("  dci_set_version(1)    rc=%d\n", rc);

    /* 注意参数顺序是 (client, mode, codes, count) —— mode 在前 */
    rc = cfg(h, 1, codes, NCODES);
    printf("  log_stream_config     rc=%d (订阅 %d 个 NR 日志码)\n", rc, NCODES);

    printf("\n=== 收包 %d 秒 ===\n", secs);
    g_raw = fopen("/data/local/tmp/dci_raw.bin", "wb");
    if (!g_raw) printf("  警告：无法写 /data/local/tmp/dci_raw.bin\n");
    sleep(secs);
    if (g_raw) { fclose(g_raw); g_raw = NULL; }
    printf("  共 %d 包, %ld 字节, 其中日志回调 %d 次\n", g_pkts, g_bytes, g_logs);

    printf("\n=== 样本包（偏移 14..15 = log code，小端）===\n");
    int i;
    for (i = 0; i < 4 && i < g_pkts; i++) {
        if (g_first_len[i] >= 16)
            printf("  #%d  log_code=0x%04X\n", i,
                   (unsigned)(g_first[i][15] << 8 | g_first[i][14]));
    }

    printf("\n=== 结论 ===\n");
    if (g_pkts > 0)
        printf("  端到端打通：注册 -> 订阅 -> 收包。\n");
    else
        printf("  订阅成功但没收到包，可能当前无 NR 业务或需 drain 缓冲。\n");
    return 0;
}
