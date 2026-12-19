using System.Diagnostics;
using System.Globalization;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using DvPlayer.Player;

namespace DvPlayer.Views;

/// <summary>
/// 弹幕覆盖层：按 <see cref="DanmakuPlan"/> 在视频上层直接画，显示帧率刷新，
/// 两次位置上报之间按锚点外推（口径与 macOS / Android 一致）。
///
/// 不再交给 libass 合成进视频帧：节奏跟显示刷新走，暂停 / seek / 倍速
/// 都不跳。只画在内容矩形里，超出部分裁掉（滚动弹幕从矩形外进出）。
///
/// 绘制路径走缓存的文字贴图：每句话按（文本, 字体, 字号, 颜色, 描边）
/// 一次性画成冻结位图，每帧只算落点 DrawImage，不再每帧对中文字形轮廓
/// 做矢量填充 + 描边（WPF 渲染线程曾被这一步吃满）。贴图按字节 / 条数
/// 双上限淘汰，窗口尺寸 / 字号变化时旧贴图自然过期。
/// </summary>
public sealed class DanmakuOverlayElement : FrameworkElement
{
    private DanmakuPlan? _plan;
    private DanmakuPlanEvent[]? _ordered;
    private DamageSlot?[]? _slotByEvent;
    private readonly List<DamageSlot> _liveSlots = new();
    private readonly List<DamageSlot> _idleSlots = new();
    private readonly List<Visual> _visuals = new();
    private int _frameSerial;
    private double _maxDuration;
    private bool _hadActive;

    /// <summary>排版结果；null = 不画。置空即停帧时钟（关闭态每帧成本归零）。</summary>
    public DanmakuPlan? Plan
    {
        get => _plan;
        set
        {
            if (!ReferenceEquals(_plan, value))
            {
                ReleaseAllLiveSlots();
                _plan = value;
                RebuildIndex();
                // 换集 / 改弹幕样式后旧贴图不再命中，立即释放，不占着 64MB 预算等淘汰。
                _sprites.Clear();
                _spriteOrder.Clear();
                _spriteBytes = 0;
                _textCache.Clear();
            }

            _hadActive = false;
            UpdateClock();
        }
    }

    /// <summary>位置采样（位置 + 墙钟锚点）。</summary>
    public DanmakuPositionSample Sample { get; set; }

    /// <summary>画面比例。</summary>
    public PlayerAspect Aspect { get; set; } = PlayerAspect.Fit;

    /// <summary>视频显示宽高比（0 = 还不知道）。</summary>
    public double VideoAspect { get; set; }

    /// <summary>一串字的几何 + 尺寸缓存：同句话反复转几何太浪费；字号跟着
    /// 窗口尺寸连续变，按 0.25 DIP 取整做缓存键。几何冻结后供生成贴图复用。</summary>
    private readonly Dictionary<(string Text, string Font, double Size), CachedText>
        _textCache = new();
    private const int CacheLimit = 2048;

    private readonly record struct CachedText(Geometry Geometry, double Width, double Height);

    /// <summary>填充画刷缓存：键是（颜色, 不透明度）合成的 ARGB，值冻结复用。</summary>
    private readonly Dictionary<int, SolidColorBrush> _brushCache = new();
    private const int BrushCacheLimit = 256;

    /// <summary>描边笔缓存：（宽度, 黑色 alpha）不变就一直复用。</summary>
    private Pen? _strokePen;
    private (double Width, int Alpha) _strokePenKey;

    /// <summary>内容矩形裁剪框：窗口尺寸不变就复用同一个冻结几何。</summary>
    private RectangleGeometry? _clipGeometry;
    private Rect _clipRect = new(double.NaN, double.NaN, double.NaN, double.NaN);

    /// <summary>贴图缓存键：一条弹幕的完整视觉属性；同键同一张位图。</summary>
    private readonly record struct SpriteKey(
        string Text, string Font, double Size, int FillArgb, double StrokeWidth,
        double DpiX, double DpiY);

    private sealed class CachedSprite
    {
        public CachedSprite(BitmapSource source, double width, double height, double pad,
            double dipWidth, double dipHeight, long bytes)
        {
            Source = source;
            Width = width;
            Height = height;
            Pad = pad;
            DipWidth = dipWidth;
            DipHeight = dipHeight;
            Bytes = bytes;
        }

        public BitmapSource Source { get; }
        public double Width { get; }
        public double Height { get; }
        public double Pad { get; }
        public double DipWidth { get; }
        public double DipHeight { get; }
        public long Bytes { get; }
        public LinkedListNode<SpriteKey>? Node { get; set; }
    }

    private readonly Dictionary<SpriteKey, CachedSprite> _sprites = new();
    private readonly LinkedList<SpriteKey> _spriteOrder = new();
    private long _spriteBytes;
    private const int SpriteCacheLimit = 2048;
    private const long SpriteCacheBudget = 64L * 1024 * 1024;

    /// <summary>帧时钟：窗口可见且有排版期间按显示刷新率重画；否则自动停。</summary>
    private bool _renderHooked;
    private bool _loaded;

    // 真机流畅度诊断：DVPLAYER_DANMAKU_TRACE=1 时每秒往 player.log 写一条采样。
    // 关闭时每帧多一次 null 判断，不改变绘制路径和节奏。
    private readonly DanmakuTrace? _trace = DanmakuTrace.Enabled ? new DanmakuTrace() : null;
    private bool _traceInRender;
    private int _traceDrawn;

    protected override void OnInitialized(EventArgs e)
    {
        base.OnInitialized(e);
        Loaded += (_, _) =>
        {
            _loaded = true;
            UpdateClock();
            Refresh();
        };
        Unloaded += (_, _) =>
        {
            _loaded = false;
            UnhookClock();
        };
    }

    /// <summary>排版 / 加载状态变化后刷新时钟挂接：有排版且窗口可见才挂。</summary>
    private void UpdateClock()
    {
        if (DanmakuOverlayPolicy.ClockShouldRun(_loaded, _plan is not null))
        {
            HookClock();
        }
        else
        {
            UnhookClock();
        }
    }

    private void HookClock()
    {
        if (_renderHooked)
        {
            return;
        }

        _renderHooked = true;
        CompositionTarget.Rendering += OnRendering;
    }

    private void UnhookClock()
    {
        if (!_renderHooked)
        {
            return;
        }

        _renderHooked = false;
        CompositionTarget.Rendering -= OnRendering;
    }

    private void OnRendering(object? sender, EventArgs e)
    {
        // 暂停时画面静止，不必重画；位置采样变了由 Refresh 主动踢一脚。
        if (Sample.Paused)
        {
            _trace?.Pause();
            return;
        }

        var callStart = _trace is null ? 0 : Stopwatch.GetTimestamp();
        _trace?.Frame();

        var seconds = CurrentSeconds();
        // 在真正出现前一两帧把后面几百毫秒的弹幕贴图分批画好，
        // 避免同一帧里突然冒出一批新弹幕时同步 RenderTargetBitmap 造成卡顿。
        var prewarmStart = _trace is null ? 0 : Stopwatch.GetTimestamp();
        PrewarmUpcoming(seconds);
        _trace?.AddPrewarm(_trace is null ? 0 : MsSince(prewarmStart));

        // 当前时间有活动弹幕，或上一帧还有没撤掉的弹幕就更新显示对象。
        // 只改每个弹幕的平移变换，不再整窗 InvalidateVisual：WPF 分层窗口
        // 走软件合成，整窗每帧重画在 2K 全屏下会把帧率压到 50fps 左右；
        // 保留视觉对象后脏区只覆盖每条弹幕自己的旧/新位置。
        if (_plan is not null || _liveSlots.Count > 0)
        {
            UpdateVisuals(seconds);
        }

        if (_trace is not null)
        {
            _trace.AddCall(MsSince(callStart));
            MaybeWriteTrace();
        }
    }

    /// <summary>提前准备未来约 0.8 秒内进入画面的弹幕贴图；每帧最多 2 张 / 3ms。</summary>
    private void PrewarmUpcoming(double seconds)
    {
        var plan = _plan;
        var events = _ordered;
        if (plan is null || events is null || events.Length == 0 ||
            ActualWidth <= 1 || ActualHeight <= 1)
        {
            return;
        }

        var rect = DanmakuRect.Content(ActualWidth, ActualHeight, Aspect, VideoAspect);
        if (rect.Width <= 1 || rect.Height <= 1)
        {
            return;
        }

        var scale = rect.Height / 1080.0;
        var outlineWidth = 2.0 * plan.StrokeWidth * scale;
        var fontName = DanmakuAss.UiFontName(plan.Font);
        var opacity = Math.Clamp(plan.Opacity, 0, 1);
        var dpi = VisualTreeHelper.GetDpi(this);
        var horizon = seconds + 0.8;

        // 找第一条尚未开始的事件。
        int lo = 0, hi = events.Length;
        while (lo < hi)
        {
            var mid = (lo + hi) / 2;
            if (events[mid].Start < seconds)
            {
                lo = mid + 1;
            }
            else
            {
                hi = mid;
            }
        }

        var started = Stopwatch.GetTimestamp();
        var made = 0;
        for (var i = lo; i < events.Length; i++)
        {
            var ev = events[i];
            if (ev.Start > horizon)
            {
                break;
            }

            var fontSize = Math.Round(ev.Size * scale * 4) / 4;
            if (fontSize < 1 || HasSprite(ev.Text, ev.Color, fontName, fontSize, outlineWidth,
                    opacity, dpi))
            {
                continue;
            }

            if (SpriteFor(ev, fontName, fontSize, outlineWidth, opacity, dpi) is not null)
            {
                made++;
            }

            if (made >= 2 ||
                (Stopwatch.GetTimestamp() - started) * 1000.0 / Stopwatch.Frequency >= 3.0)
            {
                break;
            }
        }
    }

    private bool HasSprite(string text, int rgb, string fontName, double fontSize,
        double outlineWidth, double opacity, DpiScale dpi)
    {
        var fillArgb = DanmakuOverlayPolicy.FillArgb(rgb, opacity);
        var key = new SpriteKey(text, fontName, fontSize, fillArgb, outlineWidth,
            dpi.DpiScaleX, dpi.DpiScaleY);
        return _sprites.ContainsKey(key);
    }

    /// <summary>换排版 / 换采样 / 暂停恢复时主动按当前采样时间重排一次（暂停期间也靠它刷一次）。</summary>
    public void Refresh()
    {
        if (_loaded)
        {
            UpdateVisuals(CurrentSeconds());
        }
    }

    private double CurrentSeconds()
        => Sample.DisplayPosition(DanmakuPositionSample.NowMs());

    private void RebuildIndex()
    {
        if (_plan is null || _plan.Events.Count == 0)
        {
            _ordered = null;
            _slotByEvent = null;
            _maxDuration = 0;
            return;
        }

        var ordered = new DanmakuPlanEvent[_plan.Events.Count];
        for (var i = 0; i < ordered.Length; i++)
        {
            ordered[i] = _plan.Events[i];
        }

        Array.Sort(ordered, static (a, b) => a.Start.CompareTo(b.Start));
        _ordered = ordered;
        _slotByEvent = new DamageSlot?[ordered.Length];
        var max = 0.0;
        foreach (var item in ordered)
        {
            var duration = item.End - item.Start;
            if (duration > max)
            {
                max = duration;
            }
        }

        _maxDuration = Math.Max(max, 0.001);
    }

    /// <summary>
    /// 当前时间可能落在哪些事件里：事件按 Start 排序，只有
    /// [seconds - 最长时长, seconds] 内的起点才可能还没结束。
    /// </summary>
    private (int First, int Last) ActiveRange(double seconds)
    {
        var events = _ordered;
        if (events is null || events.Length == 0)
        {
            return (0, 0);
        }

        var windowStart = seconds - _maxDuration;
        int lo = 0, hi = events.Length;
        while (lo < hi)
        {
            var mid = (lo + hi) / 2;
            if (events[mid].Start < windowStart)
            {
                lo = mid + 1;
            }
            else
            {
                hi = mid;
            }
        }

        var first = lo;
        lo = first;
        hi = events.Length;
        while (lo < hi)
        {
            var mid = (lo + hi) / 2;
            if (events[mid].Start <= seconds)
            {
                lo = mid + 1;
            }
            else
            {
                hi = mid;
            }
        }

        return (first, lo);
    }

    private bool HasActiveAt(double seconds)
    {
        var events = _ordered;
        if (events is null)
        {
            return false;
        }

        var (first, last) = ActiveRange(seconds);
        for (var i = first; i < last; i++)
        {
            if (seconds <= events[i].End)
            {
                return true;
            }
        }

        return false;
    }

    protected override int VisualChildrenCount => _visuals.Count;

    protected override Visual GetVisualChild(int index) => _visuals[index];

    protected override void OnRenderSizeChanged(SizeChangedInfo sizeInfo)
    {
        base.OnRenderSizeChanged(sizeInfo);
        Refresh();
    }

    protected override void OnDpiChanged(DpiScale oldDpi, DpiScale newDpi)
    {
        base.OnDpiChanged(oldDpi, newDpi);
        Refresh();
    }

    /// <summary>按当前采样时间更新所有活动弹幕的视觉对象（位置只改平移变换）。</summary>
    private void UpdateVisuals(double seconds)
    {
        if (_trace is null)
        {
            UpdateVisualsCore(seconds);
            return;
        }

        var started = Stopwatch.GetTimestamp();
        _traceInRender = true;
        _traceDrawn = 0;
        try
        {
            UpdateVisualsCore(seconds);
        }
        finally
        {
            _traceInRender = false;
            _trace.AddRender(MsSince(started), _traceDrawn);
        }
    }

    private void UpdateVisualsCore(double seconds)
    {
        var plan = _plan;
        var events = _ordered;
        if (plan is null || events is null || ActualWidth <= 1 || ActualHeight <= 1)
        {
            ReleaseAllLiveSlots();
            _hadActive = false;
            return;
        }

        var rect = DanmakuRect.Content(ActualWidth, ActualHeight, Aspect, VideoAspect);
        if (rect.Width <= 1 || rect.Height <= 1)
        {
            ReleaseAllLiveSlots();
            _hadActive = false;
            return;
        }

        var clip = CachedClip(rect);
        if (!ReferenceEquals(Clip, clip))
        {
            Clip = clip;
        }

        var scale = rect.Height / 1080.0;
        var (first, last) = ActiveRange(seconds);
        var opacity = Math.Clamp(plan.Opacity, 0, 1);
        // 描边以字形轮廓为中心，可见外描边是宽度的一半；和 macOS / Android 同口径。
        var outlineWidth = 2.0 * plan.StrokeWidth * scale;
        var fontName = DanmakuAss.UiFontName(plan.Font);
        var dpi = VisualTreeHelper.GetDpi(this);
        var serial = ++_frameSerial;
        var any = false;

        for (var i = first; i < last; i++)
        {
            var ev = events[i];
            if (seconds > ev.End)
            {
                continue;
            }

            // 字号跟着窗口尺寸连续变，按 0.25 DIP 取整做缓存键。
            var fontSize = Math.Round(ev.Size * scale * 4) / 4;
            if (fontSize < 1)
            {
                continue;
            }

            var sprite = SpriteFor(ev, fontName, fontSize, outlineWidth, opacity, dpi);
            if (sprite is null)
            {
                continue;
            }

            var count = ev.CountAt(seconds);
            var countLabel = DanmakuOverlayPolicy.CountLabel(count);
            CachedSprite? badge = null;
            if (countLabel is not null)
            {
                var badgeSize = Math.Max(1,
                    Math.Round(fontSize * DanmakuOverlayPolicy.CountFontScale * 4) / 4);
                badge = SpriteFor(countLabel, ev.Color, fontName, badgeSize,
                    outlineWidth * DanmakuOverlayPolicy.CountFontScale, opacity, dpi);
            }

            double x;
            double top;
            switch (ev.Mode)
            {
                case 5:
                    // 顶部：文本顶边贴轨道顶边，水平按实际字宽居中（同 \an8）。
                    x = rect.Width / 2 - sprite.Width / 2;
                    top = ev.Y * scale;
                    break;
                case 4:
                    // 底部：文本底边贴轨道底边（同 \an2），水平居中。
                    x = rect.Width / 2 - sprite.Width / 2;
                    top = (ev.Y + plan.LineHeight) * scale - sprite.Height;
                    break;
                default:
                    // 滚动：沿用排版的估算宽度做终点；顶边贴轨道顶边。
                    var estimated = ev.TextWidth * scale;
                    var progress = Math.Clamp(
                        (seconds - ev.Start) / Math.Max(ev.End - ev.Start, 0.001), 0, 1);
                    x = rect.Width - (rect.Width + estimated) * progress;
                    top = ev.Y * scale;
                    break;
            }

            var badgeX = 0.0;
            if (badge is not null)
            {
                badgeX = x + sprite.Width + fontSize * 0.16;
                if (ev.Mode is 4 or 5)
                {
                    // 固定弹幕居中时计数只能往右长：超宽时贴住内容右边，保证数字不丢。
                    badgeX = Math.Min(badgeX, rect.Width - badge.Width - 1);
                }
            }

            // 排版落点都在内容矩形局部坐标里算，绘制前统一换算成窗口坐标，
            // 否则留黑边时弹幕会按窗口左上角偏移进黑边被裁掉。
            var (drawX, drawY) = DanmakuRect.ToWindow(x, top, rect);
            var slot = AcquireSlot(i);
            slot.Stamp = serial;

            var key = new VisualKey(i, fontName, fontSize, outlineWidth, opacity,
                countLabel ?? "", rect.Width, dpi.DpiScaleX, dpi.DpiScaleY);
            if (!slot.HasKey || slot.Key != key)
            {
                using (var dc = slot.Visual.RenderOpen())
                {
                    dc.DrawImage(sprite.Source,
                        new Rect(0, 0, sprite.DipWidth, sprite.DipHeight));
                    if (badge is not null)
                    {
                        // 视觉原点 = 正文贴图左上角；计数贴图按同样的相对偏移画进去。
                        var localX = badgeX - x + sprite.Pad - badge.Pad;
                        var localY = sprite.Pad - badge.Pad;
                        dc.DrawImage(badge.Source,
                            new Rect(localX, localY, badge.DipWidth, badge.DipHeight));
                    }
                }

                slot.Key = key;
                slot.HasKey = true;
            }

            slot.Transform.X = drawX - sprite.Pad;
            slot.Transform.Y = drawY - sprite.Pad;
            _traceDrawn += badge is null ? 1 : 2;
            any = true;
        }

        for (var s = _liveSlots.Count - 1; s >= 0; s--)
        {
            var slot = _liveSlots[s];
            if (slot.Stamp == serial)
            {
                continue;
            }

            ReleaseSlot(slot);
            _liveSlots.RemoveAt(s);
        }

        _hadActive = any;
    }

    private DamageSlot AcquireSlot(int eventIndex)
    {
        var map = _slotByEvent!;
        var slot = map[eventIndex];
        if (slot is not null)
        {
            return slot;
        }

        if (_idleSlots.Count > 0)
        {
            slot = _idleSlots[^1];
            _idleSlots.RemoveAt(_idleSlots.Count - 1);
        }
        else
        {
            slot = new DamageSlot();
        }

        slot.EventIndex = eventIndex;
        slot.Stamp = 0;
        slot.HasKey = false;
        map[eventIndex] = slot;
        _liveSlots.Add(slot);
        AddVisualChild(slot.Visual);
        _visuals.Add(slot.Visual);
        return slot;
    }

    private void ReleaseSlot(DamageSlot slot)
    {
        RemoveVisualChild(slot.Visual);
        _visuals.Remove(slot.Visual);
        var map = _slotByEvent;
        if (map is not null && slot.EventIndex >= 0 && slot.EventIndex < map.Length &&
            ReferenceEquals(map[slot.EventIndex], slot))
        {
            map[slot.EventIndex] = null;
        }

        slot.EventIndex = -1;
        slot.HasKey = false;
        _idleSlots.Add(slot);
    }

    private void ReleaseAllLiveSlots()
    {
        for (var i = 0; i < _liveSlots.Count; i++)
        {
            var slot = _liveSlots[i];
            RemoveVisualChild(slot.Visual);
            var map = _slotByEvent;
            if (map is not null && slot.EventIndex >= 0 && slot.EventIndex < map.Length &&
                ReferenceEquals(map[slot.EventIndex], slot))
            {
                map[slot.EventIndex] = null;
            }

            slot.EventIndex = -1;
            slot.HasKey = false;
            _idleSlots.Add(slot);
        }

        _liveSlots.Clear();
        _visuals.Clear();
    }

    /// <summary>
    /// 取一条弹幕的缓存贴图；没有就按冻结几何画一次到 Pbgra32 位图。
    /// 位图按物理像素 1:1 缓存，绘制时用相同尺寸落点，避免缩放糊字。
    /// </summary>
    private CachedSprite? SpriteFor(DanmakuPlanEvent ev, string fontName, double fontSize,
        double outlineWidth, double opacity, DpiScale dpi)
        => SpriteFor(ev.Text, ev.Color, fontName, fontSize, outlineWidth, opacity, dpi);

    private CachedSprite? SpriteFor(string text, int rgb, string fontName, double fontSize,
        double outlineWidth, double opacity, DpiScale dpi)
    {
        var fillArgb = DanmakuOverlayPolicy.FillArgb(rgb, opacity);
        var key = new SpriteKey(text, fontName, fontSize, fillArgb, outlineWidth,
            dpi.DpiScaleX, dpi.DpiScaleY);
        if (_sprites.TryGetValue(key, out var cached))
        {
            Touch(cached);
            return cached;
        }

        var traceStart = _trace is null ? 0 : Stopwatch.GetTimestamp();
        var formatted = CachedFor(fontName, text, fontSize, dpi.PixelsPerDip);
        if (formatted.Width <= 0 || formatted.Height <= 0)
        {
            return null;
        }

        var pad = Math.Max(1.0, outlineWidth / 2 + 1.0);
        var logicalWidth = formatted.Width + pad * 2;
        var logicalHeight = formatted.Height + pad * 2;
        var pixelWidth = Math.Max(1, (int)Math.Ceiling(logicalWidth * dpi.DpiScaleX));
        var pixelHeight = Math.Max(1, (int)Math.Ceiling(logicalHeight * dpi.DpiScaleY));
        // 异常超长弹幕（几千字 / 4K 全屏）不生成超大贴图，避免一次占满缓存或渲染失败。
        if ((long)pixelWidth * pixelHeight * 4 > SpriteCacheBudget)
        {
            return null;
        }

        var fill = FillFor(rgb, opacity);
        var stroke = outlineWidth > 0 ? StrokePenFor(outlineWidth, opacity) : null;
        var visual = new DrawingVisual();
        using (var dc = visual.RenderOpen())
        {
            dc.PushTransform(new TranslateTransform(pad, pad));
            if (stroke is not null)
            {
                dc.DrawGeometry(null, stroke, formatted.Geometry);
            }

            dc.DrawGeometry(fill, null, formatted.Geometry);
            dc.Pop();
        }

        var bitmap = new RenderTargetBitmap(pixelWidth, pixelHeight,
            96.0 * dpi.DpiScaleX, 96.0 * dpi.DpiScaleY, PixelFormats.Pbgra32);
        bitmap.Render(visual);
        bitmap.Freeze();
        if (_trace is not null)
        {
            _trace.AddSprite(MsSince(traceStart), pixelWidth, pixelHeight, _traceInRender);
        }

        var made = new CachedSprite(bitmap, formatted.Width, formatted.Height, pad,
            pixelWidth / dpi.DpiScaleX, pixelHeight / dpi.DpiScaleY,
            (long)pixelWidth * pixelHeight * 4);
        made.Node = _spriteOrder.AddLast(key);
        _sprites[key] = made;
        _spriteBytes += made.Bytes;
        TrimSpriteCache();
        return made;
    }

    private void Touch(CachedSprite cached)
    {
        if (cached.Node is { } node && node.List is not null && _spriteOrder.Last != node)
        {
            _spriteOrder.Remove(node);
            _spriteOrder.AddLast(node);
        }
    }

    private void TrimSpriteCache()
    {
        while (_spriteOrder.First is { } first &&
               (_spriteBytes > SpriteCacheBudget || _sprites.Count > SpriteCacheLimit) &&
               _sprites.Count > 1)
        {
            _spriteOrder.RemoveFirst();
            if (_sprites.Remove(first.Value, out var removed))
            {
                _spriteBytes -= removed.Bytes;
                removed.Node = null;
            }
        }
    }

    /// <summary>一串字的几何 + 尺寸；缓存复用，几何冻结后直接共享（不克隆）。</summary>
    private CachedText CachedFor(string fontName, string text, double fontSize,
        double pixelsPerDip)
    {
        var key = (text, fontName, fontSize);
        if (_textCache.TryGetValue(key, out var cached))
        {
            return cached;
        }

        var ft = new FormattedText(text, CultureInfo.GetCultureInfo("zh-CN"),
            FlowDirection.LeftToRight,
            new Typeface(new FontFamily(fontName), FontStyles.Normal, FontWeights.Normal,
                FontStretches.Normal),
            fontSize, Brushes.Black, pixelsPerDip);
        var made = new CachedText(ft.BuildGeometry(new Point(0, 0)),
            ft.WidthIncludingTrailingWhitespace, ft.Height);
        made.Geometry.Freeze();
        if (_textCache.Count >= CacheLimit)
        {
            _textCache.Clear();
        }

        _textCache[key] = made;
        return made;
    }

    /// <summary>填充画刷：按（颜色, 不透明度）的 ARGB 键缓存，冻结复用。</summary>
    private SolidColorBrush FillFor(int rgb, double opacity)
    {
        var argb = DanmakuOverlayPolicy.FillArgb(rgb, opacity);
        if (_brushCache.TryGetValue(argb, out var brush))
        {
            return brush;
        }

        var made = new SolidColorBrush(Color.FromArgb(
            (byte)(argb >> 24), (byte)(argb >> 16), (byte)(argb >> 8), (byte)argb));
        made.Freeze();
        if (_brushCache.Count >= BrushCacheLimit)
        {
            _brushCache.Clear();
        }

        _brushCache[argb] = made;
        return made;
    }

    /// <summary>描边笔：宽度或 alpha 变了才重建，否则复用同一支冻结笔。</summary>
    private Pen StrokePenFor(double width, double opacity)
    {
        var alpha = (byte)(Math.Clamp(opacity, 0, 1) * 255);
        if (_strokePen is not null && _strokePenKey == (width, alpha))
        {
            return _strokePen;
        }

        var pen = new Pen(FillFor(0x000000, opacity), width);
        pen.Freeze();
        _strokePen = pen;
        _strokePenKey = (width, alpha);
        return pen;
    }

    /// <summary>内容矩形裁剪几何：矩形不变就复用。</summary>
    private Geometry CachedClip(DanmakuContentRect rect)
    {
        var next = new Rect(rect.OffsetX, rect.OffsetY, rect.Width, rect.Height);
        if (_clipGeometry is null || _clipRect != next)
        {
            _clipGeometry = new RectangleGeometry(next);
            _clipGeometry.Freeze();
            _clipRect = next;
        }

        return _clipGeometry;
    }

    /// <summary>一条在屏弹幕的保留视觉：内容（正文贴图 + 可选计数贴图）只在内容变化时重画，
    /// 每帧只改 <see cref="Transform"/> 的平移，WPF 只需合成旧/新位置两块脏区。</summary>
    private sealed class DamageSlot
    {
        public DamageSlot()
        {
            Transform = new TranslateTransform();
            Visual = new DrawingVisual { Transform = Transform };
        }

        public DrawingVisual Visual { get; }
        public TranslateTransform Transform { get; }
        public int EventIndex = -1;
        public int Stamp;
        public bool HasKey;
        public VisualKey Key;
    }

    private readonly record struct VisualKey(int EventIndex, string FontName, double FontSize,
        double OutlineWidth, double Opacity, string Badge, double RectWidth,
        double DpiX, double DpiY);

    private static double MsSince(long start)
        => (Stopwatch.GetTimestamp() - start) * 1000.0 / Stopwatch.Frequency;

    /// <summary>诊断采样满 1 秒就写一行 player.log，并把统计清零。</summary>
    private void MaybeWriteTrace()
    {
        var trace = _trace;
        if (trace is null)
        {
            return;
        }

        var now = Stopwatch.GetTimestamp();
        var elapsed = (now - trace.WindowStartTick) * 1000.0 / Stopwatch.Frequency;
        if (elapsed < 1000)
        {
            return;
        }

        var dpi = VisualTreeHelper.GetDpi(this);
        var rect = DanmakuRect.Content(ActualWidth, ActualHeight, Aspect, VideoAspect);
        var window = Window.GetWindow(this);
        var line = trace.Snapshot(elapsed, dpi.DpiScaleX, dpi.DpiScaleY,
            ActualWidth, ActualHeight, rect, (int)(RenderCapability.Tier >> 16),
            window?.AllowsTransparency == true, _sprites.Count, _spriteBytes);
        DvPlayer.Services.Trace.Write(line);
        trace.ResetCounters(now);
    }

    /// <summary>诊断数据；字段和列表只在 DVPLAYER_DANMAKU_TRACE=1 时分配。</summary>
    private sealed class DanmakuTrace
    {
        public static readonly bool Enabled = string.Equals(
            Environment.GetEnvironmentVariable("DVPLAYER_DANMAKU_TRACE"), "1",
            StringComparison.Ordinal);

        public long WindowStartTick = Stopwatch.GetTimestamp();
        private long _lastFrameTick;
        private bool _paused;

        private readonly List<double> _intervals = new();
        private readonly List<double> _calls = new();
        private readonly List<double> _renders = new();
        private readonly List<double> _prewarms = new();
        private readonly List<double> _sprites = new();

        public int Frames { get; private set; }
        public int Renders { get; private set; }
        public int ActiveSum { get; private set; }
        public int ActiveMax { get; private set; }
        public int DrawSum { get; private set; }
        public int Misses { get; private set; }
        public int RenderMisses { get; private set; }
        public int SpriteMaxW { get; private set; }
        public int SpriteMaxH { get; private set; }
        public double RenderMaxMs { get; private set; }
        public double CallMaxMs { get; private set; }
        public double PrewarmMaxMs { get; private set; }
        public double SpriteMaxMs { get; private set; }

        public void Frame()
        {
            _paused = false;
            var now = Stopwatch.GetTimestamp();
            if (_lastFrameTick != 0)
            {
                _intervals.Add((now - _lastFrameTick) * 1000.0 / Stopwatch.Frequency);
            }

            _lastFrameTick = now;
            Frames++;
        }

        public void Pause()
        {
            if (_paused)
            {
                return;
            }

            _paused = true;
            _lastFrameTick = 0;
            ResetCounters(Stopwatch.GetTimestamp());
        }

        public void AddCall(double ms)
        {
            CallMaxMs = Math.Max(CallMaxMs, ms);
            _calls.Add(ms);
        }

        public void AddPrewarm(double ms)
        {
            PrewarmMaxMs = Math.Max(PrewarmMaxMs, ms);
            _prewarms.Add(ms);
        }

        public void AddRender(double ms, int drawn)
        {
            Renders++;
            ActiveSum += drawn;
            ActiveMax = Math.Max(ActiveMax, drawn);
            DrawSum += drawn;
            RenderMaxMs = Math.Max(RenderMaxMs, ms);
            _renders.Add(ms);
        }

        public void AddSprite(double ms, int pixelWidth, int pixelHeight, bool inRender)
        {
            Misses++;
            if (inRender)
            {
                RenderMisses++;
            }

            SpriteMaxMs = Math.Max(SpriteMaxMs, ms);
            SpriteMaxW = Math.Max(SpriteMaxW, pixelWidth);
            SpriteMaxH = Math.Max(SpriteMaxH, pixelHeight);
            _sprites.Add(ms);
        }

        public void ResetCounters(long now)
        {
            WindowStartTick = now;
            Frames = Renders = ActiveSum = ActiveMax = DrawSum = 0;
            Misses = RenderMisses = SpriteMaxW = SpriteMaxH = 0;
            RenderMaxMs = CallMaxMs = PrewarmMaxMs = SpriteMaxMs = 0;
            _intervals.Clear();
            _calls.Clear();
            _renders.Clear();
            _prewarms.Clear();
            _sprites.Clear();
        }

        public string Snapshot(double elapsedMs, double dpiX, double dpiY,
            double width, double height, DanmakuContentRect rect, int tier,
            bool layered, int cacheCount, long cacheBytes)
        {
            var avg = static (List<double> list) =>
                list.Count == 0 ? 0 : list.Sum() / list.Count;
            var max = static (List<double> list) =>
                list.Count == 0 ? 0 : list.Max();
            var percentile = (List<double> list, double q) =>
            {
                if (list.Count == 0)
                {
                    return 0;
                }

                var sorted = list.ToArray();
                Array.Sort(sorted);
                var index = Math.Clamp((int)Math.Ceiling(q * sorted.Length) - 1, 0,
                    sorted.Length - 1);
                return sorted[index];
            };

            var fps = Frames * 1000.0 / Math.Max(elapsedMs, 1);
            var activeAvg = Renders == 0 ? 0 : (double)ActiveSum / Renders;
            return FormattableString.Invariant($"danmaku trace: ms={elapsedMs:0} frames={Frames} fps={fps:0.0} dt_p50={percentile(_intervals, 0.5):0.0} dt_p95={percentile(_intervals, 0.95):0.0} dt_max={percentile(_intervals, 1):0.0} call_avg={avg(_calls):0.00} call_max={CallMaxMs:0.0} render_ms={Renders} avg={avg(_renders):0.00} max={RenderMaxMs:0.0} prewarm_avg={avg(_prewarms):0.00} max={PrewarmMaxMs:0.0} active_avg={activeAvg:0.0} active_max={ActiveMax} draw_avg={(Renders == 0 ? 0 : (double)DrawSum / Renders):0.0} sprite_miss={Misses} sprite_render_miss={RenderMisses} sprite_ms_avg={avg(_sprites):0.0} sprite_ms_max={SpriteMaxMs:0.0} sprite_px_max={SpriteMaxW}x{SpriteMaxH} cache={cacheCount}/{cacheBytes / (1024.0 * 1024.0):0.0}MB dpi={dpiX:0.0}x{dpiY:0.0} dip={width:0}x{height:0} phys={width * dpiX:0}x{height * dpiY:0} rect={rect.Width:0}x{rect.Height:0}@({rect.OffsetX:0},{rect.OffsetY:0}) tier={tier} layered={layered}");
        }
    }
}