#!/usr/bin/env bash
# 构建 Media3 FFmpeg 音频解码扩展的 FFmpeg 静态库（只出音频解码器）。
#
# 用途：给 `:player-media3-ffmpeg` 的 JNI 包装（ffmpeg_jni.cc）链接，产出
#       libavcodec.a / libavutil.a / libswresample.a 到
#       apps/android/player-media3-ffmpeg/src/main/jni/ffmpeg/android-libs/<abi>/
#       （不进仓库；CMakeLists.txt 按 ABI 从这里取）。
#
# 为什么要它：Rockchip 盒子（SY900Pro / RK3528）的 media_codecs_google_audio.xml
# 没有 AC3 / EAC3 / DTS / TrueHD 解码器，HDMI Decode 又不给直通，Media3 播
# 这类音轨没声。飞牛 TV 的答案是自带 FFmpeg 软解；这里给 Media3 补齐同一块。
# 只编音频解码（不编视频/编码器/封装器），体积小、不碰视频硬解路径。
#
# 用法（Linux / macOS，CI 的 .github/workflows/android.yml 里跑）：
#   scripts/android/build-ffmpeg-audio.sh                  # arm64 + armeabi-v7a
#   ABIS=arm64-v8a scripts/android/build-ffmpeg-audio.sh   # 只出一个架构
#   scripts/android/build-ffmpeg-audio.sh --stage          # 顺带拷到模块目录（android-libs + include）
#   scripts/android/build-ffmpeg-audio.sh --clean          # 清掉源码与产物重来
#
# 依赖：ANDROID_NDK_HOME（默认 $ANDROID_HOME/ndk/28.2.13676358）、curl、tar、make。
# Windows 上请用 WSL / Git Bash（需要 make）；本机开发在 CI 上编（用户选定方案）。
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=env.sh
source "$ROOT/scripts/android/env.sh"

FFMPEG_VERSION=${FFMPEG_VERSION:-6.0}
# Media3 decoder_ffmpeg README 推荐的 release/6.0；拉 tag 源码包（不走 git，省 clone）。
FFMPEG_URL=${FFMPEG_URL:-https://github.com/FFmpeg/FFmpeg/archive/refs/heads/release/$FFMPEG_VERSION.tar.gz}
WORK=${WORK:-$ROOT/build/android-ffmpeg}
MODULE_DIR="$ROOT/apps/android/player-media3-ffmpeg"
DST="$MODULE_DIR/src/main/jni/ffmpeg"
API=${API:-21}
ABIS=${ABIS:-arm64-v8a armeabi-v7a}
JOBS=${JOBS:-$( (sysctl -n hw.ncpu 2>/dev/null || nproc 2>/dev/null || echo 4) )}
# 只这些音频解码器（FfmpegLibrary.getCodecName 里音频那侧的并集；AC3 是这次的主角）。
# 不编 vorbis/flac 等原生 MediaCodec 已覆盖的，省体积；要加用逗号分隔的 list 覆盖。
DECODERS=${FFMPEG_AUDIO_DECODERS:-ac3,eac3,dca,mlp,truehd,alac,mp3,amrnb,amrwb,pcm_mulaw,pcm_alaw}

clean=0
stage=0
while [ $# -gt 0 ]; do
    case "$1" in
        --clean) clean=1 ;;
        --stage) stage=1 ;;
        -h | --help)
            sed -n '2,21p' "$0"
            exit 0
            ;;
        *) echo "未知参数：$1" >&2; exit 2 ;;
    esac
    shift
done

if [ "$clean" -eq 1 ]; then
    rm -rf "$WORK" "$DST"
fi

# ---------------------------------------------------------------- 工具链
case "$(uname -s)" in
    Darwin) HOST_TAG=darwin-x86_64 ;;
    Linux) HOST_TAG=linux-x86_64 ;;
    *) echo "!! 不支持的宿主系统：$(uname -s)（只做 macOS / Linux；Windows 用 WSL）" >&2; exit 1 ;;
esac
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
[ -d "$TOOLCHAIN/bin" ] || {
    echo "!! 找不到 NDK 工具链：$TOOLCHAIN/bin（ANDROID_NDK_HOME=$ANDROID_NDK_HOME）" >&2
    exit 1
}

# ---------------------------------------------------------------- 源码
SRC=$WORK/src/ffmpeg
DL=$WORK/dl
mkdir -p "$WORK/src" "$DL"
if [ ! -f "$SRC/configure" ]; then
    tarball="ffmpeg-$FFMPEG_VERSION.tar.gz"
    url=$FFMPEG_URL
    case "$url" in
        https://github.com/*)
            if [ -n "${DVPLAYER_GH_PROXY:-}" ]; then
                url="${DVPLAYER_GH_PROXY%/}/$url"
            fi
            ;;
    esac
    download() {
        echo "==> 下载 $tarball"
        curl -L --fail --retry 5 --retry-delay 2 --retry-all-errors -sS -o "$DL/$tarball" "$url"
    }
    [ -f "$DL/$tarball" ] || download
    # 残包（上次被中断）会解压失败：删掉重下一次。
    if ! tar -tzf "$DL/$tarball" >/dev/null 2>&1; then
        echo "!! 源码包损坏，重新下载：$DL/$tarball" >&2
        rm -f "$DL/$tarball"
        download
    fi
    rm -rf "$SRC"
    mkdir -p "$SRC"
    tar -xf "$DL/$tarball" -C "$SRC" --strip-components=1
fi
[ -f "$SRC/configure" ] || { echo "!! FFmpeg 源码解压后没有 configure：$SRC" >&2; exit 1; }

# ---------------------------------------------------------------- 编
for abi in $ABIS; do
    case "$abi" in
        arm64-v8a)
            ARCH=aarch64
            CPU=armv8-a
            PREFIX_TRIPLE=aarch64-linux-android
            EXTRA_CFLAGS=""
            EXTRA_LDFLAGS=""
            ;;
        armeabi-v7a)
            ARCH=arm
            CPU=armv7-a
            PREFIX_TRIPLE=armv7a-linux-androideabi
            EXTRA_CFLAGS="-march=armv7-a -mfpu=neon -mfloat-abi=softfp -mthumb"
            EXTRA_LDFLAGS="-Wl,--fix-cortex-a8"
            ;;
        x86_64)
            ARCH=x86_64
            CPU=x86-64
            PREFIX_TRIPLE=x86_64-linux-android
            EXTRA_CFLAGS=""
            EXTRA_LDFLAGS=""
            ;;
        *)
            echo "!! 不支持的 ABI：$abi" >&2
            exit 2
            ;;
    esac

    CC="$TOOLCHAIN/bin/${PREFIX_TRIPLE}${API}-clang"
    [ -x "$CC" ] || { echo "!! 找不到 clang：$CC" >&2; exit 1; }

    decoder_flags=()
    IFS=',' read -r -a dec_list <<<"$DECODERS"
    for d in "${dec_list[@]}"; do
        decoder_flags+=("--enable-decoder=$d")
    done

    echo "==> 配置 FFmpeg（$abi / $ARCH）"
    BUILD=$WORK/build/$abi
    rm -rf "$BUILD"
    mkdir -p "$BUILD"
    (
        cd "$BUILD"
        "$SRC/configure" \
            --prefix="$WORK/prefix" \
            --target-os=android \
            --arch="$ARCH" \
            --cpu="$CPU" \
            --enable-cross-compile \
            --enable-static \
            --disable-shared \
            --disable-doc \
            --disable-programs \
            --disable-everything \
            --disable-avdevice \
            --disable-avformat \
            --disable-swscale \
            --disable-postproc \
            --disable-avfilter \
            --disable-symver \
            --disable-vulkan \
            --disable-v4l2-m2m \
            --disable-network \
            --enable-swresample \
            --cc="$CC" \
            --cxx="$TOOLCHAIN/bin/${PREFIX_TRIPLE}${API}-clang++" \
            --ar="$TOOLCHAIN/bin/llvm-ar" \
            --ranlib="$TOOLCHAIN/bin/llvm-ranlib" \
            --nm="$TOOLCHAIN/bin/llvm-nm" \
            --strip="$TOOLCHAIN/bin/llvm-strip" \
            --extra-cflags="-fPIC -O2 $EXTRA_CFLAGS" \
            --extra-ldflags="$EXTRA_LDFLAGS" \
            "${decoder_flags[@]}" >/dev/null
        echo "==> 编译 FFmpeg（$abi）"
        make -j"$JOBS" >/dev/null
        make install-libs install-headers >/dev/null
    )

    # 统一产物到 build/android-ffmpeg/out/<abi>/（缓存命中时直接从这里拷走，
    # 不进模块目录，避免缓存里带 source 目录）。
    out="$WORK/out/$abi"
    mkdir -p "$out"
    for lib in avutil swresample avcodec; do
        cp "$BUILD/lib${lib}/lib${lib}.a" "$out/"
    done
    echo "==> $abi 静态库就绪：$out"
done

# 头文件与 ABI 无关。优先用 install-headers 产物——configure 会生成 avconfig.h 等头，
# 只从源码树拷会缺生成头、致 JNI 链接找不到 avconfig.h；prefix/include 缺失时退回源码树拷贝兜底。
mkdir -p "$WORK/out/include"
if [ -d "$WORK/prefix/include" ]; then
    cp -R "$WORK/prefix/include/." "$WORK/out/include/" 2>/dev/null || true
else
    for d in libavcodec libavutil libswresample; do
        cp -R "$SRC/$d" "$WORK/out/include/" 2>/dev/null || true
    done
fi
# FFmpeg 头文件里引用同级的 libavutil/… 与 libavcodec/…，拷整个目录即可。

if [ "$stage" -eq 1 ]; then
    mkdir -p "$DST/include"
    cp -R "$WORK/out/include/"* "$DST/include/" 2>/dev/null || true
    for abi in $ABIS; do
        dst="$DST/android-libs/$abi"
        mkdir -p "$dst"
        cp "$WORK/out/$abi"/lib*.a "$dst/"
    done
    echo "==> 已拷入模块目录：$DST/android-libs 与 $DST/include"
fi

echo "==> FFmpeg 音频解码静态库就绪（$ABIS）。"
echo "    Gradle 构建 :player-media3-ffmpeg 时会用 src/main/jni/ffmpeg/android-libs/<abi>/ 经 CMake 编出 libffmpegJNI.so；"
echo "    没 --stage 的话按 CI 的「还原 FFmpeg 音频扩展产物到模块目录」步骤拷进模块目录。"
