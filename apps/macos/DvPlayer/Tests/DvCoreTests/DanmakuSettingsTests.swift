import Foundation
import XCTest
@testable import DvCore

final class DanmakuSettingsTests: XCTestCase {
    private func decodeSettings(_ json: String) throws -> AppSettings {
        try JSONDecoder().decode(AppSettings.self, from: Data(json.utf8))
    }

    func testDefaultsMatchAcrossPlatforms() {
        let settings = DanmakuSettings()
        XCTAssertFalse(settings.enabled)
        XCTAssertEqual(settings.areaPercent, 50)
        XCTAssertEqual(settings.fontPercent, 100)
        XCTAssertEqual(settings.speedPercent, 100)
        XCTAssertEqual(settings.opacityPercent, 100)
        XCTAssertEqual(settings.strokeWidth, 2)
        XCTAssertEqual(settings.lineSpacingPercent, 100)
        XCTAssertEqual(settings.delaySeconds, 0)
        XCTAssertEqual(settings.lanes, 0)
        XCTAssertEqual(settings.font, .system)
        XCTAssertTrue(settings.showFloating)
        XCTAssertTrue(settings.showTop)
        XCTAssertTrue(settings.showBottom)
        XCTAssertEqual(settings.convert, .simplified)
        XCTAssertFalse(settings.fixedToScroll)
        XCTAssertTrue(settings.skipShortVideos)
        XCTAssertTrue(settings.matchYear)
        XCTAssertTrue(settings.saveHistory)
        XCTAssertTrue(settings.searchHistory.isEmpty)
        XCTAssertTrue(settings.customSources.isEmpty)
        XCTAssertEqual(settings.sourceUrl, DanmakuSource.builtInURL)
        XCTAssertTrue(settings.blockKeywords.isEmpty)
    }

    func testNormalizeClampsEveryNumericField() {
        var settings = DanmakuSettings()
        settings.areaPercent = 0
        settings.fontPercent = 999
        settings.speedPercent = 1
        settings.opacityPercent = 0
        settings.strokeWidth = -3
        settings.lineSpacingPercent = 500
        settings.delaySeconds = -99
        settings.lanes = 40
        settings.blockKeywords = ["  剧透  ", "", "剧透", String(repeating: "a", count: 80)]
        settings.searchHistory = (1...15).map { DanmakuHistoryEntry(title: "片 \($0)") }
        settings.customSources = (1...9).map {
            DanmakuSource(name: "源 \($0)", url: "https://h\($0).example.com/")
        }

        let normalized = settings.normalized()
        XCTAssertEqual(normalized.areaPercent, DanmakuSettings.minArea)
        XCTAssertEqual(normalized.fontPercent, DanmakuSettings.maxFont)
        XCTAssertEqual(normalized.speedPercent, DanmakuSettings.minSpeed)
        XCTAssertEqual(normalized.opacityPercent, DanmakuSettings.minOpacity)
        XCTAssertEqual(normalized.strokeWidth, DanmakuSettings.minStroke)
        XCTAssertEqual(normalized.lineSpacingPercent, DanmakuSettings.maxLineSpacing)
        XCTAssertEqual(normalized.delaySeconds, DanmakuSettings.minDelay)
        XCTAssertEqual(normalized.lanes, DanmakuSettings.maxLanes)
        XCTAssertEqual(normalized.blockKeywords,
                       ["剧透", String(repeating: "a", count: DanmakuSettings.maxKeywordLength)])
        XCTAssertEqual(normalized.searchHistory.count, DanmakuSettings.maxHistory)
        XCTAssertEqual(normalized.customSources.count, DanmakuSettings.maxSources)
        XCTAssertEqual(normalized.customSources.first?.url, "https://h1.example.com")
    }

    func testTypeFilterAppliesBeforeFixedToScroll() {
        var settings = DanmakuSettings()
        settings.showTop = false
        settings.fixedToScroll = true
        XCTAssertFalse(settings.showsMode(5))
        XCTAssertTrue(settings.showsMode(4))
        XCTAssertTrue(settings.showsMode(1))
        XCTAssertEqual(settings.effectiveMode(5), 1)
        XCTAssertEqual(settings.effectiveMode(4), 1)
        XCTAssertEqual(settings.effectiveMode(1), 1)
        XCTAssertEqual(DanmakuSettings().effectiveMode(4), 4)
    }

    func testKeywordsMatchCaseInsensitivelyAndBySubstring() {
        var settings = DanmakuSettings()
        settings.blockKeywords = ["剧透", "SPOILER"]
        let normalized = settings.normalized()
        XCTAssertTrue(normalized.blocks("这里有剧透，快跑"))
        XCTAssertTrue(normalized.blocks("big spoiler ahead"))
        XCTAssertFalse(normalized.blocks("正常弹幕"))
        XCTAssertFalse(DanmakuSettings().blocks("剧透"))
    }

    func testShortVideoSkipNeedsKnownDuration() {
        let settings = DanmakuSettings()
        XCTAssertTrue(settings.skipsShortVideo(durationSeconds: 300))
        XCTAssertTrue(settings.skipsShortVideo(durationSeconds: 599.9))
        XCTAssertFalse(settings.skipsShortVideo(durationSeconds: 600))
        XCTAssertFalse(settings.skipsShortVideo(durationSeconds: 0))
        var off = settings
        off.skipShortVideos = false
        XCTAssertFalse(off.skipsShortVideo(durationSeconds: 60))
    }

    func testHistoryDedupesAndKeepsNewestFirst() {
        var settings = DanmakuSettings()
        settings = settings.addingHistory(DanmakuHistoryEntry(title: "某剧", episode: 1))
        settings = settings.addingHistory(DanmakuHistoryEntry(title: "某剧", episode: 2))
        settings = settings.addingHistory(DanmakuHistoryEntry(title: " 某剧 ", episode: 1, year: 2024))
        XCTAssertEqual(settings.searchHistory.count, 3)
        XCTAssertEqual(settings.searchHistory.first?.episode, 1)
        XCTAssertEqual(settings.searchHistory.first?.year, 2024)
        XCTAssertEqual(settings.searchHistory[1].episode, 2)

        var full = DanmakuSettings()
        for index in 1...12 {
            full = full.addingHistory(DanmakuHistoryEntry(title: "片 \(index)"))
        }
        XCTAssertEqual(full.searchHistory.count, DanmakuSettings.maxHistory)
        XCTAssertEqual(full.searchHistory.first?.title, "片 12")
    }

    func testKeywordsAddIgnoresBlanksAndDuplicates() {
        let settings = DanmakuSettings()
            .addingKeyword("  ")
            .addingKeyword("前方高能")
            .addingKeyword("前方高能")
            .addingKeyword("QAQ")
        XCTAssertEqual(settings.blockKeywords, ["前方高能", "QAQ"])
    }

    func testActiveSourceFallsBackToBuiltIn() {
        XCTAssertEqual(DanmakuSettings().activeSourceUrl, DanmakuSource.builtInURL)
        let custom = DanmakuSource(name: "镜像", url: "https://dm.example.com")
        var settings = DanmakuSettings()
        settings.customSources = [custom]
        settings.sourceUrl = custom.url
        XCTAssertEqual(settings.activeSourceUrl, custom.url)
        XCTAssertEqual(settings.sources, [DanmakuSource.builtIn, custom])

        var gone = settings
        gone.sourceUrl = "https://gone.example.com"
        XCTAssertEqual(gone.activeSourceUrl, DanmakuSource.builtInURL)

        var disabled = settings
        disabled.customSources = [custom.withEnabled(false)]
        XCTAssertEqual(disabled.activeSourceUrl, DanmakuSource.builtInURL)
    }

    func testCustomSourceValidation() {
        XCTAssertNil(DanmakuSource(name: "x", url: "ftp://bad").normalized())
        XCTAssertNil(DanmakuSource(name: "  ", url: "https://a.example.com").normalized())
        XCTAssertNil(DanmakuSource(name: "自带", url: DanmakuSource.builtInURL).normalized())
        XCTAssertEqual(
            DanmakuSource(name: " 源 ", url: " https://a.example.com/ ").normalized()?.url,
            "https://a.example.com"
        )
    }

    func testCustomSourceRejectsUnparseableURL() {
        // host 带空格 / 制表符 / 非法百分号转义的地址 URLComponents 解析不了：
        // 入口就拒绝，别留到搜索 / 自动加载拼 URL 时强解包崩溃。
        XCTAssertNil(DanmakuSource(name: "x", url: "https://ex ample.com").normalized())
        XCTAssertNil(DanmakuSource(name: "x", url: "https://ex\tample.com").normalized())
        XCTAssertNil(DanmakuSource(name: "x", url: "https://ex%zzample.com").normalized())

        // 绕过入口校验混进来的旧配置：settings.normalized() 会把它过滤掉，
        // 生效源回退内置源，不会拿着坏地址发请求。
        var settings = DanmakuSettings()
        settings.customSources = [DanmakuSource(name: "坏", url: "https://ex ample.com")]
        settings.sourceUrl = "https://ex ample.com"
        let cleaned = settings.normalized()
        XCTAssertTrue(cleaned.customSources.isEmpty)
        XCTAssertEqual(cleaned.activeSourceUrl, DanmakuSource.builtInURL)
    }

    func testCodecRoundTrip() throws {
        var settings = DanmakuSettings()
        settings.enabled = true
        settings.areaPercent = 75
        settings.fontPercent = 125
        settings.delaySeconds = -3
        settings.lanes = 4
        settings.font = .serif
        settings.convert = .traditional
        settings.fixedToScroll = true
        settings.skipShortVideos = false
        settings.matchYear = false
        settings.saveHistory = false
        settings.searchHistory = [DanmakuHistoryEntry(title: "某剧", episode: 2, year: 2024,
                                                      episodeId: 99)]
        settings.customSources = [DanmakuSource(name: "镜像", url: "https://dm.example.com")]
        settings.sourceUrl = "https://dm.example.com"
        settings.blockKeywords = ["剧透"]

        let data = try JSONEncoder().encode(settings)
        let decoded = try JSONDecoder().decode(DanmakuSettings.self, from: data)
        XCTAssertEqual(decoded, settings.normalized())
    }

    func testDecodeFallsBackPerField() throws {
        let json = """
        {"enabled": true, "areaPercent": "nope", "speedPercent": 999,
         "font": "comic-sans", "convert": "klingon",
         "searchHistory": [{"title": "  "}, {"title": "某剧", "episode": 0, "year": 3000}],
         "blockKeywords": ["剧透", ""]}
        """
        let settings = try JSONDecoder().decode(DanmakuSettings.self, from: Data(json.utf8))
            .normalized()
        XCTAssertTrue(settings.enabled)
        XCTAssertEqual(settings.areaPercent, 50)
        XCTAssertEqual(settings.speedPercent, DanmakuSettings.maxSpeed)
        XCTAssertEqual(settings.font, .system)
        XCTAssertEqual(settings.convert, .simplified)
        XCTAssertEqual(settings.blockKeywords, ["剧透"])
        XCTAssertEqual(settings.searchHistory.count, 1)
        XCTAssertNil(settings.searchHistory.first?.episode)
        XCTAssertNil(settings.searchHistory.first?.year)
    }

    func testLegacySettingsMigrateIntoNestedDanmaku() throws {
        let settings = try decodeSettings("""
        {"danmakuEnabled": true, "danmakuAreaPercent": 75,
         "danmakuFontScalePercent": 125, "danmakuSpeedPercent": 80}
        """)
        XCTAssertNil(settings.danmaku)
        let danmaku = settings.effectiveDanmaku
        XCTAssertTrue(danmaku.enabled)
        XCTAssertEqual(danmaku.areaPercent, 75)
        XCTAssertEqual(danmaku.fontPercent, 125)
        XCTAssertEqual(danmaku.speedPercent, 80)
        XCTAssertEqual(danmaku.opacityPercent, 100)
        XCTAssertEqual(danmaku.convert, .simplified)
    }

    func testNestedDanmakuWinsOverLegacyFields() throws {
        let settings = try decodeSettings("""
        {"danmakuEnabled": false, "danmakuAreaPercent": 25,
         "danmaku": {"enabled": true, "areaPercent": 75, "blockKeywords": ["剧透"]}}
        """)
        let danmaku = settings.effectiveDanmaku
        XCTAssertTrue(danmaku.enabled)
        XCTAssertEqual(danmaku.areaPercent, 75)
        XCTAssertEqual(danmaku.blockKeywords, ["剧透"])
    }

    func testBrokenNestedDanmakuFallsBackPerField() throws {
        let settings = try decodeSettings("""
        {"danmakuEnabled": true, "danmaku": {"font": "comic-sans", "areaPercent": 90}}
        """)
        // 嵌套对象缺字段时逐项回退，不会让整份配置解码失败。
        let danmaku = settings.effectiveDanmaku
        XCTAssertEqual(danmaku.font, .system)
        XCTAssertEqual(danmaku.areaPercent, 90)
        XCTAssertEqual(danmaku.strokeWidth, 2)
    }

    func testVisibilityNeedsBothMasterAndItemSwitch() {
        var master = DanmakuSettings()
        master.enabled = true
        XCTAssertTrue(master.isVisible(itemEnabled: true))
        XCTAssertFalse(master.isVisible(itemEnabled: false))
        var masterOff = DanmakuSettings()
        masterOff.enabled = false
        XCTAssertFalse(masterOff.isVisible(itemEnabled: true))
    }

    func testAccessPolicyOnlyRequiresBuiltInCredential() {
        var builtIn = DanmakuSettings()
        builtIn.enabled = true
        XCTAssertEqual(DanmakuAccessPolicy.resolve(settings: builtIn, appId: "", appSecret: ""),
                       .skipMissingBuiltInCredential)
        XCTAssertEqual(DanmakuAccessPolicy.resolve(settings: builtIn, appId: "app",
                                                   appSecret: "secret"),
                       .send(appId: "app", appSecret: "secret"))

        let custom = DanmakuSource(name: "自建", url: "http://10.0.0.2:9321/TOKEN")
        var customSettings = builtIn
        customSettings.customSources = [custom]
        customSettings.sourceUrl = custom.url
        // 自定义源即使构建里有凭据也不混用签名。
        XCTAssertEqual(DanmakuAccessPolicy.resolve(settings: customSettings, appId: "app",
                                                   appSecret: "secret"),
                       .send(appId: "", appSecret: ""))

        // 自定义源被停用后回落到内置源，仍要求内置凭据。
        customSettings.customSources = [custom.withEnabled(false)]
        XCTAssertEqual(customSettings.activeSourceUrl, DanmakuSource.builtInURL)
        XCTAssertEqual(DanmakuAccessPolicy.resolve(settings: customSettings, appId: "",
                                                   appSecret: ""),
                       .skipMissingBuiltInCredential)
    }
}

private extension DanmakuSource {
    func withEnabled(_ enabled: Bool) -> DanmakuSource {
        DanmakuSource(name: name, url: url, enabled: enabled)
    }
}
