#!/usr/bin/env bash
# macOS 签名 / 公证辅助脚本。由 build.sh 与 build-release.sh 共同调用。
#
# 证书来源：环境变量 SIGN_IDENTITY（如 "Developer ID Application: XXX (TEAMID)"）。
# 为空或 "-" 时为 ad-hoc 自签：
#   - `codesign --sign -`，不加 --timestamp，也不开 hardened runtime；
#   - ad-hoc 没有 TeamIdentifier；开 hardened runtime 后 dyld 的
#     library validation 会拒载同包内的 ad-hoc dylib，应用启动即崩；
#   - 不公证，用户首次打开要按 docs/INSTALL-MACOS.md 放行。
# 配置了 Developer ID 时：
#   - 带 hardened runtime 和 `--timestamp` 真签（Apple 时间戳服务抖动时重试）；
#   - 证书需已在 keychain 里：CI 由工作流「Import macOS certificates」导入，
#     本地用 `security import` 或 Xcode 登录即可；
#   - 打包后对 dmg（或 .app）做公证并把票据 staple 到每个产物上。
#
# 用法：
#   macos-sign.sh is-adhoc                         证书为空或 "-" 时返回 0
#   macos-sign.sh sign-app "$APP"                  自内向外签 Frameworks/*.dylib 再签 .app
#   macos-sign.sh sign-dmg "$DMG"                  给已生成的 dmg 签名
#   macos-sign.sh notarize DMG TARGET...           提交 dmg 公证，Accepted 后逐一 staple TARGET
#   macos-sign.sh notarize-app APP [TARGET...]     提交 app 公证，Accepted 后逐一 staple TARGET
#       公证凭据取环境变量（二选一）：
#         APPLE_API_KEY_P8 / APPLE_API_KEY_ID / APPLE_API_ISSUER
#         APPLE_ID / APPLE_APP_SPECIFIC_PASSWORD / APPLE_TEAM_ID
#       都没配时给 ::notice 并跳过（本地开发不必公证）。
set -euo pipefail

is_adhoc() {
    local id="${SIGN_IDENTITY:--}"
    [[ -z "$id" || "$id" == "-" ]]
}

# 真签单个对象：hardened runtime + 安全时间戳；时间戳服务抖动时重试。
real_sign() {
    local target="$1"
    local attempt out
    for attempt in 1 2 3 4; do
        if out=$(codesign --force --options runtime --timestamp --sign "$SIGN_IDENTITY" "$target" 2>&1); then
            [[ -z "$out" ]] || echo "$out" >&2
            return 0
        fi
        echo "$out" >&2
        case "$out" in
            *"timestamp"*) ;;
            *) return 1 ;;
        esac
        [[ "$attempt" -lt 4 ]] || return 1
        echo "Apple 时间戳服务无响应（第 $attempt 次），$((attempt * 20)) 秒后重试" >&2
        sleep $((attempt * 20))
    done
}

sign_app() {
    local app="$1"
    local fw="$app/Contents/Frameworks"
    local dylib
    # 自内向外：先 Frameworks 里的 dylib，再整个 .app。先签外层会让内层改动
    # 失效（`code object is not signed at all`）。
    if is_adhoc; then
        echo "== 签名：ad-hoc（未配置 Developer ID 证书）==" >&2
        # ad-hoc 没有 TeamIdentifier，不能启用 hardened runtime：否则 dyld 的
        # library validation 会以 “different Team IDs” 拒载包内 libmpv 等 dylib。
        for dylib in "$fw"/*.dylib; do
            [[ -e "$dylib" ]] || continue
            codesign --force --sign - --timestamp=none "$dylib"
        done
        codesign --force --sign - --timestamp=none "$app"
    else
        echo "== 签名：$SIGN_IDENTITY（Developer ID + hardened runtime）==" >&2
        for dylib in "$fw"/*.dylib; do
            [[ -e "$dylib" ]] || continue
            real_sign "$dylib"
        done
        real_sign "$app"
    fi
    codesign --verify --deep --strict --verbose=2 "$app"
    if is_adhoc; then
        local target
        for target in "$fw"/*.dylib "$app"; do
            [[ -e "$target" ]] || continue
            if codesign -dv --verbose=2 "$target" 2>&1 | grep -qE '^CodeDirectory .*flags=[^ ]*runtime'; then
                echo "错误：ad-hoc 签名不能启用 hardened runtime（$target）" >&2
                return 1
            fi
        done
    else
        codesign -dv --verbose=2 "$app" 2>&1 | grep -E 'Authority|TeamIdentifier|flags|Identifier' >&2 || true
    fi
}

sign_dmg() {
    local dmg="$1"
    if is_adhoc; then
        echo "-- dmg 签名：ad-hoc，跳过（dmg 本身不签）" >&2
        return 0
    fi
    real_sign "$dmg"
    codesign --verify --strict --verbose=2 "$dmg"
}

# 提交 submit_target（dmg 或 app）给 notarytool，Accepted 后把票据 staple 到
# 每个 staple_target 上。返回 0 表示公证通过（即使个别 staple 没成功也只警告）。
notary_submit() {
    local submit_target="$1"
    shift
    local staple_targets=("$@")

    if is_adhoc; then
        echo "-- 公证：跳过（未配置 Developer ID 证书，ad-hoc 包无法公证）" >&2
        return 0
    fi

    local key_file="" auth_desc=""
    if [[ -n "${APPLE_API_KEY_P8:-}" && -n "${APPLE_API_KEY_ID:-}" && -n "${APPLE_API_ISSUER:-}" ]]; then
        key_file="$(mktemp "${TMPDIR:-/tmp}/dvplayer-authkey-XXXXXX.p8")"
        printf '%s' "$APPLE_API_KEY_P8" > "$key_file"
        trap 'rm -f "$key_file"' EXIT
        auth_desc="App Store Connect API Key ${APPLE_API_KEY_ID}"
    elif [[ -n "${APPLE_ID:-}" && -n "${APPLE_APP_SPECIFIC_PASSWORD:-}" && -n "${APPLE_TEAM_ID:-}" ]]; then
        auth_desc="Apple ID ${APPLE_ID} (team ${APPLE_TEAM_ID})"
    else
        echo "::notice::未配置 Apple 公证凭据（APPLE_API_KEY_P8 或 APPLE_ID），跳过公证；用户首次打开需右键「打开」放行" >&2
        return 0
    fi

    local AUTH=()
    if [[ -n "$key_file" ]]; then
        AUTH=(--key "$key_file" --key-id "$APPLE_API_KEY_ID" --issuer "$APPLE_API_ISSUER")
    else
        AUTH=(--apple-id "$APPLE_ID" --password "$APPLE_APP_SPECIFIC_PASSWORD" --team-id "$APPLE_TEAM_ID")
    fi

    echo "== 公证：$(basename "$submit_target")（$auth_desc）==" >&2
    local out status id
    if ! out="$(xcrun notarytool submit "$submit_target" "${AUTH[@]}" --wait --timeout 30m --output-format json)"; then
        echo "notarytool 提交失败：$out" >&2
        return 1
    fi
    echo "$out" >&2
    status="$(printf '%s' "$out" | python3 -c 'import json,sys;print(json.load(sys.stdin).get("status",""))' 2>/dev/null || true)"
    id="$(printf '%s' "$out" | python3 -c 'import json,sys;print(json.load(sys.stdin).get("id",""))' 2>/dev/null || true)"
    if [[ "$status" != "Accepted" ]]; then
        xcrun notarytool log "$id" "${AUTH[@]}" || true
        echo "::error::公证未通过：$status（id=$id）" >&2
        return 1
    fi

    # stapler 访问 Apple CloudKit，偶尔断连（error 68）。重试；仍失败时只警告
    # 不失败——包已 Accepted，Gatekeeper 首次打开时会在线查票据。
    local stapled=1 target attempt ok
    for target in "${staple_targets[@]}"; do
        [[ -e "$target" ]] || continue
        ok=0
        for attempt in 1 2 3 4 5; do
            if xcrun stapler staple "$target" >&2; then
                ok=1
                break
            fi
            echo "staple $(basename "$target") 第 $attempt 次失败，$((attempt * 20)) 秒后重试" >&2
            sleep $((attempt * 20))
        done
        if [[ "$ok" -ne 1 ]]; then
            echo "::warning::$(basename "$target") 已公证但未能钉票：Apple 票据服务不可达" >&2
            stapled=0
        fi
    done

    # 校验：钉票成功就离线也能通过 Gatekeeper 检查；没钉上就只校验签名本身。
    for target in "${staple_targets[@]}"; do
        [[ -e "$target" ]] || continue
        if [[ "$stapled" -eq 1 ]]; then
            case "$target" in
                *.dmg) spctl --assess --type open --context context:primary-signature --verbose=2 "$target" >&2 || true ;;
                *.app) spctl --assess --type execute --verbose=2 "$target" >&2 || true ;;
            esac
        else
            codesign --verify --deep --strict --verbose=2 "$target" >&2 || true
        fi
    done
    echo "-- 公证完成：$status（id=$id）" >&2
}

cmd="${1:-}"
shift || true
case "$cmd" in
    is-adhoc)      is_adhoc ;;
    sign-app)      sign_app "$@" ;;
    sign-dmg)      sign_dmg "$@" ;;
    notarize)      notary_submit "$@" ;;
    notarize-app)  notary_submit "$@" ;;
    *) echo "用法: $0 {is-adhoc|sign-app APP|sign-dmg DMG|notarize DMG TARGET...|notarize-app APP [TARGET...]}" >&2; exit 2 ;;
esac
