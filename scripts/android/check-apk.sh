#!/usr/bin/env bash
# 校验 APK 里的 native 库：未压缩、APK 内按 16KB 对齐、ELF LOAD 对齐按 ABI 分下限。
#
#   scripts/android/check-apk.sh apps/android/app-phone/build/outputs/apk/debug/app-phone-debug.apk
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
# shellcheck source=env.sh
source "$ROOT/scripts/android/env.sh"

APK=${1:?用法: check-apk.sh <apk>}
[ -f "$APK" ] || { echo "找不到 APK：$APK" >&2; exit 2; }

ZIPALIGN="$ANDROID_HOME/build-tools/36.1.0/zipalign"
if [ ! -x "$ZIPALIGN" ]; then
    ZIPALIGN=$(find "$ANDROID_HOME/build-tools" -name zipalign -type f | sort -V | tail -1)
fi
[ -x "$ZIPALIGN" ] || { echo "找不到 zipalign" >&2; exit 2; }

echo "==> $APK"
"$ZIPALIGN" -c -P 16 -v 4 "$APK"

# zipalign 只保证「APK 内的偏移」，还要确认 ELF 自己的 PT_LOAD 对齐——
# 16KB 页设备上 dlopen 读的是后者。下限按 ABI 取（见下方循环）。
READELF=
for candidate in \
    "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf" \
    "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf"; do
    [ -x "$candidate" ] && READELF=$candidate && break
done
if [ -z "$READELF" ]; then
    echo "找不到 llvm-readelf，无法验证 ELF 对齐" >&2
    exit 2
fi

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
# Verify compression before extraction; zipalign alone also accepts compressed .so files.
python3 - "$APK" "$tmp" <<'PY'
from pathlib import Path, PurePosixPath
import shutil
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    libraries = [info for info in apk.infolist()
                 if info.filename.startswith("lib/") and info.filename.endswith(".so")]
    if not libraries:
        raise SystemExit("APK 中没有 native 库，无法验证")
    seen = set()
    for info in libraries:
        name = PurePosixPath(info.filename)
        if (len(name.parts) != 3 or ".." in name.parts or str(name) != info.filename
                or any(ord(char) < 32 for char in info.filename) or info.filename in seen):
            raise SystemExit("APK 包含无效或重复的 native 库路径")
        seen.add(info.filename)
        if info.compress_type != zipfile.ZIP_STORED:
            raise SystemExit(f"native 库必须未压缩：{info.filename}")
        target = Path(sys.argv[2]) / name
        target.parent.mkdir(parents=True, exist_ok=True)
        with apk.open(info) as source, target.open("wb") as destination:
            shutil.copyfileobj(source, destination)
        print(f"Stored {info.file_size:10d}  {info.filename}")
PY

status=0
while IFS= read -r so; do
    if ! "$READELF" -lW "$so" > "$tmp/program-headers"; then
        echo "✗ 无法读取 ELF：$so" >&2
        status=1
        continue
    fi
    # LOAD 对齐下限按 ABI 取，与 build-mpv.sh verify() 一致：16KB 页只出现在
    # 64 位（arm64 / x86_64，要 0x4000）；32 位 ARM（armeabi-v7a）永远 4KB 页，
    # 只要求 0x1000。未知 ABI 按最严的 0x4000 兜底。
    abi=${so#"$tmp/lib/"}
    abi=${abi%%/*}
    case "$abi" in
        armeabi-v7a) min_align=0x1000 ;;
        *) min_align=0x4000 ;;
    esac
    if python3 - "$tmp/program-headers" "$min_align" <<'PY'
import sys

min_align = int(sys.argv[2], 16)
with open(sys.argv[1], encoding="utf-8") as source:
    loads = [line.split() for line in source if line.split()[:1] == ["LOAD"]]
if not loads:
    raise SystemExit("ELF 没有 LOAD 段")
for load in loads:
    try:
        alignment = int(load[-1], 16)
    except ValueError:
        raise SystemExit("ELF LOAD 对齐值无效")
    if len(load) < 8 or alignment < min_align or alignment & (alignment - 1):
        raise SystemExit(f"ELF LOAD 对齐必须是至少 {sys.argv[2]} 的 2 次幂")
PY
    then
        echo "✓ $(basename "$so") LOAD 全部 ≥ ${min_align}（${abi}）"
    else
        echo "✗ $(basename "$so") 的 ELF 对齐检查失败（${abi}，下限 ${min_align}）" >&2
        status=1
    fi
done < <(find "$tmp/lib" -type f -name '*.so')
exit $status
