import Foundation
import XCTest
@testable import DvCore

final class CatalogModelsTests: XCTestCase {
    // MARK: - 核心统一外壳

    func testDiscoverEnvelopeDecodesCoreCamelCasePayload() throws {
        let json = """
        {"ok":true,"data":{"items":[
          {"id":"s1:c:12","title":"沙丘","kind":"movie","sourceId":"s1",
           "posterPath":"s1:catalog/12-abc","year":2021,"progress":0.25,
           "isFavorite":false,"isWatched":false,"resolution":"4K",
           "sources":[
             {"itemId":"s1:c:12","sourceId":"s1","sourceName":"115 网盘",
              "resolution":"4K","progress":0.25,"label":"Dune.2021.2160p.mkv","available":true}
           ],
           "tmdbId":"438631","imdbId":"tt1160419"}
        ],"total":1,"more":true,"errors":["夸克网盘：暂时无法读取，请重试"]}}
        """
        let result = try Core.decodeEnvelope(Discovery.self, from: json)
        XCTAssertEqual(result.total, 1)
        XCTAssertTrue(result.more)
        XCTAssertEqual(result.errors, ["夸克网盘：暂时无法读取，请重试"])
        let item = try XCTUnwrap(result.items.first)
        XCTAssertEqual(item.id, "s1:c:12")
        XCTAssertEqual(item.tmdbId, "438631")
        XCTAssertEqual(item.imdbId, "tt1160419")
        XCTAssertEqual(item.sources.count, 1)
        XCTAssertEqual(item.sources[0].label, "Dune.2021.2160p.mkv")
        XCTAssertTrue(item.sources[0].available)
    }

    func testCurrentVersionsEnvelopeAndMissingAvailabilityDefault() throws {
        let json = """
        {"ok":true,"data":[
          {"itemId":"s1:c:1","sourceId":"s1","sourceName":"115 网盘",
           "resolution":"1080p","progress":0.4,"label":"影片.1080p.mkv","available":true},
          {"itemId":"s2:c:9","sourceId":"s2","sourceName":"飞牛影视",
           "resolution":"4K","progress":0.0,"available":false,"label":"离线，请重新连接"}
        ]}
        """
        let rows = try Core.decodeEnvelope([ItemSource].self, from: json)
        XCTAssertEqual(rows.count, 2)
        XCTAssertEqual(rows[0].label, "影片.1080p.mkv")
        XCTAssertTrue(rows[0].available)
        XCTAssertFalse(rows[1].available)
        XCTAssertEqual(rows[1].label, "离线，请重新连接")

        let legacy = """
        {"ok":true,"data":[{"itemId":"a","sourceId":"a","sourceName":"A","progress":0}]}
        """
        let decoded = try Core.decodeEnvelope([ItemSource].self, from: legacy)
        XCTAssertTrue(decoded[0].available, "缺失 available 时按可用处理")
        XCTAssertNil(decoded[0].label)
    }

    func testEnvelopeErrorAndMissingDataThrowApiError() {
        XCTAssertThrowsError(try Core.decodeEnvelope(CatalogHome.self, from: "not json"))
        XCTAssertThrowsError(try Core.decodeEnvelope(CatalogHome.self,
                                                     from: #"{"ok":false,"error":"媒体库已移除"}"#)) { error in
            XCTAssertEqual((error as? ApiError)?.message, "媒体库已移除")
        }
        XCTAssertThrowsError(try Core.decodeEnvelope(CatalogHome.self,
                                                     from: #"{"ok":true,"data":null}"#)) { error in
            XCTAssertEqual((error as? ApiError)?.message, "核心没有返回数据")
        }
    }

    // MARK: - Catalog DTO

    func testCatalogPageNodeStructure() throws {
        let json = """
        {"nodes":[
          {"source":"s1","raw":"folder-1","name":"电影","kind":"folder",
           "itemId":"s1:d:folder-1:1","size":0,"modified":0,"thumb":""},
          {"source":"s1","raw":"file-1","name":"Dune.mkv","kind":"video",
           "itemId":"s1:f:file-1:1","size":5368709120,"modified":1700000000}
        ],"next":100}
        """
        let page = try JSONDecoder().decode(CatalogPage.self, from: Data(json.utf8))
        XCTAssertEqual(page.nodes.count, 2)
        XCTAssertEqual(page.next, 100)
        XCTAssertTrue(page.nodes[0].isFolder)
        XCTAssertEqual(page.nodes[1].size, 5_368_709_120)
        XCTAssertEqual(page.nodes[1].thumb, "")
    }

    func testCatalogHomeLibraryArtworkAndRulePrivateKey() throws {
        let json = """
        {"shortcuts":[
          {"id":7,"name":"电影目录","hidden":false,
           "node":{"source":"s1","raw":"101","name":"电影","kind":"folder",
                   "itemId":"s1:root","size":0,"modified":0}}
        ],"libraries":[
          {"id":3,"name":"电影库","count":42,
           "roots":[{"source":"s1","raw":"101","name":"电影","kind":"folder",
                     "itemId":"s1:root","size":0,"modified":0}],
           "mode":"movie","online":true,"partial":false,
           "rules":[{"node":{"source":"s1","raw":"202","name":"隐私","kind":"folder",
                             "itemId":"s1:d:202:x","size":0,"modified":0},
                     "excluded":false,"mode":"home","online":false,
                     "private":true,"recursive":false}],
           "posters":["s1:catalog/1-hash"],
           "artworks":[{"kind":"movie","poster":"s1:catalog/1-hash",
                        "backdrop":"s1:catalogb/1-hash"}]}
        ]}
        """
        let home = try JSONDecoder().decode(CatalogHome.self, from: Data(json.utf8))
        XCTAssertEqual(home.shortcuts.first?.id, 7)
        let library = try XCTUnwrap(home.libraries.first)
        XCTAssertEqual(library.id, 3)
        XCTAssertEqual(library.roots.first?.source, "s1")
        XCTAssertTrue(library.rules.first?.isPrivate == true)
        XCTAssertFalse(library.rules.first?.online ?? true)
        XCTAssertEqual(library.artworkPosters, ["s1:catalog/1-hash"])
        XCTAssertEqual(library.artworkPosters.count, 1)
    }

    func testCatalogListCountsAndRowDetails() throws {
        let json = """
        {"items":[
          {"node":{"source":"s1","raw":"file-1","name":"Dune.2021.mkv","kind":"video",
                   "itemId":"s1:f:file-1:x","size":1,"modified":0},
           "title":"沙丘","kind":"movie","poster":"/tmp/poster.jpg","state":"ok",
           "message":"","year":2021,"matchedId":438631,"posterLocked":false,
           "season":null,"episode":null,"missing":false,"group":"movie:438631",
           "asset":12,"revision":3,"locked":true,"tmdb":438631,"count":2,
           "details":{"title":"沙丘","episodeTitle":null,"tmdbId":438631,
                      "overview":"简介","rating":8.1,"stub":false}}
        ],"more":false,
        "counts":{"all":42,"movie":40,"tv":2,"home":0,"unmatched":1,"failed":1,"noPoster":3}}
        """
        let result = try JSONDecoder().decode(CatalogListResult.self, from: Data(json.utf8))
        let row = try XCTUnwrap(result.items.first)
        XCTAssertEqual(row.asset, 12)
        XCTAssertEqual(row.displayTitle(inSeries: false), "沙丘")
        XCTAssertEqual(row.details?.tmdbId, "438631")
        XCTAssertEqual(row.details?.overview, "简介")
        XCTAssertEqual(result.counts?.all, 42)
        XCTAssertEqual(result.counts?.value(for: "noPoster"), 3)
        XCTAssertEqual(row.tmdb, 438631)
    }

    func testCatalogPreferencesAndStatusDecode() throws {
        let prefsJSON = """
        {"inherit":false,
         "prefs":{"autoNew":false,"autoAdded":true,"read":"full","skipLocked":false,
                  "nfo":true,"localPoster":false,"language":"ja-JP","posterLanguage":"ja",
                  "fallback":"zh","last":"any","movieSize":"w500","tvSize":"w342",
                  "backdropSize":"original","stillSize":"original"},
         "online":true,"home":false}
        """
        let prefs = try JSONDecoder().decode(CatalogPreferences.self, from: Data(prefsJSON.utf8))
        XCTAssertFalse(prefs.inherit)
        XCTAssertTrue(prefs.online)
        XCTAssertFalse(prefs.prefs.autoNew)
        XCTAssertEqual(prefs.prefs.read, "full")
        XCTAssertEqual(prefs.prefs.movieSize, "w500")
        XCTAssertEqual(prefs.prefs.last, "any")

        let defaults = try JSONDecoder().decode(ScrapePreferences.self, from: Data("{}".utf8))
        XCTAssertTrue(defaults.autoNew)
        XCTAssertEqual(defaults.read, "low")
        XCTAssertEqual(defaults.posterLanguage, "zh")

        let status = try JSONDecoder().decode(CatalogStatus.self,
                                              from: Data(#"{"running":true,"message":"正在刮削","files":12,"dirs":3,"scraped":5}"#.utf8))
        XCTAssertTrue(status.running)
        XCTAssertEqual(status.statusText(), "正在刮削… · 已处理 5 项")
        let idle = CatalogStatus(running: false, message: "")
        XCTAssertEqual(idle.statusText(), "就绪")
    }

    func testProfileDisplayHelpers() throws {
        let profile = try JSONDecoder().decode(CatalogProfile.self, from: Data("""
        {"name":"138****0000","userId":"u-42","vip":true,
         "used":1610612736,"total":2147483648,"warning":"容量暂时无法刷新"}
        """.utf8))
        XCTAssertEqual(profile.accountText, "u-42")
        XCTAssertEqual(profile.membershipText, "VIP 会员")
        XCTAssertEqual(profile.capacityText, "1.5 GB / 2 GB")
        XCTAssertEqual(profile.capacityFraction, 0.75, accuracy: 0.0001)
        XCTAssertEqual(profile.warningText, "容量暂时无法刷新")

        let named = CatalogProfile(name: "小明", userId: "u-1", membership: "超级会员")
        XCTAssertEqual(named.accountText, "小明 · u-1")
        XCTAssertEqual(named.membershipText, "超级会员")
        XCTAssertNil(named.capacityText)
        XCTAssertNil(named.warningText)
    }

    func testTmdbCandidatePosterPreviewAndEmptyDecode() throws {
        let candidates = try JSONDecoder().decode(CatalogCandidates.self, from: Data("""
        {"items":[{"id":438631,"title":"沙丘","originalTitle":"Dune","year":2021,
                   "overview":"简介","rating":8.1,"posterPath":"/dune.jpg",
                   "originalLanguage":"en","backdropPath":"/dune-b.jpg"}]}
        """.utf8))
        XCTAssertEqual(candidates.items.first?.id, 438631)
        XCTAssertEqual(candidates.items.first?.year, 2021)
        XCTAssertEqual(candidates.items.first?.backdropPath, "/dune-b.jpg")

        let posters = try JSONDecoder().decode(CatalogPosters.self, from: Data("""
        {"items":[{"path":"/p1.jpg","language":"zh","width":2000,"height":3000,"rating":7.5}]}
        """.utf8))
        XCTAssertEqual(posters.items.first?.path, "/p1.jpg")
        XCTAssertEqual(posters.items.first?.language, "zh")

        let preview = try JSONDecoder().decode(CatalogPreview.self,
                                               from: Data(#"{"path":"/tmp/p.jpg"}"#.utf8))
        XCTAssertEqual(preview.path, "/tmp/p.jpg")
        let work = try JSONDecoder().decode(CatalogReadWork.self, from: Data("""
        {"changed":1,"details":{"title":"沙丘","tmdbId":438631},"poster":"/tmp/p.jpg"}
        """.utf8))
        XCTAssertEqual(work.changed, 1)
        XCTAssertEqual(work.details?.tmdbId, "438631")
        XCTAssertEqual(work.poster, "/tmp/p.jpg")
        XCTAssertNoThrow(try JSONDecoder().decode(CatalogEmpty.self, from: Data("{}".utf8)))
    }

    func testNodeInfoAndRootNode() {
        let node = CatalogNode(source: "s", raw: "0", name: "网盘", kind: "folder",
                               itemId: "s:root", size: 1_073_741_824, modified: 0)
        XCTAssertEqual(CatalogFormat.fileSize(node.size), "1 GB")
        XCTAssertEqual(CatalogFormat.nodeInfo(node), "1 GB")
        let source = SourceConfig(id: "s", name: "我的 115", kind: "p115", base: "",
                                  rootId: "9")
        let root = CatalogNode.root(for: source)
        XCTAssertEqual(root.raw, "9")
        XCTAssertEqual(root.kind, "folder")
        XCTAssertEqual(root.itemId, "s:root")
        XCTAssertEqual(root.jsonObject["source"] as? String, "s")
        let emptySource = SourceConfig(id: "q", name: "夸克", kind: "quark", base: "")
        XCTAssertEqual(CatalogNode.root(for: emptySource).raw, "0")
    }

    func testIndexedCloudIdsBypassRule() {
        XCTAssertTrue(CatalogIDs.isIndexedCloudItem("src:c:12"))
        XCTAssertTrue(CatalogIDs.isIndexedCloudItem("src:s:3:Z3JvdXA"))
        XCTAssertTrue(CatalogIDs.isIndexedCloudItem("src:f:raw:name"))
        XCTAssertFalse(CatalogIDs.isIndexedCloudItem("src:root"))
        XCTAssertFalse(CatalogIDs.isIndexedCloudItem("emby-1"))
    }


    // MARK: - C ABI 包装（真实核心，不联网）

    func testCatalogCallRoundTripThroughCore() async throws {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("dvplayer-catalog-test-\(UUID().uuidString)",
                                    isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let home = try await Core.catalog([
            "dir": dir.path,
            "sources": [],
            "query": ["op": "home"],
            "tmdbKey": "",
            "proxy": "",
            "prefs": [String: Any](),
        ], as: CatalogHome.self)
        XCTAssertTrue(home.libraries.isEmpty)
        XCTAssertTrue(home.shortcuts.isEmpty)
    }

    func testDiscoverAndCurrentVersionsWrappersThroughCore() async throws {
        guard let core = Core() else {
            return XCTFail("无法初始化共享核心")
        }
        let result = try await core.discover(query: "", sources: [], libraries: [],
                                             offset: 0, limit: 10)
        XCTAssertTrue(result.items.isEmpty)
        XCTAssertEqual(result.total, 0)
        XCTAssertFalse(result.more)
        XCTAssertTrue(result.errors.isEmpty)
        do {
            _ = try await core.currentVersions("no-such-source:c:1")
            XCTFail("不存在的条目应返回错误")
        } catch let error as ApiError {
            XCTAssertFalse(error.message.isEmpty)
        }
    }

    // MARK: - 纯状态助手

    func testSearchScopeResolution() {
        var settings = AppSettings()
        let a = SourceConfig(id: "a", name: "115 网盘", kind: "p115", base: "")
        let b = SourceConfig(id: "b", name: "飞牛", kind: "fnos", base: "http://x")
        settings.sources = [a, b]
        XCTAssertEqual(SearchScopes.resolve(settings),
                       SearchScopePlan(sources: [], libraries: [], title: "所有媒体库",
                                       crossSource: true, empty: false))

        settings.searchScope = SearchScopeSelection(kind: SearchScopeKinds.source, sourceId: "a")
        XCTAssertEqual(SearchScopes.resolve(settings),
                       SearchScopePlan(sources: ["a"], libraries: [], title: "115 网盘",
                                       crossSource: false, empty: false))

        settings.searchScope = SearchScopeSelection(kind: SearchScopeKinds.library,
                                                    sourceId: "a", libraryId: "catalog:3",
                                                    title: "电影库")
        XCTAssertEqual(SearchScopes.resolve(settings),
                       SearchScopePlan(sources: [], libraries: ["catalog:3"], title: "电影库",
                                       crossSource: false, empty: false))

        settings.searchAggregates = [SearchAggregate(id: "agg1", name: "合计", members: [
            SearchScopeMember(sourceId: "a", libraryId: nil, title: "整个源"),
            SearchScopeMember(sourceId: "a", libraryId: nil, title: "重复"),
            SearchScopeMember(sourceId: "b", libraryId: "fnos:1", title: "库"),
            SearchScopeMember(sourceId: "gone", libraryId: nil, title: "失效"),
        ])]
        settings.searchScope = SearchScopeSelection(kind: SearchScopeKinds.aggregate,
                                                    aggregateId: "agg1", title: "合计")
        XCTAssertEqual(SearchScopes.resolve(settings),
                       SearchScopePlan(sources: ["a"], libraries: ["fnos:1"], title: "合计",
                                       crossSource: true, empty: false))

        settings.searchScope = SearchScopeSelection(kind: SearchScopeKinds.aggregate,
                                                    aggregateId: "missing")
        settings.disableCrossSource = true
        settings.lastSourceId = "a"
        XCTAssertEqual(SearchScopes.resolve(settings),
                       SearchScopePlan(sources: ["a"], libraries: [], title: "115 网盘",
                                       crossSource: false, empty: false))
        settings.lastSourceId = "gone"
        XCTAssertEqual(SearchScopes.resolve(settings).sources, ["a"])

        settings.searchAggregates = [SearchAggregate(id: "agg2", name: "空", members: [])]
        settings.disableCrossSource = false
        settings.searchScope = SearchScopeSelection(kind: SearchScopeKinds.aggregate,
                                                    aggregateId: "agg2")
        XCTAssertTrue(SearchScopes.resolve(settings).empty)
    }

    func testVersionPrefsPriorityAndAsk() {
        let rows = [
            ItemSource(itemId: "cur", sourceId: "a", sourceName: "A", resolution: "1080p",
                       progress: 0.5, label: "cur", available: true),
            ItemSource(itemId: "other", sourceId: "b", sourceName: "B", resolution: "4K",
                       progress: 0.2, label: "other", available: true),
            ItemSource(itemId: "offline", sourceId: "c", sourceName: "C",
                       progress: 0.9, label: "离线，请重新连接", available: false),
        ]
        let explicit = VersionPrefs.choose(rows: rows, scope: "movie:x",
                                           currentItemId: "cur", resumeItemId: "other",
                                           explicitPick: rows[1], mode: .auto,
                                           preferredSourceId: nil, remembered: rows[0])
        XCTAssertEqual(explicit.row.itemId, "other")
        XCTAssertEqual(explicit.reason, .explicit)

        let resume = VersionPrefs.choose(rows: rows, scope: "movie:x",
                                         currentItemId: "cur", resumeItemId: "other",
                                         mode: .auto, preferredSourceId: nil,
                                         remembered: rows[0])
        XCTAssertEqual(resume.row.itemId, "other")
        XCTAssertEqual(resume.reason, .resume)
        XCTAssertFalse(resume.ask)

        let remembered = VersionPrefs.choose(rows: rows, scope: "movie:x",
                                             currentItemId: "cur", resumeItemId: nil,
                                             mode: .auto, preferredSourceId: nil,
                                             remembered: rows[1])
        XCTAssertEqual(remembered.row.itemId, "other")
        XCTAssertEqual(remembered.reason, .remembered)

        let progressed = VersionPrefs.choose(rows: rows, scope: "movie:x",
                                             currentItemId: "none", resumeItemId: nil,
                                             mode: .auto, preferredSourceId: nil,
                                             remembered: nil)
        XCTAssertEqual(progressed.row.itemId, "cur")
        XCTAssertEqual(progressed.reason, .progress)

        let zeroProgress = rows.map { row -> ItemSource in
            var copy = row
            copy.progress = 0
            return copy
        }
        let preferred = VersionPrefs.choose(rows: zeroProgress, scope: "movie:x",
                                            currentItemId: "none", resumeItemId: nil,
                                            mode: .source, preferredSourceId: "b",
                                            remembered: nil)
        XCTAssertEqual(preferred.row.itemId, "other")
        XCTAssertEqual(preferred.reason, .preferred)

        let asked = VersionPrefs.choose(rows: rows, scope: "movie:x",
                                        currentItemId: "cur", resumeItemId: nil,
                                        mode: .ask, preferredSourceId: nil,
                                        remembered: nil)
        XCTAssertTrue(asked.ask)
        XCTAssertEqual(asked.row.itemId, "cur")

        let resumedNoAsk = VersionPrefs.choose(rows: rows, scope: "movie:x",
                                               currentItemId: "cur", resumeItemId: "other",
                                               mode: .ask, preferredSourceId: nil,
                                               remembered: nil)
        XCTAssertFalse(resumedNoAsk.ask)

        let allUnavailable = [rows[2]]
        let fallback = VersionPrefs.choose(rows: allUnavailable, scope: "movie:x",
                                           currentItemId: "cur", resumeItemId: nil,
                                           mode: .ask, preferredSourceId: nil,
                                           remembered: nil)
        XCTAssertEqual(fallback.row.itemId, "offline")
        XCTAssertFalse(fallback.ask)

        XCTAssertEqual(
            VersionPrefs.scope(kind: "movie", tmdbId: "438631", imdbId: nil,
                               title: "沙丘", year: 2021),
            "movie:tmdb:438631")
        XCTAssertEqual(
            VersionPrefs.scope(kind: "series", tmdbId: nil, imdbId: "tt1",
                               title: "剧", year: 2020, season: 0, episode: 2),
            "episode:imdb:tt1:0:2")
    }

    func testVersionCacheOfflineRowsExpireAndStripProgress() {
        let cache = VersionCache()
        cache.reset()
        cache.bind([
            SourceConfig(id: "emby", name: "Emby", kind: "emby", base: "http://x"),
            SourceConfig(id: "p115", name: "115", kind: "p115", base: ""),
        ])
        XCTAssertFalse(cache.knownSource("p115"))
        let row = ItemSource(itemId: "emby:c:1", sourceId: "emby", sourceName: "Emby",
                             resolution: "4K", progress: 0.6, label: "Dune.mkv",
                             available: true)
        let now: TimeInterval = 1_000_000
        cache.remember(sourceId: "emby", tmdbId: "438631", imdbId: nil, year: "2021",
                       rows: [row], now: now)
        let offline = cache.offlineRows(sourceId: "emby", tmdbId: "438631",
                                        imdbId: nil, year: "2021", now: now + 60)
        XCTAssertEqual(offline?.count, 1)
        XCTAssertFalse(offline![0].available)
        XCTAssertEqual(offline![0].label, "离线，请重新连接")
        XCTAssertEqual(offline![0].progress, 0)
        XCTAssertNil(cache.offlineRows(sourceId: "emby", tmdbId: "438631",
                                       imdbId: nil, year: "2021", now: now + 31 * 60))
        XCTAssertNil(cache.offlineRows(sourceId: "emby", tmdbId: nil, imdbId: nil,
                                       year: "2021", now: now))
    }
}
