using System;
using System.Net.Http;
using System.Text.Json;
using System.Threading.Tasks;

namespace DvPlayer.Services;

public enum UpdateCheckStatus
{
    UpToDate,
    Available,
    NoRelease,
    Failed,
}

public sealed record UpdateCheckResult(
    UpdateCheckStatus Status,
    string Message,
    string? Version = null,
    string? Url = null,
    string? AssetUrl = null,
    string? AssetSha256 = null,
    long? AssetSize = null,
    string? Notes = null);

/// <summary>
/// GitHub 加速代理：拼在 GitHub 地址前面（如
/// <c>https://gh-proxy.org/https://github.com/...</c>）。空 = 直连。
/// </summary>
public static class UpdateProxy
{
    public const string Default = "https://gh-proxy.org/";

    public static string Normalize(string? raw)
    {
        var value = (raw ?? "").Trim();
        if (value.Length == 0)
        {
            return "";
        }

        return value.EndsWith("/", StringComparison.Ordinal) ? value : value + "/";
    }

    /// <summary>只代理 GitHub 的地址；别的域名原样返回。</summary>
    public static string Apply(string url, string? proxy)
    {
        var prefix = Normalize(proxy);
        if (prefix.Length == 0 || !Uri.TryCreate(url, UriKind.Absolute, out var uri))
        {
            return url;
        }

        return uri.Host is "github.com" or "api.github.com" ? prefix + url : url;
    }
}

/// <summary>
/// 更新检查：问 GitHub 最新 Release，和当前版本比。
///
/// 成功结果在进程内缓存 10 分钟：设置页来回切不重复打接口（未登录的
/// GitHub API 每小时只有 60 次）。手动点「重新检查」走 force 绕过缓存。
/// </summary>
public static class UpdateService
{
    public const string Repo = "wurxxx/dvplayer";
    public const string RepoUrl = "https://github.com/" + Repo;
    public const string ReleasesUrl = RepoUrl + "/releases";

    private const string LatestReleaseApi =
        "https://api.github.com/repos/" + Repo + "/releases/latest";

    private static readonly HttpClient Http = CreateClient();
    private static readonly object Gate = new();
    private static readonly object StateGate = new();
    private static readonly TimeSpan CacheTtl = TimeSpan.FromMinutes(10);
    private static (DateTime at, string version, string proxy, UpdateCheckResult result)? _cached;

    /// <summary>最近一次查到的可用版本（nil = 已是最新 / 还没查到）。</summary>
    public static string? AvailableVersion { get; private set; }

    public static string? AvailableUrl { get; private set; }

    /// <summary>可用版本对应的安装包（本机架构）；没有附时为 nil。</summary>
    public static string? AvailableAssetUrl { get; private set; }

    /// <summary>可用版本变化时触发（启动检查和设置页检查都会走到这里）。</summary>
    public static event Action? AvailabilityChanged;

    private static HttpClient CreateClient()
    {
        var client = new HttpClient { Timeout = TimeSpan.FromSeconds(15) };
        client.DefaultRequestHeaders.UserAgent.ParseAdd("DVPlayer");
        client.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.github+json");
        return client;
    }

    public static async Task<UpdateCheckResult> CheckAsync(
        string currentVersion, string? proxy = null, bool force = false)
    {
        var normalizedProxy = UpdateProxy.Normalize(proxy);

        UpdateCheckResult? cached = null;
        lock (Gate)
        {
            if (!force && _cached is { } hit &&
                hit.version == currentVersion &&
                hit.proxy == normalizedProxy &&
                DateTime.UtcNow - hit.at < CacheTtl)
            {
                cached = hit.result;
            }
        }

        if (cached is not null)
        {
            SetAvailability(cached);
            return cached;
        }

        var result = await FetchAsync(currentVersion, normalizedProxy).ConfigureAwait(false);

        // 只缓存确定的结果；断网 / 超时下次还能立刻重试。
        if (result.Status is UpdateCheckStatus.UpToDate or UpdateCheckStatus.Available)
        {
            lock (Gate)
            {
                _cached = (DateTime.UtcNow, currentVersion, normalizedProxy, result);
            }
        }

        if (result.Status is UpdateCheckStatus.UpToDate or UpdateCheckStatus.Available)
        {
            SetAvailability(result);
        }

        return result;
    }

    /// <summary>截图巡检用：不查 GitHub，直接点亮「可更新 vX」。</summary>
    public static UpdateCheckResult ShowFakeUpdate(string version)
    {
        var result = FakeResult(version);
        SetAvailability(result);
        return result;
    }

    /// <summary>自检 / 截图用：构造一条「有新版」的结果。</summary>
    public static UpdateCheckResult FakeResult(string version)
    {
        var asset = $"{RepoUrl}/releases/download/v{version}/"
                    + $"DvPlayer-{version}-win-x64-setup.exe";
        return new UpdateCheckResult(
            UpdateCheckStatus.Available,
            $"发现新版本 v{version}",
            version,
            ReleasesUrl,
            asset,
            Notes: FakeNotes);
    }

    /// <summary>自检 / 截图用：一份典型形态的 Release 正文（分组标题 + 列表条目）。</summary>
    public const string FakeNotes = """
        ## 更新内容

        ### 播放与详情页

        - 详情页新增预告片播放入口：豆瓣源优先，不可用时自动回退 TMDB 外链。
        - 「标记已看」按钮的状态与标记目标跟随当前选中的集。

        ### 服务器与连接

        - 修复服务器列表源卡长时间停留「正在连接…」不收敛的问题：
          连接结果即时回报，各源状态数秒内收敛到已连接或失败。
        - 自定义源新增 HTTP 代理（可选）设置入口；留空表示直连。

        ### 内容源与发现

        - 豆瓣接口被风控时文案更友好；多路结果合并展示。
        - 失败保留上次成功的数据并标注可能过期。
        """;

    /// <summary>把「有没有新版本」写给侧栏；只有变化时才触发事件。</summary>
    private static void SetAvailability(UpdateCheckResult result)
    {
        var available = result.Status == UpdateCheckStatus.Available;
        var version = available ? result.Version : null;
        var url = available ? result.Url : null;
        var asset = available ? result.AssetUrl : null;

        bool changed;
        lock (StateGate)
        {
            changed = AvailableVersion != version
                      || AvailableUrl != url
                      || AvailableAssetUrl != asset;
            AvailableVersion = version;
            AvailableUrl = url;
            AvailableAssetUrl = asset;
        }

        if (changed)
        {
            AvailabilityChanged?.Invoke();
        }
    }

    private static async Task<UpdateCheckResult> FetchAsync(
        string currentVersion, string normalizedProxy)
    {
        var direct = await FetchOnceAsync(LatestReleaseApi, currentVersion, trusted: true)
            .ConfigureAwait(false);

        // API 直连失败时再试代理：国内网络下 api.github.com 经常先超时。
        // 代理返回的资产地址不给应用内安装（无法信任其中的摘要）。
        if (direct.Status == UpdateCheckStatus.Failed)
        {
            var proxied = UpdateProxy.Apply(LatestReleaseApi, normalizedProxy);
            if (!string.Equals(proxied, LatestReleaseApi, StringComparison.Ordinal))
            {
                return await FetchOnceAsync(proxied, currentVersion, trusted: false)
                    .ConfigureAwait(false);
            }
        }

        return direct;
    }

    private static async Task<UpdateCheckResult> FetchOnceAsync(
        string apiUrl, string currentVersion, bool trusted)
    {
        try
        {
            using var response = await Http.GetAsync(apiUrl).ConfigureAwait(false);

            // 仓库还没有发布过 Release：不是错误，只是没得更新。
            if (response.StatusCode == System.Net.HttpStatusCode.NotFound)
            {
                return new UpdateCheckResult(UpdateCheckStatus.NoRelease, "GitHub 上还没有发布版本");
            }

            if (!response.IsSuccessStatusCode)
            {
                return new UpdateCheckResult(
                    UpdateCheckStatus.Failed,
                    $"GitHub 返回 HTTP {(int)response.StatusCode}");
            }

            await using var stream = await response.Content.ReadAsStreamAsync().ConfigureAwait(false);
            using var doc = await JsonDocument.ParseAsync(stream).ConfigureAwait(false);
            var root = doc.RootElement;

            var tag = root.TryGetProperty("tag_name", out var tagElement)
                ? tagElement.GetString()
                : null;
            var url = root.TryGetProperty("html_url", out var urlElement)
                ? urlElement.GetString()
                : null;

            if (string.IsNullOrWhiteSpace(tag))
            {
                return new UpdateCheckResult(UpdateCheckStatus.Failed, "发布信息不完整");
            }

            var latest = Normalize(tag);
            if (latest.Length == 0)
            {
                return new UpdateCheckResult(UpdateCheckStatus.Failed, "发布信息不完整");
            }

            // 代理返回的 html_url 不可信：统一落到项目自己的 Release 页。
            var link = !trusted || string.IsNullOrWhiteSpace(url) ? ReleasesUrl : url;
            var asset = trusted ? PickAsset(root) : null;
            var notes = root.TryGetProperty("body", out var bodyElement) &&
                        bodyElement.ValueKind == JsonValueKind.String
                ? bodyElement.GetString()
                : null;

            return IsNewer(latest, currentVersion)
                ? new UpdateCheckResult(
                    UpdateCheckStatus.Available, $"发现新版本 v{latest}", latest, link,
                    asset?.Url, asset?.Sha256, asset?.Size, notes)
                : new UpdateCheckResult(
                    UpdateCheckStatus.UpToDate,
                    $"已是最新版本（v{Normalize(currentVersion)}）");
        }
        catch (TaskCanceledException)
        {
            return new UpdateCheckResult(UpdateCheckStatus.Failed, "检查更新超时");
        }
        catch (HttpRequestException ex)
        {
            return new UpdateCheckResult(
                UpdateCheckStatus.Failed,
                "网络不可用：" + (ex.Message.Length > 80 ? ex.Message[..80] : ex.Message));
        }
        catch (JsonException)
        {
            return new UpdateCheckResult(UpdateCheckStatus.Failed, "解析 GitHub 返回失败");
        }
    }

    private sealed record AssetInfo(string Url, string Sha256, long? Size);

    /// <summary>
    /// 从 Release 的 assets 里挑本机安装包：win-x64-setup.exe。
    /// 必须有 GitHub 给出的 <c>sha256:</c> 摘要才启用应用内安装；否则返回 null，
    /// 界面退回「自己下载」。
    /// </summary>
    private static AssetInfo? PickAsset(JsonElement root)
    {
        if (!root.TryGetProperty("assets", out var assets) ||
            assets.ValueKind != JsonValueKind.Array)
        {
            return null;
        }

        foreach (var asset in assets.EnumerateArray())
        {
            var name = asset.TryGetProperty("name", out var nameElement)
                ? nameElement.GetString()
                : null;
            if (string.IsNullOrWhiteSpace(name) ||
                !name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase) ||
                !name.Contains("win-x64-setup", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            var download = asset.TryGetProperty("browser_download_url", out var urlElement)
                ? urlElement.GetString()
                : null;
            var digest = asset.TryGetProperty("digest", out var digestElement)
                ? digestElement.GetString()
                : null;
            if (string.IsNullOrWhiteSpace(download) ||
                string.IsNullOrWhiteSpace(digest) ||
                !digest.StartsWith("sha256:", StringComparison.OrdinalIgnoreCase) ||
                digest.Length <= "sha256:".Length)
            {
                continue;
            }

            long? size = asset.TryGetProperty("size", out var sizeElement) &&
                         sizeElement.TryGetInt64(out var number)
                ? number
                : null;
            return new AssetInfo(download,
                digest["sha256:".Length..].ToLowerInvariant(), size);
        }

        return null;
    }

    /// <summary>
    /// `v0.1.5` / `0.1.5-beta` / `0.1.5+abc` → `0.1.5`。
    /// 只接受数字和点：版本号会拼进临时文件名，不能带路径分隔符。
    /// </summary>
    public static string Normalize(string raw)
    {
        var value = (raw ?? "").Trim();
        if (value.StartsWith("v", StringComparison.OrdinalIgnoreCase))
        {
            value = value[1..];
        }

        var cut = value.IndexOfAny(new[] { '-', '+' });
        if (cut >= 0)
        {
            value = value[..cut];
        }

        foreach (var ch in value)
        {
            if (!char.IsDigit(ch) && ch != '.')
            {
                return "";
            }
        }

        return value.StartsWith('.') || value.EndsWith('.') || value.Contains("..")
            ? ""
            : value;
    }

    /// <summary>按数字段比较（0.1.10 &gt; 0.1.9）；缺的段当 0。</summary>
    public static bool IsNewer(string candidate, string current)
    {
        var left = Split(Normalize(candidate));
        var right = Split(Normalize(current));
        for (var index = 0; index < Math.Max(left.Length, right.Length); index++)
        {
            var a = index < left.Length ? left[index] : 0;
            var b = index < right.Length ? right[index] : 0;
            if (a != b)
            {
                return a > b;
            }
        }

        return false;
    }

    private static int[] Split(string version) =>
        Array.ConvertAll(version.Split('.', StringSplitOptions.RemoveEmptyEntries),
            part => int.TryParse(part, out var number) ? number : 0);
}
