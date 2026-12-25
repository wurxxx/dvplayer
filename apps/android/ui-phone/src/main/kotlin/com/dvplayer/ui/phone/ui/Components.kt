package com.dvplayer.ui.phone.ui

import com.dvplayer.core.readableResolution
import com.dvplayer.data.HOME_POSTER_CARD_WIDTH_DP
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvColors
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.SourceIcon
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.design.DvOnImage

// ------------------------------------------------------------------ 基础

@Composable
fun DvPill(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    badge: Int? = null,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(if (selected) p.accent else p.surface)
            .border(
                1.dp,
                if (selected) Color.Transparent else p.divider,
                RoundedCornerShape(DvRadius.Capsule),
            )
            .then(if (onClick != null) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = text,
            style = DvType.Caption,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) p.onAccent else p.muted,
        )
        if (badge != null && badge > 0) {
            Text(
                text = badge.toString(),
                style = DvType.Micro,
                color = if (selected) p.onAccent else p.accentInk,
                modifier = Modifier
                    .clip(RoundedCornerShape(DvRadius.Badge))
                    .background(if (selected) p.onAccent.copy(alpha = 0.18f) else p.accentSoft)
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    onTrailing: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = DvSpace.Gutter, vertical = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = DvType.SectionTitle, color = p.text)
        Spacer(Modifier.weight(1f))
        if (trailing != null) {
            // 计数 / 「全部 N 个」收进一枚小胶囊：比一行灰字更像栏目，也给了点击区。
            // 有去处时箭头由这里统一画：调用方只传文字，别在文案里自己拼 `›`，
            // 否则三端很容易出现「有的栏目有箭头、有的没有」。
            // 字号 14 与 mac `SectionTitle` 的 trailing、Windows 首页计数同一档
            // （core TypeScale.card）。
            Row(
                modifier = Modifier
                    .height(30.dp)
                    .clip(RoundedCornerShape(DvRadius.Capsule))
                    .background(
                        if (p.isDark) Color.White.copy(alpha = 0.07f)
                        else Color.Black.copy(alpha = 0.045f),
                    )
                    .then(if (onTrailing != null) Modifier.clickableNoRipple(onTrailing) else Modifier)
                    .padding(horizontal = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(trailing, style = DvType.CardTitle, fontWeight = FontWeight.Normal, color = p.faint)
                if (onTrailing != null) {
                    DvGlyph(DvGlyph.ChevronRight, tint = p.faint, sizeDp = 11)
                }
            }
        }
    }
}

/**
 * 圆形图标按钮。
 *
 * 压在封面图上时传 `onImage = true`：底色换成半透明黑、图标强制白色——浅色主题下
 * 白底白图标是一片空白，而在亮封面上白底也压不住。
 */
@Composable
fun RoundIconButton(
    glyph: DvGlyph,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** 二级页返回键统一 36dp（大图页和 ScreenHeader 一样大），别一页一个尺寸。 */
    size: Dp = 36.dp,
    tint: Color? = null,
    onImage: Boolean = false,
) {
    val p = DvTheme.palette
    val bg = if (onImage) Color.Black.copy(alpha = 0.34f) else p.surface
    val fg = if (onImage) Color.White else (tint ?: p.text)
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(bg)
            .border(
                1.dp,
                if (onImage) Color.White.copy(alpha = 0.18f) else p.divider,
                RoundedCornerShape(DvRadius.Capsule),
            )
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        // 36dp 圆配 15dp 箭头，和大图页上的返回键同一个比例。
        DvGlyph(glyph, tint = fg, sizeDp = (size.value * 0.42f).toInt())
    }
}

/** 返回 + 标题 + 右侧动作。二级页面的顶栏。 */
@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier.fillMaxWidth().height(44.dp).padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (onBack != null) {
            RoundIconButton(DvGlyph.Back, onBack)
        } else {
            Spacer(Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = DvType.CardTitle,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(subtitle, style = DvType.Micro, color = p.faint, maxLines = 1)
            }
        }
        actions()
        Spacer(Modifier.width(4.dp))
    }
}

// ------------------------------------------------------------------ 按钮

@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: DvGlyph? = null,
) {
    val p = DvTheme.palette
    val fg = if (p.isDark) Color(0xFF0A0E16) else Color.White
    val bg = if (p.isDark) p.text else p.text
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(bg)
            .clickableNoRipple(onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (glyph != null) {
            DvGlyph(glyph, tint = fg, sizeDp = 12)
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text,
            style = DvType.Caption,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun SoftButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    glyph: DvGlyph = DvGlyph.HeartFilled,
    active: Boolean = true,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(if (active) p.accentSoft else p.surface)
            .clickableNoRipple(onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        DvGlyph(
            glyph = if (active) glyph else DvGlyph.Heart,
            tint = if (active) p.accentInk else p.muted,
            sizeDp = 13,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text,
            style = DvType.Caption,
            fontWeight = FontWeight.SemiBold,
            color = if (active) p.accentInk else p.muted,
            maxLines = 1,
        )
    }
}

/** 详情页第二层的「图标 + 小字」按钮。 */
@Composable
fun IconAction(
    glyph: DvGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    tintOverride: Color? = null,
) {
    val p = DvTheme.palette
    val tint = tintOverride ?: if (active) p.accentInk else p.muted
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(if (active) p.accentSoft else Color.Transparent)
            .clickableNoRipple(onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DvGlyph(glyph, tint = tint, sizeDp = 18)
        Text(
            label,
            style = DvType.Micro,
            fontSize = DvType.Micro.fontSize,
            color = if (active) tint else p.muted,
            maxLines = 1,
        )
    }
}

// ------------------------------------------------------------------ 进度

@Composable
fun ProgressLine(
    progress: Float,
    modifier: Modifier = Modifier,
    color: Color = Color.White,
    track: Color = Color.White.copy(alpha = 0.28f),
    height: Dp = 2.5.dp,
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(track),
    ) {
        Box(
            Modifier
                .fillMaxWidth(progress.coerceIn(0f, 1f))
                .fillMaxHeight()
                .background(color),
        )
    }
}

// ------------------------------------------------------------------ 已看判定

/**
 * 「已看」的进度阈值（macOS / Windows 详情页同一条）：
 * 进度 ≥ 99.5% 算已看。时长缺失时 core 给 progress=0，不算已看。
 */
internal const val WatchedProgressThreshold = 0.995

/** 进度条起画阈值：≤1% 算还没开始看，不画条（macOS / Windows 详情页同口径）。 */
internal const val EpisodeProgressMinFraction = 0.01

/**
 * 「已看」判定：服务器标记已看（Emby `UserData.Played` / 飞牛 `watched`），
 * 或进度 ≥ [WatchedProgressThreshold]。详情页选集卡、库列表海报卡、播放器选集
 * （[com.dvplayer.ui.phone.player.PlayerEpisode.watched]）共用；单测钉在
 * screens/WatchedBadgeTest。播放器映射在 app-phone 模块，故为 public。
 */
fun isItemWatched(item: MediaItem): Boolean =
    item.isWatched == true || item.progress >= WatchedProgressThreshold

/**
 * 选集卡细进度条画不画：没开始（≤1%）和已看完（≥99.5%）都不画——满格条会
 * 让人以为没看完，看完了的交给角标表达（macOS DetailPage / Windows
 * ProgressVisibility 同口径）。
 */
internal fun showsEpisodeProgress(progress: Double): Boolean =
    progress > EpisodeProgressMinFraction && progress < WatchedProgressThreshold

/**
 * 「已看」角标（唯一形态）：绿勾 + 「已看」、深色半透明底，压在看图
 * TopEnd。库列表海报卡、详情页选集卡、播放器选集（竖排列表 / 横排卡片条）
 * 共用这一个 composable，三端视觉一致。
 *
 * 底色沿用角标系的深色半透明。前景不用 palette.success（浅色是 #22A55B）
 * 而用固定的 DvColors.Success（#4ADE80）：角标永远压在深色半透明底上，且
 * macOS / Windows 两端深浅主题都是 #4ADE80，固定同值才能三端一致、两主题下
 * 都够亮（方案 §4.5-2 / §4.6 的备选取色）。
 */
@Composable
fun WatchedBadge(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .padding(3.dp)
            .clip(RoundedCornerShape(DvRadius.Badge))
            .background(Color.Black.copy(alpha = 0.62f))
            .padding(horizontal = 4.dp, vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        DvGlyph(
            glyph = DvGlyph.Check,
            tint = DvColors.Success,
            sizeDp = 10,
        )
        Text(
            text = "已看",
            style = DvType.Micro,
            fontSize = DvType.Badge.fontSize,
            fontWeight = FontWeight.Bold,
            color = DvColors.Success,
        )
    }
}

// ------------------------------------------------------------------ 卡片

/**
 * 竖版海报卡。
 *
 * `badge` 优先放集数（"12"），否则放清晰度（"4K"）——两者都放会挤，
 * 而集数对"追到哪了"更有用。
 *
 * `watchedBadge` 为 true 时右上角画「已看」角标，并顶掉 [badge]（同一角标位
 * 同一时刻只显示一个）。
 */
@Composable
fun PosterCard(
    title: String,
    posterPath: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    watchedBadge: Boolean = false,
    subtitle: String? = null,
    progress: Float = 0f,
    /** 默认宽与拼贴素材共宽（[HOME_POSTER_CARD_WIDTH_DP]）：行海报与拼贴同键。 */
    width: Dp = HOME_POSTER_CARD_WIDTH_DP.dp,
    fillWidth: Boolean = false,
) {
    val p = DvTheme.palette
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = (if (fillWidth) modifier.fillMaxWidth() else modifier.width(width))
            .clickableNoRipple(interaction, onClick)
            .pressScale(interaction),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(DvRadius.Poster))
                .border(
                    1.dp,
                    if (p.isDark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.05f),
                    RoundedCornerShape(DvRadius.Poster),
                ),
        ) {
            RemoteImage(posterPath, Modifier.fillMaxSize())
            if (watchedBadge) {
                // 「已看」角标：与集数 / 分辨率角标同一右上角位，同一时刻只显示一个
                // ——已看时顶掉原角标（包装层已把 badge 置空，这里再兜一层）。
                WatchedBadge(Modifier.align(Alignment.TopEnd))
            } else if (badge != null) {
                Text(
                    text = badge,
                    style = DvType.Micro,
                    fontSize = DvType.Badge.fontSize,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(DvRadius.Badge))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            if (progress > 0f) {
                ProgressLine(
                    progress = progress,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth(),
                    track = Color.Black.copy(alpha = 0.35f),
                    color = p.accent,
                )
            }
        }
        Text(
            title,
            style = DvType.Caption,
            fontSize = DvType.CardTitle.fontSize,
            color = p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (subtitle != null) {
            Text(
                subtitle,
                style = DvType.Micro,
                fontSize = DvType.Micro.fontSize,
                color = p.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
    }
}

@Composable
fun PosterCard(
    item: MediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = HOME_POSTER_CARD_WIDTH_DP.dp,
    fillWidth: Boolean = false,
    /**
     * 是否显示「已看」角标：只有首页每库行与库内 Grid 传 true，
     * 搜索页 / 观看记录页不传。口径（与详情页选集卡同一条）：
     * `isWatched` 为 true 或进度 ≥ [WatchedProgressThreshold] 才显示。
     */
    showsWatchedBadge: Boolean = false,
) {
    val watched = showsWatchedBadge && isItemWatched(item)
    // 「已看」与集数 / 分辨率共用右上角同一角标位，已看时顶掉原角标。
    val badge = if (watched) null
    else item.episodeCount?.takeIf { it > 1 }?.toString() ?: readableResolution(item.resolution)
    PosterCard(
        title = cleanTitle(item.title),
        posterPath = item.posterPath,
        onClick = onClick,
        modifier = modifier,
        badge = badge,
        watchedBadge = watched,
        subtitle = describeItem(item),
        progress = item.progress.toFloat(),
        width = width,
        fillWidth = fillWidth,
    )
}

/**
 * 海报卡第二行：`类型 · 集数/时长`，和 macOS `MediaText.describe` /
 * Windows `MediaText.Describe` 同一套规则——三端同一张卡显示同一句话。
 */
private fun describeItem(item: MediaItem): String {
    val parts = mutableListOf(kindLabel(item.kind))
    val episodes = item.episodeCount ?: item.localEpisodeCount
    if (episodes != null && episodes > 0) {
        parts += "$episodes 集"
    } else {
        runtimeLabel(item.runtimeSeconds)?.let { parts += it }
    }
    // 季数只对剧集本身有意义；单集也带着 5 季这种字段，别显示。
    val kind = item.kind.lowercase()
    if ((kind == "series" || kind == "tv") && (item.seasonCount ?: 0) > 1) {
        parts += "${item.seasonCount} 季"
    }
    return parts.joinToString(" · ")
}

private fun kindLabel(kind: String): String = when (kind.lowercase()) {
    "movie" -> "电影"
    "series", "tv" -> "剧集"
    "season" -> "季"
    "episode" -> "单集"
    "folder" -> "目录"
    "collection" -> "合集"
    "channel" -> "频道"
    "programme" -> "节目"
    "video" -> "视频"
    else -> kind
}

/** 首屏大图：最新入库 / 继续观看。 */
@Composable
fun HeroCard(
    title: String,
    posterPath: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    subtitle: String? = null,
    progress: Float = 0f,
    height: Dp = 150.dp,
    playGlyph: DvGlyph = DvGlyph.Play,
) {
    val p = DvTheme.palette
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(DvRadius.Card))
            .clickableNoRipple(onClick),
    ) {
        RemoteImage(posterPath, Modifier.fillMaxSize(), ContentScale.Crop)
        // 底部压暗，标题才压得住亮场景。
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color.Black.copy(alpha = 0.22f),
                        0.34f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.76f),
                    ),
                ),
        )
        if (badge != null) {
            Text(
                text = badge,
                style = DvType.Micro,
                fontWeight = FontWeight.Bold,
                color = p.onAccent,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(9.dp)
                    .clip(RoundedCornerShape(DvRadius.Badge))
                    .background(p.accent)
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = 11.dp, end = 48.dp, bottom = 10.dp),
        ) {
            Text(
                title,
                style = DvType.SectionTitle,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = DvType.Micro,
                    color = DvOnImage.Secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(9.dp)
                .size(26.dp)
                .clip(RoundedCornerShape(DvRadius.Capsule))
                .background(Color.White.copy(alpha = 0.95f)),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(playGlyph, tint = Color(0xFF111111), sizeDp = 11)
        }
        if (progress > 0f) {
            ProgressLine(
                progress = progress,
                modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
            )
        }
    }
}

/** 16:9 的继续观看卡。`fillWidth` 用于竖向网格：宽度交给单元格，不再写死。 */
@Composable
fun WideCard(
    title: String,
    posterPath: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    badge: String? = null,
    subtitle: String? = null,
    progress: Float = 0f,
    width: Dp = 200.dp,
    fillWidth: Boolean = false,
) {
    val p = DvTheme.palette
    Column(
        modifier = modifier
            .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier.width(width))
            .clickableNoRipple(onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(DvRadius.Poster)),
        ) {
            RemoteImage(posterPath, Modifier.fillMaxSize())
            if (badge != null) {
                Text(
                    text = badge,
                    style = DvType.Micro,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp),
                )
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.55f to Color.Transparent,
                            1f to Color.Black.copy(alpha = 0.55f),
                        ),
                    ),
            )
            if (progress > 0f) {
                ProgressLine(
                    progress = progress,
                    modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth(),
                    track = Color.White.copy(alpha = 0.3f),
                    color = Color.White,
                )
            }
        }
        // 卡片标题一律 14（core TypeScale.card）：和 mac `ContinueCard`、
        // Windows `ContinueTemplate` 的 FontSize=14 同一档，不随字数变化。
        Text(
            title,
            style = DvType.CardTitle,
            color = p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 9.dp),
        )
        if (subtitle != null) {
            Text(
                subtitle,
                // 副标题 12.5（core TypeScale.subtitle），与桌面一致。
                style = DvType.Caption,
                color = p.faint,
                maxLines = 1,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
fun WideCard(
    record: PlayRecord,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 200.dp,
    fillWidth: Boolean = false,
) {
    WideCard(
        title = recordTitle(record),
        // 横版剧照优先：继续观看卡是 16:9，横图不用裁切；源没给才退回海报。
        posterPath = record.backdropPath?.takeIf { it.isNotBlank() } ?: record.posterPath,
        onClick = onClick,
        modifier = modifier,
        subtitle = recordSub(record),
        progress = record.progress.toFloat(),
        width = width,
        fillWidth = fillWidth,
    )
}

/**
 * 继续观看卡的标题：和 macOS `ContinueCard.recordTitle` / Windows
 * `MediaText.RecordTitle` 一字不差——「剧名 · 第 N 集」。
 * 季集号由副标题的 `S05E01` 负责，标题里不重复。
 */
private fun recordTitle(record: PlayRecord): String {
    val series = record.seriesTitle?.trim().orEmpty()
    val episode = record.episodeNumber?.takeIf { it > 0 }

    if (series.isNotEmpty()) {
        return if (episode != null) "${cleanTitle(series)} · 第 $episode 集" else cleanTitle(series)
    }
    if (episode != null && looksLikeEpisodeFile(record.title)) {
        return "${seriesTitleFromFile(record.title)} · 第 $episode 集"
    }
    return cleanTitle(record.title)
}

/**
 * 继续观看卡的副标题：`S05E01 · 还剩 24:15` / `已看完`，和桌面两端同一条规则。
 * 剩余时间永远显示——只给百分比看不出还要看多久。
 */
private fun recordSub(record: PlayRecord): String {
    val parts = mutableListOf<String>()
    val episode = record.episodeNumber?.takeIf { it > 0 }
    if (episode != null) {
        // S00 是有效的特别篇，不能过滤成 0；只有无季号时才省略 S。
        val season = record.seasonNumber?.takeIf { it >= 0 }
        parts += if (season != null) "S%02dE%02d".format(season, episode) else "E%02d".format(episode)
    }
    val duration = record.durationSeconds
    val left = (duration - record.positionSeconds).coerceAtLeast(0)
    parts += if (duration <= 0) {
        if (record.positionSeconds > 0) "已看到 ${clockLabel(record.positionSeconds)}" else "时长未知"
    } else if (record.progress >= 0.98) {
        "已看完"
    } else {
        "还剩 ${clockLabel(left)}"
    }
    return parts.joinToString(" · ")
}

/** 秒 → `H:MM:SS` / `M:SS`，和 `MediaText.duration` 同一条。 */
private fun clockLabel(seconds: Long): String {
    val total = seconds.coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/** 未刮削目录的标题是文件名（`剧名 - S01E106.mp4`）：拆出集号前的剧名。 */
private fun seriesTitleFromFile(title: String): String {
    val stem = title.substringBeforeLast('.', missingDelimiterValue = title)
    val cut = Regex("\\s*[-—_·]\\s*[Ss]\\d{1,2}\\s*[Ee]\\d{1,4}.*$")
        .find(stem) ?: Regex("\\s*[-—_·]\\s*[Ee][Pp]?\\s*\\d{1,4}.*$").find(stem)
        ?: Regex("\\s*第\\s*\\d{1,4}\\s*[集话].*$").find(stem)
    val base = if (cut != null) stem.substring(0, cut.range.first) else stem
    return cleanTitle(base).ifBlank { cleanTitle(title) }
}

private fun looksLikeEpisodeFile(title: String): Boolean = listOf(
    Regex("[Ss]\\d{1,2}\\s*[Ee]\\d{1,4}"),
    Regex("^[Ee][Pp]?\\s*\\d{1,4}$"),
    Regex("^第\\s*\\d{1,4}\\s*集$"),
    Regex("^\\[\\d{1,4}\\]"),
).any { it.containsMatchIn(title) }

// ------------------------------------------------------------------ 源图标

/**
 * 源入口图标：自定义源优先读取 ENC 清单内嵌 `iconPng`，其余沿用内置种类图标。
 * 清单读取按源 id / base / kind 缓存，列表滚动时不重复读文件。
 */
@Composable
fun SourceConfigIcon(config: SourceConfig, size: Dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val iconPng = remember(config.id, config.base, config.kind) {
        if (config.kind != "custom") null
        else runCatching {
            val dir = config.dataDir.ifBlank { context.filesDir.absolutePath }
            val file = java.io.File(dir, "custom-sources/assets/${config.base}/manifest.json")
            org.json.JSONObject(file.readText()).optString("iconPng").takeIf { it.isNotBlank() }
        }.getOrNull()
    }
    SourceIcon(kind = config.kind, size = size, modifier = modifier, iconPng = iconPng)
}

@Composable
fun rememberCustomSourceVersion(config: SourceConfig): String? {
    val context = LocalContext.current
    return remember(config.id, config.base, config.kind) {
        if (config.kind != "custom") null
        else runCatching {
            val dir = config.dataDir.ifBlank { context.filesDir.absolutePath }
            val file = java.io.File(dir, "custom-sources/assets/${config.base}/manifest.json")
            val raw = org.json.JSONObject(file.readText()).optString("version").trim()
            raw.takeIf { it.isNotEmpty() }?.let { if (it.startsWith('v')) it else "v$it" }
        }.getOrNull()
    }
}

// ------------------------------------------------------------------ 空态

@Composable
fun EmptyHint(
    glyph: DvGlyph,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(46.dp)
                .clip(RoundedCornerShape(DvRadius.Card))
                .background(p.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(glyph, tint = p.accentInk, sizeDp = 20)
        }
        Text(title, style = DvType.SectionTitle, color = p.text)
        Text(
            message,
            style = DvType.Caption,
            color = p.faint,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(4.dp))
            PrimaryButton(actionLabel, onAction, glyph = DvGlyph.Plus)
        }
    }
}
