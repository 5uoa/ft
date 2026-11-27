#!/usr/bin/env bash
# 在 macOS 上构建 ft：命令行工具 ft + 图形界面 ft-gui.app
#
# 用法：
#   bash packaging/macos/package.sh             # 仅构建当前架构
#   bash packaging/macos/package.sh --universal # 同时支持 Apple Silicon 与 Intel（lipo 合并）
#
# 产物：
#   dist/ft-macos/ft         命令行工具
#   dist/ft-macos/ft-gui.app 双击运行的图形界面
#   dist/ft-macos.zip        上面两者的压缩包
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

DIST="$ROOT/dist"
OUT="$DIST/ft-macos"
APP="$OUT/ft-gui.app"
VERSION="$(awk -F'"' '/^version *=/ { print $2; exit }' Cargo.toml)"
export MACOSX_DEPLOYMENT_TARGET="11.0"

UNIVERSAL=0
for arg in "$@"; do
  case "$arg" in
    --universal) UNIVERSAL=1 ;;
    -h|--help)
      echo "用法: bash packaging/macos/package.sh [--universal]"
      exit 0
      ;;
    *)
      echo "未知参数: $arg" >&2
      exit 2
      ;;
  esac
done

if [ "$(uname -s)" != "Darwin" ]; then
  echo "错误: 该脚本只能在 macOS 上运行（需要 Apple SDK 与 codesign）。" >&2
  exit 1
fi

echo "==> 构建 release（版本 $VERSION）"
if [ "$UNIVERSAL" -eq 1 ]; then
  rustup target add aarch64-apple-darwin x86_64-apple-darwin
  cargo build --release --target aarch64-apple-darwin
  cargo build --release --target x86_64-apple-darwin
  mkdir -p "$DIST/.build"
  GUI_BIN="$DIST/.build/ft-gui"
  CLI_BIN="$DIST/.build/ft"
  lipo -create \
    "target/aarch64-apple-darwin/release/ft-gui" \
    "target/x86_64-apple-darwin/release/ft-gui" \
    -output "$GUI_BIN"
  lipo -create \
    "target/aarch64-apple-darwin/release/ft" \
    "target/x86_64-apple-darwin/release/ft" \
    -output "$CLI_BIN"
else
  cargo build --release
  GUI_BIN="target/release/ft-gui"
  CLI_BIN="target/release/ft"
fi

echo "==> 组装 ft-gui.app"
rm -rf "$OUT"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$GUI_BIN" "$APP/Contents/MacOS/ft-gui"
chmod +x "$APP/Contents/MacOS/ft-gui"
sed "s/__VERSION__/$VERSION/g" packaging/macos/Info.plist > "$APP/Contents/Info.plist"
plutil -lint "$APP/Contents/Info.plist"

echo "==> ad-hoc 签名"
codesign --force --sign - "$APP"
codesign --verify --strict "$APP"

echo "==> 输出命令行工具"
cp "$CLI_BIN" "$OUT/ft"
chmod +x "$OUT/ft"

echo "==> 打包 zip"
rm -f "$DIST/ft-macos.zip"
ditto -c -k --sequesterRsrc --keepParent "$OUT" "$DIST/ft-macos.zip"
rm -rf "$DIST/.build"

echo
echo "完成："
echo "  $OUT/ft"
echo "  $APP"
echo "  $DIST/ft-macos.zip"
echo
echo "提示：首次从网络下载后如被 Gatekeeper 拦截，可执行"
echo "  xattr -dr com.apple.quarantine \"$APP\""
