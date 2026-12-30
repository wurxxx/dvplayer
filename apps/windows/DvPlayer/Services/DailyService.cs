using System.IO;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using System.Text.RegularExpressions;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace DvPlayer.Services;

/// <summary>
/// 每日推荐：TMDB / 豆瓣热门 → 匹配本地媒体源 → 媒体源里没有的推到 MoviePilot。
///
/// 抓取按天缓存到 <c>daily.json</c>，打开应用时当天已有缓存就不再请求。
/// 匹配用共享核心的聚合搜索，和搜索页同一条路。
/// </summary>
public static class DailyService
{
    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(25) };

    /// <summary>按代理地址缓存的 TMDB 客户端；没填代理就用默认的 Http。</summary>
    private static readonly Dictionary<string, HttpClient> TmdbClients = new();
    private static readonly object TmdbGate = new();

    private static HttpClient TmdbClient()
    {
        var raw = AppServices.Instance.Settings.TmdbProxy?.Trim() ?? "";
        if (raw.Length == 0)
        {
            return Http;
        }

        lock (TmdbGate)
        {
            if (TmdbClients.TryGetValue(raw, out var cached))
            {
                return cached;
            }

            try
            {
                var address = raw.Contains("://", StringComparison.Ordinal) ? raw : "http://" + raw;
                var handler = new HttpClientHandler
                {
                    Proxy = new System.Net.WebProxy(new Uri(address)),
                    UseProxy = true,
                };
                var client = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(25) };
                TmdbClients[raw] = client;
                return client;
            }
            catch (UriFormatException)
            {
                // 代理写得不像地址：这张请求直连，别让推荐页崩掉。
                Trace.Write("tmdb proxy invalid " + raw);
                return Http;
            }
        }
    }

    private static readonly JsonSerializerOptions Json = new()
    {
        WriteIndented = true,
        PropertyNameCaseInsensitive = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
    };

    /// <summary>当前这一天的数据（先读缓存，没有就是 null）。</summary>
    public static DailyFeed? Feed { get; private set; }

    public static bool Loading { get; private set; }
    public static bool Matching { get; private set; }
    public static string? Error { get; private set; }

    /// <summary>数据 / 状态变了：页面重画。可能在后台线程触发，订阅方自己切 UI 线程。</summary>
    public static event Action? Changed;

    public static string Today => DateTime.Now.ToString("yyyy-MM-dd");

    /// <summary>已经完整匹配过一轮的数据签名：切回页面不重复搜同一批条目。</summary>
    private static string _matchSignature = "";

    public static IReadOnlyList<DailyItem> Items =>
        Feed?.Items ?? (IReadOnlyList<DailyItem>)Array.Empty<DailyItem>();

    private static string CachePath
    {
        get
        {
            var directory = Path.GetDirectoryName(AppSettings.FilePath) ?? ".";
            return Path.Combine(directory, "daily.json");
        }
    }

    /// <summary>缓存格式版本：低于它的缓存没有分栏，启动时丢掉重抓。</summary>
    public const int CacheVersion = 1;

    static DailyService()
    {
        var cached = LoadCache();
        Feed = cached is { Version: >= CacheVersion } ? cached : null;
    }

    // MARK: - 刷新

    /// <summary>当天已有缓存就只补匹配；否则抓一次（打开应用时调用）。</summary>
    public static async Task RefreshIfNeededAsync()
    {
        if (Feed is { } feed && feed.Date == Today && feed.Items.Count > 0)
        {
            _ = LoadPostersAsync();
            if (AppServices.Instance.Core is not null
                && SignatureOf(feed) != _matchSignature)
            {
                await MatchAllAsync();
            }
            return;
        }

        await RefreshAsync(force: false);
    }

    public static async Task RefreshAsync(bool force)
    {
        if (Loading)
        {
            return;
        }

        if (!force && Feed is { } existing && existing.Date == Today && existing.Items.Count > 0)
        {
            return;
        }

        Loading = true;
        Error = null;
        lock (ImageGate)
        {
            FailedImages.Clear();
        }
        Changed?.Invoke();

        try
        {
            var settings = AppServices.Instance.Settings;
            var apiKey = settings.TmdbApiKey?.Trim() ?? "";

            // 八路并发，同 mac / 手机端「发现」页：TMDB 趋势 / 即将上映 / 动漫 / 番剧，
            // 豆瓣 电影 / 剧集 / 动漫 / 番剧。每路自己吞异常，一路失败不拖累别的。
            var trendTask = LoadTmdbRouteAsync(apiKey, "趋势", () => LoadTmdbTrendingAsync(apiKey));
            var upcomingTask = LoadTmdbRouteAsync(apiKey, "即将上映", () => LoadTmdbUpcomingAsync(apiKey));
            var animeTask = LoadTmdbRouteAsync(apiKey, "动漫", () => LoadTmdbGenreAsync("movie", apiKey));
            var bangumiTask = LoadTmdbRouteAsync(apiKey, "番剧", () => LoadTmdbGenreAsync("tv", apiKey));
            var dbMovieTask = LoadDoubanRouteAsync("电影", () => LoadDoubanTypeAsync("movie"));
            var dbTvTask = LoadDoubanRouteAsync("剧集", () => LoadDoubanTypeAsync("tv"));
            var dbAnimeTask = LoadDoubanRouteAsync("动漫", () => LoadDoubanTypeAsync("movie", "动画"));
            var dbBgmTask = LoadDoubanRouteAsync("番剧", () => LoadDoubanTypeAsync("tv", "动画"));

            var trend = await trendTask;
            var upcoming = await upcomingTask;
            var anime = await animeTask;
            var bangumi = await bangumiTask;
            var dbMovie = await dbMovieTask;
            var dbTv = await dbTvTask;
            var dbAnime = await dbAnimeTask;
            var dbBgm = await dbBgmTask;

            // 每路打上栏目标签，再合并成一份列表：按归一化标题全局去重（TMDB 在前），
            // 栏目标签累加——同一部片可以同时出现在「热门剧集」和「番剧」里。
            var tagged = new List<(DailyItem Item, string Section)>();
            tagged.AddRange(trend.Items.Select(item => (item, item.IsSeries ? "hotTv" : "hotMovie")));
            tagged.AddRange(upcoming.Items.Select(item => (item, "upcoming")));
            tagged.AddRange(anime.Items.Select(item => (item, "anime")));
            tagged.AddRange(bangumi.Items.Select(item => (item, "bangumi")));
            tagged.AddRange(dbMovie.Items.Select(item => (item, "hotMovie")));
            tagged.AddRange(dbTv.Items.Select(item => (item, "hotTv")));
            tagged.AddRange(dbAnime.Items.Select(item => (item, "anime")));
            tagged.AddRange(dbBgm.Items.Select(item => (item, "bangumi")));

            // 豆瓣路失败（含风控冷却）：上一份豆瓣数据不清空，放回对应分栏；
            // 抓取成功才整栏覆盖。否则当天缓存被空结果冲掉，同日再进命中缓存
            // 不重试，豆瓣数据要等到次日才回来。
            var keptStaleDouban = false;
            var staleRoutes = new[]
            {
                (Route: dbMovie, Section: "hotMovie"),
                (Route: dbTv, Section: "hotTv"),
                (Route: dbAnime, Section: "anime"),
                (Route: dbBgm, Section: "bangumi"),
            };
            foreach (var (route, section) in staleRoutes)
            {
                if (route.Error is null)
                {
                    continue;
                }

                var stale = (Feed?.Items ?? new List<DailyItem>())
                    .Where(item => item.Id.StartsWith("douban:", StringComparison.Ordinal)
                                   && item.Sections.Contains(section))
                    .ToList();
                if (stale.Count == 0)
                {
                    continue;
                }

                keptStaleDouban = true;
                foreach (var item in stale)
                {
                    tagged.Add((item, section));
                }
            }

            // 重新抓取保留上次的匹配 / 订阅状态：同一条片不用再匹配一遍，
            // 已订阅的也不会因为刷新变回「可订阅」。
            var previous = new Dictionary<string, DailyItem>();
            foreach (var old in Feed?.Items ?? new List<DailyItem>())
            {
                previous[old.MatchKey] = old;
            }

            var merged = new List<DailyItem>();
            var byKey = new Dictionary<string, int>();
            foreach (var (item, section) in tagged)
            {
                if (byKey.TryGetValue(item.MatchKey, out var index))
                {
                    if (!merged[index].Sections.Contains(section))
                    {
                        merged[index].Sections.Add(section);
                    }

                    continue;
                }

                item.Sections = new List<string> { section };
                if (previous.TryGetValue(item.MatchKey, out var old))
                {
                    item.MatchedItemId = old.MatchedItemId;
                    item.MatchedTitle = old.MatchedTitle;
                    item.Subscribed = old.Subscribed;
                }

                byKey[item.MatchKey] = merged.Count;
                merged.Add(item);
            }

            var tmdbErrors = new[] { trend.Error, upcoming.Error, anime.Error, bangumi.Error }
                .Where(error => error is not null)
                .Select(error => error!)
                .ToList();
            // 四路 TMDB 失败通常是同一件事（连不上），别在页头铺四行 IP / 端口。
            string? tmdbError = tmdbErrors.Count == 4
                ? "TMDB：连不上（4 路），检查网络 / 代理 / Key"
                : tmdbErrors.Count == 0 ? null : string.Join("；", tmdbErrors);
            var doubanErrors = new[] { dbMovie.Error, dbTv.Error, dbAnime.Error, dbBgm.Error }
                .Where(error => error is not null)
                .Select(error => error!)
                .ToList();
            // 豆瓣四路失败同理合并：风控一般整个封，同类错误只说一次，不连排四行。
            string? doubanError = DailyDouban.CompactErrors(doubanErrors);
            if (keptStaleDouban)
            {
                // 沿用了上一份豆瓣数据：标注一句，别让用户以为这就是最新榜单。
                const string note = "豆瓣沿用上次数据，可能过期";
                doubanError = doubanError is null ? note : doubanError + "；" + note;
            }

            Feed = new DailyFeed
            {
                Date = Today,
                FetchedAt = DateTime.Now,
                Items = merged,
                TmdbError = tmdbError,
                DoubanError = doubanError,
                Version = CacheVersion,
            };

            var doubanCount = dbMovie.Items.Count + dbTv.Items.Count
                              + dbAnime.Items.Count + dbBgm.Items.Count;
            Error = merged.Count == 0
                ? tmdbError ?? doubanError ?? "没有取到热门资源"
                : apiKey.Length > 0 && tmdbError is not null && doubanCount == 0
                    ? tmdbError
                    : null;

            _matchSignature = "";
            SaveCache();
        }
        catch (Exception ex)
        {
            Error = "获取推荐失败：" + ex.Message;
        }
        finally
        {
            Loading = false;
            Changed?.Invoke();
        }

        await MatchAllAsync();

        // 海报在后台一张张补：先让网格出来，别等全部下载完。
        _ = LoadPostersAsync();
    }

    /// <summary>TMDB 一路抓取：Key 没填时静默跳过，失败只记文案不抛异常。</summary>
    private static async Task<(List<DailyItem> Items, string? Error)> LoadTmdbRouteAsync(
        string apiKey, string label, Func<Task<(List<DailyItem> Items, string? Error)>> load)
    {
        if (string.IsNullOrWhiteSpace(apiKey))
        {
            return (new List<DailyItem>(), null);
        }

        var (items, error) = await load();
        return error is null ? (items, null) : (items, "TMDB " + label + "：" + error);
    }

    private static Task<(List<DailyItem> Items, string? Error)> LoadTmdbTrendingAsync(string apiKey) =>
        LoadTmdbListAsync(apiKey, "trending/all/day", "", null);

    /// <summary>即将上映：同 mac / 手机端「即将上映」栏。</summary>
    private static Task<(List<DailyItem> Items, string? Error)> LoadTmdbUpcomingAsync(string apiKey) =>
        LoadTmdbListAsync(apiKey, "movie/upcoming", "", "movie");

    /// <summary>按风格（16 = 动画）发现：动漫 / 番剧按风格拆，同 mac / 手机端。</summary>
    private static Task<(List<DailyItem> Items, string? Error)> LoadTmdbGenreAsync(string type, string apiKey) =>
        LoadTmdbListAsync(apiKey, "discover/" + type, "&with_genres=16&sort_by=popularity.desc", type);

    private static async Task<(List<DailyItem> Items, string? Error)> LoadTmdbListAsync(
        string apiKey, string path, string extraQuery, string? kindOverride)
    {
        try
        {
            var url = "https://api.themoviedb.org/3/" + path
                      + "?api_key=" + Uri.EscapeDataString(apiKey) + "&language=zh-CN" + extraQuery;
            // TMDB 走外网，超时给短一点：不通时别让豆瓣的数据跟着等 25 秒。
            using var document = await GetJsonAsync(url, timeoutSeconds: 10, client: TmdbClient());
            var root = document.RootElement;

            if (!root.TryGetProperty("results", out var results) || results.ValueKind != JsonValueKind.Array)
            {
                return (new List<DailyItem>(), "返回格式不对");
            }

            var items = new List<DailyItem>();
            foreach (var result in results.EnumerateArray())
            {
                var mediaType = kindOverride
                                ?? (result.TryGetProperty("media_type", out var type) ? type.GetString() : null);
                if (mediaType is not ("movie" or "tv"))
                {
                    continue;
                }

                var title = FirstString(result, "title", "name", "original_title", "original_name");
                if (string.IsNullOrWhiteSpace(title)
                    || !result.TryGetProperty("id", out var idValue)
                    || !idValue.TryGetInt32(out var tmdbId))
                {
                    continue;
                }

                var date = FirstString(result, "release_date", "first_air_date");
                int? year = date.Length >= 4 && int.TryParse(date[..4], out var parsedYear)
                    ? parsedYear
                    : null;

                var posterPath = result.TryGetProperty("poster_path", out var poster)
                                 && poster.ValueKind == JsonValueKind.String
                    ? poster.GetString()
                    : null;
                var backdropPath = result.TryGetProperty("backdrop_path", out var backdrop)
                                   && backdrop.ValueKind == JsonValueKind.String
                    ? backdrop.GetString()
                    : null;

                items.Add(new DailyItem
                {
                    Id = $"tmdb:{mediaType}:{tmdbId}",
                    Title = title.Trim(),
                    Year = year,
                    Kind = mediaType,
                    Rating = result.TryGetProperty("vote_average", out var vote)
                              && vote.TryGetDouble(out var score) ? score : null,
                    PosterUrl = posterPath is { Length: > 0 }
                        ? "https://image.tmdb.org/t/p/w500" + posterPath
                        : null,
                    BackdropUrl = backdropPath is { Length: > 0 }
                        ? "https://image.tmdb.org/t/p/w1280" + backdropPath
                        : null,
                    Overview = result.TryGetProperty("overview", out var overview)
                        ? overview.GetString()
                        : null,
                    TmdbId = tmdbId,
                    Trend = "TMDB",
                });
            }

            return (items, null);
        }
        catch (Exception ex)
        {
            return (new List<DailyItem>(), ex.Message);
        }
    }

    /// <summary>
    /// 豆瓣一路抓取：冷却期内不发请求（按失败处理，页面沿用上一份数据）；
    /// 403 / 418 进入冷却；成功则清除冷却。失败只记文案不抛异常。
    /// </summary>
    private static async Task<(List<DailyItem> Items, string? Error)> LoadDoubanRouteAsync(
        string label, Func<Task<List<DailyItem>>> load)
    {
        if (DailyDouban.CoolingDown(label))
        {
            return (new List<DailyItem>(), "风控冷却中，稍后再试");
        }

        try
        {
            var items = await load();
            DailyDouban.Reset(label);
            return (items, null);
        }
        catch (Exception ex)
        {
            if (ex is DailyHttpException { Code: 403 or 418 })
            {
                DailyDouban.Block(label);
            }
            return (new List<DailyItem>(), DailyDouban.ErrorText(ex));
        }
    }

    private static async Task<List<DailyItem>> LoadDoubanTypeAsync(string type, string tag = "热门")
    {
        var url = "https://movie.douban.com/j/search_subjects"
                  + "?type=" + type
                  + "&tag=" + Uri.EscapeDataString(tag)
                  + "&page_limit=30&page_start=0";

        using var document = await GetJsonAsync(url, "https://movie.douban.com/");
        if (!document.RootElement.TryGetProperty("subjects", out var subjects)
            || subjects.ValueKind != JsonValueKind.Array)
        {
            throw new InvalidOperationException("返回格式不对");
        }

        var items = new List<DailyItem>();
        foreach (var subject in subjects.EnumerateArray())
        {
            var doubanId = subject.TryGetProperty("id", out var id) ? id.GetString() : null;
            var title = subject.TryGetProperty("title", out var titleValue)
                ? titleValue.GetString()?.Trim()
                : null;
            if (string.IsNullOrEmpty(doubanId) || string.IsNullOrEmpty(title))
            {
                continue;
            }

            // 剧集接口的 episodes_info 是「更新至 16 集」，非空基本就是剧。
            var episodes = subject.TryGetProperty("episodes_info", out var episodesValue)
                ? episodesValue.GetString()
                : null;
            var isTv = type == "tv" || !string.IsNullOrWhiteSpace(episodes);

            double? rating = null;
            if (subject.TryGetProperty("rate", out var rate)
                && double.TryParse(rate.GetString(), out var parsedRate)
                && parsedRate > 0)
            {
                rating = parsedRate;
            }

            items.Add(new DailyItem
            {
                Id = $"douban:{(isTv ? "tv" : "movie")}:{doubanId}",
                Title = title,
                Kind = isTv ? "tv" : "movie",
                Rating = rating,
                PosterUrl = subject.TryGetProperty("cover", out var cover) ? cover.GetString() : null,
                Trend = "豆瓣",
                Link = subject.TryGetProperty("url", out var link) ? link.GetString() : null,
            });
        }

        return items;
    }

    // MARK: - 匹配媒体源

    public static async Task MatchAllAsync()
    {
        if (Matching || Feed is not { } feed)
        {
            return;
        }

        var core = AppServices.Instance.Core;
        if (core is null)
        {
            return;
        }

        var signature = SignatureOf(feed);
        if (signature == _matchSignature)
        {
            return;
        }

        // 源被删 / 重建后，缓存里指向旧源的 id 要先清掉，否则下面的循环会
        // 因为「已经有匹配」直接跳过，坏 id 永远留着。
        if (LiveSourceIds() is { } liveIds)
        {
            DropStaleMatches(feed, liveIds);
        }

        Matching = true;
        Changed?.Invoke();

        try
        {
            foreach (var item in feed.Items.ToList())
            {
                if (item.MatchedItemId is not null || item.Subscribed)
                {
                    continue;
                }

                var hit = await MatchAsync(item, core);
                if (hit is not null)
                {
                    item.SetMatched(hit.Id, hit.Title);
                    // 逐条发布：海报下面一个个亮起「在库」，不用等全部匹配完。
                    Changed?.Invoke();
                }
            }
        }
        finally
        {
            Matching = false;
            _matchSignature = signature;
            SaveCache();
            Changed?.Invoke();
        }
    }

    /// <summary>
    /// 需要重跑的判断依据：条目集合 + 当前可用的源。
    /// 只比条目 id 的话，删源 / 重建源之后匹配结果会一直停在旧 id 上不重算。
    /// </summary>
    private static string SignatureOf(DailyFeed feed) =>
        string.Join(",", feed.Items.Select(item => item.Id))
        + "|"
        + string.Join(",", (LiveSourceIds() ?? Array.Empty<string>()).OrderBy(id => id, StringComparer.Ordinal));

    private static async Task<MediaItemDto?> MatchAsync(DailyItem item, MediaCore core)
    {
        var key = Normalize(item.Title);
        if (key.Length == 0)
        {
            return null;
        }

        var result = await Task.Run(() => core.Search(item.Title));
        if (!result.Ok || result.Data is null)
        {
            return null;
        }

        var wantsSeries = item.IsSeries;
        var pool = result.Data.Items.Where(candidate =>
            !AppServices.Instance.IsPrivateSource(candidate.SourceId)).Where(candidate =>
        {
            var kind = candidate.Kind.ToLowerInvariant();
            return wantsSeries
                ? kind is "series" or "tv" or "folder"
                : kind is "movie" or "folder";
        }).ToList();

        var exact = pool.Where(candidate => Normalize(candidate.Title) == key).ToList();
        if (item.Year is { } year)
        {
            var sameYear = exact.FirstOrDefault(candidate => candidate.Year is { } other
                                                             && Math.Abs(other - year) <= 1);
            if (sameYear is not null)
            {
                return sameYear;
            }
        }

        // 只认归一化后完全同名。互相包含会把「八仙」匹配到「八仙饭店」，
        // 点进详情就变成另一部片；没匹配上就老实显示「可订阅」。
        return exact.FirstOrDefault();
    }

    /// <summary>
    /// 上次缓存里留下的错配：清掉，重跑匹配。
    /// 两类都要清：标题归一化后不同名（互相包含的模糊命中），
    /// 以及 id 前缀指向已删掉的媒体源（重建源会换 id，旧 id 查不到）。
    /// </summary>
    private static bool DropStaleMatches(DailyFeed feed, IReadOnlyList<string> liveSourceIds)
    {
        var dropped = false;
        foreach (var item in feed.Items)
        {
            if (item.MatchedItemId is null) continue;

            var own = Normalize(item.Title);
            var matched = Normalize(item.MatchedTitle ?? "");
            var fuzzy = own.Length > 0 && matched.Length > 0 && own != matched;
            var orphan = !HasLiveSource(item.MatchedItemId, liveSourceIds);

            if (fuzzy || orphan)
            {
                item.MatchedItemId = null;
                item.MatchedTitle = null;
                dropped = true;
            }
        }
        return dropped;
    }

    /// <summary>
    /// 媒体项 id 形如 <c>src-xxxx:12345</c>，冒号前是源 id。
    /// 没有冒号（理论上不该出现）时按可用处理，别误删用户数据。
    /// </summary>
    private static bool HasLiveSource(string itemId, IReadOnlyList<string> liveSourceIds)
    {
        var colon = itemId.IndexOf(':');
        if (colon <= 0)
        {
            return true;
        }

        var sourceId = itemId[..colon];
        return liveSourceIds.Contains(sourceId);
    }

    /// <summary>当前配置里的源 id；静默失败时返回 null，表示「无法判断」，别清。</summary>
    private static IReadOnlyList<string>? LiveSourceIds()
    {
        try
        {
            return AppServices.Instance.NormalSources.Select(s => s.Id).ToList();
        }
        catch (Exception)
        {
            return null;
        }
    }

    // MARK: - 订阅

    public static async Task<string> SubscribeAsync(DailyItem item)
    {
        var settings = AppServices.Instance.Settings;
        var baseUrl = settings.MoviePilotUrl?.Trim() ?? "";
        var token = settings.MoviePilotToken?.Trim() ?? "";
        if (baseUrl.Length == 0 || token.Length == 0)
        {
            return "先在设置里填 MoviePilot 地址和 API Token";
        }

        if (!baseUrl.StartsWith("http", StringComparison.OrdinalIgnoreCase))
        {
            baseUrl = "https://" + baseUrl;
        }

        baseUrl = baseUrl.TrimEnd('/');

        try
        {
            var url = baseUrl + "/api/v1/subscribe/?apikey=" + Uri.EscapeDataString(token);
            // MoviePilot 的 v1 接口只认 `?apikey=`（API Token）。
            // 不要同时带 Authorization: Bearer：那会被当成登录令牌校验，反而 403。
            using var request = new HttpRequestMessage(HttpMethod.Post, url);

            var body = new Dictionary<string, object?>
            {
                ["name"] = item.Title,
                ["type"] = item.IsSeries ? "电视剧" : "电影",
                ["season"] = 0,
            };
            if (item.Year is { } year)
            {
                body["year"] = year.ToString();
            }

            if (item.TmdbId is { } tmdbId)
            {
                body["tmdbid"] = tmdbId;
            }

            // 豆瓣条目带上豆瓣 id：没填 TMDB Key 时 MoviePilot 也能按豆瓣识别。
            if (item.Id.StartsWith("douban:", StringComparison.Ordinal))
            {
                var doubanId = item.Id.Split(':').LastOrDefault();
                if (!string.IsNullOrEmpty(doubanId))
                {
                    body["doubanid"] = doubanId;
                }
            }

            request.Content = new StringContent(
                JsonSerializer.Serialize(body), Encoding.UTF8, "application/json");

            using var response = await Http.SendAsync(request);
            var text = await response.Content.ReadAsStringAsync();
            var message = ReadMessage(text);

            if (!response.IsSuccessStatusCode)
            {
                var code = (int)response.StatusCode;
                return code is 401 or 403
                    ? "订阅失败：MoviePilot 认证失败，检查 API Token"
                    : $"订阅失败：HTTP {code} {message}";
            }

            // HTTP 200 也可能是业务失败（例如识别不到媒体），不能当成订阅成功。
            if (IsExplicitFailure(text))
            {
                var hint = item.TmdbId is null && message.Contains("未识别", StringComparison.Ordinal)
                    ? "（豆瓣条目没有 TMDB id；填上 TMDB API Key 后用 TMDB 的条目订阅）"
                    : "";
                return "订阅失败：" + (message.Length > 0
                    ? message + hint
                    : "MoviePilot 拒绝了这次订阅");
            }

            item.Subscribed = true;
            item.RaiseState();
            SaveCache();
            Changed?.Invoke();

            return message.Length > 0 ? "MoviePilot：" + message : "已推送到 MoviePilot";
        }
        catch (Exception ex)
        {
            return "订阅失败：" + ex.Message;
        }
    }

    /// <summary>设置页的连通性自检：只发一个只读请求。</summary>
    public static async Task<string> CheckPilotAsync(string rawBase, string rawToken)
    {
        var baseUrl = rawBase.Trim();
        var token = rawToken.Trim();
        if (baseUrl.Length == 0 || token.Length == 0)
        {
            throw new InvalidOperationException("先填地址和 API Token");
        }

        if (!baseUrl.StartsWith("http", StringComparison.OrdinalIgnoreCase))
        {
            baseUrl = "https://" + baseUrl;
        }

        baseUrl = baseUrl.TrimEnd('/');

        // 用订阅列表做只读探活：既确认地址可达，也验证 API Token。
        using var request = new HttpRequestMessage(
            HttpMethod.Get,
            baseUrl + "/api/v1/subscribe/?apikey=" + Uri.EscapeDataString(token));

        using var response = await Http.SendAsync(request);

        if (response.IsSuccessStatusCode)
        {
            return "连接正常，API Token 有效";
        }

        return (int)response.StatusCode switch
        {
            401 or 403 => throw new InvalidOperationException("认证失败：检查 API Token"),
            404 => "地址能连上（订阅接口未找到，可能是很老的版本）",
            var code => throw new InvalidOperationException($"HTTP {code}"),
        };
    }

    private static bool IsExplicitFailure(string text)
    {
        try
        {
            using var document = JsonDocument.Parse(text);
            return document.RootElement.TryGetProperty("success", out var success)
                   && success.ValueKind == JsonValueKind.False;
        }
        catch (JsonException)
        {
            return false;
        }
    }

    private static string ReadMessage(string text)
    {
        try
        {
            using var document = JsonDocument.Parse(text);
            var root = document.RootElement;
            foreach (var key in new[] { "message", "detail" })
            {
                if (root.TryGetProperty(key, out var value)
                    && value.ValueKind == JsonValueKind.String)
                {
                    return value.GetString() ?? "";
                }
            }
        }
        catch (JsonException)
        {
            // 不是 JSON：原样截一段给用户看。
        }

        return text.Length > 120 ? text[..120] : text;
    }

    // MARK: - 条目详情

    private static readonly Dictionary<string, DailyDetailInfo> DetailCache = new();
    private static readonly object DetailGate = new();

    /// <summary>
    /// 拉一条推荐条目的资料。豆瓣走 rexxar 接口，TMDB 走详情接口；
    /// 拿不到时至少把列表里已有的信息填上，详情页不会空着。
    /// </summary>
    public static async Task<(DailyDetailInfo Info, string? Error)> LoadDetailAsync(DailyItem item)
    {
        lock (DetailGate)
        {
            if (DetailCache.TryGetValue(item.Id, out var cached))
            {
                return (cached, null);
            }
        }

        try
        {
            var info = item.Id.StartsWith("douban:", StringComparison.Ordinal)
                ? await LoadDoubanDetailAsync(item)
                : await LoadTmdbDetailAsync(item);
            lock (DetailGate)
            {
                DetailCache[item.Id] = info;
            }

            return (info, null);
        }
        catch (Exception ex)
        {
            return (BaseInfo(item), ex.Message);
        }
    }

    /// <summary>列表里已有的信息：详情接口失败时兜底。</summary>
    public static DailyDetailInfo BaseInfo(DailyItem item) => new()
    {
        Title = item.Title,
        Year = item.Year,
        IsSeries = item.IsSeries,
        Rating = item.Rating,
        Overview = item.Overview,
        PosterUrl = item.PosterUrl,
        DoubanUrl = item.Id.StartsWith("douban:", StringComparison.Ordinal) ? item.Link : null,
        TmdbUrl = item.TmdbId is { } tmdbId
            ? $"https://www.themoviedb.org/{(item.IsSeries ? "tv" : "movie")}/{tmdbId}"
            : null,
    };

    /// <summary>豆瓣移动端条目接口：和列表接口一样要带桌面 UA + Referer。</summary>
    private static async Task<DailyDetailInfo> LoadDoubanDetailAsync(DailyItem item)
    {
        var parts = item.Id.Split(':');
        if (parts.Length < 3)
        {
            throw new InvalidOperationException("豆瓣条目 id 不对");
        }

        var type = item.IsSeries ? "tv" : "movie";
        var id = parts[^1];
        var url = $"https://m.douban.com/rexxar/api/v2/{type}/{id}?ck=&for_mobile=1";
        using var document = await GetJsonAsync(url, "https://m.douban.com/", timeoutSeconds: 12);
        var root = document.RootElement;

        var info = BaseInfo(item);
        var title = FirstString(root, "title");
        info.Title = title.Length > 0 ? title : item.Title;
        info.OriginalTitle = NullIfEmpty(FirstString(root, "original_title"));
        info.Overview = NullIfEmpty(FirstString(root, "intro")) ?? info.Overview;

        if (root.TryGetProperty("year", out var year))
        {
            var text = year.ValueKind == JsonValueKind.String ? year.GetString() : year.ToString();
            if (text is { Length: >= 4 } && int.TryParse(text[..4], out var parsedYear))
            {
                info.Year = parsedYear;
            }
        }

        if (root.TryGetProperty("is_tv", out var isTv) && isTv.ValueKind is JsonValueKind.True or JsonValueKind.False)
        {
            info.IsSeries = isTv.GetBoolean();
        }

        if (root.TryGetProperty("rating", out var rating))
        {
            if (rating.TryGetProperty("value", out var value)
                && value.ValueKind == JsonValueKind.Number
                && value.TryGetDouble(out var score) && score > 0)
            {
                info.Rating = score;
            }

            if (rating.TryGetProperty("count", out var count)
                && count.ValueKind == JsonValueKind.Number
                && count.TryGetInt32(out var votes))
            {
                info.RatingCount = votes;
            }
        }

        info.Genres = Strings(root, "genres");
        info.Countries = Strings(root, "countries");
        var durations = Strings(root, "durations");
        info.Runtime = durations.Count > 0 ? string.Join(" / ", durations) : null;

        if (root.TryGetProperty("episodes_count", out var episodes)
            && episodes.ValueKind == JsonValueKind.Number
            && episodes.TryGetInt32(out var total) && total > 0)
        {
            info.Episodes = total;
        }

        info.Directors = Names(root, "directors");
        info.Cast = Names(root, "actors");
        info.PosterUrl = NullIfEmpty(FirstString(root, "cover_url")) ?? info.PosterUrl;
        info.DoubanUrl = NullIfEmpty(FirstString(root, "url")) ?? info.DoubanUrl;
        return info;
    }

    /// <summary>TMDB 详情：制片国家是英文名，够用；演职人员取前几位。</summary>
    private static async Task<DailyDetailInfo> LoadTmdbDetailAsync(DailyItem item)
    {
        if (item.TmdbId is not { } tmdbId)
        {
            return BaseInfo(item);
        }

        var apiKey = AppServices.Instance.Settings.TmdbApiKey?.Trim() ?? "";
        if (apiKey.Length == 0)
        {
            return BaseInfo(item);
        }

        var media = item.IsSeries ? "tv" : "movie";
        var url = $"https://api.themoviedb.org/3/{media}/{tmdbId}"
                  + "?api_key=" + Uri.EscapeDataString(apiKey)
                  + "&language=zh-CN&append_to_response=credits,external_ids";
        using var document = await GetJsonAsync(url, timeoutSeconds: 12, client: TmdbClient());
        var root = document.RootElement;

        var info = BaseInfo(item);
        var title = FirstString(root, "title", "name");
        info.Title = title.Length > 0 ? title : item.Title;
        info.OriginalTitle = NullIfEmpty(FirstString(root, "original_title", "original_name"));
        info.Overview = NullIfEmpty(FirstString(root, "overview")) ?? info.Overview;

        var date = FirstString(root, "release_date", "first_air_date");
        if (date.Length >= 4 && int.TryParse(date[..4], out var year))
        {
            info.Year = year;
        }

        if (root.TryGetProperty("vote_average", out var vote)
            && vote.ValueKind == JsonValueKind.Number
            && vote.TryGetDouble(out var score) && score > 0)
        {
            info.Rating = score;
        }

        if (root.TryGetProperty("vote_count", out var count)
            && count.ValueKind == JsonValueKind.Number
            && count.TryGetInt32(out var votes))
        {
            info.RatingCount = votes;
        }

        info.Genres = Names(root, "genres");
        info.Countries = Names(root, "production_countries");

        if (item.IsSeries)
        {
            if (root.TryGetProperty("episode_run_time", out var runTime)
                && runTime.ValueKind == JsonValueKind.Array)
            {
                foreach (var entry in runTime.EnumerateArray())
                {
                    if (entry.ValueKind == JsonValueKind.Number
                        && entry.TryGetInt32(out var minutes) && minutes > 0)
                    {
                        info.Runtime = $"{minutes} 分钟/集";
                        break;
                    }
                }
            }

            if (root.TryGetProperty("number_of_episodes", out var episodes)
                && episodes.ValueKind == JsonValueKind.Number
                && episodes.TryGetInt32(out var total) && total > 0)
            {
                info.Episodes = total;
            }
        }
        else if (root.TryGetProperty("runtime", out var runtime)
                 && runtime.ValueKind == JsonValueKind.Number
                 && runtime.TryGetInt32(out var minutes) && minutes > 0)
        {
            info.Runtime = $"{minutes} 分钟";
        }

        if (root.TryGetProperty("credits", out var credits))
        {
            info.Cast = Names(credits, "cast").Take(10).ToList();
            if (credits.TryGetProperty("crew", out var crew) && crew.ValueKind == JsonValueKind.Array)
            {
                info.Directors = crew.EnumerateArray()
                    .Where(member => member.TryGetProperty("job", out var job)
                                     && job.ValueKind == JsonValueKind.String
                                     && job.GetString() == "Director")
                    .Select(member => member.TryGetProperty("name", out var name)
                                      && name.ValueKind == JsonValueKind.String
                        ? name.GetString() ?? ""
                        : "")
                    .Where(name => name.Length > 0)
                    .Take(4)
                    .ToList();
            }
        }

        if (root.TryGetProperty("external_ids", out var external)
            && external.TryGetProperty("imdb_id", out var imdb)
            && imdb.ValueKind == JsonValueKind.String
            && imdb.GetString() is { Length: > 0 } imdbId)
        {
            info.ImdbUrl = "https://www.imdb.com/title/" + imdbId + "/";
        }

        var posterPath = FirstString(root, "poster_path");
        if (posterPath.Length > 0)
        {
            info.PosterUrl = "https://image.tmdb.org/t/p/w500" + posterPath;
        }

        var backdropPath = FirstString(root, "backdrop_path");
        if (backdropPath.Length > 0)
        {
            info.BackdropUrl = "https://image.tmdb.org/t/p/w1280" + backdropPath;
        }

        return info;
    }

    private static string? NullIfEmpty(string text) => string.IsNullOrWhiteSpace(text) ? null : text;

    /// <summary>`["剧情", "爱情"]` 这种字符串数组。</summary>
    private static List<string> Strings(JsonElement parent, string key)
    {
        if (!parent.TryGetProperty(key, out var value) || value.ValueKind != JsonValueKind.Array)
        {
            return new List<string>();
        }

        return value.EnumerateArray()
            .Where(entry => entry.ValueKind == JsonValueKind.String)
            .Select(entry => entry.GetString()?.Trim() ?? "")
            .Where(text => text.Length > 0)
            .ToList();
    }

    /// <summary>`[{"name": "…"}]` 这种结构里的名字。</summary>
    private static List<string> Names(JsonElement parent, string key)
    {
        if (!parent.TryGetProperty(key, out var value) || value.ValueKind != JsonValueKind.Array)
        {
            return new List<string>();
        }

        return value.EnumerateArray()
            .Select(entry => entry.TryGetProperty("name", out var name)
                             && name.ValueKind == JsonValueKind.String
                ? name.GetString()?.Trim() ?? ""
                : "")
            .Where(text => text.Length > 0)
            .ToList();
    }

    // MARK: - 缓存 / 图片

    private static void SaveCache()
    {
        if (Feed is not { } feed)
        {
            return;
        }

        try
        {
            File.WriteAllText(CachePath, JsonSerializer.Serialize(feed, Json));
        }
        catch (Exception ex)
        {
            Trace.Write("daily cache write failed: " + ex.Message);
        }
    }

    private static DailyFeed? LoadCache()
    {
        try
        {
            if (!File.Exists(CachePath))
            {
                return null;
            }

            var feed = JsonSerializer.Deserialize<DailyFeed>(File.ReadAllText(CachePath), Json);
            // 老缓存里的条目没有界面状态字段，读进来后补一遍。
            feed?.Items.ForEach(item => item.RaiseState());
            if (feed is null) return null;
            // 清掉的错配要立刻写回：否则下次启动又读回同一份错数据。
            // 此时静态 Feed 还没赋值，不能走 SaveCache()。
            var liveIds = LiveSourceIds();
            if (liveIds is not null && DropStaleMatches(feed, liveIds))
            {
                File.WriteAllText(CachePath, JsonSerializer.Serialize(feed, Json));
            }
            return feed;
        }
        catch (Exception)
        {
            return null;
        }
    }

    /// <summary>页面打开时把（缓存里）还没加载的海报补上。</summary>
    public static Task EnsurePostersAsync() => LoadPostersAsync();

    private static readonly HashSet<string> FailedImages = new();

    private static async Task LoadPostersAsync()
    {
        // 并发几张就够：一张张下完 60 张太慢，全放出去又会把带宽挤满。
        using var gate = new SemaphoreSlim(6);
        var tasks = Items
            .Where(item => (item.BackdropUrl ?? item.PosterUrl) is { Length: > 0 })
            .Select(async item =>
            {
                await gate.WaitAsync();
                try
                {
                    await item.LoadPosterAsync();
                }
                finally
                {
                    gate.Release();
                }
            })
            .ToList();

        await Task.WhenAll(tasks);
    }

    private static async Task<JsonDocument> GetJsonAsync(string url, string? referer = null,
                                                          int timeoutSeconds = 25,
                                                          HttpClient? client = null)
    {
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        request.Headers.TryAddWithoutValidation(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120 Safari/537.36");
        request.Headers.TryAddWithoutValidation("Accept", "application/json");
        if (referer is not null)
        {
            request.Headers.TryAddWithoutValidation("Referer", referer);
        }

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(timeoutSeconds));
        using var response = await (client ?? Http).SendAsync(request, cts.Token);
        var text = await response.Content.ReadAsStringAsync(cts.Token);
        if (!response.IsSuccessStatusCode)
        {
            // 非 2xx 不拼响应体：风控页是 HTML，原文铺进错误行既难看也暴露
            // 内部细节；只留状态码，由调用方按码出友好文案。
            throw new DailyHttpException((int)response.StatusCode);
        }

        return JsonDocument.Parse(text);
    }

    private static readonly Dictionary<string, BitmapSource> ImageCache = new();
    private static readonly object ImageGate = new();

    /// <summary>推荐海报：豆瓣必须带 Referer，否则 418。</summary>
    internal static async Task<BitmapSource?> LoadImageAsync(string url)
    {
        // 豆瓣 feed 的 cover 是 s_ratio 小图（约 140px 宽）：16:9 卡上主体糊，
        // 换同路径的 l 大图（约 1080px）；个别图没有 l 时回退原地址。
        var upgraded = UpgradeDouban(url);
        var bitmap = await FetchImageAsync(upgraded);
        if (bitmap is null && upgraded != url)
        {
            bitmap = await FetchImageAsync(url);
        }

        return bitmap;
    }

    private static string UpgradeDouban(string url) =>
        url.Contains("douban", StringComparison.OrdinalIgnoreCase)
            ? url.Replace("/view/photo/s_ratio_poster/", "/view/photo/l/",
                          StringComparison.OrdinalIgnoreCase)
            : url;

    private static async Task<BitmapSource?> FetchImageAsync(string url)
    {
        lock (ImageGate)
        {
            if (ImageCache.TryGetValue(url, out var cached))
            {
                return cached;
            }

            if (FailedImages.Contains(url))
            {
                return null;
            }
        }

        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, url);
            request.Headers.TryAddWithoutValidation(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/120 Safari/537.36");
            if (url.Contains("douban", StringComparison.OrdinalIgnoreCase))
            {
                request.Headers.TryAddWithoutValidation("Referer", "https://movie.douban.com/");
            }

            var client = url.Contains("tmdb", StringComparison.OrdinalIgnoreCase)
                ? TmdbClient()
                : Http;
            using var response = await client.SendAsync(request);
            if (!response.IsSuccessStatusCode)
            {
                lock (ImageGate)
                {
                    FailedImages.Add(url);
                }
                return null;
            }

            var bytes = await response.Content.ReadAsByteArrayAsync();
            using var stream = new MemoryStream(bytes);
            var image = new BitmapImage();
            image.BeginInit();
            image.CacheOption = BitmapCacheOption.OnLoad;
            // 豆瓣 l 原图 1080 宽，卡片最多 400px：解码时就限宽，
            // 60 张全尺寸解码内存吃不消。
            image.DecodePixelWidth = 480;
            image.StreamSource = stream;
            image.EndInit();
            image.Freeze();

            lock (ImageGate)
            {
                // 只为页面缓存几十张，翻页不会无限涨。
                if (ImageCache.Count > 150)
                {
                    ImageCache.Clear();
                }

                ImageCache[url] = image;
            }

            return image;
        }
        catch (Exception)
        {
            lock (ImageGate)
            {
                FailedImages.Add(url);
            }
            return null;
        }
    }

    // MARK: - 标题归一化

    private static readonly Regex BracketPattern = new(@"[\(（\[【].*?[\)）\]】]", RegexOptions.Compiled);
    private static readonly Regex SeasonPattern = new(@"第[0-9一二三四五六七八九十]+[季部]", RegexOptions.Compiled);
    private static readonly Regex NoisePattern = new(@"[\s\p{P}\p{S}]+", RegexOptions.Compiled);

    /// <summary>去括号内容、季数、标点和空白：各源的标题写法不统一。</summary>
    public static string Normalize(string text)
    {
        var value = text.ToLowerInvariant();
        value = BracketPattern.Replace(value, "");
        value = SeasonPattern.Replace(value, "");
        return NoisePattern.Replace(value, "");
    }

    private static string FirstString(JsonElement element, params string[] keys)
    {
        foreach (var key in keys)
        {
            if (element.TryGetProperty(key, out var value)
                && value.ValueKind == JsonValueKind.String)
            {
                var text = value.GetString();
                if (!string.IsNullOrWhiteSpace(text))
                {
                    return text;
                }
            }
        }

        return "";
    }
}

/// <summary>一天一份的推荐缓存。</summary>
public sealed class DailyFeed
{
    public string Date { get; set; } = "";
    public DateTime FetchedAt { get; set; }
    public List<DailyItem> Items { get; set; } = new();
    public string? TmdbError { get; set; }
    public string? DoubanError { get; set; }
    /// <summary>缓存格式版本：分栏（Sections）从 1 开始；旧缓存没有，一律重抓。</summary>
    public int Version { get; set; }
}

/// <summary>
/// 每日推荐的分栏，和 mac / 手机端「发现」页同一套：
/// 热门电影 / 热门剧集 / 动漫 / 番剧 / 即将上映。
/// Key 进缓存，Label 上 tab。
/// </summary>
public static class DailySections
{
    public static readonly (string Key, string Label)[] All =
    {
        ("hotMovie", "热门电影"),
        ("hotTv", "热门剧集"),
        ("anime", "动漫"),
        ("bangumi", "番剧"),
        ("upcoming", "即将上映"),
    };
}

/// <summary>推荐里的一条；匹配到的媒体源条目 id 有值就能直接进详情。</summary>
public sealed class DailyItem : CardVisual
{
    public string Id { get; set; } = "";
    public string Title { get; set; } = "";
    public int? Year { get; set; }
    /// <summary>movie / tv</summary>
    public string Kind { get; set; } = "movie";
    /// <summary>所属分栏（<see cref="DailySections"/> 的 Key），一条片可能同属多栏。</summary>
    public List<string> Sections { get; set; } = new();
    public double? Rating { get; set; }
    public string? PosterUrl { get; set; }
    /// <summary>TMDB 横图（w1280）；卡片画面优先用它。</summary>
    public string? BackdropUrl { get; set; }
    public string? Overview { get; set; }
    /// <summary>只有 TMDB 条目有，订阅时优先用它。</summary>
    public int? TmdbId { get; set; }
    /// <summary>TMDB / 豆瓣</summary>
    public string Trend { get; set; } = "";
    /// <summary>豆瓣条目页。</summary>
    public string? Link { get; set; }

    public string? MatchedItemId { get; set; }
    public string? MatchedTitle { get; set; }
    public bool Subscribed { get; set; }

    [JsonIgnore]
    public bool IsSeries => string.Equals(Kind, "tv", StringComparison.OrdinalIgnoreCase);
    [JsonIgnore]
    public bool InLibrary => !string.IsNullOrEmpty(MatchedItemId);

    /// <summary>去重用：归一化标题 + 电影 / 剧集。</summary>
    [JsonIgnore]
    public string MatchKey => DailyService.Normalize(Title) + (IsSeries ? "#tv" : "#movie");

    [JsonIgnore]
    public string Initial => Palette.InitialOf(Title);

    [JsonIgnore]
    public string RatingText => Rating is { } rating && rating > 0
        ? rating.ToString("0.0")
        : "";

    [JsonIgnore]
    public System.Windows.Visibility RatingVisibility =>
        Rating is > 0 ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;

    [JsonIgnore]
    public System.Windows.Visibility SubscribedVisibility => Subscribed
        ? System.Windows.Visibility.Visible
        : System.Windows.Visibility.Collapsed;

    [JsonIgnore]
    public System.Windows.Visibility MatchedVisibility =>
        InLibrary ? System.Windows.Visibility.Visible : System.Windows.Visibility.Collapsed;

    [JsonIgnore]
    public string SubText => Year is { } year ? year.ToString() : "";


    public void SetMatched(string itemId, string title)
    {
        MatchedItemId = itemId;
        MatchedTitle = title;
        RaiseState();
    }

    public void RaiseState()
    {
        Raise(nameof(InLibrary));
        Raise(nameof(SubscribedVisibility));
        Raise(nameof(MatchedVisibility));
        Raise(nameof(SubText));
        Raise(nameof(RatingText));
        Raise(nameof(RatingVisibility));
    }

    public async Task LoadPosterAsync()
    {
        // 竖版海报裁切铺满（2:3 卡）。v3 曾改成「横图优先 + 模糊铺底」的
        // 16:9 卡，竖海报两侧只剩糊图，用户 2026-12-01 要求改回。
        var url = PosterUrl ?? BackdropUrl;
        if (string.IsNullOrWhiteSpace(url))
        {
            return;
        }

        var bitmap = await DailyService.LoadImageAsync(url);
        if (bitmap is null)
        {
            return;
        }

        ApplyBitmap(bitmap);
    }
}

/// <summary>
/// 推荐条目的资料。媒体源里没有的条目点开时，用豆瓣 / TMDB 的数据撑起
/// 一个和媒体详情页同结构的页面：先看清楚，再决定要不要订阅。
/// </summary>
public sealed class DailyDetailInfo
{
    public string Title { get; set; } = "";
    public string? OriginalTitle { get; set; }
    public int? Year { get; set; }
    public bool IsSeries { get; set; }
    public double? Rating { get; set; }
    public int? RatingCount { get; set; }
    public List<string> Genres { get; set; } = new();
    public List<string> Countries { get; set; } = new();
    /// <summary>「166 分钟」「45 分钟/集」。</summary>
    public string? Runtime { get; set; }
    /// <summary>剧集总集数。</summary>
    public int? Episodes { get; set; }
    public string? Overview { get; set; }
    public List<string> Directors { get; set; } = new();
    public List<string> Cast { get; set; } = new();
    public string? PosterUrl { get; set; }
    public string? BackdropUrl { get; set; }
    public string? DoubanUrl { get; set; }
    public string? TmdbUrl { get; set; }
    public string? ImdbUrl { get; set; }
}
