using System.Text.Json;

namespace DvPlayer.Player;

/// <summary>
/// mpv <c>chapter-list</c> 里的一章：<see cref="Index"/> 是 0 基章号
/// （和 <c>set_property chapter</c> 的参数同一个数），<see cref="StartSeconds"/>
/// 是该章起点（秒，和 <c>time-pos</c> 同一时间基）。
/// </summary>
public sealed record ChapterMark(int Index, string Title, double StartSeconds);

/// <summary>
/// 章节快照解析与章节列表派生的纯函数；PlayWindow 的章节按钮 / 章节面板和单元测试共用。
/// 无状态、不碰 mpv。macOS 端 <c>Player/Chapters.swift</c> 与本文件同构。
/// </summary>
public static class Chapters
{
    /// <summary>
    /// 解析 mpv <c>chapter-list</c> 的返回值（<c>[{title, time}, ...]</c>）。
    /// 无章节 / 数据不对就返回空，调用方按「无章节」降级（藏起章节按钮），不报错。
    /// </summary>
    public static List<ChapterMark> Parse(JsonElement value)
    {
        var marks = new List<ChapterMark>();
        if (value.ValueKind != JsonValueKind.Array)
        {
            return marks;
        }

        var position = 0;
        foreach (var item in value.EnumerateArray())
        {
            // 章号取数组位置（mpv 的编号）：坏条目跳过也不影响后面章的编号。
            if (item.ValueKind == JsonValueKind.Object &&
                item.TryGetProperty("time", out var time) &&
                time.ValueKind == JsonValueKind.Number)
            {
                var seconds = time.GetDouble();
                if (seconds >= 0)
                {
                    var title = item.TryGetProperty("title", out var titleElement) &&
                                titleElement.ValueKind == JsonValueKind.String
                        ? titleElement.GetString() ?? ""
                        : "";
                    marks.Add(new ChapterMark(position, title, seconds));
                }
            }

            position++;
        }

        return marks;
    }

    /// <summary>
    /// 正在播的章：起点不超过播放位置的最后一章（章按起点升序，内核保证）。
    /// 无章节、或位置还在首章起点之前返回 null——列表面板不高亮任何一行。
    /// </summary>
    public static int? CurrentIndex(IReadOnlyList<ChapterMark> chapters, double positionSeconds)
    {
        int? best = null;
        foreach (var chapter in chapters)
        {
            if (chapter.StartSeconds <= positionSeconds &&
                (best is null || chapter.Index > best))
            {
                best = chapter.Index;
            }
        }

        return best;
    }

    /// <summary>
    /// 列表面板的行标题：章节标题（全空白按空处理）；空了退回「第 N 章」
    /// （N = 章号 + 1）。三端同一口径。
    /// </summary>
    public static string DisplayTitle(ChapterMark chapter)
    {
        var title = chapter.Title.Trim();
        return title.Length > 0 ? title : $"第 {chapter.Index + 1} 章";
    }
}
