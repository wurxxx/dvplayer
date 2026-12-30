using DvPlayer.Services;
using Xunit;

namespace DvPlayer.DailyDoubanTests;

/// <summary>
/// 每日推荐豆瓣路径的失败处理纯逻辑：失败文案（不拼 HTML 碎片）、四路合并、
/// 风控冷却——与 Android 端 DiscoverApi / DiscoverStore 同口径。
/// </summary>
public class DailyDoubanTests
{
    private static readonly DateTime T0 = new(2023, 11, 14, 22, 13, 20, DateTimeKind.Utc);

    public DailyDoubanTests() => DailyDouban.Clear();

    // MARK: 失败文案

    [Fact]
    public void HttpErrorsMapToFriendlyTextWithoutBody()
    {
        // 风控（403 / 418）：友好文案，不带响应体。
        Assert.Equal("暂时限制访问，请稍后再试", DailyDouban.ErrorText(new DailyHttpException(403)));
        Assert.Equal("暂时限制访问，请稍后再试", DailyDouban.ErrorText(new DailyHttpException(418)));
        // 其它 HTTP 错误只报状态码。
        Assert.Equal("请求失败（HTTP 500）", DailyDouban.ErrorText(new DailyHttpException(500)));
        // 类型化异常自带的消息也只有状态码。
        Assert.Equal("HTTP 403", new DailyHttpException(403).Message);
    }

    [Fact]
    public void NonHttpErrorsKeepTheirMessage()
    {
        Assert.Equal("连接超时", DailyDouban.ErrorText(new TimeoutException("连接超时")));
        // 空 / 空白消息有兜底。
        Assert.Equal("请求失败", DailyDouban.ErrorText(new InvalidOperationException("")));
        Assert.Equal("请求失败", DailyDouban.ErrorText(new InvalidOperationException("   ")));
    }

    // MARK: 四路合并

    [Fact]
    public void CompactErrorsMergesSameKindIntoOneLine()
    {
        Assert.Null(DailyDouban.CompactErrors(Array.Empty<string>()));
        // 四路同一风控：只说一次，不连排四行。
        var blocked = new[] { "暂时限制访问，请稍后再试", "暂时限制访问，请稍后再试",
                              "暂时限制访问，请稍后再试", "暂时限制访问，请稍后再试" };
        Assert.Equal("豆瓣：暂时限制访问，请稍后再试", DailyDouban.CompactErrors(blocked));
    }

    [Fact]
    public void CompactErrorsJoinsDifferentKindsInOrder()
    {
        Assert.Equal("豆瓣：暂时限制访问，请稍后再试；连接超时",
            DailyDouban.CompactErrors(new[] { "暂时限制访问，请稍后再试", "连接超时" }));
        // 保持原有顺序。
        Assert.Equal("豆瓣：连接超时；暂时限制访问，请稍后再试",
            DailyDouban.CompactErrors(new[] { "连接超时", "暂时限制访问，请稍后再试" }));
    }

    // MARK: 风控冷却

    [Fact]
    public void CooldownBlocksRouteForThirtyMinutes()
    {
        Assert.False(DailyDouban.CoolingDown("电影", T0));
        DailyDouban.Block("电影", T0);
        // 窗口内不再重试该路。
        Assert.True(DailyDouban.CoolingDown("电影", T0 + TimeSpan.FromSeconds(1)));
        Assert.True(DailyDouban.CoolingDown("电影", T0 + DailyDouban.CooldownInterval - TimeSpan.FromSeconds(1)));
        // 到期即放行。
        Assert.False(DailyDouban.CoolingDown("电影", T0 + DailyDouban.CooldownInterval));
        // 其它路不受影响。
        Assert.False(DailyDouban.CoolingDown("剧集", T0 + TimeSpan.FromSeconds(1)));
    }

    [Fact]
    public void ResetClearsRouteCooldown()
    {
        DailyDouban.Block("电影", T0);
        Assert.True(DailyDouban.CoolingDown("电影", T0 + TimeSpan.FromSeconds(1)));
        // 成功取回后清除该路冷却。
        DailyDouban.Reset("电影");
        Assert.False(DailyDouban.CoolingDown("电影", T0 + TimeSpan.FromSeconds(1)));
    }
}
