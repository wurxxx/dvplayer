namespace DvPlayer.Services;

/// <summary>
/// HTTP 非 2xx 响应：只携带状态码，不拼响应体。风控 / 错误页返回的往往是
/// HTML，原文铺进错误行既难看也暴露内部细节；由调用方按 <see cref="Code"/>
/// 生成友好文案。
/// </summary>
public sealed class DailyHttpException : Exception
{
    public int Code { get; }

    public DailyHttpException(int code) : base($"HTTP {code}")
    {
        Code = code;
    }
}

/// <summary>
/// 每日推荐豆瓣路径的失败处理纯逻辑（与 Android 端 DiscoverApi 同口径）：
/// 失败文案、四路合并、风控冷却。不依赖 WPF 与 DTO，可被单测工程直接链用。
/// </summary>
public static class DailyDouban
{
    // MARK: 失败文案

    /// <summary>
    /// 豆瓣请求失败 → 页头文案。HTTP 错误只保留状态码、绝不拼响应体（风控页
    /// 是 HTML，铺原文既难看又暴露内部细节）；风控（403 / 418）显示为
    /// 「暂时限制访问」。
    /// </summary>
    public static string ErrorText(Exception error) => error switch
    {
        DailyHttpException { Code: 403 or 418 } => "暂时限制访问，请稍后再试",
        DailyHttpException http => $"请求失败（HTTP {http.Code}）",
        _ => string.IsNullOrWhiteSpace(error.Message) ? "请求失败" : error.Message,
    };

    /// <summary>
    /// 豆瓣四路失败合并成一条页头文案：同类错误（风控一般整个封）只说一次；
    /// 不同类分号枚举，保持原有顺序。
    /// </summary>
    public static string? CompactErrors(IEnumerable<string> errors)
    {
        var texts = new List<string>();
        foreach (var text in errors)
        {
            if (!texts.Contains(text))
            {
                texts.Add(text);
            }
        }

        return texts.Count == 0 ? null : "豆瓣：" + string.Join("；", texts);
    }

    // MARK: 风控冷却

    /// <summary>
    /// 403 / 418 后按路记录到期时间，窗口内直接跳过请求（按失败处理，页面
    /// 沿用上一份数据），避免封禁期每次打开每日推荐都四路并发打豆瓣、把封禁
    /// 越拖越长。取 30 分钟：豆瓣限流一般几十分钟内解除；按天缓存本身已把
    /// 抓取压到一天一次，冷却主要保护手动刷新与冷启动场景。内存态，进程重启
    /// 即清空。
    /// </summary>
    public static readonly TimeSpan CooldownInterval = TimeSpan.FromMinutes(30);

    private static readonly object CooldownGate = new();
    private static readonly Dictionary<string, DateTime> CooldownUntil = new();

    public static bool CoolingDown(string route, DateTime? now = null)
    {
        lock (CooldownGate)
        {
            var reference = now ?? DateTime.UtcNow;
            return CooldownUntil.TryGetValue(route, out var until) && until > reference;
        }
    }

    public static void Block(string route, DateTime? now = null)
    {
        lock (CooldownGate)
        {
            CooldownUntil[route] = (now ?? DateTime.UtcNow) + CooldownInterval;
        }
    }

    /// <summary>该路正常取回（200）：清掉冷却。</summary>
    public static void Reset(string route)
    {
        lock (CooldownGate)
        {
            CooldownUntil.Remove(route);
        }
    }

    /// <summary>仅供测试：清空全部冷却状态。</summary>
    public static void Clear()
    {
        lock (CooldownGate)
        {
            CooldownUntil.Clear();
        }
    }
}
