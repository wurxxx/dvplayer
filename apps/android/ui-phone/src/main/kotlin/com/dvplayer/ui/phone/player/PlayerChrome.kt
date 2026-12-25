package com.dvplayer.ui.phone.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.offset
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
import androidx.compose.material3.minimumInteractiveComponentSize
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
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.DvOnImage
import com.dvplayer.ui.phone.ui.LocalStillLoader
import com.dvplayer.ui.phone.ui.WatchedBadge

/**
 * 播放页的固定尺寸。
 *
 * 顶栏高走 [DvSpace.ChromeTopHeight]（48，UI-DESIGN §6.6「顶栏高 48 裁决写死，
 * 三端统一」）；底栏 40 维持（§6.6 未裁底栏高）；边距单值 [Edge]（顶 / 底 /
 * 侧钮统一，2026-12 播放页审计）。
 */
object PlayerDimens {
    val TopBar = DvSpace.ChromeTopHeight
    val BottomBar = 40.dp
    val Edge = 12.dp
}

private val white70 = DvOnImage.Secondary
private val white55 = DvOnImage.Tertiary
private val white22 = Color(0x38FFFFFF)

/**
 * 播放页浮层的黑玻璃底（侧钮 / 提示气泡 / 玻璃胶囊）。
 *
 * 与内容页的白玻璃族（[DvPalette.glass]）并存是有意裁决：播放页浮在视频
 * （SurfaceView）上，拿不到底下像素做背景模糊，黑玻璃在任意亮度的画面上都
 * 托得住白字；内容页浮在页面底色上，用白玻璃族与页面统一。裁决详见
 * `docs/UI-DESIGN.md` §6.6。
 */
private val glass = Color(0xCC000000)

/**
 * 播放页图标四簇视觉高度（dp，2026-12 换套裁决，docs/UI-DESIGN.md §6.6）：
 * 按重要性单调递减——主控件 > 侧钮 > 工具行 > 顶栏（修旧版侧钮比主控件大的倒挂）。
 * 盒尺寸不变（36/40/40/32），布局零扰动；线宽不在此处给绝对值，改由
 * [DvIcon] 按 2/24 网格比例随视觉高度派生。
 */
private const val VISUAL_TOP_DP = 16.5f
private const val VISUAL_TOOL_DP = 18f
private const val VISUAL_MAIN_DP = 20f
private const val VISUAL_SIDE_DP = 19f

/** 无涟漪的图标按钮；视觉 40dp，命中区用布局扩到 ≥48（docs §5 触控规格）。 */
@Composable
fun IconAction(
    icon: DvIcon,
    iconSize: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = DvOnImage.Icon,
    contentDescription: String? = null,
    /** false：视觉保持正常、只不响应点击（准备中交互门控，禁用态不置灰）。 */
    enabled: Boolean = true,
    /** 目标视觉高度（dp）：透传 [DvIcon]，同簇统一后图标「看着一样大」。 */
    visualDp: Float,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = contentDescription,
                enabled = enabled,
                onClick = onClick,
            )
            // A6：视觉保留 40dp、命中区 ≥48——minimumInteractiveComponentSize 是
            // 布局扩展（测 40 报 48、内容居中），会溢出 40dp 栏高但不改视觉；
            // enforcement 被关掉时至少还有 40dp 视觉盒兜底。
            .minimumInteractiveComponentSize()
            .size(40.dp),
        contentAlignment = Alignment.Center,
    ) {
        DvIcon(
            icon,
            tint = tint,
            sizeDp = iconSize,
            visualDp = visualDp,
        )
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
    /** 打开 / 加载阶段的壳顶栏只留关闭 + 片名（其余入口还没接上）。 */
    showActions: Boolean = true,
    /**
     * false（准备中，数据还没取到）：右侧入口视觉正常但点击不响应；关闭钮保持可用
     * ——任何时候用户都能退出播放页。
     */
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(PlayerDimens.TopBar)
            // 透明：只留图标，不铺底色。边距与底栏 / 侧钮统一（[PlayerDimens.Edge]）。
            .padding(horizontal = PlayerDimens.Edge),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 顶栏簇光学归一（docs §6.6）：统一盒 36 + 统一视觉高度 [VISUAL_TOP_DP]
        // （16.5dp）；线宽由 DvIcon 按 2/24 网格比例派生——关闭 / 投屏 /
        // 画中画 / 齿轮「看着一样大」且相对粗细一致。
        IconAction(
            DvIcon.Close, 36, onBack,
            contentDescription = "关闭",
            visualDp = VISUAL_TOP_DP,
        )
        // 标题排布：2026-12-25 改裁——手机播放页标题**靠左**（紧跟关闭钮后
        // 起排），不再做「两簇之间居中」；weight(1f) + 省略号照旧，超长截断。
        // 三端统一居中裁决对手机不再约束（docs/UI-DESIGN.md §6.6 / §11.5）。
        Text(
            text = title,
            color = DvOnImage.Primary,
            // 顶栏片名 18sp：第三方播放器参照图实测片名字高占屏高 3.9%，
            // 16sp 只有 3.5%；18sp ≈ 4.0% 对齐参照。播放页浮层标题专用档，
            // 不占全局令牌（§6.6 未钉播放页标题档）。
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 8.dp),
        )
        if (showActions) {
            // 缓冲 / 下载速度放在顶栏右侧（和桌面端一致），不和底部的规格 chip 抢位置：
            // 竖屏短剧的规格行本来就排满了。
            Row(
                verticalAlignment = Alignment.CenterVertically,
            ) {
                bufferSpeedLabel(bufferSpeedBps)?.let { speed ->
                    Text(
                        text = speed,
                        color = DvOnImage.Secondary,
                        fontSize = DvType.Micro.fontSize,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                }
                onCast?.let { cast ->
                    IconAction(
                        DvIcon.Cast, 36, cast,
                        contentDescription = "投屏", enabled = enabled,
                        visualDp = VISUAL_TOP_DP,
                    )
                    Spacer(Modifier.width(4.dp))
                }
                IconAction(
                    DvIcon.Pip, 36, onPip,
                    contentDescription = "画中画", enabled = enabled,
                    visualDp = VISUAL_TOP_DP,
                )
                Spacer(Modifier.width(4.dp))
                onDanmaku?.let { danmaku ->
                    DanmakuAction(danmaku, enabled = enabled)
                    Spacer(Modifier.width(4.dp))
                }
                IconAction(
                    DvIcon.Gear, 36, onSettings,
                    // 齿轮字形近满幅（ink 20/24），按视觉高度 [VISUAL_TOP_DP] 归一，
                    // 盒与同簇统一 36。
                    contentDescription = "设置", enabled = enabled,
                    visualDp = VISUAL_TOP_DP,
                )
            }
        }
    }
}

/**
 * 顶栏的弹幕入口：圆底「弹」字，点开弹幕面板。
 * 圆圈直径 20dp（屏高 4.51%，参照带圈入口 4.80% 差 -6%）：圆形容器
 * 自带视觉重量，比同簇线性图标（视觉 18dp）略大属正常层级——参照图
 * 同款格局（带圈入口比线性图标大一档）。圈内线宽 1.6dp、字 Micro 11.5sp。
 */
@Composable
private fun DanmakuAction(onClick: () -> Unit, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = "弹幕",
                enabled = enabled,
                onClick = onClick,
            )
            // A6：同 [IconAction]——视觉 40dp、命中 ≥48。
            .minimumInteractiveComponentSize()
            .size(40.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .border(width = 1.6.dp, color = DvOnImage.Icon, shape = CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "弹",
                color = DvOnImage.Icon,
                // Micro 11.5：20dp 圈内（内径 ~16.8dp）放得下的最大阶梯档。
                fontSize = DvType.Micro.fontSize,
                fontWeight = FontWeight.Medium,
                // CJK 字体 ascent/descent 不对称，默认字体度量把字面压到
                // 圆心下方（真机实测偏 3.5px）；上移 2dp 光学回正。
                // （新版 Compose 已移除 includeFontPadding 开关，只能光学补。）
                modifier = Modifier.offset(y = (-2).dp),
            )
        }
    }
}

/** 底栏：快退 / 播放暂停 / 快进 + 下一集 / 选集 / 章节 / 倍速 / 音轨 / 字幕。 */
@Composable
fun PlayerBottomBar(
    paused: Boolean,
    speed: Float,
    hasEpisodes: Boolean,
    hasChapters: Boolean,
    chaptersCount: Int,
    onRewind: () -> Unit,
    onToggle: () -> Unit,
    onForward: () -> Unit,
    onEpisodes: () -> Unit,
    onChapters: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
    /** false（准备中）：整条视觉正常但点击不响应（主播放钮也禁——还没有可播的流）。 */
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(PlayerDimens.BottomBar)
            .padding(horizontal = PlayerDimens.Edge),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 底栏簇光学归一（docs §6.6）：快退 / 主播放 / 快进整行统一盒 40 +
        // 视觉高度 [VISUAL_MAIN_DP]（20dp，四档中最大档——核心控件）；
        // 命中区照旧 ≥48。
        IconAction(
            DvIcon.Rewind, 40, onRewind,
            contentDescription = "快退 10 秒", enabled = enabled,
            visualDp = VISUAL_MAIN_DP,
        )
        Spacer(Modifier.width(8.dp))
        IconAction(
            if (paused) DvIcon.Play else DvIcon.Pause,
            40,
            onToggle,
            contentDescription = if (paused) "播放" else "暂停",
            enabled = enabled,
            visualDp = VISUAL_MAIN_DP,
        )
        Spacer(Modifier.width(8.dp))
        IconAction(
            DvIcon.Forward, 40, onForward,
            contentDescription = "快进 10 秒", enabled = enabled,
            visualDp = VISUAL_MAIN_DP,
        )

        Spacer(Modifier.weight(1f))

        PlayerToolActions(
            speed, hasEpisodes, hasChapters, chaptersCount,
            onEpisodes, onChapters, onSpeed, onAudio, onSubtitle,
            enabled = enabled,
        )
    }
}

/**
 * 选集 / 章节 / 倍速 / 音轨 / 字幕，接在播放键右边。
 *
 * 选集只在有分集时出现：电影没有集，摆一个点了是空面板的按钮没意义。
 * 章节同理：无章节的文件不出现章节按钮。
 */
@Composable
private fun PlayerToolActions(
    speed: Float,
    hasEpisodes: Boolean,
    hasChapters: Boolean,
    chaptersCount: Int,
    onEpisodes: () -> Unit,
    onChapters: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
    enabled: Boolean = true,
) {
    // 工具簇光学归一（docs §6.6）：统一盒 40 + 视觉高度 [VISUAL_TOOL_DP]（18dp）。
    if (hasEpisodes) {
        IconAction(
            DvIcon.Episodes, 40, onEpisodes,
            contentDescription = "选集", enabled = enabled,
            visualDp = VISUAL_TOOL_DP,
        )
    }
    if (hasChapters) {
        ChaptersAction(chaptersCount, onChapters, enabled = enabled)
    }
    SpeedAction(speed, onSpeed, enabled = enabled)
    IconAction(
        DvIcon.Audio, 40, onAudio,
        contentDescription = "音轨", enabled = enabled,
        visualDp = VISUAL_TOOL_DP,
    )
    IconAction(
        DvIcon.Subtitle, 40, onSubtitle,
        contentDescription = "字幕", enabled = enabled,
        visualDp = VISUAL_TOOL_DP,
    )
}

/** 章节用「章节 N」文字按钮（和倍速按钮同款式）：章数一眼可见，点开章节列表面板。 */
@Composable
private fun ChaptersAction(count: Int, onClick: () -> Unit, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClickLabel = "章节",
                enabled = enabled,
                onClick = onClick,
            )
            // A6：同 [IconAction]——视觉 40dp、命中 ≥48。
            .minimumInteractiveComponentSize()
            .height(40.dp)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "章节 $count",
            color = DvOnImage.Icon,
            fontSize = DvType.Caption.fontSize,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** 倍速用「1.0×」而不是时钟图标：一眼能看出当前是不是非 1 倍。 */
@Composable
private fun SpeedAction(speed: Float, onClick: () -> Unit, enabled: Boolean = true) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            // A6：同 [IconAction]——视觉 40dp、命中 ≥48。
            .minimumInteractiveComponentSize()
            .height(40.dp)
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
            color = DvOnImage.Icon,
            fontSize = DvType.Caption.fontSize,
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
 * 字号必须显式给：不写就继承 Material 的 16sp，比下面的时间码还大，
 * HEVC / 1080p 这行会喧宾夺主。这里走 [DvType.Caption] 12.5sp：参照
 * 图实测底部信息行字高档与进度行时间码接近，11.5 明显小一档
 * （v4 审计 A3 下限 ≥10.5 仍在约束内）。
 */
@Composable
fun SpecChip(text: String, accent: Boolean = false) {
    Text(
        text = text,
        color = DvOnImage.Primary,
        fontSize = DvType.Caption.fontSize,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .background(
                // 底色收进令牌：强调档走调色板 accentSoft，中性档走
                // OnImagePillBg（黑 40%）——不再硬编码 hex。
                if (accent) DvTheme.palette.accentSoft else DvOnImage.Pill,
                RoundedCornerShape(DvRadius.Badge),
            )
            .padding(horizontal = 5.dp, vertical = 2.dp),
    )
}

/** 进度条圆点（小白色点）视觉半径（dp）：与 4dp 轨道配套（12dp 点）。 */
private const val PROGRESS_KNOB_RADIUS_DP = 6f

/** 圆点中心距轨道两端的最小间距（dp）：已看比例接近 0 / 1 时圆点不出画。 */
private const val PROGRESS_KNOB_EDGE_INSET_DP = 5f

/**
 * 三层进度条：已看（主色）/ 已缓冲（亮白）/ 未看（暗白）。
 *
 * 20dp 的命中区、4dp 轨道（圆点 12dp 配套）；按住拖动预览、松手提交；
 * 点按（总移动小于 [ChapterRules.TAP_MOVEMENT_THRESHOLD_DP]）直接回调 [onTap] 跳到触点比例
 * （和桌面两端的点按口径一致）。
 *
 * 拖动口径：按下后移动超过点按阈值即进拖动——轨道任意位置按下都有反馈，
 * 不再按落点收窄。按下点贴近圆点时触点即圆点附近，knob 跟手拖；落点离
 * 圆点远时第一个 onSeeking 就把 knob 接到手指位置，之后照常接管，松手
 * 提交（onSeekEnd）。点按语义不变：总移动小于阈值、松手 = 跳触点。
 * 章节导航不在这条上：走按钮行里的「章节 N」按钮打开列表面板
 * （见 [PlayerToolActions]）。
 */
@Composable
fun PlayerProgress(
    positionMs: Long,
    bufferedMs: Long,
    durationMs: Long,
    onSeeking: (Float) -> Unit,
    onSeekStart: () -> Unit = {},
    onSeekEnd: () -> Unit = {},
    /** 点按轨道：回调触点比例（0..1），调用方换算成位置提交。 */
    onTap: (Float) -> Unit = {},
    /** false（准备中）：不响应拖动 / 点按（还没有可 seek 的流）。 */
    enabled: Boolean = true,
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
            .pointerInput(total, enabled) {
                if (!enabled) return@pointerInput
                // 不用 detectDragGestures：它要等位移超过系统 touch slop 才启动，
                // 纯点按（手指没怎么动）一次回调都没有，点按 seek 就落不了地。
                // 这里自己走一遍手势：总移动小于点按阈值、松手时算点按（跳触点）；
                // 达到阈值进拖动（预览跟手、松手提交），轨道任意位置按下都有反馈。
                // 阈值和桌面两端同一口径。
                val tapThreshold = ChapterRules.TAP_MOVEMENT_THRESHOLD_DP.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // 和原来一样：进度条上的手势不穿透给底下全屏手势层。
                    down.consume()
                    var dragging = false
                    while (true) {
                        val change = awaitPointerEvent().changes
                            .firstOrNull { it.id == down.id } ?: continue
                        if (!change.pressed) {
                            change.consume()
                            if (dragging) {
                                onSeekEnd()
                            } else {
                                onTap((change.position.x / size.width).coerceIn(0f, 1f))
                            }
                            break
                        }
                        change.consume()
                        if (!dragging && !ChapterRules.isTapMovement(
                                down.position.x, down.position.y,
                                change.position.x, change.position.y,
                                tapThreshold,
                            )
                        ) {
                            // 移动超过点按阈值就进拖动，按下落点在哪都一样：
                            // onSeekStart 让调用方把预览切到拖动态（拖动首帧
                            // 先稳住原位置），随后 onSeeking 用触点比例——落点
                            // 贴近圆点时 knob 跟手，落点离得远时第一个 onSeeking
                            // 就把 knob 接到手指位置。任何位置都不再因落点远离
                            // 圆点而取消整段拖动（旧口径此时零回调，用户感知
                            // 「滑了没反应」）。
                            dragging = true
                            onSeekStart()
                        }
                        if (dragging) {
                            onSeeking((change.position.x / size.width).coerceIn(0f, 1f))
                        }
                    }
                }
            },
    ) {
        // 线画在命中区垂直中心：和两侧时间码光学居中（旧版画在 0.7 高度，
        // 进度线比两侧文字低一截，观感「没对齐」）。
        val cy = size.height * 0.5f
        // 轨道 4dp：2dp 在高密度屏上只有 3px 上下、存在感弱（用户反馈
        // 太细），4dp 取主流播放器控制条 2–4dp 档的上沿。
        val line = 4.dp.toPx()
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
        val inset = PROGRESS_KNOB_EDGE_INSET_DP.dp.toPx()
        val knobX = (size.width * played).coerceIn(inset, size.width - inset)
        drawCircle(color = Color.White, radius = PROGRESS_KNOB_RADIUS_DP.dp.toPx(), center = Offset(knobX, cy))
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
    /** 章节快照；空 = 无章节，按钮行不出章节按钮。 */
    chapters: List<PlayerChapter> = emptyList(),
    /** false（准备中）：进度条与全部按钮视觉正常但点击不响应。 */
    enabled: Boolean = true,
    onSeeking: (Float) -> Unit,
    onSeekStart: () -> Unit,
    onSeekEnd: () -> Unit,
    /** 点按进度条：触点比例（0..1），透传给 [PlayerProgress]。 */
    onTap: (Float) -> Unit = {},
    onRewind: () -> Unit,
    onToggle: () -> Unit,
    onForward: () -> Unit,
    onEpisodes: () -> Unit,
    onChapters: () -> Unit,
    onSpeed: () -> Unit,
    onAudio: () -> Unit,
    onSubtitle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val titleSize = if (overlay) DvType.Caption.fontSize else DvType.CardTitle.fontSize
    // 时间码走 15 档（Body）：第三方播放器参照图实测时间码字高占屏高
    // 2.46%，12.5 只有 1.94%；15sp ≈ 2.4% 对齐参照。
    val timeSize = DvType.Body.fontSize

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
                color = DvOnImage.Primary,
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
                onTap = onTap,
                enabled = enabled,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            Text(
                text = formatTime(model.durationMs),
                color = DvOnImage.Primary,
                fontSize = timeSize,
            )
        }
        if (compact) {
            // 竖屏：快退 / 播放 / 快进和选集、倍速、音轨、字幕同一行（和横屏一致）。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(PlayerDimens.BottomBar)
                    .padding(horizontal = PlayerDimens.Edge),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconAction(
                    DvIcon.Rewind, 40, onRewind,
                    contentDescription = "快退 10 秒", enabled = enabled,
                    visualDp = VISUAL_MAIN_DP,
                )
                Spacer(Modifier.width(8.dp))
                IconAction(
                    if (paused) DvIcon.Play else DvIcon.Pause,
                    40,
                    onToggle,
                    contentDescription = if (paused) "播放" else "暂停",
                    enabled = enabled,
                    visualDp = VISUAL_MAIN_DP,
                )
                Spacer(Modifier.width(8.dp))
                IconAction(
                    DvIcon.Forward, 40, onForward,
                    contentDescription = "快进 10 秒", enabled = enabled,
                    visualDp = VISUAL_MAIN_DP,
                )
                Spacer(Modifier.weight(1f))
                PlayerToolActions(
                    speed = model.speed,
                    hasEpisodes = model.episodes.isNotEmpty(),
                    hasChapters = chapters.isNotEmpty(),
                    chaptersCount = chapters.size,
                    onEpisodes = onEpisodes,
                    onChapters = onChapters,
                    onSpeed = onSpeed,
                    onAudio = onAudio,
                    onSubtitle = onSubtitle,
                    enabled = enabled,
                )
            }
        } else {
            PlayerBottomBar(
                paused = paused,
                speed = model.speed,
                hasEpisodes = model.episodes.isNotEmpty(),
                hasChapters = chapters.isNotEmpty(),
                chaptersCount = chapters.size,
                onRewind = onRewind,
                onToggle = onToggle,
                onForward = onForward,
                onEpisodes = onEpisodes,
                onChapters = onChapters,
                onSpeed = onSpeed,
                onAudio = onAudio,
                onSubtitle = onSubtitle,
                enabled = enabled,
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
                .clip(RoundedCornerShape(DvRadius.Poster))
                .background(stillBrush(index))
                .border(
                    width = if (current) 1.5.dp else 0.5.dp,
                    color = if (current) Color.White else Color(0x1FFFFFFF),
                    shape = RoundedCornerShape(DvRadius.Poster),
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
                // 保持现状光学：旧版 visualDp=null 全盒直绘（sizeDp=14），
                // 三角视觉高度 = 0.56×14 ≈ 7.84dp，此处按同口径给 7.8f；
                // 26 圆不变。
                DvIcon(DvIcon.Play, tint = Color(0xB3FFFFFF), sizeDp = 26, visualDp = 7.8f)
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
                    color = DvOnImage.Primary,
                    fontSize = DvType.Badge.fontSize,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(5.dp)
                        .background(Color(0xB3000000), RoundedCornerShape(DvRadius.Badge))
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
            color = if (current) Color.White else DvOnImage.Primary,
            fontSize = DvType.Caption.fontSize,
            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = episode.subtitle ?: episode.duration,
            color = if (current) white70 else white55,
            // 副行必须显式给字号：不写继承 Material 默认 16sp，比上面
            // 12.5 的集名还大，倒挂（竖排列表同语义行已走 Micro）。
            fontSize = DvType.Micro.fontSize,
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
 * [withEpisodeRecords]）：剧照底部一条细进度条；「已看」（条目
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
                .clip(RoundedCornerShape(DvRadius.Poster))
                .background(stillBrush(index))
                .border(
                    width = if (current) 1.5.dp else 0.5.dp,
                    color = if (current) Color.White else Color(0x1FFFFFFF),
                    shape = RoundedCornerShape(DvRadius.Poster),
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
                    color = DvOnImage.Primary,
                    fontSize = DvType.Badge.fontSize,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(4.dp)
                        .background(Color(0xB3000000), RoundedCornerShape(DvRadius.Badge))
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
                    color = if (current) Color.White else DvOnImage.Primary,
                    fontSize = DvType.Caption.fontSize,
                    fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.weight(1f))
                // 角标优先；仅 records 判定已看完且无角标时退化为灰字。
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
                // 列表副行语义是说明文字，走 Micro（11.5）；Badge（9sp）是
                // 缩略图角标专用档，不再挪用到列表行。
                fontSize = DvType.Micro.fontSize,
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
                    color = DvOnImage.Primary,
                    fontSize = DvType.Caption.fontSize,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "共 ${model.episodes.size} 集",
                    color = white55,
                    // 副信息走 Micro：不写字号会继承 Material 默认 16sp，
                    // 比左边 12.5 的「选集」标题还大。
                    fontSize = DvType.Micro.fontSize,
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

/**
 * 画面两侧的常驻小按钮：锁屏 / 横竖屏切换。
 *
 * 两枚按钮都按状态换字形（不是同一图形变色）：锁定态实心锁梁 / 未锁定态
 * 脱开锁梁；旋转钮按当前方向显示「点一下要去的方向」（竖屏显横手机、
 * 横屏显竖手机）。
 */
@Composable
fun PlayerSideActions(
    locked: Boolean,
    onToggleLock: () -> Unit,
    onRotate: () -> Unit,
    /** 当前是否横屏：决定旋转钮显示哪个目标方向的字形。 */
    landscape: Boolean = false,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth().height(64.dp)) {
        // A7：同栏两枚圆钮统一 40dp；A6：命中区 ≥48（视觉 40 居中）。
        // 边距与顶 / 底栏统一（[PlayerDimens.Edge]）。
        Box(
            modifier = Modifier
                .align(Alignment.CenterStart)
                .padding(start = PlayerDimens.Edge)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onToggleLock,
                )
                .minimumInteractiveComponentSize()
                .size(40.dp)
                .background(glass, RoundedCornerShape(DvRadius.Capsule)),
            contentAlignment = Alignment.Center,
        ) {
            DvIcon(
                if (locked) DvIcon.Lock else DvIcon.Unlock,
                tint = if (locked) DvTheme.palette.accentInk else DvOnImage.Icon,
                // 侧钮簇光学归一（docs §6.6）：统一盒 32 + 视觉高度
                // [VISUAL_SIDE_DP]（19dp）；线宽由 DvIcon 按 2/24 网格比例派生。
                sizeDp = 32,
                visualDp = VISUAL_SIDE_DP,
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = PlayerDimens.Edge)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onRotate,
                )
                .minimumInteractiveComponentSize()
                .size(40.dp)
                .background(glass, RoundedCornerShape(DvRadius.Capsule)),
            contentAlignment = Alignment.Center,
        ) {
            DvIcon(
                if (landscape) DvIcon.RotateToPortrait else DvIcon.RotateToLandscape,
                tint = DvOnImage.Icon,
                // 侧钮簇光学归一：盒与锁统一 32，视觉高度同 [VISUAL_SIDE_DP]。
                sizeDp = 32,
                visualDp = VISUAL_SIDE_DP,
            )
        }
    }
}

/** 拖动 / 长按时的顶部小气泡。 */
@Composable
fun PlayerHintBubble(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = DvOnImage.Primary,
        fontSize = DvType.Micro.fontSize,
        modifier = modifier
            .background(glass, RoundedCornerShape(DvRadius.Badge))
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
            .clip(RoundedCornerShape(DvRadius.Capsule))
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
            color = if (accent) p.onAccent else DvOnImage.Primary,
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
