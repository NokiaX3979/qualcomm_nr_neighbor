/*
 * diagcap.c —— 最小 libdiag 抓包骨架（第 2 步的 fallback，仅当设备没有 diag_mdlog 时用）
 *
 * 【重要】以下符号名按高通开源 diag 的常见形态书写，不同 BSP 版本会有出入。
 * 请以你设备对应的头文件为准，源码位置：
 *     vendor/qcom/opensource/diag/include/diag_lsm.h
 *     vendor/qcom/opensource/diag/include/diaglog.h
 * 拿到头文件后，把下面标了 TODO 的三处符号对齐即可。
 *
 * 编译（NDK，aarch64）:
 *   $NDK/toolchains/llvm/prebuilt/<host>/bin/aarch64-linux-android30-clang \
 *       diagcap.c -o diagcap \
 *       -I<diag 头文件目录> \
 *       -L/vendor/lib64 -ldiag
 *
 * 部署:
 *   adb push diagcap /data/local/tmp/
 *   adb shell su -c 'chmod 755 /data/local/tmp/diagcap'
 *   adb shell su -c '/data/local/tmp/diagcap /data/local/tmp/cap.qmdl'
 *
 * 产物是 QMDL 格式，可以离线用 QCAT(Windows) 或 MobileInsight(Python) 打开，
 * 重点看有没有 NR5G 的邻区测量字段。
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <unistd.h>

#include "diag_lsm.h"
#include "diaglog.h"

static FILE *g_out;
static volatile sig_atomic_t g_run = 1;
static unsigned long g_pkts, g_bytes;

static void on_signal(int sig)
{
    (void)sig;
    g_run = 0;
}

/* 每收到一包 diag 数据就原样落盘。QMDL 的包边界由 diag 层保证，
 * 不要在这里做任何重组或解析，离线解析工具会处理。 */
static void on_diag_packet(unsigned char *buf, int len)
{
    if (!g_out || !buf || len <= 0)
        return;
    fwrite(buf, 1, (size_t)len, g_out);
    g_pkts++;
    g_bytes += (unsigned long)len;
}

int main(int argc, char **argv)
{
    const char *path = (argc > 1) ? argv[1] : "/data/local/tmp/cap.qmdl";

    g_out = fopen(path, "wb");
    if (!g_out) {
        perror("fopen");
        return 1;
    }
    setvbuf(g_out, NULL, _IOFBF, 1 << 20);

    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    /* 顺序很重要：先注册回调再 Init，反了会丢掉最早的包 */
    /* TODO 1: 回调注册函数名，常见为 diag_register_callback() */
    if (!diag_register_callback(on_diag_packet)) {
        fprintf(stderr, "register callback failed\n");
        fclose(g_out);
        return 2;
    }

    /* TODO 2: 初始化。返回 boolean(0/1)，失败通常意味着 diag-router 没跑或身份检查没过 */
    if (!Diag_LSM_Init(NULL)) {
        fprintf(stderr, "Diag_LSM_Init failed: 检查 diag-router 是否运行、SELinux 是否放行\n");
        fclose(g_out);
        return 3;
    }

    /* TODO 3: 打开日志掩码。不设掩码通常收不到任何包。
     * 常见做法是读一份 diag.cfg 里的 mask 列表逐项使能，
     * 接口名类似 log_update_mask() / Diag_LSM_SetLogMask()。 */
    fprintf(stderr, "capturing... Ctrl-C to stop\n");

    while (g_run)
        sleep(1);

    Diag_LSM_DeInit();
    fflush(g_out);
    fclose(g_out);

    fprintf(stderr, "done: %lu packets, %lu bytes -> %s\n", g_pkts, g_bytes, path);
    return 0;
}
