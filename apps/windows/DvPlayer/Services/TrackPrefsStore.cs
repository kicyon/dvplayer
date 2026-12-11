using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace DvPlayer.Services;

/// <summary>一条音轨偏好：下标对应 mpv 的 track-list 顺序，语言用于轨序变了以后重新认轨。</summary>
public sealed class AudioTrackPref
{
    /// <summary>-2 = 没选过。</summary>
    public int Index { get; set; } = TrackPrefsStore.Unset;
    public string? Language { get; set; }

    public AudioTrackPref Clone() => new()
    {
        Index = Index,
        Language = Language,
    };
}

/// <summary>
/// 一条字幕轨偏好：State 是 unset / off / on。
/// off = 用户明确关过（不要自动恢复），on = 选中 Index / Language / Title 这条。
/// Index 沿用 -2 = 没表态、-1 = 明确关闭。
/// </summary>
public sealed class SubtitleTrackPref
{
    public int Index { get; set; } = TrackPrefsStore.Unset;
    public string? Language { get; set; }
    public string? Title { get; set; }
    public string State { get; set; } = TrackPrefsStore.StateUnset;

    [JsonIgnore]
    public bool IsUnset => !IsOn && !IsOff;

    [JsonIgnore]
    public bool IsOff => string.Equals(State, TrackPrefsStore.StateOff,
        StringComparison.OrdinalIgnoreCase);

    [JsonIgnore]
    public bool IsOn => string.Equals(State, TrackPrefsStore.StateOn,
        StringComparison.OrdinalIgnoreCase);

    public SubtitleTrackPref Clone() => new()
    {
        Index = Index,
        Language = Language,
        Title = Title,
        State = State,
    };
}

/// <summary>
/// 一部影片的音轨 / 主辅字幕 / 字幕样式偏好。样式四项为 null = 没按影片覆盖，
/// 播放时用 <see cref="AppSettings"/> 里的全局值兜底。
/// </summary>
public sealed class TrackPrefEntry
{
    public AudioTrackPref Audio { get; set; } = new();
    public SubtitleTrackPref PrimarySubtitle { get; set; } = new();
    public SubtitleTrackPref SecondarySubtitle { get; set; } = new();

    /// <summary>主字号（0.6–1.6）。</summary>
    public double? SubtitleScale { get; set; }
    /// <summary>主字幕位置（0–100）。</summary>
    public double? SubtitlePosition { get; set; }
    /// <summary>辅字幕相对主字幕的字号比例（0.4–1.2）。</summary>
    public double? SecondarySubtitleRatio { get; set; }
    /// <summary>辅字幕位置（0–100）。</summary>
    public double? SecondarySubtitlePosition { get; set; }

    /// <summary>Unix 秒，最后改动时间。</summary>
    public long UpdatedAt { get; set; }

    [JsonIgnore]
    public bool IsEmpty =>
        Audio.Index == TrackPrefsStore.Unset && Audio.Language is null &&
        PrimarySubtitle.IsUnset && PrimarySubtitle.Index == TrackPrefsStore.Unset &&
        PrimarySubtitle.Language is null && PrimarySubtitle.Title is null &&
        SecondarySubtitle.IsUnset && SecondarySubtitle.Index == TrackPrefsStore.Unset &&
        SecondarySubtitle.Language is null && SecondarySubtitle.Title is null &&
        SubtitleScale is null && SubtitlePosition is null &&
        SecondarySubtitleRatio is null && SecondarySubtitlePosition is null;

    public TrackPrefEntry Clone()
    {
        var copy = (TrackPrefEntry)MemberwiseClone();
        copy.Audio = Audio.Clone();
        copy.PrimarySubtitle = PrimarySubtitle.Clone();
        copy.SecondarySubtitle = SecondarySubtitle.Clone();
        return copy;
    }
}

/// <summary>
/// 按影片记住的轨道偏好：%LOCALAPPDATA%\dvplayer\subtitle-prefs.json。
/// 只按 itemId 存一份，和 SkipMarkers / LocalProgress 同一套原子写 + 损坏容错。
/// </summary>
public static class TrackPrefsStore
{
    /// <summary>没选过（按服务器默认轨）。</summary>
    public const int Unset = -2;
    /// <summary>字幕「关闭」。</summary>
    public const int Off = -1;

    public const string StateUnset = "unset";
    public const string StateOff = "off";
    public const string StateOn = "on";

    private static readonly JsonSerializerOptions Json = new()
    {
        WriteIndented = true,
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
    };

    /// <summary>UI 线程和播放线程都会写，串行化避免互相覆盖。</summary>
    private static readonly object Gate = new();
    private static Dictionary<string, TrackPrefEntry>? _entries;

    private static string FilePath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "dvplayer", "subtitle-prefs.json");

    /// <summary>全部条目（副本；改完请用 Save 写回）。启动时一次性填 TrackPrefs 的内存表。</summary>
    public static Dictionary<string, TrackPrefEntry> All()
    {
        lock (Gate)
        {
            return Load().ToDictionary(pair => pair.Key, pair => pair.Value.Clone());
        }
    }

    /// <summary>按 itemId 取偏好；没有 / 读坏了都返回空条目，不影响播放。</summary>
    public static TrackPrefEntry Get(string itemId)
    {
        if (string.IsNullOrWhiteSpace(itemId))
        {
            return new TrackPrefEntry();
        }

        lock (Gate)
        {
            return Load().TryGetValue(itemId, out var entry)
                ? entry.Clone()
                : new TrackPrefEntry();
        }
    }

    public static void Save(string itemId, TrackPrefEntry entry)
    {
        if (string.IsNullOrWhiteSpace(itemId))
        {
            return;
        }

        lock (Gate)
        {
            var all = Load();
            entry.UpdatedAt = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            if (entry.IsEmpty)
            {
                all.Remove(itemId);
            }
            else
            {
                all[itemId] = entry.Clone();
            }

            Persist();
        }
    }

    public static void Remove(string itemId)
    {
        if (string.IsNullOrWhiteSpace(itemId))
        {
            return;
        }

        lock (Gate)
        {
            var all = Load();
            if (all.Remove(itemId))
            {
                Persist();
            }
        }
    }

    private static Dictionary<string, TrackPrefEntry> Load()
    {
        if (_entries is not null)
        {
            return _entries;
        }

        var loaded = new Dictionary<string, TrackPrefEntry>();
        try
        {
            if (File.Exists(FilePath))
            {
                loaded = JsonSerializer.Deserialize<Dictionary<string, TrackPrefEntry>>(
                    File.ReadAllText(FilePath), Json) ?? new();
            }
        }
        catch (Exception ex)
        {
            // 坏文件先挪走再当空表，否则下一次 Save 会把坏内容永久盖掉。
            try
            {
                var backup = FilePath + ".broken-" + DateTime.Now.ToString("yyyyMMddHHmmss");
                File.Move(FilePath, backup, overwrite: true);
                Trace.Write($"subtitle prefs load failed, moved to {backup}: {ex.Message}");
            }
            catch (Exception)
            {
                // 备份都失败就维持原状，至少别让启动崩掉。
            }
        }

        _entries = loaded;
        return _entries;
    }

    private static void Persist()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(FilePath)!);
            var temp = FilePath + ".tmp";
            // 先写临时文件再换名：写到一半崩掉不会留下坏 JSON。
            File.WriteAllText(temp, JsonSerializer.Serialize(_entries ?? new(), Json));
            File.Move(temp, FilePath, overwrite: true);
        }
        catch (Exception ex)
        {
            Trace.Write("subtitle prefs save failed: " + ex.Message);
        }
    }
}
