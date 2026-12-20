using DvPlayer.Views;
using Xunit;

namespace DvPlayer.EpisodeRangesTests;

/// <summary>
/// 快捷选集：区间口径 + 选中区间后下方数字按钮的数据（纯函数）。
/// </summary>
public class EpisodeRangesTests
{
    private static IEnumerable<(int Season, int Episode)> Season(int season, int from, int to) =>
        Enumerable.Range(from, to - from + 1).Select(n => (season, n));

    [Fact]
    public void ShortSeasonHasNoRanges()
    {
        var ranges = EpisodeRanges.Build(Season(1, 1, 19));
        Assert.Empty(ranges);
    }

    [Fact]
    public void LongSeasonSplitsWithoutOverlapAndCoversEverything()
    {
        var episodes = Season(1, 1, 100).ToList();
        var ranges = EpisodeRanges.Build(episodes);

        Assert.NotEmpty(ranges);
        Assert.Equal(1, ranges[0].From);
        Assert.Equal(100, ranges[^1].To);
        for (var i = 1; i < ranges.Count; i++)
        {
            Assert.Equal(ranges[i - 1].To + 1, ranges[i].From);
        }
    }

    [Fact]
    public void RangeNumbersListsOnlyExistingEpisodeNumbersInOrder()
    {
        // 段里缺了几集（比如 203、205 不存在）：只铺存在的号码，按集号升序、去重。
        var episodes = new List<(int Season, int Episode)>
        {
            (2, 205), (2, 202), (2, 201), (2, 204), (2, 201), (3, 201),
        };
        var range = new EpisodeRange(2, 201, 205);

        var buttons = EpisodeRangeNumbers.Build(episodes, range, activeEpisode: 204);

        Assert.Equal(new[] { 201, 202, 204, 205 }, buttons.Select(b => b.Episode));
        Assert.All(buttons, b => Assert.Equal(2, b.Season));
        Assert.Equal(new[] { 204 }, buttons.Where(b => b.Active).Select(b => b.Episode));
    }

    [Fact]
    public void RangeNumbersHaveNoActiveWhenCurrentEpisodeOutsideRange()
    {
        var episodes = Season(1, 201, 205).ToList();
        var buttons = EpisodeRangeNumbers.Build(episodes, new EpisodeRange(1, 201, 205), activeEpisode: 10);

        Assert.Equal(5, buttons.Count);
        Assert.DoesNotContain(buttons, b => b.Active);
    }

    [Fact]
    public void ActiveOrdinalPicksActiveOrFirst()
    {
        var episodes = Season(1, 201, 205).ToList();
        var clipping = EpisodeRangeNumbers.Build(episodes, new EpisodeRange(1, 201, 205), 203);
        Assert.Equal(3, EpisodeRangeNumbers.ActiveOrdinal(clipping));

        var none = EpisodeRangeNumbers.Build(episodes, new EpisodeRange(1, 201, 205), 10);
        Assert.Equal(1, EpisodeRangeNumbers.ActiveOrdinal(none));

        Assert.Equal(0, EpisodeRangeNumbers.ActiveOrdinal(Array.Empty<EpisodeNumberButton>()));
    }
}
