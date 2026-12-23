import XCTest

@testable import DvCore
@testable import DvPlayer

/// 「继续观看」记录进详情的入口 id 判定（AppState.continueDetailId）。
///
/// Emby 等源的 ParentId 恒为条目所在的库 / 目录：电影记录也带着「电影」库根的
/// id。旧逻辑一律 `parentId ?? seriesId ?? itemId`，电影记录会跳进库根，
/// 详情页把 folder 渲染成目录浏览器——看起来就是「点继续观看跳到了媒体库列表」。
/// 这里用真实记录形态（首页落盘快照里的三条）钉住两类记录的分叉：
/// - 电影 / 单视频：取记录自己（itemId）；
/// - 单集 / 季：跟着 parentId（季 / 剧）走，由详情页上溯整部剧。
final class ContinueDetailTargetTests: XCTestCase {

    private let source = "CFAA392A-FFED-49FD-BFE0-F331C1DCFD0B"

    private func record(itemId: String,
                        parentId: String? = nil,
                        seriesId: String? = nil,
                        seasonNumber: Int? = nil,
                        episodeNumber: Int? = nil) -> PlayRecord {
        PlayRecord(itemId: itemId, title: itemId, sourceId: source,
                   seriesTitle: nil, parentId: parentId, seriesId: seriesId,
                   seasonNumber: seasonNumber, episodeNumber: episodeNumber,
                   posterPath: nil, backdropPath: nil,
                   positionSeconds: 0, durationSeconds: 1000,
                   lastPlayed: 1)
    }

    // MARK: 电影 / 单视频：取记录自己，不跟库 / 目录父级

    func testMovieRecordOpensItselfNotLibraryRoot() {
        // 「夜王」真实形态：Emby 电影记录，parentId = 「电影」库根（:7），
        // 没有季 / 集号。入口必须是影片自己（:16），不是库根。
        let movie = record(itemId: "\(source):16", parentId: "\(source):7")
        XCTAssertEqual(AppState.continueDetailId(for: movie), "\(source):16")
    }

    func testSecondMovieRecordSameShape() {
        // 「给阿嬷的情书」同形态（:24，父级同为库根 :7）：两条电影记录
        // 走同一个分支，都不许跳库列表。
        let movie = record(itemId: "\(source):24", parentId: "\(source):7")
        XCTAssertEqual(AppState.continueDetailId(for: movie), "\(source):24")
    }

    func testVideoRecordWithoutEpisodeNumbersOpensItself() {
        // 单视频（音乐录像等）：父级是目录、没有季 / 集号，取自己。
        let video = record(itemId: "\(source):30", parentId: "\(source):7")
        XCTAssertEqual(AppState.continueDetailId(for: video), "\(source):30")
    }

    func testLocalRecordWithoutParentOpensItself() {
        // 本地源记录：没有 parentId / seriesId / 季集号，就是它自己。
        let local = record(itemId: "4AA6443E-3560-455F-AF4F-B22E802750BE:f/test.mp4")
        XCTAssertEqual(AppState.continueDetailId(for: local),
                       "4AA6443E-3560-455F-AF4F-B22E802750BE:f/test.mp4")
    }

    // MARK: 单集 / 季：跟着季 / 剧父级走，详情页上溯

    func testEpisodeRecordFollowsSeasonParent() {
        // 「食贫道·第 3 集」真实形态：parentId = 季（:42），seriesId = 剧（:41）。
        // 入口跳季（:42），由详情页上溯到整部剧并选中这一季——与修复前同口径。
        let episode = record(itemId: "\(source):59",
                             parentId: "\(source):42",
                             seriesId: "\(source):41",
                             seasonNumber: 1, episodeNumber: 3)
        XCTAssertEqual(AppState.continueDetailId(for: episode), "\(source):42")
    }

    func testBlankParentFallsBackToSeries() {
        // 自定义源 meta 缺字段时可能给出空串：按「没带父级」处理，
        // 退到剧 id，别把空 id 带进详情（Android blankParentFallsBackToSeries 同一用例）。
        let episode = record(itemId: "\(source):59",
                             parentId: "",
                             seriesId: "\(source):41",
                             seasonNumber: 1, episodeNumber: 3)
        XCTAssertEqual(AppState.continueDetailId(for: episode), "\(source):41")
    }

    func testEpisodeWithoutParentFallsBackToSeries() {
        // 单集记录没带 parentId（个别源只给 seriesId）：退回剧 id。
        let episode = record(itemId: "\(source):59",
                             seriesId: "\(source):41",
                             seasonNumber: 1, episodeNumber: 3)
        XCTAssertEqual(AppState.continueDetailId(for: episode), "\(source):41")
    }

    func testSeasonRecordFollowsSeriesParent() {
        // 季记录（有季号、无集号）：parentId 是剧，直接跟着走。
        let season = record(itemId: "\(source):42",
                            parentId: "\(source):41",
                            seriesId: "\(source):41",
                            seasonNumber: 1, episodeNumber: nil)
        XCTAssertEqual(AppState.continueDetailId(for: season), "\(source):41")
    }

    func testEpisodeWithoutAnyParentOpensItself() {
        // 单集记录什么父级都没带：取自己（详情页照样能从单集上溯到剧）。
        let episode = record(itemId: "\(source):59", episodeNumber: 3)
        XCTAssertEqual(AppState.continueDetailId(for: episode), "\(source):59")
    }

    // MARK: 观看分段行 body：与继续观看卡同一条入口规则

    func testWatchRowMovieRecordOpensItself() {
        // 观看分段的行 body 点击走同一条 continueDetailId：电影行（父级=库根）
        // 进影片自己，不许进库列表。
        let movie = record(itemId: "\(source):24", parentId: "\(source):7")
        XCTAssertEqual(AppState.continueDetailId(for: movie), "\(source):24")
    }

    func testWatchRowEpisodeRecordFollowsSeasonParent() {
        // 观看分段的单集行（S01E03 形态）：入口跳季，详情页上溯整部剧。
        let episode = record(itemId: "\(source):59",
                             parentId: "\(source):42",
                             seriesId: "\(source):41",
                             seasonNumber: 1, episodeNumber: 3)
        XCTAssertEqual(AppState.continueDetailId(for: episode), "\(source):42")
    }
}