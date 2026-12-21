import Foundation

/// 全局搜索 / 浏览范围的取值：全部、单源、单库、自定义聚合。
public enum SearchScopeKinds {
    public static let all = "all"
    public static let source = "source"
    public static let library = "library"
    public static let aggregate = "aggregate"
}

public struct SearchScopeSelection: Codable, Hashable, Sendable {
    public var kind: String
    public var sourceId: String?
    /// 库引用：服务端完整库 id，或网盘的 `catalog:<编号>`。
    public var libraryId: String?
    public var aggregateId: String?
    /// 显示名；库被删后仍能拿它提示「范围失效」。
    public var title: String?

    public init(kind: String = SearchScopeKinds.all, sourceId: String? = nil,
                libraryId: String? = nil, aggregateId: String? = nil,
                title: String? = nil) {
        self.kind = kind
        self.sourceId = sourceId
        self.libraryId = libraryId
        self.aggregateId = aggregateId
        self.title = title
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        kind = try c.decodeIfPresent(String.self, forKey: .kind) ?? SearchScopeKinds.all
        sourceId = try c.decodeIfPresent(String.self, forKey: .sourceId)
        libraryId = try c.decodeIfPresent(String.self, forKey: .libraryId)
        aggregateId = try c.decodeIfPresent(String.self, forKey: .aggregateId)
        title = try c.decodeIfPresent(String.self, forKey: .title)
    }
}

public struct SearchScopeMember: Codable, Hashable, Sendable {
    public var sourceId: String
    /// 空 = 整个源；否则是库引用。
    public var libraryId: String?
    public var title: String

    public init(sourceId: String = "", libraryId: String? = nil, title: String = "") {
        self.sourceId = sourceId
        self.libraryId = libraryId
        self.title = title
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sourceId = try c.decodeIfPresent(String.self, forKey: .sourceId) ?? ""
        libraryId = try c.decodeIfPresent(String.self, forKey: .libraryId)
        title = try c.decodeIfPresent(String.self, forKey: .title) ?? ""
    }
}

public struct SearchAggregate: Codable, Hashable, Identifiable, Sendable {
    public var id: String
    public var name: String
    public var members: [SearchScopeMember]

    public init(id: String = "", name: String = "", members: [SearchScopeMember] = []) {
        self.id = id
        self.name = name
        self.members = members
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decodeIfPresent(String.self, forKey: .id) ?? ""
        name = try c.decodeIfPresent(String.self, forKey: .name) ?? ""
        members = try c.decodeIfPresent([SearchScopeMember].self, forKey: .members) ?? []
    }
}

/// 一次查询真正传给核心的范围。sources 与 libraries 是并集语义，
/// 两者都空才表示「全部」——空聚合绝不能落到这个分支。
public struct SearchScopePlan: Equatable, Sendable {
    public let sources: [String]
    public let libraries: [String]
    public let title: String
    public let crossSource: Bool
    public let empty: Bool

    public init(sources: [String], libraries: [String], title: String,
                crossSource: Bool, empty: Bool) {
        self.sources = sources
        self.libraries = libraries
        self.title = title
        self.crossSource = crossSource
        self.empty = empty
    }
}

public enum SearchScopes {
    public static func find(_ settings: AppSettings, id: String?) -> SearchAggregate? {
        guard let id, !id.isEmpty else { return nil }
        return settings.searchAggregates.first { $0.id == id }
    }

    /// 聚合 id 只在本机唯一，不和已删的撞号。
    public static func newAggregateId(_ list: [SearchAggregate]) -> String {
        for i in 1... {
            let id = "agg\(i)"
            if list.allSatisfy({ $0.id != id }) { return id }
        }
        return "agg1"
    }

    public static func move(_ settings: inout AppSettings, id: String, delta: Int) {
        guard let index = settings.searchAggregates.firstIndex(where: { $0.id == id })
        else { return }
        let target = index + delta
        guard target >= 0, target < settings.searchAggregates.count else { return }
        let item = settings.searchAggregates.remove(at: index)
        settings.searchAggregates.insert(item, at: target)
    }

    /// 把设置里的范围翻成 Discover 参数。失效的范围（源 / 库 / 聚合被删）
    /// 退到全部；但「关闭跨源」时最多只查当前源，聚合与全部都不再跨源。
    public static func resolve(_ settings: AppSettings) -> SearchScopePlan {
        let scope = settings.searchScope
        let configured = Set(settings.sources.map(\.id))
        switch scope.kind {
        case SearchScopeKinds.source:
            if let sourceId = scope.sourceId, !sourceId.isEmpty, configured.contains(sourceId) {
                return SearchScopePlan(sources: [sourceId], libraries: [],
                                       title: sourceName(settings, sourceId),
                                       crossSource: false, empty: false)
            }
        case SearchScopeKinds.library:
            if let libraryId = scope.libraryId, !libraryId.isEmpty,
               let owner = scope.sourceId, !owner.isEmpty, configured.contains(owner) {
                let title = (scope.title?.trimmingCharacters(in: .whitespaces).isEmpty == false)
                    ? scope.title! : libraryId
                return SearchScopePlan(sources: [], libraries: [libraryId], title: title,
                                       crossSource: false, empty: false)
            }
        case SearchScopeKinds.aggregate:
            if !settings.disableCrossSource, let aggregate = find(settings, id: scope.aggregateId) {
                let sources = aggregate.members
                    .filter { ($0.libraryId ?? "").isEmpty && configured.contains($0.sourceId) }
                    .map(\.sourceId)
                let libraries = aggregate.members
                    .filter { !($0.libraryId ?? "").isEmpty && configured.contains($0.sourceId) }
                    .compactMap(\.libraryId)
                let uniqueSources = Array(Set(sources)).sorted()
                let uniqueLibraries = Array(Set(libraries)).sorted()
                if uniqueSources.isEmpty && uniqueLibraries.isEmpty {
                    return SearchScopePlan(sources: [], libraries: [], title: aggregate.name,
                                           crossSource: false, empty: true)
                }
                return SearchScopePlan(sources: uniqueSources, libraries: uniqueLibraries,
                                       title: aggregate.name, crossSource: true, empty: false)
            }
        default:
            break
        }
        if settings.disableCrossSource {
            guard let single = fallbackSource(settings, configured: configured) else {
                return SearchScopePlan(sources: [], libraries: [], title: "全部媒体库",
                                       crossSource: false, empty: true)
            }
            return SearchScopePlan(sources: [single], libraries: [],
                                   title: sourceName(settings, single),
                                   crossSource: false, empty: false)
        }
        return SearchScopePlan(sources: [], libraries: [], title: "所有媒体库",
                               crossSource: true, empty: false)
    }

    /// 关闭跨源时退到哪个源：上次选的 → 第一个配置过的。
    public static func fallbackSource(_ settings: AppSettings,
                                      configured: Set<String>? = nil) -> String? {
        let ids = configured ?? Set(settings.sources.map(\.id))
        if let last = settings.lastSourceId, !last.isEmpty, ids.contains(last) { return last }
        return settings.sources.first?.id
    }

    public static func sourceName(_ settings: AppSettings, _ id: String?) -> String {
        guard let id else { return "媒体源" }
        let name = settings.sources.first { $0.id == id }?.name ?? ""
        return name.trimmingCharacters(in: .whitespaces).isEmpty ? "媒体源" : name
    }

    /// 加载配置时收拾一遍：聚合成员去空去重，范围类型归一。
    public static func normalize(_ settings: inout AppSettings) {
        settings.searchAggregates = settings.searchAggregates
            .filter { !$0.id.isEmpty }
            .map { aggregate in
                var copy = aggregate
                let name = copy.name.trimmingCharacters(in: .whitespacesAndNewlines)
                copy.name = name.isEmpty ? "未命名聚合" : name
                var seen = Set<String>()
                copy.members = copy.members.filter { member in
                    guard !member.sourceId.isEmpty else { return false }
                    let key = member.sourceId + "\u{1f}" + (member.libraryId ?? "")
                    return seen.insert(key).inserted
                }
                return copy
            }
        let kind = settings.searchScope.kind
        if ![SearchScopeKinds.all, SearchScopeKinds.source,
              SearchScopeKinds.library, SearchScopeKinds.aggregate].contains(kind) {
            settings.searchScope.kind = SearchScopeKinds.all
        }
    }
}
