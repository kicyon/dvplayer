import XCTest
import DvCore

/// 线路别名的跨端契约：旧配置没有 lineNames 也能读；新别名随配置往返；
/// 核心给的默认名从 LineInfo.name 透传。
final class SourceConfigAliasTests: XCTestCase {
    func testOldConfigWithoutLineNamesStillDecodes() throws {
        let json = #"{"id":"s1","name":"旧源","kind":"emby","base":"http://10.0.0.2:8096","username":"","password":""}"#
        let config = try JSONDecoder().decode(SourceConfig.self, from: Data(json.utf8))
        XCTAssertNil(config.lineNames)
        XCTAssertEqual(config.allLines, ["http://10.0.0.2:8096"])
    }

    func testAliasesRoundTripByUrl() throws {
        let config = SourceConfig(
            id: "s1", name: "源", kind: "emby", base: "http://10.0.0.2:8096",
            lines: ["https://media.example.com"],
            lineNames: [
                "http://10.0.0.2:8096": "家里",
                "https://media.example.com": "公网",
            ]
        )
        let data = try JSONEncoder().encode(config)
        let decoded = try JSONDecoder().decode(SourceConfig.self, from: data)
        XCTAssertEqual(decoded.lineNames?["http://10.0.0.2:8096"], "家里")
        XCTAssertEqual(decoded.lineNames?["https://media.example.com"], "公网")
        // 切线路时别名跟着 URL 走，不跟数组下标。
        let switched = decoded.withActiveLine("https://media.example.com")
        XCTAssertEqual(switched.base, "https://media.example.com")
        XCTAssertEqual(switched.lineNames?["https://media.example.com"], "公网")
    }

    func testCountsUsePlainIntegersWithoutGrouping() {
        XCTAssertEqual(SourceCounts(movies: 5234, series: 859).displayText,
                       "电影:5234  剧集:859")
        let big = SourceCounts(movies: 1_234_567, series: nil).displayText
        XCTAssertEqual(big, "电影:1234567")
        XCTAssertFalse(big?.contains(",") ?? true)
        XCTAssertNil(SourceCounts().displayText)
    }

    func testCoreDefaultNameIsDecodedFromLineInfo() throws {
        let json = #"""
        {"url":"http://a:8096","name":"主线路","kind":"local","kindLabel":"本地","scheme":"http","host":"a","port":8096,"address":"a:8096","current":true}
        """#
        let line = try JSONDecoder().decode(LineInfo.self, from: Data(json.utf8))
        XCTAssertEqual(line.name, "主线路")
    }
}
