using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Xml.Linq;
using DvPlayer.Services;

namespace DvPlayer.Player;

/// <summary>一条弹幕（弹弹play 的 &lt;d p="…"&gt;）。</summary>
public sealed record DanmakuComment(double Time, int Mode, int Size, int Color, string Text);

/// <summary>匹配到的一集：episodeId，以及命中的作品 / 集标题（日志和自检用）。</summary>
public sealed record DanmakuMatch(int EpisodeId, string AnimeTitle, string EpisodeTitle);

/// <summary>手动搜索的一条候选：片名 + 年份 + 这一集的标题。</summary>
public sealed record DanmakuSearchResult(string AnimeTitle, int? Year, string EpisodeTitle,
    int EpisodeId);

/// <summary>已排进 ASS 的一条弹幕，自检用它验证同一条轨道上没有重叠。</summary>
public sealed record DanmakuLayoutEvent(
    double Start, double End, int Lane, double TextWidth, bool Fixed, double Velocity);

/// <summary>一次排版的结果：轨道数、显示 / 丢弃条数，以及每条弹幕的落点。</summary>
public sealed record DanmakuLayoutStats(
    int Lanes, int Shown, int Dropped, IReadOnlyList<DanmakuLayoutEvent> Events);

/// <summary>排版 Plan 里的一条弹幕：覆盖层与 ASS 调试输出共用的唯一来源。</summary>
/// <param name="Mode">1 = 滚动（右往左），4 = 底部固定，5 = 顶部固定。</param>
/// <param name="Color">RGB 整数（和 <see cref="DanmakuComment"/> 同口径）。</param>
/// <param name="Y">轨道顶边（脚本像素，1920×1080 坐标）。</param>
/// <param name="TextWidth">滚动弹幕的估算宽度（脚本像素）；固定弹幕为 0。</param>
/// <param name="MergedAt">合并进这一条重复弹幕的出现时刻（不含首条）。</param>
public sealed record DanmakuPlanEvent(
    double Start, double End, int Mode, string Text, int Color, int Size, double Y,
    double TextWidth, IReadOnlyList<double>? MergedAt = null)
{
    public int MaxCount => 1 + (MergedAt?.Count ?? 0);

    /// <summary>当前媒体时间下这一条显示的累计数量（1 起步）。</summary>
    public int CountAt(double seconds)
    {
        if (MergedAt is not { Count: > 0 } times)
        {
            return 1;
        }

        int lo = 0, hi = times.Count;
        while (lo < hi)
        {
            var mid = (lo + hi) / 2;
            if (times[mid] <= seconds)
            {
                lo = mid + 1;
            }
            else
            {
                hi = mid;
            }
        }

        return 1 + lo;
    }
}

/// <summary>
/// 一次排版的结果：播放页的 WPF 覆盖层按它直接画（显示帧率刷新 + 锚点插值），
/// ASS 调试输出由它派生，两边不会分叉。
/// </summary>
public sealed record DanmakuPlan(
    double UsableHeight, int LaneCount, double LineHeight,
    IReadOnlyList<DanmakuPlanEvent> Events, double Opacity, int StrokeWidth,
    DanmakuFont Font);

/// <summary>
/// 弹幕显示状态的唯一来源：播放页覆盖层只画这份排版，窗口里不再另存第二份。
///
/// 曾经窗口字段与覆盖层属性是两份状态，关闭路径只清了窗口字段、漏清覆盖层
/// 属性，渲染层照旧每帧画旧排版（「关弹幕不停」的根因）。收拢到这里之后
/// 「挂上 / 清空」只有这一个入口，覆盖层属性由 PlayWindow 订阅 <see cref="Changed"/>
/// 同步投影，任何路径都不可能只清一半。
///
/// 放在这里（而不是 PlayWindow 里）是为了 CollageTests 能钉开关链路的状态语义。
/// </summary>
public sealed class DanmakuDisplayState
{
    private DanmakuPlan? _plan;

    /// <summary>当前排版；null = 不画弹幕。</summary>
    public DanmakuPlan? Plan => _plan;

    /// <summary>有没有排版（角标 / 状态文案用）。</summary>
    public bool HasPlan => _plan is not null;

    /// <summary>排版变化后通知：PlayWindow 借此同步覆盖层属性并踢一帧重画。</summary>
    public event Action? Changed;

    /// <summary>挂上排版（首次加载 / 重载换轨）。</summary>
    public void Attach(DanmakuPlan plan)
    {
        ArgumentNullException.ThrowIfNull(plan);
        _plan = plan;
        Changed?.Invoke();
    }

    /// <summary>清空排版（关弹幕 / 总开关关闭 / 起播重置 / 切集重置）。</summary>
    public void Clear()
    {
        _plan = null;
        Changed?.Invoke();
    }
}

/// <summary>
/// 覆盖层帧时钟与填充色的纯逻辑部分：WPF 覆盖层依赖渲染栈、单测跑不了，
/// 把决策点抽到这里，覆盖层照它执行，CollageTests 钉语义。
/// </summary>
public static class DanmakuOverlayPolicy
{
    /// <summary>
    /// 帧时钟该不该跑：窗口已加载且有排版才占 <c>CompositionTarget.Rendering</c>。
    /// 关闭态（无排版）不挂回调，每帧成本归零；重新挂上排版即恢复。
    /// </summary>
    public static bool ClockShouldRun(bool windowLoaded, bool hasPlan)
        => windowLoaded && hasPlan;

    /// <summary>
    /// 填充色 ARGB：弹幕 RGB + 全局不透明度 → ARGB 整数。覆盖层拿它做
    /// 画刷缓存键并按它构图，同键必同色，跨帧复用同一支冻结画刷。
    /// </summary>
    public static int FillArgb(int rgb, double opacity)
    {
        var alpha = (byte)(Math.Clamp(opacity, 0, 1) * 255);
        return (alpha << 24) | (rgb & 0xFFFFFF);
    }

    /// <summary>合并计数后缀和正文同字号，避免大字号弹幕后面挂着小号计数。</summary>
    public const double CountFontScale = 1.0;

    private static readonly string?[] CountLabels = BuildCountLabels();

    private static string?[] BuildCountLabels()
    {
        var labels = new string?[1001];
        for (var i = 2; i <= 999; i++)
        {
            labels[i] = "×" + i.ToString();
        }

        labels[1000] = "×999+";
        return labels;
    }

    /// <summary>重复弹幕数量后缀：单条不显示，超过 999 固定成 ×999+。</summary>
    public static string? CountLabel(int count)
        => count < 2 ? null : count <= 999 ? CountLabels[count] : CountLabels[1000];

    /// <summary>排版列宽时为数量后缀预留的宽度（脚本像素）。</summary>
    public static double CountReserveWidth(int size, int count)
    {
        var label = CountLabel(count);
        if (label is null)
        {
            return 0;
        }

        var badgeSize = size * CountFontScale;
        return size * 0.16 + label.Length * badgeSize * 0.95;
    }
}

/// <summary>
/// 一次位置采样：播放位置（秒）+ 采样那一刻的墙钟（毫秒）。
///
/// 覆盖层用锚点外推出更细的时间：mpv 的位置上报只有几 Hz，直接按上报值画
/// 会一跳一跳；锚点和位置必须同一次更新里落定（<c>PlayWindow</c> 在收到
/// 上报 / 暂停 / 倍速变化时重新采样），否则会出现「新位置 + 旧锚点」的帧，
/// 看着就是往前跳一帧再拽回来（卡顿加拖影）。口径与 macOS / Android 一致。
///
/// 放在这里（而不是 WPF 覆盖层文件里）是为了 CollageTests 能钉锚点策略：
/// seek / 进度条拖拽后上报值会跳，必须用新上报位置重锚（<see cref="Now"/>），
/// 不能折进旧锚点的外推；暂停 / 倍速切换才用 <see cref="Restamp"/>。
/// </summary>
public readonly record struct DanmakuPositionSample(
    double Position, double StampedAtMs, bool Paused, double Speed,
    double CorrectionSeconds = 0, double CorrectionDurationMs = 0)
{
    /// <summary>小误差最多按当前速度的 ±50% 吸收，避免修正时看起来倒退或猛冲。</summary>
    public const double CorrectionRateFraction = 0.5;

    public const double MinCorrectionMs = 100;
    public const double MaxCorrectionMs = 400;

    /// <summary>单调墙钟（毫秒）：不受系统时间调整影响。</summary>
    public static double NowMs() => Stopwatch.GetTimestamp() * 1000.0 / Stopwatch.Frequency;

    /// <summary>
    /// 重锚：位置上报到达时用新上报位置直接打点。<paramref name="nowMs"/>
    /// 注入墙钟只给测试用；线上走 <see cref="NowMs"/>。
    /// </summary>
    public static DanmakuPositionSample Now(double position, bool paused, double speed,
        double? nowMs = null)
        => new(position, nowMs ?? NowMs(), paused, speed);

    /// <summary>
    /// 当前墙钟对应的媒体位置：锚点外推 + 小误差按时间常数渐进吸收。
    /// 暂停时冻结在锚点，不继续外推。
    /// </summary>
    public double DisplayPosition(double nowMs)
    {
        if (Paused || StampedAtMs <= 0)
        {
            return Position;
        }

        var elapsed = DanmakuInterpolation.ElapsedMs(StampedAtMs, nowMs, Speed) / 1000.0;
        var correction = 0.0;
        if (CorrectionSeconds != 0 && CorrectionDurationMs > 0)
        {
            var progress = Math.Clamp((nowMs - StampedAtMs) / CorrectionDurationMs, 0, 1);
            correction = CorrectionSeconds * progress;
        }

        return Position + elapsed + correction;
    }

    /// <summary>
    /// 播放位置上报到达时跟进：
    /// 普通小误差不直接跳位置，而是在 100–400ms 内平滑吸收；
    /// seek / 回跳 / 暂停倍速切换 / 误差过大才硬重锚。
    /// </summary>
    public DanmakuPositionSample Follow(double position, bool paused, double speed,
        double? nowMs = null)
    {
        var now = nowMs ?? NowMs();
        var nextSpeed = Math.Clamp(speed, 0.1, 4);
        if (StampedAtMs <= 0 || paused != Paused
            || Math.Abs(nextSpeed - Speed) > 0.000001)
        {
            return new DanmakuPositionSample(position, now, paused, nextSpeed);
        }

        if (paused)
        {
            return new DanmakuPositionSample(position, now, true, nextSpeed);
        }

        var current = DisplayPosition(now);
        var delta = position - current;
        // 回跳超过 80ms 视为 seek / 重播；往前偏差超过可吸收上限视为跳播。
        var maxCorrection = nextSpeed * CorrectionRateFraction * MaxCorrectionMs / 1000.0;
        if (delta < -0.08 || Math.Abs(delta) > maxCorrection)
        {
            return new DanmakuPositionSample(position, now, false, nextSpeed);
        }

        if (Math.Abs(delta) < 0.0002)
        {
            return new DanmakuPositionSample(position, now, false, nextSpeed);
        }

        var horizon = Math.Clamp(
            Math.Abs(delta) / (nextSpeed * CorrectionRateFraction) * 1000.0,
            MinCorrectionMs, MaxCorrectionMs);
        return new DanmakuPositionSample(current, now, false, nextSpeed, delta, horizon);
    }

    /// <summary>
    /// 状态切换重采样：把旧锚点外推（含未吸收完的小修正）折进新采样。
    /// 暂停期间媒体时间没走，暂停 / 恢复时就不会前跳或顿一帧。
    /// 只给暂停 / 倍速切换用；位置上报到达时用 <see cref="Now"/> 或 <see cref="Follow"/>。
    /// </summary>
    public DanmakuPositionSample Restamp(bool? paused, double? speed)
    {
        var now = NowMs();
        var current = DisplayPosition(now);
        return new DanmakuPositionSample(
            current, now, paused ?? Paused, Math.Clamp(speed ?? Speed, 0.1, 4));
    }
}

/// <summary>视频内容矩形（不含黑边）：覆盖层只画在这块矩形里。</summary>
public readonly record struct DanmakuContentRect(double Width, double Height, double OffsetX,
    double OffsetY);

/// <summary>
/// 两次位置上报之间的插值（和 macOS / Android 同一套口径）。
/// </summary>
public static class DanmakuInterpolation
{
    /// <summary>
    /// 插值时间（毫秒）。<paramref name="anchorMs"/> 是位置被采样那一刻的墙钟，
    /// <paramref name="frameMs"/> 是当前墙钟：帧比锚点旧（刚换锚点的那一帧）夹 0，
    /// 宁可停一帧也不往前跳；倍速播放时外推按倍速放大；<paramref name="capMs"/>
    /// 封顶，防锚点过期（暂停恢复 / 回调断流）后外推飞走。
    /// </summary>
    public static double ElapsedMs(double anchorMs, double frameMs, double speed,
        double capMs = 400)
        => Math.Min(Math.Max(frameMs - anchorMs, 0), capMs) * Math.Clamp(speed, 0.1, 4);
}

/// <summary>
/// mpv 按 <paramref name="aspect"/> 在整窗里画内容：fit / 强制比例留黑边，
/// fill（panscan）放大裁切，stretch 拉伸铺满。返回弹幕应该使用的矩形和
/// 相对窗口左上角的偏移，口径与 macOS / Android 一致。
/// </summary>
public static class DanmakuRect
{
    public static DanmakuContentRect Content(double boxWidth, double boxHeight,
        PlayerAspect aspect, double videoAspect)
    {
        if (boxWidth <= 1 || boxHeight <= 1)
        {
            return new DanmakuContentRect(0, 0, 0, 0);
        }

        var a = aspect switch
        {
            PlayerAspect.Ratio16x9 => 16.0 / 9.0,
            PlayerAspect.Ratio4x3 => 4.0 / 3.0,
            _ => videoAspect > 0.1 ? videoAspect : 16.0 / 9.0,
        };
        var boxAspect = boxWidth / boxHeight;
        var w = boxWidth;
        var h = boxHeight;
        switch (aspect)
        {
            case PlayerAspect.Stretch:
                w = boxWidth;
                h = boxHeight;
                break;
            case PlayerAspect.Fill:
                // panscan 裁切填满：内容矩形是不裁切时的完整尺寸，可能超出窗口。
                if (a > boxAspect)
                {
                    w = boxHeight * a;
                    h = boxHeight;
                }
                else
                {
                    w = boxWidth;
                    h = boxWidth / a;
                }

                break;
            default:
                if (a > boxAspect)
                {
                    w = boxWidth;
                    h = boxWidth / a;
                }
                else
                {
                    w = boxHeight * a;
                    h = boxHeight;
                }

                break;
        }

        return new DanmakuContentRect(w, h, (boxWidth - w) / 2, (boxHeight - h) / 2);
    }

    /// <summary>把内容矩形内的局部坐标（弹幕排版用）换算成覆盖层窗口坐标。</summary>
    public static (double X, double Y) ToWindow(double localX, double localY,
        DanmakuContentRect rect)
        => (localX + rect.OffsetX, localY + rect.OffsetY);
}

public sealed class DanmakuException : Exception
{
    public DanmakuException(string message) : base(message)
    {
    }
}

/// <summary>
/// 弹弹play 客户端（v2，AppId + 签名鉴权）。
///
/// 只做两件事：按「剧名 + 集号」找 episodeId，再取这一集的弹幕（JSON / XML 都认）。
/// 弹幕最终写成 ASS，交给 mpv 当第二字幕显示（见 <see cref="DanmakuAss"/>）。
/// </summary>
public sealed class DanmakuService
{
    public static DanmakuService Shared { get; } = new();

    private readonly HttpClient _http;

    public DanmakuService(HttpClient? http = null)
    {
        _http = http ?? new HttpClient { Timeout = TimeSpan.FromSeconds(20) };
    }

    /// <summary>搜索响应上限；弹幕体上限放宽到 8 MB，连通检测只读 64 KB。</summary>
    private const long SearchLimit = 512 * 1024;
    private const long CommentLimit = 8 * 1024 * 1024;
    private const long PingLimit = 64 * 1024;

    /// <summary>内置源允许用环境变量指到本地 mock（自检 / 调试）；自定义源用用户填的地址。</summary>
    private static string BaseUrlFor(DanmakuSettings settings)
    {
        var selected = settings.ActiveSourceUrl;
        if (selected != DanmakuSource.BuiltInUrl)
        {
            return selected.TrimEnd('/');
        }

        var overridden = Environment.GetEnvironmentVariable("DVPLAYER_DANDANPLAY_BASE");
        var value = string.IsNullOrWhiteSpace(overridden) ? selected : overridden;
        return value.TrimEnd('/');
    }

    /// <summary>
    /// 签名 = Base64(SHA256(AppId + Timestamp + Path + AppSecret))。
    /// 自定义源没有内置凭据时只发通用头，不把内置凭据签给第三方地址。
    /// </summary>
    private static Dictionary<string, string> Headers(string path, string appId, string appSecret)
    {
        var headers = new Dictionary<string, string>
        {
            ["Accept"] = "application/json",
            ["User-Agent"] = "DVPlayer/1.0",
        };
        if (string.IsNullOrWhiteSpace(appId) || string.IsNullOrWhiteSpace(appSecret))
        {
            return headers;
        }

        var timestamp = DateTimeOffset.UtcNow.ToUnixTimeSeconds().ToString(CultureInfo.InvariantCulture);
        var raw = appId + timestamp + path + appSecret;
        headers["X-AppId"] = appId;
        headers["X-Timestamp"] = timestamp;
        headers["X-Signature"] =
            Convert.ToBase64String(SHA256.HashData(Encoding.UTF8.GetBytes(raw)));
        return headers;
    }

    private async Task<string> GetAsync(string url, string path, string appId, string appSecret,
        CancellationToken token, long limit)
    {
        using var request = CreateGetRequest(url);
        foreach (var (key, value) in Headers(path, appId, appSecret))
        {
            request.Headers.TryAddWithoutValidation(key, value);
        }

        using var response = await _http.SendAsync(request, token).ConfigureAwait(false);
        if (!response.IsSuccessStatusCode)
        {
            // 服务器把原因放在 X-Error-Message（Invalid AppId / Invalid Signature …），
            // 凭据是内置的，出问题时这一行比光看状态码有用得多。
            // 这个头是服务器给的任意文本，会进 toast / player.log：先清洗再拼
            // （口径同 Android 的 sanitizeErrorDetail）。
            var detail = response.Headers.TryGetValues("X-Error-Message", out var values)
                ? SanitizeErrorDetail(string.Join(" ", values))
                : "";
            throw new DanmakuException(detail.Length == 0
                ? $"弹弹play 返回 HTTP {(int)response.StatusCode}"
                : $"弹弹play 返回 HTTP {(int)response.StatusCode}（{detail}）");
        }

        // 先看 Content-Length，再按实际字节数兜一次：每个下载都有大小上限。
        if (response.Content.Headers.ContentLength is { } declared && declared > limit)
        {
            throw new DanmakuException("弹幕接口返回过大");
        }

        var bytes = await response.Content.ReadAsByteArrayAsync(token).ConfigureAwait(false);
        if (bytes.Length > limit)
        {
            throw new DanmakuException("弹幕接口返回过大");
        }

        // 有些服务器 / 代理会在响应前带 UTF-8 BOM：U+FEFF 不算空白字符，
        // TrimStart() 去不掉，嗅探 StartsWith("{", Ordinal) 会失败退到 XML
        // 解析，弹幕变 0 条。先剥掉 BOM 再交给解析。
        return Encoding.UTF8.GetString(bytes).TrimStart('\uFEFF');
    }

    /// <summary>
    /// 构造 GET 请求。畸形源地址（主机 / 端口非法）在底层抛的
    /// <see cref="UriFormatException"/> 等异常，消息里可能带着完整 URL——
    /// 自定义源的 token 就在 URL 里，会被 toast / player.log 原样带出去。
    /// 单捕成通用文案，token 不进日志。
    /// </summary>
    private static HttpRequestMessage CreateGetRequest(string url)
    {
        try
        {
            return new HttpRequestMessage(HttpMethod.Get, url);
        }
        catch (Exception ex) when (ex is UriFormatException or InvalidOperationException)
        {
            throw new DanmakuException("弹幕源地址无效");
        }
    }

    /// <summary>错误详情限长，同 Android 的 MAX_ERROR_DETAIL。</summary>
    private const int MaxErrorDetail = 200;

    /// <summary>
    /// X-Error-Message 是服务器给的任意文本：去控制字符（防终端 / toast 注入）、
    /// 收首尾空白、限长，别把乱码或超长串直接甩给用户。口径同 Android 的
    /// sanitizeErrorDetail（char.IsControl 与 ISO 控制字符同范围：0x00–0x1F、0x7F–0x9F）。
    /// </summary>
    private static string SanitizeErrorDetail(string raw)
    {
        if (string.IsNullOrEmpty(raw))
        {
            return "";
        }

        var cleaned = new string(raw.Where(c => !char.IsControl(c)).ToArray()).Trim();
        return cleaned.Length > MaxErrorDetail
            ? cleaned[..MaxErrorDetail] + "…"
            : cleaned;
    }

    /// <summary>
    /// 找这一集的 episodeId。季号参与匹配：弹弹play 里每一季是独立作品
    /// （「神墓」/「神墓 第二季」/「神墓 第三季」），只按剧名搜会永远落在第一季。
    /// </summary>
    /// <param name="season">季号；未分季的目录为空。</param>
    /// <param name="absoluteEpisode">整部剧里的第几集：单作品连续编号的剧（遮天 196 话）靠它对齐。</param>
    public async Task<DanmakuMatch> MatchEpisodeAsync(string anime, int? season, int episode,
        int? absoluteEpisode, int? year, DanmakuSettings settings, string appId,
        string appSecret, CancellationToken token)
    {
        var preferYear = settings.MatchYear ? year : null;
        // 作品名本身带季，先用「剧名 + 第N季」精确搜一次：命中就不用在结果里猜。
        // 季号照旧传下去：引擎可能只把「神墓」还回来，那不能当第二季用。
        foreach (var name in SeasonNames(anime, season))
        {
            var seasonBody = await SearchAsync(name, null, settings, appId, appSecret, token)
                .ConfigureAwait(false);
            var hit = DanmakuMatcher.Select(seasonBody, name, season, episode, absoluteEpisode,
                preferYear);
            if (hit is not null)
            {
                return hit;
            }
        }

        var body = await SearchAsync(anime, null, settings, appId, appSecret, token)
            .ConfigureAwait(false);
        return DanmakuMatcher.Select(body, anime, season, episode, absoluteEpisode, preferYear)
               ?? throw new DanmakuException("弹弹play 没匹配到这一集");
    }

    /// <summary>
    /// 带季的搜索名字。弹弹play 的作品名就是「神墓 第二季」，直接搜比在结果里挑更准。
    /// 剧名里已经写了季（用户看的是「神墓 第二季」这个条目）就不再追加。
    /// </summary>
    private static IEnumerable<string> SeasonNames(string anime, int? season)
    {
        if (season is not > 0 || DanmakuMatcher.SeasonOf(anime) is not null)
        {
            yield break;
        }

        var chinese = ChineseNumber(season.Value);
        if (chinese is not null)
        {
            yield return $"{anime} 第{chinese}季";
        }

        yield return $"{anime} 第{season}季";
        yield return $"{anime} Season {season}";
    }

    /// <summary>1–20 → 一 / 十二 / 二十；超出范围返回 null（只试阿拉伯数字写法）。</summary>
    private static string? ChineseNumber(int number)
    {
        if (number is < 1 or > 20)
        {
            return null;
        }

        const string digits = "一二三四五六七八九";
        if (number < 10)
        {
            return digits[number - 1].ToString();
        }

        return number == 10
            ? "十"
            : number < 20
                ? "十" + digits[number - 11]
                : "二十";
    }

    /// <summary>
    /// 电影（剧场版）没有集号：按片名搜一次，只认 <c>type == "movie"</c> 且片名对得上的条目。
    ///
    /// 结果里常有同名 TV 动画（搜「进击的巨人」会带出「进击的巨人 剧场版」），
    /// 挂错弹幕比没有更糟，所以片名不是完全对得上就放弃。
    /// </summary>
    public async Task<int> MovieEpisodeIdAsync(string title, int? year, DanmakuSettings settings,
        string appId, string appSecret, CancellationToken token)
    {
        using var doc = ParseSearch(
            await SearchAsync(title, 1, settings, appId, appSecret, token).ConfigureAwait(false));
        if (!doc.RootElement.TryGetProperty("animes", out var animes) ||
            animes.ValueKind != JsonValueKind.Array)
        {
            throw new DanmakuException("弹弹play 库里没有这部片");
        }

        var wanted = DanmakuMatcher.Normalize(title);
        var preferYear = settings.MatchYear ? year : null;
        var ordered = DanmakuMatcher.OrderByYear(animes.EnumerateArray().ToList(), preferYear);
        foreach (var animeItem in ordered)
        {
            if (!animeItem.TryGetProperty("type", out var type) || type.GetString() != "movie")
            {
                continue;
            }

            var name = animeItem.TryGetProperty("animeTitle", out var titleElement)
                ? titleElement.GetString()
                : null;
            if (name is null || DanmakuMatcher.Normalize(name) != wanted)
            {
                continue;
            }

            if (animeItem.TryGetProperty("episodes", out var episodes) &&
                episodes.ValueKind == JsonValueKind.Array &&
                episodes.GetArrayLength() > 0 &&
                episodes[0].TryGetProperty("episodeId", out var id))
            {
                return id.GetInt32();
            }
        }

        throw new DanmakuException("弹弹play 库里没有这部片");
    }

    /// <summary>搜索接口的原始响应；<paramref name="episode"/> 为空时不带集号（要拿整部作品的集列表）。</summary>
    private async Task<string> SearchAsync(string anime, int? episode, DanmakuSettings settings,
        string appId, string appSecret, CancellationToken token)
    {
        var path = "/api/v2/search/episodes";
        var url = BaseUrlFor(settings) + path + "?anime=" + Uri.EscapeDataString(anime);
        if (episode is { } number)
        {
            url += "&episode=" + number.ToString(CultureInfo.InvariantCulture);
        }

        return await GetAsync(url, path, appId, appSecret, token, SearchLimit)
            .ConfigureAwait(false);
    }

    /// <summary>搜索结果不是 JSON 时当成「没匹配到」，别把解析异常抛给用户。</summary>
    private static JsonDocument ParseSearch(string body)
    {
        try
        {
            return JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            throw new DanmakuException("弹弹play 返回的不是 JSON");
        }
    }

    /// <summary>取一集的弹幕并解析。</summary>
    public async Task<List<DanmakuComment>> CommentsAsync(int episodeId, DanmakuSettings settings,
        string appId, string appSecret, CancellationToken token)
    {
        var path = $"/api/v2/comment/{episodeId}";
        var chConvert = settings.Normalized().Convert switch
        {
            DanmakuConvert.None => 0,
            DanmakuConvert.Traditional => 2,
            _ => 1,
        };
        var url = BaseUrlFor(settings) + path + "?withRelated=true&chConvert=" + chConvert;
        var body = await GetAsync(url, path, appId, appSecret, token, CommentLimit)
            .ConfigureAwait(false);

        var comments = DanmakuParser.Parse(body);
        if (comments.Count == 0)
        {
            throw new DanmakuException("这一集没有弹幕");
        }

        return comments;
    }

    /// <summary>手动搜索：把结果拍平成「一部片 × 一集」的候选（最多 60 条）。</summary>
    public async Task<List<DanmakuSearchResult>> SearchResultsAsync(string title, int? episode,
        int? year, DanmakuSettings settings, string appId, string appSecret,
        CancellationToken token)
    {
        var body = await SearchAsync(title, episode ?? 1, settings, appId, appSecret, token)
            .ConfigureAwait(false);
        var preferYear = settings.MatchYear ? year : null;
        return DanmakuMatcher.SearchResults(body, preferYear);
    }

    /// <summary>
    /// 检测源是否连通：任意 HTTP 响应都算「连通」（401/400 说明服务在），
    /// 超时 / DNS 失败才算不通。结果直接给用户看，不落日志。
    /// </summary>
    public async Task<string> PingAsync(string url)
    {
        var trimmed = (url ?? "").Trim().TrimEnd('/');
        var target = trimmed + "/api/v2/search/episodes?anime=test&episode=1";
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(6));
        try
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, target);
            using var response = await _http
                .SendAsync(request, HttpCompletionOption.ResponseHeadersRead, timeout.Token)
                .ConfigureAwait(false);
            if (response.Content.Headers.ContentLength is { } declared && declared > PingLimit)
            {
                return "响应过大";
            }

            var code = (int)response.StatusCode;
            return code >= 500 ? $"HTTP {code}" : $"连通（HTTP {code}）";
        }
        catch (OperationCanceledException)
        {
            return "连接超时";
        }
        catch (Exception ex) when (ex is UriFormatException or InvalidOperationException)
        {
            // 畸形地址的底层异常消息可能带着 URL（含 token）；给通用文案。
            return "地址无效";
        }
        catch (Exception ex)
        {
            return ex.Message;
        }
    }
}

/// <summary>
/// 从 `/api/v2/search/episodes` 的结果里挑出这一集。
///
/// 弹弹play 把每一季当成独立作品：搜「神墓」会依次拿到 神墓 / 神墓 第二季 /
/// 神墓 第三季。以前直接取第一个作品，S02E04 就拿到第一季第 4 话，整季错位。
/// 这里先按季给作品打分，再看作品内部怎么数集：
/// - 带季的作品（神墓 第二季）用季内集号；
/// - 不带季的作品（遮天 196 话连续编号）用整部剧的绝对集号。
/// </summary>
public static class DanmakuMatcher
{
    /// <summary>「第4季」「第十二季」「第 2 部」。</summary>
    private static readonly Regex SeasonMarker = new(
        @"第\s*([0-9]{1,2}|[一二三四五六七八九十]{1,3})\s*[季部]",
        RegexOptions.Compiled);

    /// <summary>「Season 2」「season2」。</summary>
    private static readonly Regex EnglishSeason = new(
        @"\b(?:season|series)\s*([0-9]{1,2})\b",
        RegexOptions.Compiled | RegexOptions.IgnoreCase);

    /// <summary>在搜索结果里挑出这一集；挑不到返回 null（调用方决定报错还是换名字再搜）。</summary>
    public static DanmakuMatch? Select(string body, string anime, int? season, int episode,
        int? absoluteEpisode, int? preferYear = null)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            return null;
        }

        using (doc)
        {
            if (!doc.RootElement.TryGetProperty("animes", out var animes) ||
                animes.ValueKind != JsonValueKind.Array)
            {
                return null;
            }

            var works = new List<(string Title, List<JsonElement> Episodes, int Score, int? Year)>();
            foreach (var work in animes.EnumerateArray())
            {
                if (!work.TryGetProperty("episodes", out var episodes) ||
                    episodes.ValueKind != JsonValueKind.Array)
                {
                    continue;
                }

                var list = episodes.EnumerateArray().ToList();
                if (list.Count == 0)
                {
                    continue;
                }

                var title = work.TryGetProperty("animeTitle", out var titleElement)
                    ? titleElement.GetString() ?? ""
                    : "";
                works.Add((title, list, Score(title, anime, season), YearOf(work)));
            }

            foreach (var (title, episodes, _, _) in PickPool(works, anime)
                         .OrderByDescending(item => preferYear is { } wanted
                             && item.Year is { } found
                             && Math.Abs(found - wanted) <= 1)
                         .ThenByDescending(item => item.Score))
            {
                var workSeason = SeasonOf(title);

                if (season is > 0)
                {
                    // 作品名字里写了季：必须和这一集同季，否则整季错位。
                    if (workSeason is { } marked && marked != season)
                    {
                        continue;
                    }

                    // 名字里没写季 = 整部剧连续编号：只有第一季能直接对号，
                    // 后面的季必须靠绝对集号，算不出来就别猜。
                    if (workSeason is null && season is > 1 && absoluteEpisode is not > 0)
                    {
                        continue;
                    }
                }

                // 作品名里没有季号 = 整部剧连续编号的作品，用绝对集号。
                var number = workSeason is null && absoluteEpisode is > 0
                    ? absoluteEpisode.Value
                    : episode;
                var picked = PickEpisode(episodes, number);
                if (picked is null)
                {
                    continue;
                }

                var id = picked.Value.TryGetProperty("episodeId", out var idElement)
                    ? idElement.GetInt32()
                    : 0;
                if (id <= 0)
                {
                    continue;
                }

                var episodeTitle = picked.Value.TryGetProperty("episodeTitle", out var episodeElement)
                    ? episodeElement.GetString() ?? ""
                    : "";
                return new DanmakuMatch(id, title, episodeTitle);
            }

            return null;
        }
    }

    /// <summary>
    /// 挑候选作品：结果里有和剧名对得上的，就只在这些作品里挑。
    /// 引擎偶尔会把别的作品排在前面（同名 / 同拼音），季号一对上就会整季抢走。
    /// 一个都对不上时（用英文译名搜中文作品）只能信引擎的顺序。
    /// </summary>
    private static List<(string Title, List<JsonElement> Episodes, int Score, int? Year)> PickPool(
        List<(string Title, List<JsonElement> Episodes, int Score, int? Year)> works, string anime)
    {
        var related = works.Where(item => IsRelated(item.Title, anime)).ToList();
        return related.Count > 0 ? related : works;
    }

    /// <summary>作品名和搜的剧名是不是同一部（忽略季号、标点、全半角）。</summary>
    private static bool IsRelated(string title, string anime)
    {
        var work = Normalize(TitleBase(title));
        var wanted = Normalize(TitleBase(anime));
        if (work.Length == 0 || wanted.Length == 0)
        {
            return false;
        }

        return work == wanted ||
               work.Contains(wanted, StringComparison.Ordinal) ||
               wanted.Contains(work, StringComparison.Ordinal);
    }

    /// <summary>作品名里的季号；没有季号（整部连续编号 / 剧场版）返回 null。</summary>
    public static int? SeasonOf(string title)
    {
        var match = SeasonMarker.Match(title);
        if (match.Success)
        {
            return ParseSeasonNumber(match.Groups[1].Value);
        }

        match = EnglishSeason.Match(title);
        return match.Success && int.TryParse(match.Groups[1].Value, out var number) && number > 0
            ? number
            : null;
    }

    /// <summary>片名比对：去掉空白和标点再比，全半角 / 空格差异不影响。</summary>
    public static string Normalize(string title) =>
        new(title.Where(char.IsLetterOrDigit).Select(char.ToLowerInvariant).ToArray());

    /// <summary>作品和「剧名 + 季」的贴合程度：季对上最重要，其次剧名对得上。</summary>
    private static int Score(string title, string anime, int? season)
    {
        var workSeason = SeasonOf(title);
        var baseMatches = Normalize(TitleBase(title)) == Normalize(TitleBase(anime));
        var contained = Normalize(anime).Length > 0 &&
                        Normalize(title).Contains(Normalize(anime), StringComparison.Ordinal);

        var score = 0;
        if (season is > 0 && workSeason == season)
        {
            score += 100;
        }

        if (baseMatches)
        {
            score += 30;
        }
        else if (contained)
        {
            score += 10;
        }

        if (workSeason is null)
        {
            score += 5;
        }

        if (season is > 0 && workSeason is > 0 && workSeason != season)
        {
            score -= 40;
        }

        return score;
    }

    /// <summary>去掉季号后的片名：「神墓 第二季」→「神墓」。</summary>
    private static string TitleBase(string title) =>
        SeasonMarker.Replace(EnglishSeason.Replace(title, ""), "").Trim();

    /// <summary>作品内部的第 number 集：优先标题里带「第 N 话 / 集」的，再按下标。</summary>
    private static JsonElement? PickEpisode(List<JsonElement> episodes, int number)
    {
        if (number <= 0)
        {
            return null;
        }

        foreach (var item in episodes)
        {
            var title = item.TryGetProperty("episodeTitle", out var titleElement)
                ? titleElement.GetString()
                : null;
            if (title is not null && MatchesEpisode(title, number))
            {
                return item;
            }
        }

        // 标题对不上就按下标；越界说明这个作品不是要找的那一部，换下一个。
        return number <= episodes.Count ? episodes[number - 1] : null;
    }

    /// <summary>
    /// 标题里是不是这一集。「第1」不能命中「第10」：数字后面还是数字就不算。
    /// 也兼容「第 1 集」这种中间带空格的写法。
    /// </summary>
    private static bool MatchesEpisode(string title, int episode)
    {
        var number = episode.ToString(CultureInfo.InvariantCulture);
        foreach (var prefix in new[] { "第", "第 " })
        {
            var needle = prefix + number;
            var index = 0;

            while ((index = title.IndexOf(needle, index, StringComparison.Ordinal)) >= 0)
            {
                var after = index + needle.Length;
                if (after >= title.Length || !char.IsDigit(title[after]))
                {
                    return true;
                }

                index = after;
            }
        }

        return false;
    }

    /// <summary>作品的年份；没有 / 不合法返回 null（年份只参与排序，不淘汰候选）。</summary>
    public static int? YearOf(JsonElement work)
    {
        if (!work.TryGetProperty("year", out var element))
        {
            return null;
        }

        var raw = element.ValueKind == JsonValueKind.Number
            ? element.GetRawText()
            : element.ValueKind == JsonValueKind.String
                ? element.GetString()
                : null;
        if (raw is null || raw.Length < 4 || !int.TryParse(raw[..4], out var year))
        {
            return null;
        }

        return year is >= 1900 and <= 2100 ? year : null;
    }

    /// <summary>年份优先：同年（±1）的候选排前面；一条带年份的都没有就维持原顺序。</summary>
    public static List<JsonElement> OrderByYear(List<JsonElement> animes, int? preferYear)
    {
        if (preferYear is not { } wanted)
        {
            return animes;
        }

        var matched = new List<JsonElement>();
        var rest = new List<JsonElement>();
        foreach (var anime in animes)
        {
            if (YearOf(anime) is { } year && Math.Abs(year - wanted) <= 1)
            {
                matched.Add(anime);
            }
            else
            {
                rest.Add(anime);
            }
        }

        matched.AddRange(rest);
        return matched;
    }

    /// <summary>手动搜索：把 animes 拍平成「一部片 × 一集」的候选（最多 60 条）。</summary>
    public static List<DanmakuSearchResult> SearchResults(string body, int? preferYear)
    {
        var output = new List<DanmakuSearchResult>();
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(body);
        }
        catch (JsonException)
        {
            return output;
        }

        using (doc)
        {
            if (!doc.RootElement.TryGetProperty("animes", out var animes) ||
                animes.ValueKind != JsonValueKind.Array)
            {
                return output;
            }

            foreach (var anime in OrderByYear(animes.EnumerateArray().ToList(), preferYear))
            {
                var title = anime.TryGetProperty("animeTitle", out var titleElement)
                    ? titleElement.GetString() ?? ""
                    : "";
                var year = YearOf(anime);
                if (!anime.TryGetProperty("episodes", out var episodes) ||
                    episodes.ValueKind != JsonValueKind.Array)
                {
                    continue;
                }

                foreach (var episode in episodes.EnumerateArray())
                {
                    if (!episode.TryGetProperty("episodeId", out var idElement))
                    {
                        continue;
                    }

                    var episodeTitle = episode.TryGetProperty("episodeTitle", out var titleValue)
                        ? titleValue.GetString() ?? ""
                        : "";
                    output.Add(new DanmakuSearchResult(title, year, episodeTitle,
                        idElement.GetInt32()));
                    if (output.Count >= 60)
                    {
                        return output;
                    }
                }
            }
        }

        return output;
    }

    /// <summary>阿拉伯数字或中文数字（一 … 二十）。</summary>
    private static int? ParseSeasonNumber(string raw)
    {
        if (int.TryParse(raw, NumberStyles.Integer, CultureInfo.InvariantCulture, out var number))
        {
            return number > 0 ? number : null;
        }

        const string digits = "一二三四五六七八九";
        var ten = raw.IndexOf('十');
        if (ten < 0)
        {
            if (raw.Length != 1)
            {
                return null;
            }

            var single = digits.IndexOf(raw[0]);
            return single >= 0 ? single + 1 : null;
        }

        var tens = ten == 0 ? 1 : digits.IndexOf(raw[0]) + 1;
        var ones = ten == raw.Length - 1 ? 0 : digits.IndexOf(raw[ten + 1]) + 1;
        var value = tens * 10 + ones;
        return value > 0 ? value : null;
    }
}

/// <summary>
/// 弹幕体解析。
///
/// 弹弹play v2 的 <c>/api/v2/comment</c> 现在只回 JSON
/// （<c>{"count":N,"comments":[{"p":"time,mode,color,uid","m":"text"}]}</c>），
/// 老版本回 XML（<c>&lt;i&gt;&lt;d p="time,mode,size,color,…"&gt;text&lt;/d&gt;</c>）。
/// 两种都认：开头是 <c>{</c> 就按 JSON，否则按 XML。
///
/// 之前只认 XML，接口换成 JSON 之后解析出 0 条，表现是「这一集没有弹幕」。
/// </summary>
public static class DanmakuParser
{
    public static List<DanmakuComment> Parse(string body)
    {
        var text = body.TrimStart();
        return text.StartsWith("{", StringComparison.Ordinal)
            ? ParseJson(text)
            : ParseXml(text);
    }

    /// <summary>v2 JSON：<c>p</c> 只有 4 段（时间,模式,颜色,用户），没有字号。</summary>
    private static List<DanmakuComment> ParseJson(string json)
    {
        var comments = new List<DanmakuComment>();

        try
        {
            using var doc = JsonDocument.Parse(json);
            if (!doc.RootElement.TryGetProperty("comments", out var list) ||
                list.ValueKind != JsonValueKind.Array)
            {
                return comments;
            }

            foreach (var item in list.EnumerateArray())
            {
                var raw = item.TryGetProperty("p", out var p) ? p.GetString() : null;
                var text = item.TryGetProperty("m", out var m) ? m.GetString()?.Trim() : null;
                if (raw is null || string.IsNullOrEmpty(text))
                {
                    continue;
                }

                var comment = ParseFields(raw, text);
                if (comment is not null)
                {
                    comments.Add(comment);
                }
            }
        }
        catch (JsonException)
        {
            // 不是合法 JSON 就当成没解析到，交给上层报「这一集没有弹幕」。
        }

        return comments;
    }

    private static List<DanmakuComment> ParseXml(string xml)
    {
        var comments = new List<DanmakuComment>();

        XDocument doc;
        try
        {
            doc = XDocument.Parse(xml);
        }
        catch (Exception)
        {
            return comments;
        }

        foreach (var element in doc.Descendants("d"))
        {
            var raw = element.Attribute("p")?.Value;
            if (raw is null)
            {
                continue;
            }

            var comment = ParseFields(raw, element.Value.Trim());
            if (comment is not null)
            {
                comments.Add(comment);
            }
        }

        return comments;
    }

    /// <summary>
    /// <c>p</c> 字段。XML 是 8 段（时间,模式,字号,颜色,…），JSON 是 4 段
    /// （时间,模式,颜色,用户）—— 段数不同，字号和颜色的位置也不同。
    /// </summary>
    private static DanmakuComment? ParseFields(string raw, string text)
    {
        if (text.Length == 0)
        {
            return null;
        }

        var fields = raw.Split(',');
        if (fields.Length < 4 ||
            !double.TryParse(fields[0], NumberStyles.Float, CultureInfo.InvariantCulture, out var time) ||
            !int.TryParse(fields[1], out var mode))
        {
            return null;
        }

        int size;
        int color;
        if (fields.Length >= 8)
        {
            // XML：字号在 [2]，颜色在 [3]。
            if (!int.TryParse(fields[2], out size) || !int.TryParse(fields[3], out color))
            {
                return null;
            }
        }
        else
        {
            // JSON：没有字号，颜色在 [2]。
            size = 0;
            if (!int.TryParse(fields[2], out color))
            {
                return null;
            }
        }

        return new DanmakuComment(time, mode, size, color, text);
    }
}

/// <summary>
/// 本地弹幕文件导入：xml / json / ass（ssa）。
///
/// 只在本次播放生效，不写设置。文件大小上限 20 MB，解析条数上限 10 万；
/// 排版本来只取 1000 条，这里防的是损坏 / 恶意文件。
/// </summary>
public static class DanmakuImport
{
    public const int MaxBytes = 20 * 1024 * 1024;
    private const int MaxComments = 100_000;

    private static readonly Regex TagPattern = new(@"\{[^}]*\}", RegexOptions.Compiled);
    private static readonly Regex ColorPattern = new(@"\\c&H([0-9A-Fa-f]{6})&", RegexOptions.Compiled);
    private static readonly Regex SizePattern = new(@"\\fs(\d+)", RegexOptions.Compiled);

    public static List<DanmakuComment> Parse(string fileName, byte[] bytes)
    {
        if (bytes.Length > MaxBytes)
        {
            throw new DanmakuException("文件超过 20 MB，未导入");
        }

        var text = Encoding.UTF8.GetString(bytes).TrimStart('\uFEFF');
        if (text.Length == 0)
        {
            throw new DanmakuException("文件是空的");
        }

        var extension = Path.GetExtension(fileName).TrimStart('.').ToLowerInvariant();
        var comments = extension switch
        {
            "ass" or "ssa" => ParseAss(text),
            "xml" or "json" => DanmakuParser.Parse(text),
            _ => text.Contains("[Events]", StringComparison.OrdinalIgnoreCase)
                ? ParseAss(text)
                : DanmakuParser.Parse(text),
        };

        if (comments.Count > MaxComments)
        {
            comments = comments.Take(MaxComments).ToList();
        }

        if (comments.Count == 0)
        {
            throw new DanmakuException("无法识别的弹幕文件（支持 xml / json / ass）");
        }

        return comments;
    }

    private static List<DanmakuComment> ParseAss(string text)
    {
        var output = new List<DanmakuComment>();
        foreach (var line in text.Split('\n'))
        {
            var trimmed = line.TrimStart();
            if (!trimmed.StartsWith("Dialogue:", StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            // 前 9 段是时间 / 样式 / 边距，最后一段是文本；文本里的逗号不算分隔符。
            var fields = trimmed["Dialogue:".Length..].Split(',', 10);
            if (fields.Length < 10 || AssSeconds(fields[1]) is not { } start)
            {
                continue;
            }

            var rawText = fields[9];
            var body = Clean(rawText);
            if (body.Length == 0)
            {
                continue;
            }

            var mode = rawText.Contains(@"\move(", StringComparison.Ordinal) ? 1
                : rawText.Contains(@"\an8", StringComparison.Ordinal) ? 5
                : rawText.Contains(@"\an2", StringComparison.Ordinal) ? 4
                : 1;
            var color = 0xFFFFFF;
            var colorMatch = ColorPattern.Match(rawText);
            if (colorMatch.Success
                && int.TryParse(colorMatch.Groups[1].Value, NumberStyles.HexNumber,
                    CultureInfo.InvariantCulture, out var bgr))
            {
                color = ((bgr & 0xFF) << 16) | (bgr & 0xFF00) | ((bgr >> 16) & 0xFF);
            }

            var size = 0;
            var sizeMatch = SizePattern.Match(rawText);
            if (sizeMatch.Success
                && int.TryParse(sizeMatch.Groups[1].Value, out var parsedSize))
            {
                size = Math.Clamp(parsedSize, 0, 200);
            }

            output.Add(new DanmakuComment(start, mode, size, color, body));
        }

        return output;
    }

    /// <summary>`h:mm:ss.cc` → 秒；按实际段数从右往左读。</summary>
    private static double? AssSeconds(string raw)
    {
        var parts = raw.Trim().Replace(',', '.').Split(':');
        if (parts.Length is < 2 or > 3)
        {
            return null;
        }

        if (!double.TryParse(parts[^1], NumberStyles.Float, CultureInfo.InvariantCulture,
                out var seconds)
            || !double.TryParse(parts[^2], NumberStyles.Float, CultureInfo.InvariantCulture,
                out var minutes))
        {
            return null;
        }

        var hours = 0.0;
        if (parts.Length == 3
            && !double.TryParse(parts[0], NumberStyles.Float, CultureInfo.InvariantCulture,
                out hours))
        {
            return null;
        }

        return hours * 3600 + minutes * 60 + seconds;
    }

    /// <summary>去掉 ASS 样式标签与换行转义，留纯文本给弹幕层。</summary>
    private static string Clean(string text) => TagPattern.Replace(text, "")
        .Replace(@"\N", " ")
        .Replace(@"\n", " ")
        .Replace("\r", " ")
        .Replace("\n", " ")
        .Trim();
}

/// <summary>弹幕 → 排版 Plan。滚动 / 顶部 / 底部三种，按行错开，避免同一秒叠在一起。</summary>
public static class DanmakuAss
{
    private const double Width = 1920;
    private const double Height = 1080;

    /// <summary>全片均匀取样上限：旧的 Take(3000) 把弹幕全堆在片头，后面整段是空的。</summary>
    private const int MaxComments = 1000;

    /// <summary>100% 速度下滚动弹幕的横向像素速度，平均一条约 9 秒划过一屏。</summary>
    private const double BaseScrollVelocity = 260;

    /// <summary>同一条轨道上前后两条滚动弹幕之间至少留的像素空隙。</summary>
    private const double GapWidth = 72;

    /// <summary>排版：覆盖层与 ASS 调试输出共用的唯一来源。</summary>
    public static DanmakuPlan Plan(IReadOnlyList<DanmakuComment> comments,
        DanmakuSettings settings)
        => Layout(comments, settings.Normalized()).Plan;

    public static string Build(IReadOnlyList<DanmakuComment> comments, DanmakuSettings settings)
    {
        var normalized = settings.Normalized();
        var (plan, _) = Layout(comments, normalized);
        return AssFrom(plan, normalized);
    }

    /// <summary>自检用：和 ASS 一起返回排版统计（轨道数、显示 / 丢弃条数、每条落点）。</summary>
    public static (string Ass, DanmakuLayoutStats Stats) BuildDetailed(
        IReadOnlyList<DanmakuComment> comments, DanmakuSettings settings)
    {
        var normalized = settings.Normalized();
        var (plan, stats) = Layout(comments, normalized);
        return (AssFrom(plan, normalized), stats);
    }

    /// <summary>把排版写成 ASS（自检 / 调试用；App 本身不再走 mpv 字幕轨）。</summary>
    private static string AssFrom(DanmakuPlan plan, DanmakuSettings s)
    {
        var fontName = UiFontName(s.Font);
        var alpha = (100 - Math.Clamp(s.OpacityPercent, 20, 100)) * 255 / 100;
        var sb = new StringBuilder();
        sb.AppendLine("[Script Info]");
        sb.AppendLine("ScriptType: v4.00+");
        sb.AppendLine($"PlayResX: {(int)Width}");
        sb.AppendLine($"PlayResY: {(int)Height}");
        sb.AppendLine("WrapStyle: 2");
        sb.AppendLine("ScaledBorderAndShadow: yes");
        sb.AppendLine();
        sb.AppendLine("[V4+ Styles]");
        sb.AppendLine("Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding");
        sb.AppendLine($"Style: DM,{fontName},48,&H{alpha:X2}FFFFFF,&H00FFFFFF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,{s.StrokeWidth},0,7,0,0,0,1");
        sb.AppendLine();
        sb.AppendLine("[Events]");
        sb.AppendLine("Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text");

        // 字号 / 颜色的组合就那么几种，缓存整段 {\fs..\c..}，别让 1000 条各格式化一次。
        var styleCache = new Dictionary<(int Size, int Color), string>();
        foreach (var ev in plan.Events)
        {
            var styleKey = (ev.Size, ev.Color);
            if (!styleCache.TryGetValue(styleKey, out var style))
            {
                style = "{\\fs" + ev.Size.ToString(CultureInfo.InvariantCulture)
                        + "\\c" + AssColor(ev.Color) + "}";
                styleCache[styleKey] = style;
            }

            var position = ev.Mode switch
            {
                5 => "{\\an8\\pos(" + (int)(Width / 2) + "," + (int)ev.Y + ")}",
                4 => "{\\an2\\pos(" + (int)(Width / 2) + ","
                     + (int)(ev.Y + plan.LineHeight) + ")}",
                _ => "{\\move(" + (int)Width + "," + (int)ev.Y + ","
                     + (int)-ev.TextWidth + "," + (int)ev.Y + ")}",
            };
            AppendDialogue(sb, ev.Start, ev.End, position + ev.Text, style);
        }

        return sb.ToString();
    }

    /// <summary>排版前的一条弹幕组：首条样式为准，后续重复只追加计数时刻。</summary>
    private sealed class LayoutGroup
    {
        public LayoutGroup(double start, int mode, int size, int color, string text,
            double baseWidth)
        {
            Start = start;
            Mode = mode;
            Size = size;
            Color = color;
            Text = text;
            BaseWidth = baseWidth;
            Width = baseWidth;
        }

        public double Start { get; }
        public int Mode { get; }
        public int Size { get; }
        public int Color { get; }
        public string Text { get; }
        public double BaseWidth { get; }
        public double Width { get; set; }
        public double End { get; set; }
        public List<double> MergedAt { get; } = new();
        public int MaxCount => 1 + MergedAt.Count;

        public DanmakuPlanEvent ToPlanEvent(double y)
            => new(Start, End, Mode, Text, Color, Size, y, Width,
                MergedAt.Count == 0 ? null : MergedAt.ToArray());
    }

    private static void UpdateScrollWindow(LayoutGroup group, double velocity)
    {
        var reserve = DanmakuOverlayPolicy.CountReserveWidth(group.Size, group.MaxCount);
        group.Width = group.BaseWidth + reserve;
        group.End = group.Start + (Width + group.Width) / velocity;
    }

    /// <summary>
    /// 统一轨道排版：滚动 / 顶部 / 底部共用同一份轨道。
    ///
    /// 固定弹幕通常只挂几秒，先试排滚动轨道，再落在同一时间段在屏滚动弹幕的下一行，
    /// 看起来就是「滚动在上、固定紧接在下」，既不占顶部前两行，也不会因为稀疏时
    /// 钉死在区域最底部而在中间空出一大截；没有滚动弹幕重叠时仍放最下面一行。
    /// 固定弹幕优先（每次占 4 秒），最终滚动弹幕排在时间重叠固定弹幕的上方并避开窗口；
    /// 滚动弹幕按恒定像素速度移动，同一条轨道上前后两条不会追尾。
    /// 轨道占满时丢弃这一条，不再回落到第 0 轨硬叠。
    /// </summary>
    private static (DanmakuPlan Plan, DanmakuLayoutStats Stats) Layout(
        IReadOnlyList<DanmakuComment> comments, DanmakuSettings settings)
    {
        var area = Math.Clamp(settings.AreaPercent, 10, 100);
        var scale = area / 100.0;
        // 只用画面上方这一条带：B 站的 1/4 / 半屏 / 3/4 / 全屏就是按高度收缩。
        // 区域只收缩可用高度，不再连带缩小字号——字号由单独设置控制。
        var usableHeight = Height * scale;
        var fontScale = Math.Clamp(settings.FontPercent, 70, 150) / 100.0;
        var baseLine = Math.Clamp(Math.Round(62 * fontScale), 40, 108);
        var lineHeight = Math.Clamp(
            Math.Round(baseLine * Math.Clamp(settings.LineSpacingPercent, 80, 160) / 100),
            32, 160);
        var scrollInset = Math.Clamp(Math.Round(30 * scale), 6, 30);
        var autoLanes = Math.Max(1,
            (int)((usableHeight - scrollInset - lineHeight * 0.5) / lineHeight));
        var lanes = settings.Lanes > 0 ? Math.Min(autoLanes, settings.Lanes) : autoLanes;

        var items = new List<(double Start, int Mode, int Size, int Color, string Text)>();
        foreach (var comment in Sample(comments))
        {
            if (!settings.ShowsMode(comment.Mode) || settings.Blocks(comment.Text))
            {
                continue;
            }

            var text = Sanitize(comment.Text);
            if (text.Length == 0)
            {
                continue;
            }

            // 基准字号来自弹幕本身（XML 的 25 → 50）；区域不再参与缩放，
            // 只按用户的字号设置放大 / 缩小。
            var nominal = comment.Size > 0 ? Math.Clamp(comment.Size * 2, 28, 64) : 48;
            var size = (int)Math.Clamp(Math.Round(nominal * fontScale), 20, 100);
            items.Add((Math.Max(0, comment.Time + settings.DelaySeconds),
                settings.EffectiveMode(comment.Mode), size, comment.Color, text));
        }

        // 滚动弹幕：恒定像素速度（100% 平均约 9 秒一屏，50% 更慢，200% 更快）。
        // 前一条尾巴进屏并留出空隙后，同一条轨道才放下一条；固定弹幕的 4 秒窗口整段避开。
        var velocity = BaseScrollVelocity * Math.Clamp(settings.SpeedPercent, 50, 200) / 100.0;
        var gap = GapWidth * fontScale;

        // 重复弹幕先合并成组：同一模式 + 同一文本；首条样式为准。
        // 固定弹幕按首条 4 秒窗口合并，滚动弹幕按首条在屏轨迹合并；
        // 分组在排轨道之前完成，重复项不再额外占行。
        var groups = new List<LayoutGroup>();
        var activeGroups = new Dictionary<(int Mode, string Text), LayoutGroup>();
        foreach (var item in items)
        {
            var key = (item.Mode, item.Text);
            if (settings.MergeDuplicates
                && activeGroups.TryGetValue(key, out var active)
                && item.Start <= active.End)
            {
                active.MergedAt.Add(item.Start);
                if (item.Mode is not (4 or 5))
                {
                    UpdateScrollWindow(active, velocity);
                }

                continue;
            }

            if (item.Mode is 4 or 5)
            {
                var fixedGroup = new LayoutGroup(item.Start, item.Mode, item.Size, item.Color,
                    item.Text, 0) { End = item.Start + 4 };
                activeGroups[key] = fixedGroup;
                groups.Add(fixedGroup);
                continue;
            }

            var baseWidth = item.Text.Length * item.Size * 0.95;
            var scrollGroup = new LayoutGroup(item.Start, item.Mode, item.Size, item.Color,
                item.Text, baseWidth);
            UpdateScrollWindow(scrollGroup, velocity);
            activeGroups[key] = scrollGroup;
            groups.Add(scrollGroup);
        }

        // 固定弹幕优先：先试排一次滚动轨道，看看每个固定弹幕的 4 秒窗口里
        // 滚动弹幕实际占到第几行；固定弹幕就落在它下面一行，避免稀疏时被钉死在
        // 区域最底部、在滚动和固定之间空出一大截。最终滚动排版再避开固定窗口。
        var previewLanes = PreviewScrollLanes(groups, lanes, velocity, gap);
        var fixedWindows = new List<(double Start, double End)>[lanes];
        for (var i = 0; i < lanes; i++)
        {
            fixedWindows[i] = new List<(double Start, double End)>();
        }

        var planEvents = new List<DanmakuPlanEvent>();
        var events = new List<DanmakuLayoutEvent>();
        var shown = 0;
        var dropped = 0;

        foreach (var group in groups)
        {
            if (group.Mode is not (4 or 5))
            {
                continue;
            }

            var maxScrollLane = -1;
            foreach (var item in previewLanes)
            {
                if (item.Start < group.End && item.End > group.Start)
                {
                    maxScrollLane = Math.Max(maxScrollLane, item.Lane);
                }
            }

            var fixedLane = -1;
            if (maxScrollLane >= 0)
            {
                // 优先紧接在所有在屏滚动弹幕的下方：滚动占 0..k 时固定接 k+1。
                for (var lane = maxScrollLane + 1; lane < lanes; lane++)
                {
                    if (!FixedWindowOverlaps(fixedWindows[lane], group.Start, group.End))
                    {
                        fixedLane = lane;
                        break;
                    }
                }
            }

            if (fixedLane < 0)
            {
                // 没有滚动弹幕与它重叠，或下方已被其他固定弹幕占满：
                // 仍从最下面一行往上找空轨，固定弹幕保持在下方兜底。
                for (var lane = lanes - 1; lane >= 0; lane--)
                {
                    if (!FixedWindowOverlaps(fixedWindows[lane], group.Start, group.End))
                    {
                        fixedLane = lane;
                        break;
                    }
                }
            }

            if (fixedLane < 0)
            {
                dropped++;
                continue;
            }

            var end = group.End;
            var yTop = scrollInset + fixedLane * lineHeight;
            planEvents.Add(group.ToPlanEvent(yTop));
            events.Add(new DanmakuLayoutEvent(group.Start, end, fixedLane, 0, true, 0));
            fixedWindows[fixedLane].Add((group.Start, end));
            shown++;
        }

        var scrollFreeAt = new double[lanes];
        foreach (var group in groups)
        {
            if (group.Mode is 4 or 5)
            {
                continue;
            }

            var textWidth = group.Width;
            var end = group.End;
            // 尾巴完全进屏并留出 gap 之后，才允许下一条进同一条轨道。
            var releaseAfter = (textWidth + gap) / velocity;
            // 滚动弹幕只排在和它时间重叠的固定弹幕上方（行号更小）；
            // 不能因为某行被固定弹幕占用就掉到固定弹幕下面，否则又会重新拉开空段。
            var aboveFixedLane = lanes;
            for (var lane = 0; lane < lanes; lane++)
            {
                if (FixedWindowOverlaps(fixedWindows[lane], group.Start, end))
                {
                    aboveFixedLane = lane;
                    break;
                }
            }

            var scrollLane = -1;
            for (var lane = 0; lane < aboveFixedLane; lane++)
            {
                if (scrollFreeAt[lane] > group.Start)
                {
                    continue;
                }

                scrollLane = lane;
                break;
            }

            if (scrollLane < 0)
            {
                dropped++;
                continue;
            }

            var laneY = scrollInset + scrollLane * lineHeight;
            scrollFreeAt[scrollLane] = group.Start + releaseAfter;
            planEvents.Add(group.ToPlanEvent(laneY));
            events.Add(new DanmakuLayoutEvent(group.Start, end, scrollLane, textWidth, false,
                velocity));
            shown++;
        }

        var plan = new DanmakuPlan(usableHeight, lanes, lineHeight, planEvents,
            Math.Clamp(settings.OpacityPercent, 20, 100) / 100.0, settings.StrokeWidth,
            settings.Font);
        return (plan, new DanmakuLayoutStats(lanes, shown, dropped, events));
    }

    /// <summary>
    /// 试排滚动弹幕（忽略固定弹幕）：从上往下找空轨，得到每个固定弹幕窗口里
    /// 滚动弹幕实际占到的最下面一行。只用于决定固定弹幕落在哪一行，不写进结果。
    /// </summary>
    private static List<DanmakuLayoutEvent> PreviewScrollLanes(
        List<LayoutGroup> groups, int lanes, double velocity, double gap)
    {
        var scrollFreeAt = new double[lanes];
        var result = new List<DanmakuLayoutEvent>();
        foreach (var group in groups)
        {
            if (group.Mode is 4 or 5)
            {
                continue;
            }

            var textWidth = group.Width;
            var releaseAfter = (textWidth + gap) / velocity;
            var scrollLane = -1;
            for (var lane = 0; lane < lanes; lane++)
            {
                if (scrollFreeAt[lane] <= group.Start)
                {
                    scrollLane = lane;
                    break;
                }
            }

            if (scrollLane < 0)
            {
                continue;
            }

            scrollFreeAt[scrollLane] = group.Start + releaseAfter;
            result.Add(new DanmakuLayoutEvent(group.Start, group.End, scrollLane, textWidth,
                false, velocity));
        }

        return result;
    }

    /// <summary>滚动弹幕的整段轨迹会不会撞上这条轨道上已经排好的固定弹幕。</summary>
    private static bool FixedWindowOverlaps(
        List<(double Start, double End)> windows, double start, double end)
    {
        foreach (var (windowStart, windowEnd) in windows)
        {
            if (windowStart >= end)
            {
                break;
            }

            if (windowEnd > start)
            {
                return true;
            }
        }

        return false;
    }

    /// <summary>
    /// 按时间排序后全片均匀取样，最多 <see cref="MaxComments"/> 条。
    /// 索引严格递增：不重复、时间顺序不变；Count 不够时保留全部。
    /// </summary>
    private static IEnumerable<DanmakuComment> Sample(IReadOnlyList<DanmakuComment> comments)
    {
        if (comments.Count <= MaxComments)
        {
            foreach (var comment in comments.OrderBy(c => c.Time))
            {
                yield return comment;
            }

            yield break;
        }

        var ordered = comments.OrderBy(c => c.Time).ToList();
        for (var i = 0; i < MaxComments; i++)
        {
            yield return ordered[(int)((long)i * ordered.Count / MaxComments)];
        }
    }

    private static void AppendDialogue(StringBuilder sb, double start, double end, string text,
        string style)
        => sb.AppendLine($"Dialogue: 0,{Timestamp(start)},{Timestamp(end)},DM,,0,0,0,,"
                         + style + text);

    private static string Timestamp(double seconds)
    {
        var total = Math.Max(0, seconds);
        var hours = (int)total / 3600;
        var minutes = (int)total % 3600 / 60;
        var secs = total - Math.Floor(total) + (int)total % 60;
        return string.Create(CultureInfo.InvariantCulture, $"{hours}:{minutes:00}:{secs:00.00}");
    }

    /// <summary>设置字体对应的界面字体名：ASS 调试输出与覆盖层共用，别分叉。</summary>
    public static string UiFontName(DanmakuFont font)
        => font == DanmakuFont.Serif ? "SimSun" : "Microsoft YaHei";

    /// <summary>ASS 颜色是 &amp;HAABBGGRR。</summary>
    private static string AssColor(int rgb)
    {
        var r = (rgb >> 16) & 0xFF;
        var g = (rgb >> 8) & 0xFF;
        var b = rgb & 0xFF;
        return $"&H00{b:X2}{g:X2}{r:X2}&";
    }

    /// <summary>ASS 的 {} 是样式指令、\ 是转义符；弹幕文本里全换成全角 / 全角斜线。</summary>
    private static string Sanitize(string text) => text
        .Replace("\r", " ")
        .Replace("\n", " ")
        .Replace("{", "｛")
        .Replace("}", "｝")
        .Replace("\\", "／")
        .Trim();
}
