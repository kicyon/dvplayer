using DvPlayer.Services;
using Xunit;

namespace DvPlayer.ContinueDetailTests;

/// <summary>
/// 「继续观看」记录进详情的入口 id 判定（<see cref="ContinueDetailTarget.For"/>）。
///
/// Emby 等源的 ParentId 恒为条目所在的库 / 目录：电影记录也带着「电影」库根的
/// id。旧逻辑一律跟 parentId，电影记录会跳进库根，详情页把 folder 渲染成
/// 目录浏览器——看起来就是「点继续观看跳到了媒体库列表」。这里用真实记录形态
/// 钉住两类记录的分叉：
/// - 电影 / 单视频：取记录自己（itemId）；
/// - 单集 / 季：跟着 parentId（季 / 剧）走，由详情页上溯整部剧。
/// 与 macOS ContinueDetailTargetTests（AppState.continueDetailId）同一套用例。
/// </summary>
public class ContinueDetailTargetTests
{
    private const string Source = "CFAA392A-FFED-49FD-BFE0-F331C1DCFD0B";

    private static PlayRecordDto Record(string itemId,
                                        string? parentId = null,
                                        string? seriesId = null,
                                        int? seasonNumber = null,
                                        int? episodeNumber = null) => new(
        ItemId: itemId,
        Title: itemId,
        SourceId: Source,
        SeriesTitle: null,
        ParentId: parentId,
        SeriesId: seriesId,
        SeasonNumber: seasonNumber,
        EpisodeNumber: episodeNumber,
        PosterPath: null,
        BackdropPath: null,
        PositionSeconds: 0,
        DurationSeconds: 1000,
        LastPlayed: 1);

    // —— 电影 / 单视频：取记录自己，不跟库 / 目录父级 ——

    [Fact]
    public void MovieRecordOpensItselfNotLibraryRoot()
    {
        // 「夜王」真实形态：Emby 电影记录，parentId = 「电影」库根（:7），
        // 没有季 / 集号。入口必须是影片自己（:16），不是库根。
        var movie = Record($"{Source}:16", parentId: $"{Source}:7");
        Assert.Equal($"{Source}:16", ContinueDetailTarget.For(movie));
    }

    [Fact]
    public void SecondMovieRecordSameShape()
    {
        // 「给阿嬷的情书」同形态（:24，父级同为库根 :7）：两条电影记录
        // 走同一个分支，都不许跳库列表。
        var movie = Record($"{Source}:24", parentId: $"{Source}:7");
        Assert.Equal($"{Source}:24", ContinueDetailTarget.For(movie));
    }

    [Fact]
    public void VideoRecordWithoutEpisodeNumbersOpensItself()
    {
        // 单视频（音乐录像等）：父级是目录、没有季 / 集号，取自己。
        var video = Record($"{Source}:30", parentId: $"{Source}:7");
        Assert.Equal($"{Source}:30", ContinueDetailTarget.For(video));
    }

    [Fact]
    public void LocalRecordWithoutParentOpensItself()
    {
        // 本地源记录：没有 parentId / seriesId / 季集号，就是它自己。
        var local = Record("4AA6443E-3560-455F-AF4F-B22E802750BE:f/test.mp4");
        Assert.Equal("4AA6443E-3560-455F-AF4F-B22E802750BE:f/test.mp4",
            ContinueDetailTarget.For(local));
    }

    // —— 单集 / 季：跟着季 / 剧父级走，详情页上溯 ——

    [Fact]
    public void EpisodeRecordFollowsSeasonParent()
    {
        // 「食贫道·第 3 集」真实形态：parentId = 季（:42），seriesId = 剧（:41）。
        // 入口跳季（:42），由详情页上溯到整部剧并选中这一季。
        var episode = Record($"{Source}:59",
            parentId: $"{Source}:42",
            seriesId: $"{Source}:41",
            seasonNumber: 1, episodeNumber: 3);
        Assert.Equal($"{Source}:42", ContinueDetailTarget.For(episode));
    }

    [Fact]
    public void EpisodeWithoutParentFallsBackToSeries()
    {
        // 单集记录没带 parentId（个别源只给 seriesId）：退回剧 id。
        var episode = Record($"{Source}:59",
            seriesId: $"{Source}:41",
            seasonNumber: 1, episodeNumber: 3);
        Assert.Equal($"{Source}:41", ContinueDetailTarget.For(episode));
    }

    [Fact]
    public void SeasonRecordFollowsSeriesParent()
    {
        // 季记录（有季号、无集号）：parentId 是剧，直接跟着走。
        var season = Record($"{Source}:42",
            parentId: $"{Source}:41",
            seriesId: $"{Source}:41",
            seasonNumber: 1, episodeNumber: null);
        Assert.Equal($"{Source}:41", ContinueDetailTarget.For(season));
    }

    [Fact]
    public void BlankParentFallsBackToSeries()
    {
        // 自定义源 meta 缺字段时可能给出空串：按「没带父级」处理，退到剧 id。
        var episode = Record($"{Source}:59",
            parentId: "",
            seriesId: $"{Source}:41",
            seasonNumber: 1, episodeNumber: 3);
        Assert.Equal($"{Source}:41", ContinueDetailTarget.For(episode));
    }

    [Fact]
    public void EpisodeWithoutAnyParentOpensItself()
    {
        // 单集记录什么父级都没带：取自己（详情页照样能从单集上溯到剧）。
        var episode = Record($"{Source}:59", episodeNumber: 3);
        Assert.Equal($"{Source}:59", ContinueDetailTarget.For(episode));
    }
}