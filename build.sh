#!/bin/bash
# 依次编译手机安装包和 Mac 安装包。
# 也可以分别进 android、mac 目录，各自执行 ./build.sh。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
"$ROOT/android/build.sh"
"$ROOT/mac/build.sh"

echo "完成"
echo "手机：$ROOT/android/dist/手镜.apk"
echo "Mac：$ROOT/mac/dist/手镜.dmg"
