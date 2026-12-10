import Foundation
import DvCoreC

/// 二维码矩阵：三端按 `rows` 里的 0/1 画方块。
public struct CloudQr: Decodable, Sendable {
    public let size: Int
    public let rows: [String]
}

/// 115 的可选登录端；夸克为空表。
public struct CloudLoginApp: Decodable, Sendable, Identifiable {
    public let id: String
    public let label: String
    public let recommended: Bool
}

public struct CloudAccount: Decodable, Sendable {
    public let userId: String
    public let userName: String
    public let isVip: Bool
    public let memberType: String?
    public let avatarUrl: String?
}

/// 开始登录的结果。`credential` 只在 Cookie 直登时出现。
public struct CloudLoginStart: Decodable, Sendable {
    public let session: String
    public let kind: String
    public let state: String
    public let qr: CloudQr?
    public let hint: String
    public let pollAfterMs: Int
    public let expiresInMs: Int
    public let app: String?
    public let appLabel: String?
    public let apps: [CloudLoginApp]
    public let account: CloudAccount?
    public let credential: String?

    public var isAuthorized: Bool { state == "authorized" }
}

/// 一次轮询的结果。`authorized` 时 `credential` 只出现这一次。
public struct CloudLoginPoll: Decodable, Sendable {
    public let state: String
    public let message: String
    public let pollAfterMs: Int
    public let account: CloudAccount?
    public let credential: String?

    public var isAuthorized: Bool { state == "authorized" }
    public var isTerminal: Bool {
        state == "expired" || state == "canceled" || state == "failed"
    }
}

public struct CloudLoginError: Error, LocalizedError, Sendable {
    public let message: String
    public var errorDescription: String? { message }
    public var localizedDescription: String { message }
}

/// 115 / 夸克扫码登录。
///
/// 会话、二维码矩阵与 Cookie 兑换都在共享核心；这里只做类型搬运。
/// 所有方法都是阻塞的（核心内部用同步 HTTP），界面放后台线程调用。
public enum CloudLogin {
    private struct RawEnvelope<T: Decodable>: Decodable {
        let ok: Bool
        let data: T?
        let error: String?
    }

    private struct StartRequest: Encodable {
        let kind: String
        let app: String
        let cookie: String
        let proxy: String
    }

    public static func start(
        kind: String,
        app: String = "",
        cookie: String = "",
        proxy: String = ""
    ) throws -> CloudLoginStart {
        let request = StartRequest(kind: kind, app: app, cookie: cookie, proxy: proxy)
        let data = try JSONEncoder().encode(request)
        let text = String(data: data, encoding: .utf8) ?? "{}"
        return try call(text, decode: CloudLoginStart.self) { pointer in
            text.withCString { dv_cloud_login_start($0) }
        }
    }

    public static func poll(session: String) throws -> CloudLoginPoll {
        try call(nil, decode: CloudLoginPoll.self) { _ in
            session.withCString { dv_cloud_login_poll($0) }
        }
    }

    public static func cancel(session: String) {
        guard !session.isEmpty else { return }
        if let pointer = session.withCString({ dv_cloud_login_cancel($0) }) {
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
            throw CloudLoginError(message: "核心没有响应")
        }
        let text = String(cString: pointer)
        dv_string_free(pointer)

        let raw: RawEnvelope<T>
        do {
            raw = try JSONDecoder().decode(RawEnvelope<T>.self, from: Data(text.utf8))
        } catch {
            NSLog("[DvCore] 网盘登录解码失败：\(error)")
            throw CloudLoginError(message: "核心返回的不是合法 JSON")
        }
        guard raw.ok else {
            throw CloudLoginError(message: raw.error ?? "网盘登录失败")
        }
        guard let data = raw.data else {
            throw CloudLoginError(message: "核心没有返回登录状态")
        }
        return data
    }
}
