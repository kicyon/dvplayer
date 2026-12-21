import Foundation

// 网盘自建媒体库（catalog）的公开 DTO。字段名与 core/media/src/catalog 的
// serde camelCase 输出一一对应；解析失败时不静默造数据，调用方拿到错误提示。

public struct CatalogNode: Codable, Hashable, Sendable, Identifiable {
    public var source: String
    public var raw: String
    public var name: String
    public var kind: String
    public var itemId: String
    public var size: UInt64
    public var modified: Int64
    public var thumb: String

    public var id: String { itemId }

    public init(source: String, raw: String, name: String, kind: String,
                itemId: String, size: UInt64 = 0, modified: Int64 = 0,
                thumb: String = "") {
        self.source = source
        self.raw = raw
        self.name = name
        self.kind = kind
        self.itemId = itemId
        self.size = size
        self.modified = modified
        self.thumb = thumb
    }

    public var isFolder: Bool { kind == "folder" }
    public var isVideo: Bool { kind == "video" }

    /// 网盘账号的根目录节点（核心 `folder()` 要求这些字段齐全）。
    public static func root(for source: SourceConfig) -> CatalogNode {
        let trimmed = (source.rootId ?? "").trimmingCharacters(in: .whitespaces)
        let raw = trimmed.isEmpty ? "0" : trimmed
        let name = source.name.trimmingCharacters(in: .whitespaces).isEmpty
            ? MediaText.sourceKindLabel(source.kind) : source.name
        return CatalogNode(source: source.id, raw: raw, name: name, kind: "folder",
                           itemId: "\(source.id):root", size: 0, modified: 0)
    }

    private enum CodingKeys: String, CodingKey {
        case source, raw, name, kind, itemId, size, modified, thumb
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        source = try c.decode(String.self, forKey: .source)
        raw = try c.decode(String.self, forKey: .raw)
        name = try c.decode(String.self, forKey: .name)
        kind = try c.decode(String.self, forKey: .kind)
        itemId = try c.decode(String.self, forKey: .itemId)
        size = try c.decodeIfPresent(UInt64.self, forKey: .size) ?? 0
        modified = try c.decodeIfPresent(Int64.self, forKey: .modified) ?? 0
        thumb = try c.decodeIfPresent(String.self, forKey: .thumb) ?? ""
    }

    /// 节点对象的 JSON 表示；用于 catalog 请求里的 node / roots / rules。
    public var jsonObject: [String: Any] {
        ["source": source, "raw": raw, "name": name, "kind": kind,
         "itemId": itemId, "size": size, "modified": modified, "thumb": thumb]
    }
}

public struct CatalogPage: Codable, Sendable {
    public let nodes: [CatalogNode]
    public let next: UInt64?

    public init(nodes: [CatalogNode], next: UInt64?) {
        self.nodes = nodes
        self.next = next
    }
}

public struct CatalogImageObject: Codable, Hashable, Sendable {
    public let objectId: String?
    public let mime: String?
    public let size: Int64?

    public init(objectId: String? = nil, mime: String? = nil, size: Int64? = nil) {
        self.objectId = objectId
        self.mime = mime
        self.size = size
    }
}

public struct CatalogDetails: Codable, Hashable, Sendable {
    public var title: String?
    public var originalTitle: String?
    public var overview: String?
    public var year: Int?
    public var kind: String?
    public var tmdbId: String?
    public var rating: Double?
    public var releaseDate: String?
    public var poster: String?
    public var backdrop: String?
    public var still: String?
    public var posterPath: String?
    public var backdropPath: String?
    public var posterObject: CatalogImageObject?
    public var backdropObject: CatalogImageObject?
    public var stillObject: CatalogImageObject?
    public var episodeTitle: String?
    public var originalLanguage: String?
    public var genres: [String]?
    public var stub: Bool?

    public init(title: String? = nil, originalTitle: String? = nil, overview: String? = nil,
                year: Int? = nil, kind: String? = nil, tmdbId: String? = nil,
                rating: Double? = nil, releaseDate: String? = nil,
                poster: String? = nil, backdrop: String? = nil, still: String? = nil,
                posterPath: String? = nil, backdropPath: String? = nil,
                posterObject: CatalogImageObject? = nil, backdropObject: CatalogImageObject? = nil,
                stillObject: CatalogImageObject? = nil,
                episodeTitle: String? = nil, originalLanguage: String? = nil,
                genres: [String]? = nil, stub: Bool? = nil) {
        self.title = title
        self.originalTitle = originalTitle
        self.overview = overview
        self.year = year
        self.kind = kind
        self.tmdbId = tmdbId
        self.rating = rating
        self.releaseDate = releaseDate
        self.poster = poster
        self.backdrop = backdrop
        self.still = still
        self.posterPath = posterPath
        self.backdropPath = backdropPath
        self.posterObject = posterObject
        self.backdropObject = backdropObject
        self.stillObject = stillObject
        self.episodeTitle = episodeTitle
        self.originalLanguage = originalLanguage
        self.genres = genres
        self.stub = stub
    }

    private enum CodingKeys: String, CodingKey {
        case title, originalTitle, overview, year, kind, tmdbId, rating,
             releaseDate, poster, backdrop, still, posterPath, backdropPath,
             posterObject, backdropObject, stillObject,
             episodeTitle, originalLanguage, genres, stub
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        title = try? c.decodeIfPresent(String.self, forKey: .title)
        originalTitle = try? c.decodeIfPresent(String.self, forKey: .originalTitle)
        overview = try? c.decodeIfPresent(String.self, forKey: .overview)
        year = Self.int(c, .year)
        kind = try? c.decodeIfPresent(String.self, forKey: .kind)
        if let i = Self.int64(c, .tmdbId), i > 0 {
            tmdbId = String(i)
        } else {
            tmdbId = try? c.decodeIfPresent(String.self, forKey: .tmdbId)
        }
        rating = Self.double(c, .rating)
        releaseDate = try? c.decodeIfPresent(String.self, forKey: .releaseDate)
        poster = try? c.decodeIfPresent(String.self, forKey: .poster)
        backdrop = try? c.decodeIfPresent(String.self, forKey: .backdrop)
        still = try? c.decodeIfPresent(String.self, forKey: .still)
        posterPath = try? c.decodeIfPresent(String.self, forKey: .posterPath)
        backdropPath = try? c.decodeIfPresent(String.self, forKey: .backdropPath)
        posterObject = try? c.decodeIfPresent(CatalogImageObject.self, forKey: .posterObject)
        backdropObject = try? c.decodeIfPresent(CatalogImageObject.self, forKey: .backdropObject)
        stillObject = try? c.decodeIfPresent(CatalogImageObject.self, forKey: .stillObject)
        episodeTitle = try? c.decodeIfPresent(String.self, forKey: .episodeTitle)
        originalLanguage = try? c.decodeIfPresent(String.self, forKey: .originalLanguage)
        genres = try? c.decodeIfPresent([String].self, forKey: .genres)
        stub = try? c.decodeIfPresent(Bool.self, forKey: .stub)
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encodeIfPresent(title, forKey: .title)
        try c.encodeIfPresent(originalTitle, forKey: .originalTitle)
        try c.encodeIfPresent(overview, forKey: .overview)
        try c.encodeIfPresent(year, forKey: .year)
        try c.encodeIfPresent(kind, forKey: .kind)
        try c.encodeIfPresent(tmdbId, forKey: .tmdbId)
        try c.encodeIfPresent(rating, forKey: .rating)
        try c.encodeIfPresent(releaseDate, forKey: .releaseDate)
        try c.encodeIfPresent(poster, forKey: .poster)
        try c.encodeIfPresent(backdrop, forKey: .backdrop)
        try c.encodeIfPresent(still, forKey: .still)
        try c.encodeIfPresent(posterPath, forKey: .posterPath)
        try c.encodeIfPresent(backdropPath, forKey: .backdropPath)
        try c.encodeIfPresent(posterObject, forKey: .posterObject)
        try c.encodeIfPresent(backdropObject, forKey: .backdropObject)
        try c.encodeIfPresent(stillObject, forKey: .stillObject)
        try c.encodeIfPresent(episodeTitle, forKey: .episodeTitle)
        try c.encodeIfPresent(originalLanguage, forKey: .originalLanguage)
        try c.encodeIfPresent(genres, forKey: .genres)
        try c.encodeIfPresent(stub, forKey: .stub)
    }

    private static func int(_ c: KeyedDecodingContainer<CodingKeys>, _ k: CodingKeys) -> Int? {
        if let v = try? c.decodeIfPresent(Int.self, forKey: k) { return v }
        if let s = try? c.decodeIfPresent(String.self, forKey: k) { return Int(s) }
        return nil
    }

    private static func int64(_ c: KeyedDecodingContainer<CodingKeys>, _ k: CodingKeys) -> Int64? {
        if let v = try? c.decodeIfPresent(Int64.self, forKey: k) { return v }
        if let s = try? c.decodeIfPresent(String.self, forKey: k) { return Int64(s) }
        return nil
    }

    private static func double(_ c: KeyedDecodingContainer<CodingKeys>, _ k: CodingKeys) -> Double? {
        if let v = try? c.decodeIfPresent(Double.self, forKey: k) { return v }
        if let s = try? c.decodeIfPresent(String.self, forKey: k) { return Double(s) }
        return nil
    }
}

public struct CatalogCounts: Codable, Hashable, Sendable {
    public let all: Int
    public let movie: Int
    public let tv: Int
    public let home: Int
    public let unmatched: Int
    public let failed: Int
    public let noPoster: Int

    public init(all: Int, movie: Int, tv: Int, home: Int,
                unmatched: Int, failed: Int, noPoster: Int) {
        self.all = all
        self.movie = movie
        self.tv = tv
        self.home = home
        self.unmatched = unmatched
        self.failed = failed
        self.noPoster = noPoster
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        func n(_ k: CodingKeys) -> Int {
            (try? c.decodeIfPresent(Int.self, forKey: k)) ?? 0
        }
        all = n(.all)
        movie = n(.movie)
        tv = n(.tv)
        home = n(.home)
        unmatched = n(.unmatched)
        failed = n(.failed)
        noPoster = n(.noPoster)
    }

    public func value(for key: String) -> Int {
        switch key {
        case "movie": return movie
        case "tv": return tv
        case "home": return home
        case "unmatched": return unmatched
        case "failed": return failed
        case "noPoster": return noPoster
        default: return all
        }
    }
}

public struct CatalogRow: Codable, Identifiable, Hashable, Sendable {
    public let node: CatalogNode
    public let year: Int?
    public let matchedId: Int64?
    public let posterLocked: Bool
    public let state: String
    public let message: String
    public let title: String
    public let kind: String
    public let poster: String
    public let season: Int?
    public let episode: Int?
    public let missing: Bool
    public let group: String?
    public let asset: Int64
    public let revision: Int64
    public let locked: Bool
    public let tmdb: Int64?
    public let count: Int
    public let details: CatalogDetails?

    public var id: Int64 { asset }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        node = try c.decode(CatalogNode.self, forKey: .node)
        year = try c.decodeIfPresent(Int.self, forKey: .year)
        matchedId = try c.decodeIfPresent(Int64.self, forKey: .matchedId)
        posterLocked = try c.decodeIfPresent(Bool.self, forKey: .posterLocked) ?? false
        state = try c.decodeIfPresent(String.self, forKey: .state) ?? "pending"
        message = try c.decodeIfPresent(String.self, forKey: .message) ?? ""
        title = try c.decodeIfPresent(String.self, forKey: .title) ?? ""
        kind = try c.decodeIfPresent(String.self, forKey: .kind) ?? "unknown"
        poster = try c.decodeIfPresent(String.self, forKey: .poster) ?? ""
        season = try c.decodeIfPresent(Int.self, forKey: .season)
        episode = try c.decodeIfPresent(Int.self, forKey: .episode)
        missing = try c.decodeIfPresent(Bool.self, forKey: .missing) ?? false
        group = try c.decodeIfPresent(String.self, forKey: .group)
        asset = try c.decodeIfPresent(Int64.self, forKey: .asset) ?? 0
        revision = try c.decodeIfPresent(Int64.self, forKey: .revision) ?? 0
        locked = try c.decodeIfPresent(Bool.self, forKey: .locked) ?? false
        tmdb = try c.decodeIfPresent(Int64.self, forKey: .tmdb)
        count = try c.decodeIfPresent(Int.self, forKey: .count) ?? 1
        details = try c.decodeIfPresent(CatalogDetails.self, forKey: .details)
    }

    private enum CodingKeys: String, CodingKey {
        case node, year, matchedId, posterLocked, state, message, title, kind,
             poster, season, episode, missing, group, asset, revision, locked,
             tmdb, count, details
    }

    /// 列表卡片的显示标题：选集视图优先 episodeTitle / 第 N 集。
    public func displayTitle(inSeries: Bool) -> String {
        if inSeries {
            if let ep = details?.episodeTitle?.trimmingCharacters(in: .whitespacesAndNewlines), !ep.isEmpty {
                return ep
            }
            if let episode { return "第 \(episode) 集" }
        }
        let trimmed = title.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? node.name : trimmed
    }
}

public struct CatalogListResult: Codable, Sendable {
    public let items: [CatalogRow]
    public let more: Bool
    public let counts: CatalogCounts?
}

public struct CatalogShortcut: Codable, Identifiable, Hashable, Sendable {
    public let id: Int64
    public let name: String
    public let hidden: Bool
    public let node: CatalogNode

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(Int64.self, forKey: .id)
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        hidden = try c.decodeIfPresent(Bool.self, forKey: .hidden) ?? false
        node = try c.decode(CatalogNode.self, forKey: .node)
    }

    public init(id: Int64, name: String, hidden: Bool = false, node: CatalogNode) {
        self.id = id; self.name = name; self.hidden = hidden; self.node = node
    }
}

public struct CatalogArtwork: Codable, Hashable, Sendable {
    public let kind: String?
    public let poster: String?
    public let backdrop: String?

    public init(kind: String? = nil, poster: String? = nil, backdrop: String? = nil) {
        self.kind = kind; self.poster = poster; self.backdrop = backdrop
    }
}

public struct CatalogRule: Codable, Hashable, Sendable {
    public var node: CatalogNode
    public var excluded: Bool?
    public var mode: String?
    public var online: Bool?
    public var isPrivate: Bool?
    public var recursive: Bool?

    public init(node: CatalogNode, excluded: Bool? = nil, mode: String? = nil,
                online: Bool? = nil, isPrivate: Bool? = nil, recursive: Bool? = nil) {
        self.node = node; self.excluded = excluded; self.mode = mode
        self.online = online; self.isPrivate = isPrivate; self.recursive = recursive
    }

    private enum CodingKeys: String, CodingKey {
        case node, excluded, mode, online, isPrivate = "private", recursive
    }

    public var jsonObject: [String: Any] {
        var out: [String: Any] = ["node": node.jsonObject]
        if let excluded { out["excluded"] = excluded }
        if let mode { out["mode"] = mode }
        if let online { out["online"] = online }
        if let isPrivate { out["private"] = isPrivate }
        if let recursive { out["recursive"] = recursive }
        return out
    }
}

public struct CatalogLibrary: Codable, Identifiable, Hashable, Sendable {
    public let id: Int64
    public let name: String
    public let count: Int
    public let roots: [CatalogNode]
    public let mode: String
    public let online: Bool
    public let rules: [CatalogRule]
    public let partial: Bool
    public let posters: [String]
    public let artworks: [CatalogArtwork]

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(Int64.self, forKey: .id)
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        count = try c.decodeIfPresent(Int.self, forKey: .count) ?? 0
        roots = try c.decodeIfPresent([CatalogNode].self, forKey: .roots) ?? []
        mode = try c.decodeIfPresent(String.self, forKey: .mode) ?? "auto"
        online = try c.decodeIfPresent(Bool.self, forKey: .online) ?? false
        rules = try c.decodeIfPresent([CatalogRule].self, forKey: .rules) ?? []
        partial = try c.decodeIfPresent(Bool.self, forKey: .partial) ?? false
        posters = try c.decodeIfPresent([String].self, forKey: .posters) ?? []
        artworks = try c.decodeIfPresent([CatalogArtwork].self, forKey: .artworks) ?? []
    }

    public init(id: Int64, name: String, count: Int = 0, roots: [CatalogNode] = [],
                mode: String = "auto", online: Bool = false,
                rules: [CatalogRule] = [], partial: Bool = false,
                posters: [String] = [], artworks: [CatalogArtwork] = []) {
        self.id = id; self.name = name; self.count = count; self.roots = roots
        self.mode = mode; self.online = online; self.rules = rules
        self.partial = partial; self.posters = posters; self.artworks = artworks
    }

    /// 首页库卡拼贴用的图片路径（优先 artworks，旧数据退回 posters）。
    public var artworkPosters: [String] {
        let rows = artworks.compactMap { $0.poster }.filter { !$0.isEmpty }
        return rows.isEmpty ? posters : rows
    }

    /// 首页库卡拼贴用的横版路径（网盘素材通常只有海报，渲染器会自行回退）。
    public var artworkBackdrops: [String] {
        artworks.compactMap { $0.backdrop }.filter { !$0.isEmpty }
    }
}

public struct CatalogHome: Codable, Sendable {
    public let shortcuts: [CatalogShortcut]
    public let libraries: [CatalogLibrary]

    public init(shortcuts: [CatalogShortcut] = [], libraries: [CatalogLibrary] = []) {
        self.shortcuts = shortcuts; self.libraries = libraries
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        shortcuts = try c.decodeIfPresent([CatalogShortcut].self, forKey: .shortcuts) ?? []
        libraries = try c.decodeIfPresent([CatalogLibrary].self, forKey: .libraries) ?? []
    }
}

public struct CatalogProfile: Codable, Hashable, Sendable {
    public var name: String?
    public var userId: String?
    public var avatar: String?
    public var vip: Bool?
    public var membership: String?
    public var used: UInt64?
    public var total: UInt64?
    public var warning: String?

    public init(name: String? = nil, userId: String? = nil, avatar: String? = nil,
                vip: Bool? = nil, membership: String? = nil,
                used: UInt64? = nil, total: UInt64? = nil, warning: String? = nil) {
        self.name = name; self.userId = userId; self.avatar = avatar; self.vip = vip
        self.membership = membership; self.used = used; self.total = total; self.warning = warning
    }

    private func trimmed(_ value: String?) -> String {
        value?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    }

    /// 卡片账号行：掩码昵称（含 `*`）退回 userId；两者不同拼「昵称 · userId」。
    public var accountText: String {
        var display = trimmed(name)
        let uid = trimmed(userId)
        if display.contains("*") && !uid.isEmpty { display = uid }
        if !uid.isEmpty && uid != display {
            display = display.isEmpty ? uid : "\(display) · \(uid)"
        }
        return display
    }

    public var membershipText: String {
        let value = trimmed(membership)
        if !value.isEmpty { return value }
        return vip == true ? "VIP 会员" : ""
    }

    public var capacityText: String? {
        guard let used, let total, total > 0 else { return nil }
        return "\(CatalogFormat.space(used)) / \(CatalogFormat.space(total))"
    }

    public var capacityFraction: Double {
        guard let used, let total, total > 0 else { return 0 }
        return min(1, max(0, Double(used) / Double(total)))
    }

    public var warningText: String? {
        let value = trimmed(warning)
        return value.isEmpty ? nil : value
    }
}

public struct CatalogPreferences: Codable, Sendable {
    public let inherit: Bool
    public let prefs: ScrapePreferences
    public let online: Bool
    public let home: Bool

    public init(inherit: Bool, prefs: ScrapePreferences, online: Bool, home: Bool) {
        self.inherit = inherit; self.prefs = prefs; self.online = online; self.home = home
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        inherit = try c.decodeIfPresent(Bool.self, forKey: .inherit) ?? true
        prefs = try c.decodeIfPresent(ScrapePreferences.self, forKey: .prefs) ?? ScrapePreferences()
        online = try c.decodeIfPresent(Bool.self, forKey: .online) ?? false
        home = try c.decodeIfPresent(Bool.self, forKey: .home) ?? false
    }
}

/// 全局 / 单库共用的刮削偏好；字段与 Windows `AppSettings.ScrapePreferences` 一致。
public struct ScrapePreferences: Codable, Hashable, Sendable {
    public var autoNew: Bool
    public var autoAdded: Bool
    public var read: String
    public var skipLocked: Bool
    public var nfo: Bool
    public var localPoster: Bool
    public var language: String
    public var posterLanguage: String
    public var fallback: String
    public var last: String
    public var movieSize: String
    public var tvSize: String
    public var backdropSize: String
    public var stillSize: String

    public init(autoNew: Bool = true, autoAdded: Bool = true, read: String = "low",
                skipLocked: Bool = true, nfo: Bool = true, localPoster: Bool = true,
                language: String = "zh-CN", posterLanguage: String = "zh",
                fallback: String = "en", last: String = "original",
                movieSize: String = "w780", tvSize: String = "w780",
                backdropSize: String = "w1280", stillSize: String = "w300") {
        self.autoNew = autoNew; self.autoAdded = autoAdded; self.read = read
        self.skipLocked = skipLocked; self.nfo = nfo; self.localPoster = localPoster
        self.language = language; self.posterLanguage = posterLanguage
        self.fallback = fallback; self.last = last; self.movieSize = movieSize
        self.tvSize = tvSize; self.backdropSize = backdropSize; self.stillSize = stillSize
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let d = ScrapePreferences()
        autoNew = try c.decodeIfPresent(Bool.self, forKey: .autoNew) ?? d.autoNew
        autoAdded = try c.decodeIfPresent(Bool.self, forKey: .autoAdded) ?? d.autoAdded
        read = try c.decodeIfPresent(String.self, forKey: .read) ?? d.read
        skipLocked = try c.decodeIfPresent(Bool.self, forKey: .skipLocked) ?? d.skipLocked
        nfo = try c.decodeIfPresent(Bool.self, forKey: .nfo) ?? d.nfo
        localPoster = try c.decodeIfPresent(Bool.self, forKey: .localPoster) ?? d.localPoster
        language = try c.decodeIfPresent(String.self, forKey: .language) ?? d.language
        posterLanguage = try c.decodeIfPresent(String.self, forKey: .posterLanguage) ?? d.posterLanguage
        fallback = try c.decodeIfPresent(String.self, forKey: .fallback) ?? d.fallback
        last = try c.decodeIfPresent(String.self, forKey: .last) ?? d.last
        movieSize = try c.decodeIfPresent(String.self, forKey: .movieSize) ?? d.movieSize
        tvSize = try c.decodeIfPresent(String.self, forKey: .tvSize) ?? d.tvSize
        backdropSize = try c.decodeIfPresent(String.self, forKey: .backdropSize) ?? d.backdropSize
        stillSize = try c.decodeIfPresent(String.self, forKey: .stillSize) ?? d.stillSize
    }

    public var dictionary: [String: Any] {
        ["autoNew": autoNew, "autoAdded": autoAdded, "read": read,
         "skipLocked": skipLocked, "nfo": nfo, "localPoster": localPoster,
         "language": language, "posterLanguage": posterLanguage,
         "fallback": fallback, "last": last, "movieSize": movieSize,
         "tvSize": tvSize, "backdropSize": backdropSize, "stillSize": stillSize]
    }
}

public struct CatalogStatus: Codable, Sendable {
    public let running: Bool
    public let message: String
    public let files: Int
    public let dirs: Int
    public let scraped: Int

    public init(running: Bool = false, message: String = "", files: Int = 0,
                dirs: Int = 0, scraped: Int = 0) {
        self.running = running; self.message = message; self.files = files
        self.dirs = dirs; self.scraped = scraped
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        running = try c.decodeIfPresent(Bool.self, forKey: .running) ?? false
        message = try c.decodeIfPresent(String.self, forKey: .message) ?? ""
        files = try c.decodeIfPresent(Int.self, forKey: .files) ?? 0
        dirs = try c.decodeIfPresent(Int.self, forKey: .dirs) ?? 0
        scraped = try c.decodeIfPresent(Int.self, forKey: .scraped) ?? 0
    }

    /// 扫描 / 刮削状态行文案（中文；与 Windows `ScanText` 同口径）。
    public func statusText() -> String {
        if !running {
            return message.trimmingCharacters(in: .whitespaces).isEmpty ? "就绪" : message
        }
        if message == "正在停止" { return message }
        if message == "正在刮削" || scraped > 0 {
            return "正在刮削… · 已处理 \(scraped) 项"
        }
        let line = message.trimmingCharacters(in: .whitespaces).isEmpty || message == "等待或扫描中"
            ? "正在扫描目录…" : message
        return files > 0 ? "\(line) · 已发现 \(files) 个视频" : line
    }
}

public struct CatalogAck: Codable, Sendable {
    public let id: Int64?
    public let changed: Int?

    public init(id: Int64? = nil, changed: Int? = nil) {
        self.id = id; self.changed = changed
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(Int64.self, forKey: .id)
        changed = try c.decodeIfPresent(Int.self, forKey: .changed)
    }
}

public struct CatalogEmpty: Codable, Sendable {
    public init() {}
}

public struct TmdbCandidate: Codable, Identifiable, Hashable, Sendable {
    public let id: Int64
    public let title: String?
    public let originalTitle: String?
    public let year: Int?
    public let overview: String?
    public let rating: Double?
    public let posterPath: String?
    public let originalLanguage: String?
    public let backdropPath: String?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(Int64.self, forKey: .id) ?? 0
        title = try c.decodeIfPresent(String.self, forKey: .title)
        originalTitle = try c.decodeIfPresent(String.self, forKey: .originalTitle)
        year = try c.decodeIfPresent(Int.self, forKey: .year)
        overview = try c.decodeIfPresent(String.self, forKey: .overview)
        rating = try c.decodeIfPresent(Double.self, forKey: .rating)
        posterPath = try c.decodeIfPresent(String.self, forKey: .posterPath)
        originalLanguage = try c.decodeIfPresent(String.self, forKey: .originalLanguage)
        backdropPath = try c.decodeIfPresent(String.self, forKey: .backdropPath)
    }

    private enum CodingKeys: String, CodingKey {
        case id, title, originalTitle, year, overview, rating, posterPath,
             originalLanguage, backdropPath
    }
}

public struct PosterCandidate: Codable, Identifiable, Hashable, Sendable {
    public let path: String
    public let language: String?
    public let width: Int?
    public let height: Int?
    public let rating: Double?

    public var id: String { "\(path)|\(language ?? "")|\(width ?? 0)" }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        path = try c.decodeIfPresent(String.self, forKey: .path) ?? ""
        language = try c.decodeIfPresent(String.self, forKey: .language)
        width = try c.decodeIfPresent(Int.self, forKey: .width)
        height = try c.decodeIfPresent(Int.self, forKey: .height)
        rating = try c.decodeIfPresent(Double.self, forKey: .rating)
    }

    private enum CodingKeys: String, CodingKey { case path, language, width, height, rating }
}

public struct CatalogCandidates: Codable, Sendable {
    public let items: [TmdbCandidate]
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        items = try c.decodeIfPresent([TmdbCandidate].self, forKey: .items) ?? []
    }
}

public struct CatalogPosters: Codable, Sendable {
    public let items: [PosterCandidate]
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        items = try c.decodeIfPresent([PosterCandidate].self, forKey: .items) ?? []
    }
}

public struct CatalogPreview: Codable, Sendable {
    public let path: String
}

public struct CatalogReadWork: Codable, Sendable {
    public let changed: Int?
    public let details: CatalogDetails?
    public let poster: String?
}

/// 纯展示格式化：与 Windows `SourcesPage.ParseProfile` / `CloudExplorer.Info` 同口径。
public enum CatalogFormat {
    public static func space(_ bytes: UInt64) -> String {
        if bytes >= 1 << 40 {
            return "\(decimal(Double(bytes) / Double(1 << 40))) TB"
        }
        return "\(decimal(Double(bytes) / Double(1 << 30))) GB"
    }

    public static func fileSize(_ bytes: UInt64) -> String {
        if bytes >= 1 << 30 { return "\(decimal(Double(bytes) / Double(1 << 30))) GB" }
        if bytes >= 1 << 20 { return "\(decimal(Double(bytes) / Double(1 << 20), digits: 1)) MB" }
        if bytes > 0 {
            let formatter = NumberFormatter()
            formatter.numberStyle = .decimal
            formatter.maximumFractionDigits = 0
            return (formatter.string(from: NSNumber(value: bytes)) ?? "\(bytes)") + " B"
        }
        return ""
    }

    public static func date(_ seconds: Int64) -> String {
        guard seconds > 0, seconds <= 253_402_300_799 else { return "" }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-dd HH:mm"
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(seconds)))
    }

    public static func nodeInfo(_ node: CatalogNode) -> String {
        [fileSize(node.size), date(node.modified)]
            .filter { !$0.isEmpty }
            .joined(separator: " · ")
    }

    private static func decimal(_ value: Double, digits: Int = 2) -> String {
        let formatter = NumberFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.numberStyle = .decimal
        formatter.usesGroupingSeparator = false
        formatter.minimumFractionDigits = 0
        formatter.maximumFractionDigits = digits
        return formatter.string(from: NSNumber(value: value)) ?? String(format: "%.\(digits)f", value)
    }
}


/// 网盘索引条目的稳定 id 判定。
public enum CatalogIDs {
    /// 是否带了源前缀且内部是 catalog 索引条目（`c:` / 合成剧 `s:` / 旧目录 `f:`）。
    /// 这类详情不走两分钟内存缓存：手工匹配 / 换账号后必须立刻生效。
    public static func isIndexedCloudItem(_ qualifiedId: String) -> Bool {
        guard let separator = qualifiedId.firstIndex(of: ":") else { return false }
        let rest = qualifiedId[qualifiedId.index(after: separator)...]
        return rest.hasPrefix("c:") || rest.hasPrefix("s:") || rest.hasPrefix("f:")
    }
}
