#!/usr/bin/env bash
# 构建 Android 侧 Rust native 库。
#
# A0 阶段只有一个 JNI 自检桩（core/media-jni）；A3 起换成真正的 core/media 绑定。
#
#   scripts/android/build-native.sh                  # arm64-v8a，release
#   ABIS="arm64-v8a x86_64" scripts/android/build-native.sh  # 模拟器调试用
#   PROFILE=debug scripts/android/build-native.sh
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=env.sh
source "$ROOT/scripts/android/env.sh"

ABIS=${ABIS:-arm64-v8a armeabi-v7a}
PROFILE=${PROFILE:-release}
CRATE=${CRATE:-dvplayer-media-jni}
OUT="$ROOT/apps/android/core/src/main/jniLibs"

ndk_targets=()
for abi in $ABIS; do
    case "$abi" in
        arm64-v8a | armeabi-v7a| x86_64) ndk_targets+=(-t "$abi") ;;
        *)
            echo "不支持的 ABI：$abi（只做 arm64 / armeabi-v7a / x86_64）" >&2
            exit 2
            ;;
    esac
done

cargo_flags=()
if [ "$PROFILE" = "release" ]; then
    cargo_flags+=(--release)
fi

echo "==> cargo ndk ${ndk_targets[*]} build -p $CRATE ($PROFILE)"
cd "$ROOT/core"
# 平台 21 ≤ TV 装机底线（23）：native 库链的符号不能比底线新，否则低版本
# 设备上 dlopen 缺符号直接死；21 已构建过，跟底线同步改反而全量重建。
# 手机端底线更高，不受影响。
cargo ndk --platform 21 "${ndk_targets[@]}" -o "$OUT" build -p "$CRATE" "${cargo_flags[@]}"

# dvplayer-media 自己是 cdylib（桌面端 C ABI 需要），cargo ndk 会把它一起复制出来。
# Android 侧只通过 _jni.so 用核心（静态链接进去了），再打一份 libdvplayer_media.so
# 就是同一份代码的重复，白占 4MB/ABI。
rm -f "$OUT"/*/libdvplayer_media.so

# ---------------------------------------------------------------- 16KB 校验
# Android 15（API 35）起 64 位设备可能用 16KB 页。NDK r28 默认按 16KB 对齐，
# 但链接参数被改过就会退回 4KB，装到这类设备上起不来。
READELF="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf"
if [ ! -x "$READELF" ]; then
    READELF=$(command -v llvm-readelf || true)
fi
if [ -z "$READELF" ] || [ ! -x "$READELF" ]; then
    echo "!! 找不到 llvm-readelf，跳过 16KB 校验" >&2
    exit 0
fi

fail=0
# 16KB 页只出现在 64 位 API 35+ 设备上；32 位 ARM（armeabi-v7a）永远 4KB 页，
# 不参与 16KB 校验（否则 v7a 的 .so 必然误报）。
while IFS= read -r so; do
    case "$so" in */armeabi-v7a/*) continue ;; esac
    [ -n "$so" ] || continue
    min_align=999999999
    while IFS= read -r align_hex; do
        [ -n "$align_hex" ] || continue
        value=$((16#${align_hex#0x}))
        if [ "$value" -lt "$min_align" ]; then
            min_align=$value
        fi
    done < <("$READELF" -lW "$so" | awk '$1 == "LOAD" { print $NF }')

    if [ "$min_align" -eq 999999999 ]; then
        echo "!! $so 没有 LOAD 段，校验失败" >&2
        fail=1
    elif [ "$min_align" -lt 16384 ]; then
        printf '!! 16KB 校验失败：%s 最小 LOAD 对齐 0x%x（< 0x4000）\n' "$so" "$min_align" >&2
        fail=1
    else
        printf '   %-12s LOAD align >= 0x4000\n' "$(basename "$so")"
    fi
done < <(find "$OUT" -name '*.so' -type f | sort)

if [ "$fail" -ne 0 ]; then
    exit 1
fi
echo "==> native 库就绪：$OUT"
