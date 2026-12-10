using System.Linq;
using System.Globalization;
using System.Text.Json;
using DvPlayer.Services;

var tests = new (string Name, Action Run)[]
{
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
