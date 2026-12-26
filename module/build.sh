#!/usr/bin/env bash
# build.sh —— 手工构建 LSPosed 模块 APK（不需要 Android Studio / Gradle）
#
# 依赖：
#   D:/soft/android-14             build-tools 34（aapt2 / zipalign）
#   D:/soft/platform34b/android-34/android.jar
#   JDK（javac / java / keytool）
#
# 产物：build/qnr-neighbor.apk

set -euo pipefail

BT="D:/soft/android-14"
AJ="D:/soft/platform34b/android-34/android.jar"
D8JAR="D:/soft/android-14/lib/d8.jar"
SIGNJAR="D:/soft/android-14/lib/apksigner.jar"
KS="build/qnr.keystore"

cd "$(dirname "$0")"

for f in "$BT/aapt2.exe" "$AJ" "$D8JAR"; do
    [ -e "$f" ] || { echo "缺少: $f"; exit 1; }
done

rm -rf build/gen build/stubcls build/classes build/dex
mkdir -p build/gen build/stubcls build/classes build/dex

echo "[1/6] 编译 Xposed API 桩"
find stubs -name "*.java" > build/stub-src.txt
javac --release 8 -nowarn -d build/stubcls @build/stub-src.txt

# 把守护进程塞进 assets，应用拿到 root 后自己解压到 /data/local/tmp
if [ -f ../daemon/celld ]; then
    cp ../daemon/celld assets/celld
    echo "    已打包 assets/celld ($(stat -c%s assets/celld) 字节)"
else
    echo "    警告：../daemon/celld 不存在，APK 里不会有守护进程"
fi

echo "[2/6] 编译资源"
"$BT/aapt2.exe" compile --dir res -o build/res.zip
"$BT/aapt2.exe" link -o build/base.apk \
    -I "$AJ" \
    --manifest AndroidManifest.xml \
    -A assets \
    --java build/gen \
    --min-sdk-version 30 --target-sdk-version 34 \
    build/res.zip

echo "[3/6] 编译 Java"
find src build/gen -name "*.java" > build/src.txt
javac --release 8 -nowarn \
    -cp "$AJ;build/stubcls" \
    -d build/classes @build/src.txt

echo "[4/6] 转 dex"
jar cf build/classes.jar -C build/classes .
java -cp "$D8JAR" com.android.tools.r8.D8 \
    --lib "$AJ" --classpath build/stubcls --min-api 30 \
    --output build/dex build/classes.jar

echo "[5/6] 打包"
python - <<'PY'
import zipfile, shutil, os
shutil.copy('build/base.apk', 'build/unsigned.apk')
with zipfile.ZipFile('build/unsigned.apk', 'a', zipfile.ZIP_DEFLATED) as z:
    z.write('build/dex/classes.dex', 'classes.dex')
print('  classes.dex 已写入')
PY

"$BT/zipalign.exe" -f -p 4 build/unsigned.apk build/aligned.apk

echo "[6/6] 签名"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias qnr -keyalg RSA -keysize 2048 \
        -validity 10000 -storepass android -keypass android \
        -dname "CN=QNR Neighbor" >/dev/null 2>&1
    echo "  已生成调试密钥"
fi
java -jar "$SIGNJAR" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
    --out build/qnr-neighbor.apk build/aligned.apk

ls -l build/qnr-neighbor.apk
echo
echo "安装:"
echo "  adb install -r build/qnr-neighbor.apk"
echo "查看日志:"
echo "  su -c 'tail -f $(ls -t /data/adb/lspd/log/modules_*.log | head -1)'"
