namespace DvPlayer.Services;

/// <summary>
/// 「继续观看」记录与 Hero / 卡片的匹配规则（从 <c>LibrariesPage</c> 抽出来的
/// 纯逻辑，方便单测）。macOS 的 <c>resumeRecord(for:)</c> / <c>shownRecordIds()</c>
/// 是这条规则的参照实现，两端语义必须一致。
/// </summary>
public static class HeroResumeMatch
{
    /// <summary>看完（进度 ≥ 98%）或时长未知的记录不算「未看完」。</summary>
    public static bool IsUnfinished(PlayRecordDto record) =>
        record.DurationSeconds <= 0 || record.PositionSeconds < record.DurationSeconds * 0.98;

    /// <summary>
    /// 记录是否「指向」某个 id：记录本身就是它，或它所在季 / 剧集是它。
    /// Hero 池里放的是剧集 id，Plex / Emby 的记录 itemId 是单集、
    /// parentId / seriesId 才是剧集——只按 itemId 精确匹配会漏掉整类记录。
    /// </summary>
    public static bool PointsAt(PlayRecordDto record, string id) =>
        record.ItemId == id ||
        (!string.IsNullOrEmpty(record.ParentId) && record.ParentId == id) ||
        (!string.IsNullOrEmpty(record.SeriesId) && record.SeriesId == id);

    /// <summary>给 Hero 主按钮找续播记录：最近播放、未看完、指向它的那条。</summary>
    public static PlayRecordDto? ResumeFor(IEnumerable<PlayRecordDto> records, string id) =>
        records
            .Where(record => PointsAt(record, id) && IsUnfinished(record))
            .OrderByDescending(record => record.LastPlayed ?? 0)
            .FirstOrDefault();

    /// <summary>
    /// 「继续观看」行露出的全部 id（记录本身 + 单集的季 / 剧集父级）：
    /// Hero 候选要排除这些，避免同一部剧既在继续观看又在主推（同 mac shownRecordIds）。
    /// </summary>
    public static HashSet<string> ShownIds(IEnumerable<PlayRecordDto> records)
    {
        var ids = new HashSet<string>();
        foreach (var record in records)
        {
            if (!string.IsNullOrEmpty(record.ItemId))
            {
                ids.Add(record.ItemId);
            }

            if (!string.IsNullOrEmpty(record.ParentId))
            {
                ids.Add(record.ParentId!);
            }

            if (!string.IsNullOrEmpty(record.SeriesId))
            {
                ids.Add(record.SeriesId!);
            }
        }

        return ids;
    }
}
