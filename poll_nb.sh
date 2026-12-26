#!/system/bin/sh
# 持续轮询 qbm-diagd，观察邻区累积（daemon 15 秒无请求会自杀，所以必须连续请求）
/data/local/tmp/qbm-diagd -uid 0 >/data/local/tmp/qbm.log 2>&1 &
P=$!
i=0
while [ $i -lt 20 ]; do
    sleep 3
    i=$((i + 1))
    printf -- "--- %2ds ---  " $((i * 3))
    /data/local/tmp/qbmclient 2 | grep -o '"nr_nb":\[[^]]*\]' || echo "(无)"
done
kill $P 2>/dev/null
