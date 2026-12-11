import Foundation

/// 弹幕字体：只做「系统」和「衬线」两档，三端都能落地。
public enum DanmakuFont: String, Codable, CaseIterable, Sendable {
    case system
    case serif

    public var label: String {
        switch self {
            case .system: return "系统默认"
            case .serif: return "衬线"
        }
    }
}

/// 简繁转换：对应弹弹play 的 `chConvert`（0 不转换 / 1 简体 / 2 繁体）。
public enum DanmakuConvert: String, Codable, CaseIterable, Sendable {
    case none
    case simplified
    case traditional

    public var label: String {
        switch self {
            case .none: return "不转换"
            case .simplified: return "简体"
            case .traditional: return "繁体"
        }
    }

    public var chConvert: Int {
        switch self {
            case .none: return 0
            case .simplified: return 1
            case .traditional: return 2
        }
    }
}

/// 一个弹幕 API（弹弹play 兼容地址）。内置源用 `DanmakuSource.builtIn`；
/// 自定义源用地址当 id，不做原地编辑。
public struct DanmakuSource: Codable, Equatable, Sendable, Identifiable {
    public var name: String
    public var url: String
    public var enabled: Bool

    public var id: String { url }

    public static let builtInURL = "https://api.dandanplay.net"
    public static let builtIn = DanmakuSource(name: "弹弹play", url: builtInURL, enabled: true)

    public init(name: String, url: String, enabled: Bool = true) {
        self.name = name
        self.url = url
        self.enabled = enabled
    }

    /// 名称空 / 非 http(s) / 与内置同址 / 地址解析不了都算无效。
    /// 解析不了（host 带空格、制表符这类字符）的地址存进来后，
    /// 搜索 / 自动加载拼 URL 时会失败；在入口就拒绝，别留到运行时。
    public func normalized() -> DanmakuSource? {
        let cleanName = String(name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(40))
        let cleanURL = url.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "/+$", with: "", options: .regularExpression)
        guard !cleanName.isEmpty,
              cleanURL.hasPrefix("https://") || cleanURL.hasPrefix("http://"),
              cleanURL != DanmakuSource.builtInURL,
              URLComponents(string: cleanURL) != nil else { return nil }
        return DanmakuSource(name: cleanName, url: cleanURL, enabled: enabled)
    }
}

/// 一条手动搜索记录：重搜时原样带回片名 / 集号 / 年份。
public struct DanmakuHistoryEntry: Codable, Equatable, Sendable {
    public var title: String
    public var episode: Int?
    public var year: Int?
    public var episodeId: Int?

    public init(title: String, episode: Int? = nil, year: Int? = nil, episodeId: Int? = nil) {
        self.title = title
        self.episode = episode
        self.year = year
        self.episodeId = episodeId
    }

    var queryKey: String {
        "\(title.lowercased())|\(episode.map(String.init) ?? "")|\(year.map(String.init) ?? "")"
    }

    func sameQuery(_ other: DanmakuHistoryEntry) -> Bool { queryKey == other.queryKey }

    public func normalized() -> DanmakuHistoryEntry? {
        let cleanTitle = String(title.trimmingCharacters(in: .whitespacesAndNewlines).prefix(80))
        guard !cleanTitle.isEmpty else { return nil }
        return DanmakuHistoryEntry(
            title: cleanTitle,
            episode: episode.flatMap { (1...10_000).contains($0) ? $0 : nil },
            year: year.flatMap { (1900...2100).contains($0) ? $0 : nil },
            episodeId: episodeId.flatMap { $0 > 0 ? $0 : nil }
        )
    }
}

/// 弹幕的全局设置。三端（macOS / Windows / Android）同一套字段、默认值与范围。
///
/// 显示类设置的默认值是「不改变现有观感」：100% 字号 / 速度 / 行距 / 不透明度、
/// 描边 2、区域半屏；类型筛选全开。设置页与播放页「弹幕 → 显示设置」共用，
/// 播放中改任何一项都只重排、不联网。
public struct DanmakuSettings: Codable, Equatable, Sendable {
    public var enabled: Bool
    public var areaPercent: Int
    public var fontPercent: Int
    public var speedPercent: Int
    public var opacityPercent: Int
    public var strokeWidth: Int
    public var lineSpacingPercent: Int
    public var delaySeconds: Int
    public var lanes: Int
    public var font: DanmakuFont
    public var showFloating: Bool
    public var showTop: Bool
    public var showBottom: Bool
    public var convert: DanmakuConvert
    public var fixedToScroll: Bool
    public var skipShortVideos: Bool
    public var matchYear: Bool
    public var saveHistory: Bool
    public var searchHistory: [DanmakuHistoryEntry]
    public var customSources: [DanmakuSource]
    public var sourceUrl: String
    public var blockKeywords: [String]

    public init(
        enabled: Bool = false,
        areaPercent: Int = 50,
        fontPercent: Int = 100,
        speedPercent: Int = 100,
        opacityPercent: Int = 100,
        strokeWidth: Int = 2,
        lineSpacingPercent: Int = 100,
        delaySeconds: Int = 0,
        lanes: Int = 0,
        font: DanmakuFont = .system,
        showFloating: Bool = true,
        showTop: Bool = true,
        showBottom: Bool = true,
        convert: DanmakuConvert = .simplified,
        fixedToScroll: Bool = false,
        skipShortVideos: Bool = true,
        matchYear: Bool = true,
        saveHistory: Bool = true,
        searchHistory: [DanmakuHistoryEntry] = [],
        customSources: [DanmakuSource] = [],
        sourceUrl: String = DanmakuSource.builtInURL,
        blockKeywords: [String] = []
    ) {
        self.enabled = enabled
        self.areaPercent = areaPercent
        self.fontPercent = fontPercent
        self.speedPercent = speedPercent
        self.opacityPercent = opacityPercent
        self.strokeWidth = strokeWidth
        self.lineSpacingPercent = lineSpacingPercent
        self.delaySeconds = delaySeconds
        self.lanes = lanes
        self.font = font
        self.showFloating = showFloating
        self.showTop = showTop
        self.showBottom = showBottom
        self.convert = convert
        self.fixedToScroll = fixedToScroll
        self.skipShortVideos = skipShortVideos
        self.matchYear = matchYear
        self.saveHistory = saveHistory
        self.searchHistory = searchHistory
        self.customSources = customSources
        self.sourceUrl = sourceUrl
        self.blockKeywords = blockKeywords
    }

    /// 老配置只有开关 / 区域 / 字号 / 速度四个散字段。
    public init(legacyEnabled: Bool?, legacyArea: Int?, legacyFont: Int?, legacySpeed: Int?) {
        self.init()
        self.enabled = legacyEnabled ?? enabled
        self.areaPercent = legacyArea ?? areaPercent
        self.fontPercent = legacyFont ?? fontPercent
        self.speedPercent = legacySpeed ?? speedPercent
    }

    /// 缺字段一律回退默认值：合成的 Decodable 不会用属性默认值补键。
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let fallback = DanmakuSettings()
        func value<T: Decodable>(_ key: CodingKeys, _ fallbackValue: T) -> T {
            let decoded: T? = (try? c.decodeIfPresent(T.self, forKey: key)) ?? nil
            return decoded ?? fallbackValue
        }
        enabled = value(.enabled, fallback.enabled)
        areaPercent = value(.areaPercent, fallback.areaPercent)
        fontPercent = value(.fontPercent, fallback.fontPercent)
        speedPercent = value(.speedPercent, fallback.speedPercent)
        opacityPercent = value(.opacityPercent, fallback.opacityPercent)
        strokeWidth = value(.strokeWidth, fallback.strokeWidth)
        lineSpacingPercent = value(.lineSpacingPercent, fallback.lineSpacingPercent)
        delaySeconds = value(.delaySeconds, fallback.delaySeconds)
        lanes = value(.lanes, fallback.lanes)
        font = value(.font, fallback.font)
        showFloating = value(.showFloating, fallback.showFloating)
        showTop = value(.showTop, fallback.showTop)
        showBottom = value(.showBottom, fallback.showBottom)
        convert = value(.convert, fallback.convert)
        fixedToScroll = value(.fixedToScroll, fallback.fixedToScroll)
        skipShortVideos = value(.skipShortVideos, fallback.skipShortVideos)
        matchYear = value(.matchYear, fallback.matchYear)
        saveHistory = value(.saveHistory, fallback.saveHistory)
        searchHistory = value(.searchHistory, [DanmakuHistoryEntry]())
        customSources = value(.customSources, [DanmakuSource]())
        sourceUrl = value(.sourceUrl, fallback.sourceUrl)
        blockKeywords = value(.blockKeywords, [String]())
    }

    public static let minArea = 10
    public static let maxArea = 100
    public static let minFont = 70
    public static let maxFont = 150
    public static let minSpeed = 50
    public static let maxSpeed = 200
    public static let minOpacity = 20
    public static let maxOpacity = 100
    public static let minStroke = 0
    public static let maxStroke = 6
    public static let minLineSpacing = 80
    public static let maxLineSpacing = 160
    public static let minDelay = -30
    public static let maxDelay = 30
    public static let maxLanes = 12

    public static let maxHistory = 10
    public static let maxSources = 6
    public static let maxKeywords = 30
    public static let maxKeywordLength = 30

    public static let stepArea = 5
    public static let stepFont = 5
    public static let stepSpeed = 10
    public static let stepOpacity = 5
    public static let stepStroke = 1
    public static let stepLineSpacing = 5
    public static let stepDelay = 1
    public static let stepLanes = 1

    /// 短视频（< 10 分钟）不自动加载。
    public static let skipShortSeconds = 600.0

    /// 内置源 + 已启用的自定义源。
    public var sources: [DanmakuSource] {
        [DanmakuSource.builtIn] + customSources.filter(\.enabled)
    }

    /// 真正的请求地址：选中的源被删 / 被关时退回内置源。
    public var activeSourceUrl: String {
        sources.first { $0.url == sourceUrl }?.url ?? DanmakuSource.builtInURL
    }

    public var activeSourceName: String {
        sources.first { $0.url == activeSourceUrl }?.name ?? DanmakuSource.builtIn.name
    }

    /// 实际是否显示：设置页总开关 && 播放页本集开关。
    public func isVisible(itemEnabled: Bool) -> Bool { enabled && itemEnabled }

    /// 某一类弹幕是否显示（类型筛选在「固定转浮动」之前判定）。
    public func showsMode(_ mode: Int) -> Bool {
        switch mode {
            case 4: return showBottom
            case 5: return showTop
            default: return showFloating
        }
    }

    /// 命中屏蔽词（包含即算，忽略大小写）。
    public func blocks(_ text: String) -> Bool {
        guard !blockKeywords.isEmpty else { return false }
        let lower = text.lowercased()
        return blockKeywords.contains { lower.contains($0.lowercased()) }
    }

    /// 当前设置下这条弹幕实际用的模式（固定转浮动之后）。
    public func effectiveMode(_ mode: Int) -> Int {
        fixedToScroll && (mode == 4 || mode == 5) ? 1 : mode
    }

    public func skipsShortVideo(durationSeconds: Double) -> Bool {
        skipShortVideos && durationSeconds > 0 && durationSeconds < Self.skipShortSeconds
    }

    public func addingHistory(_ entry: DanmakuHistoryEntry) -> DanmakuSettings {
        guard let clean = entry.normalized() else { return self }
        var next = searchHistory.filter { !$0.sameQuery(clean) }
        next.insert(clean, at: 0)
        var copy = self
        copy.searchHistory = Array(next.prefix(Self.maxHistory))
        return copy
    }

    public func addingKeyword(_ raw: String) -> DanmakuSettings {
        let word = String(raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .prefix(Self.maxKeywordLength))
        guard !word.isEmpty else { return self }
        guard !blockKeywords.contains(where: { $0.caseInsensitiveCompare(word) == .orderedSame })
        else { return self }
        var copy = self
        copy.blockKeywords = Array((blockKeywords + [word]).prefix(Self.maxKeywords))
        return copy
    }

    public func normalized() -> DanmakuSettings {
        var copy = self
        copy.areaPercent = min(Self.maxArea, max(Self.minArea, areaPercent))
        copy.fontPercent = min(Self.maxFont, max(Self.minFont, fontPercent))
        copy.speedPercent = min(Self.maxSpeed, max(Self.minSpeed, speedPercent))
        copy.opacityPercent = min(Self.maxOpacity, max(Self.minOpacity, opacityPercent))
        copy.strokeWidth = min(Self.maxStroke, max(Self.minStroke, strokeWidth))
        copy.lineSpacingPercent = min(Self.maxLineSpacing, max(Self.minLineSpacing, lineSpacingPercent))
        copy.delaySeconds = min(Self.maxDelay, max(Self.minDelay, delaySeconds))
        copy.lanes = min(Self.maxLanes, max(0, lanes))
        copy.searchHistory = Array(
            searchHistory.compactMap { $0.normalized() }
                .reduce(into: [DanmakuHistoryEntry]()) { result, entry in
                    if !result.contains(where: { $0.sameQuery(entry) }) { result.append(entry) }
                }
                .prefix(Self.maxHistory)
        )
        copy.customSources = Array(
            customSources.compactMap { $0.normalized() }
                .reduce(into: [DanmakuSource]()) { result, source in
                    if !result.contains(where: { $0.url == source.url }) { result.append(source) }
                }
                .prefix(Self.maxSources)
        )
        copy.blockKeywords = Array(
            blockKeywords.map {
                String($0.trimmingCharacters(in: .whitespacesAndNewlines)
                    .prefix(Self.maxKeywordLength))
            }
            .filter { !$0.isEmpty }
            .reduce(into: [String]()) { result, word in
                if !result.contains(where: { $0.caseInsensitiveCompare(word) == .orderedSame }) {
                    result.append(word)
                }
            }
            .prefix(Self.maxKeywords)
        )
        let trimmed = sourceUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "/+$", with: "", options: .regularExpression)
        copy.sourceUrl = trimmed.isEmpty ? DanmakuSource.builtInURL : trimmed
        return copy
    }
}

/// 一次弹幕请求的鉴权方式。
public enum DanmakuAccess: Equatable, Sendable {
    /// 照常发请求；appId / appSecret 为空表示不带签名头。
    case send(appId: String, appSecret: String)
    /// 当前生效的是内置源，但构建里没注入内置凭据：跳过并提示。
    case skipMissingBuiltInCredential
}

/// 按「当前生效的源」决定是否需要内置凭据。
///
/// 自定义源（如自建 LogVar danmu_api）自带地址 token，不依赖内置 AppId / Secret；
/// 即使构建里有内置凭据也不混用。选中的自定义源被停用 / 删除时
/// `activeSourceUrl` 会回落到内置源，这里按回落后的值判断。
public enum DanmakuAccessPolicy {
    public static func resolve(settings: DanmakuSettings, appId: String, appSecret: String)
        -> DanmakuAccess {
        guard settings.activeSourceUrl == DanmakuSource.builtInURL else {
            return .send(appId: "", appSecret: "")
        }
        guard !appId.isEmpty, !appSecret.isEmpty else {
            return .skipMissingBuiltInCredential
        }
        return .send(appId: appId, appSecret: appSecret)
    }
}
