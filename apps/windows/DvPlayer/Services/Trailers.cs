using System.Text.Json;
using System.Windows;
using DvPlayer.Views;

namespace DvPlayer.Services;

/// <summary>豆瓣 subject 页上的一条预告片（核心 `doubanTrailers` op 返回）。</summary>
public sealed record DoubanTrailerRow(string TrailerId, string Cover, string Duration);

/// <summary>TMDB `/videos` 里的一条 YouTube 视频（核心 `tmdbVideos` op 返回，外链回退用）。</summary>
public sealed record YoutubeVideoRow(string Key, string Name, string Type, bool Official);

/// <summary>
/// 详情页「预告片」区的数据加载：
/// 1. 豆瓣链路（核心 `doubanTrailers`）：中文标题 + 年份 → 预告片列表；
/// 2. 豆瓣无匹配 / 失败时回退 TMDB `/videos`（核心 `tmdbVideos`）出 YouTube 外链。
///
/// 豆瓣是国内站，核心里直连、不走 TMDB 代理；这里只管把结果接进 UI。
/// </summary>
internal static class TrailerService
{
    public sealed record LoadResult(List<DoubanTrailerRow> Trailers, List<YoutubeVideoRow> Youtube);

    public static async Task<LoadResult?> LoadAsync(DailyItem item, DailyDetailInfo info)
    {
        var title = info.Title.Trim();
        if (title.Length == 0)
        {
            return null;
        }

        var query = new Dictionary<string, object> { ["op"] = "doubanTrailers", ["title"] = title };
        if (info.Year is { } year)
        {
            query["year"] = year;
        }

        JsonElement? douban = null;
        try
        {
            douban = await CloudCatalog.Call(query);
        }
        catch
        {
            // 豆瓣链路失败（网络 / 风控）：走回退，不让整区空等。
        }

        if (douban is { } data
            && data.TryGetProperty("matched", out var matched) && matched.GetBoolean()
            && data.TryGetProperty("trailers", out var rows)
            && rows.GetArrayLength() > 0)
        {
            var trailers = new List<DoubanTrailerRow>();
            foreach (var row in rows.EnumerateArray())
            {
                trailers.Add(new DoubanTrailerRow(
                    row.Text("trailerId"), row.Text("cover"), row.Text("duration")));
            }
            return new LoadResult(trailers, new List<YoutubeVideoRow>());
        }

        // 回退：TMDB videos（YouTube key 外链）。只有拿得到 TMDB 编号的条目才有。
        if (item.TmdbId is not { } tmdbId)
        {
            return null;
        }
        var kind = item.Kind == "tv" ? "tv" : "movie";
        try
        {
            var videosRoot = await CloudCatalog.Call(new
            {
                op = "tmdbVideos", tmdbId = tmdbId.ToString(), kind,
            });
            var videos = new List<YoutubeVideoRow>();
            if (videosRoot.TryGetProperty("videos", out var ytRows)
                && ytRows.ValueKind == JsonValueKind.Array)
            {
                foreach (var row in ytRows.EnumerateArray())
                {
                    videos.Add(new YoutubeVideoRow(
                        row.Text("key"), row.Text("name"), row.Text("type"),
                        row.TryGetProperty("official", out var off) && off.GetBoolean()));
                }
            }
            return videos.Count == 0 ? null : new LoadResult(new List<DoubanTrailerRow>(), videos);
        }
        catch
        {
            return null;
        }
    }

    /// <summary>
    /// 实时解析豆瓣 trailer 页拿 mp4 直链（签名临时链接，不缓存）并起播。
    /// 豆瓣直连：代理传空。返回 null = 起播成功；否则为错误提示。
    /// </summary>
    public static async Task<string?> ResolveAndPlayAsync(Window? owner, string trailerId, string title)
    {
        try
        {
            var root = await CloudCatalog.Call(new { op = "doubanTrailerUrl", trailerId });
            var url = root.Text("url");
            if (url.Length == 0)
            {
                return "没有解析出播放地址";
            }
            PlayWindow.OpenLive(owner, new PlaySourceDto(
                "trailer:" + trailerId, title, url,
                // 豆瓣 CDN 按请求头分档：不带 Referer 会 418 或只给 4MiB 截断流
                // （预告片放几秒就 EOF），带浏览器 UA + Referer 才给完整文件。
                new List<HttpHeaderDto>
                {
                    new("User-Agent", DoubanBrowserUa),
                    new("Referer", "https://m.douban.com/"),
                },
                true, false, string.Empty,
                null, null, null, 0L, 0L, null, null, null, null,
                false, null, null,
                new List<AudioTrackDto>(), new List<SubtitleTrackDto>(),
                // 豆瓣 CDN 直连，不带代理。
                null));
            return null;
        }
        catch (Exception error)
        {
            return "预告片播放地址获取失败：" + error.Message;
        }
    }

    /// 豆瓣 CDN 认浏览器 UA；与核心抓取用的同一个（iPhone Safari）。
    private const string DoubanBrowserUa =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
}