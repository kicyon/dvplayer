#!/usr/bin/env bash
# 从源码构建 M0 所需的最小栈：
#   FFmpeg 9.0.2 + libplacebo 7.387.0 + libass 0.17.4 + mpv master（gpu-next render backend）
#   libpng / freetype / fontconfig / fribidi / harfbuzz / lcms2 / libjpeg-turbo
#   （libass 与 mpv 的字体、JPEG、ICC 依赖，版本与 minos 都在脚本里钉死）
#
# 为什么不用 Homebrew：本机是 Intel + macOS 26，Homebrew 已把该配置列为
# Tier 3、不再提供 bottle；而且 Homebrew 的 dylib 是 444 只读、minos 跟着
# bottle 的系统走，直接 cp 进 .app 会同时坏掉「清 quarantine」和「最低系统
# 版本」两件事。这里全部装进项目内的 prefix/，不碰系统目录。
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
PREFIX=${PREFIX:-$ROOT/prefix}
SRC=${SRC:-$ROOT/build/src}
JOBS=${JOBS:-$(sysctl -n hw.ncpu)}
export PATH="$PREFIX/bin:$PATH"
# meson / ninja 可能来自 pip --user（~/.local 或 ~/Library/Python/<ver>/bin），
# 也可能是 brew（/opt/homebrew/bin，已经在 PATH 里）。
# 不写死 Python 版本：开发机是 3.9，CI runner 是 3.12+。
for pybin in "$HOME"/Library/Python/*/bin "$HOME"/.local/bin; do
    [ -d "$pybin" ] && PATH="$pybin:$PATH"
done
export PATH
# 只认 prefix 里的 .pc：Homebrew 的库（fribidi / harfbuzz / fontconfig /
# freetype / jpeg / lcms2）一旦被 pkg-config 看到，就会被 libass / mpv
# 自动链上，最后又变成「依赖从 Homebrew 捡」的老问题。
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig"
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig"

# ---------------------------------------------------------- 最低系统版本
# clang 不给 -mmacosx-version-min 时，链接器按 **SDK 版本**写 minos：在
# macos-15 上编出来是 15.0，在 macos-26 上编出来是 26.0。这样打出来的包
# 只能跑在编译机的系统上，和 App 声明的 13.0 对不上（v0.1.4 就这样发出去
# 过：libav*/libmpv/libplacebo 全是 minos 15.0）。
# 这里统一钉到 13.0，和 Info.plist / Package.swift 对齐。
#
# ffmpeg 的 configure 不读环境变量，下面单独用 --extra-cflags/-ldflags 传；
# meson（libplacebo / mpv）和 autotools（libass）读 CFLAGS / LDFLAGS。
export MACOSX_DEPLOYMENT_TARGET="${MACOSX_DEPLOYMENT_TARGET:-13.0}"
DEPLOY_FLAG="-mmacosx-version-min=$MACOSX_DEPLOYMENT_TARGET"
export CFLAGS="${CFLAGS:+$CFLAGS }$DEPLOY_FLAG"
export CXXFLAGS="${CXXFLAGS:+$CXXFLAGS }$DEPLOY_FLAG"
export OBJCFLAGS="${OBJCFLAGS:+$OBJCFLAGS }$DEPLOY_FLAG"
export LDFLAGS="${LDFLAGS:+$LDFLAGS }$DEPLOY_FLAG"

mkdir -p "$PREFIX" "$SRC"

need() {
  command -v "$1" >/dev/null 2>&1 || {
    echo "missing: $1" >&2
    exit 1
  }
}

need meson
need ninja
need cmake
need clang
need make
need git
need curl

step() { printf '\n== %s ==\n' "$*"; }

# 大件一律用干净 tarball：解出来的目录里记着包名，换版本就重解，
# 避免拿旧源码编出新标记。
ensure_tar() { # name tarball url
  local name=$1 tarball=$2 url=$3
  if [ -d "$SRC/$name" ]; then
    [ "$(cat "$SRC/$name/.tarball" 2>/dev/null)" = "$tarball" ] && return 0
    echo "源码包变了（${tarball}），重新解压 $name" >&2
    rm -rf "$SRC/$name"
  fi
  mkdir -p "$SRC/.dl"
  # -f：404 / 断流不能当成功。否则错误正文会被当成源码包缓存下来，之后
  # 每次都被 `[ -f ]` 命中、跳过下载，改对了 URL 也永远重下不了。
  if [ ! -f "$SRC/.dl/$tarball" ]; then
    curl -fsSL "$url" -o "$SRC/.dl/$tarball" \
      || { rm -f "$SRC/.dl/$tarball"; return 1; }
  fi
  mkdir -p "$SRC/$name"
  if ! tar -xf "$SRC/.dl/$tarball" -C "$SRC/$name" --strip-components=1; then
    rm -rf "$SRC/$name" "$SRC/.dl/$tarball"
    return 1
  fi
  printf '%s' "$tarball" >"$SRC/$name/.tarball"
}

# ---------------------------------------------------------------- FFmpeg 9.0.2
if [ -f "$PREFIX/lib/pkgconfig/libavcodec.pc" ]; then
  step "FFmpeg 已安装，跳过"
else
  step "FFmpeg n9.0.2"
  if [ ! -d "$SRC/ffmpeg" ]; then
    git clone --depth 1 --branch n9.0.2 https://github.com/FFmpeg/FFmpeg.git "$SRC/ffmpeg"
  fi
  cd "$SRC/ffmpeg"
  if [ ! -f config.h ]; then
    ./configure \
      --prefix="$PREFIX" \
      --extra-cflags="$DEPLOY_FLAG" \
      --extra-ldflags="$DEPLOY_FLAG" \
      --disable-autodetect \
      --disable-doc \
      --disable-debug \
      --disable-x86asm \
      --enable-shared \
      --disable-static \
      --enable-videotoolbox \
      --enable-audiotoolbox \
      --enable-securetransport \
      --enable-zlib \
      --enable-encoder=png \
      --enable-decoder=png
  fi
  make -j"$JOBS"
  make install
fi

# 每个库编完写一个 stamp，版本一变就自动重编。必须定义在 lcms2 块之前：
# 调用在定义前的话 dep_fresh / dep_stamp 都是 command not found——if 条件
# 静默走重编分支，编完的 dep_stamp 还会把脚本直接 127 掉。
dep_fresh() { [ "$(cat "$PREFIX/.dep-$1" 2>/dev/null)" = "$2" ]; }
dep_stamp() { printf '%s' "$2" >"$PREFIX/.dep-$1"; }

# lcms2（LittleCMS 2）：libplacebo 的 ICC 分支靠它（-Dlcms=enabled 会硬依赖
# lcms2.pc，缺了直接配置失败），mpv 的 -Dlcms2 用的也是同一份，所以必须编在
# libplacebo 之前。上游 tag 是 `lcms` + 版本号（2.20 → `lcms2.20`，拼成
# `lcms2.2.20` 会 404）。
LCMS2_VER=${LCMS2_VER:-2.20}
if dep_fresh lcms2 "$LCMS2_VER"; then
  step "lcms2 $LCMS2_VER 已安装，跳过"
else
  step "lcms2 $LCMS2_VER"
  # URL 的 tag 跟着 $LCMS2_VER 拼：覆盖版本时拿对应源码包，不拿旧 tag 充数
  # （ensure_tar 的包名 / .tarball 记录也带版本，会同步重下重解）。
  ensure_tar lcms2 "lcms2-$LCMS2_VER.tar.gz" \
    "https://github.com/mm2/Little-CMS/archive/refs/tags/lcms${LCMS2_VER}.tar.gz"
  rm -rf "$SRC/lcms2/_build"
  cmake -S "$SRC/lcms2" -B "$SRC/lcms2/_build" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_OSX_DEPLOYMENT_TARGET="$MACOSX_DEPLOYMENT_TARGET" \
    -DBUILD_SHARED_LIBS=ON \
    -DLCMS2_BUILD_UTILS=OFF
  cmake --build "$SRC/lcms2/_build" --parallel "$JOBS"
  cmake --install "$SRC/lcms2/_build"
  dep_stamp lcms2 "$LCMS2_VER"
fi

# ------------------------------------------------------------ libplacebo 7.387
# 守卫不能只看 .pc 在不在：老 prefix 是 -Dlcms=disabled 编的，.pc 也在，照旧
# 跳过就让新的 -Dlcms=enabled 不生效，运行期每次播放照旧刷「libplacebo
# compiled without LittleCMS 2 support!」。对齐 Android 端（stamp 带开关 +
# verify() 查 PL_HAVE_LCMS）：再核 config.h 里的 PL_HAVE_LCMS，不满足就当
# 没装、走重编。-Dlcms=enabled 硬依赖 lcms2.pc（上面已编进 prefix），重编
# 不会再静默降级。
if [ -f "$PREFIX/lib/pkgconfig/libplacebo.pc" ] \
  && grep -q '^#define PL_HAVE_LCMS 1' "$PREFIX/include/libplacebo/config.h" 2>/dev/null; then
  step "libplacebo 已安装（lcms 已开），跳过"
else
  step "libplacebo v7.387.0"
  if [ ! -d "$SRC/libplacebo" ]; then
    git clone --depth 1 --branch v7.387.0 https://code.videolan.org/videolan/libplacebo.git "$SRC/libplacebo"
  fi
  # libplacebo 有 6 个子模块，我们的配置需要这 5 个：
  #   fast_float / jinja / markupsafe —— shader 模板与数值解析
  #   glad                            —— OpenGL 函数加载（render API 走 GL）
  #   Vulkan-Headers                  —— 即使后端 disabled 也要：
  #                                      vulkan_stubs.c 会 include libplacebo/vulkan.h，
  #                                      后者无条件 include <vulkan/vulkan.h>。
  #                                      （别被 `-Dvulkan=disabled` 误导，删了头文件编不过。）
  # 只有 demos 用的 nuklear 可以不拉（demos=false）。
  git -C "$SRC/libplacebo" submodule update --init \
      3rdparty/fast_float 3rdparty/jinja 3rdparty/markupsafe 3rdparty/glad \
      3rdparty/Vulkan-Headers
  rm -rf "$SRC/libplacebo/_build"
  meson setup "$SRC/libplacebo/_build" "$SRC/libplacebo" \
    --prefix="$PREFIX" \
    --buildtype=release \
    -Dvulkan=disabled \
    -Dd3d11=disabled \
    -Dglslang=disabled \
    -Dshaderc=disabled \
    -Dlcms=enabled \
    -Ddemos=false \
    -Dtests=false
  # lcms 必须开：编掉了 libplacebo 的 ICC 分支，运行期每次播放都打 ERROR
  # 「libplacebo compiled without LittleCMS 2 support!」（mpv gpu-next 经
  # update_icc_opts 必调一次 pl_icc_update），内嵌 ICC 的视频也被静默忽略。
  # lcms2 在上面已编进 prefix（mpv 的 -Dlcms2 用同一份），这里直接复用。
  meson compile -C "$SRC/libplacebo/_build"
  meson install -C "$SRC/libplacebo/_build"
fi

# ------------------------------------- 字体 / 图像依赖（源码编、版本钉死）
# libass 以前用 Homebrew 的 fribidi / harfbuzz / fontconfig / freetype，
# mpv 用 Homebrew 的 jpeg / lcms2。Homebrew 的 bottle 有两个属性会原样
# 带进发布包：
#   - Cellar 里的 dylib 常是 444（只读），cp 进 .app 后用户清 quarantine
#     的 `xattr -dr` 会报 Errno 13；
#   - minos 跟着 bottle 编在哪个系统走（macos-26 上就是 26.0），和
#     Info.plist 声明的 13.0 对不上，macOS 13–25 上直接加载失败。
# 这里全部从源码编进 prefix/：版本写在下面，部署目标跟着
# MACOSX_DEPLOYMENT_TARGET。gperf 是 fontconfig 生成 fcobjshash.h 用的，
# macOS 自带 /usr/bin/gperf。
LIBPNG_VER=1.6.51
FREETYPE_VER=2.15.0
FONTCONFIG_VER=2.17.1
FRIBIDI_VER=1.0.18
HARFBUZZ_VER=15.2.0
JPEGTURBO_VER=3.2.1
MEDIA_LIBS_FP="png=${LIBPNG_VER} freetype=${FREETYPE_VER} fontconfig=${FONTCONFIG_VER} fribidi=${FRIBIDI_VER} harfbuzz=${HARFBUZZ_VER} lcms2=${LCMS2_VER} jpeg-turbo=${JPEGTURBO_VER}"
# （lcms2 的版本定义和构建块挪到了 libplacebo 之前：libplacebo -Dlcms=enabled
#  硬依赖 lcms2.pc；MEDIA_LIBS_FP 里的 ${LCMS2_VER} 用的就是上面那份。
#  dep_fresh / dep_stamp 的定义也随之上移到了 lcms2 块之前。）

if dep_fresh libpng "$LIBPNG_VER"; then
  step "libpng $LIBPNG_VER 已安装，跳过"
else
  step "libpng $LIBPNG_VER"
  ensure_tar libpng "libpng-$LIBPNG_VER.tar.gz" \
    "https://github.com/pnggroup/libpng/archive/refs/tags/v$LIBPNG_VER.tar.gz"
  rm -rf "$SRC/libpng/_build"
  cmake -S "$SRC/libpng" -B "$SRC/libpng/_build" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_OSX_DEPLOYMENT_TARGET="$MACOSX_DEPLOYMENT_TARGET" \
    -DPNG_SHARED=ON -DPNG_STATIC=OFF -DPNG_FRAMEWORK=OFF -DPNG_TESTS=OFF -DPNG_TOOLS=OFF
  cmake --build "$SRC/libpng/_build" --parallel "$JOBS"
  cmake --install "$SRC/libpng/_build"
  # libpng.pc 带 `Requires.private: zlib`。pkg-config 即使不是 --static 也会
  # 解析它，而 macOS 没有 zlib.pc，freetype 就会判定 libpng 找不到，退回
  # CMake 的 FindPNG，最后链上 /usr/local 里 Homebrew 的 libpng。共享库不
  # 需要这个私有依赖，去掉即可（静态库我们本来就不装）。
  # libpng.pc 可能是指向 libpng16.pc 的软链，sed -i 在软链上会失败。
  for pc in libpng.pc libpng16.pc; do
    f="$PREFIX/lib/pkgconfig/$pc"
    [ -e "$f" ] && python3 - "$f" <<'PC'
import pathlib, sys
p = pathlib.Path(sys.argv[1]).resolve()
lines = [l for l in p.read_text().splitlines()
         if not l.startswith("Requires.private: zlib")]
p.write_text("\n".join(lines) + "\n")
PC
  done
  dep_stamp libpng "$LIBPNG_VER"
fi

if dep_fresh freetype "$FREETYPE_VER"; then
  step "freetype $FREETYPE_VER 已安装，跳过"
else
  step "freetype $FREETYPE_VER"
  ensure_tar freetype "freetype-$FREETYPE_VER.tar.gz" \
    "https://github.com/freetype/freetype/archive/refs/tags/VER-${FREETYPE_VER//./-}.tar.gz"
  rm -rf "$SRC/freetype/_build"
  meson setup "$SRC/freetype/_build" "$SRC/freetype" \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Dbrotli=disabled \
    -Dbzip2=enabled \
    -Dharfbuzz=disabled \
    -Dpng=enabled \
    -Dzlib=system \
    -Dtests=disabled
  meson compile -C "$SRC/freetype/_build"
  meson install -C "$SRC/freetype/_build"
  dep_stamp freetype "$FREETYPE_VER"
fi

if dep_fresh fontconfig "$FONTCONFIG_VER"; then
  step "fontconfig $FONTCONFIG_VER 已安装，跳过"
else
  step "fontconfig $FONTCONFIG_VER"
  ensure_tar fontconfig "fontconfig-$FONTCONFIG_VER.tar.gz" \
    "https://github.com/fontconfig/fontconfig/archive/refs/tags/$FONTCONFIG_VER.tar.gz"
  rm -rf "$SRC/fontconfig/_build"
  meson setup "$SRC/fontconfig/_build" "$SRC/fontconfig" \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Ddoc=disabled \
    -Dnls=disabled \
    -Dtests=disabled \
    -Dtools=disabled \
    -Dcache-build=disabled \
    -Diconv=disabled \
    -Dxml-backend=expat
  meson compile -C "$SRC/fontconfig/_build"
  meson install -C "$SRC/fontconfig/_build"
  dep_stamp fontconfig "$FONTCONFIG_VER"
fi

if dep_fresh fribidi "$FRIBIDI_VER"; then
  step "fribidi $FRIBIDI_VER 已安装，跳过"
else
  step "fribidi $FRIBIDI_VER"
  ensure_tar fribidi "fribidi-$FRIBIDI_VER.tar.gz" \
    "https://github.com/fribidi/fribidi/archive/refs/tags/v$FRIBIDI_VER.tar.gz"
  rm -rf "$SRC/fribidi/_build"
  meson setup "$SRC/fribidi/_build" "$SRC/fribidi" \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Ddocs=false \
    -Dbin=false \
    -Dtests=false
  meson compile -C "$SRC/fribidi/_build"
  meson install -C "$SRC/fribidi/_build"
  dep_stamp fribidi "$FRIBIDI_VER"
fi

if dep_fresh harfbuzz "$HARFBUZZ_VER"; then
  step "harfbuzz $HARFBUZZ_VER 已安装，跳过"
else
  step "harfbuzz $HARFBUZZ_VER"
  ensure_tar harfbuzz "harfbuzz-$HARFBUZZ_VER.tar.xz" \
    "https://github.com/harfbuzz/harfbuzz/releases/download/$HARFBUZZ_VER/harfbuzz-$HARFBUZZ_VER.tar.xz"
  rm -rf "$SRC/harfbuzz/_build"
  # glib / graphite2 / icu / cairo 全关：libass 只用 harfbuzz 的 shaping，
  # 开着会白带 libglib / libpcre2 / libintl / libgraphite2 四五个库。
  meson setup "$SRC/harfbuzz/_build" "$SRC/harfbuzz" \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Dglib=disabled \
    -Dgobject=disabled \
    -Dcairo=disabled \
    -Dchafa=disabled \
    -Dpng=disabled \
    -Dzlib=disabled \
    -Dicu=disabled \
    -Dgraphite2=disabled \
    -Dfreetype=enabled \
    -Dfontations=disabled \
    -Dcoretext=disabled \
    -Dtests=disabled \
    -Ddocs=disabled \
    -Dutilities=disabled \
    -Dintrospection=disabled \
    -Draster=disabled \
    -Dvector=disabled \
    -Dgpu=disabled \
    -Dsubset=disabled
  meson compile -C "$SRC/harfbuzz/_build"
  meson install -C "$SRC/harfbuzz/_build"
  dep_stamp harfbuzz "$HARFBUZZ_VER"
fi

if dep_fresh libjpeg-turbo "$JPEGTURBO_VER"; then
  step "libjpeg-turbo $JPEGTURBO_VER 已安装，跳过"
else
  step "libjpeg-turbo $JPEGTURBO_VER"
  ensure_tar libjpeg-turbo "libjpeg-turbo-$JPEGTURBO_VER.tar.gz" \
    "https://github.com/libjpeg-turbo/libjpeg-turbo/archive/refs/tags/$JPEGTURBO_VER.tar.gz"
  rm -rf "$SRC/libjpeg-turbo/_build"
  # WITH_JPEG8：soname 还是 libjpeg.8（和以前的包一致，mpv 只管链接）。
  cmake -S "$SRC/libjpeg-turbo" -B "$SRC/libjpeg-turbo/_build" \
    -DCMAKE_INSTALL_PREFIX="$PREFIX" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_OSX_DEPLOYMENT_TARGET="$MACOSX_DEPLOYMENT_TARGET" \
    -DENABLE_SHARED=ON \
    -DENABLE_STATIC=OFF \
    -DWITH_TURBOJPEG=OFF \
    -DWITH_JPEG8=ON \
    -DWITH_TOOLS=OFF
  cmake --build "$SRC/libjpeg-turbo/_build" --parallel "$JOBS"
  cmake --install "$SRC/libjpeg-turbo/_build"
  dep_stamp libjpeg-turbo "$JPEGTURBO_VER"
fi

# libass / mpv 链的是上面这些库，版本一变就要重编。
printf '%s' "$MEDIA_LIBS_FP" >"$PREFIX/.stamp-media"

# ------------------------------------------------------------------ libass 0.17
if [ -f "$PREFIX/lib/pkgconfig/libass.pc" ] \
  && [ "$(cat "$PREFIX/.stamp-media" 2>/dev/null)" = "$MEDIA_LIBS_FP" ] \
  && [ "$(cat "$PREFIX/.stamp-libass" 2>/dev/null)" = "$MEDIA_LIBS_FP" ]; then
  step "libass 已安装，跳过"
else
  step "libass 0.17.4"
  if [ ! -d "$SRC/libass-0.17.4" ]; then
    curl -sSL https://github.com/libass/libass/releases/download/0.17.4/libass-0.17.4.tar.xz \
      | tar -xJ -C "$SRC"
  fi
  cd "$SRC/libass-0.17.4"
  ./configure --prefix="$PREFIX" --disable-static --disable-asm
  # 必须 make clean：源码目录里可能还留着上次链接的 .libs/libass*.dylib，
  # make 看时间戳会直接跳过重新链接，结果依赖还是旧的 Homebrew 路径。
  make clean
  make -j"$JOBS"
  make install
  printf '%s' "$MEDIA_LIBS_FP" >"$PREFIX/.stamp-libass"
fi

# --------------------------------------------------- libudfread / libbluray
# 原盘（ISO）的 UDF 读取和 HDMV 菜单导航都由 libbluray 提供；
# mpv 用 `--disc-menu` + `discnav` 驱动盘里自带的菜单（见 docs/BLU-RAY.md §5.4）。
# 不编 BD-J（要 JVM + jar），-Dbdj_jar=disabled；BD-J 盘 mpv 会自己回退到
# 直接播正片。libbluray 的元数据 / 字体全关，只留 ISO 读取和 HDMV 导航。
LIBUDFREAD_VER=1.2.0
LIBBLURAY_VER=1.5.0
if [ -f "$PREFIX/lib/pkgconfig/libbluray.pc" ]; then
  step "libbluray 已安装，跳过"
else
  step "libudfread $LIBUDFREAD_VER"
  ensure_tar libudfread "libudfread-${LIBUDFREAD_VER}.tar.xz" \
    "https://download.videolan.org/pub/videolan/libudfread/libudfread-${LIBUDFREAD_VER}.tar.xz"
  rm -rf "$SRC/libudfread/_build"
  meson setup "$SRC/libudfread/_build" "$SRC/libudfread" \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared
  meson compile -C "$SRC/libudfread/_build"
  meson install -C "$SRC/libudfread/_build"

  step "libbluray $LIBBLURAY_VER"
  ensure_tar libbluray "libbluray-${LIBBLURAY_VER}.tar.xz" \
    "https://download.videolan.org/pub/videolan/libbluray/${LIBBLURAY_VER}/libbluray-${LIBBLURAY_VER}.tar.xz"
  rm -rf "$SRC/libbluray/_build"
  meson setup "$SRC/libbluray/_build" "$SRC/libbluray" \
    --prefix="$PREFIX" \
    --buildtype=release \
    --default-library=shared \
    -Dbdj_jar=disabled \
    -Dlibxml2=disabled \
    -Dfreetype=disabled \
    -Dfontconfig=disabled \
    -Denable_tools=false \
    -Denable_examples=false \
    -Denable_docs=false
  meson compile -C "$SRC/libbluray/_build"
  meson install -C "$SRC/libbluray/_build"
fi

# ------------------------------------------------------------------ mpv
# 必须是 2026-11-22 之后的 master：render API 从那时起才有 gpu-next 后端
# （`ad9d850` add gpu-next render backend / `eb565a2` add renderer selection）。
# 没有它，render API 只能用 legacy `gpu`，Dolby Vision P5 会把 IPT 当 YCbCr 解，
# 画面发紫（framebuffer 实测 meanDiff 30–54）。
MPV_COMMIT=${MPV_COMMIT:-1eb941f}
MPV_STAMP="$PREFIX/lib/libmpv.2.dylib"
# `.mpv-disc-menu` 记着「这份 mpv 是带 libbluray 编的」。老 prefix 里已经有
# mpv 但没开 libbluray 时（v0.1.6 之前的包），这里必须重编，否则 `--disc-menu`
# 和 `discnav` 都不存在，原盘只能直接播正片。
if [ -f "$MPV_STAMP" ] \
  && [ "$(cat "$PREFIX/.mpv-commit" 2>/dev/null)" = "$MPV_COMMIT" ] \
  && [ "$(cat "$PREFIX/.mpv-disc-menu" 2>/dev/null)" = "1" ] \
  && [ "$(cat "$PREFIX/.stamp-mpv-media" 2>/dev/null)" = "$MEDIA_LIBS_FP" ]; then
  step "mpv 已安装（${MPV_COMMIT}），跳过"
else
  step "mpv $MPV_COMMIT"
  if [ ! -d "$SRC/mpv" ]; then
    git clone https://github.com/mpv-player/mpv.git "$SRC/mpv"
  fi
  git -C "$SRC/mpv" fetch --depth 200 origin master
  git -C "$SRC/mpv" checkout --force "$MPV_COMMIT"

  # 以前这里要打一个 macOS 补丁（把 view.swift 的 MetalLayer 换成 CAMetalLayer
  # 并补 import QuartzCore）。上游已经自己改成 CAMetalLayer 了，补丁从 2026-11
  # 起打不上，也不需要——metal_layer.swift 里的 MetalLayer 子类只在
  # -Dmetal=enabled 时进编译，我们编的是只开 OpenGL 的 render API，
  # view.swift 只需要 Cocoa（它转发 QuartzCore），CAMetalLayer 直接可用。
  # 见 patches/mpv/README.md。

  # libjpeg-turbo 的 cmake install 会留下 libjpeg.dylib 通用名软链，脚本末尾
  # 的 ImageIO 插件雷区清理会把它删掉；mpv 经 pkg-config 以 -ljpeg 链接，
  # 重编前若缺这条软链要先补回（只有链接期需要，运行期没人按它找库）。
  if [ ! -e "$PREFIX/lib/libjpeg.dylib" ] && [ -e "$PREFIX/lib/libjpeg.8.dylib" ]; then
    ln -s libjpeg.8.dylib "$PREFIX/lib/libjpeg.dylib"
  fi

  rm -rf "$SRC/mpv/_build"
  meson setup "$SRC/mpv/_build" "$SRC/mpv" \
    --prefix="$PREFIX" \
    --buildtype=release \
    -Dgpl=false \
    -Dlibmpv=true \
    -Djpeg=enabled \
    -Dlcms2=enabled \
    -Dlibarchive=disabled \
    -Dcaca=disabled \
    -Ddrm=disabled \
    -Dgl=enabled \
    -Dlibbluray=enabled \
    -Dvulkan=disabled \
    -Djavascript=disabled \
    -Dlua=disabled \
    -Dcplugins=disabled \
    -Dalsa=disabled \
    -Dpulse=disabled \
    -Djack=disabled \
    -Dpipewire=disabled \
    -Duchardet=disabled \
    -Dzimg=disabled \
    -Dvapoursynth=disabled \
    -Drubberband=disabled
  meson compile -C "$SRC/mpv/_build"
  meson install -C "$SRC/mpv/_build"
  # mpv 可执行文件补一条 prefix/lib 的 rpath：lcms2 / jpeg 的 install name 是
  # @rpath，没有它就只能靠 DYLD_LIBRARY_PATH 跑；而 DYLD_LIBRARY_PATH 会把
  # 自带的 libpng 塞进 ImageIO 的搜索路径，macOS 26 上解码图标直接崩。
  install_name_tool -add_rpath "$PREFIX/lib" "$PREFIX/bin/mpv" 2>/dev/null || true
  echo "$MPV_COMMIT" > "$PREFIX/.mpv-commit"
  echo 1 > "$PREFIX/.mpv-disc-menu"
  printf '%s' "$MEDIA_LIBS_FP" >"$PREFIX/.stamp-mpv-media"
fi

# ImageIO 插件劫持雷区：dyld 解析 ImageIO 私有插件（libPng.dylib /
# libJPEG.dylib 等）时会先搜 DYLD_LIBRARY_PATH / DYLD_FRAMEWORK_PATH 指向的
# 目录，而 APFS 大小写不敏感——prefix/lib 里 libpng / libjpeg-turbo 的
# cmake install 留下的通用名软链（libpng.dylib / libjpeg.dylib）会被当成
# ImageIO 插件加载（dyld 日志：dylib-from-disk-to-override-cache），缺插件
# 符号的调用点被 dyld 补丁成 0xBAD4007，首次 PNG 编解码即 SIGSEGV。
# 运行期没有任何库按这些通用名找依赖（都用 @rpath/libpng16.16.dylib /
# @rpath/libjpeg.8.3.2.dylib 这类版本名），链接期需要 libjpeg.dylib 的
# mpv 构建段会自行补回，这里统一清掉。
for name in libpng.dylib libjpeg.dylib libtiff.dylib libgif.dylib libjp2.dylib libradiance.dylib; do
  rm -f "$PREFIX/lib/$name"
done

step "done"
"$PREFIX/bin/mpv" --version | head -4
