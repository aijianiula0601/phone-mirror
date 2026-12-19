#!/bin/bash
# 编译 Mac 应用，并打成可安装的 dmg。
# 用法：在 mac 目录执行 ./build.sh
# 产物：本目录 dist/手镜.dmg（里面是 手镜.app）
# 需要：macOS 14 或更新，以及系统自带的 Swift、codesign、hdiutil
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

if ! command -v swift >/dev/null 2>&1; then
  echo "没找到 swift。请先安装 Xcode 或 Command Line Tools，再重新运行 ./build.sh"
  exit 1
fi

# ------------ 编译程序 ---------------
echo "------------- 开始编译 Mac 应用 -------------"
swift build -c release
BIN="$ROOT/.build/release/PhoneMirror"
if [[ ! -f "$BIN" ]]; then
  BIN="$ROOT/.build/out/Products/Release/PhoneMirror"
fi
if [[ ! -f "$BIN" ]]; then
  echo "编译结束了，但没找到程序"
  exit 1
fi

# ------------ 没有图标就先画一个 ---------------
if [[ ! -f "$ROOT/icon/AppIcon.icns" ]]; then
  echo "------------- 生成应用图标 -------------"
  swift "$ROOT/icon/make_icon.swift"
fi

# ------------ 组装 .app ---------------
DIST="$ROOT/dist"
APP="$DIST/手镜.app"
STAGE="$DIST/dmg"
rm -rf "$APP" "$STAGE"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources" "$STAGE"
cp -f "$BIN" "$APP/Contents/MacOS/PhoneMirror"
cp -f "$ROOT/Info.plist" "$APP/Contents/Info.plist"
cp -f "$ROOT/icon/AppIcon.icns" "$APP/Contents/Resources/AppIcon.icns"
chmod +x "$APP/Contents/MacOS/PhoneMirror"
codesign --force --sign - "$APP"

# ------------ 打成 dmg，打开后把应用拖进应用程序 ---------------
echo "------------- 开始打包 dmg -------------"
cp -R "$APP" "$STAGE/手镜.app"
ln -s /Applications "$STAGE/Applications"
DMG="$DIST/手镜.dmg"
rm -f "$DMG"
hdiutil create -volname "手镜" -srcfolder "$STAGE" -ov -format UDZO "$DMG" >/dev/null
rm -rf "$STAGE"

echo "------------- Mac 安装包已生成 -------------"
echo "安装包：$DMG"
echo "打开 dmg 后，把「手镜」拖到「应用程序」即可。"
