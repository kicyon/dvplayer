using System.Linq;
using System.Globalization;
using System.Text.Json;
using DvPlayer.Services;

var tests = new (string Name, Action Run)[]
{
    ("subtitle style defaults match other platforms", () =>
    {
        var style = SubtitleStyle.Default;
        Require(style.Font == "");
        Require(Math.Abs(style.Size - 1) < 0.0001);
        Require(!style.Bold);
        Require(Math.Abs(style.Opacity - 1) < 0.0001);
        Require(style.Preset == SubtitlePreset.Default);
        Require(Math.Abs(style.OutlineSize - 1.65) < 0.0001);
        Require(style.OutlineColor == "#FF000000");
        Require(Math.Abs(style.ShadowOffset) < 0.0001);
        Require(Math.Abs(style.ShadowSize) < 0.0001);
        Require(style.ShadowColor == "#80000000");
        Require(!style.AssOverride);
        Require(Math.Abs(style.Position - 100) < 0.0001);
        Require(Math.Abs(style.SecondaryRatio - 0.8) < 0.0001);
        Require(Math.Abs(style.SecondaryPosition - 90) < 0.0001);
    }),
    ("subtitle presets only change outline and shadow", () =>
    {
        var style = new SubtitleStyle
        {
            Font = "serif", Size = 1.25, Bold = true, Opacity = 0.75,
            AssOverride = true, Position = 80, SecondaryRatio = 0.7, SecondaryPosition = 70,
        }.Applying(SubtitlePreset.Outline);
        Require(style.Preset == SubtitlePreset.Outline);
        Require(Math.Abs(style.OutlineSize - 2.5) < 0.0001);
        Require(Math.Abs(style.ShadowOffset) < 0.0001);
        Require(style.Font == "serif" && Math.Abs(style.Size - 1.25) < 0.0001);
        Require(style.Bold && style.AssOverride);

        style = style.Applying(SubtitlePreset.Shadow);
        Require(Math.Abs(style.OutlineSize) < 0.0001);
        Require(Math.Abs(style.ShadowOffset - 2.5) < 0.0001);
        Require(Math.Abs(style.ShadowSize - 2) < 0.0001);
        Require(style.ShadowColor == "#B3000000");
        Require(Math.Abs(style.Size - 1.25) < 0.0001);
    }),
    ("subtitle style normalizes bad values", () =>
    {
        var style = new SubtitleStyle
        {
            Font = "comic-sans", Size = 9, Opacity = -1, OutlineSize = -4,
            OutlineColor = "red", ShadowOffset = 99, ShadowSize = -2,
            ShadowColor = "#12", Position = 200, SecondaryRatio = 0,
            SecondaryPosition = -20,
        }.Normalized();
        Require(style.Font == "");
        Require(Math.Abs(style.Size - SubtitleStyle.MaxSize) < 0.0001);
        Require(Math.Abs(style.Opacity - SubtitleStyle.MinOpacity) < 0.0001);
        Require(Math.Abs(style.OutlineSize) < 0.0001);
        Require(style.OutlineColor == "#FF000000");
        Require(Math.Abs(style.ShadowOffset - SubtitleStyle.MaxShadowOffset) < 0.0001);
        Require(Math.Abs(style.ShadowSize) < 0.0001);
        Require(style.ShadowColor == "#80000000");
        Require(Math.Abs(style.Position - 100) < 0.0001);
        Require(Math.Abs(style.SecondaryRatio - SubtitleStyle.MinSecondaryRatio) < 0.0001);
        Require(Math.Abs(style.SecondaryPosition) < 0.0001);
    }),
    ("subtitle style json falls back per field", () =>
    {
        var style = JsonSerializer.Deserialize<SubtitleStyle>(
            "{\"font\":7,\"size\":\"big\",\"bold\":true,\"opacity\":-3,\"preset\":\"striped\"," +
            "\"outlineSize\":2.25,\"outlineColor\":\"nope\",\"shadowOffset\":\"far\"," +
            "\"shadowSize\":1.5,\"shadowColor\":\"#99FFFFFF\",\"assOverride\":true," +
            "\"position\":40,\"secondaryRatio\":0.5,\"secondaryPosition\":30}")!;
        Require(style.Font == "");
        Require(Math.Abs(style.Size - 1) < 0.0001);
        Require(style.Bold);
        Require(Math.Abs(style.Opacity - SubtitleStyle.MinOpacity) < 0.0001);
        Require(style.Preset == SubtitlePreset.Default);
        Require(Math.Abs(style.OutlineSize - 2.25) < 0.0001);
        Require(style.OutlineColor == "#FF000000");
        Require(Math.Abs(style.ShadowOffset) < 0.0001);
        Require(Math.Abs(style.ShadowSize - 1.5) < 0.0001);
        Require(style.ShadowColor == "#99FFFFFF");
        Require(style.AssOverride);
        Require(Math.Abs(style.Position - 40) < 0.0001);
        Require(Math.Abs(style.SecondaryRatio - 0.5) < 0.0001);
        Require(Math.Abs(style.SecondaryPosition - 30) < 0.0001);
    }),
    ("subtitle style missing or non-object falls back to defaults", () =>
    {
        var empty = JsonSerializer.Deserialize<SubtitleStyle>("{}")!;
        Require(empty.Font == "" && Math.Abs(empty.Size - 1) < 0.0001);
        Require(Math.Abs(empty.OutlineSize - 1.65) < 0.0001);
        Require(empty.ShadowColor == "#80000000" && !empty.AssOverride);

        var wrong = JsonSerializer.Deserialize<SubtitleStyle>("\"broken\"")!;
        Require(Math.Abs(wrong.Size - 1) < 0.0001);
        Require(Math.Abs(wrong.SecondaryPosition - 90) < 0.0001);
    }),
    ("subtitle style json round trips", () =>
    {
        var style = new SubtitleStyle
        {
            Font = "mono", Size = 1.3, Bold = true, Opacity = 0.6,
            Preset = SubtitlePreset.Shadow, OutlineSize = 0.25,
            OutlineColor = "#FF8E8E93", ShadowOffset = 3, ShadowSize = 1.5,
            ShadowColor = "#990A84FF", AssOverride = true, Position = 88,
            SecondaryRatio = 0.65, SecondaryPosition = 60,
        };
        var restored = JsonSerializer.Deserialize<SubtitleStyle>(JsonSerializer.Serialize(style))!;
        Require(restored.Font == "mono" && restored.Bold && restored.AssOverride);
        Require(restored.Preset == SubtitlePreset.Shadow);
        Require(Math.Abs(restored.Size - 1.3) < 0.0001);
        Require(Math.Abs(restored.OutlineSize - 0.25) < 0.0001);
        Require(restored.ShadowColor == "#990A84FF");
    }),
    ("missing settings are enabled slice", () =>
    {
        var value = JsonSerializer.Deserialize<LibraryCollageOptions>("{}")!;
        Require(value.Enabled && value.Style == "slice");
    }),
    ("unknown and null styles degrade to slice", () =>
    {
        foreach (var style in new[] { "\"future\"", "null", "\"\"" })
            Require(JsonSerializer.Deserialize<LibraryCollageOptions>("{\"Style\":" + style + "}")!.Style == "slice");
    }),
    ("style round trips", () =>
    {
        var value = new LibraryCollageOptions { Enabled = true, Style = "TILT" };
        Require(JsonSerializer.Deserialize<LibraryCollageOptions>(JsonSerializer.Serialize(value)) == value);
        Require(value.Style == "tilt");
    }),
    ("server preferences are isolated", () =>
    {
        var prefs = new Dictionary<string, LibraryCollageOptions>
        {
            ["server-a"] = new() { Enabled = true, Style = "tilt" },
            ["server-b"] = new(),
        };
        var restored = JsonSerializer.Deserialize<Dictionary<string, LibraryCollageOptions>>(JsonSerializer.Serialize(prefs))!;
        restored["server-a"] = restored["server-a"] with { Enabled = false };
        Require(restored["server-b"].Enabled && restored["server-b"].Style == "slice");
        Require(restored["server-a"].Style == "tilt");
    }),
    ("old kind filters do not disable a source", () =>
    {
        var value = JsonSerializer.Deserialize<LibraryCollageOptions>("{\"autoLibraryCollage\":true,\"libraryCollageKinds\":[\"plex\"]}")!;
        Require(value.Enabled);
    }),
    ("artwork prefers movies and keeps posters and stills separate", () =>
    {
        var items = new (string?, string?, string?)[]
        {
            ("show", "show", "show-still"), ("movie", "movie", "backdrop"),
            ("movie", "movie", null), ("movie", " ", "fallback"), ("folder", null, null),
        };
        Require(LibraryCollagePolicy.SelectPosters(items, 8)
            .SequenceEqual(new[] { "movie", "show" }));
        Require(LibraryCollagePolicy.SelectBackdrops(items, 8)
            .SequenceEqual(new[] { "backdrop", "fallback", "show-still" }));
    }),
    ("empty and single image are accepted", () =>
    {
        var empty = Array.Empty<(string?, string?, string?)>();
        Require(LibraryCollagePolicy.SelectPosters(empty, 8).Count == 0);
        Require(LibraryCollagePolicy.SelectBackdrops(empty, 8).Count == 0);
        var one = new[] { ((string?)"show", (string?)"one", (string?)null) };
        Require(LibraryCollagePolicy.SelectPosters(one, 8).Count == 1);
        Require(LibraryCollagePolicy.SelectBackdrops(one, 8).Count == 0);
    }),
    ("artwork requests stay bounded", () =>
    {
        var items = Enumerable.Range(0, 10000)
            .Select(i => ((string?)"movie", (string?)i.ToString(), (string?)(i + "b")));
        Require(LibraryCollagePolicy.SelectPosters(items, 21).Count == 21);
        Require(LibraryCollagePolicy.SelectBackdrops(items, 20).Count == 20);
    }),
    ("bgra bytes keep red green blue channels", () =>
    {
        Require(LibraryCollagePolicy.BgraToRgb(0, 0, 255) == ((byte)255, (byte)0, (byte)0));
        Require(LibraryCollagePolicy.BgraToRgb(0, 255, 0) == ((byte)0, (byte)255, (byte)0));
        Require(LibraryCollagePolicy.BgraToRgb(255, 0, 0) == ((byte)0, (byte)0, (byte)255));
    }),
    ("all seventeen style ids stay stable", () =>
    {
        var expected = new[]
        {
            "slice", "tilt", "cinemaGallery", "diagonalHero", "auroraFan",
            "cinemaSlash", "editorialCinema", "infinityWall", "vintageFilm",
            "mirrorCinema", "tripleScreen", "memoryAlbum", "comicPanels",
            "collectorStack", "hexaMosaic", "orbitCinema", "isometricGrid",
        };
        Require(LibraryCollageOptions.Styles.Select(item => item.Id).SequenceEqual(expected));
        Require(LibraryCollageOptions.Styles.All(item => !string.IsNullOrWhiteSpace(item.Label)));
        Require(LibraryCollageOptions.NormalizeStyle("TILT") == "tilt");
        Require(LibraryCollageOptions.NormalizeStyle("unsupported") == "slice");
        foreach (var style in expected)
        {
            var needs = LibraryCollageOptions.ArtworkNeeds(style);
            Require(needs.Posters is >= 0 and <= 21);
            Require(needs.Backdrops is >= 0 and <= 20);
            Require(needs.Posters + needs.Backdrops > 0);
        }
    }),
    ("cache keys include source credentials style title and order", () =>
    {
        var baseline = new[] { "server-a", "token-a", "slice", "电影", "a,b" };
        var keys = new HashSet<string> { LibraryCollagePolicy.Fingerprint(baseline) };
        for (var i = 0; i < baseline.Length; i++)
        {
            var changed = baseline.ToArray();
            changed[i] += "-changed";
            Require(keys.Add(LibraryCollagePolicy.Fingerprint(changed)));
        }
        Require(LibraryCollagePolicy.Fingerprint("a|b", "c") != LibraryCollagePolicy.Fingerprint("a", "b|c"));
    }),
    ("long titles preserve emoji and combining marks", () =>
    {
        static double Measure(string text) => StringInfo.ParseCombiningCharacters(text).Length;
        Require(LibraryCollagePolicy.Ellipsize("👩‍🚀电影影院", 3, Measure) == "👩‍🚀电…");
        Require(LibraryCollagePolicy.Ellipsize("e\u0301abcd", 2, Measure) == "e\u0301…");
        Require(LibraryCollagePolicy.Ellipsize("👩‍🚀", 1, Measure) == "👩‍🚀");
        Require(LibraryCollagePolicy.Ellipsize("电影", 0, Measure) == "");
    }),
    ("library titles stay on one uniform line", () =>
    {
        // 一行放得下就整段保留：不再出现「一个字加省略号」。
        static double Measure(string text) => StringInfo.ParseCombiningCharacters(text).Length;
        Require(LibraryCollagePolicy.Ellipsize("电影", 4, Measure) == "电影");
        Require(LibraryCollagePolicy.Ellipsize("经典动画", 4, Measure) == "经典动画");
        // 放不下时按字符边界省略，省略号占一格。
        Require(LibraryCollagePolicy.Ellipsize("经典动画电视频道", 4, Measure) == "经典动…");
        // emoji 不被拆开。
        Require(LibraryCollagePolicy.Ellipsize("👩‍🚀电影", 2, Measure) == "👩‍🚀…");
    }),
    ("very long server titles use bounded measurements", () =>
    {
        var measurements = 0;
        var shown = LibraryCollagePolicy.Ellipsize(new string('影', 10000), 20, value =>
        {
            if (++measurements > 32) throw new InvalidOperationException("Unbounded title measurements");
            return value.Length;
        });
        Require(shown == new string('影', 19) + "…");
    }),
    ("image streams reject excess bytes before storing", () =>
    {
        using var valid = new MemoryStream(new byte[16]);
        Require(LibraryCollagePolicy.ReadBoundedAsync(valid, 16, default).GetAwaiter().GetResult().Length == 16);
        using var oversized = new MemoryStream(new byte[17]);
        try
        {
            LibraryCollagePolicy.ReadBoundedAsync(oversized, 16, default).GetAwaiter().GetResult();
            throw new InvalidOperationException("Oversized image was accepted");
        }
        catch (InvalidDataException) { }
    }),
    ("image stream cancellation stops reading", () =>
    {
        using var cancelled = new CancellationTokenSource();
        cancelled.Cancel();
        using var source = new MemoryStream(new byte[16]);
        try
        {
            LibraryCollagePolicy.ReadBoundedAsync(source, 16, cancelled.Token).GetAwaiter().GetResult();
            throw new InvalidOperationException("Cancelled stream was read");
        }
        catch (OperationCanceledException) { }
    }),
    ("logo capture keeps returned bytes for decoding", () =>
    {
        // 防回归：台标调用点曾把 ReadBoundedAsync 的返回值丢掉、改读自建的空流，
        // bytes 恒 0 字节 → BitmapImage.EndInit() 必抛 NotSupportedException。
        // 本例用与修复后调用点完全相同的捕获形状钉住契约：字节来自返回值。
        // 真解码验证在 Windows 测试机回归阶段做（本工程不引用 WPF，测不了 BitmapImage）。
        var png = Convert.FromHexString(
            "89504e470d0a1a0a0000000d4948445200" +
            "000001000000010802000000907753de0000000c4944415478da63f8cfc0000003010100f7034143" +
            "0000000049454e44ae426082");
        using var source = new MemoryStream(png);
        var bytes = LibraryCollagePolicy.ReadBoundedAsync(source, png.Length + 1, default).GetAwaiter().GetResult();
        Require(bytes.Length > 0);
        Require(bytes.SequenceEqual(png));
        Require(bytes[0] == 0x89 && bytes[1] == (byte)'P');
    }),
    ("hero resume matches episode records by parent and series ids", () =>
    {
        // Plex / Emby 的 hero 条目是剧集，记录的 itemId 是单集：
        // 只按 itemId 精确匹配会漏掉整类记录（mac resumeRecord 同一条规则）。
        var episode = new PlayRecordDto(
            "ep-1", "第 1 集", "src-a", "某剧", "season-1", "series-1",
            1, 1, null, null, 300, 2400, 100);
        Require(HeroResumeMatch.PointsAt(episode, "series-1"));
        Require(HeroResumeMatch.PointsAt(episode, "season-1"));
        Require(HeroResumeMatch.ResumeFor(new[] { episode }, "series-1") is { ItemId: "ep-1" });
        Require(HeroResumeMatch.ResumeFor(new[] { episode }, "other") is null);
    }),
    ("hero resume prefers the most recent unfinished record", () =>
    {
        var old = new PlayRecordDto(
            "ep-1", "第 1 集", "src-a", "某剧", "season-1", "series-1", 1, 1, null, null, 60, 2400, 10);
        var recent = new PlayRecordDto(
            "ep-9", "第 9 集", "src-a", "某剧", "season-1", "series-1", 1, 9, null, null, 60, 2400, 90);
        Require(HeroResumeMatch.ResumeFor(new[] { old, recent }, "series-1") is { ItemId: "ep-9" });
    }),
    ("finished records are not resume candidates", () =>
    {
        var finished = new PlayRecordDto(
            "movie-1", "电影", "src-a", null, null, null, null, null, null, null, 2390, 2400, 5);
        Require(!HeroResumeMatch.IsUnfinished(finished));
        Require(HeroResumeMatch.ResumeFor(new[] { finished }, "movie-1") is null);
        // 时长未知（还没刮削到）：旧行为保留，可续播。
        var unknown = finished with { DurationSeconds = 0, PositionSeconds = 120 };
        Require(HeroResumeMatch.IsUnfinished(unknown));
    }),
    ("source aliases round-trip and old config stays readable", () =>
    {
        var options = new JsonSerializerOptions { PropertyNameCaseInsensitive = true };
        var old = JsonSerializer.Deserialize<SourceConfig>(
            """{"id":"s1","name":"旧源","kind":"emby","base":"http://10.0.0.2:8096","username":"","password":""}""",
            options)!;
        Require(old.LineNames is null);
        var named = old with
        {
            Lines = new List<string> { "https://media.example.com" },
            LineNames = new Dictionary<string, string>
            {
                ["http://10.0.0.2:8096"] = "家里",
                ["https://media.example.com"] = "公网",
            },
        };
        var restored = JsonSerializer.Deserialize<SourceConfig>(JsonSerializer.Serialize(named), options)!;
        Require(restored.LineNames!["http://10.0.0.2:8096"] == "家里");
        var switched = restored.WithActiveLine("https://media.example.com");
        Require(switched.Base == "https://media.example.com");
        Require(switched.LineNames!["https://media.example.com"] == "公网");
    }),
    ("source counts use plain integers without grouping", () =>
    {
        Require(new SourceCountsDto(5234, 859).DisplayText == "电影:5234  剧集:859");
        var big = new SourceCountsDto(1234567, null).DisplayText!;
        Require(big == "电影:1234567");
        Require(!big.Contains(','));
        Require(new SourceCountsDto(null, null).DisplayText is null);
    }),
    ("shown ids cover record, season and series parents", () =>
    {
        var episode = new PlayRecordDto(
            "ep-1", "第 1 集", "src-a", "某剧", "season-1", "series-1", 1, 1, null, null, 300, 2400, 100);
        var movie = new PlayRecordDto(
            "movie-1", "电影", "src-a", null, null, null, null, null, null, null, 0, 2400, 90);
        var shown = HeroResumeMatch.ShownIds(new[] { episode, movie });
        Require(shown.SetEquals(new[] { "ep-1", "season-1", "series-1", "movie-1" }));
    }),
    ("editing keeps the existing source kind", () =>
    {
        // 编辑已有源：界面选的类型不起作用，保存沿用原类型（含旧别名）。
        Require(SourceTypeLock.EffectiveKind("plex", "local") == "plex");
        Require(SourceTypeLock.EffectiveKind("cifs", "webdav") == "cifs");
        // 新增：没有原类型，用界面选的。
        Require(SourceTypeLock.EffectiveKind(null, "emby") == "emby");
        Require(SourceTypeLock.EffectiveKind("", "nfs") == "nfs");
    }),
};

foreach (var (name, run) in tests)
{
    run();
    Console.WriteLine("PASS " + name);
}
Console.WriteLine($"{tests.Length} passed");

static void Require(bool condition)
{
    if (!condition) throw new InvalidOperationException("Assertion failed");
}
