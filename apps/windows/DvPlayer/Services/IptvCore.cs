using System.IO;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace DvPlayer.Services;

/// <summary>
/// 直播（IPTV）的共享核心绑定。
///
/// 订阅解析、请求头、EPG、刷新、收藏、测速与播放计划都在 Rust core；这里只做
/// JSON 搬运。字段名与 <c>core/media/src/iptv/mod.rs</c> 的 camelCase 一致。
/// 所有方法都是阻塞的网络 / 磁盘调用，界面侧用 <see cref="Task.Run(Action)"/> 包一层。
/// </summary>
public sealed class IptvCore
{
    private const string Lib = "dvplayer_media";

    private static readonly JsonSerializerOptions Json = new()
    {
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
    };

    private readonly string _dataDir;

    public IptvCore(string? dataDir = null)
    {
        _dataDir = dataDir ?? Path.GetDirectoryName(AppSettings.FilePath)!;
        Call<JsonElement>("setDir", new { dir = _dataDir });
    }

    public IptvListDto List() => Call<IptvListDto>("list", new { });

    public IptvSubscriptionDto Save(IptvSubscriptionDto subscription) =>
        Call<IptvSubscriptionDto>("save", new { subscription });

    public void Remove(string id) => CallOk("remove", new { id });

    public IptvSubscriptionDto Activate(string id) => Call<IptvSubscriptionDto>("activate", new { id });

    /// <summary>拉取并解析订阅。慢（网络），调用方放后台线程。</summary>
    public IptvSubscriptionDto Refresh(string id) => Call<IptvSubscriptionDto>("refresh", new { id });

    public List<IptvSubscriptionDto> RefreshDue() =>
        Call<List<IptvSubscriptionDto>>("refreshDue", new { });

    public IptvChannelsDto Channels(string id, string group = "", string query = "", bool favoritesOnly = false) =>
        Call<IptvChannelsDto>("channels", new { id, group, query, favoritesOnly });

    public IptvSubscriptionDto Favorite(string id, string channelId, bool favorite) =>
        Call<IptvSubscriptionDto>("favorite", new { id, channelId, favorite });

    public IptvEpgDto Epg(string id, IEnumerable<string> channelIds)
    {
        var offset = (int)TimeZoneInfo.Local.GetUtcOffset(DateTime.Now).TotalMinutes;
        return Call<IptvEpgDto>("epg", new { id, channelIds, utcOffsetMinutes = offset });
    }

    public Dictionary<string, long> Probe(string id, IEnumerable<string> channelIds) =>
        Call<Dictionary<string, long>>("probe", new { id, channelIds });

    public IptvPlayPlanDto Play(string id, string channelId) =>
        Call<IptvPlayPlanDto>("play", new { id, channelId });

    public void SetGlobalEpg(string url) => CallOk("setGlobalEpg", new { url });

    // —— 内部 ——

    private sealed record Envelope<T>(bool Ok, T? Data, string? Error);

    private static T Call<T>(string op, object payload)
    {
        var text = Invoke(op, payload);
        var envelope = JsonSerializer.Deserialize<Envelope<T>>(text, Json)
            ?? throw new InvalidOperationException("直播核心返回为空");
        if (!envelope.Ok)
        {
            throw new InvalidOperationException(envelope.Error ?? "直播操作失败");
        }
        return envelope.Data ?? throw new InvalidOperationException("核心没有返回数据");
    }

    private static void CallOk(string op, object payload)
    {
        var text = Invoke(op, payload);
        var envelope = JsonSerializer.Deserialize<Envelope<JsonElement>>(text, Json)
            ?? throw new InvalidOperationException("直播核心返回为空");
        if (!envelope.Ok)
        {
            throw new InvalidOperationException(envelope.Error ?? "直播操作失败");
        }
    }

    private static string Invoke(string op, object payload)
    {
        var json = JsonSerializer.Serialize(payload, Json);
        var pointer = dv_iptv_call(op, json);
        if (pointer == IntPtr.Zero)
        {
            throw new InvalidOperationException("直播核心返回了空指针");
        }
        try
        {
            return Marshal.PtrToStringUTF8(pointer) ?? "{}";
        }
        finally
        {
            dv_string_free(pointer);
        }
    }

    [DllImport(Lib, EntryPoint = "dv_iptv_call", CallingConvention = CallingConvention.Cdecl)]
    private static extern IntPtr dv_iptv_call(string op, string payload);

    [DllImport(Lib, EntryPoint = "dv_string_free", CallingConvention = CallingConvention.Cdecl)]
    private static extern void dv_string_free(IntPtr text);
}

public sealed class IptvSubscriptionDto
{
    public string Id { get; set; } = "";
    public string Name { get; set; } = "";
    public string Url { get; set; } = "";
    /// <summary>列表卡片只用这个（已隐藏路径和 userid/sign）。</summary>
    public string UrlMasked { get; set; } = "";
    public string EpgUrl { get; set; } = "";
    public string TvgUrl { get; set; } = "";
    public string UserAgent { get; set; } = "";
    public string Referer { get; set; } = "";
    /// <summary>多行 <c>Name=Value</c>。</summary>
    public string Headers { get; set; } = "";
    public string Proxy { get; set; } = "";
    public bool HeadersForSource { get; set; }
    public bool AutoRefresh { get; set; } = true;
    public int RefreshMinutes { get; set; } = 24 * 60;
    public bool HidePreview { get; set; }
    public bool HideLatency { get; set; }
    public bool HideLogo { get; set; }
    public bool HideGroups { get; set; }
    public int ChannelCount { get; set; }
    public int GroupCount { get; set; }
    public int FavoriteCount { get; set; }
    public long LastRefreshMs { get; set; }
    /// <summary>never / ready / error。</summary>
    public string LastStatus { get; set; } = "never";
    public string LastError { get; set; } = "";
    public bool Active { get; set; }
}

public sealed record IptvListDto(string ActiveId, string GlobalEpgUrl, List<IptvSubscriptionDto> Subscriptions);
public sealed record IptvGroupDto(string Name, int Count);
public sealed record IptvChannelDto(
    string Id, string Name, string? TvgId, string? TvgName, string? Logo,
    List<string> Groups, string? Number, string UrlMasked, bool Favorite);
public sealed record IptvChannelsDto(List<IptvGroupDto> Groups, List<IptvChannelDto> Channels, int Total);
public sealed record IptvProgrammeDto(string Title, string? Description, long StartMs, long? EndMs);
public sealed record IptvEpgDto(string Source, Dictionary<string, List<IptvProgrammeDto>> Channels, string? Error);
public sealed record IptvPlayPlanDto(
    string Url, List<HttpHeaderDto> Headers, string Proxy, string Title, bool Live);
