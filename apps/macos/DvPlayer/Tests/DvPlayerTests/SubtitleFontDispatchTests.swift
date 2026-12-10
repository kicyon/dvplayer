import XCTest

@testable import DvPlayer
import DvCore

/// 字幕字体下发：`sub-font` 是 mpv 的粘性属性，「系统默认」（空字族）也要
/// 显式下发默认族，否则播放中从其它字体切回默认不会生效。
final class SubtitleFontDispatchTests: XCTestCase {

    func testSystemDefaultDispatchesMpvDefaultFamily() {
        XCTAssertEqual(MpvEngine.subtitleFontFamily(for: SubtitleStyle()), "sans-serif")
    }

    func testExplicitFontWins() {
        XCTAssertEqual(
            MpvEngine.subtitleFontFamily(for: SubtitleStyle(font: "rounded")), "Yuanti SC")
        XCTAssertEqual(
            MpvEngine.subtitleFontFamily(for: SubtitleStyle(font: "serif")), "Songti SC")
        XCTAssertEqual(
            MpvEngine.subtitleFontFamily(for: SubtitleStyle(font: "mono")), "Menlo")
    }

    func testUnknownFontFallsBackToDefaultFamily() {
        XCTAssertEqual(
            MpvEngine.subtitleFontFamily(for: SubtitleStyle(font: "comic-sans")), "sans-serif")
    }
}
