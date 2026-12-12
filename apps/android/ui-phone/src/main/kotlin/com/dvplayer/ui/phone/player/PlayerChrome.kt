package com.dvplayer.ui.phone.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.DvOnImage
import com.dvplayer.ui.phone.ui.LocalStillLoader
import com.dvplayer.ui.phone.ui.WatchedBadge

/** 播放页的固定尺寸（UI-DESIGN §5：顶栏 40dp / 底栏 48dp）。 */
object PlayerDimens {
    val TopBar = 40.dp
    val BottomBar = 40.dp
    val Edge = 12.dp
}

private val white90 = Color(0xFFF5F5F8)
private val white70 = DvOnImage.Secondary
private val white55 = DvOnImage.Tertiary
private val white22 = Color(0x38FFFFFF)
private val glass = Color(0xCC000000)

/** 无涟漪的图标按钮；播放页的点击区 40dp，视觉大小另给。 */
@Composable
fun IconAction(
    icon: DvIcon,
    iconSize: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Color.White,
    contentDescription: String? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(40.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = contentDescription,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        DvIcon(icon, tint = tint, sizeDp = iconSize)
    }
}

/**
 * 控制层的「底气」：顶上 / 底下的半透明压暗层。
 *
 * 视频是 SurfaceView，Compose 拿不到它背后的像素，做不了逐帧的背景模糊；
 * 这里用两端深、中间渐隐的黑色渐变代替——亮画面（雪景 / 天空）上白字和
 * 白色图标才有对比，也不会像整块灰板那样把画面盖住。
 */
@Composable
fun PlayerScrim(top: Boolean, modifier: Modifier = Modifier) {
    val brush = if (top) {
        Brush.verticalGradient(
            0f to Color.Black.copy(alpha = 0.70f),
            0.45f to Color.Black.copy(alpha = 0.34f),
            1f to Color.Transparent,
        )
    } else {
        Brush.verticalGradient(
            0f to Color.Transparent,
            0.30f to Color.Black.copy(alpha = 0.22f),
            0.62f to Color.Black.copy(alpha = 0.58f),
            1f to Color.Black.copy(alpha = 0.86f),
        )
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(if (top) 112.dp else 190.dp)
            .background(brush),
    )
}

/** 顶栏：关闭 / 片名 / PiP / 弹幕 / 设置。 */
@Composable
fun PlayerTopBar(
    title: String,
    onBack: () -> Unit,
    onPip: () -> Unit,
    /** 弹幕入口；为 null 时不显示（预览 / 不支持弹幕）。 */
    onDanmaku: (() -> Unit)? = null,
    onSettings: () -> Unit,
    /** 投屏入口；为 null 时不显示（演示 / 预览）。 */
    onCast: (() -> Unit)? = null,
    /** 网络缓冲 / 下载速度（字节每秒）；0 或低于 0.05 MB/s 不显示。 */
    bufferSpeedBps: Long = 0,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(PlayerDimens.TopBar)
            // 透明：只留图标，不铺底色。
            .padding(start = 6.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(DvIcon.Close, 22, onBack, contentDescription = "关闭")
        Spacer(Modifier.width(4.dp))
        Text(
            text = title,
            color = Color.White,
            fontSize = DvType.CardTitle.fontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        // 缓冲 / 下载速度放在顶栏右侧（和桌面端一致），不和底部的规格 chip 抢位置：
        // 竖屏短剧的规格行本来就排满了。
        bufferSpeedLabel(bufferSpeedBps)?.let { speed ->
            Text(
                text = speed,
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
        onCast?.let { cast ->
            IconAction(DvIcon.Cast, 22, cast, contentDescription = "投屏")
            Spacer(Modifier.width(2.dp))
        }
        IconAction(DvIcon.Pip, 22, onPip, contentDescription = "画中画")
        Spacer(Modifier.width(2.dp))
        onDanmaku?.let { danmaku ->
            DanmakuAction(danmaku)
            Spacer(Modifier.width(2.dp))
        }
        IconAction(DvIcon.Gear, 22, onSettings, contentDescription = "设置")
    }
}

/** 顶栏的弹幕入口：一个「弹」字，点开弹幕面板。 */
@Composable
private fun DanmakuAction(onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(40.dp)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = "弹幕",
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "弹",
            color = Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** 底栏：快退 / 播放暂停 / 快进 + 下一集 / 倍速 / 音轨 / 字幕。 */
@Composable
fun PlayerBottomBar(
    paused: Boolean,
    speed: Float,
    hasEpisodes: Boolean,
    onRewind: () -> Unit,
    onToggle: () -> Unit,
    onForward: () -> Unit,
    onEpisodes: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(PlayerDimens.BottomBar)
            .padding(start = 8.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconAction(DvIcon.Rewind, 26, onRewind, contentDescription = "快退 10 秒")
        Spacer(Modifier.width(8.dp))
        IconAction(
            if (paused) DvIcon.Play else DvIcon.Pause,
            if (paused) 28 else 26,
            onToggle,
            contentDescription = if (paused) "播放" else "暂停",
        )
        Spacer(Modifier.width(8.dp))
        IconAction(DvIcon.Forward, 26, onForward, contentDescription = "快进 10 秒")

        Spacer(Modifier.weight(1f))

        PlayerToolActions(speed, hasEpisodes, onEpisodes, onSpeed, onAudio, onSubtitle)
    }
}

/**
 * 选集 / 倍速 / 音轨 / 字幕，接在播放键右边。
 *
 * 选集只在有分集时出现：电影没有集，摆一个点了是空面板的按钮没意义。
 */
@Composable
private fun PlayerToolActions(
    speed: Float,
    hasEpisodes: Boolean,
    onEpisodes: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
) {
    if (hasEpisodes) {
        IconAction(DvIcon.Episodes, 22, onEpisodes, contentDescription = "选集")
    }
    SpeedAction(speed, onSpeed)
    IconAction(DvIcon.Audio, 22, onAudio, contentDescription = "音轨")
    IconAction(DvIcon.Subtitle, 24, onSubtitle, contentDescription = "字幕")
}

/** 倍速用「1.0×」而不是时钟图标：一眼能看出当前是不是非 1 倍。 */
@Composable
private fun SpeedAction(speed: Float, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .height(40.dp)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 1.25× 这类档位用两位，别被四舍五入成 1.3×。
        val text = when {
            speed % 1f == 0f -> "${speed.toInt()}.0×"
            (speed * 10f) % 1f == 0f -> "%.1f×".format(speed)
            else -> "%.2f×".format(speed)
        }
        Text(
            text = text,
            color = Color.White,
            fontSize = DvType.Micro.fontSize,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** 缓冲 / 下载速度：0.05 MB/s 以下当没有（和桌面端一致）。 */
private fun bufferSpeedLabel(bytesPerSecond: Long): String? {
    val mb = bytesPerSecond / 1024.0 / 1024.0
    return if (mb >= 0.05) "↓ %.1f MB/s".format(mb) else null
}

/**
 * 规格行的一格。
 *
 * 字号必须显式给：不写就继承 Material 的 16sp，比下面的时间码（10–11sp）
 * 还大，HEVC / 1080p 这行会喧宾夺主。这里固定 10sp，只比角标略大。
 */
@Composable
fun SpecChip(text: String, accent: Boolean = false) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .background(
                if (accent) DvTheme.palette.accent.copy(alpha = 0.24f) else Color(0x66000000),
                RoundedCornerShape(4.dp),
            )
            .padding(horizontal = 5.dp, vertical = 2.dp),
    )
}

/**
 * 三层进度条：已看（主色）/ 已缓冲（亮白）/ 未看（暗白）。
 *
 * 18dp 的命中区，线只有 2dp；点轨道任意位置就跳，拖动时只回调比例，
 * 由调用方决定是否立刻 seek（网络流应该松手才 seek）。
 */
@Composable
fun PlayerProgress(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    onSeeking: (Float) -> Unit,
    onSeekStart: () -> Unit = {},
    onSeekEnd: () -> Unit = {},
    modifier: Modifier = Modifier,
    height: Int = 20,
) {
    val total = durationMs.coerceAtLeast(1)
    val played = (positionMs.toFloat() / total).coerceIn(0f, 1f)
    val buffered = (bufferedMs.toFloat() / total).coerceIn(played, 1f)
    // 强调色跟设置走：进度条已看部分、选中态都用它。
    val accent = DvTheme.palette.accent

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(height.dp)
            .pointerInput(total) {
                detectDragGestures(
                    onDragStart = { offset ->
                        onSeekStart()
                        onSeeking((offset.x / size.width).coerceIn(0f, 1f))
                    },
                    onDrag = { change, _ ->
                        onSeeking((change.position.x / size.width).coerceIn(0f, 1f))
                    },
                    onDragEnd = { onSeekEnd() },
                    onDragCancel = { onSeekEnd() },
                )
            },
    ) {
        // 命中区留高，线画在靠下：视觉上贴近按钮，手指也好点。
        val cy = size.height * 0.7f
        val line = 2.dp.toPx()
        // 三段要一眼分得开：已播 = 强调色，已缓冲 = 亮白，未缓冲 = 中性深灰。
        // 用不透明色而不是白色半透：半透会和底下的画面混色，亮画面上「已缓冲」
        // 和「未缓冲」会挤成同一个灰度。压在底部渐变压暗层上时，固定色反而更稳。
        val trackColor = Color(0xFF4A4B50)
        val bufferColor = Color(0xFFDADBE1)
        val radius = CornerRadius(line / 2f)
        drawRoundRect(
            color = trackColor,
            topLeft = Offset(0f, cy - line / 2f),
            size = Size(size.width, line),
            cornerRadius = radius,
        )
        drawRoundRect(
            color = bufferColor,
            topLeft = Offset(0f, cy - line / 2f),
            size = Size(size.width * buffered, line),
            cornerRadius = radius,
        )
        drawRoundRect(
            color = accent,
            topLeft = Offset(0f, cy - line / 2f),
            size = Size(size.width * played, line),
            cornerRadius = radius,
        )
        val knobX = (size.width * played).coerceIn(5.dp.toPx(), size.width - 5.dp.toPx())
        drawCircle(color = Color.White, radius = 4.5.dp.toPx(), center = Offset(knobX, cy))
    }
}

/**
 * 播放页底部控制层：片名 / 规格 / 时间进度 + 按钮行。
 *
 * 整块只画一次背景——横屏半透明渐变压在画面上，竖屏用页面底色紧贴视频。
 * 拆成「元信息」和「按钮」两个控件各自画渐变时，接缝处会露出色差。
 */
@Composable
fun PlayerBottomChrome(
    model: PlayerUiModel,
    positionMs: Long,
    paused: Boolean,
    /** true：叠在视频画面内；false：视频下方（占布局）。 */
    overlay: Boolean,
    /** 竖屏悬浮时只留进度 + 按钮，片名在顶栏、规格在视频下方。 */
    compact: Boolean = false,
    onSeeking: (Float) -> Unit,
    onSeekStart: () -> Unit,
    onSeekEnd: () -> Unit,
    onRewind: () -> Unit,
    onToggle: () -> Unit,
    onForward: () -> Unit,
    onEpisodes: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val titleSize = if (overlay) 12.sp else 14.sp
    val timeSize = if (overlay) 10.sp else 11.sp

    // 透明：叠在画面上，不铺底色。
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = if (compact) 4.dp else 0.dp),
    ) {
        // 规格行：横屏贴在底部控制条上方，竖屏贴在视频下方（控制层的最上面）。
        if (model.chips.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = PlayerDimens.Edge,
                        end = PlayerDimens.Edge,
                        top = if (overlay) 8.dp else 0.dp,
                    ),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                model.chips.forEach { SpecChip(it.text, it.accent) }
            }
            Spacer(Modifier.height(4.dp))
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = PlayerDimens.Edge, vertical = 0.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = formatTime(positionMs),
                color = Color.White,
                fontSize = timeSize,
                fontWeight = FontWeight.Medium,
            )
            PlayerProgress(
                positionMs = positionMs,
                bufferedMs = model.bufferedMs,
                durationMs = model.durationMs,
                onSeeking = onSeeking,
                onSeekStart = onSeekStart,
                onSeekEnd = onSeekEnd,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            Text(
                text = formatTime(model.durationMs),
                color = Color.White,
                fontSize = timeSize,
            )
        }
        if (compact) {
            // 竖屏：快退 / 播放 / 快进和选集、倍速、音轨、字幕同一行（和横屏一致）。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PlayerDimens.BottomBar)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconAction(DvIcon.Rewind, 26, onRewind, contentDescription = "快退 10 秒")
                Spacer(Modifier.width(8.dp))
                IconAction(
                    if (paused) DvIcon.Play else DvIcon.Pause,
                    if (paused) 28 else 26,
                    onToggle,
                    contentDescription = if (paused) "播放" else "暂停",
                )
                Spacer(Modifier.width(8.dp))
                IconAction(DvIcon.Forward, 26, onForward, contentDescription = "快进 10 秒")
                Spacer(Modifier.weight(1f))
                PlayerToolActions(
                    speed = model.speed,
                    hasEpisodes = model.episodes.isNotEmpty(),
                    onEpisodes = onEpisodes,
                    onSpeed = onSpeed,
                    onAudio = onAudio,
                    onSubtitle = onSubtitle,
                )
            }
        } else {
            PlayerBottomBar(
                paused = paused,
                speed = model.speed,
                hasEpisodes = model.episodes.isNotEmpty(),
                onRewind = onRewind,
                onToggle = onToggle,
                onForward = onForward,
                onEpisodes = onEpisodes,
                onSpeed = onSpeed,
                onAudio = onAudio,
                onSubtitle = onSubtitle,
            )
        }
    }
}

/**
 * 选集卡片条：16:9 剧照 + 集号 + 分集名，当前集白框高亮。
 *
 * 剧照由 [PlayerEpisode.stillPath] 提供（走播放 Activity 给的加载器）；
 * 没有剧照 / 还没加载出来时画一个带集号的深色占位，不让卡片变成一块空白。
 */
@Composable
fun EpisodeStrip(
    episodes: List<PlayerEpisode>,
    onPickEpisode: (Int) -> Unit,
    modifier: Modifier = Modifier,
    cardWidth: Dp = 152.dp,
) {
    val currentIndex = episodes.indexOfFirst { it.current }
    val state = rememberLazyListState(
        // 当前集左侧留一张：打开面板就能看到前后集。
        initialFirstVisibleItemIndex = (currentIndex - 1).coerceAtLeast(0),
    )
    LazyRow(
        state = state,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(episodes.size) { index ->
            EpisodeCard(
                episode = episodes[index],
                index = index,
                width = cardWidth,
                onClick = { onPickEpisode(index) },
            )
        }
    }
}

@Composable
private fun EpisodeCard(
    episode: PlayerEpisode,
    index: Int,
    width: Dp,
    onClick: () -> Unit,
) {
    val current = episode.current
    // 剧照要现取：路径交给播放 Activity 提供的加载器（复用 DvRepository 的缓存）。
    val loader = LocalStillLoader.current
    var still by remember(episode.stillPath) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(episode.stillPath, loader) {
        val path = episode.stillPath?.takeIf { it.isNotBlank() }
        still = if (path != null) loader?.invoke(path) else null
    }
    Column(
        modifier = Modifier
            .width(width)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(7.dp))
                .background(stillBrush(index))
                .border(
                    width = if (current) 1.5.dp else 0.5.dp,
                    color = if (current) Color.White else Color(0x1FFFFFFF),
                    shape = RoundedCornerShape(7.dp),
                ),
        ) {
            // 有真剧照就铺上；没有时用一角柔光占位。
            still?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } ?: Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            0f to Color(0x33FFFFFF),
                            1f to Color.Transparent,
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(26.dp)
                    .background(Color(0x2EFFFFFF), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                DvIcon(DvIcon.Play, tint = Color(0xB3FFFFFF), sizeDp = 14)
            }
            // 底部压暗，托住时长角标。
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            1f to Color(0xA6000000),
                        ),
                    ),
            )
            Text(
                text = episode.duration,
                color = DvOnImage.Secondary,
                fontSize = DvType.Badge.fontSize,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(horizontal = 5.dp, vertical = 4.dp),
            )
            if (current) {
                Text(
                    text = "播放中",
                    color = Color.White,
                    fontSize = DvType.Badge.fontSize,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                        .background(Color(0xB3000000), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                )
            }
            if (episode.watched) {
                WatchedBadge(Modifier.align(Alignment.TopEnd))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = episode.title,
            color = if (current) Color.White else white90,
            fontSize = DvType.Caption.fontSize,
            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = episode.subtitle ?: episode.duration,
            color = if (current) white70 else white55,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 选集面板的竖排列表：一行一集（剧照 + 集号 + 进度），当前集白框高亮。
 *
 * 面板加高到约 2/3 屏高后横排卡片一条摆不下几集（用户反馈「太小了，
 * 选集都不方便」），改成像桌面端右侧选集面板那样的竖排列表：打开时滚到
 * 当前集（前面留一集，和横排卡片条同一约定），内部滚动。
 *
 * 每集的播放进度与「观看」页继续观看同源（核心 `records()`，见
 * [withEpisodeRecords]）：剧照底部一条细进度条；「已看」（口径 b：条目
 * 服务器标记或进度 ≥ 99.5%）在剧照右上角画 [WatchedBadge]，仅 records
 * 判定已看完（≥ 98%）且无角标时退化为灰字「已看完」。
 *
 * 集数少（≤ [EAGER_ROW_LIMIT]）时用 Column + verticalScroll：面板跟着
 * 内容收，三五个集的短剧不会撑出一大截空玻璃；集数多才用 LazyColumn
 * （剧照位图按需组合，一百多集不会一次全解出来）。
 */
@Composable
fun EpisodeRecordList(
    episodes: List<PlayerEpisode>,
    onPickEpisode: (Int) -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp,
) {
    val currentIndex = episodes.indexOfFirst { it.current }
    // 当前集上面留一行：打开面板就能看到前一集和它。
    val firstVisible = (currentIndex - 1).coerceAtLeast(0)
    val listModifier = modifier
        .fillMaxWidth()
        .heightIn(max = maxHeight)
    if (episodes.size <= EAGER_ROW_LIMIT) {
        Column(
            modifier = listModifier.verticalScroll(rememberScrollState()),
        ) {
            episodes.forEachIndexed { index, episode ->
                EpisodeRecordRow(
                    episode = episode,
                    index = index,
                    onClick = { onPickEpisode(index) },
                )
            }
        }
    } else {
        val state = rememberLazyListState(initialFirstVisibleItemIndex = firstVisible)
        LazyColumn(
            state = state,
            modifier = listModifier,
        ) {
            itemsIndexed(episodes) { index, episode ->
                EpisodeRecordRow(
                    episode = episode,
                    index = index,
                    onClick = { onPickEpisode(index) },
                )
            }
        }
    }
}

/** 集数不超过它就直接组合所有行（面板随内容收），多了才走 LazyColumn。 */
private const val EAGER_ROW_LIMIT = 10

/** 选集列表的一行：96×54 剧照 + 集号 + 分集名 / 进度；点整行换集。 */
@Composable
private fun EpisodeRecordRow(
    episode: PlayerEpisode,
    index: Int,
    onClick: () -> Unit,
) {
    val current = episode.current
    // 剧照要现取：和横排卡片条同一个加载器（复用 DvRepository 的缓存）。
    val loader = LocalStillLoader.current
    var still by remember(episode.stillPath) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(episode.stillPath, loader) {
        val path = episode.stillPath?.takeIf { it.isNotBlank() }
        still = if (path != null) loader?.invoke(path) else null
    }
    val record = episode.record
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(width = 96.dp, height = 54.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(stillBrush(index))
                .border(
                    width = if (current) 1.5.dp else 0.5.dp,
                    color = if (current) Color.White else Color(0x1FFFFFFF),
                    shape = RoundedCornerShape(7.dp),
                ),
        ) {
            // 有真剧照就铺上；没有时用一角柔光占位（和横排卡片条一致）。
            still?.let {
                Image(
                    bitmap = it.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } ?: Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            0f to Color(0x33FFFFFF),
                            1f to Color.Transparent,
                        ),
                    ),
            )
            if (current) {
                Text(
                    text = "播放中",
                    color = Color.White,
                    fontSize = DvType.Badge.fontSize,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                        .background(Color(0xB3000000), RoundedCornerShape(3.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            if (episode.watched) {
                WatchedBadge(Modifier.align(Alignment.TopEnd))
            }
            // 细进度条：压在看图底部（详情页选集卡同一位置）。当前集的
            // 高亮是白框，进度条用强调色不会和它连成一条。
            if (record != null && record.showsBar) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.Black.copy(alpha = 0.4f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(record.fraction)
                            .fillMaxHeight()
                            .background(DvTheme.palette.accent),
                    )
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = episode.title,
                    color = if (current) Color.White else white90,
                    fontSize = DvType.Caption.fontSize,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                // 角标（口径 b）优先；仅 records 判定已看完且无角标时退化为灰字。
                if (record?.finished == true && !episode.watched) {
                    Text(
                        text = "已看完",
                        color = white55,
                        fontSize = DvType.Micro.fontSize,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
            Text(
                text = episode.subtitle ?: episode.duration,
                color = if (current) white70 else white55,
                fontSize = DvType.Badge.fontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 占位剧照：一组偏冷的暗色，按集号轮换，避免整条同色。 */
private fun stillBrush(index: Int): Brush {
    val palette = listOf(
        Color(0xFF3A4A63) to Color(0xFF0F1620),
        Color(0xFF5A4030) to Color(0xFF1A120C),
        Color(0xFF2E4A40) to Color(0xFF0D1A15),
        Color(0xFF4A2F3F) to Color(0xFF1A0E15),
        Color(0xFF3F3B58) to Color(0xFF14121F),
    )
    val (start, end) = palette[index % palette.size]
    return Brush.linearGradient(listOf(start, end))
}

/** 竖屏视频下方：简介 + 选集卡片条（横屏没有这块，收在菜单里）。 */
@Composable
fun PlayerPortraitDetails(
    model: PlayerUiModel,
    onPickEpisode: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** 选集面板打开时把页面里这条收起来，避免和弹层重复。 */
    showEpisodes: Boolean = true,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        model.overview?.let { overview ->
            Spacer(Modifier.height(10.dp))
            Text(
                text = "简介",
                color = white55,
                fontSize = DvType.Micro.fontSize,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(horizontal = PlayerDimens.Edge),
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = overview,
                color = white70,
                fontSize = DvType.Caption.fontSize,
                lineHeight = 17.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = PlayerDimens.Edge),
            )
        }

        if (showEpisodes && model.episodes.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = PlayerDimens.Edge),
            ) {
                Text(
                    text = "选集",
                    color = white90,
                    fontSize = DvType.Caption.fontSize,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "共 ${model.episodes.size} 集",
                    color = white55,
                )
            }
            Spacer(Modifier.height(8.dp))
            EpisodeStrip(
                episodes = model.episodes,
                onPickEpisode = onPickEpisode,
                cardWidth = 132.dp,
            )
        }
        Spacer(Modifier.height(4.dp))
    }
}

/** 画面两侧的常驻小按钮：锁屏 / 横竖屏切换。 */
@Composable
fun PlayerSideActions(
    locked: Boolean,
    onToggleLock: () -> Unit,
    onRotate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth().height(64.dp)) {
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = 10.dp)
                .size(36.dp)
                .background(glass, RoundedCornerShape(18.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onToggleLock,
                ),
            contentAlignment = Alignment.Center,
        ) {
            DvIcon(
                DvIcon.Lock,
                tint = if (locked) DvTheme.palette.accentInk else Color.White,
                sizeDp = 18,
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 10.dp)
                .size(40.dp)
                .background(glass, RoundedCornerShape(20.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onRotate,
                ),
            contentAlignment = Alignment.Center,
        ) {
            DvIcon(
                DvIcon.Rotate,
                tint = Color.White,
                sizeDp = 22,
            )
        }
    }
}

/** 拖动 / 长按时的顶部小气泡。 */
@Composable
fun PlayerHintBubble(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = Color.White,
        fontSize = DvType.Micro.fontSize,
        modifier = modifier
            .background(glass, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

/** 玻璃上的胶囊按钮：用于画面上浮出的「跳过片尾」这类轻操作。 */
@Composable
fun PlayerPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Boolean = true,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(if (accent) p.accent else glass)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            // 填充上的文字要用 onAccent：accentInk 是「强调色当文字」的色，
            // 放在 accent 填充上会糊成一片（截图里就是一块没有字的橙色胶囊）。
            color = if (accent) p.onAccent else Color.White,
            fontSize = DvType.Caption.fontSize,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** 占位画面：静态截图和没有视频时用。接内核后换成 SurfaceView。 */
@Composable
fun PlayerVideoPlaceholder(label: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
            Brush.linearGradient(
                listOf(Color(0xFF4E4231), Color(0xFF2C2721), Color(0xFF141317)),
            ),
        ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = Color(0x12FFFFFF),
            fontSize = DvType.Micro.fontSize,
        )
    }
}
