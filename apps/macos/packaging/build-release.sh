#!/usr/bin/env bash
# 打 macOS 发布产物：
#   - DMG 安装镜像   out/release/DvPlayer-<version>-macos-<arch>.dmg
#   - 便携 zip       out/release/DvPlayer-<version>-macos-<arch>.zip
#
# 两个产物用的是同一个 build.sh 编出来的 .app（内含 libmpv 与全部依赖）。
#
# 版本号以 Info.plist 的 CFBundleShortVersionString 为准，发布时和
# core/Cargo.toml、apps/windows/DvPlayer/DvPlayer.csproj 一起改。
#
# 用法：
#   apps/macos/packaging/build-release.sh              # 编译 + 打包
#   apps/macos/packaging/build-release.sh -SkipBuild   # 复用现有 .app
#   apps/macos/packaging/build-release.sh -SkipDmg     # 只出 zip
#   apps/macos/packaging/build-release.sh -Version 0.1.5   # 覆盖版本号（只影响产物名）
#
# 签名：默认 ad-hoc（codesign --sign -，不带 hardened runtime）。没有公证证书，
# 别人首次打开要按 docs/INSTALL-MACOS.md 放行。
# 有开发者证书时用 SIGN_IDENTITY="Developer ID Application: xxx" 指定，
# 再配公证凭据（APPLE_API_KEY_P8/ID/ISSUER 或 APPLE_APP_SPECIFIC_PASSWORD），
# 脚本会签 dmg 并提交 notarytool 公证、staple 票据（逻辑在 macos-sign.sh）。
set -euo pipefail

cd "$(dirname "$0")"
APPDIR="$(cd .. && pwd)"          # apps/macos
ROOT="$(cd ../../.. && pwd)"
APP="$APPDIR/DvPlayer/build/DV Player.app"
PLIST="$APPDIR/DvPlayer/Info.plist"

SKIP_BUILD=0
SKIP_DMG=0
SKIP_ZIP=0
VERSION=""
OUT_DIR=""

while [[ $# -gt 0 ]]; do
    case "$1" in
        -SkipBuild) SKIP_BUILD=1; shift ;;
        -SkipDmg)   SKIP_DMG=1; shift ;;
        -SkipZip)   SKIP_ZIP=1; shift ;;
        -Version)   VERSION="$2"; shift 2 ;;
        -OutputDir) OUT_DIR="$2"; shift 2 ;;
        -h|--help)  sed -n '2,22p' "$0"; exit 0 ;;
        *) echo "未知参数：$1" >&2; exit 1 ;;
    esac
done

if [[ -z "$VERSION" ]]; then
    VERSION="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$PLIST")"
fi
ARCH="$(uname -m)"
OUT="${OUT_DIR:-$ROOT/out/release}"
mkdir -p "$OUT"

echo "== DVPlayer macOS release $VERSION ($ARCH) =="

# —— 1. 编译 ——
if [[ $SKIP_BUILD -eq 0 ]]; then
    "$APPDIR/DvPlayer/build.sh"
fi
if [[ ! -d "$APP" ]]; then
    echo "缺少 ${APP}，先跑 build.sh" >&2
    exit 1
fi

# 版本号写进包里的 Info.plist，别让产物名和包内版本对不上。
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $VERSION" \
    "$APP/Contents/Info.plist" 2>/dev/null \
    || /usr/libexec/PlistBuddy -c "Add :CFBundleShortVersionString string $VERSION" \
        "$APP/Contents/Info.plist"

# 权限归一（`-SkipBuild` 复用旧 .app 时也要兜一次）：只读的 Homebrew dylib
# 会让用户清 quarantine 的 `xattr -dr` 报 Errno 13。必须放在签名前。
chmod -R u+rwX "$APP"
find "$APP/Contents/Frameworks" -type f -name '*.dylib' -exec chmod 755 {} +

# —— 2. 签名 ——
# 必须在打包前：build.sh 已经签过一遍（dylib + .app），这里重签是因为
# 上面刚改了 Info.plist 的版本号，签名要覆盖最终内容。ad-hoc / Developer ID
# 的差异由 macos-sign.sh 统一处理。
SIGN_TOOL="$APPDIR/packaging/macos-sign.sh"
"$SIGN_TOOL" sign-app "$APP"

# —— 3. 打包 ——
BASE="DvPlayer-$VERSION-macos-$ARCH"

# 两个产物都要一份叫「DV Player.app」的拷贝（和 Finder / Dock 显示名一致），
# 统一在退出时清掉。
STAGES=()
# `"${STAGES[@]:-}"` 在 macOS 自带的 bash 3.2 上会被当成**一个字面词**展开，
# 而 EXIT trap 的返回码会盖掉脚本末尾的 `exit 0`，整个打包步骤就变成失败
# （产物其实已经生成好了）。用 `${STAGES[@]+"${STAGES[@]}"}`：bash 3.2 与
# 5.x 都正确，数组为空时也不触发 set -u；结尾再 return 0 兜底。
cleanup() {
    local d
    for d in ${STAGES[@]+"${STAGES[@]}"}; do
        [[ -n "$d" ]] && rm -rf "$d"
    done
    return 0
}
trap cleanup EXIT

stage_app() {
    local dir
    dir="$(mktemp -d "${TMPDIR:-/tmp}/dvplayer-stage.XXXXXX")"
    STAGES+=("$dir")
    ditto "$APP" "$dir/DV Player.app"
    printf '%s' "$dir"
}

# DMG：.app + 指向 /Applications 的软链，拖进去就是安装。
# 先建 DMG，因为公证是整份 dmg 提交一次（里面的 .app 一并审核），
# Accepted 后再 staple：dmg 本身，以及原始 $APP（zip 里那份）和
# DMG 目录里的那份 .app。两份 .app 都带票据，放在哪都能离线打开。
if [[ $SKIP_DMG -eq 0 ]]; then
    DMG="$OUT/$BASE.dmg"
    echo "-- dmg → $DMG"
    DDIR="$(stage_app)"
    ln -s /Applications "$DDIR/Applications"

    rm -f "$DMG"
    hdiutil create -quiet -volname "DV Player $VERSION" \
        -srcfolder "$DDIR" -ov -format UDZO "$DMG"

    # 配了 Developer ID 时给 dmg 本身签名（可公证的前提）。
    "$SIGN_TOOL" sign-dmg "$DMG"

    # 公证并钉票：staple 目标 = dmg、原始 $APP（给 zip 用）、DMG 内的 .app。
    "$SIGN_TOOL" notarize "$DMG" "$APP" "$DDIR/DV Player.app"
fi

# zip：`ditto` 才能保住符号链接、扩展属性和代码签名（zip 命令会破坏签名）。
if [[ $SKIP_ZIP -eq 0 ]]; then
    # 只出 zip（-SkipDmg）时没提交过 dmg，单独公证 $APP 并钉票。
    if [[ $SKIP_DMG -ne 0 ]]; then
        "$SIGN_TOOL" notarize-app "$APP" "$APP"
    fi
    ZIP="$OUT/$BASE.zip"
    rm -f "$ZIP"
    echo "-- zip → $ZIP"
    ZDIR="$(stage_app)"
    # 此时 $APP 已经钉好公证票据（若配置了证书），ditto 连同 _CodeSignature
    # 一起复制进 ZDIR 的 .app，zip 解出来的 app 离线也能通过 Gatekeeper。
    ditto -c -k --sequesterRsrc --keepParent "$ZDIR/DV Player.app" "$ZIP"
fi

echo
echo "完成："
[[ $SKIP_ZIP -eq 0 ]] && ls -lh "$OUT/$BASE.zip"
[[ $SKIP_DMG -eq 0 ]] && ls -lh "$OUT/$BASE.dmg"
exit 0
