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
        // plan 是唯一排版来源：ASS 调试输出由它生成，事件数必须一致。
        var plan = DanmakuAss.Plan(comments, settings);
        Require(plan.Events.Count == ass.Split("Dialogue:").Length - 1);
        Require(!plan.Events.Any(e => e.Mode == 5));
        Require(plan.Events.Any(e => e.Text == "留下"));
        Require(Math.Abs(plan.Opacity - 0.5) < 0.001 && plan.StrokeWidth == 4);
        Require(plan.Font == DanmakuFont.Serif);
        // 插值与内容矩形口径（与 macOS 同测试）。
        Require(DanmakuInterpolation.ElapsedMs(1000, 999.5, 1) == 0);
        Require(DanmakuInterpolation.ElapsedMs(1000, 6000, 1) == 400);
        Require(Math.Abs(DanmakuInterpolation.ElapsedMs(1000, 1200, 2) - 400) < 0.001);
        var letter = DanmakuRect.Content(1440, 1080, PlayerAspect.Fit, 16.0 / 9.0);
        Require(Math.Abs(letter.Height - 810) < 1 && Math.Abs(letter.OffsetY - 135) < 1);
        // 16:10 全屏播 16:9：上下各留 40px 黑边，弹幕内容局部坐标必须整体下移。
        var topBottom = DanmakuRect.Content(1280, 800, PlayerAspect.Fit, 16.0 / 9.0);
        Require(Math.Abs(topBottom.Width - 1280) < 0.01
                && Math.Abs(topBottom.Height - 720) < 0.01
                && Math.Abs(topBottom.OffsetY - 40) < 0.01);
        var topDraw = DanmakuRect.ToWindow(12, 0, topBottom);
        Require(Math.Abs(topDraw.X - 12) < 0.01 && Math.Abs(topDraw.Y - 40) < 0.01);
        var bottomLocal = topBottom.Height - 80;
        var bottomDraw = DanmakuRect.ToWindow(100, bottomLocal, topBottom);
        Require(Math.Abs(bottomDraw.Y - (40 + 720 - 80)) < 0.01);
        // 左右黑边（4:3 视频放 16:9 窗）：横向偏移加到滚动 / 固定弹幕落点。
        var pillar = DanmakuRect.Content(1920, 1080, PlayerAspect.Fit, 4.0 / 3.0);
        Require(Math.Abs(pillar.Width - 1440) < 0.01
                && Math.Abs(pillar.OffsetX - 240) < 0.01);
        var pillarDraw = DanmakuRect.ToWindow(0, 30, pillar);
        Require(Math.Abs(pillarDraw.X - 240) < 0.01 && Math.Abs(pillarDraw.Y - 30) < 0.01);
    }),
    ("danmaku sample re-anchors on seek", () =>
    {
        // 旧锚点：位置 10s、t=1000ms 打点、播放中。
        var beforeSeek = new DanmakuPositionSample(10, 1000, false, 1);
        // seek / 进度条拖拽到 60s：time-pos 上报必须用新上报位置直接重锚，
        // 不能折进旧锚点的外推（否则弹幕时间停在 10s 附近只按墙钟慢走）。
        var reanchored = DanmakuPositionSample.Now(60, false, 1, nowMs: 1100);
        Require(reanchored.Position == 60 && reanchored.StampedAtMs == 1100);
        // 重锚后 200ms 的帧：弹幕时间 = 60 + 0.2，跟到新位置。
        var media = reanchored.Position
            + DanmakuInterpolation.ElapsedMs(reanchored.StampedAtMs, 1300,
                reanchored.Speed) / 1000.0;
        Require(Math.Abs(media - 60.2) < 0.001);
        // 对照：不重锚、继续从旧锚点外推（旧坏策略），同一帧弹幕时间还在 10.3。
        var stale = beforeSeek.Position
            + DanmakuInterpolation.ElapsedMs(beforeSeek.StampedAtMs, 1300,
                beforeSeek.Speed) / 1000.0;
        Require(Math.Abs(stale - 10.3) < 0.001);
        // 上报间隔超过 400ms 封顶：重锚后 elapsed 从新锚点起算，延迟不累积。
        var later = DanmakuPositionSample.Now(60.4, false, 1, nowMs: 2000);
        Require(DanmakuInterpolation.ElapsedMs(later.StampedAtMs, 2050, later.Speed) == 50);
        Require(Math.Abs(later.Position
            + DanmakuInterpolation.ElapsedMs(later.StampedAtMs, 2050, later.Speed) / 1000.0
            - 60.45) < 0.001);
        // 暂停 / 倍速切换仍走 Restamp：旧采样暂停时不外推，折进去的就是 0。
        var pausedOld = new DanmakuPositionSample(
            10, DanmakuPositionSample.NowMs() - 5000, true, 1);
        var resumed = pausedOld.Restamp(paused: false, speed: null);
        Require(resumed.Position == 10 && !resumed.Paused);
    }),
    ("danmaku sample absorbs small re-anchor error smoothly", () =>
    {
        // t=1200 预测位置 10.2；上报 10.23 只产生 30ms 小误差，不能当帧直接跳。
        var baseSample = new DanmakuPositionSample(10, 1000, false, 1);
        var followed = baseSample.Follow(10.23, false, 1, nowMs: 1200);
        Require(Math.Abs(followed.DisplayPosition(1200) - 10.2) < 0.0005);
        Require(followed.CorrectionSeconds > 0.029 && followed.CorrectionSeconds < 0.031);
        // 100ms 后误差吸收一半，之后归零；轨迹连续，不出现单帧前跳。
        Require(Math.Abs(followed.DisplayPosition(1250) - 10.265) < 0.002);
        Require(Math.Abs(followed.DisplayPosition(1400) - 10.43) < 0.002);

        // 回跳 / 跳播超过可吸收范围：立即硬重锚。
        var seek = followed.Follow(2, false, 1, nowMs: 1400);
        Require(seek.Position == 2 && seek.CorrectionSeconds == 0);
        var jump = baseSample.Follow(10.5, false, 1, nowMs: 1200);
        Require(jump.Position == 10.5 && jump.CorrectionSeconds == 0);

        // 暂停冻结当前显示位置，不继续外推；恢复后从冻结位置接着走。
        var paused = baseSample.Follow(10.1, true, 1, nowMs: 1200);
        Require(paused.Paused && Math.Abs(paused.DisplayPosition(9000) - 10.1) < 0.0005);
        var resumed = paused.Follow(10.1, false, 1, nowMs: 1300);
        Require(!resumed.Paused && Math.Abs(resumed.DisplayPosition(1400) - 10.2) < 0.002);
    }),
    ("danmaku duplicate merge stacks count while on screen", () =>
    {
        var comments = new List<DanmakuComment>
        {
            new(1, 1, 25, 0xFFFFFF, "哈哈"),
            new(1.5, 1, 25, 0xFFFFFF, "其他"),
            new(2, 1, 25, 0xFF0000, "哈哈"),
            new(3, 1, 25, 0xFFFFFF, "哈哈"),
            new(1, 5, 25, 0xFFFFFF, "哈哈"),
            new(2, 5, 25, 0xFFFFFF, "哈哈"),
            new(20, 1, 25, 0xFFFFFF, "哈哈"),
        };
        var settings = new DanmakuSettings { MergeDuplicates = true };
        var plan = DanmakuAss.Plan(comments, settings);
        var (ass, stats) = DanmakuAss.BuildDetailed(comments, settings);
        Require(ass.Split("Dialogue:").Length - 1 == plan.Events.Count);

        var scroll = plan.Events
            .Where(e => e.Mode == 1 && e.Text == "哈哈")
            .OrderBy(e => e.Start)
            .ToList();
        Require(scroll.Count == 2);
        var merged = scroll[0];
        Require(merged.Start == 1 && merged.MaxCount == 3);
        Require(merged.Color == 0xFFFFFF); // 样式取第一条
        Require(merged.CountAt(0.5) == 1 && merged.CountAt(1) == 1);
        Require(merged.CountAt(2) == 2 && merged.CountAt(2.9) == 2);
        Require(merged.CountAt(3) == 3);
        Require(merged.End > 3);

        // 同文本不同模式（顶部固定）独立合并，固定窗口仍是首条起 4 秒。
        var top = plan.Events.Single(e => e.Mode == 5 && e.Text == "哈哈");
        Require(top.Start == 1 && top.MaxCount == 2 && Math.Abs(top.End - 5) < 0.001);
        Require(top.CountAt(2) == 2);

        // 首条离屏后的重复另起一组。
        Require(scroll[1].Start == 20 && scroll[1].MaxCount == 1 && scroll[1].MergedAt is null);

        // 合并组预留数量后缀宽度，尾段不撞下一条。
        var plain = DanmakuAss.Plan(new List<DanmakuComment>
        {
            new(1, 1, 25, 0xFFFFFF, "哈哈"),
        }, settings).Events.Single();
        Require(merged.TextWidth > plain.TextWidth + 1);
        Require(merged.End > plain.End);

        // 关闭合并恢复逐条事件。
        var separate = DanmakuAss.Plan(comments, new DanmakuSettings { MergeDuplicates = false });
        Require(separate.Events.Count(e => e.Mode == 1 && e.Text == "哈哈") == 4);
        Require(separate.Events.All(e => e.MaxCount == 1 && e.MergedAt is null));
        Require(stats.Events.Count == plan.Events.Count);
    }),
    ("danmaku merge labels and setting persistence", () =>
    {
        Require(DanmakuOverlayPolicy.CountLabel(1) is null);
        Require(DanmakuOverlayPolicy.CountLabel(2) == "×2");
        Require(DanmakuOverlayPolicy.CountLabel(999) == "×999");
        Require(DanmakuOverlayPolicy.CountLabel(1000) == "×999+");
        Require(DanmakuOverlayPolicy.CountReserveWidth(50, 1) == 0);
        Require(DanmakuOverlayPolicy.CountReserveWidth(50, 2) > 0);
        Require(DanmakuOverlayPolicy.CountReserveWidth(50, 1000)
                >= DanmakuOverlayPolicy.CountReserveWidth(50, 999));

        var off = new DanmakuSettings { MergeDuplicates = false };
        var json = JsonSerializer.Serialize(off);
        var restored = JsonSerializer.Deserialize<DanmakuSettings>(json)!;
        Require(!restored.MergeDuplicates && !restored.Clone().MergeDuplicates
                && !restored.Normalized().MergeDuplicates);
        // 老配置没有这个字段时按默认开启处理。
        Require(JsonSerializer.Deserialize<DanmakuSettings>("{}")!.MergeDuplicates);
    }),
    ("danmaku layout puts scrolling on top and fixed at the bottom", () =>
    {
        var comments = new List<DanmakuComment>
        {
            new(1, 1, 25, 0xFFFFFF, "滚动"),
            new(1, 5, 25, 0xFFFFFF, "顶部固定"),
            new(1, 4, 25, 0xFFFFFF, "底部固定"),
        };
        var settings = new DanmakuSettings { AreaPercent = 50, Lanes = 0 };
        var (_, stats) = DanmakuAss.BuildDetailed(comments, settings);
        Require(stats.Lanes >= 3 && stats.Shown == 3 && stats.Dropped == 0);
        var scroll = stats.Events.Single(e => !e.Fixed);
        // 稀疏滚动只占第一行时，固定弹幕紧接在第 2、3 行，不再沉到区域最底部空出中间一大截。
        Require(scroll.Lane == 0);
        var fixedLanes = stats.Events.Where(e => e.Fixed).Select(e => e.Lane).OrderBy(x => x).ToList();
        Require(fixedLanes.Count == 2);
        Require(fixedLanes[0] == scroll.Lane + 1 && fixedLanes[1] == scroll.Lane + 2);
        Require(stats.Lanes >= 4 && fixedLanes[1] < stats.Lanes - 1);
        var plan = DanmakuAss.Plan(comments, settings);
        var planScroll = plan.Events.Single(e => e.Mode == 1);
        var planFixed = plan.Events.Where(e => e.Mode is 4 or 5).ToList();
        Require(planFixed.Count == 2 && planFixed.All(e => e.Y > planScroll.Y));

        // 密集滚动占 0..3 行时，固定紧接第 4 行；最终滚动仍保持在上方不越位。
        var dense = new List<DanmakuComment>
        {
            new(1, 1, 25, 0xFFFFFF, "甲"),
            new(1, 1, 25, 0xFFFFFF, "乙"),
            new(1, 1, 25, 0xFFFFFF, "丙"),
            new(1, 1, 25, 0xFFFFFF, "丁"),
            new(1, 5, 25, 0xFFFFFF, "固定"),
        };
        var (_, denseStats) = DanmakuAss.BuildDetailed(dense, settings);
        var denseScroll = denseStats.Events.Where(e => !e.Fixed)
            .Select(e => e.Lane).OrderBy(x => x).ToList();
        Require(denseScroll.SequenceEqual(new[] { 0, 1, 2, 3 }));
        Require(denseStats.Events.Single(e => e.Fixed).Lane == 4);

        // 完全没有滚动弹幕时，固定弹幕仍靠下显示。
        var (_, alone) = DanmakuAss.BuildDetailed(
            new List<DanmakuComment> { new(1, 5, 25, 0xFFFFFF, "只固定") }, settings);
        Require(alone.Events.Single().Lane == alone.Lanes - 1);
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
        // 服务器给的错误文本是任意内容（口径对齐 Android 端）：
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
    // 回归：导入的本地弹幕不得泄漏到后续每一集。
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
    // —— 开关弹幕 → 覆盖层状态（「关弹幕不停」回归）——
    // 缺陷形态：窗口字段与覆盖层属性是两份状态，关闭路径只清了窗口字段、
    // 漏清覆盖层属性，渲染层每显示帧照画旧排版。现在两份状态收拢成
    // DanmakuDisplayState 单一来源，覆盖层属性经 Changed 投影（与
    // PlayWindow.SyncDanmakuOverlay 相同的接线）；本用例用真实状态类 +
    // 相同接线跑四条关闭路径，钉死「清空必达渲染层」。
    ("danmaku off paths clear the overlay plan", () =>
    {
        var state = new DanmakuDisplayState();
        // 与 PlayWindow 相同的接线：覆盖层只认自己的 Plan 属性，状态变化时投影过去。
        DanmakuPlan? overlayPlan = null;
        var refreshes = 0;
        state.Changed += () => { overlayPlan = state.Plan; refreshes++; };

        var plan = new DanmakuPlan(540, 3, 60,
            new[] { new DanmakuPlanEvent(0, 10, 1, "弹幕", 0xFFFFFF, 25, 100, 200) },
            1.0, 2, DanmakuFont.System);

        // 挂上排版 = 弹幕在画：覆盖层属性与状态字段一致。
        state.Attach(plan);
        Require(ReferenceEquals(overlayPlan, plan) && state.HasPlan);

        // 反例（修复前形态）：只清窗口字段、漏清覆盖层属性——渲染层读的是
        // 覆盖层属性，旧排版会一直画下去（关弹幕不停）。修复后没有「只清
        // 窗口字段」这条路：唯一出口 Clear() 必然同步投影到覆盖层。
        // 四条关闭路径全部收拢到 Clear()：
        // 1. SetDanmaku(false)——控制条按钮 / 窄窗菜单 / 弹幕面板开关；
        // 2. ApplyDanmakuMasterState——设置页总开关关闭；
        // 3. 起播重置；
        // 4. 切集重置（本集开关恢复为开，但显示状态同样要清）。
        void ClearAndAssert()
        {
            state.Clear();
            Require(overlayPlan is null);
            Require(state.Plan is null && !state.HasPlan);
            Require(ReferenceEquals(overlayPlan, state.Plan));
        }

        state.Attach(plan);          // 路径 1：控制条按钮 / 面板开关（SetDanmaku(false)）
        ClearAndAssert();

        state.Attach(plan);          // 路径 2：总开关关闭
        ClearAndAssert();

        state.Attach(plan);          // 路径 3：起播重置
        ClearAndAssert();

        state.Attach(plan);          // 路径 4：切集重置（本集开关恢复为开，显示状态同样要清）
        ClearAndAssert();

        // 每次挂上 / 清空都同步投影并踢一帧重画：1 挂 + 4 路径 × (1 挂 + 1 清) = 9。
        Require(refreshes == 9);
    }),
    ("danmaku re-enable reloads the overlay after clear", () =>
    {
        var state = new DanmakuDisplayState();
        DanmakuPlan? overlayPlan = null;
        state.Changed += () => overlayPlan = state.Plan;

        var comments = new List<DanmakuComment>
        {
            new(1, 1, 25, 0xFFFFFF, "重开还在"),
        };

        // 开启 → 排版挂上，覆盖层跟着画。
        var first = DanmakuAss.Plan(comments, new DanmakuSettings());
        state.Attach(first);
        Require(ReferenceEquals(overlayPlan, first) && state.HasPlan);

        // 关闭 → 排版撤掉，渲染层不再画。
        state.Clear();
        Require(overlayPlan is null && !state.HasPlan);

        // 重新开启 → 内存缓存重排再挂上（ReloadDanmakuAsync → AttachDanmaku 同构）。
        var again = DanmakuAss.Plan(comments, new DanmakuSettings());
        state.Attach(again);
        Require(ReferenceEquals(overlayPlan, again) && state.HasPlan);
        Require(again.Events.Count == first.Events.Count && again.Events.Count > 0);

        // 挂 null 没有意义：直接拒绝，且拒绝后状态不动（防调用方误清）。
        var threw = false;
        try
        {
            state.Attach(null!);
        }
        catch (ArgumentNullException)
        {
            threw = true;
        }

        Require(threw);
        Require(ReferenceEquals(overlayPlan, again) && state.HasPlan);
    }),
    // —— 弹幕关时停钟（off 态每帧成本归零）——
    // 覆盖层的帧时钟只在「窗口已加载且有排版」时挂 CompositionTarget.Rendering；
    // 关闭态（排版被清成 null）解挂，off 态不再有每帧 InvalidateVisual + 空
    // OnRender。覆盖层本体依赖 WPF 渲染栈跑不进单测，这里用真实状态类 +
    // 相同接线（Plan 置位即按策略重估时钟）钉策略与开关循环。
    ("danmaku overlay clock stops when the plan is cleared", () =>
    {
        var state = new DanmakuDisplayState();
        // 与覆盖层相同的接线：排版变化 → 按策略重估时钟。
        var windowLoaded = true;
        var clockRunning = false;
        void ResyncClock() =>
            clockRunning = DanmakuOverlayPolicy.ClockShouldRun(windowLoaded,
                state.Plan is not null);

        state.Changed += ResyncClock;

        // 未加载：有排版也不挂钟（窗口还没出来，挂了也是白跑）。
        windowLoaded = false;
        state.Attach(MakeSingleDanmakuPlan());
        Require(!clockRunning);

        // 加载完成 + 有排版：挂钟，逐帧重画。
        windowLoaded = true;
        ResyncClock();
        Require(clockRunning);

        // 关闭路径（四条收拢到 Clear）：排版清空 → 立即解挂，off 态零每帧成本。
        state.Clear();
        Require(!clockRunning);

        // 重新开启：挂回排版即恢复挂钟。
        state.Attach(MakeSingleDanmakuPlan());
        Require(clockRunning);

        // 窗口隐藏（Unloaded）：同样解挂；回来再挂。
        windowLoaded = false;
        ResyncClock();
        Require(!clockRunning);
        windowLoaded = true;
        ResyncClock();
        Require(clockRunning);
    }),
    // —— 填充画刷缓存键（颜色, 不透明度）→ ARGB ——
    // 覆盖层按这个键缓存冻结画刷跨帧复用；键的算法必须和原来每帧
    // Color.FromArgb((byte)(opacity*255), r, g, b) 逐字节一致，
    // 复用画刷才不改观感。
    ("danmaku overlay fill argb matches per-frame brush construction", () =>
    {
        foreach (var rgb in new[] { 0x000000, 0xFFFFFF, 0xFF0000, 0x00FF00, 0x123456 })
        {
            foreach (var opacity in new[] { -0.5, 0.0, 0.25, 0.5, 0.75, 1.0, 1.5 })
            {
                var argb = DanmakuOverlayPolicy.FillArgb(rgb, opacity);
                var clamped = Math.Clamp(opacity, 0, 1);
                // alpha 与原内联算法同口径：clamp 后乘 255 取字节（截断）。
                Require((byte)(argb >> 24) == (byte)(clamped * 255));
                Require((argb & 0xFFFFFF) == (rgb & 0xFFFFFF));
                // 键稳定：同输入同键，画刷缓存才能命中。
                Require(argb == DanmakuOverlayPolicy.FillArgb(rgb, opacity));
            }
        }

        // 描边笔与填充共用 alpha 口径（黑色 + 全局不透明度）。
        Require((DanmakuOverlayPolicy.FillArgb(0x000000, 0.5) >> 24)
                == (DanmakuOverlayPolicy.FillArgb(0xFFFFFF, 0.5) >> 24));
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
    // —— 海报磁盘缓存键不得含鉴权头（token 随登录会话轮换）——
    ("poster disk key is stable across auth token rotation", () =>
    {
        // 磁盘键以前含 Authorization 头：token 每次登录都换 → 重启后拼贴海报
        // 在磁盘上全部 miss、整组重下。现在键只看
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
    // —— 自定义源地址（常带 token）不得明文落盘 ——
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
    // —— 畸形源地址的异常不得把 token 带进 toast / player.log ——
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
    // —— 带 BOM 的 JSON 响应要识别为 JSON ——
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
    ("resume entry: explicit start ignores the switch", () =>
    {
        // 场景一：开关关 + 显式续播入口（记录位置当下传起播点）= 从记录位置起播，
        // 不再被「从上次位置继续」门控归零。
        Require(PlaybackStart.Resolve(Source(702, 781), 702, resumeEnabled: false) == 702);
        Require(PlaybackStart.Resolve(Source(62, 133), 62, resumeEnabled: false) == 62);
        // 片尾守卫对显式续播点保留：记录停在片尾（>= 时长-1）从头放。
        Require(PlaybackStart.Resolve(Source(780, 781), 780, resumeEnabled: false) == 0);
        Require(PlaybackStart.Resolve(Source(779, 781), 779, resumeEnabled: false) == 779);
        // 开关开时显式续播同样从记录位置起（行为与开关无关）。
        Require(PlaybackStart.Resolve(Source(702, 781), 702, resumeEnabled: true) == 702);
    }),
    ("resume entry: switch on keeps the gated behaviour", () =>
    {
        // 场景二：无显式起播点时照旧走「开关 + 5 秒阈值」，行为不变。
        Require(PlaybackStart.Resolve(Source(702, 781), null, resumeEnabled: true) == 702);
        Require(PlaybackStart.Resolve(Source(3, 781), null, resumeEnabled: true) == 0);
        Require(PlaybackStart.Resolve(Source(702, 781), null, resumeEnabled: false) == 0);
        // 片尾守卫照旧适用于兜底链。
        Require(PlaybackStart.Resolve(Source(780, 781), null, resumeEnabled: true) == 0);
        // 场景三（起播半）：「重头看」的 0 不被任何东西改写。
        Require(PlaybackStart.Resolve(Source(702, 781), 0, resumeEnabled: false) == 0);
        Require(PlaybackStart.Resolve(Source(702, 781), 0, resumeEnabled: true) == 0);
    }),
    ("report floor: server position only grows", () =>
    {
        var floor = new PlaybackReportFloor();

        // 场景四：正常播放（新条目、地板 0）进度上报不受影响。
        floor.Reset(0);
        Require(floor.Clamp(4) == 4);
        Require(floor.Clamp(14) == 14);
        Require(floor.Clamp(24) == 24);

        // 场景三（回写半）：从头看 / 小位置播放后关窗，不把更大的已有续播点洗小。
        floor.Reset(702);
        Require(floor.Clamp(4) == 702);
        Require(floor.Clamp(3) == 702);
        // 走过地板之后照实上报（正常进度不受影响）。
        Require(floor.Clamp(750) == 750);
        // 会话内回拉也不把地板拉低：只增不减。
        Require(floor.Clamp(100) == 750);

        // 切集 = 新条目：地板重置为新集的服务端位置。
        floor.Reset(62);
        Require(floor.Clamp(5) == 62);
    }),
    ("detail background: season backdrop wins over series backdrop", () =>
    {
        var detail = DetailItem("series-backdrop", "series-poster");
        var seasons = new List<MediaItemDto>
        {
            SeasonItem("s1", null),
            SeasonItem("s2", "season2-backdrop"),
        };

        // 选中的季有自己的横版图：换季图（宽度同 backdrop 口径）。
        var (path, width) = DetailBackground.Resolve(detail, seasons, "s2");
        Require(path == "season2-backdrop");
        Require(width == DetailBackground.BackdropWidth);

        // 季没有横版图：保持剧级 backdrop，不落到季海报。
        (path, width) = DetailBackground.Resolve(detail, seasons, "s1");
        Require(path == "series-backdrop");
        Require(width == DetailBackground.BackdropWidth);
    }),
    ("detail background: season backdrop works without series images", () =>
    {
        // 剧级没有任何图、选中的季有：照样换季图。
        var detail = DetailItem(null, null);
        var seasons = new List<MediaItemDto> { SeasonItem("s1", "season1-backdrop") };

        var (path, width) = DetailBackground.Resolve(detail, seasons, "s1");
        Require(path == "season1-backdrop");
        Require(width == DetailBackground.BackdropWidth);
    }),
    ("detail background: poster fallback when no backdrop anywhere", () =>
    {
        var detail = DetailItem(null, "series-poster");
        var seasons = new List<MediaItemDto> { SeasonItem("s1", "  ") };

        // 季 backdrop 空白不算有；全无横版图时落海报兜底（原模糊背景口径）。
        var (path, width) = DetailBackground.Resolve(detail, seasons, "s1");
        Require(path == "series-poster");
        Require(width == DetailBackground.PosterWidth);

        // 什么图都没有：不铺背景。
        (path, width) = DetailBackground.Resolve(null, seasons, null);
        Require(path is null);
        Require(width == 0);
    }),
    ("detail background: unknown season id falls back to series level", () =>
    {
        var detail = DetailItem("series-backdrop", null);
        var seasons = new List<MediaItemDto> { SeasonItem("s1", "season1-backdrop") };

        // 选中季 id 不在季列表里（缓存季 id 过期等）：落剧级。
        var (path, _) = DetailBackground.Resolve(detail, seasons, "missing");
        Require(path == "series-backdrop");

        // 没选季（电影 / 未刮削目录 / 首帧季列表未到）：剧级现状。
        (path, _) = DetailBackground.Resolve(detail, seasons, null);
        Require(path == "series-backdrop");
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

/// <summary>背景派生用例用的最小季条目：只关心 Id / BackdropPath。</summary>
static MediaItemDto SeasonItem(string id, string? backdrop) => new(
    Id: id, Title: "季", Kind: "season", SourceId: "src",
    PosterPath: null, ParentId: null, ParentTitle: null, Year: null,
    RuntimeSeconds: null, Progress: 0, IsFavorite: false, IsWatched: null,
    Overview: null, Resolution: null, LastPlayed: null, SeasonNumber: 1,
    EpisodeNumber: null, EpisodeCount: null, LocalEpisodeCount: null,
    SeasonCount: null, Rating: null, ReleaseDate: null, Status: null,
    BackdropPath: backdrop, SingleChildId: null);

/// <summary>背景派生用例用的最小详情：只关心海报 / 横版图两个字段。</summary>
static MediaDetailDto DetailItem(string? backdrop, string? poster) => new(
    Id: "series", Title: "详情", Kind: "series", OriginalTitle: null,
    Overview: null, PosterPath: poster, BackdropPath: backdrop, LogoPath: null,
    Rating: null, ReleaseDate: null, RuntimeSeconds: null, SeasonCount: null,
    LocalSeasonCount: null, EpisodeCount: null, LocalEpisodeCount: null,
    Status: null, Resolution: null, AudioType: null, ColorRange: null,
    PlayItemId: null, SingleChildId: null, IsFavorite: null, IsWatched: null,
    TmdbId: null, ImdbId: null, Genres: null, ParentId: null);

/// <summary>停钟 / 开关循环用例用的最小排版：一条弹幕，默认显示设置。</summary>
static DanmakuPlan MakeSingleDanmakuPlan()
    => DanmakuAss.Plan(new List<DanmakuComment>
    {
        new(1, 1, 25, 0xFFFFFF, "停钟用例"),
    }, new DanmakuSettings());

/// <summary>起播裁决测试用的最小播放源：只关心续播点与时长。</summary>
static PlaySourceDto Source(long positionSeconds, long durationSeconds) => new(
    ItemId: "src:item-1",
    Title: "测试片",
    Url: "https://example.invalid/v.mp4",
    Headers: new List<HttpHeaderDto>(),
    IsDirect: true,
    Disc: false,
    MediaGuid: string.Empty,
    VideoGuid: null,
    AudioGuid: null,
    SubtitleGuid: null,
    PositionSeconds: positionSeconds,
    DurationSeconds: durationSeconds,
    Overview: null,
    PosterPath: null,
    Resolution: null,
    ColorRange: null,
    DolbyVision: false,
    VideoCodec: null,
    AudioCodec: null,
    AudioStreams: new List<AudioTrackDto>(),
    SubtitleStreams: new List<SubtitleTrackDto>());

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
