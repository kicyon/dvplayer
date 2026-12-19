using System;
using System.Collections.Generic;
using System.Linq;

namespace DvPlayer.Views;

/// <summary>
/// 快捷选集区间计算。按季分别分段，每段大约 <see cref="PreferredSize"/> 集；
/// 绝不把多季的集数合在一起算（季号 0 表示没分季，整部剧算一段季）。
/// 不足 <see cref="MinEpisodesToSplit"/> 集的季不分段；
/// 够长时每季至少切 <see cref="MinSegments"/> 段、最多 <see cref="MaxSegments"/> 段，
/// 长季不会铺满一屏。
///
/// 纯函数，方便脱离界面构造用例验证。
/// </summary>
internal static class EpisodeRanges
{
    /// <summary>少于这么多集的季不铺区间，直接看整行更省事。</summary>
    public const int MinEpisodesToSplit = 20;

    /// <summary>每段大约多少集：一段差不多一屏，超过就多切一段。</summary>
    public const int PreferredSize = 100;

    /// <summary>够长（≥ <see cref="MinEpisodesToSplit"/> 集）的季至少切几段。</summary>
    public const int MinSegments = 3;

    /// <summary>每季最多切几段（再长的季也不铺满整屏）。</summary>
    public const int MaxSegments = 10;

    /// <param name="episodes">(季号, 本季集号) 序列，可乱序、可重复。</param>
    public static IReadOnlyList<EpisodeRange> Build(
        IEnumerable<(int Season, int Episode)> episodes)
    {
        var ranges = new List<EpisodeRange>();

        // 季号 0（源没给季、没分季）也照样分段：整部剧算一季，
        // 不然这类剧一行区间都铺不出来（详情页就看不到 1-30 / 31-60）。
        foreach (var group in episodes
                     .Where(e => e.Episode > 0)
                     .GroupBy(e => e.Season)
                     .OrderBy(g => g.Key))
        {
            var numbers = group
                .Select(e => e.Episode)
                .Distinct()
                .OrderBy(n => n)
                .ToList();

            if (numbers.Count == 0)
            {
                continue;
            }

            // 段数按去重后的实际集数算，不足 20 集不分段。
            var max = numbers[^1];
            var count = numbers.Count;
            if (count < MinEpisodesToSplit)
            {
                continue;
            }

            // 集号一般从 1 起；遇到绝对编号（101–120 这种）就从第一个集号开始切，
            // 标签才不会写成一段根本不存在的号。
            var first = numbers[0];
            var last = max;
            var segments = SegmentCount(count);
            for (var i = 0; i < segments; i++)
            {
                // 用比例切边界，除不尽时把零头摊到各段，段数不会少。
                var from = (int)((long)first + (long)(last - first + 1) * i / segments);
                var to = (int)((long)first + (long)(last - first + 1) * (i + 1) / segments) - 1;
                if (from > to)
                {
                    continue;
                }

                if (numbers.Any(n => n >= from && n <= to))
                {
                    ranges.Add(new EpisodeRange(group.Key, from, to));
                }
            }
        }

        return ranges;
    }

    /// <summary>
    /// 按本季集数决定切几段：约每 <see cref="PreferredSize"/> 集一段，
    /// 再夹到 <see cref="MinSegments"/>–<see cref="MaxSegments"/> 之间。
    /// </summary>
    public static int SegmentCount(int episodeCount)
    {
        if (episodeCount <= 0)
        {
            return 0;
        }

        var segments = (int)Math.Ceiling(episodeCount / (double)PreferredSize);
        return Math.Clamp(segments, MinSegments, MaxSegments);
    }
}

/// <summary>一段快捷选集：「第 2 季 101-200 集」。</summary>
internal readonly record struct EpisodeRange(int Season, int From, int To)
{
    public string Title => Season > 0 ? $"S{Season} {From}-{To}" : $"{From}-{To}";
}

/// <summary>选中一段后，下方那排选集数字按钮上的一个数字。</summary>
internal readonly record struct EpisodeNumberButton(int Season, int Episode, bool Active);

/// <summary>
/// 快捷选集数字按钮：选中一段后，把这一段里真实存在的集号压成普通过序列表。
/// 纯函数，脱离界面即可验证。
/// </summary>
internal static class EpisodeRangeNumbers
{
    /// <param name="episodes">(季号, 本季集号) 序列，可乱序、可重复。</param>
    /// <param name="range">当前选中的一段。</param>
    /// <param name="activeEpisode">当前选中的集号；不在本段内则没有高亮项。</param>
    public static IReadOnlyList<EpisodeNumberButton> Build(
        IEnumerable<(int Season, int Episode)> episodes,
        EpisodeRange range,
        int activeEpisode)
    {
        return episodes
            .Where(e => e.Season == range.Season &&
                        e.Episode > 0 &&
                        e.Episode >= range.From &&
                        e.Episode <= range.To)
            .Select(e => e.Episode)
            .Distinct()
            .OrderBy(n => n)
            .Select(n => new EpisodeNumberButton(range.Season, n, n == activeEpisode))
            .ToList();
    }

    /// <summary>点数字按钮后应该让第几个序号高亮：当前集，否则段内第一集；没有可选项返回 0。</summary>
    public static int ActiveOrdinal(IReadOnlyList<EpisodeNumberButton> buttons)
    {
        for (var i = 0; i < buttons.Count; i++)
        {
            if (buttons[i].Active)
            {
                return i + 1;
            }
        }

        return buttons.Count > 0 ? 1 : 0;
    }
}
