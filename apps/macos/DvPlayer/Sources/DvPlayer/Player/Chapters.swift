import Foundation

/// mpv `chapter-list` 里的一章：`index` 是 0 基章号（和 `set_property chapter`
/// 的参数同一个数），`startSeconds` 是该章起点（秒，和 `time-pos` 同一时间基）。
struct ChapterMark: Identifiable, Equatable {
    let index: Int
    let title: String
    let startSeconds: Double

    var id: Int { index }
}

/// 章节快照解析与章节列表派生的纯函数。
/// PlayerView 的章节按钮 / 章节面板和单元测试共用；无状态、不碰 mpv。
enum Chapters {
    /// 解析 mpv `chapter-list` 的返回值（`[{title, time}, ...]` 的 JSON 数组）。
    /// 无章节 / 数据不对就返回空，调用方按「无章节」降级（藏起章节按钮），不报错。
    static func parse(_ data: Any?) -> [ChapterMark] {
        guard let list = data as? [Any] else { return [] }

        var marks: [ChapterMark] = []
        marks.reserveCapacity(list.count)
        for (position, item) in list.enumerated() {
            guard let entry = item as? [String: Any],
                  let raw = entry["time"] else { continue }

            // time 常规是 DOUBLE；个别路径给整数，都认。
            let seconds: Double
            if let value = raw as? Double {
                seconds = value
            } else if let value = raw as? Int64 {
                seconds = Double(value)
            } else if let value = raw as? NSNumber {
                seconds = value.doubleValue
            } else {
                continue
            }
            guard seconds >= 0 else { continue }

            // index 取数组位置（mpv 的章号）：坏条目跳过也不影响后面章的编号。
            marks.append(ChapterMark(index: position,
                                     title: entry["title"] as? String ?? "",
                                     startSeconds: seconds))
        }
        return marks
    }

    /// 正在播的章：起点不超过播放位置的最后一章（章按起点升序，内核保证）。
    /// 无章节、或位置还在首章起点之前返回 nil——列表面板不高亮任何一行。
    static func currentIndex(chapters: [ChapterMark], position: Double) -> Int? {
        chapters.last(where: { $0.startSeconds <= position })?.index
    }

    /// 列表面板的行标题：章节标题（全空白按空处理）；空了退回「第 N 章」
    /// （N = 章号 + 1）。三端同一口径。
    static func displayTitle(_ chapter: ChapterMark) -> String {
        let title = chapter.title.trimmingCharacters(in: .whitespaces)
        return title.isEmpty ? "第 \(chapter.index + 1) 章" : title
    }
}