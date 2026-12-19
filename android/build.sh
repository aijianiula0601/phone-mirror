#!/bin/bash
# 编译安卓安装包。
# 用法：在 android 目录执行 ./build.sh
# 产物：本目录 dist/手镜.apk
# 需要：JDK 17，以及 Android SDK（默认找 ~/Library/Android/sdk，也可用 ANDROID_HOME 指定）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

# ------------ 找到 Java ---------------
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  if JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null)"; then
    :
  elif [[ -x "$HOME/development/jdks/zulu-17/zulu-17.jdk/Contents/Home/bin/java" ]]; then
    JAVA_HOME="$HOME/development/jdks/zulu-17/zulu-17.jdk/Contents/Home"
  elif command -v java >/dev/null 2>&1; then
    JAVA_HOME="$(dirname "$(dirname "$(command -v java)")")"
  else
    echo "没找到 Java。请先安装 JDK 17，再重新运行 ./build.sh"
    exit 1
  fi
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

# ------------ 找到 Android SDK ---------------
if [[ -z "${ANDROID_HOME:-}" ]]; then
  if [[ -n "${ANDROID_SDK_ROOT:-}" ]]; then
    ANDROID_HOME="$ANDROID_SDK_ROOT"
  else
    ANDROID_HOME="$HOME/Library/Android/sdk"
  fi
fi
if [[ ! -d "$ANDROID_HOME" ]]; then
  echo "没找到 Android SDK：$ANDROID_HOME"
  echo "请安装 Android Studio，或把 ANDROID_HOME 指到 SDK 目录后再运行 ./build.sh"
  exit 1
fi
export ANDROID_HOME
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$ROOT/local.properties"

# ------------ 编译 APK ---------------
echo "------------- 开始编译安卓安装包 -------------"
./gradlew :app:assembleDebug --no-daemon

APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
if [[ ! -f "$APK" ]]; then
  echo "编译结束了，但没找到安装包"
  exit 1
fi

mkdir -p "$ROOT/dist"
cp -f "$APK" "$ROOT/dist/手镜.apk"
echo "------------- 安卓安装包已生成 -------------"
echo "安装包：$ROOT/dist/手镜.apk"
