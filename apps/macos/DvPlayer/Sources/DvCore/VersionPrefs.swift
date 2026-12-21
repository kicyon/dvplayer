import Foundation

/// 自动挑选播放版本的方式。
public enum VersionMode: String, Codable, Sendable {
    /// 按进度 / 上次选择自动决定，回落到当前源。
    case auto
    /// 优先用户指定的实际来源 / 账号。
    case source
    /// 有多个候选时先问，不替用户起播。
    case ask
}

/// 为什么选中这一版：只用于日志和提示，不参与播放。
public enum VersionReason: String, Sendable {
    case explicit, resume, remembered, progress, current, preferred, automatic
}

/// 解析结果；`ask` 为 true 时调用方先让用户选，不自动起播。
public struct VersionPick: Sendable {
    public let row: ItemSource
    public let reason: VersionReason
    public let ask: Bool

    public init(row: ItemSource, reason: VersionReason, ask: Bool) {
        self.row = row
        self.reason = reason
        self.ask = ask
    }
}

/// 多版本选择偏好：Application Support/DvPlayer/version-prefs.json。
/// 只记用户明确选过的那一版、按来源偏好的模式，以及有多个候选时是否先问。
public enum VersionPrefs {
    private struct Entry: Codable {
        var itemId: String = ""
        var sourceId: String = ""
        var label: String?
        var at: Int64 = 0
    }

    private struct Store: Codable {
        var mode: String = "auto"
        var preferredSourceId: String?
        var remembered: [String: Entry] = [:]
    }

    private static let keepEntries = 80
    private static let lock = NSLock()
    private static var store: Store?

    private static var fileURL: URL {
        AppSettings.directory.appendingPathComponent("version-prefs.json")
    }

    public static var mode: VersionMode {
        get {
            switch load().mode {
            case "source": return .source
            case "ask": return .ask
            default: return .auto
            }
        }
        set {
            mutate { $0.mode = newValue.rawValue }
        }
    }

    public static var preferredSourceId: String? {
        get {
            let value = load().preferredSourceId?.trimmingCharacters(in: .whitespaces) ?? ""
            return value.isEmpty ? nil : value
        }
        set {
            let value = newValue?.trimmingCharacters(in: .whitespaces) ?? ""
            mutate { $0.preferredSourceId = value.isEmpty ? nil : value }
        }
    }

    /// 同一作品的版本作用域：剧集按季 + 集分开记，电影按作品记。
    public static func scope(kind: String?, tmdbId: String?, imdbId: String?,
                             title: String?, year: Int?, season: Int? = nil,
                             episode: Int? = nil) -> String {
        let key: String
        if let tmdb = tmdbId?.trimmingCharacters(in: .whitespaces), !tmdb.isEmpty {
            key = "tmdb:" + tmdb
        } else if let imdb = imdbId?.trimmingCharacters(in: .whitespaces), !imdb.isEmpty {
            key = "imdb:" + imdb
        } else {
            let clean = (title ?? "").trimmingCharacters(in: .whitespaces).lowercased()
            key = "title:\(clean):\(year ?? 0)"
        }
        let lower = (kind ?? "").lowercased()
        if ["series", "season", "episode", "tv"].contains(lower) {
            return "episode:\(key):\(season ?? 0):\(episode ?? 0)"
        }
        return "movie:\(key)"
    }

    /// 用户明确选了某一版：记住，下次同一作品 / 同一集默认用它。
    public static func remember(_ scope: String, row: ItemSource) {
        guard !scope.isEmpty, !row.itemId.isEmpty else { return }
        let now = Int64(Date().timeIntervalSince1970)
        mutate { store in
            store.remembered[scope] = Entry(itemId: row.itemId, sourceId: row.sourceId,
                                            label: row.label, at: now)
            if store.remembered.count > keepEntries {
                let stale = store.remembered.sorted { $0.value.at > $1.value.at }
                    .dropFirst(keepEntries)
                for key in stale.map(\.key) { store.remembered.removeValue(forKey: key) }
            }
        }
    }

    /// 记住的那一版：优先按条目 id；条目重建后按来源 + 标签认。
    public static func recall(_ scope: String, rows: [ItemSource]) -> ItemSource? {
        guard !scope.isEmpty, let entry = load().remembered[scope] else { return nil }
        if let exact = rows.first(where: { $0.itemId == entry.itemId }) { return exact }
        if let label = entry.label, !label.isEmpty {
            return rows.first { $0.sourceId == entry.sourceId && $0.label == label }
        }
        return nil
    }

    /// 纯解析：明确选择 > 原记录那一份资源 > 记住的版本 > 有进度的精确资源 >
    /// 当前条目 > 偏好的实际来源 > 第一个可用。
    public static func choose(rows: [ItemSource], scope: String,
                              currentItemId: String?, resumeItemId: String?,
                              explicitPick: ItemSource? = nil,
                              mode: VersionMode, preferredSourceId: String?,
                              remembered: ItemSource?) -> VersionPick {
        guard !rows.isEmpty else {
            return VersionPick(row: ItemSource(itemId: "", sourceId: "", sourceName: "",
                                               label: "没有可用版本", available: false),
                               reason: .automatic, ask: false)
        }
        let available = rows.filter(\.available)
        guard !available.isEmpty else {
            return VersionPick(row: rows[0], reason: .automatic, ask: false)
        }
        func find(_ id: String?) -> ItemSource? {
            guard let id, !id.isEmpty else { return nil }
            return available.first { $0.itemId == id }
        }
        var row: ItemSource?
        var reason: VersionReason = .automatic
        if let pick = explicitPick, pick.available, available.contains(pick) {
            row = pick
            reason = .explicit
        } else if let resumed = find(resumeItemId) {
            row = resumed
            reason = .resume
        } else if let kept = remembered, kept.available, available.contains(kept) {
            row = kept
            reason = .remembered
        } else if let progressed = available.first(where: { $0.progress > 0.01 && $0.progress < 0.995 }) {
            row = progressed
            reason = .progress
        } else if let current = find(currentItemId) {
            row = current
            reason = .current
        } else if mode == .source,
                  let preferred = preferredSourceId,
                  !preferred.isEmpty,
                  let hit = available.first(where: { $0.sourceId == preferred }) {
            row = hit
            reason = .preferred
        }
        if row == nil {
            row = available[0]
            reason = .automatic
        }
        let picked = row!
        let ask = mode == .ask && explicitPick == nil &&
            reason != .resume && available.count > 1
        return VersionPick(row: picked, reason: reason, ask: ask)
    }

    /// 带持久化偏好解析。
    public static func resolve(rows: [ItemSource], scope: String,
                               currentItemId: String?, resumeItemId: String?,
                               explicitPick: ItemSource? = nil) -> VersionPick {
        choose(rows: rows, scope: scope, currentItemId: currentItemId,
               resumeItemId: resumeItemId, explicitPick: explicitPick,
               mode: mode, preferredSourceId: preferredSourceId,
               remembered: recall(scope, rows: rows))
    }

    private static func load() -> Store {
        lock.lock()
        defer { lock.unlock() }
        if let store { return store }
        let loaded: Store
        if let data = try? Data(contentsOf: fileURL),
           let decoded = try? JSONDecoder().decode(Store.self, from: data) {
            loaded = decoded
        } else {
            loaded = Store()
        }
        store = loaded
        return loaded
    }

    private static func mutate(_ body: (inout Store) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        if store == nil {
            if let data = try? Data(contentsOf: fileURL),
               let decoded = try? JSONDecoder().decode(Store.self, from: data) {
                store = decoded
            } else {
                store = Store()
            }
        }
        body(&store!)
        guard let snapshot = store else { return }
        do {
            try FileManager.default.createDirectory(at: AppSettings.directory,
                                                    withIntermediateDirectories: true)
            let encoder = JSONEncoder()
            encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
            let data = try encoder.encode(snapshot)
            try data.write(to: fileURL, options: .atomic)
        } catch {
            NSLog("[DvCore] 版本偏好写入失败：\(error.localizedDescription)")
        }
    }
}
