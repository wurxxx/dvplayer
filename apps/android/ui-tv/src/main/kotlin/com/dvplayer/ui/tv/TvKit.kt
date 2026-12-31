package com.dvplayer.ui.tv

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import com.dvplayer.core.SourceConfig
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.SourceIcon

/** TV 屏幕用的仓库实例，TvApp 根节点提供。 */
val LocalDvRepo = staticCompositionLocalOf<DvRepository> { error("DvRepository 未提供") }

/**
 * 海报 / 剧照：走仓库的位图缓存（本地路径与远程 URL 都由仓库处理）。
 * 没图时露卡片底色，布局不塌。
 */
@Composable
fun TvImage(
    path: String?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(10.dp),
    widthPx: Int = 320,
) {
    val palette = DvTheme.palette
    val repo = LocalDvRepo.current
    var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
    androidx.compose.runtime.LaunchedEffect(path) {
        bitmap = repo.bitmap(path, widthPx)
    }
    Box(modifier.clip(shape).background(palette.surfaceAlt)) {
        val bmp = bitmap
        if (bmp != null) {
            Image(
                bmp.asImageBitmap(),
                null,
                Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        }
    }
}

/**
 * 焦点环：2dp 主色描边、永不隐藏（UI-DESIGN §5）。
 * 描边画在内侧不占布局空间，聚焦时整行不跳动。
 */
@Composable
fun Modifier.tvFocusRing(focused: Boolean, shape: Shape = RoundedCornerShape(10.dp)): Modifier {
    val palette = DvTheme.palette
    return if (focused) border(2.dp, palette.accent, shape) else this
}

/**
 * 媒体卡焦点放大：获得焦点 tween 放大到 [scale]、失去收回 1.0（TV 端惯例：
 * 放大为主、焦点环为辅，环保留做清晰指示）。graphicsLayer 只改绘制不参与
 * 布局，相邻卡不被挤动；放大增量小于卡间距（首页行 14dp / 网格 16dp），
 * 不遮邻卡。静止（scale == 1f）不挂 graphicsLayer：列表里每张卡都带一层
 * 离屏层滚动时白费合成（与 design 模块 pressScale 同口径）。
 *
 * 统一档位 1.06（TV 媒体卡全端同口径）：放大每侧溢出 = 卡宽 × 0.03，最宽
 * 的 260dp 拼贴封面卡 7.8dp、续播宽卡 160dp 4.8dp、宫格海报列 ≤140dp 4.2dp，
 * 全部落在列表容器 8dp contentPadding 的溢出位内，边缘卡聚焦不被视口裁切。
 * 调用方不再传自定义档位（历史遗留的显式 1.06f 实参已移除），裁切核算见
 * TvHubLibrary 宫格 doc。
 */
@Composable
fun Modifier.tvFocusScale(focused: Boolean, scale: Float = 1.06f): Modifier {
    val animated by animateFloatAsState(
        targetValue = if (focused) scale else 1f,
        animationSpec = tween(durationMillis = 180),
        label = "tvFocusScale",
    )
    return if (animated == 1f) this else this.graphicsLayer {
        scaleX = animated
        scaleY = animated
    }
}

/** 源图标：自定义源优先使用 ENC 内嵌图标，其余沿用内置种类图标。 */
@Composable
fun TvSourceIcon(cfg: SourceConfig?, size: Dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val iconPng = remember(cfg?.id, cfg?.base) {
        if (cfg?.kind != "custom") null
        else runCatching {
            val dir = cfg.dataDir.ifBlank { context.filesDir.absolutePath }
            val file = java.io.File(dir, "custom-sources/assets/${cfg.base}/manifest.json")
            org.json.JSONObject(file.readText()).optString("iconPng").takeIf { it.isNotBlank() }
        }.getOrNull()
    }
    SourceIcon(kind = cfg?.kind.orEmpty(), size = size, modifier = modifier, iconPng = iconPng)
}

/** 源徽标：品牌图标 + 源名称（同手机侧 SourceIcon），聚合卡片用它标出处。 */
@Composable
fun SourceBadge(sourceId: String, modifier: Modifier = Modifier) {
    val repo = LocalDvRepo.current
    val cfg = repo.configs.firstOrNull { it.id == sourceId }
    Row(
        modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
            .padding(horizontal = 5.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvSourceIcon(cfg, 14.dp)
        Spacer(Modifier.width(4.dp))
        Text(
            cfg?.name?.takeIf { it.isNotBlank() } ?: "源",
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 72.dp),
        )
    }
}

/**
 * 子页签胶囊（观看的「继续观看 / 观看历史」等）：选中态玻璃填充块，
 * 焦点态 2dp 主色环（永不隐藏）。badge 是条数，跟手机侧 DvPill 同义。
 */
@Composable
fun TvPill(
    text: String,
    selected: Boolean,
    badge: Int? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(
                when {
                    selected -> palette.glassPill
                    focused -> palette.glass
                    else -> Color.Transparent
                },
                shape,
            )
            .tvFocusRing(focused, shape)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = if (selected || focused) palette.text else palette.muted,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
        if (badge != null && badge > 0) {
            Spacer(Modifier.width(6.dp))
            Text(
                badge.toString(),
                color = palette.faint,
                fontSize = 12.sp,
            )
        }
    }
}

/**
 * 透明标签片（首页 hero 与详情页共用）：白 13% 玻璃底 + 16% 发丝描边、6dp 圆角。
 * 压在剧照上仍能透出图色，和详情动作钮的磨砂玻璃同一语言。
 */
@Composable
fun TvGenreChip(text: String, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(6.dp)
    Text(
        text,
        color = Color.White,
        fontSize = 12.5.sp,
        maxLines = 1,
        modifier = modifier
            .clip(shape)
            .background(Color.White.copy(alpha = 0.13f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), shape)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}

/** 评分胶囊（首页 hero 与详情页共用）：★ 数字，50% 圆角透明标签。 */
@Composable
fun TvRatingBadge(rating: Double, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(percent = 50)
    Text(
        "★ %.1f".format(rating),
        color = Color.White,
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = modifier
            .clip(shape)
            .background(Color.White.copy(alpha = 0.13f))
            .border(1.dp, Color.White.copy(alpha = 0.16f), shape)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    )
}

/** 空态提示：图标 + 标题 + 一句话说明（文案对齐手机侧 EmptyHint）。 */
@Composable
fun TvEmptyHint(glyph: DvGlyph, title: String, message: String) {
    val palette = DvTheme.palette
    Column(
        Modifier.fillMaxSize().padding(top = 60.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DvGlyph(glyph, tint = palette.faint, sizeDp = 30)
        Spacer(Modifier.height(12.dp))
        Text(title, color = palette.muted, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(message, color = palette.faint, fontSize = 13.sp)
    }
}

/** 行内文字按钮（搜索框的清除 / 输入收起、发现页刷新等）：焦点环 2dp 主色。 */
@Composable
fun TvBarAction(
    text: String,
    focusRequester: androidx.compose.ui.focus.FocusRequester? = null,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            color = if (focused) palette.text else palette.faint,
            fontSize = 13.sp,
        )
    }
}

/**
 * 开关（设置页）：ctrl.switch 令牌（轨 44×26、旋钮 20，三端一致），
 * 旋钮横移跟手机侧 DvToggle 同款 120ms 过渡；焦点环 2dp 主色。
 *
 * 环画在开关本体外侧的载体上，本体四边让 4dp（border 画在载体边界内侧：
 * 2dp 环 + 2dp 行底色缝）：ON 态本体底色就是主色，环贴着本体画会同色融成
 * 一体看不见（真机实测），让出缝后环落在行的深色底上，开 / 关两态都清晰。
 */
@Composable
fun TvSwitch(on: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    val pos by animateFloatAsState(
        targetValue = if (on) 1f else 0f,
        animationSpec = tween(durationMillis = 120),
        label = "tvSwitchKnobPos",
    )
    Box(
        Modifier
            .tvFocusRing(focused, shape)
            .padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(44.dp)
                .height(26.dp)
                .then(modifier)
                .onFocusChanged { focused = it.isFocused }
                .clickable(interactionSource = interactionSource, indication = null) { onChange(!on) }
                .background(
                    if (on) palette.accent else palette.surfaceAlt,
                    shape,
                ),
            contentAlignment = Alignment.CenterStart,
        ) {
            // 旋钮横移行程 = 44 - 20 - 3×2 = 18dp；垂直只靠 CenterStart 居中
            //（20dp 旋钮在 26dp 轨内上下各 3dp），不叠顶部内衬以免滑块偏下。
            Box(
                Modifier
                    .padding(start = (3 + 18 * pos).dp)
                    .size(20.dp)
                    .background(Color.White, RoundedCornerShape(999.dp)),
            )
        }
    }
}
