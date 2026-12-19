using System.Text.Json;
using System.Text.Json.Serialization;

namespace DvPlayer.Services;

/// <summary>弹幕字体：只做「系统」和「衬线」两档，三端都能落地。</summary>
[JsonConverter(typeof(DanmakuFontConverter))]
public enum DanmakuFont
{
    System,
    Serif,
}

/// <summary>简繁转换：对应弹弹play 的 chConvert（0 不转换 / 1 简体 / 2 繁体）。</summary>
[JsonConverter(typeof(DanmakuConvertConverter))]
public enum DanmakuConvert
{
    None,
    Simplified,
    Traditional,
}

/// <summary>坏值回退系统字体，不让整份配置读不出来。</summary>
public sealed class DanmakuFontConverter : JsonConverter<DanmakuFont>
{
    public override DanmakuFont Read(ref Utf8JsonReader reader, Type typeToConvert,
                                     JsonSerializerOptions options)
        => reader.TokenType == JsonTokenType.String
            && Enum.TryParse<DanmakuFont>(reader.GetString(), true, out var value)
                ? value : DanmakuFont.System;

    public override void Write(Utf8JsonWriter writer, DanmakuFont value,
                               JsonSerializerOptions options)
        => writer.WriteStringValue(value.ToString().ToLowerInvariant());
}

/// <summary>坏值回退「转简体」（和之前固定 chConvert=1 的行为一致）。</summary>
public sealed class DanmakuConvertConverter : JsonConverter<DanmakuConvert>
{
    public override DanmakuConvert Read(ref Utf8JsonReader reader, Type typeToConvert,
                                        JsonSerializerOptions options)
        => reader.TokenType == JsonTokenType.String
            && Enum.TryParse<DanmakuConvert>(reader.GetString(), true, out var value)
                ? value : DanmakuConvert.Simplified;

    public override void Write(Utf8JsonWriter writer, DanmakuConvert value,
                               JsonSerializerOptions options)
        => writer.WriteStringValue(value.ToString().ToLowerInvariant());
}

/// <summary>一个弹幕 API（弹弹play 兼容地址）；自定义源用地址当 id。</summary>
public sealed record DanmakuSource(string Name, string Url, bool Enabled = true)
{
    public const string BuiltInUrl = "https://api.dandanplay.net";
    public static DanmakuSource BuiltIn { get; } = new("弹弹play", BuiltInUrl);

    /// <summary>名称空 / 非 http(s) / 与内置同址都算无效。</summary>
    public DanmakuSource? Normalized()
    {
        var name = (Name ?? "").Trim();
        if (name.Length > 40) name = name[..40];
        var url = (Url ?? "").Trim().TrimEnd('/');
        if (name.Length == 0) return null;
        if (!url.StartsWith("https://", StringComparison.Ordinal)
            && !url.StartsWith("http://", StringComparison.Ordinal)) return null;
        if (url == BuiltInUrl) return null;
        return this with { Name = name, Url = url };
    }
}

/// <summary>一条手动搜索记录：重搜时原样带回片名 / 集号 / 年份。</summary>
public sealed record DanmakuHistoryEntry(string Title, int? Episode = null, int? Year = null,
                                         int? EpisodeId = null)
{
    [JsonIgnore]
    public string QueryKey =>
        $"{Title.ToLowerInvariant()}|{Episode?.ToString() ?? ""}|{Year?.ToString() ?? ""}";

    public DanmakuHistoryEntry? Normalized()
    {
        var title = (Title ?? "").Trim();
        if (title.Length > 80) title = title[..80];
        if (title.Length == 0) return null;
        return this with
        {
            Title = title,
            Episode = Episode is >= 1 and <= 10_000 ? Episode : null,
            Year = Year is >= 1900 and <= 2100 ? Year : null,
            EpisodeId = EpisodeId is > 0 ? EpisodeId : null,
        };
    }
}

/// <summary>
/// 弹幕的全局设置。三端（macOS / Windows / Android）同一套字段、默认值与范围。
///
/// 显示类设置的默认值是「不改变现有观感」：100% 字号 / 速度 / 行距 / 不透明度、
/// 描边 2、区域半屏；类型筛选全开。设置页与播放页「弹幕 → 显示设置」共用，
/// 播放中改任何一项都只重排、不联网。
/// </summary>
public sealed class DanmakuSettings
{
    public bool Enabled { get; set; }
    public int AreaPercent { get; set; } = 50;
    public int FontPercent { get; set; } = 100;
    public int SpeedPercent { get; set; } = 100;
    public int OpacityPercent { get; set; } = 100;
    public int StrokeWidth { get; set; } = 2;
    public int LineSpacingPercent { get; set; } = 100;
    public int DelaySeconds { get; set; }
    public int Lanes { get; set; }
    public DanmakuFont Font { get; set; } = DanmakuFont.System;
    public bool ShowFloating { get; set; } = true;
    public bool ShowTop { get; set; } = true;
    public bool ShowBottom { get; set; } = true;
    public DanmakuConvert Convert { get; set; } = DanmakuConvert.Simplified;
    public bool FixedToScroll { get; set; }
    public bool MergeDuplicates { get; set; } = true;
    public bool SkipShortVideos { get; set; } = true;
    public bool MatchYear { get; set; } = true;
    public bool SaveHistory { get; set; } = true;
    public List<DanmakuHistoryEntry> SearchHistory { get; set; } = new();
    public List<DanmakuSource> CustomSources { get; set; } = new();
    public string SourceUrl { get; set; } = DanmakuSource.BuiltInUrl;
    public List<string> BlockKeywords { get; set; } = new();

    public const int MinArea = 10;
    public const int MaxArea = 100;
    public const int MinFont = 70;
    public const int MaxFont = 150;
    public const int MinSpeed = 50;
    public const int MaxSpeed = 200;
    public const int MinOpacity = 20;
    public const int MaxOpacity = 100;
    public const int MinStroke = 0;
    public const int MaxStroke = 6;
    public const int MinLineSpacing = 80;
    public const int MaxLineSpacing = 160;
    public const int MinDelay = -30;
    public const int MaxDelay = 30;
    public const int MaxLanes = 12;

    public const int MaxHistory = 10;
    public const int MaxSources = 6;
    public const int MaxKeywords = 30;
    public const int MaxKeywordLength = 30;

    public const int StepArea = 5;
    public const int StepFont = 5;
    public const int StepSpeed = 10;
    public const int StepOpacity = 5;
    public const int StepStroke = 1;
    public const int StepLineSpacing = 5;
    public const int StepDelay = 1;
    public const int StepLanes = 1;

    /// <summary>短视频（&lt; 10 分钟）不自动加载。</summary>
    public const double SkipShortSeconds = 600;

    [JsonIgnore]
    public IReadOnlyList<DanmakuSource> Sources =>
        new[] { DanmakuSource.BuiltIn }
            .Concat(CustomSources.Where(source => source.Enabled).ToList())
            .ToList();

    [JsonIgnore]
    public string ActiveSourceUrl =>
        Sources.FirstOrDefault(source => source.Url == SourceUrl)?.Url ?? DanmakuSource.BuiltInUrl;

    [JsonIgnore]
    public string ActiveSourceName =>
        Sources.FirstOrDefault(source => source.Url == ActiveSourceUrl)?.Name
        ?? DanmakuSource.BuiltIn.Name;

    /// <summary>实际是否显示：设置页总开关 &amp;&amp; 播放页本集开关。</summary>
    public bool IsVisible(bool itemEnabled) => Enabled && itemEnabled;

    /// <summary>某一类弹幕是否显示（类型筛选在「固定转浮动」之前判定）。</summary>
    public bool ShowsMode(int mode) => mode switch
    {
        4 => ShowBottom,
        5 => ShowTop,
        _ => ShowFloating,
    };

    /// <summary>命中屏蔽词（包含即算，忽略大小写）。</summary>
    public bool Blocks(string text)
    {
        if (BlockKeywords.Count == 0) return false;
        var lower = text.ToLowerInvariant();
        return BlockKeywords.Any(word => lower.Contains(word.ToLowerInvariant(),
                                                          StringComparison.Ordinal));
    }

    /// <summary>当前设置下这条弹幕实际用的模式（固定转浮动之后）。</summary>
    public int EffectiveMode(int mode)
        => FixedToScroll && (mode == 4 || mode == 5) ? 1 : mode;

    public bool SkipsShortVideo(double durationSeconds)
        => SkipShortVideos && durationSeconds > 0 && durationSeconds < SkipShortSeconds;

    public DanmakuSettings AddingHistory(DanmakuHistoryEntry entry)
    {
        var clean = entry.Normalized();
        if (clean is null) return this;
        var next = SearchHistory.Where(item => item.QueryKey != clean.QueryKey).ToList();
        next.Insert(0, clean);
        return Clone(value => value.SearchHistory = next.Take(MaxHistory).ToList());
    }

    public DanmakuSettings AddingKeyword(string raw)
    {
        var word = (raw ?? "").Trim();
        if (word.Length > MaxKeywordLength) word = word[..MaxKeywordLength];
        if (word.Length == 0) return this;
        if (BlockKeywords.Any(item => string.Equals(item, word,
                                                    StringComparison.OrdinalIgnoreCase)))
        {
            return this;
        }
        return Clone(value => value.BlockKeywords =
            BlockKeywords.Append(word).Take(MaxKeywords).ToList());
    }

    public DanmakuSettings Normalized()
    {
        var sources = (CustomSources ?? new List<DanmakuSource>())
            .Select(source => source?.Normalized())
            .Where(source => source is not null)
            .Select(source => source!)
            .GroupBy(source => source.Url, StringComparer.Ordinal)
            .Select(group => group.First())
            .Take(MaxSources)
            .ToList();
        var history = (SearchHistory ?? new List<DanmakuHistoryEntry>())
            .Select(entry => entry?.Normalized())
            .Where(entry => entry is not null)
            .Select(entry => entry!)
            .GroupBy(entry => entry.QueryKey, StringComparer.Ordinal)
            .Select(group => group.First())
            .Take(MaxHistory)
            .ToList();
        var keywords = (BlockKeywords ?? new List<string>())
            .Select(word =>
            {
                var clean = (word ?? "").Trim();
                return clean.Length > MaxKeywordLength ? clean[..MaxKeywordLength] : clean;
            })
            .Where(word => word.Length > 0)
            .GroupBy(word => word.ToLowerInvariant(), StringComparer.Ordinal)
            .Select(group => group.First())
            .Take(MaxKeywords)
            .ToList();
        var sourceUrl = (SourceUrl ?? "").Trim().TrimEnd('/');
        return new DanmakuSettings
        {
            Enabled = Enabled,
            AreaPercent = Math.Clamp(AreaPercent, MinArea, MaxArea),
            FontPercent = Math.Clamp(FontPercent, MinFont, MaxFont),
            SpeedPercent = Math.Clamp(SpeedPercent, MinSpeed, MaxSpeed),
            OpacityPercent = Math.Clamp(OpacityPercent, MinOpacity, MaxOpacity),
            StrokeWidth = Math.Clamp(StrokeWidth, MinStroke, MaxStroke),
            LineSpacingPercent = Math.Clamp(LineSpacingPercent, MinLineSpacing, MaxLineSpacing),
            DelaySeconds = Math.Clamp(DelaySeconds, MinDelay, MaxDelay),
            Lanes = Math.Clamp(Lanes, 0, MaxLanes),
            Font = Font,
            ShowFloating = ShowFloating,
            ShowTop = ShowTop,
            ShowBottom = ShowBottom,
            Convert = Convert,
            FixedToScroll = FixedToScroll,
            MergeDuplicates = MergeDuplicates,
            SkipShortVideos = SkipShortVideos,
            MatchYear = MatchYear,
            SaveHistory = SaveHistory,
            SearchHistory = history,
            CustomSources = sources,
            SourceUrl = sourceUrl.Length == 0 ? DanmakuSource.BuiltInUrl : sourceUrl,
            BlockKeywords = keywords,
        };
    }

    public DanmakuSettings Clone(Action<DanmakuSettings>? mutate = null)
    {
        var copy = new DanmakuSettings
        {
            Enabled = Enabled,
            AreaPercent = AreaPercent,
            FontPercent = FontPercent,
            SpeedPercent = SpeedPercent,
            OpacityPercent = OpacityPercent,
            StrokeWidth = StrokeWidth,
            LineSpacingPercent = LineSpacingPercent,
            DelaySeconds = DelaySeconds,
            Lanes = Lanes,
            Font = Font,
            ShowFloating = ShowFloating,
            ShowTop = ShowTop,
            ShowBottom = ShowBottom,
            Convert = Convert,
            FixedToScroll = FixedToScroll,
            MergeDuplicates = MergeDuplicates,
            SkipShortVideos = SkipShortVideos,
            MatchYear = MatchYear,
            SaveHistory = SaveHistory,
            SearchHistory = SearchHistory.ToList(),
            CustomSources = CustomSources.ToList(),
            SourceUrl = SourceUrl,
            BlockKeywords = BlockKeywords.ToList(),
        };
        mutate?.Invoke(copy);
        return copy;
    }

    /// <summary>
    /// 存盘副本：自定义源地址与当前源地址过一遍 <paramref name="seal"/>
    /// （AppSettings 里是 DPAPI），其余字段原样。自定义源地址常带 token
    /// （自建 LogVar danmu_api），不能明文落盘；内存里的对象不受影响。
    /// </summary>
    public DanmakuSettings SealedUrls(Func<string, string> seal) => Clone(value =>
    {
        value.CustomSources = CustomSources
            .Select(source => source with { Url = seal(source.Url) })
            .ToList();
        value.SourceUrl = seal(SourceUrl);
    });

    /// <summary>
    /// 读盘还原：带密封前缀的地址用 <paramref name="unseal"/> 解开；
    /// 老配置里的明文地址原样保留，下次保存时才转成密文（与其余凭据同口径）。
    /// </summary>
    public DanmakuSettings UnsealedUrls(Func<string, string> unseal) => Clone(value =>
    {
        value.CustomSources = CustomSources
            .Select(source => source with { Url = unseal(source.Url) })
            .ToList();
        value.SourceUrl = unseal(SourceUrl);
    });
}

/// <summary>一次弹幕请求的鉴权凭据；空串表示不带签名头。</summary>
public readonly record struct DanmakuCredentials(string AppId, string AppSecret);

/// <summary>
/// 按「当前生效的源」决定是否需要内置凭据。
///
/// 自定义源（如自建 LogVar danmu_api）自带地址 token，不依赖内置 AppId / Secret；
/// 即使构建里有内置凭据也不混用。选中的自定义源被停用 / 删除时
/// <see cref="DanmakuSettings.ActiveSourceUrl"/> 会回落到内置源，这里按回落值判断。
/// </summary>
public static class DanmakuAccessPolicy
{
    public static DanmakuCredentials? Resolve(DanmakuSettings settings, string appId,
                                               string appSecret)
    {
        if (settings.ActiveSourceUrl != DanmakuSource.BuiltInUrl)
        {
            return new DanmakuCredentials("", "");
        }

        return string.IsNullOrWhiteSpace(appId) || string.IsNullOrWhiteSpace(appSecret)
            ? null
            : new DanmakuCredentials(appId, appSecret);
    }
}
