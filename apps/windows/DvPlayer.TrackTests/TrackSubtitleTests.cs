using DvPlayer.Services;
using Xunit;

namespace DvPlayer.TrackTests;

/// <summary>
/// 字幕轨的默认选择与文件名识别，钉住三端同一套口径：
/// 默认轨 = 手动 → 简体 → 繁体 → 任意中文 → 服务器默认 → 关
/// （macOS `TrackPrefs.resolveSubtitle` / Android `TrackLabels.resolveSubtitle`）。
/// 繁体档不能漏：只有繁体的片子要能选中，繁体要压过笼统的「中文」。
/// </summary>
public class TrackPrefsTests
{
    private static SubtitleInfoDto Sub(string? language, string? title, bool isDefault = false) =>
        new(title, language, null, null, isDefault, false, false);

    /// <summary>编造的 itemId：落盘表里不可能有，ResolveSubtitle 不会读到手动偏好。</summary>
    private static string ItemId() => "track-tests-" + Guid.NewGuid();

    [Fact]
    public void TraditionalOnlySelected()
    {
        // 服务器上只有一条繁体字幕（cht）：要选中，不能漏。
        var index = TrackPrefs.ResolveSubtitle(ItemId(), new[] { Sub("cht", null) });
        Assert.Equal(0, index);
    }

    [Fact]
    public void TraditionalTitleSelectedWithoutLanguage()
    {
        // 服务器只给了标题没给语言码：「繁」「Traditional」都要认成繁体。
        // 这两条之前会漏到「任意中文 / 默认 / 关」里（IsChinese 认不出光秃秃的「繁」）。
        Assert.Equal(0, TrackPrefs.ResolveSubtitle(ItemId(), new[] { Sub(null, "繁") }));
        Assert.Equal(0, TrackPrefs.ResolveSubtitle(ItemId(), new[] { Sub(null, "Traditional") }));
        Assert.Equal(0, TrackPrefs.ResolveSubtitle(ItemId(), new[] { Sub(null, "繁體中文") }));
    }

    [Fact]
    public void SimplifiedBeatsTraditional()
    {
        // 简繁同在：简体优先，和轨序无关。
        var subs = new[] { Sub("cht", "繁體"), Sub("chs", "简体") };
        Assert.Equal(1, TrackPrefs.ResolveSubtitle(ItemId(), subs));
    }

    [Fact]
    public void TraditionalBeatsGenericChinese()
    {
        // 笼统中文（chi）+ 明确繁体（cht）：繁体优先——三端同一规则，
        // 之前 Windows 会选到笼统那条。
        var subs = new[] { Sub("chi", null), Sub("cht", null) };
        Assert.Equal(1, TrackPrefs.ResolveSubtitle(ItemId(), subs));
    }

    [Fact]
    public void ServerDefaultWhenNoChinese()
    {
        var subs = new[] { Sub("eng", null), Sub("jpn", null, isDefault: true) };
        Assert.Equal(1, TrackPrefs.ResolveSubtitle(ItemId(), subs));
    }

    [Fact]
    public void OffWhenNothingRecognized()
    {
        Assert.Equal(TrackPrefs.SubtitleOff,
            TrackPrefs.ResolveSubtitle(ItemId(), new[] { Sub("eng", null) }));
        Assert.Equal(TrackPrefs.SubtitleOff,
            TrackPrefs.ResolveSubtitle(ItemId(), Array.Empty<SubtitleInfoDto>()));
    }

    [Theory]
    [InlineData("cht", null)]
    [InlineData("zh-tw", null)]
    [InlineData("zh-hk", null)]
    [InlineData("zh-hant", null)]
    [InlineData(null, "繁體中文")]
    [InlineData(null, "繁体")]
    [InlineData(null, "Traditional Chinese")]
    public void IsTraditionalRecognizesAllForms(string? language, string? title)
    {
        Assert.True(TrackPrefs.IsTraditional(language, title));
    }

    [Theory]
    [InlineData("eng", null)]
    [InlineData("chs", "简体")]
    [InlineData("zh-cn", null)]
    [InlineData("ja", null)]
    public void IsTraditionalDoesNotSwallowOthers(string? language, string? title)
    {
        Assert.False(TrackPrefs.IsTraditional(language, title));
    }

    [Theory]
    [InlineData("cht", null)]
    [InlineData("zh-tw", null)]
    [InlineData(null, "繁體中文")]
    public void IsSimplifiedDoesNotSwallowTraditional(string? language, string? title)
    {
        Assert.False(TrackPrefs.IsSimplified(language, title));
    }

    [Fact]
    public void SidecarHantLanguageFeedsSamePredicates()
    {
        // SidecarSubtitles 从文件名认出的 zh-Hant，要能走同一套判定
        // （播放页按语言 / 标题重新认轨、菜单显示「中文 · 繁体」都靠它）。
        Assert.True(TrackPrefs.IsTraditional("zh-Hant", "繁体"));
        Assert.True(TrackPrefs.IsChinese("zh-Hant", "繁体"));
        Assert.False(TrackPrefs.IsSimplified("zh-Hant", "繁体"));
        Assert.Equal("中文 · 繁体", TrackPrefs.SubtitleLabel("zh-Hant", "繁体"));
    }
}

/// <summary>
/// 同目录外挂字幕的文件名识别：繁体标记（cht / 繁體 / zh-hant / tc …）
/// 和简中、其它语言走同一套配对 + 语言认路。编码不在这一层管
/// （字幕内容交给 mpv 自己探测，壳不读内容）。
/// </summary>
public class SidecarSubtitleTests : IDisposable
{
    private readonly string _dir;

    public SidecarSubtitleTests()
    {
        _dir = Path.Combine(Path.GetTempPath(), "dvplayer-track-tests-" + Guid.NewGuid());
        Directory.CreateDirectory(_dir);
        // 视频文件本身不存在内容要求，建个空文件就够 Find 用。
        File.WriteAllText(Path.Combine(_dir, "Movie.2024.mkv"), "");
    }

    public void Dispose()
    {
        try { Directory.Delete(_dir, true); } catch (IOException) { }
    }

    private SidecarSubtitle Find(string subtitleName)
    {
        var path = Path.Combine(_dir, subtitleName);
        File.WriteAllText(path, "1\r\n00:00:01,000 --> 00:00:02,000\r\nhello\r\n");
        var found = SidecarSubtitles.Find(Path.Combine(_dir, "Movie.2024.mkv"));
        var match = Assert.Single(found);
        Assert.Equal(Path.GetFullPath(path), Path.GetFullPath(match.Path));
        return match;
    }

    [Theory]
    [InlineData("Movie.2024.cht.srt", "zh-Hant", "繁体")]
    [InlineData("Movie.2024.繁體.srt", "zh-Hant", "繁体")]
    [InlineData("Movie.2024.zh-hant.srt", "zh-Hant", "繁体")]
    [InlineData("Movie.2024.tc.srt", "zh-Hant", "繁体")]
    [InlineData("Movie.2024.traditional.srt", "zh-Hant", "繁体")]
    [InlineData("Movie.2024.chs.srt", "zh-Hans", "简体")]
    [InlineData("Movie.2024.简体.srt", "zh-Hans", "简体")]
    [InlineData("Movie.2024.eng.srt", "en", null)]
    [InlineData("Movie.2024.srt", null, null)]
    public void LanguageFromFileName(string subtitleName, string? language, string? title)
    {
        var sub = Find(subtitleName);
        Assert.Equal(language, sub.Language);
        Assert.Equal(title, sub.Title);
    }

    [Fact]
    public void TraditionalPlusForcedTitle()
    {
        var sub = Find("Movie.2024.cht.forced.srt");
        Assert.Equal("zh-Hant", sub.Language);
        Assert.Equal("繁体 · 强制", sub.Title);
    }

    [Fact]
    public void UnrelatedFilesNotPickedUp()
    {
        File.WriteAllText(Path.Combine(_dir, "Other.2024.cht.srt"), "");
        var found = SidecarSubtitles.Find(Path.Combine(_dir, "Movie.2024.mkv"));
        Assert.Empty(found);
    }
}
