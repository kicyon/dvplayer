import Foundation

/// 按影片记住的音轨 / 主字幕 / 辅字幕 / 字幕样式。进程重启后还在。
/// 落盘到 ~/Library/Application Support/DvPlayer/track-prefs.json，
/// key 只用 itemId（和 LocalProgressStore 同一套锁 + 缓存 + 容错解码 + 原子写）。
///
/// 哨兵：`index == -2` 没表态（按服务器默认 / 自动选择），
/// `index == -1` 用户明确关闭，`index >= 0` 是媒体信息里的下标。
enum TrackPrefsStore {
    static let unset = -2
    static let off = -1

    /// 音轨：下标 + 稳定身份（语言 / 标题）。
    struct AudioPreference: Codable {
        var index: Int = TrackPrefsStore.unset
        var language: String?
        var title: String?
    }

    /// 字幕：下标 + 稳定身份 + 状态由 index 的哨兵表达。
    struct SubtitlePreference: Codable {
        var index: Int = TrackPrefsStore.unset
        var language: String?
        var title: String?
    }

    struct Entry: Codable {
        var audio = AudioPreference()
        var primarySubtitle = SubtitlePreference()
        var secondarySubtitle = SubtitlePreference()
        /// 播放页「字幕样式」四项；nil = 没有按影片覆盖，跟随全局 AppSettings。
        var subtitleScale: Double?
        var subtitlePosition: Double?
        var secondarySubtitleRatio: Double?
        var secondarySubtitlePosition: Double?
        var updatedAt: Int = 0
    }

    private static let lock = NSLock()
    private static var cache: [String: Entry]?

    private static var fileURL: URL {
        let support = FileManager.default.urls(for: .applicationSupportDirectory,
                                               in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSHomeDirectory() + "/Library/Application Support")
        return support.appendingPathComponent("DvPlayer/track-prefs.json")
    }

    static func all() -> [String: Entry] {
        lock.lock()
        defer { lock.unlock() }
        return load()
    }

    static func get(_ itemId: String) -> Entry? {
        guard !itemId.isEmpty else { return nil }
        lock.lock()
        defer { lock.unlock() }
        return load()[itemId]
    }

    static func save(_ entry: Entry, for itemId: String) {
        guard !itemId.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }

        var entry = entry
        entry.updatedAt = Int(Date().timeIntervalSince1970)
        var entries = load()
        entries[itemId] = entry
        persist(entries)
    }

    static func remove(_ itemId: String) {
        guard !itemId.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }

        var entries = load()
        if entries.removeValue(forKey: itemId) != nil {
            persist(entries)
        }
    }

    private static func load() -> [String: Entry] {
        if let cache { return cache }

        guard let data = try? Data(contentsOf: fileURL),
              let decoded = try? JSONDecoder().decode([String: Entry].self, from: data) else {
            cache = [:]
            return cache!
        }

        cache = decoded
        return decoded
    }

    private static func persist(_ entries: [String: Entry]) {
        cache = entries

        do {
            try FileManager.default.createDirectory(
                at: fileURL.deletingLastPathComponent(),
                withIntermediateDirectories: true)
            let data = try JSONEncoder().encode(entries)
            try data.write(to: fileURL, options: .atomic)
        } catch {
            NSLog("[Play] track prefs save failed: \(error.localizedDescription)")
        }
    }
}
