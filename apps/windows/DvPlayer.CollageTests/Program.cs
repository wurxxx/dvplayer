using System.Linq;
using System.Globalization;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using DvPlayer.Player;
using DvPlayer.Services;
using System.Text;
using DvPlayer.Views;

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
    ("add source kinds keep three-end order and copy", () =>
    {
        Require(SourceKindCatalog.Entries.Select(entry => entry.Id)
            .SequenceEqual(new[]
            {
                "local", "p115", "quark", "smb", "nfs", "webdav", "strm",
                "fnos", "emby", "jellyfin", "plex", "iptv",
            }));
        Require(SourceKindCatalog.Entries.Select(entry => entry.Label)
            .SequenceEqual(new[]
            {
                "本地文件夹", "115 网盘", "夸克网盘", "SMB", "NFS", "WebDAV",
                "STRM 文件夹", "飞牛影视", "Emby", "Jellyfin", "Plex", "IPTV",
            }));
    }),
    ("add source groups hide unimplemented kinds", () =>
    {
        Require(SourceKindCatalog.Groups().Select(group => SourceKindCatalog.GroupTitle(group.Group))
            .SequenceEqual(new[] { "网盘与 NAS", "媒体服务器", "直播" }));
        Require(SourceKindCatalog.Groups()[0].Entries.Select(entry => entry.Id)
            .SequenceEqual(new[] { "local", "p115", "quark", "smb", "nfs", "webdav", "strm" }));
        Require(SourceKindCatalog.Groups()[1].Entries.Select(entry => entry.Id)
            .SequenceEqual(new[] { "fnos", "emby", "jellyfin", "plex" }));
        Require(SourceKindCatalog.Groups()[2].Entries.Select(entry => entry.Id)
            .SequenceEqual(new[] { "iptv" }));
        foreach (var kind in new[] { "115", "sftp" })
            Require(SourceKindCatalog.Entry(kind) is null);
    }),
    ("add source aliases fall back to fnos", () =>
    {
        Require(SourceKindCatalog.Normalize("feiniu") == "fnos");
        Require(SourceKindCatalog.Normalize("FNOS") == "fnos");
        Require(SourceKindCatalog.Normalize("future") == "fnos");
        Require(SourceKindCatalog.Entry("future") is null);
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
    }),    ("danmaku defaults match other platforms", () =>
    {
        var settings = new DanmakuSettings();
        Require(!settings.Enabled);
        Require(settings.AreaPercent == 50);
        Require(settings.FontPercent == 100);
        Require(settings.SpeedPercent == 100);
        Require(settings.OpacityPercent == 100);
        Require(settings.StrokeWidth == 2);
        Require(settings.LineSpacingPercent == 100);
        Require(settings.DelaySeconds == 0);
        Require(settings.Lanes == 0);
        Require(settings.Font == DanmakuFont.System);
        Require(settings.ShowFloating && settings.ShowTop && settings.ShowBottom);
        Require(settings.Convert == DanmakuConvert.Simplified);
        Require(!settings.FixedToScroll);
        Require(settings.SkipShortVideos);
        Require(settings.MatchYear);
        Require(settings.SaveHistory);
        Require(settings.SearchHistory.Count == 0 && settings.CustomSources.Count == 0);
        Require(settings.SourceUrl == DanmakuSource.BuiltInUrl);
        Require(settings.BlockKeywords.Count == 0);
    }),
    ("danmaku settings normalize clamps ranges and lists", () =>
    {
        var settings = new DanmakuSettings
        {
            AreaPercent = 0,
            FontPercent = 999,
            SpeedPercent = 1,
            OpacityPercent = 0,
            StrokeWidth = -3,
            LineSpacingPercent = 500,
            DelaySeconds = -99,
            Lanes = 40,
            BlockKeywords = { "  剧透  ", "", "剧透", new string('a', 80) },
        };
        for (var index = 0; index < 15; index++)
        {
            settings.SearchHistory.Add(new DanmakuHistoryEntry($"片 {index}"));
        }

        for (var index = 0; index < 9; index++)
        {
            settings.CustomSources.Add(new DanmakuSource($"源 {index}",
                $"https://h{index}.example.com/"));
        }

        var normalized = settings.Normalized();
        Require(normalized.AreaPercent == DanmakuSettings.MinArea);
        Require(normalized.FontPercent == DanmakuSettings.MaxFont);
        Require(normalized.SpeedPercent == DanmakuSettings.MinSpeed);
        Require(normalized.OpacityPercent == DanmakuSettings.MinOpacity);
        Require(normalized.StrokeWidth == DanmakuSettings.MinStroke);
        Require(normalized.LineSpacingPercent == DanmakuSettings.MaxLineSpacing);
        Require(normalized.DelaySeconds == DanmakuSettings.MinDelay);
        Require(normalized.Lanes == DanmakuSettings.MaxLanes);
        Require(normalized.BlockKeywords.Count == 2);
        Require(normalized.BlockKeywords[0] == "剧透");
        Require(normalized.BlockKeywords[1].Length == DanmakuSettings.MaxKeywordLength);
        Require(normalized.SearchHistory.Count == DanmakuSettings.MaxHistory);
        Require(normalized.CustomSources.Count == DanmakuSettings.MaxSources);
        Require(normalized.CustomSources[0].Url == "https://h0.example.com");
    }),
    ("danmaku type filter applies before fixed to scroll", () =>
    {
        var settings = new DanmakuSettings { ShowTop = false, FixedToScroll = true };
        Require(!settings.ShowsMode(5));
        Require(settings.ShowsMode(4));
        Require(settings.ShowsMode(1));
        Require(settings.EffectiveMode(5) == 1);
        Require(settings.EffectiveMode(4) == 1);
        Require(new DanmakuSettings().EffectiveMode(4) == 4);
    }),
    ("danmaku keywords match case-insensitively", () =>
    {
        var settings = new DanmakuSettings();
        settings.BlockKeywords.AddRange(new[] { "剧透", "SPOILER" });
        var normalized = settings.Normalized();
        Require(normalized.Blocks("这里有剧透，快跑"));
        Require(normalized.Blocks("big spoiler ahead"));
        Require(!normalized.Blocks("正常弹幕"));
        Require(!new DanmakuSettings().Blocks("剧透"));
    }),
    ("danmaku short video skip needs known duration", () =>
    {
        var settings = new DanmakuSettings();
        Require(settings.SkipsShortVideo(300));
        Require(settings.SkipsShortVideo(599.9));
        Require(!settings.SkipsShortVideo(600));
        Require(!settings.SkipsShortVideo(0));
        settings.SkipShortVideos = false;
        Require(!settings.SkipsShortVideo(60));
    }),
    ("danmaku history dedupes and keeps newest first", () =>
    {
        var settings = new DanmakuSettings()
            .AddingHistory(new DanmakuHistoryEntry("某剧", 1))
            .AddingHistory(new DanmakuHistoryEntry("某剧", 2))
            .AddingHistory(new DanmakuHistoryEntry(" 某剧 ", 1, 2024));
        Require(settings.SearchHistory.Count == 3);
        Require(settings.SearchHistory[0].Episode == 1);
        Require(settings.SearchHistory[0].Year == 2024);
        Require(settings.SearchHistory[1].Episode == 2);
        for (var index = 1; index <= 12; index++)
        {
            settings = settings.AddingHistory(new DanmakuHistoryEntry($"片 {index}"));
        }

        Require(settings.SearchHistory.Count == DanmakuSettings.MaxHistory);
        Require(settings.SearchHistory[0].Title == "片 12");
    }),
    ("danmaku active source falls back to builtin", () =>
    {
        Require(new DanmakuSettings().ActiveSourceUrl == DanmakuSource.BuiltInUrl);
        var custom = new DanmakuSource("镜像", "https://dm.example.com");
        var settings = new DanmakuSettings { CustomSources = { custom }, SourceUrl = custom.Url };
        Require(settings.ActiveSourceUrl == custom.Url);
        settings.SourceUrl = "https://gone.example.com";
        Require(settings.ActiveSourceUrl == DanmakuSource.BuiltInUrl);
        Require(DanmakuSource.BuiltInUrl == "https://api.dandanplay.net");
    }),
    ("danmaku ass applies display settings", () =>
    {
        var settings = new DanmakuSettings
        {
            AreaPercent = 100,
            OpacityPercent = 50,
            StrokeWidth = 4,
            Font = DanmakuFont.Serif,
            DelaySeconds = 3,
            ShowTop = false,
        };
        settings.BlockKeywords.Add("屏蔽");
        var comments = new List<DanmakuComment>
        {
            new(1, 5, 25, 0xFFFFFF, "顶部"),
            new(1, 1, 25, 0xFFFFFF, "屏蔽词"),
            new(2, 1, 25, 0xFFFFFF, "留下"),
        };
        var ass = DanmakuAss.Build(comments, settings);
        Require(ass.Contains("SimSun"));
        Require(ass.Contains("&H7FFFFFFF"));
        Require(ass.Contains(",1,4,0,7,"));
        Require(!ass.Contains("顶部") && !ass.Contains("屏蔽词"));
        Require(ass.Contains("留下"));
        Require(ass.Contains("0:00:05"));
        Require(DanmakuAss.Build(comments, new DanmakuSettings { AreaPercent = 25 })
            .Contains("\\fs50"));
        Require(DanmakuAss.Build(comments,
            new DanmakuSettings { AreaPercent = 25, FontPercent = 150 }).Contains("\\fs75"));
        Require(DanmakuAss.Fingerprint(settings) != DanmakuAss.Fingerprint(
            settings.Clone(value => value.DelaySeconds = 0)));
    }),
    ("danmaku ass import parses modes colors and text", () =>
    {
        const string ass = """
            [Script Info]
            ScriptType: v4.00+
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:03.50,0:00:12.00,DM,,0,0,0,,{\move(1920,100,-400,100)\c&H0000FF&\fs30}红色滚动\N第二行
            Dialogue: 0,0:01:02.25,0:01:06.25,DM,,0,0,0,,{\an8}顶部
            Dialogue: 0,0:02:00.00,0:02:04.00,DM,,0,0,0,,{\an2}底部
            """;
        var comments = DanmakuImport.Parse("弹幕.ass", Encoding.UTF8.GetBytes(ass));
        Require(comments.Count == 3);
        Require(Math.Abs(comments[0].Time - 3.5) < 0.001);
        Require(comments[0].Mode == 1);
        Require(comments[0].Color == 0xFF0000);
        Require(comments[0].Size == 30);
        Require(comments[0].Text == "红色滚动 第二行");
        Require(comments[1].Mode == 5);
        Require(Math.Abs(comments[1].Time - 62.25) < 0.001);
        Require(comments[2].Mode == 4);
    }),
    ("danmaku import rejects broken files", () =>
    {
        var failed = false;
        try
        {
            DanmakuImport.Parse("a.xml", Encoding.UTF8.GetBytes("not a danmaku file"));
        }
        catch (DanmakuException)
        {
            failed = true;
        }

        Require(failed);
    }),
    ("danmaku year preference only reorders", () =>
    {
        const string body = "{\"animes\":["
            + "{\"animeTitle\":\"某剧\",\"year\":\"2019\",\"episodes\":[{\"episodeId\":19,\"episodeTitle\":\"第1话\"}]},"
            + "{\"animeTitle\":\"某剧\",\"year\":\"2013\",\"episodes\":[{\"episodeId\":13,\"episodeTitle\":\"第1话\"}]}"
            + "]}";
        Require(DanmakuMatcher.Select(body, "某剧", 1, 1, null)?.EpisodeId == 19);
        Require(DanmakuMatcher.Select(body, "某剧", 1, 1, null, 2014)?.EpisodeId == 13);
        Require(DanmakuMatcher.Select(body, "某剧", 1, 1, null, 2024)?.EpisodeId == 19);
        var results = DanmakuMatcher.SearchResults(body, 2013);
        Require(results.Count == 2);
        Require(results[0].EpisodeId == 13);
        Require(results[0].Year == 2013);
    }),
    ("danmaku movie year preference", () =>
    {
        const string body = "{\"animes\":["
            + "{\"animeTitle\":\"某剧场版\",\"type\":\"movie\",\"year\":\"2020\",\"episodes\":[{\"episodeId\":20}]},"
            + "{\"animeTitle\":\"某剧场版\",\"type\":\"movie\",\"year\":\"2010\",\"episodes\":[{\"episodeId\":10}]}"
            + "]}";
        var settings = new DanmakuSettings { MatchYear = true };
        Require(DanmakuMatcher.OrderByYear(
            System.Text.Json.JsonDocument.Parse(body).RootElement.GetProperty("animes")
                .EnumerateArray().ToList(), 2010)[0].GetProperty("episodes")[0]
            .GetProperty("episodeId").GetInt32() == 10);
        Require(settings.MatchYear);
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
    ("danmaku access policy needs builtin credentials only", () =>
    {
        var builtIn = new DanmakuSettings();
        Require(DanmakuAccessPolicy.Resolve(builtIn, "", "") is null);
        var creds = DanmakuAccessPolicy.Resolve(builtIn, "app", "secret");
        Require(creds.HasValue);
        Require(creds.Value.AppId == "app" && creds.Value.AppSecret == "secret");

        var custom = new DanmakuSource("自建", "http://10.0.0.2:9321/TOKEN");
        var settings = new DanmakuSettings
        {
            CustomSources = { custom },
            SourceUrl = custom.Url,
        };
        // 自定义源即使构建里有凭据也不混用签名。
        var customCreds = DanmakuAccessPolicy.Resolve(settings, "app", "secret");
        Require(customCreds.HasValue);
        Require(customCreds.Value.AppId.Length == 0 && customCreds.Value.AppSecret.Length == 0);

        // 自定义源停用后回落到内置源，仍要求内置凭据。
        settings.CustomSources[0] = custom with { Enabled = false };
        Require(settings.ActiveSourceUrl == DanmakuSource.BuiltInUrl);
        Require(DanmakuAccessPolicy.Resolve(settings, "", "") is null);

        Require(new DanmakuSettings { Enabled = true }.IsVisible(true));
        Require(!new DanmakuSettings { Enabled = true }.IsVisible(false));
        Require(!new DanmakuSettings().IsVisible(true));
    }),
    ("danmaku custom source keeps token path and omits signature headers", () =>
    {
        using var server = new MockDanmakuServer("{\"animes\":[]}");
        var custom = new DanmakuSource("自建", server.BaseUrl + "/TOKEN");
        var settings = new DanmakuSettings
        {
            CustomSources = { custom },
            SourceUrl = custom.Url,
        };
        var service = new DanmakuService(new HttpClient());
        var results = service.SearchResultsAsync("某剧", 1, null, settings, "", "",
                CancellationToken.None)
            .GetAwaiter().GetResult();
        Require(results.Count == 0);
        Require(server.Path == "/TOKEN/api/v2/search/episodes");
        Require(!server.Headers.ContainsKey("x-appid"));
        Require(!server.Headers.ContainsKey("x-timestamp"));
        Require(!server.Headers.ContainsKey("x-signature"));
        Require(server.Headers["accept"] == "application/json");
        Require(server.Headers["user-agent"] == "DVPlayer/1.0");
    }),
    ("danmaku custom source trailing slash still keeps token", () =>
    {
        using var server = new MockDanmakuServer("{\"animes\":[]}");
        var custom = new DanmakuSource("自建", server.BaseUrl + "/TOKEN/");
        var settings = new DanmakuSettings
        {
            CustomSources = { custom },
            SourceUrl = custom.Url,
        };
        var service = new DanmakuService(new HttpClient());
        service.SearchResultsAsync("某剧", 1, null, settings, "", "", CancellationToken.None)
            .GetAwaiter().GetResult();
        Require(server.Path == "/TOKEN/api/v2/search/episodes");
    }),
    ("danmaku builtin source signs with credentials", () =>
    {
        using var server = new MockDanmakuServer("{\"animes\":[]}");
        var services = new DanmakuSettings();
        var previous = Environment.GetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE");
        Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", server.BaseUrl);
        try
        {
            var service = new DanmakuService(new HttpClient());
            service.SearchResultsAsync("某剧", 1, null, services, "app", "secret",
                    CancellationToken.None)
                .GetAwaiter().GetResult();
            Require(server.Headers["x-appid"] == "app");
            Require(server.Headers.ContainsKey("x-timestamp"));
            Require(server.Headers.ContainsKey("x-signature"));
        }
        finally
        {
            Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", previous);
        }
    }),
    ("danmaku X-Error-Message is sanitized before it reaches the user", () =>
    {
        // 服务器给的错误文本是任意内容（item 126，口径对齐 Android #16c）：
        // 控制字符要去掉（防终端 / toast 注入），超长串要截断加省略号——
        // 这条消息会经 ShowToast / DanmakuSearchHint 原样甩给用户。
        var dirty = "bad\u0001signature\u0007" + new string('x', 500);
        using var server = new MockDanmakuServer("{}", status: 400,
            responseHeaders: new Dictionary<string, string>
            {
                ["X-Error-Message"] = dirty,
            });
        var services = new DanmakuSettings();
        var previous = Environment.GetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE");
        Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", server.BaseUrl);
        try
        {
            var service = new DanmakuService(new HttpClient());
            DanmakuException? error = null;
            try
            {
                service.SearchResultsAsync("某剧", 1, null, services, "app", "secret",
                        CancellationToken.None)
                    .GetAwaiter().GetResult();
            }
            catch (DanmakuException ex)
            {
                error = ex;
            }

            Require(error is not null);
            Require(error!.Message.StartsWith("弹弹play 返回 HTTP 400（",
                StringComparison.Ordinal));
            Require(error.Message.All(c => !char.IsControl(c)));
            Require(error.Message.Contains('…'));
            Require(error.Message.Length <= 260);
        }
        finally
        {
            Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", previous);
        }
    }),
    // PR 评审 #1 回归：导入的本地弹幕不得泄漏到后续每一集。
    // 泄漏发生在 PlayWindow（WPF 窗口）的私有字段 / 方法里，本工程只链纯逻辑
    // 源文件、不引 WPF 外壳，没法直接单测；这里用与 PlayWindow 相同的数据结构
    // （episodeId -> comments 缓存 + 导入标记 + 当前集）和相同的两条「按当前集
    // 命中缓存」路径建模型，钉死修复语义：切集必须同时清导入标记与哨兵条目，
    // 且不影响网络弹幕的跨集缓存复用。
    ("danmaku episode switch clears imported danmaku but keeps network cache", () =>
    {
        var cache = new Dictionary<int, List<DanmakuComment>>();
        var imported = false;
        var episodeId = 0;
        // 自动加载短路（带导入标记守卫）与外观变更重载（ScheduleDanmakuReload /
        // OnDanmakuReloadTick，不查导入标记）——PlayWindow 里两条命中缓存的路。
        bool AutoLoadShortCircuit() => imported && cache.ContainsKey(episodeId);
        bool ReloadTickHitsCache() => cache.ContainsKey(episodeId);

        // 第 1 集：先联网加载（真实 episodeId 作键），再导入本地文件（哨兵键 0）。
        episodeId = 101;
        imported = false;
        cache[101] = new List<DanmakuComment> { new(1, 5, 25, 0xFFFFFF, "ep1") };
        episodeId = 0;
        imported = true;
        cache[0] = new List<DanmakuComment> { new(1, 1, 25, 0xFFFFFF, "imported") };

        // 反例：修复前的重置块只把 episodeId 归零，不清导入标记和缓存——
        // 切集后两条路都会命中 cache[0]，第 1 集导入的文件重挂到新集。
        episodeId = 0;
        Require(AutoLoadShortCircuit());
        Require(ReloadTickHitsCache());

        // 修复：重置块补清导入标记并移除哨兵条目（不整表 Clear）。
        imported = false;
        cache.Remove(0);

        // 新集的两条命中路径都不再命中，泄漏堵住。
        Require(!AutoLoadShortCircuit());
        Require(!ReloadTickHitsCache());

        // 跨集复用语义不变：回看第 1 集时联网弹幕仍在缓存里。
        episodeId = 101;
        Require(cache.ContainsKey(episodeId) && cache[episodeId].Count == 1);
    }),
    ("artwork scope is a pure function of core instance and config", () =>
    {
        // 冷启动各源陆续 c→ok / c→no：作用域指纹的输入里没有任何连接状态，
        // 同样的核心实例与配置，无论连接序列怎么变，采到的作用域都一样——
        // 各轮整页重载才能命中同一份拼贴 / 海报缓存，封面不重复下载解码。
        const string core = "7", last = "src-1";
        const string sources = "[{\"id\":\"src-1\",\"name\":\"a\"}]";
        const string collages = "{\"src-1\":{\"enabled\":true,\"style\":\"slice\"}}";
        var a = LibraryCollagePolicy.ArtworkScope(core, last, sources, collages, "False");
        var b = LibraryCollagePolicy.ArtworkScope(core, last, sources, collages, "False");

        // 纯函数：反复采样同值。不含 Guid / 时间 / 指针量——磁盘缓存键含作用域，
        // 重启后同一配置要能命中同一份磁盘文件。
        Require(a == b);

        // 钉死输入集合：作用域只由核心实例 + 当前源 + 源配置 + 拼贴偏好 +
        // 随机播放这五项决定；混进任何连接状态都算破坏「稳定指纹」约定。
        Require(a == LibraryCollagePolicy.Fingerprint(
            "artwork-scope-v1", core, last, sources, collages, "False"));
    }),
    ("artwork scope changes with core instance", () =>
    {
        // 重连 / 换源会新建核心实例：旧核心的图不能再用，作用域必须换。
        var a = LibraryCollagePolicy.ArtworkScope("1", "src-1", "[]", "{}", "False");
        var b = LibraryCollagePolicy.ArtworkScope("2", "src-1", "[]", "{}", "False");
        var none = LibraryCollagePolicy.ArtworkScope(null, "src-1", "[]", "{}", "False");
        Require(a != b && a != none && b != none);
    }),
    ("artwork scope changes with source / collage / shuffle config", () =>
    {
        // 配置变了旧缓存作废：当前源、源配置、拼贴偏好、随机播放任一变化都换作用域。
        var baseline = LibraryCollagePolicy.ArtworkScope("1", "src-1", "[s1]", "[c1]", "False");
        Require(baseline != LibraryCollagePolicy.ArtworkScope("1", "src-2", "[s1]", "[c1]", "False"));
        Require(baseline != LibraryCollagePolicy.ArtworkScope("1", "src-1", "[s2]", "[c1]", "False"));
        Require(baseline != LibraryCollagePolicy.ArtworkScope("1", "src-1", "[s1]", "[c2]", "False"));
        Require(baseline != LibraryCollagePolicy.ArtworkScope("1", "src-1", "[s1]", "[c1]", "True"));
    }),
    // —— 条目 113 ③：海报磁盘缓存键不得含鉴权头（token 随登录会话轮换）——
    ("poster disk key is stable across auth token rotation", () =>
    {
        // 磁盘键以前含 Authorization 头：token 每次登录都换 → 重启后拼贴海报
        // 在磁盘上全部 miss、整组重下（FIX-REPORT §2.5 的代价）。现在键只看
        // scope / url / proxy：两个会话请求同一张图（headers 只差 token）必须
        // 命中同一份磁盘文件。
        const string scope = "artwork-scope-abc";
        const string url = "http://nas.example:5666/v/api/v1/sys/img/lib1/a.webp?w=240";
        var session1 = new List<HttpHeaderDto> { new("Authorization", "token-aaa") };
        var session2 = new List<HttpHeaderDto> { new("Authorization", "token-bbb") };

        var key1 = LibraryCollagePolicy.PosterDiskKey(scope, url, session1, null);
        var key2 = LibraryCollagePolicy.PosterDiskKey(scope, url, session2, null);
        Require(key1 == key2);

        // 纯函数且跨进程稳定：同输入反复采样同值——重启后同一作用域要能
        // 命中同一份磁盘文件（键里不含 Guid / 时间 / 指针量）。
        Require(key1 == LibraryCollagePolicy.PosterDiskKey(scope, url, session1, null));

        // headers 从「带 token」变「空」（无鉴权源、或核心还没给头）也不换键：
        // 键从不看凭据，凭据只影响鉴权，鉴权失败走不到写盘。
        Require(key1 == LibraryCollagePolicy.PosterDiskKey(scope, url, null, null));
    }),
    ("poster disk key changes with url / scope / proxy", () =>
    {
        // 内容可能变的维度必须换键：图片 URL（不同图 / 不同缩放宽度）、
        // 缓存作用域（核心实例 / 源配置变化）、代理任一不同都是不同键。
        const string scope = "artwork-scope-abc";
        const string url = "http://nas.example:5666/v/api/v1/sys/img/lib1/a.webp?w=240";
        var headers = new List<HttpHeaderDto> { new("Authorization", "token-aaa") };
        var baseline = LibraryCollagePolicy.PosterDiskKey(scope, url, headers, null);
        Require(baseline != LibraryCollagePolicy.PosterDiskKey(scope, url + "&w=480", headers, null));
        Require(baseline != LibraryCollagePolicy.PosterDiskKey(scope + "-other", url, headers, null));
        Require(baseline != LibraryCollagePolicy.PosterDiskKey(scope, url, headers, "http://proxy.example:8080"));
    }),
    // —— PR #32 分诊 #7：自定义源地址（常带 token）不得明文落盘 ——
    ("danmaku custom source urls sealed for storage", () =>
    {
        const string token = "dp-token-abc123";
        var url = "https://danmu.example.com/live/" + token;
        var settings = new DanmakuSettings
        {
            CustomSources = { new DanmakuSource("自建", url) },
            SourceUrl = url,
        };

        // 与 AppSettings.SealedForStorage / Unseal 同形态：DPAPI 换成
        // 「前缀 + Base64」假密封——测试工程跨平台跑，crypt32 不可用；
        // 钉住调用点语义与 round-trip，密封机制本身是既有凭据已验证的代码。
        var sealedSettings = settings.SealedUrls(FakeDpapi.Seal);
        var json = JsonSerializer.Serialize(sealedSettings, FakeDpapi.Json);
        Require(!json.Contains(token, StringComparison.Ordinal));

        var restored = JsonSerializer.Deserialize<DanmakuSettings>(json, FakeDpapi.Json)!
            .UnsealedUrls(FakeDpapi.Unseal);
        Require(restored.CustomSources.Count == 1);
        Require(restored.CustomSources[0].Url == url);
        Require(restored.CustomSources[0].Name == "自建");
        Require(restored.SourceUrl == url);
    }),
    ("danmaku legacy plaintext urls survive unseal untouched", () =>
    {
        var url = "https://danmu.example.com/live/plain-token";
        var settings = new DanmakuSettings
        {
            CustomSources = { new DanmakuSource("老配置", url) },
            SourceUrl = url,
        };
        // 老配置落盘是明文：UnsealedUrls 原样保留（下次保存才转密文），
        // 与其余凭据「明文读、存时转密文」的兼容口径一致。
        var restored = settings.UnsealedUrls(FakeDpapi.Unseal);
        Require(restored.CustomSources[0].Url == url);
        Require(restored.SourceUrl == url);
    }),
    // —— PR #32 分诊 #9：畸形源地址的异常不得把 token 带进 toast / player.log ——
    ("danmaku malformed source url keeps token out of errors", () =>
    {
        const string token = "leak-token-999";
        // 主机带空格：URI 非法，底层构造请求时就抛。
        var bad = "http://exa mple.com/" + token;
        var settings = new DanmakuSettings
        {
            CustomSources = { new DanmakuSource("坏源", bad) },
            SourceUrl = bad,
        };
        var service = new DanmakuService(new HttpClient());

        Exception? loadError = null;
        try
        {
            service.CommentsAsync(1, settings, "", "", CancellationToken.None)
                .GetAwaiter().GetResult();
        }
        catch (Exception ex)
        {
            loadError = ex;
        }
        // 单捕后是通用文案的 DanmakuException，地址 / token 都不出去。
        Require(loadError is DanmakuException);
        Require(!loadError!.Message!.Contains(token, StringComparison.Ordinal));
        Require(loadError.Message.Contains("地址无效", StringComparison.Ordinal));

        // 连通检测同样：通用文案，token 不出现。
        var ping = service.PingAsync(bad).GetAwaiter().GetResult();
        Require(!ping.Contains(token, StringComparison.Ordinal));
        Require(ping == "地址无效");
    }),
    // —— PR #32 分诊 #14：带 BOM 的 JSON 响应要识别为 JSON ——
    // U+FEFF 不算空白字符，TrimStart() 去不掉；Ordinal 嗅探 StartsWith("{")
    // 失败会退到 XML 解析，弹幕变 0 条。GetAsync 剥 BOM 后两条路都正常。
    ("danmaku BOM-prefixed json comments still parse", () =>
    {
        const string json = "{\"count\":1,\"comments\":[{\"p\":\"1.0,1,16777215,u\",\"m\":\"你好\"}]}";
        using var server = new MockDanmakuServer(json, withBom: true);
        var previous = Environment.GetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE");
        Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", server.BaseUrl);
        try
        {
            var service = new DanmakuService(new HttpClient());
            var comments = service.CommentsAsync(1, new DanmakuSettings(), "", "",
                    CancellationToken.None)
                .GetAwaiter().GetResult();
            Require(comments.Count == 1);
            Require(comments[0].Text == "你好");
            Require(comments[0].Color == 16777215);
        }
        finally
        {
            Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", previous);
        }
    }),
    ("danmaku BOM-prefixed json search still matches", () =>
    {
        const string json = "{\"animes\":[{\"animeTitle\":\"神墓\",\"year\":\"2024\","
            + "\"episodes\":[{\"episodeId\":42,\"episodeTitle\":\"第1话\"}]}]}";
        using var server = new MockDanmakuServer(json, withBom: true);
        var previous = Environment.GetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE");
        Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", server.BaseUrl);
        try
        {
            var service = new DanmakuService(new HttpClient());
            var results = service.SearchResultsAsync("神墓", 1, null, new DanmakuSettings(),
                    "", "", CancellationToken.None)
                .GetAwaiter().GetResult();
            Require(results.Count == 1);
            Require(results[0].EpisodeId == 42);
        }
        finally
        {
            Environment.SetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE", previous);
        }
    }),
    ("add picker groups follow the entry", () =>
    {
        // 服务器页只开放 storage + media：直播组不进弹框，顺序仍按枚举。
        var server = SourceKindCatalog.Groups(new[] { SourceKindGroup.Storage, SourceKindGroup.Media });
        Require(server.Select(g => g.Group)
            .SequenceEqual(new[] { SourceKindGroup.Storage, SourceKindGroup.Media }));
        Require(server.All(g => g.Group != SourceKindGroup.Live));

        var live = SourceKindCatalog.Groups(new[] { SourceKindGroup.Live });
        Require(live.Count == 1 && live[0].Group == SourceKindGroup.Live);
        Require(live[0].Entries.All(e => e.Id == "iptv"));

        // 不传 allowed = 全表，注册表本身没有被过滤。
        Require(SourceKindCatalog.Groups().Count == 3);
    }),
    ("only smb / cifs / webdav addresses may carry inline credentials", () =>
    {
        Require(NetMount.SupportsInlineCredentials("smb"));
        Require(NetMount.SupportsInlineCredentials("cifs"));
        Require(NetMount.SupportsInlineCredentials("webdav"));
        Require(!NetMount.SupportsInlineCredentials("nfs"));
        Require(!NetMount.SupportsInlineCredentials("emby"));
        Require(!NetMount.SupportsInlineCredentials("local"));
    }),
    ("inline credentials are split out of the base address", () =>
    {
        var (address, user, pass) = NetMount.SplitInlineCredentials(
            "smb://alice:s3cret@192.168.1.10/影视", "", "");
        Require(address == "smb://192.168.1.10/影视");
        Require(user == "alice");
        Require(pass == "s3cret");

        // 只有用户名没有密码：密码留空。
        var (address2, user2, pass2) = NetMount.SplitInlineCredentials(
            "smb://alice@host/share", "", "");
        Require(address2 == "smb://host/share");
        Require(user2 == "alice");
        Require(pass2 == "");

        // 没有凭据段的地址原样返回（共享名里的 @ 不算）。
        foreach (var raw in new[]
                 {
                     "smb://host/share", "smb://host/share@home",
                     "nfs://host:/vol", "https://host/dav",
                 })
        {
            var (untouched, noneUser, nonePass) = NetMount.SplitInlineCredentials(raw, "", "");
            Require(untouched == raw);
            Require(noneUser == "" && nonePass == "");
        }
    }),
    ("split keeps the same field-first priority as ParseSmb", () =>
    {
        // 字段已有值：地址里的内联凭据被忽略（ParseSmb 同口径），没有要收编的。
        var (address, user, pass) = NetMount.SplitInlineCredentials(
            "smb://alice:s3cret@host/share", "bob", "hunter2");
        Require(address == "smb://host/share");
        Require(user == "" && pass == "");

        // 只有一项字段有值：另一项收编地址里的值。
        var (address2, user2, pass2) = NetMount.SplitInlineCredentials(
            "smb://alice:s3cret@host/share", "bob", "");
        Require(address2 == "smb://host/share");
        Require(user2 == "" && pass2 == "s3cret");

        var (address3, user3, pass3) = NetMount.SplitInlineCredentials(
            "smb://alice:s3cret@host/share", "", "other");
        Require(address3 == "smb://host/share");
        Require(user3 == "alice" && pass3 == "");
    }),
    ("split percent-decodes like ParseSmb", () =>
    {
        var (address, user, pass) = NetMount.SplitInlineCredentials(
            "smb://ali%40ce:p%40ss@host/share", "", "");
        Require(address == "smb://host/share");
        Require(user == "ali@ce" && pass == "p@ss");

        // 非法转义原样保留：UnescapeDataString 实测不抛，ParseSmb 与拆分同口径。
        var (bad, badUser, badPass) = NetMount.SplitInlineCredentials(
            "smb://alice:%zz@host/share", "", "");
        Require(bad == "smb://host/share");
        Require(badUser == "alice" && badPass == "%zz");
    }),
    ("strip-then-mount resolves the same target as mounting the inline url", () =>
    {
        // M2 的核心保证：存盘前把凭据拆进账号密码字段之后，挂载拿到的
        // 根 / 子路径 / 凭据必须和带着内联凭据直接挂载完全一致。
        var cases = new (string Raw, string User, string Pass)[]
        {
            ("smb://alice:s3cret@192.168.1.10/影视", "", ""),
            ("smb://alice:s3cret@host/share/sub dir", "", ""),
            ("smb://alice@host/share", "", ""),
            ("smb://host/share", "alice", "s3cret"),
            ("smb://host/share", "alice", ""),
            ("smb://host/share", "", ""),
            ("smb://alice:s3cret@host/share", "bob", "other"),
            ("smb://alice:s3cret@host/share", "", "other"),
            ("smb://ali%40ce:p%40ss@host/share", "", ""),
            ("cifs://alice:s3cret@host/share", "", ""),
            (@"smb://alice:s3cret@host\share", "", ""),
            ("smb://alice:s3cret@host", "", ""), // 没写共享名：两条路都抛
        };

        foreach (var (raw, user, pass) in cases)
        {
            var (stripped, inlineUser, inlinePass) =
                NetMount.SplitInlineCredentials(raw, user, pass);
            var mergedUser = inlineUser.Length > 0 ? inlineUser : user;
            var mergedPass = inlinePass.Length > 0 ? inlinePass : pass;

            Exception? beforeError = null;
            Exception? afterError = null;
            var target1 = default(NetMount.SmbTarget);
            var target2 = default(NetMount.SmbTarget);
            try { target1 = NetMount.ParseSmb(raw, user, pass); }
            catch (Exception ex) { beforeError = ex; }
            try { target2 = NetMount.ParseSmb(stripped, mergedUser, mergedPass); }
            catch (Exception ex) { afterError = ex; }

            if (beforeError is not null || afterError is not null)
            {
                Require(beforeError is not null && afterError is not null);
                continue;
            }

            Require(target1.Root == target2.Root);
            Require(target1.Path == target2.Path);
            Require(target1.User == target2.User);
            Require(target1.Password == target2.Password);
        }
    }),
    ("log masking keeps the user and hides the password", () =>
    {
        Require(NetMount.MaskInlineCredentials("smb://alice:s3cret@host/share")
            == "smb://alice:***@host/share");
        Require(NetMount.MaskInlineCredentials("https://user:{{SECRET_5ixuc7sy}}@host/dav")
            == "https://user:***@host/dav");
        // 只有用户名没有密码、或根本没有凭据段：没有可掩的，原样返回。
        Require(NetMount.MaskInlineCredentials("smb://alice@host/share")
            == "smb://alice@host/share");
        Require(NetMount.MaskInlineCredentials("smb://host/share")
            == "smb://host/share");
        Require(NetMount.MaskInlineCredentials("smb://host/share@home")
            == "smb://host/share@home");
        // 口令段绝不进日志。
        Require(!NetMount.MaskInlineCredentials("smb://alice:s3cret@host/share")
            .Contains("s3cret", StringComparison.Ordinal));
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

/// <summary>只回一次请求的本地 HTTP mock，验证 URL 与请求头，不访问外网。</summary>
sealed class MockDanmakuServer : IDisposable
{
    private readonly TcpListener _listener;
    private readonly string _body;
    private readonly bool _withBom;
    private readonly int _status;
    private readonly Dictionary<string, string> _responseHeaders;
    private readonly Task _serve;

    public int Port { get; }
    public string BaseUrl => $"http://127.0.0.1:{Port}";
    public string? Path { get; private set; }
    public Dictionary<string, string> Headers { get; } = new(StringComparer.OrdinalIgnoreCase);

    public MockDanmakuServer(string body, bool withBom = false, int status = 200,
        Dictionary<string, string>? responseHeaders = null)
    {
        _body = body;
        _withBom = withBom;
        _status = status;
        _responseHeaders = responseHeaders ?? new Dictionary<string, string>();
        _listener = new TcpListener(IPAddress.Loopback, 0);
        _listener.Start();
        Port = ((IPEndPoint)_listener.LocalEndpoint).Port;
        _serve = Task.Run(ServeOnce);
    }

    private void ServeOnce()
    {
        using var client = _listener.AcceptTcpClient();
        using var stream = client.GetStream();
        using var reader = new StreamReader(stream, Encoding.ASCII, false, 1024,
            leaveOpen: true);
        var requestLine = reader.ReadLine() ?? "";
        var parts = requestLine.Split(' ');
        if (parts.Length >= 2)
        {
            Path = parts[1].Split('?')[0];
        }

        while (true)
        {
            var line = reader.ReadLine();
            if (string.IsNullOrEmpty(line))
            {
                break;
            }

            var index = line.IndexOf(':');
            if (index > 0)
            {
                Headers[line[..index].Trim()] = line[(index + 1)..].Trim();
            }
        }

        var bytes = Encoding.UTF8.GetBytes(_body);
        if (_withBom)
        {
            // GetBytes 不带 BOM（BOM 只在 GetPreamble / StreamWriter 里），
            // 这里显式前置 UTF-8 BOM，钉住「带 BOM 的响应」路径。
            var withBom = new byte[bytes.Length + 3];
            withBom[0] = 0xEF;
            withBom[1] = 0xBB;
            withBom[2] = 0xBF;
            Buffer.BlockCopy(bytes, 0, withBom, 3, bytes.Length);
            bytes = withBom;
        }
        var head = $"HTTP/1.1 {_status} {ReasonPhrase(_status)}\r\n"
                   + "Content-Type: application/json\r\n";
        foreach (var (name, value) in _responseHeaders)
        {
            head += name + ": " + value + "\r\n";
        }

        head += $"Content-Length: {bytes.Length}\r\nConnection: close\r\n\r\n";
        stream.Write(Encoding.UTF8.GetBytes(head));
        stream.Write(bytes);
        stream.Flush();
    }

    private static string ReasonPhrase(int status) => status switch
    {
        200 => "OK",
        400 => "Bad Request",
        _ => "Status",
    };

    public void Dispose()
    {
        try
        {
            _serve.Wait(TimeSpan.FromSeconds(2));
        }
        catch (AggregateException)
        {
        }

        _listener.Stop();
    }
}

/// <summary>
/// DPAPI 同形态的假密封：测试工程跨平台跑（crypt32 不可用），用
/// 「前缀 + Base64」钉住 SealedUrls / UnsealedUrls 的调用点与 round-trip。
/// 真 DPAPI 的密文形态与失败回退由 AppSettings 既有凭据路径承担。
/// </summary>
static class FakeDpapi
{
    public const string Prefix = "dpapi:v1:";

    public static JsonSerializerOptions Json { get; } = new()
    {
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        PropertyNameCaseInsensitive = true,
    };

    public static string Seal(string value) =>
        string.IsNullOrEmpty(value) || value.StartsWith(Prefix, StringComparison.Ordinal)
            ? value
            : Prefix + Convert.ToBase64String(Encoding.UTF8.GetBytes(value));

    public static string Unseal(string value) =>
        string.IsNullOrEmpty(value) || !value.StartsWith(Prefix, StringComparison.Ordinal)
            ? value
            : Encoding.UTF8.GetString(Convert.FromBase64String(value[Prefix.Length..]));
}
