namespace DvPlayer.Services;

/// <summary>展示用分辨率：`high_code`→高清、`standard_code`→标清，其它下划线技术码隐藏。</summary>
public static class DisplayResolution
{
    public static string? Readable(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return null;
        var value = raw.Trim();
        if (value.Equals("high_code", StringComparison.OrdinalIgnoreCase)) return "高清";
        if (value.Equals("standard_code", StringComparison.OrdinalIgnoreCase)) return "标清";
        return value.Contains('_') ? null : value;
    }
}
