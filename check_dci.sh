#!/system/bin/sh
# 检查 diag_dci_sample 是否真的连上了 Idiag HAL
/vendor/bin/diag_dci_sample >/dev/null 2>&1 &
P=$!
sleep 3

if [ ! -d "/proc/$P" ]; then
    echo "进程已退出，未能驻留"
    exit 1
fi

echo "PID=$P"
echo "--- 阻塞点 ---"
cat "/proc/$P/wchan" 2>/dev/null
echo ""
echo "--- 非 socket 的 fd ---"
ls -l "/proc/$P/fd" 2>/dev/null | grep -v 'socket:' | tail -8
echo "--- hwbinder 连接数 ---"
ls -l "/proc/$P/fd" 2>/dev/null | grep -c binder
echo "--- 该进程的 SELinux 上下文 ---"
cat "/proc/$P/attr/current" 2>/dev/null
echo ""

kill -INT "$P" 2>/dev/null
sleep 1
echo "已结束"
