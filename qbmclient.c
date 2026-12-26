/*
 * qbmclient.c —— 连 qbm-diagd 的抽象 socket，取一次 stats
 *
 * 协议：抽象 socket "qbm_diagd"，发一行 JSON，收一行 JSON。
 * 用法: qbmclient [sim]     默认 sim=2（卡2，NR）
 */

#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>

int main(int argc, char **argv)
{
    int sim = (argc > 1) ? atoi(argv[1]) : 2;
    const char *name = (argc > 2) ? argv[2] : "qbm_diagd";

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) { perror("socket"); return 1; }

    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    memcpy(a.sun_path + 1, name, strlen(name));   /* 抽象 socket：首字节为 NUL */

    socklen_t alen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name));
    if (connect(fd, (struct sockaddr *)&a, alen) < 0) {
        perror("connect (daemon 没在跑？)");
        return 1;
    }

    char req[64];
    int n = snprintf(req, sizeof req, "{\"cmd\":\"stats\",\"sim\":%d}\n", sim);
    if (write(fd, req, (size_t)n) < 0) { perror("write"); return 1; }

    static char buf[262144];
    size_t got = 0;
    ssize_t k;
    while (got < sizeof buf - 1 && (k = read(fd, buf + got, sizeof buf - 1 - got)) > 0) {
        got += (size_t)k;
        if (memchr(buf, '\n', got)) break;
    }
    buf[got] = 0;

    if (got == 0) { printf("没收到数据\n"); return 1; }

    /* 打印完整响应（约 1KB），避免截断多条目邻区表 */
    fwrite(buf, 1, got, stdout);
    if (buf[got - 1] != '\n') printf("\n");

    /* 顺带统计 nr_nb 条目数 */
    char *nb = strstr(buf, "\"nr_nb\":");
    if (nb) {
        int depth = 0, cnt = 0, done = 0;
        char *q;
        for (q = nb + 8; *q && !done; q++) {
            if (*q == '[') { depth++; if (depth == 2) cnt++; }
            else if (*q == ']') { depth--; if (depth == 0) done = 1; }
        }
        printf("\n>>> nr_nb 条目数: %d\n", cnt);
    } else {
        printf("\n>>> 响应里没有 nr_nb 字段\n");
    }
    close(fd);
    return 0;
}
