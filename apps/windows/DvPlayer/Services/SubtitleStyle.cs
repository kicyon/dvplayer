using System.Globalization;
using System.Text.Json;
using System.Text.Json.Serialization;

namespace DvPlayer.Services;

public enum SubtitlePreset
{
    Default,
    Outline,
    Shadow,
}

public sealed record SubtitleFontOption(string Id, string Label, string Family);

/// <summary>
/// 字幕外观。三端同名同默认值，存进 settings.json 的 <c>subtitleStyle</c> 对象。
///
/// - <c>Size</c>：相对原字幕字号（0.6–1.6）；
/// - <c>Opacity</c>：0.2–1.0，下限留 0.2，避免调成全透明后以为字幕坏了；
/// - <c>ShadowSize</c> 是「阴影柔和度」：mpv 没有独立的阴影大小，映射到 <c>sub-blur</c>；
/// - <c>AssOverride</c>：内嵌 ASS 默认尊重脚本样式，打开后才强制套用用户样式。
/// </summary>
[JsonConverter(typeof(SubtitleStyleJsonConverter))]
public sealed class SubtitleStyle
{
    public const double MinSize = 0.6;
    public const double MaxSize = 1.6;
    public const double MinOpacity = 0.2;
    public const double MaxOpacity = 1.0;
    public const double MaxOutlineSize = 8;
    public const double MaxShadowOffset = 10;
    public const double MaxShadowSize = 10;
    public const double MinSecondaryRatio = 0.4;
    public const double MaxSecondaryRatio = 1.2;

    public string Font { get; set; } = "";
    public double Size { get; set; } = 1;
    public bool Bold { get; set; }
    public double Opacity { get; set; } = 1;
    public SubtitlePreset Preset { get; set; } = SubtitlePreset.Default;
    public double OutlineSize { get; set; } = 1.65;
    public string OutlineColor { get; set; } = "#FF000000";
    public double ShadowOffset { get; set; }
    public double ShadowSize { get; set; }
    public string ShadowColor { get; set; } = "#80000000";
    public bool AssOverride { get; set; }
    public double Position { get; set; } = 100;
    public double SecondaryRatio { get; set; } = 0.8;
    public double SecondaryPosition { get; set; } = 90;

    public static SubtitleStyle Default => new();

    public SubtitleStyle Clone() => (SubtitleStyle)MemberwiseClone();

    /// <summary>坏字段只回退自己，不让整份字幕样式 / 设置失效。</summary>
    public SubtitleStyle Normalized()
    {
        var copy = Clone();
        copy.Font = FontOptions.Any(option => option.Id == copy.Font) ? copy.Font : "";
        copy.Size = Clamp(copy.Size, MinSize, MaxSize, 1);
        copy.Opacity = Clamp(copy.Opacity, MinOpacity, MaxOpacity, 1);
        copy.OutlineSize = Clamp(copy.OutlineSize, 0, MaxOutlineSize, 1.65);
        copy.OutlineColor = IsValidColor(copy.OutlineColor) ? copy.OutlineColor : "#FF000000";
        copy.ShadowOffset = Clamp(copy.ShadowOffset, 0, MaxShadowOffset, 0);
        copy.ShadowSize = Clamp(copy.ShadowSize, 0, MaxShadowSize, 0);
        copy.ShadowColor = IsValidColor(copy.ShadowColor) ? copy.ShadowColor : "#80000000";
        copy.Position = Clamp(copy.Position, 0, 100, 100);
        copy.SecondaryRatio = Clamp(copy.SecondaryRatio, MinSecondaryRatio, MaxSecondaryRatio, 0.8);
        copy.SecondaryPosition = Clamp(copy.SecondaryPosition, 0, 100, 90);
        return copy;
    }

    /// <summary>选预设：只改描边 / 阴影，用户调好的字号、字体、透明度保留。</summary>
    public SubtitleStyle Applying(SubtitlePreset preset)
    {
        var copy = Clone();
        copy.Preset = preset;
        (copy.OutlineSize, copy.OutlineColor, copy.ShadowOffset, copy.ShadowSize, copy.ShadowColor) =
            preset switch
            {
                SubtitlePreset.Outline => (2.5, "#FF000000", 0.0, 0.0, "#80000000"),
                SubtitlePreset.Shadow => (0.0, "#FF000000", 2.5, 2.0, "#B3000000"),
                _ => (1.65, "#FF000000", 0.0, 0.0, "#80000000"),
            };
        return copy.Normalized();
    }

    public string ResolvedFontFamily => FontOptions.FirstOrDefault(option => option.Id == Font)?.Family ?? "";

    /// <summary>白色文字 + 不透明度，格式是 mpv 的 <c>#AARRGGBB</c>。</summary>
    public string MpvTextColor
    {
        get
        {
            var alpha = (int)Math.Round(Opacity * 255);
            return $"#{alpha:X2}FFFFFF";
        }
    }

    public string MpvAssOverride => AssOverride ? "force" : "scale";

    public static IReadOnlyList<SubtitleFontOption> FontOptions { get; } = new[]
    {
        new SubtitleFontOption("", "系统默认", ""),
        new SubtitleFontOption("rounded", "圆体", "Microsoft YaHei UI"),
        new SubtitleFontOption("serif", "衬线", "SimSun"),
        new SubtitleFontOption("mono", "等宽", "Consolas"),
    };

    public static IReadOnlyList<string> OutlinePalette { get; } = new[]
    {
        "#FF000000", "#FFFFFFFF", "#FF8E8E93", "#FFFFD60A", "#FF0A84FF", "#FFFF453A",
    };

    public static IReadOnlyList<string> ShadowPalette { get; } = new[]
    {
        "#80000000", "#B3000000", "#FF000000", "#998E8E93", "#99FFFFFF",
    };

    public static bool IsValidColor(string? hex) => TryParseColor(hex, out _);

    /// <summary>#RRGGBB / #AARRGGBB → 0xAARRGGBB。</summary>
    public static bool TryParseColor(string? hex, out uint argb)
    {
        argb = 0;
        if (string.IsNullOrWhiteSpace(hex))
        {
            return false;
        }

        var raw = hex.Trim().TrimStart('#');
        if (raw.Length is not (6 or 8) ||
            !uint.TryParse(raw, NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var value))
        {
            return false;
        }

        argb = raw.Length == 6 ? 0xFF000000u | value : value;
        return true;
    }

    public static string Format(double value) =>
        value.ToString("0.###", CultureInfo.InvariantCulture);

    private static double Clamp(double value, double min, double max, double fallback)
    {
        if (double.IsNaN(value) || double.IsInfinity(value))
        {
            return fallback;
        }

        return Math.Clamp(value, min, max);
    }
}

/// <summary>
/// 嵌套对象写坏（类型不对 / 不是对象）时返回默认样式，而不是抛异常让整份
/// settings.json 被当成损坏文件备份掉。
/// </summary>
public sealed class SubtitleStyleJsonConverter : JsonConverter<SubtitleStyle>
{
    public override SubtitleStyle Read(ref Utf8JsonReader reader, Type typeToConvert,
                                        JsonSerializerOptions options)
    {
        using var document = JsonDocument.ParseValue(ref reader);
        var root = document.RootElement;
        if (root.ValueKind != JsonValueKind.Object)
        {
            return SubtitleStyle.Default;
        }

        var style = SubtitleStyle.Default;
        style.Font = ReadString(root, "font", style.Font);
        style.Size = ReadDouble(root, "size", style.Size);
        style.Bold = ReadBool(root, "bold", style.Bold);
        style.Opacity = ReadDouble(root, "opacity", style.Opacity);
        style.Preset = ReadPreset(root, "preset", style.Preset);
        style.OutlineSize = ReadDouble(root, "outlineSize", style.OutlineSize);
        style.OutlineColor = ReadString(root, "outlineColor", style.OutlineColor);
        style.ShadowOffset = ReadDouble(root, "shadowOffset", style.ShadowOffset);
        style.ShadowSize = ReadDouble(root, "shadowSize", style.ShadowSize);
        style.ShadowColor = ReadString(root, "shadowColor", style.ShadowColor);
        style.AssOverride = ReadBool(root, "assOverride", style.AssOverride);
        style.Position = ReadDouble(root, "position", style.Position);
        style.SecondaryRatio = ReadDouble(root, "secondaryRatio", style.SecondaryRatio);
        style.SecondaryPosition = ReadDouble(root, "secondaryPosition", style.SecondaryPosition);
        return style.Normalized();
    }

    public override void Write(Utf8JsonWriter writer, SubtitleStyle value,
                               JsonSerializerOptions options)
    {
        var style = value.Normalized();
        writer.WriteStartObject();
        writer.WriteString("font", style.Font);
        writer.WriteNumber("size", style.Size);
        writer.WriteBoolean("bold", style.Bold);
        writer.WriteNumber("opacity", style.Opacity);
        writer.WriteString("preset", style.Preset.ToString().ToLowerInvariant());
        writer.WriteNumber("outlineSize", style.OutlineSize);
        writer.WriteString("outlineColor", style.OutlineColor);
        writer.WriteNumber("shadowOffset", style.ShadowOffset);
        writer.WriteNumber("shadowSize", style.ShadowSize);
        writer.WriteString("shadowColor", style.ShadowColor);
        writer.WriteBoolean("assOverride", style.AssOverride);
        writer.WriteNumber("position", style.Position);
        writer.WriteNumber("secondaryRatio", style.SecondaryRatio);
        writer.WriteNumber("secondaryPosition", style.SecondaryPosition);
        writer.WriteEndObject();
    }

    private static bool TryGet(JsonElement root, string name, out JsonElement element)
    {
        foreach (var property in root.EnumerateObject())
        {
            if (string.Equals(property.Name, name, StringComparison.OrdinalIgnoreCase))
            {
                element = property.Value;
                return true;
            }
        }

        element = default;
        return false;
    }

    private static string ReadString(JsonElement root, string name, string fallback) =>
        TryGet(root, name, out var element) && element.ValueKind == JsonValueKind.String
            ? element.GetString() ?? fallback
            : fallback;

    private static double ReadDouble(JsonElement root, string name, double fallback) =>
        TryGet(root, name, out var element) && element.ValueKind == JsonValueKind.Number &&
        element.TryGetDouble(out var value)
            ? value
            : fallback;

    private static bool ReadBool(JsonElement root, string name, bool fallback) =>
        TryGet(root, name, out var element) && element.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? element.GetBoolean()
            : fallback;

    private static SubtitlePreset ReadPreset(JsonElement root, string name, SubtitlePreset fallback)
    {
        if (!TryGet(root, name, out var element) || element.ValueKind != JsonValueKind.String)
        {
            return fallback;
        }

        return Enum.TryParse<SubtitlePreset>(element.GetString(), ignoreCase: true, out var preset)
            ? preset
            : fallback;
    }
}
