import Foundation
import DvCore

/// 网盘媒体库（catalog）的唯一调用入口。
///
/// 负责把本机应用数据目录、p115 / 夸克源配置（凭据只从 Keychain 读取，绝不
/// 写日志 / 落盘）和全局刮削偏好拼成核心要求的请求体；所有业务动作都走真实
/// 共享核心 `dv_catalog_call`，不造 UI 假数据。
@MainActor
enum MacCatalogClient {
    /// 修改类操作成功后触发已有 v2 同步去抖上传（和设置页编辑同一套）。
    private static let mutatingOps: Set<String> = [
        "create", "remove", "bind", "unbind", "match", "unlock", "pin",
        "shortcut", "savePreferences", "applyMatch", "applyPoster", "scan", "scrape",
    ]

    static func sourcesPayload(settings: AppSettings) -> [[String: Any]] {
        settings.sources
            .filter { $0.kind == "p115" || $0.kind == "quark" }
            .map { source in
                var row: [String: Any] = [
                    "id": source.id,
                    "name": source.name,
                    "kind": source.kind,
                    "base": source.base,
                    "proxy": source.proxy ?? "",
                    "dataDir": settings.directoryPath,
                    "rootId": source.rootId ?? "",
                ]
                if let account = source.account, !account.isEmpty {
                    row["account"] = account
                }
                // 凭据只在内存里交给核心；请求完成后不保留、不打印。
                if let credential = CloudCredentialStore.load(sourceId: source.id),
                   !credential.isEmpty {
                    row["credential"] = credential
                }
                return row
            }
    }

    static func payload(settings: AppSettings, query: [String: Any]) -> [String: Any] {
        [
            "dir": settings.directoryPath,
            "sources": sourcesPayload(settings: settings),
            "query": query,
            "tmdbKey": settings.tmdbApiKey ?? "",
            "proxy": settings.tmdbProxy ?? "",
            "prefs": settings.effectiveScrapePreferences.dictionary,
        ]
    }

    /// 发一个 catalog 调用；`scheduleSync` 为 true 且 op 属于修改类时触发本地同步。
    static func call<T: Decodable>(state: AppState, query: [String: Any],
                                   as type: T.Type) async throws -> T {
        let settings = state.settings
        let body = payload(settings: settings, query: query)
        let op = query["op"] as? String ?? ""
        let result = try await Core.catalog(body, as: T.self)
        if mutatingOps.contains(op) {
            SyncAutoRunner.scheduleLocalChange(state: state)
        }
        return result
    }

    // MARK: - 账号资料 / 目录

    static func profile(state: AppState, sourceId: String, kind: String,
                        refresh: Bool = false) async throws -> CatalogProfile {
        var query: [String: Any] = ["op": "profile", "source": sourceId, "kind": kind]
        if refresh { query["refresh"] = true }
        return try await call(state: state, query: query, as: CatalogProfile.self)
    }

    static func page(state: AppState, node: CatalogNode, cursor: UInt64 = 0,
                     limit: Int = 100, sort: String = "name",
                     descending: Bool = false, refresh: Bool = false) async throws -> CatalogPage {
        var query: [String: Any] = [
            "op": "page", "node": node.jsonObject, "cursor": cursor,
            "limit": limit, "sort": sort, "descending": descending,
        ]
        if refresh { query["refresh"] = true }
        return try await call(state: state, query: query, as: CatalogPage.self)
    }

    static func home(state: AppState) async throws -> CatalogHome {
        try await call(state: state, query: ["op": "home"], as: CatalogHome.self)
    }

    static func list(state: AppState, id: Int64, kind: String = "all",
                     status: String = "all", search: String = "",
                     group: String? = nil, offset: Int = 0,
                     limit: Int = 60) async throws -> CatalogListResult {
        var query: [String: Any] = [
            "op": "list", "id": id, "kind": kind, "status": status,
            "search": search, "offset": offset, "limit": limit,
        ]
        if let group, !group.isEmpty { query["group"] = group }
        return try await call(state: state, query: query, as: CatalogListResult.self)
    }

    // MARK: - 媒体库管理

    static func create(state: AppState, name: String, mode: String,
                       roots: [CatalogNode], online: Bool,
                       rules: [CatalogRule]) async throws -> CatalogAck {
        let query: [String: Any] = [
            "op": "create", "name": name, "mode": mode,
            "roots": roots.map(\.jsonObject), "online": online,
            "rules": rules.map(\.jsonObject),
        ]
        return try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func scan(state: AppState, id: Int64, node: CatalogNode? = nil,
                     initial: Bool = false) async throws -> CatalogAck {
        var query: [String: Any] = ["op": "scan", "id": id]
        if initial { query["initial"] = true }
        if let node { query["node"] = node.jsonObject }
        return try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func scrape(state: AppState, id: Int64, node: CatalogNode? = nil,
                       mode: String) async throws -> CatalogAck {
        var query: [String: Any] = ["op": "scrape", "id": id, "mode": mode]
        if let node { query["node"] = node.jsonObject }
        return try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func status(state: AppState, id: Int64) async throws -> CatalogStatus {
        try await call(state: state, query: ["op": "status", "id": id], as: CatalogStatus.self)
    }

    static func cancel(state: AppState, id: Int64) async throws -> CatalogStatus {
        try await call(state: state, query: ["op": "cancel", "id": id], as: CatalogStatus.self)
    }

    static func preferences(state: AppState, id: Int64) async throws -> CatalogPreferences {
        try await call(state: state, query: ["op": "preferences", "id": id],
                       as: CatalogPreferences.self)
    }

    static func savePreferences(state: AppState, id: Int64, online: Bool,
                                inherit: Bool, prefs: ScrapePreferences) async throws -> CatalogPreferences {
        let query: [String: Any] = [
            "op": "savePreferences", "id": id, "online": online,
            "inherit": inherit, "prefs": prefs.dictionary,
        ]
        return try await call(state: state, query: query, as: CatalogPreferences.self)
    }

    static func bind(state: AppState, id: Int64, node: CatalogNode) async throws {
        _ = try await call(state: state,
                           query: ["op": "bind", "id": id, "node": node.jsonObject],
                           as: CatalogAck.self)
    }

    static func unbind(state: AppState, id: Int64, node: CatalogNode) async throws {
        _ = try await call(state: state,
                           query: ["op": "unbind", "id": id, "node": node.jsonObject],
                           as: CatalogAck.self)
    }

    static func remove(state: AppState, id: Int64) async throws {
        _ = try await call(state: state, query: ["op": "remove", "id": id],
                           as: CatalogAck.self)
    }

    // MARK: - 快捷入口

    static func pin(state: AppState, node: CatalogNode) async throws {
        _ = try await call(state: state, query: ["op": "pin", "node": node.jsonObject],
                           as: CatalogAck.self)
    }

    static func shortcut(state: AppState, id: Int64, action: String,
                         name: String? = nil, node: CatalogNode? = nil) async throws {
        var query: [String: Any] = ["op": "shortcut", "id": id, "action": action]
        if let name { query["name"] = name }
        if let node { query["node"] = node.jsonObject }
        _ = try await call(state: state, query: query, as: CatalogAck.self)
    }

    // MARK: - 匹配 / 海报 / 刮削

    static func match(state: AppState, id: Int64, asset: Int64, revision: Int64,
                      name: String, kind: String, tmdb: Int64? = nil) async throws {
        var query: [String: Any] = [
            "op": "match", "id": id, "asset": asset, "revision": revision,
            "name": name, "kind": kind,
        ]
        if let tmdb { query["tmdb"] = tmdb }
        _ = try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func unlock(state: AppState, id: Int64, asset: Int64, revision: Int64) async throws {
        let query: [String: Any] = [
            "op": "unlock", "id": id, "asset": asset, "revision": revision,
        ]
        _ = try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func searchTmdb(state: AppState, id: Int64, asset: Int64? = nil,
                           kind: String, title: String, year: Int? = nil,
                           tmdb: Int64? = nil) async throws -> [TmdbCandidate] {
        var query: [String: Any] = [
            "op": "searchTmdb", "id": id, "kind": kind, "title": title,
        ]
        if let asset { query["asset"] = asset }
        if let year { query["year"] = year }
        if let tmdb { query["tmdb"] = tmdb }
        return try await call(state: state, query: query, as: CatalogCandidates.self).items
    }

    static func posters(state: AppState, id: Int64, asset: Int64? = nil,
                        kind: String, tmdb: Int64, refresh: Bool = false) async throws -> [PosterCandidate] {
        var query: [String: Any] = [
            "op": "posters", "id": id, "kind": kind, "tmdb": tmdb,
        ]
        if let asset { query["asset"] = asset }
        if refresh { query["refresh"] = true }
        return try await call(state: state, query: query, as: CatalogPosters.self).items
    }

    static func applyMatch(state: AppState, id: Int64, asset: Int64, revision: Int64,
                           kind: String, tmdb: Int64, artwork: Bool,
                           lockMatch: Bool, wholeGroup: Bool) async throws {
        let query: [String: Any] = [
            "op": "applyMatch", "id": id, "asset": asset, "revision": revision,
            "kind": kind, "tmdb": tmdb, "artwork": artwork,
            "lockMatch": lockMatch, "wholeGroup": wholeGroup,
        ]
        _ = try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func applyPoster(state: AppState, id: Int64, asset: Int64, revision: Int64,
                            kind: String, tmdb: Int64, path: String?,
                            wholeGroup: Bool) async throws {
        var query: [String: Any] = [
            "op": "applyPoster", "id": id, "asset": asset, "revision": revision,
            "kind": kind, "tmdb": tmdb, "wholeGroup": wholeGroup,
        ]
        if let path, !path.isEmpty { query["path"] = path }
        _ = try await call(state: state, query: query, as: CatalogAck.self)
    }

    static func preview(state: AppState, id: Int64, path: String,
                        asset: Int64? = nil, refresh: Bool = false) async throws -> String {
        var query: [String: Any] = ["op": "preview", "id": id, "path": path]
        if let asset { query["asset"] = asset }
        if refresh { query["refresh"] = true }
        return try await call(state: state, query: query, as: CatalogPreview.self).path
    }

    static func readWork(state: AppState, id: Int64, asset: Int64,
                         refresh: Bool = false) async throws -> CatalogReadWork {
        var query: [String: Any] = ["op": "readWork", "id": id, "asset": asset]
        if refresh { query["refresh"] = true }
        return try await call(state: state, query: query, as: CatalogReadWork.self)
    }

}

extension AppSettings {
    /// 应用数据目录路径（catalog `dir`）。
    var directoryPath: String { AppSettings.directory.path }
}
