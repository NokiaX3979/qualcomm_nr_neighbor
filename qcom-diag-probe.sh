#!/system/bin/sh
# qcom-diag-probe.sh
# 骁龙 5G 邻区可行性探测 —— 只读检查，不改任何系统状态
#
# 用法（在电脑上）:
#   adb push qcom-diag-probe.sh /data/local/tmp/
#   adb shell su -c 'sh /data/local/tmp/qcom-diag-probe.sh'
#
# 可选参数:
#   --load-module   如果发现 diag.ko 但未加载，尝试 insmod（会改系统状态，默认不做）
#
# 注意: 若 push 后报 "syntax error"，先去掉 CRLF:
#   adb shell su -c "sed -i 's/\r$//' /data/local/tmp/qcom-diag-probe.sh"

set -u

LOAD_MODULE=0
[ "${1:-}" = "--load-module" ] && LOAD_MODULE=1

PASS=0
FAIL=0
WARN=0

say() { echo ""; echo "===== $* ====="; }
kv()  { printf '  %-30s %s\n' "$1" "$2"; }
ok()  { PASS=$((PASS + 1)); printf '  [PASS] %s\n' "$1"; }
bad() { FAIL=$((FAIL + 1)); printf '  [FAIL] %s\n' "$1"; }
warn(){ WARN=$((WARN + 1)); printf '  [WARN] %s\n' "$1"; }
has() { command -v "$1" >/dev/null 2>&1; }

if [ "$(id -u 2>/dev/null || echo 1)" != "0" ]; then
    echo "需要 root。请用: adb shell su -c 'sh $0'"
    exit 1
fi

# ---------------------------------------------------------------- 设备基线
say "设备基线"
kv "型号"        "$(getprop ro.product.model 2>/dev/null)"
kv "设备代号"    "$(getprop ro.product.device 2>/dev/null)"
kv "平台"        "$(getprop ro.board.platform 2>/dev/null)"
kv "Android"     "$(getprop ro.build.version.release 2>/dev/null) (SDK $(getprop ro.build.version.sdk 2>/dev/null))"
kv "Build 类型"  "$(getprop ro.build.type 2>/dev/null)  debuggable=$(getprop ro.debuggable 2>/dev/null)"
kv "内核"        "$(uname -r 2>/dev/null)"
kv "SELinux"     "$(getenforce 2>/dev/null)"

KREL=$(uname -r 2>/dev/null)
case "$KREL" in
    5.10.*|5.15.*|6.1.*|6.6.*) kv "GKI" "是（同版本 diag.ko 可跨机型复用）" ;;
    *)                         kv "GKI" "否 / 未知（需要匹配本机内核编译）" ;;
esac

# ---------------------------------------------------------------- diag 驱动
say "diag 内核驱动"
if [ -c /dev/diag ]; then
    ok "/dev/diag 节点存在"
    kv "属性" "$(ls -lZ /dev/diag 2>/dev/null)"
else
    bad "/dev/diag 不存在"
fi

kv "/proc/devices" "$(grep -i diag /proc/devices 2>/dev/null | tr '\n' ' ')"
if [ -d /sys/module/diag ]; then
    ok "diag 模块已加载 (/sys/module/diag)"
elif [ -d /sys/module/diagchar ]; then
    ok "diagchar 模块已加载 (/sys/module/diagchar)"
else
    warn "未发现已加载的 diag 模块"
fi

DIAG_KO=""
for d in /vendor/lib/modules /vendor_dlkm/lib/modules /system/lib/modules /lib/modules; do
    [ -d "$d" ] || continue
    for f in "$d"/*diag*.ko; do
        [ -f "$f" ] || continue
        DIAG_KO="$f"
        kv "发现模块" "$f"
    done
done

if [ -z "$DIAG_KO" ]; then
    bad "分区内未找到 diag.ko（驱动未编入，此路基本不通）"
elif [ ! -d /sys/module/diag ] && [ ! -d /sys/module/diagchar ]; then
    if [ "$LOAD_MODULE" = "1" ]; then
        echo "  尝试 insmod $DIAG_KO ..."
        if insmod "$DIAG_KO" 2>&1; then
            ok "insmod 成功"
        else
            bad "insmod 失败（vermagic 不匹配或已被占用）"
        fi
    else
        warn "模块存在但未加载，可加 --load-module 重试"
    fi
fi

# ---------------------------------------------------------------- diag 用户态
say "diag 用户态组件"
DR_PID=$(ps -A 2>/dev/null | grep -i "diag" | grep -v grep)
if [ -n "$DR_PID" ]; then
    ok "diag 相关进程在运行"
    echo "$DR_PID" | while read -r line; do echo "    $line"; done
else
    bad "没有 diag 进程在跑（diag-router 未启动，libdiag 会初始化失败）"
fi

LIBDIAG=""
for p in /vendor/lib64/libdiag.so /vendor/lib/libdiag.so /system/lib64/libdiag.so; do
    [ -f "$p" ] && LIBDIAG="$p" && break
done
if [ -n "$LIBDIAG" ]; then
    ok "libdiag.so 存在: $LIBDIAG"
    # 用字符串搜索确认导出了 LSM 符号（等价于 nm -D）
    SYMS=$(grep -ac "Diag_LSM_Init" "$LIBDIAG" 2>/dev/null || echo 0)
    if [ "$SYMS" -gt 0 ]; then
        ok "libdiag 导出 Diag_LSM_Init（可以链接它写抓包程序）"
    else
        warn "libdiag 里没搜到 Diag_LSM_Init，可能是精简版"
    fi
else
    bad "找不到 libdiag.so"
fi

MDLOG=""
for p in /vendor/bin/diag_mdlog /system/bin/diag_mdlog /vendor/bin/diag_socket_log; do
    [ -x "$p" ] && MDLOG="$p" && break
done
if [ -n "$MDLOG" ]; then
    ok "自带抓包工具: $MDLOG（第 2 步可以直接用，无需编译）"
else
    warn "没有 diag_mdlog，需要自己链 libdiag 写一个"
fi

# ---------------------------------------------------------------- 访问实测
say "访问实测"
if [ -c /dev/diag ]; then
    if ( exec 9<>/dev/diag ) 2>/dev/null; then
        ok "/dev/diag 可读写打开"
    else
        bad "/dev/diag 打不开（SELinux 或权限拒绝）"
    fi
fi

DENIALS=$(dmesg 2>/dev/null | grep -i "avc:.*denied" | grep -i diag | tail -n 8)
if [ -n "$DENIALS" ]; then
    warn "发现 diag 相关 avc 拒绝记录（需要 sepolicy.rule 放行）"
    echo "$DENIALS" | while read -r line; do echo "    $line"; done
else
    echo "  最近 dmesg 中没有 diag 相关 avc 拒绝"
fi

# ---------------------------------------------------------------- 框架侧基线
say "框架侧现状（注入前的对照组）"
REG=$(dumpsys telephony.registry 2>/dev/null)
if [ -n "$REG" ]; then
    N_NR=$(echo "$REG" | grep -c "CellInfoNr" 2>/dev/null || echo 0)
    N_PCC=$(echo "$REG" | grep -c "PhysicalChannelConfig" 2>/dev/null || echo 0)
    kv "CellInfoNr 条目数"        "$N_NR"
    kv "PhysicalChannelConfig 数" "$N_PCC"
    echo "  （这两个数字就是你之后要改写的目标：现在应该只有 1 个注册小区）"
else
    warn "dumpsys telephony.registry 无输出"
fi

kv "5G 相关属性" "$(getprop 2>/dev/null | grep -i "diag\|nr5g" | head -n 5 | tr '\n' ' ')"

# ---------------------------------------------------------------- 结论
say "结论"
echo "  PASS=$PASS  WARN=$WARN  FAIL=$FAIL"
echo ""
if [ "$FAIL" -eq 0 ]; then
    echo "  三关全过：驱动在、diag-router 在跑、libdiag 可用。"
    echo "  下一步：抓 30 秒 log，看里面有没有 NR 邻区。"
    if [ -n "$MDLOG" ]; then
        echo "    $MDLOG -f /data/local/tmp/cap.qmdl -t 30"
    else
        echo "    需要自己编译抓包工具（链 libdiag.so）"
    fi
else
    echo "  有 $FAIL 项硬性失败。先解决这些再写代码："
    [ -c /dev/diag ] || echo "    - 设备节点不存在：看 diag.ko 能否加载"
    [ -n "$DR_PID" ] || echo "    - diag-router 没跑：尝试启动它，或换 ROM"
    [ -n "$LIBDIAG" ] || echo "    - libdiag 缺失：该 ROM 阉割了 diag 用户态"
fi
