using System;
using System.Windows.Controls;

namespace DvPlayer.Controls;

/// <summary>
/// 沉浸式大图页（首页 / 媒体详情）的顶栏底色滚动感知契约（item 222）。
///
/// 这些页正文从窗口顶起排、顶栏浮在大图上；外壳（MainWindow）靠本契约
/// 决定顶栏半透明底色 TopBarBackground 的显隐：hero 还露着时完全透明
/// （顶栏融进大图），滚过阈值才淡入底色。非沉浸页不实现本契约，
/// 底色照旧常显。
/// </summary>
public interface ITopBarScrollAware
{
    /// <summary>
    /// hero 滚动越过 / 回到阈值时触发：true = 显示顶栏半透明底色，
    /// false = 完全透明。MainWindow 拿它做 180ms 的透明度淡入淡出。
    /// </summary>
    event Action<bool>? TopBarBackgroundVisibilityChanged;

    /// <summary>
    /// 切页 / GoBack 后外壳拉取「当前该不该显示顶栏底色」。实现必须同时
    /// 把追踪器内部状态对齐到当前滚动位置（页面是 KeepAlive 复用的，
    /// 滚动偏移可能随实例保留），否则后续滚动变化会漏报事件。
    /// </summary>
    bool SyncTopBarBackgroundState();
}

/// <summary>
/// 顶栏底色滚动感知追踪器：盯 hero 页的滚动容器，滚动偏移超过阈值
/// （hero 高度 × <see cref="ThresholdRatio"/>，即 hero 隐藏了一大半）
/// 就向外壳报「该显示顶栏底色」，滚回来再报「收掉」。
///
/// 阈值取 hero 高度 × 0.55 而不是「hero 底缘接近顶栏底缘」（heroH − 52）：
/// 后者要等 hero 几乎全隐藏（约 87%）底色才出来，顶栏早已压在正文内容上，
/// 出现得太晚。0.55 落在 Owner 建议的 0.5–0.6 档（item 222：「hero 图
/// 隐藏了一大半后才显示」）。hero 高度以各页的 hero 块为准（首页 HeroShell、
/// 详情 HeroRoot），三页口径一致。
/// </summary>
public sealed class TopBarScrollBand
{
    /// <summary>阈值 = hero 高度 × 该比例（item 222：hero 隐藏一大半才显底色）。</summary>
    public const double ThresholdRatio = 0.55;

    private readonly ScrollViewer _scroller;
    private readonly Func<double> _heroHeight;
    private bool _visible;
    private bool? _forced;
    private bool _attached;

    public TopBarScrollBand(ScrollViewer scroller, Func<double> heroHeight)
    {
        _scroller = scroller;
        _heroHeight = heroHeight;
    }

    /// <summary>显隐状态变化（MainWindow 驱动 TopBarBackground 的透明度）。</summary>
    public event Action<bool>? VisibilityChanged;

    /// <summary>开始盯滚动容器（页面构造时调一次即可，重复调无副作用）。</summary>
    public void Attach()
    {
        if (_attached)
        {
            return;
        }

        _attached = true;
        _scroller.ScrollChanged += OnScrollChanged;
    }

    /// <summary>
    /// 强制固定状态（null = 交还给滚动驱动）：首页的「我的媒体 / 库内网格」
    /// 模式没有 hero，顶栏底色维持原样常显，不参与滚动感知。
    /// </summary>
    public void SetForced(bool? forced)
    {
        if (_forced == forced)
        {
            return;
        }

        _forced = forced;
        RaiseIfChanged();
    }

    /// <summary>
    /// 重算当前显隐并对齐内部状态（切页后外壳拉取、hero 高度变化后调用），
    /// 返回「该不该显示顶栏底色」。对齐而不发事件：切页时外壳自己摆值，
    /// 不需要再走一遍淡入动画。
    /// </summary>
    public bool Sync()
    {
        _visible = ComputeVisible();
        return _visible;
    }

    /// <summary>hero 高度变了（窗口改尺寸等）后重判：状态翻转才发事件。</summary>
    public void Reevaluate() => RaiseIfChanged();

    private void OnScrollChanged(object sender, ScrollChangedEventArgs e) => RaiseIfChanged();

    private bool ComputeVisible()
    {
        if (_forced is { } forced)
        {
            return forced;
        }

        var hero = _heroHeight();
        // hero 还没布局出来（冷启动第一帧）：视为停在顶部，不显底色。
        return hero > 0 && _scroller.VerticalOffset > hero * ThresholdRatio;
    }

    private void RaiseIfChanged()
    {
        var next = ComputeVisible();
        if (next == _visible)
        {
            return;
        }

        _visible = next;
        VisibilityChanged?.Invoke(next);
    }
}
