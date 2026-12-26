/*
 * rrcdec.c —— 用 qcom-band-menu 的解码器离线解 0xB821
 *
 * 说明：rrc_csi.c / rrc_nr_gen.c 来自
 *   https://github.com/Fronsipswu/qcom-band-menu （GPL v3）
 * rrc_nr_gen.c 是 asn1c 由 3GPP TS 38.331 生成的 NR RRC 解码器。
 * 本文件仅用于本地分析，链接 GPL 代码，整体按 GPL v3 对待。
 *
 * 输入：diagprobe 落盘的 dci_raw.bin（4 字节小端长度 + 原始 DCI 包）
 * 编译：见 build-rrcdec.sh
 */

#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "rrc_csi.h"

static uint16_t le16(const uint8_t *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static uint32_t le32(const uint8_t *p)
{
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

int main(int argc, char **argv)
{
    if (argc < 2) { printf("usage: %s dci_raw.bin\n", argv[0]); return 1; }

    FILE *f = fopen(argv[1], "rb");
    if (!f) { perror("open"); return 1; }

    int total = 0, n821 = 0, ok = 0;
    uint32_t len;

    while (fread(&len, 4, 1, f) == 1) {
        if (len == 0 || len > 65536) break;
        unsigned char *p = malloc(len);
        if (!p) break;
        if (fread(p, 1, len, f) != len) { free(p); break; }
        total++;

        unsigned char *q = p;
        int l = (int)len;
        /* DCI 扩展头：sub 在 [4..7]，-1 标记在 [8..11]，记录长度在 [12..13] */
        if (l >= 24 && (int32_t)le32(q + 8) == -1 && (int)le16(q + 12) + 12 == l) {
            q += 12;
            l -= 12;
        }
        uint16_t code = le16(q + 2);
        if (code != 0xB821) { free(p); continue; }
        n821++;

        const uint8_t *pl = q + 12;
        int pn = l - 12;
        if (pn < 24) { free(p); continue; }

        int version = (int)(le16(pl) | ((uint32_t)le16(pl + 2) << 16));
        const uint8_t *h = pl + 4;
        int pci = (int)le16(h + 3);
        uint32_t arfcn = le16(h + 13) | ((uint32_t)le16(h + 15) << 16);

        printf("包 #%-3d ver=%-3d pci=%-5d arfcn=%-8u payload=%d\n",
               total, version, pci, arfcn, pn);

        rrc_csi_b821(pl, pn);

        int bwp = 0;
        int bw = rrc_csi_bandwidth(pci, arfcn, 0, &bwp);
        int band = rrc_csi_band(pci, arfcn);
        struct rrc_tdd tdd;
        memset(&tdd, 0, sizeof tdd);
        int has_tdd = rrc_csi_tdd(pci, arfcn, &tdd);
        struct rrc_sib1_selection sel;
        memset(&sel, 0, sizeof sel);
        int has_sib1 = rrc_csi_sib1_selection(pci, arfcn, &sel);

        if (band || bw || has_tdd || has_sib1) {
            ok++;
            printf("        -> band=n%-3d 带宽=%dMHz BWP=%dMHz", band, bw, bwp);
            if (has_tdd)
                printf(" TDD=%dus(DL %d槽/%d符号, UL %d槽/%d符号)",
                       tdd.period_us, tdd.dl_slots, tdd.dl_symbols,
                       tdd.ul_slots, tdd.ul_symbols);
            if (has_sib1)
                printf(" qRxLevMin=%d qQualMin=%d", sel.q_rxlevmin_dbm, sel.q_qualmin_db);
            printf("\n");
        }
        free(p);
    }

    printf("\n共 %d 包，其中 0xB821 有 %d 个，成功解出小区配置 %d 个\n", total, n821, ok);
    fclose(f);
    return 0;
}
