using System.Text.Json;
using DvPlayer.Player;
using Xunit;

/// <summary>
/// 章节快照解析与章节列表面板展示规则（macOS ChaptersTests / Android ChaptersTest
/// 同构，覆盖同一组场景）：
/// 1. mpv chapter-list 的解析（正常 / 缺 title / 坏数据 / 空）；
/// 2. 正在播的章：按播放位置取「起点不超过位置」的最后一章，边界 / 空表 / 首章前；
/// 3. 行标题：章节标题原样，全空白退回「第 N 章」。
/// </summary>
public class ChapterTests
{
    private static JsonElement ParseJson(string text) => JsonDocument.Parse(text).RootElement;

    // MARK: - 解析

    [Fact]
    public void ParseStandardChapterList()
    {
        // 调查实证的形状：[{title, time}, ...]，time 是浮点秒。
        var value = ParseJson(
            """[{"title":"OP","time":0.0},{"title":"本文","time":9.0},{"title":"ED","time":27.0}]""");
        var marks = Chapters.Parse(value);
        Assert.Equal([0, 1, 2], marks.Select(mark => mark.Index));
        Assert.Equal(["OP", "本文", "ED"], marks.Select(mark => mark.Title));
        Assert.Equal([0.0, 9.0, 27.0], marks.Select(mark => mark.StartSeconds));
    }

    [Fact]
    public void ParseMissingTitleFallsBackToEmpty()
    {
        var marks = Chapters.Parse(ParseJson("""[{"time":3.0}]"""));
        Assert.Single(marks);
        Assert.Equal("", marks[0].Title);
        Assert.Equal(0, marks[0].Index);
    }

    [Fact]
    public void ParseKeepsArrayPositionAsIndex()
    {
        // 坏条目（缺 time / 负 time）跳过，但后面章的编号仍是数组位置
        // （mpv 的章号 = set_property chapter 的参数，不能错位）。
        var value = ParseJson(
            """[{"title":"A","time":0.0},{"title":"坏"},{"title":"B","time":-1.0},{"title":"C","time":12.0}]""");
        var marks = Chapters.Parse(value);
        Assert.Equal(2, marks.Count);
        Assert.Equal(0, marks[0].Index);
        Assert.Equal(3, marks[1].Index);
        Assert.Equal(12.0, marks[1].StartSeconds);
    }

    [Fact]
    public void ParseEmptyAndBadInput()
    {
        // 无章节 = 空数组；非数组 / 元素不是对象都按无章节降级，不报错。
        Assert.Empty(Chapters.Parse(ParseJson("[]")));
        Assert.Empty(Chapters.Parse(ParseJson("null")));
        Assert.Empty(Chapters.Parse(ParseJson("\"junk\"")));
        Assert.Empty(Chapters.Parse(ParseJson("[1,\"x\",{}]")));
        Assert.Empty(Chapters.Parse(default));
    }

    // MARK: - 正在播的章

    private static readonly List<ChapterMark> Sample =
    [
        new(0, "OP", 0),
        new(1, "本文", 9),
        new(2, "ED", 27),
    ];

    [Fact]
    public void CurrentIndexFollowsPosition()
    {
        // 位置落在哪一章，高亮就是哪一章（起点 ≤ 位置的最后一章）。
        Assert.Equal(0, Chapters.CurrentIndex(Sample, 0));
        Assert.Equal(0, Chapters.CurrentIndex(Sample, 5));
        Assert.Equal(1, Chapters.CurrentIndex(Sample, 9));
        Assert.Equal(1, Chapters.CurrentIndex(Sample, 26.9));
        Assert.Equal(2, Chapters.CurrentIndex(Sample, 27));
        Assert.Equal(2, Chapters.CurrentIndex(Sample, 30));
    }

    [Fact]
    public void CurrentIndexBeforeFirstChapterIsNull()
    {
        // 首章不从 0 开始、位置还在它前面：没有「正在播的章」，不高亮。
        var marks = new List<ChapterMark> { new(0, "A", 5) };
        Assert.Null(Chapters.CurrentIndex(marks, 4.9));
        Assert.Equal(0, Chapters.CurrentIndex(marks, 5));
    }

    [Fact]
    public void CurrentIndexEmptyChaptersIsNull()
    {
        // 无章节：任何位置都没有高亮（章节按钮此时也不出现）。
        Assert.Null(Chapters.CurrentIndex([], 10));
        Assert.Null(Chapters.CurrentIndex([], 0));
    }

    // MARK: - 行标题

    [Fact]
    public void DisplayTitleUsesChapterTitle()
    {
        // 有标题用标题（两端空白裁掉）。
        Assert.Equal("本文", Chapters.DisplayTitle(new ChapterMark(1, "本文", 9)));
        Assert.Equal("OP", Chapters.DisplayTitle(new ChapterMark(0, "  OP  ", 0)));
    }

    [Fact]
    public void DisplayTitleFallsBackToChapterNumber()
    {
        // 缺 / 全空白标题退回「第 N 章」，N = 章号 + 1。
        Assert.Equal("第 2 章", Chapters.DisplayTitle(new ChapterMark(1, "", 9)));
        Assert.Equal("第 3 章", Chapters.DisplayTitle(new ChapterMark(2, "   ", 27)));
    }
}