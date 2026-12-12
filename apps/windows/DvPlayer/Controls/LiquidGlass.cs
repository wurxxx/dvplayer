using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using DvPlayer.Shaders;

namespace DvPlayer.Controls;

/// <summary>
/// 窗内磨砂毛玻璃（液态玻璃）控件——item 261 续（2026-12-12）Owner 真机反馈
/// 「毛玻璃效果感觉不够糊」→ 加颗粒版仍「效果不行」后，按 Ack-Hunter-Lee/
/// wpf-liquid-glass（MIT）的思路重做并抽成可复用控件：顶栏磨玻璃先用，以后
/// 弹层 / 卡片 / 播放浮层要同款玻璃直接摆一个控件即可。
///
/// 三层叠（顺序同上游 GlassInWindow 示例）：
///   1. 磨砂材质层：<see cref="GlassBitmap"/>（背景的低清截图）按
///      <see cref="FrostRadius"/> 在控件内做 clamp-to-edge 分离盒模糊（×3 近似
///      高斯）。用代码模糊而非 BlurEffect：BlurEffect 在元素边界外按透明采样
///      会边缘羽化，顶栏贴窗口顶、上缘没得扩边救（上游靠 -20 扩边 + 裁剪救，
///      窗顶救不了）；代码模糊钳边不羽化、也不拉伸错位。上游同样明确磨砂不进
///      shader 内做（半径 &gt;3px 手动采样会重影），模糊必须在背景层。
///   2. 液态玻璃 shader 层：<see cref="GlassyEffect"/>（HLSL vendored，隐式输入
///      = 本层渲染 = 磨砂位图）做边缘折射（凸剖面 + 斯涅尔）+ 顶光高光 + 宽缓
///      暗角——玻璃的「厚度感 / 透镜边」都来自这层，Owner 要的磨砂观感主来源。
///   3. tint sibling 层：<see cref="TintBrush"/> 可读性 veil，不进 shader（无自
///      反馈），叠在玻璃上；用哪本色板键由调用方定（控件不立 tint 键）。
///
/// 几何同步：shader 的 TextureSize / GlassCenter / GlassSize 按控件实际设备像素
/// 摆（SizeChanged / Loaded 重摆）；<see cref="Border.CornerRadius"/> 同步进
/// shader——WPF 圆角是几何裁剪，shader 圆角不同步会在四角出楔形伪影（上游
/// 已知坑）。BezelWidth / GlassThickness 等物理参数控件按 DIP 收，进 shader
/// 前乘 DPI（shader 内当 px 用）。
///
/// 调用方契约：GlassBitmap 由调用方节流刷新摆上来（顶栏 = 120ms RenderTargetBitmap
/// 捕获，见 MainWindow.CaptureTopBarGlass）；控件自身不抓屏、不持定时器。
/// </summary>
public sealed class LiquidGlass : Border
{
    static LiquidGlass()
    {
        // CornerRadius 是 Border 的属性：挂回调把圆角同步进 shader。
        CornerRadiusProperty.OverrideMetadata(typeof(LiquidGlass),
            new FrameworkPropertyMetadata(new CornerRadius(0.0), OnCornerRadiusChanged));
    }

    private static void OnCornerRadiusChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((LiquidGlass)d).SyncShaderGeometry();

    // ---------------------------------------------------------------- 磨砂材质

    /// <summary>磨砂来源位图（背景的低清截图；调用方节流刷新摆上来）。</summary>
    public static readonly DependencyProperty GlassBitmapProperty =
        DependencyProperty.Register(nameof(GlassBitmap), typeof(ImageSource), typeof(LiquidGlass),
            new UIPropertyMetadata(null, OnGlassBitmapChanged));

    private static void OnGlassBitmapChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((LiquidGlass)d).RefreshFrost();

    public ImageSource? GlassBitmap
    {
        get => (ImageSource?)GetValue(GlassBitmapProperty);
        set => SetValue(GlassBitmapProperty, value);
    }

    /// <summary>磨砂半径（DIP）：0 = 位图原样（调用方已糊好）；&gt;0 = 控件模糊。</summary>
    public static readonly DependencyProperty FrostRadiusProperty =
        DependencyProperty.Register(nameof(FrostRadius), typeof(double), typeof(LiquidGlass),
            new UIPropertyMetadata(0.0, OnFrostRadiusChanged));

    private static void OnFrostRadiusChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((LiquidGlass)d).RefreshFrost();

    public double FrostRadius
    {
        get => (double)GetValue(FrostRadiusProperty);
        set => SetValue(FrostRadiusProperty, value);
    }

    // ---------------------------------------------------------------- tint 层

    /// <summary>tint sibling 层画刷（可读性 veil；调用方给色板键）。</summary>
    public static readonly DependencyProperty TintBrushProperty =
        DependencyProperty.Register(nameof(TintBrush), typeof(Brush), typeof(LiquidGlass),
            new UIPropertyMetadata(null, OnTintBrushChanged));

    private static void OnTintBrushChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((LiquidGlass)d)._tintHost.Background = (Brush?)e.NewValue;

    public Brush? TintBrush
    {
        get => (Brush?)GetValue(TintBrushProperty);
        set => SetValue(TintBrushProperty, value);
    }

    // ---------------------------------------------------------------- shader 观感参数

    /// <summary>边缘高光（0~100 → EdgeHighlight）。</summary>
    public static readonly DependencyProperty EdgeGlowProperty =
        DependencyProperty.Register(nameof(EdgeGlow), typeof(float), typeof(LiquidGlass),
            new UIPropertyMetadata(100.0f, OnShaderParamChanged));

    public float EdgeGlow
    {
        get => (float)GetValue(EdgeGlowProperty);
        set => SetValue(EdgeGlowProperty, value);
    }

    /// <summary>边缘阴影（0~100 → EdgeDarkness）。</summary>
    public static readonly DependencyProperty EdgeShadowProperty =
        DependencyProperty.Register(nameof(EdgeShadow), typeof(float), typeof(LiquidGlass),
            new UIPropertyMetadata(40.0f, OnShaderParamChanged));

    public float EdgeShadow
    {
        get => (float)GetValue(EdgeShadowProperty);
        set => SetValue(EdgeShadowProperty, value);
    }

    /// <summary>磨砂材料不透明度（0~1，中心值；边缘渐变到 1 全不透明）。</summary>
    public static readonly DependencyProperty FrostAlphaProperty =
        DependencyProperty.Register(nameof(FrostAlpha), typeof(float), typeof(LiquidGlass),
            new UIPropertyMetadata(1.0f, OnShaderParamChanged));

    public float FrostAlpha
    {
        get => (float)GetValue(FrostAlphaProperty);
        set => SetValue(FrostAlphaProperty, value);
    }

    /// <summary>折射斜面带宽（DIP）：越宽玻璃越「厚」、透镜边越明显。</summary>
    public static readonly DependencyProperty BezelWidthDipProperty =
        DependencyProperty.Register(nameof(BezelWidthDip), typeof(double), typeof(LiquidGlass),
            new UIPropertyMetadata(14.0, OnGeometryChanged));

    public double BezelWidthDip
    {
        get => (double)GetValue(BezelWidthDipProperty);
        set => SetValue(BezelWidthDipProperty, value);
    }

    /// <summary>玻璃厚度（DIP）：决定边缘位移量级。</summary>
    public static readonly DependencyProperty GlassThicknessDipProperty =
        DependencyProperty.Register(nameof(GlassThicknessDip), typeof(double), typeof(LiquidGlass),
            new UIPropertyMetadata(24.0, OnGeometryChanged));

    public double GlassThicknessDip
    {
        get => (double)GetValue(GlassThicknessDipProperty);
        set => SetValue(GlassThicknessDipProperty, value);
    }

    private static void OnShaderParamChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((LiquidGlass)d).SyncShaderGeometry();

    private static void OnGeometryChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((LiquidGlass)d).SyncShaderGeometry();

    // ---------------------------------------------------------------- 内部结构

    private readonly Image _glassImage;
    private readonly GlassyEffect _shader;
    private readonly Border _tintHost;
    private bool _frostPending;

    public LiquidGlass()
    {
        ClipToBounds = true;

        _shader = new GlassyEffect { RefractiveIndex = 1.5f };
        _glassImage = new Image { Stretch = Stretch.Fill, IsHitTestVisible = false };
        _tintHost = new Border { IsHitTestVisible = false };

        // 磨砂位图铺满控件 + shader（隐式输入 = 本 Border 渲染 = 磨砂位图）。
        var glassBorder = new Border
        {
            Child = _glassImage,
            Effect = _shader,
            IsHitTestVisible = false,
        };

        var grid = new Grid();
        grid.Children.Add(glassBorder);
        grid.Children.Add(_tintHost);
        Child = grid;

        SizeChanged += (_, _) => SyncShaderGeometry();
        Loaded += (_, _) =>
        {
            if (_frostPending)
            {
                RefreshFrost();
            }

            SyncShaderGeometry();
        };
    }

    /// <summary>位图 / 半径变了：重摆磨砂材质层（半径折算依赖控件宽度）。</summary>
    private void RefreshFrost()
    {
        var source = GlassBitmap;
        if (source is null || FrostRadius <= 0)
        {
            _glassImage.Source = source;
            _frostPending = false;
            SyncShaderGeometry();
            return;
        }

        if (ActualWidth <= 0)
        {
            // 还没布局出来：半径折算不了每 DIP 多少像素，等 Loaded 再糊。
            _frostPending = true;
            _glassImage.Source = source;
            return;
        }

        _glassImage.Source = BlurClamped(source, FrostRadius, ActualWidth);
        _frostPending = false;
        SyncShaderGeometry();
    }

    /// <summary>shader 几何 / 参数按设备像素摆。</summary>
    private void SyncShaderGeometry()
    {
        _tintHost.Background = TintBrush;

        if (ActualWidth <= 0 || ActualHeight <= 0)
        {
            return;
        }

        var dpi = VisualTreeHelper.GetDpi(this);
        var w = ActualWidth * dpi.DpiScaleX;
        var h = ActualHeight * dpi.DpiScaleY;
        _shader.TextureSize = new Point(w, h);
        _shader.GlassCenter = new Point(w * 0.5, h * 0.5);
        _shader.GlassSize = new Point(w, h);
        _shader.CornerRadius = (float)(CornerRadius.TopLeft * dpi.DpiScaleX);
        _shader.EdgeGlow = EdgeGlow;
        _shader.EdgeShadow = EdgeShadow;
        _shader.FrostAlpha = FrostAlpha;
        _shader.BezelWidth = (float)(BezelWidthDip * dpi.DpiScaleX);
        _shader.GlassThickness = (float)(GlassThicknessDip * dpi.DpiScaleX);
    }

    // ---------------------------------------------------------------- 代码模糊

    /// <summary>
    /// clamp-to-edge 分离盒模糊 ×3（近似高斯）：边缘钳住不外扩，没有 BlurEffect
    /// 的透明羽化；预乘 RGBA 逐通道线性混合，alpha 一起糊。radiusDip 按「位图
    /// 覆盖控件宽度」折算到位图像素（顶栏 = 1/4 降采样捕获，控件宽 = 正文宽）。
    /// </summary>
    private static WriteableBitmap BlurClamped(ImageSource source, double radiusDip, double controlWidth)
    {
        if (source is not BitmapSource src || src.PixelWidth <= 0 || src.PixelHeight <= 0)
        {
            throw new ArgumentException("glass bitmap 必须是有效位图", nameof(source));
        }

        // 模糊按预乘像素做：非 Pbgra32 先转（Bgra32 直接 CopyPixels 会红蓝互换）。
        var readable = src.Format == PixelFormats.Pbgra32
            ? src
            : new FormatConvertedBitmap(src, PixelFormats.Pbgra32, null, 0);

        var pxPerDip = src.PixelWidth / Math.Max(1.0, controlWidth);
        var radius = Math.Max(1, (int)Math.Round(radiusDip * pxPerDip));

        var w = readable.PixelWidth;
        var h = readable.PixelHeight;
        var buf = new byte[w * h * 4];
        readable.CopyPixels(buf, w * 4, 0);
        var tmp = new byte[buf.Length];

        for (var pass = 0; pass < 3; pass++)
        {
            BlurHorizontal(buf, tmp, w, h, radius);
            BlurVertical(tmp, buf, w, h, radius);
        }

        var output = new WriteableBitmap(w, h, 96, 96, PixelFormats.Pbgra32, null);
        output.WritePixels(new Int32Rect(0, 0, w, h), buf, w * 4, 0);
        output.Freeze();
        return output;
    }

    private static void BlurHorizontal(byte[] src, byte[] dst, int w, int h, int r)
    {
        var window = 2 * r + 1;
        for (var y = 0; y < h; y++)
        {
            var row = y * w * 4;
            var sum0 = 0;
            var sum1 = 0;
            var sum2 = 0;
            var sum3 = 0;
            for (var x = -r; x <= r; x++)
            {
                var i = row + Clamp(x, 0, w - 1) * 4;
                sum0 += src[i];
                sum1 += src[i + 1];
                sum2 += src[i + 2];
                sum3 += src[i + 3];
            }

            for (var x = 0; x < w; x++)
            {
                var o = row + x * 4;
                dst[o] = (byte)(sum0 / window);
                dst[o + 1] = (byte)(sum1 / window);
                dst[o + 2] = (byte)(sum2 / window);
                dst[o + 3] = (byte)(sum3 / window);

                var add = row + Clamp(x + r + 1, 0, w - 1) * 4;
                var sub = row + Clamp(x - r, 0, w - 1) * 4;
                sum0 += src[add] - src[sub];
                sum1 += src[add + 1] - src[sub + 1];
                sum2 += src[add + 2] - src[sub + 2];
                sum3 += src[add + 3] - src[sub + 3];
            }
        }
    }

    private static void BlurVertical(byte[] src, byte[] dst, int w, int h, int r)
    {
        var window = 2 * r + 1;
        for (var x = 0; x < w; x++)
        {
            var sum0 = 0;
            var sum1 = 0;
            var sum2 = 0;
            var sum3 = 0;
            for (var y = -r; y <= r; y++)
            {
                var i = (Clamp(y, 0, h - 1) * w + x) * 4;
                sum0 += src[i];
                sum1 += src[i + 1];
                sum2 += src[i + 2];
                sum3 += src[i + 3];
            }

            for (var y = 0; y < h; y++)
            {
                var o = (y * w + x) * 4;
                dst[o] = (byte)(sum0 / window);
                dst[o + 1] = (byte)(sum1 / window);
                dst[o + 2] = (byte)(sum2 / window);
                dst[o + 3] = (byte)(sum3 / window);

                var add = (Clamp(y + r + 1, 0, h - 1) * w + x) * 4;
                var sub = (Clamp(y - r, 0, h - 1) * w + x) * 4;
                sum0 += src[add] - src[sub];
                sum1 += src[add + 1] - src[sub + 1];
                sum2 += src[add + 2] - src[sub + 2];
                sum3 += src[add + 3] - src[sub + 3];
            }
        }
    }

    private static int Clamp(int value, int min, int max) =>
        value < min ? min : value > max ? max : value;
}