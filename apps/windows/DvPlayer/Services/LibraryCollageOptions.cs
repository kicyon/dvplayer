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

    /// <summary>默认开启：参考图就是「左侧色块 + 库名 + 右侧斜切海报拼贴」，
    /// 关掉只能退回三格海报。用户显式设过 false 仍然生效。</summary>
    public bool Enabled { get; init; } = true;

    private string _style = Slice;
    public string Style
    {
        get => _style;
        init => _style = string.Equals(value, Tilt, StringComparison.OrdinalIgnoreCase) ? Tilt : Slice;
    }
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

    public static IReadOnlyList<string> SelectArtwork(
        IEnumerable<(string? Kind, string? Poster, string? Backdrop)> items) =>
        items.OrderByDescending(item => string.Equals(item.Kind, "movie", StringComparison.OrdinalIgnoreCase))
            .Select(item => string.IsNullOrWhiteSpace(item.Poster) ? item.Backdrop : item.Poster)
            .Where(path => !string.IsNullOrWhiteSpace(path))
            .Cast<string>()
            .Distinct(StringComparer.Ordinal)
            .Take(8)
            .ToArray();

    public static string Fingerprint(params string?[] parts) =>
        Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(JsonSerializer.Serialize(parts))));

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
