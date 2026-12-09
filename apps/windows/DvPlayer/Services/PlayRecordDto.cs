namespace DvPlayer.Services;

/// <summary>
/// 观看记录（「继续观看」行与 hero 续播共用）。从 <c>MediaCore.cs</c> 的 DTO 区
/// 单独拆出来：匹配规则（<see cref="HeroResumeMatch"/>）要用它，而那个类必须
/// 能在不依赖 P/Invoke 的测试工程里编译。
/// </summary>
public sealed record PlayRecordDto(
    string ItemId,
    string Title,
    string SourceId,
    string? SeriesTitle,
    string? ParentId,
    /// <summary>单集所属剧集 id：续播时用它打开剧集页并跨季拼选集。</summary>
    string? SeriesId,
    int? SeasonNumber,
    int? EpisodeNumber,
    string? PosterPath,
    /// <summary>横版剧照：继续观看卡铺满画面用（与 macOS 同图源）。</summary>
    string? BackdropPath,
    long PositionSeconds,
    long DurationSeconds,
    long? LastPlayed);
