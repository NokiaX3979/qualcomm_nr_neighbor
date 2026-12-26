#!/usr/bin/env bash
# build.sh —— 用 NDK 交叉编译 diagprobe
#
# 用法:
#   ./build.sh /d/soft/android-ndk-r27
#   NDK=/d/soft/android-ndk-r27 ./build.sh
#
# 没装 NDK 的话见 README 里的下载说明（不需要 Android Studio）。

set -euo pipefail

NDK="${1:-${NDK:-}}"
if [ -z "$NDK" ]; then
    for c in /d/soft/android-ndk* "$HOME/AppData/Local/Android/Sdk/ndk"/*; do
        [ -d "$c" ] && NDK="$c" && break
    done
fi

if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
    echo "找不到 NDK。请传路径：./build.sh /d/soft/android-ndk-r27"
    echo "下载地址（选 Windows zip，解压即用）："
    echo "  https://developer.android.com/ndk/downloads"
    exit 1
fi

HOST="windows-x86_64"
TC="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
[ -d "$TC" ] || { echo "工具链目录不存在: $TC"; exit 1; }

API=30
CC=""
for n in "aarch64-linux-android${API}-clang.cmd" "aarch64-linux-android${API}-clang"; do
    [ -x "$TC/$n" ] && CC="$TC/$n" && break
done
[ -n "$CC" ] || { echo "找不到 aarch64 clang（API $API）"; exit 1; }

OUT="${OUT:-diagprobe}"
echo "NDK   : $NDK"
echo "CC    : $CC"
echo "输出  : $OUT"

"$CC" -O2 -Wall -o "$OUT" diagprobe.c -ldl
echo "编译完成: $(ls -l "$OUT" | awk '{print $5}') 字节"
echo
echo "部署:"
echo "  adb push $OUT /data/local/tmp/"
echo "  adb shell su -c 'chmod 755 /data/local/tmp/$OUT'"
echo "  adb shell su -c '/data/local/tmp/$OUT'"
