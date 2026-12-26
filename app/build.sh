#!/usr/bin/env bash
# -*- coding: utf-8 -*-
# 哔哩哔哩车机版 —— 一键构建脚本
#
# 产物：app/build/哔哩哔哩车机版.apk（已用 Freescale 平台私钥签名）
#
# 工具链通过环境变量指定，未设置时使用下面的默认值：
#   JDK_HOME      JDK 17 目录（需含 bin/javac、bin/java）
#   BUILD_TOOLS   Android build-tools 目录（需含 aapt、zipalign、lib/dx.jar）
#   ANDROID_JAR   编译用的 android.jar（API 23 / Android 6.0）
#   PYTHON        Python 3 解释器（仅用于运行 tools/apk-resign.py）
#
# 示例：
#   JDK_HOME=/opt/jdk17 BUILD_TOOLS=$ANDROID_SDK/build-tools/25.0.3 \
#   ANDROID_JAR=$ANDROID_SDK/platforms/android-23/android.jar bash build.sh
set -e

cd "$(dirname "$0")"
ROOT="$(pwd)"
REPO="$(cd .. && pwd)"

JDK_HOME="${JDK_HOME:-$REPO/../firmware-analysis/dl/jdk17/jdk-17.0.21.1+2}"
BUILD_TOOLS="${BUILD_TOOLS:-$REPO/../firmware-analysis/dl/sdk/bt/android-7.1.1}"
ANDROID_JAR="${ANDROID_JAR:-$REPO/../firmware-analysis/dl/sdk/pf/android-6.0/android.jar}"
PYTHON="${PYTHON:-python3}"

OUT_NAME="哔哩哔哩车机版.apk"
CERT="$REPO/keys/platform-cert.pem"
KEY="$REPO/keys/platform-key.pk8"

JAVAC="$JDK_HOME/bin/javac"
JAVA="$JDK_HOME/bin/java"
[ -x "$JAVAC" ] || JAVAC="$JDK_HOME/bin/javac.exe"
[ -x "$JAVA" ] || JAVA="$JDK_HOME/bin/java.exe"
AAPT="$BUILD_TOOLS/aapt"
[ -x "$AAPT" ] || AAPT="$BUILD_TOOLS/aapt.exe"
ZIPALIGN="$BUILD_TOOLS/zipalign"
[ -x "$ZIPALIGN" ] || ZIPALIGN="$BUILD_TOOLS/zipalign.exe"

die() { echo "错误：$*" >&2; exit 1; }

[ -f "$JAVAC" ] || die "找不到 javac：$JAVAC（请设置 JDK_HOME）"
[ -f "$JAVA" ] || die "找不到 java：$JAVA（请设置 JDK_HOME）"
[ -f "$AAPT" ] || die "找不到 aapt：$AAPT（请设置 BUILD_TOOLS）"
[ -f "$ZIPALIGN" ] || die "找不到 zipalign：$ZIPALIGN（请设置 BUILD_TOOLS）"
[ -f "$ANDROID_JAR" ] || die "找不到 android.jar：$ANDROID_JAR（请设置 ANDROID_JAR）"
[ -f "$CERT" ] || die "找不到平台证书：$CERT"
[ -f "$KEY" ] || die "找不到平台私钥：$KEY"

echo "=== 1/6 清理 ==="
rm -rf build
mkdir -p build/classes

echo "=== 2/6 编译 Java 源码 (source/target 1.7，适配 Android 4.4) ==="
"$JAVAC" -encoding UTF-8 -source 1.7 -target 1.7 -nowarn \
    -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR" \
    -d build/classes src/com/hangsheng/bilimusic/*.java

echo "=== 3/6 转换 dex ==="
"$JAVA" -Xmx1024M -jar "$BUILD_TOOLS/lib/dx.jar" --dex --output=build/classes.dex build/classes

echo "=== 4/6 打包资源与清单 ==="
"$AAPT" package -f -M AndroidManifest.xml -S res -I "$ANDROID_JAR" -F build/base.apk

echo "=== 5/6 合并 dex 并对齐 ==="
cp build/base.apk build/unsigned.apk
( cd build && "$AAPT" add unsigned.apk classes.dex >/dev/null )
"$ZIPALIGN" -f 4 build/unsigned.apk build/aligned.apk

echo "=== 6/6 用 Freescale 平台私钥签名 ==="
"$PYTHON" "$REPO/tools/apk-resign.py" resign \
    --in build/aligned.apk \
    --out "build/$OUT_NAME" \
    --cert "$CERT" \
    --key "$KEY" \
    --hash sha1

echo
echo "=== 成品校验 ==="
"$PYTHON" "$REPO/tools/apk-resign.py" verify "build/$OUT_NAME"
echo
"$AAPT" dump badging "build/$OUT_NAME" | head -6
echo
ls -la "build/$OUT_NAME"
echo
echo "构建完成：$ROOT/build/$OUT_NAME"
