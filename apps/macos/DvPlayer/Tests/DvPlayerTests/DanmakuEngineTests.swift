import XCTest
import DvCore
@testable import DvPlayer

final class DanmakuEngineTests: XCTestCase {
    private func comment(_ time: Double, mode: Int = 1, size: Int = 25,
                         color: Int = 0xFFFFFF, text: String = "弹幕") -> DanmakuComment {
        DanmakuComment(time: time, mode: mode, size: size, color: color, text: text)
    }

    private func settings(area: Int = 100) -> DanmakuSettings {
        var value = DanmakuSettings()
        value.areaPercent = area
        return value
    }

    func testAssImportParsesModesColorsAndText() throws {
        let ass = """
        [Script Info]
        ScriptType: v4.00+
        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:03.50,0:00:12.00,DM,,0,0,0,,{\\move(1920,100,-400,100)\\c&H0000FF&\\fs30}红色滚动\\N第二行
        Dialogue: 0,0:01:02.25,0:01:06.25,DM,,0,0,0,,{\\an8}顶部
        Dialogue: 0,0:02:00.00,0:02:04.00,DM,,0,0,0,,{\\an2}底部
        """
        let comments = try DanmakuImport.parse(fileName: "弹幕.ass", data: Data(ass.utf8))
        XCTAssertEqual(comments.count, 3)
        XCTAssertEqual(comments[0].time, 3.5, accuracy: 0.001)
        XCTAssertEqual(comments[0].mode, 1)
        XCTAssertEqual(comments[0].color, 0xFF0000)
        XCTAssertEqual(comments[0].size, 30)
        XCTAssertEqual(comments[0].text, "红色滚动 第二行")
        XCTAssertEqual(comments[1].mode, 5)
        XCTAssertEqual(comments[1].time, 62.25, accuracy: 0.001)
        XCTAssertEqual(comments[2].mode, 4)
    }

    func testXmlAndJsonImport() throws {
        let xml = "<i><d p=\"1.5,1,25,16777215,0,0,0,0\">第一条</d></i>"
        XCTAssertEqual(try DanmakuImport.parse(fileName: "a.xml", data: Data(xml.utf8))
            .first?.text, "第一条")

        let json = "{\"comments\":[{\"p\":\"2.0,5,16711680,0\",\"m\":\"顶部\"}]}"
        let parsed = try DanmakuImport.parse(fileName: "a.json", data: Data(json.utf8))
        XCTAssertEqual(parsed.first?.mode, 5)
        XCTAssertEqual(parsed.first?.color, 0xFF0000)
    }

    func testBrokenImportThrows() {
        XCTAssertThrowsError(try DanmakuImport.parse(fileName: "a.xml",
                                                     data: Data("not a danmaku file".utf8)))
        XCTAssertThrowsError(try DanmakuImport.parse(fileName: "a.ass", data: Data()))
    }

    func testLayoutAppliesDisplaySettings() {
        var filtered = settings()
        filtered.showTop = false
        filtered.blockKeywords = ["屏蔽"]
        filtered.delaySeconds = 3
        filtered.lanes = 2
        filtered.opacityPercent = 50
        filtered.strokeWidth = 4
        filtered.font = .serif
        let comments = [
            comment(1, mode: 5, text: "顶部"),
            comment(1, mode: 1, text: "屏蔽词"),
            comment(2, mode: 1, text: "留下"),
            comment(2, mode: 4, text: "底部"),
        ]
        let plan = DanmakuAss.buildDetailed(comments, settings: filtered)
        let ass = plan.ass
        XCTAssertFalse(ass.contains("顶部"))
        XCTAssertFalse(ass.contains("屏蔽词"))
        XCTAssertTrue(ass.contains("留下"))
        XCTAssertTrue(ass.contains("底部"))
        XCTAssertEqual(plan.stats.lanes, 2)
        XCTAssertTrue(ass.contains("&H7FFFFFFF"))
        XCTAssertTrue(ass.contains("Songti SC"))
        XCTAssertTrue(ass.contains(",1,4,0,7,"))
        // 延迟 3 秒：第 1 秒的弹幕排到第 4 秒之后。
        let scroll = plan.stats.events.filter { !$0.fixed }
        XCTAssertTrue(scroll.contains { $0.start >= 3 })
    }

    func testFixedToScrollConvertsModes() {
        var converted = settings()
        converted.fixedToScroll = true
        let ass = DanmakuAss.build([
            comment(1, mode: 5, text: "顶部"),
            comment(1, mode: 4, text: "底部"),
        ], settings: converted)
        XCTAssertEqual(ass.components(separatedBy: "\\move(").count - 1, 2)
        XCTAssertFalse(ass.contains("\\an8"))
        XCTAssertFalse(ass.contains("\\an2"))
    }

    func testYearPreferenceOrdersCandidates() {
        let animes: [[String: Any]] = [
            ["animeTitle": "某剧", "year": "2019",
             "episodes": [["episodeId": 19, "episodeTitle": "第1话"]]],
            ["animeTitle": "某剧", "year": "2013",
             "episodes": [["episodeId": 13, "episodeTitle": "第1话"]]],
        ]
        XCTAssertEqual(DanmakuMatch.episodeId(from: animes, episode: 1, preferYear: nil), 19)
        XCTAssertEqual(DanmakuMatch.episodeId(from: animes, episode: 1, preferYear: 2014), 13)
        // 没有一条带年份时维持原顺序。
        let noYear: [[String: Any]] = [
            ["animeTitle": "A", "episodes": [["episodeId": 1]]],
            ["animeTitle": "B", "year": "2013", "episodes": [["episodeId": 2]]],
        ]
        XCTAssertEqual(DanmakuMatch.episodeId(from: noYear, episode: 1, preferYear: 2013), 2)
        XCTAssertEqual(DanmakuMatch.episodeId(from: noYear, episode: 1, preferYear: 2020), 1)
    }

    func testMovieYearPreference() {
        let animes: [[String: Any]] = [
            ["animeTitle": "某剧场版", "type": "movie", "year": "2020",
             "episodes": [["episodeId": 20]]],
            ["animeTitle": "某剧场版", "type": "movie", "year": "2010",
             "episodes": [["episodeId": 10]]],
        ]
        XCTAssertEqual(DanmakuMatch.movieEpisodeId(from: animes, title: "某剧场版",
                                                   preferYear: 2010), 10)
        XCTAssertEqual(DanmakuMatch.movieEpisodeId(from: animes, title: "某剧场版",
                                                   preferYear: nil), 20)
    }

    func testSearchResultsFlatten() {
        let animes: [[String: Any]] = [
            ["animeTitle": "某剧", "year": "2024",
             "episodes": [["episodeId": 1, "episodeTitle": "第1话"],
                          ["episodeId": 2, "episodeTitle": "第2话"]]],
            ["animeTitle": "另一部", "episodes": [["episodeId": 3, "episodeTitle": "上"]]],
        ]
        let results = DanmakuMatch.searchResults(from: animes, preferYear: 2024)
        XCTAssertEqual(results.count, 3)
        XCTAssertEqual(results[0], DanmakuSearchResult(animeTitle: "某剧", year: 2024,
                                                       episodeTitle: "第1话", episodeId: 1))
        XCTAssertNil(results[2].year)
    }

    func testFingerprintTracksDisplaySettings() {
        let base = settings()
        XCTAssertEqual(DanmakuAss.fingerprint(base), DanmakuAss.fingerprint(base))
        var changed = base
        changed.strokeWidth += 1
        XCTAssertNotEqual(DanmakuAss.fingerprint(base), DanmakuAss.fingerprint(changed))
        var delayed = base
        delayed.delaySeconds = 5
        XCTAssertNotEqual(DanmakuAss.fingerprint(base), DanmakuAss.fingerprint(delayed))
    }

    func testTypeFilterBeforeFixedToScroll() {
        var value = settings()
        value.showTop = false
        value.fixedToScroll = true
        XCTAssertFalse(value.showsMode(5))
        XCTAssertTrue(value.showsMode(4))
        XCTAssertEqual(value.effectiveMode(5), 1)
    }
}
