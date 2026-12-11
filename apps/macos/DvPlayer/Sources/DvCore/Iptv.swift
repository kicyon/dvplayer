import Foundation
import DvCoreC

/// 直播（IPTV）的共享核心绑定。
///
/// 订阅解析、请求头、EPG、刷新与播放计划都在 Rust core；这里只做 JSON 搬运。
/// 新操作统一走 `dv_iptv_call(op, payload)`，不再为每个字段加一个 C 函数。
public struct IptvSubscription: Codable, Identifiable, Sendable, Equatable {
    public var id: String = ""
    public var name: String = ""
    public var url: String = ""
    /// 列表卡片只用这个（已隐藏路径 / 查询串里的 userid、sign）。
    public var urlMasked: String = ""
    public var epgUrl: String = ""
    public var tvgUrl: String = ""
    public var userAgent: String = ""
    public var referer: String = ""
    /// 多行 `Name=Value`。
    public var headers: String = ""
    public var proxy: String = ""
    public var headersForSource: Bool = false
    public var autoRefresh: Bool = true
    public var refreshMinutes: Int = 24 * 60
    public var hidePreview: Bool = false
    public var hideLatency: Bool = false
    public var hideLogo: Bool = false
    public var hideGroups: Bool = false
    public var channelCount: Int = 0
    public var groupCount: Int = 0
    public var favoriteCount: Int = 0
    public var lastRefreshMs: Int = 0
    /// never / ready / error。
    public var lastStatus: String = "never"
    public var lastError: String = ""
    public var active: Bool = false

    public init() {}
}

public struct IptvList: Codable, Sendable {
    public let activeId: String
    public let globalEpgUrl: String
    public let subscriptions: [IptvSubscription]
}

public struct IptvGroup: Codable, Sendable, Identifiable {
    public let name: String
    public let count: Int
    public var id: String { name }
}

public struct IptvChannel: Codable, Sendable, Identifiable {
    public let id: String
    public let name: String
    public let tvgId: String?
    public let tvgName: String?
    public let logo: String?
    public let groups: [String]
    public let number: String?
    public let urlMasked: String
    public let favorite: Bool
}

public struct IptvChannels: Codable, Sendable {
    public let groups: [IptvGroup]
    public let channels: [IptvChannel]
    public let total: Int
}

public struct IptvProgramme: Codable, Sendable, Identifiable {
    public let title: String
    public let description: String?
    public let startMs: Int
    public let endMs: Int?
    public var id: Int { startMs }
}

public struct IptvEpg: Codable, Sendable {
    public let source: String
    public let channels: [String: [IptvProgramme]]
    public let error: String?
}

public struct IptvPlayPlan: Codable, Sendable {
    public let url: String
    public let headers: [HttpHeader]
    public let proxy: String
    public let title: String
    public let live: Bool
}

/// 直播核心。所有调用丢到一条后台队列，网络请求不挡主线程。
public final class IptvCore: @unchecked Sendable {
    public static let shared = IptvCore()

    private let queue = DispatchQueue(label: "com.dvplayer.iptv", qos: .userInitiated)

    private struct Envelope<T: Decodable>: Decodable {
        let ok: Bool
        let data: T?
        let error: String?
    }

    private init() {
        _ = Self.raw("setDir", ["dir": AppSettings.directory.path])
    }

    // MARK: - 操作

    public func list() async throws -> IptvList {
        try await perform("list", [:])
    }

    public func save(_ subscription: IptvSubscription) async throws -> IptvSubscription {
        let data = try JSONEncoder().encode(subscription)
        let value = try JSONSerialization.jsonObject(with: data)
        return try await perform("save", ["subscription": value])
    }

    public func remove(_ id: String) async throws {
        _ = try await performVoid("remove", ["id": id])
    }

    public func activate(_ id: String) async throws -> IptvSubscription {
        try await perform("activate", ["id": id])
    }

    public func refresh(_ id: String) async throws -> IptvSubscription {
        try await perform("refresh", ["id": id])
    }

    public func refreshDue() async throws -> [IptvSubscription] {
        try await perform("refreshDue", [:])
    }

    public func channels(_ id: String, group: String = "", query: String = "",
                         favoritesOnly: Bool = false) async throws -> IptvChannels {
        try await perform("channels", [
            "id": id, "group": group, "query": query, "favoritesOnly": favoritesOnly,
        ])
    }

    public func favorite(_ id: String, channelId: String, favorite: Bool) async throws -> IptvSubscription {
        try await perform("favorite", ["id": id, "channelId": channelId, "favorite": favorite])
    }

    public func epg(_ id: String, channelIds: [String]) async throws -> IptvEpg {
        let offset = TimeZone.current.secondsFromGMT() / 60
        return try await perform("epg", [
            "id": id, "channelIds": channelIds, "utcOffsetMinutes": offset,
        ])
    }

    public func probe(_ id: String, channelIds: [String]) async throws -> [String: Int] {
        try await perform("probe", ["id": id, "channelIds": channelIds])
    }

    public func play(_ id: String, channelId: String) async throws -> IptvPlayPlan {
        try await perform("play", ["id": id, "channelId": channelId])
    }

    public func setGlobalEpg(_ url: String) async throws {
        _ = try await performVoid("setGlobalEpg", ["url": url])
    }

    // MARK: - FFI

    private static func raw(_ op: String, _ payload: [String: Any]) -> (String?, String?) {
        let data = (try? JSONSerialization.data(withJSONObject: payload)) ?? Data("{}".utf8)
        let json = String(data: data, encoding: .utf8) ?? "{}"
        guard let pointer = op.withCString({ opPtr in
            json.withCString { jsonPtr in
                dv_iptv_call(opPtr, jsonPtr)
            }
        }) else {
            return (nil, "核心返回了空指针")
        }
        let text = String(cString: pointer)
        dv_string_free(pointer)
        return (text, nil)
    }

    private func perform<T: Decodable>(_ op: String, _ payload: [String: Any]) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                let (text, failure) = Self.raw(op, payload)
                guard let text, failure == nil else {
                    continuation.resume(throwing: ApiError(failure ?? "直播核心不可用"))
                    return
                }
                do {
                    let envelope = try JSONDecoder().decode(Envelope<T>.self, from: Data(text.utf8))
                    if !envelope.ok {
                        continuation.resume(throwing: ApiError(envelope.error ?? "直播操作失败"))
                    } else if let data = envelope.data {
                        continuation.resume(returning: data)
                    } else {
                        continuation.resume(throwing: ApiError("核心没有返回数据"))
                    }
                } catch {
                    continuation.resume(throwing: ApiError("核心返回的不是合法 JSON：\(text.prefix(120))"))
                }
            }
        }
    }

    private func performVoid(_ op: String, _ payload: [String: Any]) async throws -> Bool {
        try await withCheckedThrowingContinuation { continuation in
            queue.async {
                let (text, failure) = Self.raw(op, payload)
                guard let text, failure == nil else {
                    continuation.resume(throwing: ApiError(failure ?? "直播核心不可用"))
                    return
                }
                struct VoidEnvelope: Decodable { let ok: Bool; let error: String? }
                do {
                    let envelope = try JSONDecoder().decode(VoidEnvelope.self, from: Data(text.utf8))
                    if envelope.ok {
                        continuation.resume(returning: true)
                    } else {
                        continuation.resume(throwing: ApiError(envelope.error ?? "直播操作失败"))
                    }
                } catch {
                    continuation.resume(throwing: ApiError("核心返回的不是合法 JSON"))
                }
            }
        }
    }
}
