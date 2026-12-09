using System.Linq;
using System.Globalization;
using System.Text.Json;
using DvPlayer.Services;

var tests = new (string Name, Action Run)[]
{
    ("missing settings are disabled slice", () =>
    {
        var value = JsonSerializer.Deserialize<LibraryCollageOptions>("{}")!;
        Require(!value.Enabled && value.Style == "slice");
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
        Require(!restored["server-b"].Enabled && restored["server-b"].Style == "slice");
        Require(restored["server-a"].Style == "tilt");
    }),
    ("old kind filters do not enable a source", () =>
    {
        var value = JsonSerializer.Deserialize<LibraryCollageOptions>("{\"autoLibraryCollage\":true,\"libraryCollageKinds\":[\"plex\"]}")!;
        Require(!value.Enabled);
    }),
    ("artwork prefers movies but retains other unique posters", () =>
    {
        var paths = LibraryCollagePolicy.SelectArtwork(new (string?, string?, string?)[]
        {
            ("show", "show", null), ("movie", "movie", "backdrop"),
            ("movie", "movie", null), ("movie", " ", "fallback"), ("folder", null, null),
        });
        Require(paths.SequenceEqual(new[] { "movie", "fallback", "show" }));
    }),
    ("empty and single image are accepted", () =>
    {
        Require(LibraryCollagePolicy.SelectArtwork(Array.Empty<(string?, string?, string?)>()).Count == 0);
        Require(LibraryCollagePolicy.SelectArtwork(new[] { ((string?)"show", (string?)"one", (string?)null) }).Count == 1);
    }),
    ("artwork requests stay bounded", () =>
    {
        Require(LibraryCollagePolicy.SelectArtwork(Enumerable.Range(0, 10000)
            .Select(i => ((string?)"movie", (string?)i.ToString(), (string?)null))).Count == 8);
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
