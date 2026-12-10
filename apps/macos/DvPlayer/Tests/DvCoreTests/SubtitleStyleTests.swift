import Foundation
import XCTest
@testable import DvCore

final class SubtitleStyleTests: XCTestCase {
    private func decodeSettings(_ json: String) throws -> AppSettings {
        try JSONDecoder().decode(AppSettings.self, from: Data(json.utf8))
    }

    func testDefaultsMatchAcrossPlatforms() {
        let style = SubtitleStyle()
        XCTAssertEqual(style.font, "")
        XCTAssertEqual(style.size, 1, accuracy: 0.0001)
        XCTAssertFalse(style.bold)
        XCTAssertEqual(style.opacity, 1, accuracy: 0.0001)
        XCTAssertEqual(style.preset, .default)
        XCTAssertEqual(style.outlineSize, 1.65, accuracy: 0.0001)
        XCTAssertEqual(style.outlineColor, "#FF000000")
        XCTAssertEqual(style.shadowOffset, 0, accuracy: 0.0001)
        XCTAssertEqual(style.shadowSize, 0, accuracy: 0.0001)
        XCTAssertEqual(style.shadowColor, "#80000000")
        XCTAssertFalse(style.assOverride)
        XCTAssertEqual(style.position, 100, accuracy: 0.0001)
        XCTAssertEqual(style.secondaryRatio, 0.8, accuracy: 0.0001)
        XCTAssertEqual(style.secondaryPosition, 90, accuracy: 0.0001)
    }

    func testPresetOnlyChangesOutlineAndShadow() {
        var style = SubtitleStyle(font: "serif", size: 1.25, bold: true,
                                  opacity: 0.75, assOverride: true,
                                  position: 80, secondaryRatio: 0.7,
                                  secondaryPosition: 70)
        style = style.applying(.outline)
        XCTAssertEqual(style.preset, .outline)
        XCTAssertEqual(style.outlineSize, 2.5, accuracy: 0.0001)
        XCTAssertEqual(style.outlineColor, "#FF000000")
        XCTAssertEqual(style.shadowOffset, 0, accuracy: 0.0001)
        XCTAssertEqual(style.font, "serif")
        XCTAssertEqual(style.size, 1.25, accuracy: 0.0001)
        XCTAssertTrue(style.bold)
        XCTAssertEqual(style.opacity, 0.75, accuracy: 0.0001)
        XCTAssertTrue(style.assOverride)

        style = style.applying(.shadow)
        XCTAssertEqual(style.preset, .shadow)
        XCTAssertEqual(style.outlineSize, 0, accuracy: 0.0001)
        XCTAssertEqual(style.shadowOffset, 2.5, accuracy: 0.0001)
        XCTAssertEqual(style.shadowSize, 2, accuracy: 0.0001)
        XCTAssertEqual(style.shadowColor, "#B3000000")
        XCTAssertEqual(style.size, 1.25, accuracy: 0.0001)
    }

    func testNormalizationClampsOutOfRangeValues() {
        let style = SubtitleStyle(font: "comic-sans", size: 9, opacity: -1,
                                  preset: .outline, outlineSize: -4,
                                  outlineColor: "red",
                                  shadowOffset: 99, shadowSize: -2,
                                  shadowColor: "#12",
                                  position: 200, secondaryRatio: 0,
                                  secondaryPosition: -20).normalized()
        XCTAssertEqual(style.font, "")
        XCTAssertEqual(style.size, SubtitleStyle.sizeRange.upperBound)
        XCTAssertEqual(style.opacity, SubtitleStyle.opacityRange.lowerBound)
        XCTAssertEqual(style.outlineSize, 0)
        XCTAssertEqual(style.outlineColor, "#FF000000")
        XCTAssertEqual(style.shadowOffset, 10)
        XCTAssertEqual(style.shadowSize, 0)
        XCTAssertEqual(style.shadowColor, "#80000000")
        XCTAssertEqual(style.position, 100)
        XCTAssertEqual(style.secondaryRatio, 0.4)
        XCTAssertEqual(style.secondaryPosition, 0)
    }

    func testLegacyFieldsFeedStyleWhenNestedObjectIsMissing() throws {
        let settings = try decodeSettings("""
        {
          "subtitleScale": 1.2,
          "subtitlePosition": 82,
          "secondarySubtitleRatio": 0.7,
          "secondarySubtitlePosition": 74
        }
        """)
        let style = settings.effectiveSubtitleStyle
        XCTAssertEqual(style.size, 1.2, accuracy: 0.0001)
        XCTAssertEqual(style.position, 82, accuracy: 0.0001)
        XCTAssertEqual(style.secondaryRatio, 0.7, accuracy: 0.0001)
        XCTAssertEqual(style.secondaryPosition, 74, accuracy: 0.0001)
        XCTAssertEqual(style.outlineSize, 1.65, accuracy: 0.0001)
    }

    func testCorruptNestedStyleFallsBackPerField() throws {
        // 类型写错的字段各自回退；合法字段仍然保留。
        let settings = try decodeSettings("""
        {
          "subtitleStyle": {
            "font": 7,
            "size": "big",
            "bold": true,
            "opacity": -3,
            "preset": "striped",
            "outlineSize": 2.25,
            "outlineColor": "not-a-color",
            "shadowOffset": "far",
            "shadowSize": 1.5,
            "shadowColor": "#99FFFFFF",
            "assOverride": true,
            "position": 40,
            "secondaryRatio": 0.5,
            "secondaryPosition": 30
          }
        }
        """)
        let style = settings.effectiveSubtitleStyle
        XCTAssertEqual(style.font, "")
        XCTAssertEqual(style.size, 1, accuracy: 0.0001) // 类型错 → 默认，不是整份失败
        XCTAssertTrue(style.bold)
        XCTAssertEqual(style.opacity, 0.2, accuracy: 0.0001)
        XCTAssertEqual(style.preset, .default)
        XCTAssertEqual(style.outlineSize, 2.25, accuracy: 0.0001)
        XCTAssertEqual(style.outlineColor, "#FF000000")
        XCTAssertEqual(style.shadowOffset, 0, accuracy: 0.0001)
        XCTAssertEqual(style.shadowSize, 1.5, accuracy: 0.0001)
        XCTAssertEqual(style.shadowColor, "#99FFFFFF")
        XCTAssertTrue(style.assOverride)
        XCTAssertEqual(style.position, 40, accuracy: 0.0001)
        XCTAssertEqual(style.secondaryRatio, 0.5, accuracy: 0.0001)
        XCTAssertEqual(style.secondaryPosition, 30, accuracy: 0.0001)
    }

    func testStyleRoundTrips() throws {
        let style = SubtitleStyle(font: "mono", size: 1.3, bold: true, opacity: 0.6,
                                  preset: .shadow, outlineSize: 0.25,
                                  outlineColor: "#FF8E8E93",
                                  shadowOffset: 3, shadowSize: 1.5,
                                  shadowColor: "#990A84FF",
                                  assOverride: true, position: 88,
                                  secondaryRatio: 0.65, secondaryPosition: 60)
        let data = try JSONEncoder().encode(style)
        let restored = try JSONDecoder().decode(SubtitleStyle.self, from: data)
        XCTAssertEqual(restored, style)
    }

    func testColorParsingAndMpvHex() {
        XCTAssertEqual(SubtitleColor.white(alpha: 0.5), "#80FFFFFF")
        XCTAssertEqual(SubtitleColor(hex: "#80FF0000")?.hex, "#80FF0000")
        XCTAssertEqual(SubtitleColor(hex: "00FF00")?.hex, "#FF00FF00")
        XCTAssertNil(SubtitleColor(hex: "nope"))
        XCTAssertNil(SubtitleColor(hex: "#12345"))
    }
}
