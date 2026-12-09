import Foundation
import DvCoreC

/// Plex 网页登录：核心持有 PIN 流程，这里只负责把「浏览器地址 → 轮询 → 服务器」
/// 转成强类型对象。
///
/// Plex 没有「用户名 + 密码」接口，授权只能在 Plex 官方页面完成，所以界面给的是
/// 「登录 Plex」按钮加一个浏览器窗口，而不是账号密码框。
public struct PlexLoginStart: Decodable, Sendable {
    public let session: String
    public let authUrl: String
    public let pollAfterMs: Int
}

/// 该 Plex 账号可见的一台服务器。`base` 与 `token` 可直接写进源配置。
public struct PlexServer: Decodable, Sendable, Identifiable {
    public let machineId: String
    public let name: String
    public let base: String
    public let token: String
    public let owned: Bool
    public let online: Bool
    public let httpsRequired: Bool
    public let productVersion: String?
    public let lines: [String]

    public var id: String { machineId }
}

/// 一次轮询的结果。
public struct PlexLoginPoll: Decodable, Sendable {
    public let phase: String
    public let servers: [PlexServer]
    public let pollAfterMs: Int

    public var isAuthorized: Bool { phase == "authorized" }
    public var isExpired: Bool { phase == "expired" }
}

/// Plex 登录的错误码是字符串（`SESSION_UNKNOWN` / `RATE_LIMITED`…），
/// 和通用 `Envelope` 的 i64 code 不同，所以这三条接口单独解码。
///
/// 必须 conform `LocalizedError`：只实现 `localizedDescription` 属性时，
/// `Error.localizedDescription`（界面用的那个）会走 Cocoa 的默认实现，
/// 显示成「未能完成操作。（DvCore.PlexLoginError 错误 1。）」——真正的
/// code / message 全丢了（2026-12-09 用户截图）。
public struct PlexLoginError: Error, LocalizedError, Sendable {
    public let code: String
    public let message: String
    public let retryable: Bool

    public var errorDescription: String? {
        message.isEmpty ? code : "\(message)（\(code)）"
    }

    public var localizedDescription: String { errorDescription ?? code }

    /// 轮询期间值得继续等（网络抖动 / 限流 / 上游临时故障）。
    /// 会话本身失效或需要重新授权才算致命。
    public var isFatalForLogin: Bool {
        switch code {
        case "SESSION_UNKNOWN", "NEEDS_AUTH", "INVALID_ARGUMENT": return true
        default: return false
        }
    }
}

public enum PlexLogin {
    private struct RawEnvelope<T: Decodable>: Decodable {
        let ok: Bool
        let data: T?
        let error: String?
        let code: String?
        let retryable: Bool?
    }

    /// 开始一次登录。`deviceName` 出现在 Plex 的授权页面上。
    public static func start(deviceName: String = "DV Player") throws -> PlexLoginStart {
        let config = #"{"deviceName":"\#(deviceName.replacingOccurrences(of: "\"", with: "\\\""))"}"#
        return try call(config, decode: PlexLoginStart.self) { pointer in
            pointer.withCString { dv_plex_login_start($0) }
        }
    }

    /// 轮询一次；`isAuthorized` 时 `servers` 就是可写进源配置的服务器。
    public static func poll(session: String) throws -> PlexLoginPoll {
        try call(nil, decode: PlexLoginPoll.self) { _ in
            session.withCString { dv_plex_login_poll($0) }
        }
    }

    /// 放弃会话（关掉登录窗口时调）。幂等，失败也不影响界面。
    public static func cancel(session: String) {
        let pointer = session.withCString { dv_plex_login_cancel($0) }
        if let pointer {
            dv_string_free(pointer)
        }
    }

    private static func call<T: Decodable>(
        _ config: String?,
        decode: T.Type,
        invoke: (String) -> UnsafeMutablePointer<CChar>?
    ) throws -> T {
        let pointer = invoke(config ?? "")
        guard let pointer else {
            throw PlexLoginError(code: "CORE_NULL", message: "核心没有响应", retryable: false)
        }
        let text = String(cString: pointer)
        dv_string_free(pointer)

        let raw: RawEnvelope<T>
        do {
            raw = try JSONDecoder().decode(RawEnvelope<T>.self, from: Data(text.utf8))
        } catch {
            NSLog("[DvCore] Plex 登录解码失败：\(error)")
            throw PlexLoginError(code: "INVALID_RESPONSE", message: "核心返回的不是合法 JSON", retryable: false)
        }

        guard raw.ok else {
            throw PlexLoginError(
                code: raw.code ?? "UNKNOWN",
                message: raw.error ?? "Plex 登录失败",
                retryable: raw.retryable ?? false)
        }
        guard let data = raw.data else {
            throw PlexLoginError(code: "MISSING_DATA", message: "核心没有返回登录状态", retryable: false)
        }
        return data
    }
}
