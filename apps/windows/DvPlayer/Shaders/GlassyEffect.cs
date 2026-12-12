// Vendored from Ack-Hunter-Lee/wpf-liquid-glass（MIT License），
// 原文件 GlassInWindow/Shaders/GlassyEffect.cs；仅改命名空间与 pack URI。
// 着色器本体 GlassyEffect.hlsl / 编译产物 GlassyEffect.ps 同目录 vendored：
//   fxc /T ps_3_0 /E main /Fo GlassyEffect.ps GlassyEffect.hlsl
// 上游 README：中心真透 + 四周折射（凸剖面 + 斯涅尔）+ 顶光高光/宽缓暗角；
// 磨砂模糊不在 shader 内做（>3px 会重影），由背景层预先磨砂后作为隐式输入。
// 原仓库归属与致谢见其 README / THIRD-PARTY-NOTICES.md。

using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Effects;

namespace DvPlayer.Shaders;

public sealed class GlassyEffect : ShaderEffect
{
    public static readonly DependencyProperty InputProperty =
        RegisterPixelShaderSamplerProperty(nameof(Input), typeof(GlassyEffect), 0);

    public static readonly DependencyProperty TextureSizeProperty =
        DependencyProperty.Register(
            nameof(TextureSize),
            typeof(Point),
            typeof(GlassyEffect),
            new UIPropertyMetadata(new Point(1.0, 1.0), PixelShaderConstantCallback(0)));

    public static readonly DependencyProperty GlassCenterProperty =
        DependencyProperty.Register(
            nameof(GlassCenter),
            typeof(Point),
            typeof(GlassyEffect),
            new UIPropertyMetadata(new Point(0.0, 0.0), PixelShaderConstantCallback(1)));

    public static readonly DependencyProperty GlassSizeProperty =
        DependencyProperty.Register(
            nameof(GlassSize),
            typeof(Point),
            typeof(GlassyEffect),
            new UIPropertyMetadata(new Point(120.0, 80.0), PixelShaderConstantCallback(2)));

    public static readonly DependencyProperty EdgeHighlightProperty =
        DependencyProperty.Register(
            nameof(EdgeHighlight),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(0.55f, PixelShaderConstantCallback(3)));

    public static readonly DependencyProperty EdgeDarknessProperty =
        DependencyProperty.Register(
            nameof(EdgeDarkness),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(0.45f, PixelShaderConstantCallback(4)));

    public static readonly DependencyProperty CornerRadiusProperty =
        DependencyProperty.Register(
            nameof(CornerRadius),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(0.0f, PixelShaderConstantCallback(5)));

    public static readonly DependencyProperty BezelWidthProperty =
        DependencyProperty.Register(
            nameof(BezelWidth),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(30.0f, PixelShaderConstantCallback(6)));

    public static readonly DependencyProperty GlassThicknessProperty =
        DependencyProperty.Register(
            nameof(GlassThickness),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(60.0f, PixelShaderConstantCallback(7)));

    public static readonly DependencyProperty RefractiveIndexProperty =
        DependencyProperty.Register(
            nameof(RefractiveIndex),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(1.5f, PixelShaderConstantCallback(8)));

    public static readonly DependencyProperty FrostAlphaProperty =
        DependencyProperty.Register(
            nameof(FrostAlpha),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(1.0f, PixelShaderConstantCallback(9)));

    // ---- 语义化调整接口：0~100 的"百分比"，内部映射到物理参数 ----
    // 100 时映射出物理参数的默认值（GlassThickness=60 / Highlight=0.55 / Darkness=0.18）。
    public static readonly DependencyProperty RefractionIntensityProperty =
        DependencyProperty.Register(
            nameof(RefractionIntensity),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(100.0f, OnRefractionIntensityChanged));

    public static readonly DependencyProperty EdgeGlowProperty =
        DependencyProperty.Register(
            nameof(EdgeGlow),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(100.0f, OnEdgeGlowChanged));

    public static readonly DependencyProperty EdgeShadowProperty =
        DependencyProperty.Register(
            nameof(EdgeShadow),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(40.0f, OnEdgeShadowChanged));

    public static readonly DependencyProperty FrostOpacityProperty =
        DependencyProperty.Register(
            nameof(FrostOpacity),
            typeof(float),
            typeof(GlassyEffect),
            new UIPropertyMetadata(100.0f, OnFrostOpacityChanged));

    private const float MaxThickness = 60.0f;
    private const float MaxHighlight = 0.55f;
    private const float MaxDarkness = 0.18f;

    private static void OnRefractionIntensityChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((GlassyEffect)d).GlassThickness = MaxThickness * (float)e.NewValue / 100.0f;

    private static void OnEdgeGlowChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((GlassyEffect)d).EdgeHighlight = MaxHighlight * (float)e.NewValue / 100.0f;

    private static void OnEdgeShadowChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((GlassyEffect)d).EdgeDarkness = MaxDarkness * (float)e.NewValue / 100.0f;

    private static void OnFrostOpacityChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
        => ((GlassyEffect)d).FrostAlpha = (float)e.NewValue / 100.0f;

    public GlassyEffect()
    {
        PixelShader = new PixelShader
        {
            UriSource = new Uri("pack://application:,,,/DvPlayer;component/Shaders/GlassyEffect.ps", UriKind.Absolute)
        };

        UpdateShaderValue(InputProperty);
        UpdateShaderValue(TextureSizeProperty);
        UpdateShaderValue(GlassCenterProperty);
        UpdateShaderValue(GlassSizeProperty);
        UpdateShaderValue(EdgeHighlightProperty);
        UpdateShaderValue(EdgeDarknessProperty);
        UpdateShaderValue(CornerRadiusProperty);
        UpdateShaderValue(BezelWidthProperty);
        UpdateShaderValue(GlassThicknessProperty);
        UpdateShaderValue(RefractiveIndexProperty);
        UpdateShaderValue(FrostAlphaProperty);
        UpdateShaderValue(RefractionIntensityProperty);
        UpdateShaderValue(EdgeGlowProperty);
        UpdateShaderValue(EdgeShadowProperty);
        UpdateShaderValue(FrostOpacityProperty);
    }

    public Brush Input
    {
        get => (Brush)GetValue(InputProperty);
        set => SetValue(InputProperty, value);
    }

    public Point TextureSize
    {
        get => (Point)GetValue(TextureSizeProperty);
        set => SetValue(TextureSizeProperty, value);
    }

    public Point GlassCenter
    {
        get => (Point)GetValue(GlassCenterProperty);
        set => SetValue(GlassCenterProperty, value);
    }

    public Point GlassSize
    {
        get => (Point)GetValue(GlassSizeProperty);
        set => SetValue(GlassSizeProperty, value);
    }

    public float EdgeHighlight
    {
        get => (float)GetValue(EdgeHighlightProperty);
        set => SetValue(EdgeHighlightProperty, value);
    }

    public float EdgeDarkness
    {
        get => (float)GetValue(EdgeDarknessProperty);
        set => SetValue(EdgeDarknessProperty, value);
    }

    public float CornerRadius
    {
        get => (float)GetValue(CornerRadiusProperty);
        set => SetValue(CornerRadiusProperty, value);
    }

    public float BezelWidth
    {
        get => (float)GetValue(BezelWidthProperty);
        set => SetValue(BezelWidthProperty, value);
    }

    public float GlassThickness
    {
        get => (float)GetValue(GlassThicknessProperty);
        set => SetValue(GlassThicknessProperty, value);
    }

    public float RefractiveIndex
    {
        get => (float)GetValue(RefractiveIndexProperty);
        set => SetValue(RefractiveIndexProperty, value);
    }

    public float FrostAlpha
    {
        get => (float)GetValue(FrostAlphaProperty);
        set => SetValue(FrostAlphaProperty, value);
    }

    public float RefractionIntensity
    {
        get => (float)GetValue(RefractionIntensityProperty);
        set => SetValue(RefractionIntensityProperty, value);
    }

    public float EdgeGlow
    {
        get => (float)GetValue(EdgeGlowProperty);
        set => SetValue(EdgeGlowProperty, value);
    }

    public float EdgeShadow
    {
        get => (float)GetValue(EdgeShadowProperty);
        set => SetValue(EdgeShadowProperty, value);
    }

    public float FrostOpacity
    {
        get => (float)GetValue(FrostOpacityProperty);
        set => SetValue(FrostOpacityProperty, value);
    }
}
