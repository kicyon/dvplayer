#!/usr/bin/env bash
# 编 macOS 壳，并打成能双击的 .app。
#
# 依赖仓库里现成的东西：
#   core/target/release/libdvplayer_media.dylib   （cargo build -p dvplayer-media --release）
#   prefix/lib/libmpv.2.dylib + libplacebo/libass/ffmpeg 系列
#       （scripts/build-deps-macos.sh；mpv 用 scripts/build-mpv-macos.sh）
#
# 播放器是**进程内 libmpv**（render API + gpu-next render backend，跑 OpenGL），
# 视频画进我们自己的窗口，所以要把 libmpv 和它的依赖一起打进 Contents/Frameworks。
set -euo pipefail
cd "$(dirname "$0")"

ROOT="$(cd ../../.. && pwd)"
CORE_LIB="$ROOT/core/target/release/libdvplayer_media.dylib"
# prefix 可能是软链（worktree 里常软链到主仓库的 prefix 复用依赖）：解析成物理路径，
# 才能和 dylib 内嵌的依赖路径（主仓库绝对路径）匹配上；目录不存在时退回逻辑路径，让后面的检查报友好错误
PREFIX_LIB="$(cd "$ROOT/prefix/lib" 2>/dev/null && pwd -P || printf '%s' "$ROOT/prefix/lib")"
APP="$PWD/build/DV Player.app"
EXE="$APP/Contents/MacOS/DV Player"
FRAMEWORKS="$APP/Contents/Frameworks"

if [[ ! -f "$CORE_LIB" ]]; then
    echo "缺少共享核心：$CORE_LIB" >&2
    echo "先在仓库根跑：cargo build -p dvplayer-media --release" >&2
    exit 1
fi

if [[ ! -f "$PREFIX_LIB/libmpv.2.dylib" ]]; then
    echo "缺少 libmpv：$PREFIX_LIB/libmpv.2.dylib" >&2
    echo "先跑 scripts/build-deps-macos.sh" >&2
    exit 1
fi

# SwiftPM 的 module map 用绝对路径 include 头文件，换机器时要先改这一行。
BRIDGE="Sources/MpvC/include/mpv_bridge.h"
if ! grep -q "\"$ROOT/prefix/include/mpv/client.h\"" "$BRIDGE"; then
    echo "更新 $BRIDGE 里的头文件路径（仓库挪过位置）"
    python3 - "$BRIDGE" "$ROOT" <<'FIX'
import re, sys
path, root = sys.argv[1], sys.argv[2]
text = open(path).read()
text = re.sub(r'#include "[^"]*/prefix/include/mpv/([a-z_]+\.h)"',
              lambda m: f'#include "{root}/prefix/include/mpv/{m.group(1)}"', text)
open(path, "w").write(text)
FIX
fi

CONFIG="${CONFIG:-release}"
swift build -c "$CONFIG"
BIN="$(swift build -c "$CONFIG" --show-bin-path)"

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$FRAMEWORKS" "$APP/Contents/Resources"

cp "$BIN/DvPlayer" "$EXE"
cp Info.plist "$APP/Contents/Info.plist"

# 弹幕（弹弹play）凭据：打包时注入 Info.plist，仓库和 settings.json 里都不放。
# 优先级：环境变量 > 本地密钥文件（默认 ~/.config/dvplayer/danmaku.env，
# 可用 DVPLAYER_DANMAKU_ENV 换路径）。文件格式：
#   DANMAKU_APP_ID=xxx
#   DANMAKU_APP_SECRET=yyy
# 找不到就注入空值：这个包不带弹幕（开发构建就是这样），运行时不联网。
DANMAKU_ENV="${DVPLAYER_DANMAKU_ENV:-$HOME/.config/dvplayer/danmaku.env}"
danmaku_value() {
    local key="$1"
    [[ -f "$DANMAKU_ENV" ]] || { echo ""; return 0; }
    sed -n "s/^[[:space:]]*${key}[[:space:]]*=[[:space:]]*//p" "$DANMAKU_ENV" \
        | head -1 | tr -d '\r' | sed 's/[[:space:]]*$//' || true
}
DANMAKU_APP_ID="${DVPLAYER_DANMAKU_APP_ID:-$(danmaku_value DANMAKU_APP_ID)}"
DANMAKU_APP_SECRET="${DVPLAYER_DANMAKU_APP_SECRET:-$(danmaku_value DANMAKU_APP_SECRET)}"

# Trakt：同样的注入方式，文件格式
#   TRAKT_CLIENT_ID=xxx
#   TRAKT_CLIENT_SECRET=yyy
# 设置页里填的值优先于这里的默认值。
TRAKT_ENV="${DVPLAYER_TRAKT_ENV:-$HOME/.config/dvplayer/trakt.env}"
trakt_value() {
    local key="$1"
    [[ -f "$TRAKT_ENV" ]] || { echo ""; return 0; }
    sed -n "s/^[[:space:]]*${key}[[:space:]]*=[[:space:]]*//p" "$TRAKT_ENV" \
        | head -1 | tr -d '\r' | sed 's/[[:space:]]*$//' || true
}
TRAKT_CLIENT_ID="${DVPLAYER_TRAKT_CLIENT_ID:-$(trakt_value TRAKT_CLIENT_ID)}"
TRAKT_CLIENT_SECRET="${DVPLAYER_TRAKT_CLIENT_SECRET:-$(trakt_value TRAKT_CLIENT_SECRET)}"

python3 - "$APP/Contents/Info.plist" "$DANMAKU_APP_ID" "$DANMAKU_APP_SECRET" \
    "$TRAKT_CLIENT_ID" "$TRAKT_CLIENT_SECRET" <<'PLIST'
import plistlib, sys

path, app_id, secret, trakt_id, trakt_secret = sys.argv[1:6]
with open(path, "rb") as handle:
    info = plistlib.load(handle)
info["DVDanmakuAppId"] = app_id
info["DVDanmakuAppSecret"] = secret
info["DVTraktClientId"] = trakt_id
info["DVTraktClientSecret"] = trakt_secret
with open(path, "wb") as handle:
    plistlib.dump(info, handle)
PLIST
if [[ -n "$DANMAKU_APP_ID" ]]; then
    echo "-- 弹幕凭据：已注入（AppId ${DANMAKU_APP_ID:0:4}…）"
else
    echo "-- 弹幕凭据：没有找到 ${DANMAKU_ENV}，这个包不带弹幕" >&2
fi
if [[ -n "$TRAKT_CLIENT_ID" ]]; then
    echo "-- Trakt 凭据：已注入（Client ${TRAKT_CLIENT_ID:0:4}…）"
else
    echo "-- Trakt 凭据：没有找到 ${TRAKT_ENV}，设置页里可以自己填" >&2
fi
# 应用图标：Dock / Finder 读 Info.plist 的 CFBundleIconFile（AppIcon.icns），
# 由 scripts/make-icon.py 生成。
cp "$ROOT/assets/branding/AppIcon.icns" "$APP/Contents/Resources/"
# 品牌图：侧栏左上角和 Windows 的 exe 图标用同一份位图。
cp "$ROOT/assets/branding/DvPlayer-256.png" "$APP/Contents/Resources/"
cp "$ROOT/assets/branding/plex-library-fallback.png" "$APP/Contents/Resources/"
cp "$ROOT/assets/fonts/DouyinSansBold.ttf" "$APP/Contents/Resources/"
cp "$ROOT/assets/fonts/OFL.txt" "$APP/Contents/Resources/DouyinSans-OFL.txt"
# 封面标题：得意黑（OFL 1.1）。普通 UI 仍用系统字体。
cp "$ROOT/assets/fonts/SmileySans-Oblique.otf" "$APP/Contents/Resources/"
cp "$ROOT/assets/fonts/SmileySans-OFL.txt" "$APP/Contents/Resources/SmileySans-OFL.txt"
# 第三方声明（CoverMaker 布局算法转写实现的 MIT 署名）：MIT 条款要求署名
# 随分发包携带，和两份 OFL 许可证同处 Resources，拷仓库根同一份文件。
cp "$ROOT/THIRD-PARTY-NOTICES.txt" "$APP/Contents/Resources/"

# 服务器图标（飞牛 / Emby / Jellyfin / 本地 / SMB / NFS / WebDAV）：
# 和 Windows 工程里同一份图，scripts/make-source-icons.py 生成。
mkdir -p "$APP/Contents/Resources/sources"
cp "$ROOT/assets/sources/"*.png "$APP/Contents/Resources/sources/"

# 核心 dylib 的 install name 是 cargo 的构建目录，不存在于运行期，
# 拷进包里并统一改成 @rpath 引用。
cp "$CORE_LIB" "$FRAMEWORKS/"
CORE_ID="$(otool -D "$CORE_LIB" | tail -1)"
install_name_tool -id @rpath/libdvplayer_media.dylib \
    "$FRAMEWORKS/libdvplayer_media.dylib"
install_name_tool -change "$CORE_ID" @rpath/libdvplayer_media.dylib \
    "$EXE"

# SwiftPM 会缓存上次链接时的核心路径；cargo 重建后 out/ 的 hash 目录会变，
# 只按当前 ID 改写就对不上，按文件名再兜一次。
while read -r dep; do
    case "$dep" in
        */libdvplayer_media.dylib)
            install_name_tool -change "$dep" @rpath/libdvplayer_media.dylib "$EXE" ;;
    esac
done < <(otool -L "$EXE" | tail -n +2 | awk '{print $1}')

# libmpv 和它的依赖。
# prefix/lib 里只拷真实文件（`libavcodec.63.dylib` 是软链，真实文件带完整版本号）。
for lib in "$PREFIX_LIB"/*.dylib; do
    [[ -L "$lib" ]] && continue
    case "$(basename "$lib")" in
        *.bak-*) continue ;;
    esac
    cp "$lib" "$FRAMEWORKS/"
done

# 其余依赖都来自 prefix/lib——由 scripts/build-deps-macos.sh 从源码编出来、
# 版本和部署目标都钉死：libass 的 fribidi / harfbuzz / fontconfig / freetype /
# libpng，mpv 的 lcms2 / libjpeg-turbo。
#
# 以前这些是从 Homebrew 的 opt/*/lib 直接 cp 的，两个问题会带进发布包：
#   1) Cellar 里的 dylib 常是 444（只读），用户清 quarantine 的
#      `xattr -dr` 会报 Errno 13；
#   2) minos 跟着 Homebrew bottle 的系统走（macos-26 上是 26.0），和
#      Info.plist 声明的 13.0 对不上。
# 现在只认 prefix，缺了就直接失败，绝不回退到 Homebrew。
#
# 依赖是链式的（freetype → libpng，harfbuzz → freetype …）。这里循环扫描
# 包里每个 dylib 的依赖，从 prefix/lib 补齐，直到没有新增。
#
# 两种依赖写法都要处理：
#   1) 绝对路径（prefix/lib/xxx）—— 直接按路径拷；
#   2) @rpath/xxx —— 先拿依赖方自己的 LC_RPATH 去找；找不到再在 prefix 里
#      按真实文件名兜底。
find_lib() {
    local base="$1" stem dir hit
    stem="${base%.dylib}"
    for dir in "$FRAMEWORKS" "$PREFIX_LIB"; do
        [[ -e "$dir/$base" ]] && { echo "$dir/$base"; return 0; }
        # 只有带完整版本号的文件、没有软链时也能命中。
        for hit in "$dir/$stem"*.dylib; do
            [[ -e "$hit" ]] && { echo "$hit"; return 0; }
        done
    done
    return 1
}

missing_dep=0
for round in 1 2 3 4 5 6; do
    added=0
    for file in "$FRAMEWORKS"/*.dylib; do
        # 这个文件自己声明的 rpath 目录（可能有多个）。
        rp_list=$(otool -l "$file" | awk '/LC_RPATH/{f=1;next} f&&/path /{print $2; f=0}')
        while read -r dep; do
            [[ -z "$dep" ]] && continue
            case "$dep" in
                @rpath/*)
                    base="${dep#@rpath/}"
                    found=""
                    while IFS= read -r rp; do
                        [[ -z "$rp" ]] && continue
                        [[ -f "$rp/$base" ]] || continue
                        found="$rp/$base"
                        break
                    done <<< "$rp_list"
                    [[ -z "$found" ]] && found="$(find_lib "$base" || true)"
                    if [[ -z "$found" ]]; then
                        echo "错误：找不到 @rpath 依赖 ${base}（$(basename "$file") 需要）" >&2
                        missing_dep=1
                        continue
                    fi
                    real="$(python3 -c 'import os,sys;print(os.path.realpath(sys.argv[1]))' "$found")"
                    realbase="$(basename "$real")"
                    if [[ ! -f "$FRAMEWORKS/$realbase" ]]; then
                        cp "$real" "$FRAMEWORKS/"
                        echo "  补齐依赖 ${realbase}（@rpath）"
                        added=1
                    fi
                    continue ;;
                @loader_path/*|@executable_path/*|/usr/lib/*|/System/*) continue ;;
                "$PREFIX_LIB"/*) ;;
                *)
                    echo "错误：$(basename "$file") 依赖 ${dep}" >&2
                    echo "      不在 prefix/lib，先重跑 scripts/build-deps-macos.sh（不要用 Homebrew 的库）" >&2
                    missing_dep=1
                    continue ;;
            esac
            [[ -f "$dep" ]] || continue
            real="$(python3 -c 'import os,sys;print(os.path.realpath(sys.argv[1]))' "$dep")"
            realbase="$(basename "$real")"
            if [[ ! -f "$FRAMEWORKS/$realbase" ]]; then
                cp "$real" "$FRAMEWORKS/"
                echo "  补齐依赖 ${realbase}（prefix）"
                added=1
            fi
        done < <(otool -L "$file" | tail -n +2 | awk '{print $1}')
    done
    [[ $added -eq 0 ]] && break
done
if [[ $missing_dep -ne 0 ]]; then
    echo "打包中止：依赖栈不完整，见上面的错误。" >&2
    exit 1
fi

# 依赖名 -> 包里的真实文件名（`libavcodec.63.dylib` -> `libavcodec.63.1.102.dylib`）。
real_name() {
    local base="$1" dir
    for dir in "$FRAMEWORKS" "$PREFIX_LIB"; do
        if [[ -e "$dir/$base" ]]; then
            python3 -c 'import os,sys;print(os.path.basename(os.path.realpath(sys.argv[1])))' \
                "$dir/$base"
            return
        fi
    done
    echo "$base"
}

for file in "$FRAMEWORKS"/*.dylib "$EXE"; do
    install_name_tool -id "@rpath/$(basename "$file")" "$file" 2>/dev/null || true
    install_name_tool -add_rpath "@executable_path/../Frameworks" "$file" 2>/dev/null || true

    while read -r dep; do
        [[ -z "$dep" ]] && continue
        # @rpath 的也要改：包里放的是带完整版本号的文件名
        # （libbrotlicommon.1.2.1.dylib），依赖写的是 libbrotlicommon.1.dylib，
        # 不归一化的话发布包自检会认为缺文件。
        install_name_tool -change "$dep" "@rpath/$(real_name "$(basename "$dep")")" "$file"
    done < <(otool -L "$file" | tail -n +2 | awk '{print $1}' \
             | grep -E "^(@rpath/|$PREFIX_LIB/)" || true)
done

# 发布包自检：改写后所有依赖都应该是 @rpath/xxx 或系统库，@rpath 的目标必须
# 真的在 Frameworks 里。漏一个，到用户机器上就是
#   Library not loaded: @rpath/xxx.dylib
# 而这种错误只在冒烟测试（或用户那边）才暴露，日志里只有一句 dyld 报错。
# 这里提前失败，并指出是谁依赖它。
missing=0
for file in "$FRAMEWORKS"/*.dylib "$EXE"; do
    while read -r dep; do
        [[ -z "$dep" ]] && continue
        case "$dep" in
            @rpath/*)
                base="${dep#@rpath/}"
                if [[ ! -f "$FRAMEWORKS/$base" ]]; then
                    echo "错误：$(basename "$file") 依赖 ${dep}，但 Frameworks 里没有 ${base}" >&2
                    missing=1
                fi
                ;;
            @loader_path/*|@executable_path/*|/usr/lib/*|/System/*) ;;
            *)
                echo "错误：$(basename "$file") 还有没改写的绝对路径依赖：$dep" >&2
                missing=1
                ;;
        esac
    done < <(otool -L "$file" | tail -n +2 | awk '{print $1}')
done
if [[ $missing -ne 0 ]]; then
    echo "打包中止：发布包缺依赖，见上面的错误。" >&2
    exit 1
fi

# 权限归一：包内不能留只读文件。用户绕过 Gatekeeper 时要跑
# `xattr -dr com.apple.quarantine`，而 macOS 修改扩展属性要求文件本身可写
# ——只读的 dylib 会让整条命令报 `[Errno 13] Permission denied`，后面的
# open 也就没执行。依赖栈现在都是自己编的（755），这里仍兜一道底：任何
# 从外面拷进来的文件、或者 `-SkipBuild` 复用的旧 .app 都统一加写权限。
# 签名只认文件内容，不认权限位；在签名前加，签名后不要再动。
chmod -R u+rwX "$APP"
find "$FRAMEWORKS" -type f -name '*.dylib' -exec chmod 755 {} +

# 签名：必须自内向外——先 Frameworks 里的 dylib，再整个 .app。
# 直接 `codesign "DV Player.app"` 会报 `code object is not signed at all`
# （内层 dylib 还没签），以前用 `|| true` 吞掉了，结果成品其实没签。
IDENTITY="${SIGN_IDENTITY:--}"
echo "-- 签名：${IDENTITY}"
codesign --force --sign "$IDENTITY" --options runtime --timestamp=none \
    "$FRAMEWORKS/"*.dylib
codesign --force --sign "$IDENTITY" --options runtime --timestamp=none "$APP"

echo "已生成：$APP"
