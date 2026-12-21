import XCTest
@testable import DvPlayer

/// 章节快照解析与章节列表派生（Windows `Chapters` 单测同构，覆盖同一组场景）：
/// 1. mpv chapter-list 的解析（正常 / 整数 time / 缺 title / 坏数据 / 空）；
/// 2. 正在播的章：按播放位置取「起点不超过位置」的最后一章，边界 / 空表 / 首章前；
/// 3. 行标题：章节标题原样、全空白退回「第 N 章」。
final class ChaptersTests: XCTestCase {

    // MARK: - 解析

    func testParseStandardChapterList() {
        // 调查实证的形状：[{title, time}, ...]，time 是浮点秒。
        let data: [Any] = [
            ["title": "OP", "time": 0.0],
            ["title": "本文", "time": 9.0],
            ["title": "ED", "time": 27.0],
        ]
        let marks = Chapters.parse(data)
        XCTAssertEqual(marks.count, 3)
        XCTAssertEqual(marks.map(\.index), [0, 1, 2])
        XCTAssertEqual(marks.map(\.title), ["OP", "本文", "ED"])
        XCTAssertEqual(marks.map(\.startSeconds), [0.0, 9.0, 27.0])
    }

    func testParseAcceptsIntegerTime() {
        // 个别路径 time 给整数（Int64 / NSNumber），一样要认。
        let marks = Chapters.parse([
            ["title": "A", "time": Int64(5)],
            ["title": "B", "time": NSNumber(value: 10.5)],
        ])
        XCTAssertEqual(marks.count, 2)
        XCTAssertEqual(marks[0].startSeconds, 5.0)
        XCTAssertEqual(marks[1].startSeconds, 10.5)
    }

    func testParseMissingTitleFallsBackToEmpty() {
        let marks = Chapters.parse([["time": 3.0]])
        XCTAssertEqual(marks.count, 1)
        XCTAssertEqual(marks[0].title, "")
        XCTAssertEqual(marks[0].index, 0)
    }

    func testParseKeepsArrayPositionAsIndex() {
        // 坏条目（缺 time / 负 time）跳过，但后面章的编号仍是数组位置
        // （mpv 的章号 = set_property chapter 的参数，不能错位）。
        let marks = Chapters.parse([
            ["title": "A", "time": 0.0],
            ["title": "坏"],                      // 缺 time
            ["title": "B", "time": -1.0],         // 负 time
            ["title": "C", "time": 12.0],
        ])
        XCTAssertEqual(marks.count, 2)
        XCTAssertEqual(marks[0].index, 0)
        XCTAssertEqual(marks[1].index, 3)
        XCTAssertEqual(marks[1].startSeconds, 12.0)
    }

    func testParseEmptyAndBadInput() {
        // 无章节 = 空数组；nil / 非数组 / 元素不是对象都按无章节降级，不报错。
        XCTAssertEqual(Chapters.parse([] as [Any]), [])
        XCTAssertEqual(Chapters.parse(nil), [])
        XCTAssertEqual(Chapters.parse("junk"), [])
        XCTAssertEqual(Chapters.parse(42), [])
        XCTAssertEqual(Chapters.parse([1, "x", [:] as [String: Any]]), [])
    }

    // MARK: - 正在播的章

    private let sample = [
        ChapterMark(index: 0, title: "OP", startSeconds: 0),
        ChapterMark(index: 1, title: "本文", startSeconds: 9),
        ChapterMark(index: 2, title: "ED", startSeconds: 27),
    ]

    func testCurrentIndexFollowsPosition() {
        // 位置落在哪一章，高亮就是哪一章（起点 ≤ 位置的最后一章）。
        XCTAssertEqual(Chapters.currentIndex(chapters: sample, position: 0), 0)
        XCTAssertEqual(Chapters.currentIndex(chapters: sample, position: 5), 0)
        XCTAssertEqual(Chapters.currentIndex(chapters: sample, position: 9), 1)
        XCTAssertEqual(Chapters.currentIndex(chapters: sample, position: 26.9), 1)
        XCTAssertEqual(Chapters.currentIndex(chapters: sample, position: 27), 2)
        XCTAssertEqual(Chapters.currentIndex(chapters: sample, position: 30), 2)
    }

    func testCurrentIndexBeforeFirstChapterIsNil() {
        // 首章不从 0 开始、位置还在它前面：没有「正在播的章」，不高亮。
        let marks = [ChapterMark(index: 0, title: "A", startSeconds: 5)]
        XCTAssertNil(Chapters.currentIndex(chapters: marks, position: 4.9))
        XCTAssertEqual(Chapters.currentIndex(chapters: marks, position: 5), 0)
    }

    func testCurrentIndexEmptyChaptersIsNil() {
        // 无章节：任何位置都没有高亮（章节按钮此时也不出现）。
        XCTAssertNil(Chapters.currentIndex(chapters: [], position: 10))
        XCTAssertNil(Chapters.currentIndex(chapters: [], position: 0))
    }

    // MARK: - 行标题

    func testDisplayTitleUsesChapterTitle() {
        // 有标题用标题（两端空白裁掉）。
        XCTAssertEqual(Chapters.displayTitle(ChapterMark(index: 1, title: "本文", startSeconds: 9)),
                       "本文")
        XCTAssertEqual(Chapters.displayTitle(ChapterMark(index: 0, title: "  OP  ", startSeconds: 0)),
                       "OP")
    }

    func testDisplayTitleFallsBackToChapterNumber() {
        // 缺 / 全空白标题退回「第 N 章」，N = 章号 + 1。
        XCTAssertEqual(Chapters.displayTitle(ChapterMark(index: 1, title: "", startSeconds: 9)),
                       "第 2 章")
        XCTAssertEqual(Chapters.displayTitle(ChapterMark(index: 2, title: "   ", startSeconds: 27)),
                       "第 3 章")
    }
}