#!/usr/bin/env bash
# 在 macOS 上构建 ft：命令行工具 ft + 图形界面 ft-gui.app
#
# 用法：
#   bash packaging/macos/package.sh                  # 构建当前架构
#   bash packaging/macos/package.sh --universal      # Apple Silicon + Intel 通用二进制
#   bash packaging/macos/package.sh --dmg            # 额外生成 DMG 安装包
#   bash packaging/macos/package.sh --sign "Developer ID Application: 你的名字 (TEAMID)"
#
# 环境变量：
#   CODESIGN_IDENTITY  签名证书；默认 ad-hoc（"-"，仅本机/内部分发可用）
#   MACOSX_DEPLOYMENT_TARGET  最低系统版本；默认 11.0
#
# 产物：
#   dist/ft-macos/ft         命令行工具
#   dist/ft-macos/ft-gui.app 双击运行的图形界面
#   dist/ft-macos.zip        压缩包
#   dist/ft-macos.dmg        DMG（使用 --dmg 时）
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT"

DIST="$ROOT/dist"
OUT="$DIST/ft-macos"
APP="$OUT/ft-gui.app"
VERSION="$(awk -F'"' '/^version *=/ { print $2; exit }' Cargo.toml)"
export MACOSX_DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-11.0}"

UNIVERSAL=0
MAKE_DMG=0
SIGN_ID="${CODESIGN_IDENTITY:--}"

usage() {
  cat <<'EOF'
用法: bash packaging/macos/package.sh [选项]

  --universal        同时构建 Apple Silicon 与 Intel（lipo 合并）
  --dmg              额外生成 dist/ft-macos.dmg
  --sign <证书名>    使用指定证书签名；默认 ad-hoc（"-"）
  -h, --help         显示本帮助
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --universal)
      UNIVERSAL=1
      shift
      ;;
    --dmg)
      MAKE_DMG=1
      shift
      ;;
    --sign)
      if [ $# -lt 2 ]; then
        echo "错误: --sign 后面需要签名证书名称" >&2
        exit 2
      fi
      SIGN_ID="$2"
      shift 2
      ;;
    --sign=*)
      SIGN_ID="${1#*=}"
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "未知参数: $1" >&2
      exit 2
      ;;
  esac
done

if [ "$(uname -s)" != "Darwin" ]; then
  echo "错误: 该脚本只能在 macOS 上运行（需要 Apple SDK 与 codesign）。" >&2
  exit 1
fi

cleanup() {
  rm -rf "$DIST/.build" "$DIST/.dmg"
}
trap cleanup EXIT

echo "==> 构建 release（版本 ${VERSION}，最低 macOS ${MACOSX_DEPLOYMENT_TARGET}）"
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
  echo "    架构: $(lipo -archs "$GUI_BIN")"
else
  cargo build --release
  GUI_BIN="$ROOT/target/release/ft-gui"
  CLI_BIN="$ROOT/target/release/ft"
fi

for bin in "$GUI_BIN" "$CLI_BIN"; do
  if [ ! -f "$bin" ]; then
    echo "错误: 构建产物不存在: $bin" >&2
    exit 1
  fi
done

echo "==> 组装 ft-gui.app"
rm -rf "$OUT"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$GUI_BIN" "$APP/Contents/MacOS/ft-gui"
chmod 755 "$APP/Contents/MacOS/ft-gui"
sed "s/__VERSION__/$VERSION/g" packaging/macos/Info.plist > "$APP/Contents/Info.plist"
plutil -lint "$APP/Contents/Info.plist"

sign_file() {
  local path="$1"
  if [ "$SIGN_ID" = "-" ]; then
    codesign --force --sign - "$path"
  else
    codesign --force --options runtime --timestamp --sign "$SIGN_ID" "$path"
  fi
}

echo "==> 签名（${SIGN_ID}）"
sign_file "$APP"
codesign --verify --strict "$APP"

echo "==> 输出命令行工具"
cp "$CLI_BIN" "$OUT/ft"
chmod 755 "$OUT/ft"
sign_file "$OUT/ft"

echo "==> 打包 zip"
rm -f "$DIST/ft-macos.zip"
ditto -c -k --sequesterRsrc --keepParent "$OUT" "$DIST/ft-macos.zip"

if [ "$MAKE_DMG" -eq 1 ]; then
  echo "==> 生成 DMG"
  STAGE="$DIST/.dmg"
  mkdir -p "$STAGE"
  cp -R "$APP" "$STAGE/"
  ln -s /Applications "$STAGE/Applications"
  rm -f "$DIST/ft-macos.dmg"
  hdiutil create \
    -volname "ft 文件传输" \
    -srcfolder "$STAGE" \
    -ov -format UDZO \
    "$DIST/ft-macos.dmg"
fi

echo
echo "完成："
echo "  $OUT/ft"
echo "  $APP"
echo "  $DIST/ft-macos.zip"
if [ "$MAKE_DMG" -eq 1 ]; then
  echo "  $DIST/ft-macos.dmg"
fi
echo
if [ "$SIGN_ID" = "-" ]; then
  echo "提示：当前为 ad-hoc 签名。首次从网络下载后如被 Gatekeeper 拦截，可执行"
  echo "  xattr -dr com.apple.quarantine \"$APP\""
  echo "正式对外分发请使用 --sign \"Developer ID Application: ...\" 并完成公证。"
fi
