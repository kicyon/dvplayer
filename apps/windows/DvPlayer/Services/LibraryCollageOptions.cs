using System.Globalization;
using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace DvPlayer.Services;

public sealed record LibraryCollageOptions
{
    public const string Slice = "slice";
    public const string Tilt = "tilt";
    public const string CinemaGallery = "cinemaGallery";
    public const string DiagonalHero = "diagonalHero";
    public const string AuroraFan = "auroraFan";
    public const string CinemaSlash = "cinemaSlash";
    public const string EditorialCinema = "editorialCinema";
    public const string InfinityWall = "infinityWall";
    public const string VintageFilm = "vintageFilm";
    public const string MirrorCinema = "mirrorCinema";
    public const string TripleScreen = "tripleScreen";
    public const string MemoryAlbum = "memoryAlbum";
    public const string ComicPanels = "comicPanels";
    public const string CollectorStack = "collectorStack";
    public const string HexaMosaic = "hexaMosaic";
    public const string OrbitCinema = "orbitCinema";
    public const string IsometricGrid = "isometricGrid";

    public static readonly IReadOnlyList<(string Id, string Label)> Styles = new[]
    {
        (Slice, "斜切色幕"), (Tilt, "经典斜影"), (CinemaGallery, "光影长廊"),
        (DiagonalHero, "锋芒"), (AuroraFan, "流光叠影"), (CinemaSlash, "银幕裂变"),
        (EditorialCinema, "电影杂志"), (InfinityWall, "无限长廊"), (VintageFilm, "胶片时代"),
        (MirrorCinema, "镜面影院"), (TripleScreen, "三联巨幕"), (MemoryAlbum, "时光相册"),
        (ComicPanels, "漫画分镜"), (CollectorStack, "典藏书架"), (HexaMosaic, "蜂巢万象"),
        (OrbitCinema, "星环影院"), (IsometricGrid, "等距画廊"),
    };

    /// <summary>默认开启：参考图就是「左侧色块 + 库名 + 右侧斜切海报拼贴」，
    /// 关掉只能退回三格海报。用户显式设过 false 仍然生效。</summary>
    public bool Enabled { get; init; } = true;

    private string _style = Slice;
    public string Style
    {
        get => _style;
        init => _style = NormalizeStyle(value);
    }

    public static string NormalizeStyle(string? value)
    {
        var match = Styles.FirstOrDefault(item =>
            string.Equals(item.Id, value, StringComparison.OrdinalIgnoreCase));
        return match.Id ?? Slice;
    }

    public static (int Posters, int Backdrops) ArtworkNeeds(string? style) =>
        NormalizeStyle(style) switch
        {
            Tilt or Slice => (9, 0),
            CinemaGallery => (6, 2),
            DiagonalHero => (1, 1),
            AuroraFan => (0, 4),
            CinemaSlash => (6, 0),
            EditorialCinema => (6, 2),
            InfinityWall => (8, 0),
            VintageFilm => (5, 3),
            MirrorCinema => (6, 0),
            TripleScreen => (3, 1),
            MemoryAlbum => (0, 7),
            ComicPanels => (1, 6),
            CollectorStack => (8, 2),
            HexaMosaic => (21, 3),
            OrbitCinema => (7, 6),
            IsometricGrid => (0, 20),
            _ => (9, 0),
        };
}

internal static class LibraryCollagePolicy
{
    public const int MaxImageBytes = 8 * 1024 * 1024;

    public static async Task<byte[]> ReadBoundedAsync(Stream source, int limit, CancellationToken cancellation)
    {
        using var output = new MemoryStream();
        var buffer = new byte[64 * 1024];
        while (true)
        {
            var read = await source.ReadAsync(buffer, cancellation).ConfigureAwait(false);
            if (read == 0) return output.ToArray();
            if (output.Length + read > limit) throw new InvalidDataException("Image exceeds the size limit.");
            await output.WriteAsync(buffer.AsMemory(0, read), cancellation).ConfigureAwait(false);
        }
    }

    public static IReadOnlyList<string> SelectPosters(
        IEnumerable<(string? Kind, string? Poster, string? Backdrop)> items, int limit) =>
        items.OrderByDescending(item => string.Equals(item.Kind, "movie", StringComparison.OrdinalIgnoreCase))
            .Select(item => item.Poster)
            .Where(path => !string.IsNullOrWhiteSpace(path))
            .Cast<string>()
            .Distinct(StringComparer.Ordinal)
            .Take(limit)
            .ToArray();

    public static IReadOnlyList<string> SelectBackdrops(
        IEnumerable<(string? Kind, string? Poster, string? Backdrop)> items, int limit) =>
        items.OrderByDescending(item => string.Equals(item.Kind, "movie", StringComparison.OrdinalIgnoreCase))
            .Select(item => item.Backdrop)
            .Where(path => !string.IsNullOrWhiteSpace(path))
            .Cast<string>()
            .Distinct(StringComparer.Ordinal)
            .Take(limit)
            .ToArray();

    /// <summary>WPF 的 Bgra32 按 B,G,R,A 排列；统一从字节解出 R/G/B。</summary>
    public static (byte R, byte G, byte B) BgraToRgb(byte blue, byte green, byte red) =>
        (red, green, blue);

    public static string Fingerprint(params string?[] parts) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(parts))));

    /// <summary>
    /// 图片 / 拼贴缓存作用域指纹。只跟「会让图变掉」的输入走：核心实例标识、
    /// 当前源、源配置、拼贴偏好、随机播放开关。
    /// 不含任何连接状态（正在连接 / 已连接 / 失败、ok 源集合）：冷启动各源陆续
    /// 连上或超时的那几轮整页重载采到的作用域相同，拼贴与海报缓存全命中，
    /// 封面不重复下载 / 解码、不重绘。核心实例或配置变了作用域才变：旧核心的图
    /// 不能再用，旧配置的缓存作废。
    /// 必须是纯函数且跨进程稳定（不含 Guid / 时间 / 指针量）：磁盘缓存键含
    /// 作用域，重启后同一配置要能命中同一份磁盘文件。
    /// </summary>
    public static string ArtworkScope(
        string? coreInstanceId, string? lastSourceId,
        string sourcesJson, string collagesJson, string shuffle) =>
        Fingerprint("artwork-scope-v1", coreInstanceId, lastSourceId,
            sourcesJson, collagesJson, shuffle);

    /// <summary>
    /// 带作用域的图片下载磁盘缓存键（PosterLoader 落盘文件名用它哈希）。
    /// <paramref name="headers"/> 刻意不参与键：鉴权头（飞牛 Authorization 等）
    /// 随登录会话轮换，进键的话重启后拼贴海报在磁盘上全部 miss、整组重下
    /// （条目 113 / FIX-REPORT §2.5 的用户可感代价）。headers 只影响鉴权、
    /// 不改变同一 URL 的响应内容：鉴权失败是非 2xx，PosterLoader 在写盘前
    /// 就返回 null、不会缓存任何东西；200 但解不出图时解码失败分支会删掉
    /// 文件。所以同 scope + url + proxy 就是同一张图，跨登录会话可共享。
    /// proxy 仍参与键：不同代理理论上可以返回不同内容。
    /// 必须是纯函数且跨进程稳定（不含 Guid / 时间 / 指针量）：重启后同一
    /// 作用域要能命中同一份磁盘文件。
    /// </summary>
    public static string PosterDiskKey(
        string cacheScope, string url,
        IReadOnlyList<HttpHeaderDto>? headers, string? proxy) =>
        Fingerprint("poster-disk-v1", cacheScope, url, proxy);

    // Clip at text-element boundaries: an emoji or combining character is never split.
    public static string Ellipsize(string text, double width, Func<string, double> measure)
    {
        if (width <= 0) return string.Empty;
        if (measure(text) <= width) return text;
        if (measure("…") > width) return string.Empty;
        var boundaries = StringInfo.ParseCombiningCharacters(text);
        var low = 0;
        var high = boundaries.Length;
        while (low < high)
        {
            var middle = (low + high + 1) / 2;
            var end = middle == boundaries.Length ? text.Length : boundaries[middle];
            if (measure(text[..end] + "…") <= width) low = middle;
            else high = middle - 1;
        }
        var length = low == boundaries.Length ? text.Length : boundaries[low];
        return text[..length] + "…";
    }

}
