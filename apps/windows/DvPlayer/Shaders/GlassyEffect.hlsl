// GlassyEffect.hlsl
// 液态玻璃像素着色器：
//   1. 边缘折射（物理式）：剖面 → 法线 → 斯涅尔定律 → 位移，只在玻璃斜面处生效
//   2. 边缘高光/阴影：边界内侧一条细亮线 + 渐变暗带，模拟玻璃厚度
//   3. 中心完全透明（alpha=0），真实透出桌面，不叠加任何背景副本
//
// 编译：fxc /T ps_3_0 /E main /Fo GlassyEffect.ps GlassyEffect.hlsl
//
// 寄存器约定（与 GlassyEffect.cs 的 PixelShaderConstantCallback 顺序一一对应）：
//   c0 TextureSize     窗口像素尺寸
//   c1 GlassCenter     玻璃中心（像素）
//   c2 GlassSize       玻璃尺寸（像素）
//   c3 EdgeHighlight   边缘高光强度 (0~1)
//   c4 EdgeDarkness    边缘阴影强度 (0~1)
//   c5 CornerRadius    玻璃圆角半径（像素），0 = 直角矩形
//   c6 BezelWidth      斜面带宽（像素）：从边缘向内多深范围内表面有倾斜
//   c7 GlassThickness  玻璃厚度（像素）：决定边缘位移量级
//   c8 RefractiveIndex 玻璃折射率（空气 1.0 / 玻璃 1.5）

sampler2D implicitInputSampler : register(s0);

float2 TextureSize    : register(c0);
float2 GlassCenter    : register(c1);
float2 GlassSize      : register(c2);
float  EdgeHighlight  : register(c3);
float  EdgeDarkness   : register(c4);
float  CornerRadius   : register(c5);
float  BezelWidth     : register(c6);
float  GlassThickness : register(c7);
float  RefractiveIndex: register(c8);
float  FrostAlpha     : register(c9);   // 磨砂材料不透明度 (0~1)

// 圆角矩形内部像素到边界的无符号距离（px 相对中心，halfSize 半尺寸，radius 圆角半径）。
// 标准 rounded-box SDF：边界为 0，向中心递增；radius=0 时退化为直角矩形距离。
float roundedRectDist(float2 px, float2 halfSize, float radius)
{
    radius = min(radius, min(halfSize.x, halfSize.y));
    float2 q = abs(px) - halfSize + radius;
    float signedDist = length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
    return max(-signedDist, 0.0);
}

// 圆角矩形有符号距离：边界 0，内部为负，外部为正（供两形状间渐变使用）
float roundedRectSigned(float2 px, float2 halfSize, float radius)
{
    radius = min(radius, min(halfSize.x, halfSize.y));
    float2 q = abs(px) - halfSize + radius;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
}

// 向外单位法线：对有符号距离做中心差分求梯度。
// 用 SDF 梯度而不是 normalize(px)（径向）——梯度永远垂直于最近边缘，
// 而径向方向在长边的角落会指向对角线，折射方向是错的。
float2 roundedRectNormal(float2 px, float2 halfSize, float radius)
{
    const float eps = 1.0;
    float2 g = float2(
        roundedRectSigned(px + float2(eps, 0.0), halfSize, radius)
            - roundedRectSigned(px - float2(eps, 0.0), halfSize, radius),
        roundedRectSigned(px + float2(0.0, eps), halfSize, radius)
            - roundedRectSigned(px - float2(0.0, eps), halfSize, radius));
    float len = length(g);
    return (len > 1e-4) ? g / len : float2(0.0, 0.0);
}

// 凸 squircle 表面剖面：u = 到边缘距离 / 斜面带宽。
//   u = 0（边缘）→ 0，u = 1（斜面内边界）→ 1，再往里被 clamp 成 1 → 中心天生平坦。
//   H(u) = (1 - (1-u)^4)^(1/4)
float surfaceHeight(float u)
{
    u = saturate(u);
    return pow(max(1.0 - pow(1.0 - u, 4.0), 0.0), 0.25);
}

// 表面斜率 dH/du：边缘最大（= 1，即 45°），向内单调降到 0（中心平坦）。
float surfaceSlope(float u)
{
    u = saturate(u);
    float w = max(1.0 - pow(1.0 - u, 4.0), 1e-4);
    return pow(1.0 - u, 3.0) / pow(w, 0.75);
}

float4 main(float2 uv : TEXCOORD) : COLOR
{
    float2 texel = 1.0 / max(TextureSize, float2(1.0, 1.0));
    float2 halfSize = max(GlassSize * 0.5, float2(1.0, 1.0));

    // ---- 像素空间坐标：边界 0，向中心递增（圆角矩形）----
    float2 px = uv * TextureSize - GlassCenter;//相对中心的坐标
    float  pxDist = roundedRectDist(px, halfSize, CornerRadius);
    float2 distToEdge = halfSize - abs(px);   // 仅用于方向性高光的轴向判断

    // ---- 折射（物理式）：剖面 → 法线 → 斯涅尔定律 → 位移 ----
    // 位移方向由斜面法线决定（垂直于最近边缘），强度由"斜率 × 剩余厚度"决定。
    // 中心 slope = 0 → 法线竖直 → 折射光线与入射光线重合 → 位移恒为 0（不是衰减到 0）。
    float  u     = pxDist / max(BezelWidth, 1.0);
    float  h     = surfaceHeight(u);
    float  slope = surfaceSlope(u);
    float2 outN  = roundedRectNormal(px, halfSize, CornerRadius);

    float3 normal = normalize(float3(outN * slope, 1.0));                 // 表面法线：水平分量朝外，垂直向上
    float3 ray    = refract(float3(0.0, 0.0, -1.0), normal, 1.0 / max(RefractiveIndex, 1.0));
    float  depth  = GlassThickness + h * BezelWidth;                     // 光线穿过玻璃的厚度（底面平，表面越高越厚）
    float2 refrUV = uv + ray.xy * (depth / max(-ray.z, 1e-4)) * texel;

    // ---- 中心透明：边缘不透明带 + 渐变带 + 中心全透明 ----
    // B/C 为 Border 形状向内偏移的同心轮廓（圆角半径同步增大），
    // 使透明中心区域的四角保持圆角，体现液态玻璃的表面张力。
    // 单一表达式覆盖全部区域：中心(sC<0)→0，不透明带(sB>0)→1，其间平滑渐变。
    // 带宽由 BezelWidth 推导（不透明带 0.8×，渐变带 1.0×）——扫描(斜面)与显示(透明带)
    // 始终对齐：斜面区恰好被不透明+渐变带覆盖，调"边缘区宽度"不会出现折射被透明中心吞掉。
    float bezelBand = max(BezelWidth, 1.0);
    float2 halfB = max(halfSize - float2(bezelBand * 0.8, bezelBand * 0.8), float2(1.0, 1.0));
    float2 halfC = max(halfSize - float2(bezelBand, bezelBand), float2(1.0, 1.0));
    float sB = roundedRectSigned(px, halfB, CornerRadius + bezelBand * 0.8);
    float sC = roundedRectSigned(px, halfC, CornerRadius + bezelBand);
    float glassAlpha = clamp(sC / max(sC - sB, 1e-5), 0.0, 1.0);

    // ---- 整块磨砂：中心不再全透，改为半透模糊材料 ----
    // 磨砂材料不透明度 FrostAlpha（中心 ~0.85 半透，边缘渐变到 1 全不透明）。
    // 中心 alpha = FrostAlpha 时显示"模糊副本 + 真实背景"的混合 → 磨砂可读、背后仍可辨。
    glassAlpha = lerp(FrostAlpha, 1.0, glassAlpha);

    // ---- 玻璃本体透光损耗：即使中心也不完全透明，保留轻微暗色 ----
    float glassDarkness = 0.08;

    // ---- 边缘高光与阴影（复用 pxDist：边界 0，向内递增）----
    // 方向性高光（顶光模型）：光源从顶部均匀照下 → 上下边受光强、左右边掠射弱
    //   sideDiff > 0  → 更靠近上下边（受光面）→ 权重 ~1.0
    //   sideDiff < 0  → 更靠近左右边（掠射面）→ 权重 ~0.1（弱化，近似阴影）
    float sideDiff = abs(distToEdge.x) - abs(distToEdge.y);
    float verticalFactor = smoothstep(-8.0, 8.0, sideDiff);
    float dirFactor = lerp(0.1, 1.0, verticalFactor);

    // 底缘压亮线（item 261 续，Owner 真机反馈「滚动时顶栏下面一条白线」）：
    // 顶光模型物理上只该照亮顶缘；底缘那条内侧亮线在 52 DIP 薄带上读作顶栏
    // 下方的白缝（真机连拍定性：亮线物理行 = 带末行，峰值 +60~120 亮度，
    // 顶栏隐藏时无、显隐淡入淡出全程随 Opacity 缩放）。按「距底缘像素」把
    // 亮线压掉（1px 内全压、5px 恢复），顶缘 / 侧缘高光与暗角不受影响。
    float distToBottom = halfSize.y - px.y;
    dirFactor *= smoothstep(1.0, 5.0, distToBottom);

    // 顶缘压亮线（item 261 续四，Owner「顶部也同样处理」）：顶光模型的 highlight
    // 在顶缘 distToTop≈0-1 处≈1，与底缘白线同源（同一条 exp 高亮线、同乘
    // dirFactor），同法压掉，顶边也成硬边。域与底缘门控一致：距顶缘 1px 内
    // 全压、5px 恢复；侧缘中段、折射、磨砂、tint、暗角不动。
    // 坐标注意：px 相对玻璃中心（GlassCenter = 控件中心），距顶缘 = px.y + halfSize.y。
    float distToTop = px.y + halfSize.y;
    dirFactor *= smoothstep(1.0, 5.0, distToTop);

    // 高光/阴影带宽随斜面区(BezelWidth)推导：斜面越宽 → 轮廓带越宽（更大弧面 = 更厚观感）。
    // 缩放系数使默认 BezelWidth=30 → 高光 w=3（窄带亮线）/ 阴影 w=20（宽带暗角），
    // 带宽比 1:6.7 保持不变 → "亮-暗-亮"暗谷伪影不会重现。
    float hw = max(BezelWidth * 0.1, 1.0);
    float sw = max(BezelWidth * 0.67, 1.0);
    float highlight = exp(-pow(pxDist / hw, 2.0)) * EdgeHighlight * dirFactor;
    float shadow    = exp(-pow(pxDist / sw, 2.0)) * EdgeDarkness;   // 宽缓暗角，避免窄带"阴影带"伪影

    // 背景采样：输入已由 WPF BlurEffect 在背景模糊层预先磨砂（真高斯），
    // shader 只负责折射采样（refrUV 沿法线内移）与后续合成。
    float4 color = tex2D(implicitInputSampler, refrUV);

    // 厚度感：边缘暗带压暗 + 内侧细亮线叠加（在 glassAlpha 预乘之前，随遮罩一起被裁掉）
    color.rgb *= 1.0 - shadow;
    color.rgb += float3(1.0, 1.0, 1.0) * highlight;

    // Border 的圆角是"几何裁剪"：圆角之外的像素虽落在 Border 矩形范围内，
    // 但未被几何覆盖，输入纹理里 alpha = 0，而着色器依然会对它们执行。
    // 若不理会，下面把 alpha 重写成 glassDarkness + (1-glassDarkness)*glassAlpha
    // （边缘带 glassAlpha=1 → alpha=1）会把透明的圆角"涂成"不透明黑块，
    // 在四个圆角处形成暗角楔形。
    // 注意：遮罩必须按"本像素位置" uv 采样，不能用 refrUV ——
    // 折射把采样点向中心内移，圆角外的像素会读到内侧有效像素的 alpha=1，
    // 导致楔形重新出现。内容用 refrUV（折射后背景），几何用 uv（本像素归属）。
    float cornerMask = tex2D(implicitInputSampler, uv).a;

    // 玻璃本体吸收部分光：RGB 统一压暗 (1 - glassDarkness)
    color.rgb *= 1.0 - glassDarkness;

    // WPF ShaderEffect 使用预乘 alpha：RGB 必须随 alpha 一起缩放，
    // 否则透明区域会与背后的桌面双重曝光（看起来加亮/重影）。
    // alpha = darkness + (1-darkness)*glassAlpha 保证过渡区亮度与中心一致。
    color.rgb *= glassAlpha;
    color.a = glassDarkness + (1.0 - glassDarkness) * glassAlpha;

    // 圆角裁剪：圆角外的像素输入 alpha 为 0，必须保持透明
    color.rgb *= cornerMask;
    color.a *= cornerMask;

    return color;
}