import Foundation

/// 仅记住本次运行实际发现过的服务端版本。断网可显示来源，不能据此播放。
public final class VersionCache: @unchecked Sendable {
    public static let shared = VersionCache()

    private struct Key: Hashable {
        let source: String
        let tmdb: String?
        let imdb: String?
        let year: String?
    }

    private struct Entry {
        let at: TimeInterval
        let rows: [ItemSource]
    }

    private let lock = NSLock()
    private var recent: [Key: Entry] = [:]
    private var knownSources: [String: SourceConfig] = [:]

    public init() {}

    /// 一轮建连开始时调用：去掉已删除源的缓存；记住哪些源可以参与离线合并。
    public func bind(_ configs: [SourceConfig]) {
        lock.lock()
        defer { lock.unlock() }
        for key in recent.keys where !configs.contains(where: { $0.id == key.source }) {
            recent.removeValue(forKey: key)
        }
        knownSources = Dictionary(configs
            .filter { ["plex", "emby", "jellyfin", "fnos", "feiniu"].contains($0.kind) }
            .map { ($0.id, $0) }, uniquingKeysWith: { first, _ in first })
    }

    /// 在线源的发现结果写进本次运行缓存（最多 32 条，总条目上限 128）。
    public func remember(sourceId: String, tmdbId: String?, imdbId: String?,
                         year: String?, rows: [ItemSource], now: TimeInterval = Date().timeIntervalSince1970) {
        guard !(tmdbId ?? "").isEmpty || !(imdbId ?? "").isEmpty else { return }
        guard knownSources[sourceId] != nil else { return }
        let found = Array(rows.filter { $0.sourceId == sourceId && $0.available }.prefix(32))
        guard !found.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        let key = Key(source: sourceId, tmdb: tmdbId, imdb: imdbId, year: year)
        if recent.count >= 128, !recent.keys.contains(key),
           let oldest = recent.min(by: { $0.value.at < $1.value.at })?.key {
            recent.removeValue(forKey: oldest)
        }
        recent[key] = Entry(at: now, rows: found)
    }

    /// 因网络原因离线且 30 分钟内缓存过：补回不可用版本行（不预取直链）。
    public func offlineRows(sourceId: String, tmdbId: String?, imdbId: String?,
                            year: String?, now: TimeInterval = Date().timeIntervalSince1970) -> [ItemSource]? {
        guard !(tmdbId ?? "").isEmpty || !(imdbId ?? "").isEmpty else { return nil }
        lock.lock()
        defer { lock.unlock() }
        let key = Key(source: sourceId, tmdb: tmdbId, imdb: imdbId, year: year)
        guard let entry = recent[key], now - entry.at < 30 * 60 else {
            recent.removeValue(forKey: key)
            return nil
        }
        return entry.rows.map { row in
            var copy = row
            copy.available = false
            copy.label = "离线，请重新连接"
            copy.progress = 0
            return copy
        }
    }

    public func knownSource(_ id: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return knownSources[id] != nil
    }

    /// 测试 / 重连时清空运行缓存。
    public func reset() {
        lock.lock()
        defer { lock.unlock() }
        recent = [:]
        knownSources = [:]
    }
}
