package com.dvplayer.ui.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay

/** 设计稿 DarkNeutral 的缓冲 / 未缓冲两档灰。 */
private val BufferedColor = Color(0xFFDADBE1)
private val UnbufferedColor = Color(0xFF4A4B50)

/** 面板玻璃底（飞牛播放器口径：标签行下方的半透明深色面板）。 */
private val PanelScrim = Color(0xE60D0E12)

/** 选中标签（白底深字「原画」胶囊，同飞牛截图）。 */
private val TabSelectedBg = Color(0xFFF2F3F5)
private val TabSelectedInk = Color(0xFF14151A)

/** 标签行下方内容区的种类（面板 / 选集抽屉 / 信息层）。 */
internal enum class TvSheetKind { NONE, INFO, EPISODES, PANEL }

/**
 * 控制层渲染的内容形态：可见时取实时 [current]；隐藏（退场动画期）时冻结隐藏前最后显示的
 * [lastVisible]，绝不回退到更早的历史非空面板——否则从纯进度控制条（[TvSheetKind.NONE]）
 * 按 BACK 时，退场帧会误切弹出形态、把标签行闪到屏幕上方。
 */
internal fun resolvePlaybackSheet(
    chromeVisible: Boolean,
    current: TvSheetKind,
    lastVisible: TvSheetKind,
): TvSheetKind = if (chromeVisible) current else lastVisible

/**
 * TV 播放屏：整屏视频 + 顶部标题 + 控制层（飞牛播放器口径，2026-12 改）。
 *
 * 控制层两种形态（互斥，见 [popupMode]）：
 * - 控制条形态（无内容展开）：底部锚定，标签行 → 进度条 + 提示行；
 * - 弹出形态（内容展开）：标签行固定在屏幕上方稳定位置（[TvPopupTopOffset]），
 *   内容区从标签行往下展开、高度受限时在内容区内滚动；弹出期间底部进度条让位
 *   （收起），关闭后恢复。各标签内容量不同但弹出形态顶边不动，不随内容跳。
 *
 * 键位（[com.dvplayer.app.tv.routeTvKey] 分发，屏幕只管画）：
 * - 初始控制层隐藏；按上不唤出、任意键也不唤出；
 * - 第一下 ↓ 只唤出底部进度控制条（进度 + 时长 + 标签行，不展开菜单，可 ←→ seek）；
 *   第二下 ↓（或 MENU）把焦点送进标签行，焦点落在标签上自动展开对应内容（整体从
 *   标签行下沿向下展开动画），不再需要 OK 确认；
 * - 标签行内 ←→ 移焦切标签、↓ / OK 进内容第一项（选集抽屉 = 当前剧集卡）；
 *   内容内 ↑ 逐项上移、首项再 ↑ 回标签行（多季抽屉剧集行 ↑ 先回季胶囊行）、OK 确认；
 *   信息标签聚焦即显示信息层；BACK 隐藏控制条；
 * - 非控制态：OK 播放/暂停（出错重试）、←/→ 与快进/快退键同为按住累计、不按了
 *   之后单次 seek（直播禁用）；暂停时屏幕中央显示大播放钮（点按 / OK 继续）；
 * - 播放中 4.5s 无操作自动隐藏控制层（焦点在标签行 / 面板 / 抽屉里也隐藏）。
 *
 * 准备阶段（[preparing]）：媒体库数据还没回来、会话未建立时界面就是本屏——
 * 视频区为空（窗口黑底），中间浮「正在加载…」加载提示（转圈 + 文字，无胶囊
 * 背景）；顶栏只在已有标题时显示（切集时顶栏立即换新集名，首次打开无标题）。
 * 数据就绪后宿主交叉淡入真正的播放层，播放中缓冲显同形态「正在缓冲…」提示
 * （无胶囊背景）。
 */
@Composable
fun TvPlaybackScreen(
    ui: TvPlaybackUi,
    title: String,
    sourceId: String,
    state: TvPlaybackState,
    error: String?,
    onRetry: () -> Unit,
    onSeek: (Long) -> Unit,
    onTogglePause: () -> Unit,
    onCycleAudio: () -> Unit,
    onToggleSubtitle: () -> Unit,
    seasons: List<TvSeason>,
    activeSeason: Int,
    episodes: List<TvEpisode>,
    onSeasonSelect: (Int) -> Unit,
    onPlayEpisode: (String) -> Unit,
    spec: TvSpec?,
    onSelectTrack: (TvTrackPanelKind, String?) -> Unit,
    /**
     * 准备阶段（会话未建立）：与起播连接期同一「正在加载…」加载提示
     * （转圈 + 文字、无胶囊背景），顶栏有标题即显示。
     */
    preparing: Boolean = false,
    /** 光盘标题选择回调（「标题」标签页，只有原盘有）：参数是标题索引。 */
    onSelectDiscTitle: (Int) -> Unit = {},
    /** 倍速选择回调（1.0× / 1.25× / 1.5× / 2.0× / 0.5×）。 */
    onSetSpeed: (Float) -> Unit = {},
    /** 画面比例选择回调（「原画」标签页）：空串 = 适应（默认）。 */
    onSetAspect: (String) -> Unit = {},
    /** 当前画面比例（显示在「原画」标签页里）。 */
    aspectMode: String = "",
    /** 设置标签页的开关键值（HDR 直出 / 音频直通 / 自动连播 / 解码方式）。 */
    settings: TvPlaybackSettings = TvPlaybackSettings.Default,
    onToggleHdrPassthrough: (Boolean) -> Unit = {},
    onToggleAudioPassthrough: (Boolean) -> Unit = {},
    onToggleAutoNext: (Boolean) -> Unit = {},
    onToggleDecodeMode: (Boolean) -> Unit = {},
    onSwitchKernel: (String) -> Unit = {},
    video: @Composable () -> Unit,
    /**
     * 视频之上、控制层之下的字幕叠层（宿主给 Media3 的 SubtitleView；ui-tv
     * 自身不依赖 media3-ui）。默认空：mpv 内核自己把字画进画面，不叠。
     */
    subtitleOverlay: @Composable () -> Unit = {},
    /**
     * 全屏 libass 特效字幕叠层（盖在视频和 `subtitleOverlay` 之上）。放全屏根 Box 而
     * 非底部 wrap-content 字幕盒，保证顶部注释 `\an8` 与 `\pos` 任意定位坐标准确。
     * 非 ASS 轨 / 非 Media3 内核时宿主传默认空实现即可。
     */
    assSubtitleOverlay: @Composable () -> Unit = {},
    /** 字幕面板的补充提示（如外挂字幕加载中）；null 不显示。 */
    subtitleNote: String? = null,
) {
    val palette = DvTheme.palette
    // 打开阶段：内核还没起播（started=false）且时长未知。直播 / 无时长流时长恒为 0，
    // 用 started 判定起播完成，起播后照常淡出。失败重试时 started 清回 false、
    // buffering 置 true：旧时长还在也要重新显示加载层。
    val loadingNow = error == null && !state.started &&
        (state.durationMs == 0L || state.buffering)
    // 播放中等缓存：暂停时内核可能仍报 paused-for-cache / STATE_BUFFERING，不算缓冲；
    // 延迟 260ms 再浮提示，避开拖动 / 切轨的短闪。
    val bufferingSignal = !loadingNow && state.buffering && !state.paused && error == null
    var showBuffering by remember { mutableStateOf(false) }
    LaunchedEffect(bufferingSignal) {
        if (bufferingSignal) {
            delay(260)
            showBuffering = true
        } else {
            showBuffering = false
        }
    }
    // 控制层可见性只由 Activity 键路由翻（↓ / MENU 置真、BACK 置假）；这里只在
    // 已可见时做 4.5s 无操作淡出。播放中焦点在标签行 / 面板 / 抽屉里也照常淡出
    // （长时间不操作控制层应自己收起）；起播加载 / 出错期间不淡出。
    // 任意键只重置计时（controlsTick），不再唤出控制层。
    // 暂停时自动显示控制条（时间进度 / 总时长），并在暂停期间不自动隐藏；
    // 显式按 BACK 关闭仍可临时收起，下次暂停再自动唤出。
    LaunchedEffect(state.paused, loadingNow, error) {
        if (state.paused && !loadingNow && error == null) {
            ui.controlsVisible = true
        }
    }
    LaunchedEffect(
        ui.controlsTick,
        ui.controlsVisible,
        loadingNow,
        ui.focusBarRequested,
        state.paused,
    ) {
        if (!ui.controlsVisible || error != null) return@LaunchedEffect
        if (loadingNow || state.paused) return@LaunchedEffect
        // 正在把焦点送进标签行的过渡帧也不淡出；focusBarRequested 在 keys 里：
        // 请求被消费（成功或失败）后计时重新从 0 起算。
        if (ui.focusBarRequested) return@LaunchedEffect
        delay(4500)
        if (ui.controlsVisible && !loadingNow) {
            ui.closeControls()
        }
    }
    // 出错强制控制层让位（chromeVisible 含 error == null）：这也是一条隐藏路径，
    // 与 BACK / 自动隐藏同口径同步清焦点 / 面板标志——否则标志残留在「可见但
    // 让位」的错位态，OK / ↓ 会被控制层分支吞掉（错误层写着「按 OK 重试」却
    // 按不通）。错误消失（重试成功）不动状态：控制层保持隐藏，按键再唤出。
    LaunchedEffect(error) {
        if (error != null) ui.closeControls()
    }
    // Activity 请求把焦点送进底部标签行第一颗标签：等组合完再要焦点。
    // 焦点落在标签上会由 onFocusChanged 自动展开对应内容（focusTag）。
    LaunchedEffect(ui.focusBarRequested, ui.controlsVisible, loadingNow) {
        if (!ui.focusBarRequested) return@LaunchedEffect
        // 加载期间按 ↓ 只是唤出壳，请求不带进真正起播后的控制条。
        if (loadingNow || !ui.controlsVisible) {
            ui.focusBarRequested = false
            return@LaunchedEffect
        }
        withFrameNanos { }
        // 请求标记不能在 withFrameNanos 之前消费：它同时是本 effect 的 key，提前置假
        // 会触发重组合把本协程在挂起处取消，requestFocus 永远执行不到。
        if (!ui.focusBarRequested || !ui.controlsVisible || loadingNow) {
            ui.focusBarRequested = false
            return@LaunchedEffect
        }
        ui.focusBarRequested = false
        val first = if (!ui.live && ui.episodesAvailable) TvPlaybackTab.EPISODES else TvPlaybackTab.ORIGINAL
        runCatching {
            ui.tabRequesters.getValue(first).requestFocus()
            // 真实焦点回调会再调一次 focusTag（幂等）；请求阶段先置态，保证连续按键不误判。
            ui.focusTag(first)
        }.onFailure {
            ui.focusTag(first)
        }
    }
    // 季胶囊请求器（与标签行 / 面板第一项同一套「屏幕层落焦」约定）：多季抽屉
    // 剧集行 ↑ 时由下面的 panelFocusTick effect 落当前季胶囊。
    val seasonRequesters = remember(seasons) { seasons.map { FocusRequester() } }

    // 焦点落当前标签胶囊（面板 / 抽屉 ↑ 回标签行共用）。失败时清焦点标记，
    // 避免状态停在「以为有焦点」的假象上。
    fun requestTagRowFocus(ui: TvPlaybackUi) {
        val requester = ui.tabRequesters[ui.activeTab] ?: return
        runCatching {
            requester.requestFocus()
            ui.barFocused = true
            ui.tagRowFocused = true
            ui.panelFocused = false
            ui.panelContentFocused = false
        }.onFailure {
            ui.barFocused = false
            ui.panelFocused = false
            ui.tagRowFocused = false
            ui.panelContentFocused = false
        }
    }

    // 面板内容 / 标签行 / 季胶囊之间的焦点落点（panelFocusTick 自增触发）：
    // - panelOnTabRowRequest = true：落当前标签胶囊（面板内容 ↑ 回标签行 / 选完值回标签行）；
    // - panelOnSeasonsRequest = true：落当前季胶囊（多季抽屉剧集行 ↑；单季没有
    //   胶囊，回退到标签行落点）；
    // - 否则落当前标签内容第一项（标签行 ↓ / OK 进内容）；选集抽屉的剧集行由
    //   TvEpisodeDrawer 自己落焦点（当前集）。
    LaunchedEffect(ui.panelFocusTick) {
        if (!ui.controlsVisible || loadingNow) return@LaunchedEffect
        // 面板 / 抽屉没展开时不动焦点（初始组合 panelFocusTick=0 也会跑到这里）。
        if (!ui.panelOpen && !ui.drawerOpen) return@LaunchedEffect
        // 等标签行和内容区组合完再拿焦点（首帧前 requestFocus 会落空）。
        withFrameNanos { }
        withFrameNanos { }
        val toTabRow = ui.panelOnTabRowRequest
        ui.panelOnTabRowRequest = false
        val toSeasons = ui.panelOnSeasonsRequest
        ui.panelOnSeasonsRequest = false
        when {
            toTabRow -> requestTagRowFocus(ui)
            toSeasons -> {
                // 单季抽屉没有季胶囊（胶囊行只在多季渲染）：↑ 回退到标签行落点。
                val seasonRequester =
                    if (seasons.size > 1) seasonRequesters.getOrNull(activeSeason) else null
                if (seasonRequester == null) {
                    requestTagRowFocus(ui)
                } else {
                    val r = runCatching { seasonRequester.requestFocus() }
                    if (r.isSuccess) {
                        ui.barFocused = false
                        ui.tagRowFocused = false
                        ui.panelFocused = true
                        ui.panelContentFocused = true
                    } else {
                        ui.barFocused = false
                        ui.panelFocused = false
                        ui.tagRowFocused = false
                        ui.panelContentFocused = false
                    }
                }
            }
            ui.drawerOpen -> Unit
            else -> {
                val requester = ui.panelFirstRequesters[ui.activeTab] ?: return@LaunchedEffect
                runCatching {
                    requester.requestFocus()
                    ui.barFocused = false
                    ui.tagRowFocused = false
                    ui.panelFocused = true
                    ui.panelContentFocused = true
                }.onFailure {
                    ui.barFocused = false
                    ui.panelFocused = false
                    ui.tagRowFocused = false
                    ui.panelContentFocused = false
                }
            }
        }
    }
    // 面板收起时清掉面板焦点标记（信息标签 / 隐藏控制层）。
    LaunchedEffect(ui.panelOpen) {
        if (!ui.panelOpen) {
            ui.panelFocused = false
            ui.panelContentFocused = false
            ui.drawerOnSeasons = false
        }
    }
    // seek 提示 0.9s 后自清；重复触发（同文案，如连续点按 / 新一簇累计 / 松开
    // 重赋）按 seekHintTick 重新计时，操作期间提示持续在屏。
    LaunchedEffect(ui.seekHintTick) {
        val tick = ui.seekHintTick
        val hint = ui.seekHint ?: return@LaunchedEffect
        delay(900)
        if (ui.seekHintTick == tick && ui.seekHint == hint) ui.seekHint = null
    }
    // 操作提示（切内核被阻止等）2.6s 后自清；重复触发按 noticeTick 重新计时。
    LaunchedEffect(ui.noticeTick) {
        val tick = ui.noticeTick
        val hint = ui.noticeHint ?: return@LaunchedEffect
        delay(2_600)
        if (ui.noticeTick == tick && ui.noticeHint == hint) ui.noticeHint = null
    }

    // 控制层可见性：键路由翻（↓ / MENU 置真，BACK / 自动隐藏 / 出错置假）。
    val chromeVisible = ui.controlsVisible && error == null

    // 标签内容区（面板 / 选集抽屉 / 信息）收起动画：退场时 ui 状态已先清空，
    // 记住隐藏前最后显示的形态，让退场动画期间形态与内容都不跳变。
    val sheetKind = when {
        ui.infoOpen -> TvSheetKind.INFO
        ui.panelOpen && ui.activeTab == TvPlaybackTab.EPISODES && ui.drawerOpen -> TvSheetKind.EPISODES
        ui.panelOpen -> TvSheetKind.PANEL
        else -> TvSheetKind.NONE
    }
    // 只在控制层可见期间同步当前形态（含纯进度条的 NONE）；隐藏后冻结隐藏前的形态。
    // 不能回退到「历史最后一次非空面板」：从纯进度控制条按 BACK 时若误切 popupMode，
    // 退场帧会销毁底部控制条并把标签行闪到屏幕上方。
    var lastVisibleSheet by remember { mutableStateOf(sheetKind) }
    androidx.compose.runtime.SideEffect {
        if (chromeVisible) lastVisibleSheet = sheetKind
    }
    val effectiveSheet = resolvePlaybackSheet(chromeVisible, sheetKind, lastVisibleSheet)
    // 呈现形态：有内容展开（含退场动画期）→ 弹出形态：标签行固定顶部、内容向下
    // 展开、底部进度条让位；否则 → 控制条形态：底部锚定（标签行 + 进度条 + 提示行）。
    // 两形态互斥；切换时标签行节点随分支重建，焦点由下面的修复 effect 落回新节点。
    val popupMode = effectiveSheet != TvSheetKind.NONE

    // 焦点修复：控制条形态切到弹出形态时，原标签行节点随旧分支销毁、焦点系统
    // 跟着清空。等新标签行组合完成后把焦点落回当前标签。只在焦点本应留在标签行
    // 时动作：切换窗口里用户已进面板内容（panelContentFocused / panelFocused 置位）
    // 就不抢回；对已持有焦点的节点重复 requestFocus 是无害的空操作。
    LaunchedEffect(popupMode, ui.controlsVisible) {
        if (!popupMode || !ui.controlsVisible) return@LaunchedEffect
        withFrameNanos { }
        withFrameNanos { }
        if (ui.controlsVisible && !ui.infoOpen &&
            ui.tagRowFocused && !ui.panelContentFocused && !ui.panelFocused
        ) {
            requestTagRowFocus(ui)
        }
    }

    Box(Modifier.fillMaxSize()) {
        video()

        // Media3 字幕 cue 叠层：全屏高度（PGS 位图按整屏坐标定位；文本字幕由 SubtitleView
        // 的 bottomPaddingFraction 自己贴底），不抢焦点不吃按键。
        Box(Modifier.fillMaxSize()) {
            subtitleOverlay()
        }

        assSubtitleOverlay()

        // 顶部标题层：和控制层一起显示、无操作淡出（全屏看片不挡画面）。
        // 准备阶段例外：已有标题（切集现拼的新集名）就显示，不依赖控制层——
        // 切集意图一确定顶栏立刻换新集名，不等新会话起播。
        AnimatedVisibility(
            visible = (ui.controlsVisible || (preparing && title.isNotBlank())) &&
                error == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Box(Modifier.fillMaxWidth()) {
                // 压暗：亮画面下标题也读得清。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(96.dp)
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent))),
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TvSafeEdgePadding, vertical = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // 源未知（准备阶段 / 加载失败壳）不摆徽标，别显示「源」占位。
                    if (sourceId.isNotBlank()) {
                        Spacer(Modifier.width(10.dp))
                        SourceBadge(sourceId)
                    }
                }
            }
        }

        // seek 浮动提示。
        ui.seekHint?.let { hint ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(hint, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }
        }

        // 暂停居中大按钮：暂停时屏幕中央显示播放图标（不参与焦点，OK / 播放键继续）。
        val pausedOverlay = state.paused && state.started && error == null &&
            !loadingNow && !showBuffering
        AnimatedVisibility(
            visible = pausedOverlay,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(160)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Box(
                Modifier
                    .size(88.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .border(2.dp, Color.White.copy(alpha = 0.85f), CircleShape)
                    .semantics { contentDescription = "播放" },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(34.dp)) {
                    val path = Path().apply {
                        moveTo(size.width * 0.18f, size.height * 0.10f)
                        lineTo(size.width * 0.88f, size.height * 0.50f)
                        lineTo(size.width * 0.18f, size.height * 0.90f)
                        close()
                    }
                    drawPath(path, Color.White)
                }
            }
        }

        // 控制层：两种互斥形态（见上方 popupMode）——
        // 弹出形态（有内容展开）：标签行固定顶部、内容区从标签行往下展开、高度受限
        // 时内容区内滚动；弹出期间底部进度条让位（节约纵向空间），关闭后恢复。
        // 控制条形态（无内容展开）：底部锚定，标签行 + 进度条 + 提示行。
        AnimatedVisibility(
            visible = chromeVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize()) {
                if (popupMode) {
                    // 面板展开需要一帧「隐藏」起点：AnimatedVisibility 首次组合不播 enter
                    // 动画，先藏一帧再翻可见，保住「面板从标签行下沿往下展开」的动画。
                    var contentShown by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        withFrameNanos { }
                        contentShown = true
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = TvPopupTopOffset, bottom = TvPopupBottomMargin)
                            .fillMaxHeight(),
                    ) {
                        // 标签行：弹出形态的顶边固定在这里——各标签内容量不同但顶边
                        // 不动。滑入动画期间内容区从标签行下沿探出，zIndex 垫高保证
                        // 标签行始终盖在内容区上面（观感 = 从标签行后面展开）。
                        Box(
                            Modifier
                                .padding(horizontal = TvSafeEdgePadding, vertical = 12.dp)
                                .zIndex(1f),
                        ) {
                            TvTabRow(ui = ui)
                        }
                        // 整块面板（内容 + 按键提示条）共用一个 PanelScrim 底衬、一起参与
                        // expandVertically/shrinkVertically：背景与内容同步从标签行下沿向下展开/收起，
                        // 避免外层占位不动、内层单独位移造成的中间空白与提示条分离。
                        AnimatedVisibility(
                            visible = contentShown && sheetKind != TvSheetKind.NONE,
                            enter = expandVertically(animationSpec = tween(220), expandFrom = Alignment.Top) +
                                fadeIn(animationSpec = tween(160)),
                            exit = shrinkVertically(animationSpec = tween(180), shrinkTowards = Alignment.Top) +
                                fadeOut(animationSpec = tween(120)),
                            modifier = Modifier.weight(1f, fill = false),
                        ) {
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(PanelScrim),
                            ) {
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .weight(1f, fill = false),
                                ) {
                                    when (effectiveSheet) {
                                        TvSheetKind.INFO -> Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = TvSafeEdgePadding, vertical = 12.dp),
                                        ) {
                                            InfoPanel(title = title, state = state, spec = spec)
                                        }
                                        TvSheetKind.EPISODES -> TvEpisodeDrawer(
                                            ui = ui,
                                            seasons = seasons,
                                            activeSeason = activeSeason,
                                            episodes = episodes,
                                            focusTick = ui.panelFocusTick,
                                            focusContent = ui.panelContentFocused,
                                            seasonRequesters = seasonRequesters,
                                            onSeason = onSeasonSelect,
                                            onPlayEpisode = onPlayEpisode,
                                        )
                                        TvSheetKind.PANEL -> Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = TvSafeEdgePadding, vertical = 12.dp),
                                        ) {
                                            TvControlPanel(
                                                ui = ui,
                                                state = state,
                                                spec = spec,
                                                settings = settings,
                                                aspectMode = aspectMode,
                                                subtitleNote = subtitleNote,
                                                onSelectTrack = onSelectTrack,
                                                onSelectDiscTitle = onSelectDiscTitle,
                                                onSetSpeed = onSetSpeed,
                                                onSetAspect = onSetAspect,
                                                onToggleHdrPassthrough = onToggleHdrPassthrough,
                                                onToggleAudioPassthrough = onToggleAudioPassthrough,
                                                onToggleAutoNext = onToggleAutoNext,
                                                onToggleDecodeMode = onToggleDecodeMode,
                                                onSwitchKernel = onSwitchKernel,
                                            )
                                        }
                                        TvSheetKind.NONE -> Unit
                                    }
                                }
                                // 按键提示条：与内容包在同一块 PanelScrim 和同一展开/收起动画里
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = TvSafeEdgePadding, vertical = 6.dp),
                                ) {
                                    TvKeyHintText(ui = ui, seasons = seasons)
                                }
                            }
                        }
                    }
                } else {
                    // ---- 控制条形态：底部锚定 ----
                    Column(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f)))),
                    ) {
                        Box(
                            Modifier
                                .padding(horizontal = TvSafeEdgePadding, vertical = 12.dp)
                                .zIndex(1f),
                        ) {
                            TvTabRow(ui = ui)
                        }
                        // 进度条 + 提示行。
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = TvSafeEdgePadding, end = TvSafeEdgePadding, bottom = 14.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    clockLabel(state.positionMs),
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Spacer(Modifier.width(10.dp))
                                TvProgressBar(
                                    positionMs = state.positionMs,
                                    durationMs = state.durationMs,
                                    bufferedMs = state.bufferedMs,
                                    accent = palette.accent,
                                    knob = true,
                                    modifier = Modifier.weight(1f),
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    // 直播时长恒为 0：时长位显「直播」，别摆一个 00:00。
                                    if (ui.live) "直播" else clockLabel(state.durationMs),
                                    color = Color.White.copy(alpha = 0.8f),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                TvKeyHintText(
                                    ui = ui,
                                    seasons = seasons,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                // 实际输出规格 chips：一项一签（内核 / 解码 / 容器 / 编码 /
                                // 分辨率 / 帧率 / 动态范围 / 降级原因），拿不到的不占位；
                                // 路由长文案不进 chips（只在信息层），内核只出现一次。
                                val pills = remember(spec, state.videoCodec) {
                                    specPillTexts(spec, state.videoCodec)
                                }
                                if (pills.isNotEmpty()) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        pills.forEach { SpecPill(it) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 黑屏看门狗命中：解释原因，别让用户对着黑屏猜。文案按真实片源信息
        // 组织（口径见 [noVideoExplanation]），不硬编码片种、不断言没证实的原因。
        // 控制层开着时让位，别压在控制条上。
        if (state.noVideo && error == null && !ui.drawerOpen) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(bottom = 108.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    noVideoExplanation(spec, state.videoCodec),
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .widthIn(max = 560.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                )
            }
        }

        // 起播加载层：等内核报 started（或时长已知）才收。直播 / 无时长流
        // 时长恒为 0，不能只看 durationMs（否则起播连接期没有任何加载提示）。
        // 准备态（会话未建立）与起播连接期共用同一提示、同一文案「正在加载…」（与
        // 手机端口径一致），跨阶段连续无文案切换。播放屏两处加载 / 缓冲提示统一
        // 形态：无胶囊背景，转圈 + 文字直接浮在黑底 / 画面上（文字带阴影保证
        // 可读）；「正在缓冲…」仅播放中。
        val startupLoading = loadingNow
        if (error == null) {
            AnimatedVisibility(
                visible = startupLoading,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(240)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TvLoadingHint(text = "正在加载…", testTag = "tvStartupLoadingHint")
                }
            }
            // 播放中等缓存：只在已经起播后浮同一形态提示（无胶囊背景），
            // 不盖画面 / 控制层。
            AnimatedVisibility(
                visible = !startupLoading && showBuffering,
                enter = fadeIn(tween(180)),
                exit = fadeOut(tween(240)),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    TvLoadingHint(text = "正在缓冲…", testTag = "tvBufferingHint")
                }
            }
        }

        // 错误层：原因 + 重试（OK 键也会触发重试）。
        if (error != null) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
                Column(
                    Modifier
                        .background(palette.surface, RoundedCornerShape(14.dp))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("播放失败", color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Text(error, color = palette.muted, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(14.dp))
                    Text("按 OK 重试 · BACK 退出", color = palette.accentInk, fontSize = 12.sp)
                }
            }
        }

        // 一次性操作提示（如切内核被阻止的原因）：画在最上层（控制层 / 面板之上），
        // 独立于控制层显隐，2.6s 自动消失。
        ui.noticeHint?.let { hint ->
            Box(
                Modifier
                    .align(Alignment.Center)
                    .background(Color(0xEE101014), RoundedCornerShape(10.dp))
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(hint, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

private val TvSafeEdgePadding = 32.dp

/**
 * 弹出形态顶边（标签行上沿）：固定纵向位置，各标签内容量不同但顶边不动。
 * TV 界面密度归一到 960×540dp 设计画布（[TvDensityScale]），此值按画布取：
 * 顶栏（96dp）之下、画面上半部偏中，内容区向下有足够展开空间。
 */
private val TvPopupTopOffset = 150.dp

/** 弹出形态底部留白：内容区最高 = 此留白之外的剩余空间，满了在内容区内滚动。 */
private val TvPopupBottomMargin = 16.dp

/**
 * 加载 / 缓冲提示：小转圈 + 文字，无胶囊背景——准备态 / 起播连接期
 * （「正在加载…」）与播放中缓冲（「正在缓冲…」）共用这一形态，画面中央
 * 浮出（黑底间隙 / 已出画画面都直接可见），文字带轻微阴影保证在视频画面
 * 上可读。
 */
@Composable
internal fun TvLoadingHint(
    text: String,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    Row(
        modifier = modifier.testTag(testTag),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvBufferingSpinner(size = 20.dp)
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            // 轻微黑色暗影：纯黑底上不可见，亮画面上压住白字保证可读
            //（同 TvHome 深档标题暗影口径，blur 单位 px 随密度换算）。
            style = TextStyle(
                shadow = Shadow(
                    color = Color.Black.copy(alpha = 0.55f),
                    offset = Offset(0f, with(density) { 1.dp.toPx() }),
                    blurRadius = with(density) { 4.dp.toPx() },
                ),
            ),
        )
    }
}

/** 缓冲 / 加载胶囊：深色玻璃底 + 转圈 + 文案（首页加载用；播放页两处提示
 *  已改无胶囊背景形态，见 [TvLoadingHint]）。 */
@Composable
internal fun TvBufferingPill(
    text: String,
    large: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = modifier
            .testTag("tvBufferingPill")
            .background(Color(0xCC101014), shape)
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape)
            .padding(
                horizontal = if (large) 20.dp else 18.dp,
                vertical = if (large) 14.dp else 11.dp,
            ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvBufferingSpinner(size = if (large) 22.dp else 18.dp)
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = if (large) 14.sp else 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun TvBufferingSpinner(
    size: androidx.compose.ui.unit.Dp,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "tvBuffering")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "tvBufferingAngle",
    )
    Canvas(modifier = modifier.size(size)) {
        val stroke = 2.dp.toPx()
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
        drawArc(
            color = Color.White.copy(alpha = 0.18f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke),
        )
        drawArc(
            color = Color.White.copy(alpha = 0.92f),
            startAngle = angle,
            sweepAngle = 105f,
            useCenter = false,
            topLeft = Offset(inset, inset),
            size = arcSize,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
}

/**
 * 底部横向标签行：选集 / 标题 / 原画 / 字幕 / 音轨 / 倍速 / 设置 / 信息。
 * 焦点落在标签上即自动展开对应内容（[TvPlaybackUi.focusTag] / [TvPlaybackUi.focusInfoTag]），
 * 不需要按 OK 确认；←→ 移焦即切内容。活动标签是白底深字胶囊，焦点环 2dp 主色。
 * 「选集」标签只在有选集且非直播时出现；「标题」标签只在有光盘标题表时出现。
 */
@Composable
private fun TvTabRow(
    ui: TvPlaybackUi,
) {
    val tabs = remember(ui.live, ui.episodesAvailable, ui.discTitles) {
        buildList {
            if (!ui.live && ui.episodesAvailable) add(TvPlaybackTab.EPISODES)
            if (ui.discTitles.isNotEmpty()) add(TvPlaybackTab.TITLES)
            add(TvPlaybackTab.ORIGINAL)
            add(TvPlaybackTab.SUBTITLE)
            add(TvPlaybackTab.AUDIO)
            if (!ui.live) add(TvPlaybackTab.SPEED)
            add(TvPlaybackTab.SETTINGS)
        }
    }
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        tabs.forEach { tab ->
            val label = if (tab == TvPlaybackTab.SPEED) "倍速 · ${formatSpeed(ui.speed)}" else tab.label
            TvTabChip(
                label = label,
                selected = ui.panelOpen && !ui.infoOpen && ui.activeTab == tab,
                focusRequester = ui.tabRequesters[tab],
                onFocusedChange = { focused ->
                    // 焦点落在标签上即自动展开对应内容（选集 = 抽屉，其它 = 面板）。
                    if (focused) ui.focusTag(tab)
                },
                onClick = { ui.focusTag(tab) },
            )
        }
        TvTabChip(
            label = "信息",
            selected = ui.infoOpen,
            focusRequester = ui.infoFocusRequester,
            onFocusedChange = { focused ->
                if (focused) ui.focusInfoTag()
            },
            onClick = { ui.focusInfoTag() },
        )
    }
}

/** 选中标签：白底深字胶囊（同飞牛截图「原画」）；未选中：半透明底白字；焦点环 2dp 主色。 */
@Composable
private fun TvTabChip(
    label: String,
    selected: Boolean,
    focusRequester: FocusRequester?,
    onFocusedChange: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged {
                focused = it.isFocused
                onFocusedChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .then(
                if (selected) Modifier.background(TabSelectedBg, shape)
                else Modifier.background(Color.White.copy(alpha = 0.08f), shape),
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) TabSelectedInk else Color.White.copy(alpha = 0.88f),
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

/**
 * 控制面板内容区：按 [TvPlaybackUi.activeTab] 渲染对应内容（选集走剧集抽屉，这里
 * 不渲染）。每个内容区的第一项挂上 [TvPlaybackUi.panelFirstRequesters] 里该标签的请求器：
 * 面板打开 / 切标签时屏幕层的 LaunchedEffect 让焦点落进第一项（默认选中第一个标签页）。
 */
@Composable
private fun TvControlPanel(
    ui: TvPlaybackUi,
    state: TvPlaybackState,
    spec: TvSpec?,
    settings: TvPlaybackSettings,
    aspectMode: String,
    subtitleNote: String? = null,
    onSelectTrack: (TvTrackPanelKind, String?) -> Unit,
    onSelectDiscTitle: (Int) -> Unit,
    onSetSpeed: (Float) -> Unit,
    onSetAspect: (String) -> Unit,
    onToggleHdrPassthrough: (Boolean) -> Unit,
    onToggleAudioPassthrough: (Boolean) -> Unit,
    onToggleAutoNext: (Boolean) -> Unit,
    onToggleDecodeMode: (Boolean) -> Unit,
    onSwitchKernel: (String) -> Unit,
) {
    when (ui.activeTab) {
        TvPlaybackTab.EPISODES -> Unit
        TvPlaybackTab.TITLES -> DiscTitlePanel(
            ui = ui,
            titles = ui.discTitles,
            onSelect = onSelectDiscTitle,
        )
        TvPlaybackTab.ORIGINAL -> VideoQualityPanel(
            ui = ui,
            state = state,
            spec = spec,
            aspectMode = aspectMode,
            settings = settings,
            onSetAspect = onSetAspect,
        )
        TvPlaybackTab.SUBTITLE -> TrackListPanel(
            ui = ui,
            tab = TvPlaybackTab.SUBTITLE,
            tracks = state.subtitles,
            showOff = true,
            offSelected = state.subtitles.none { it.selected },
            note = subtitleNote,
            onSelect = { id -> onSelectTrack(TvTrackPanelKind.SUBTITLE, id) },
        )
        TvPlaybackTab.AUDIO -> TrackListPanel(
            ui = ui,
            tab = TvPlaybackTab.AUDIO,
            tracks = state.audios,
            showOff = false,
            offSelected = false,
            onSelect = { id -> onSelectTrack(TvTrackPanelKind.AUDIO, id) },
        )
        TvPlaybackTab.SPEED -> SpeedPanel(
            ui = ui,
            current = ui.speed,
            onPick = { speed ->
                ui.speed = speed
                onSetSpeed(speed)
            },
            onReset = {
                ui.speed = 1f
                onSetSpeed(1f)
            },
        )
        TvPlaybackTab.SETTINGS -> SettingsPanel(
            ui = ui,
            state = state,
            spec = spec,
            settings = settings,
            onToggleHdrPassthrough = onToggleHdrPassthrough,
            onToggleAudioPassthrough = onToggleAudioPassthrough,
            onToggleAutoNext = onToggleAutoNext,
            onToggleDecodeMode = onToggleDecodeMode,
            onSwitchKernel = onSwitchKernel,
        )
    }
}

// ------------------------------------------------------------ 原画（画面比例 / 画质）面板

/** 画面比例档位（与手机端 PlayerAspect 口径一致）：空串 = 适应（默认）。 */
internal val TvAspectOptions = listOf("" to "适应", "16:9" to "16:9", "4:3" to "4:3", "fill" to "拉伸填满")

@Composable
private fun VideoQualityPanel(
    ui: TvPlaybackUi,
    state: TvPlaybackState,
    spec: TvSpec?,
    aspectMode: String,
    settings: TvPlaybackSettings,
    onSetAspect: (String) -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.ORIGINAL]
    PanelColumn {
        PanelHintText(
            "画质由当前片源与内核解码能力决定；TV 端不做转码。" +
                (spec?.resolution?.let { " 当前片源：$it。" } ?: ""),
        )
        PanelSectionLabel("画面比例")
        TvAspectOptions.forEachIndexed { index, (value, label) ->
            PanelOptionRow(
                label = label,
                selected = aspectMode == value,
                firstFocusRequester = first.takeIf { index == 0 },
                onFocusChange = { if (it) ui.panelFirstItemFocused = index == 0 },
            ) { onSetAspect(value) }
        }
        if (state.videoCodec != null) {
            PanelSectionLabel("画质")
            // 「画质」行展示实际解码方式 + 编码：硬解 / 软解 + hev1，别只露编码让人误会。
            val decodeMode = if (settings.hardwareDecode) "硬解" else "软解"
            PanelOptionRow(
                label = "当前解码 · $decodeMode · ${state.videoCodec}",
                selected = true,
                onFocusChange = { if (it) ui.panelFirstItemFocused = false },
            ) {}
        }
    }
}

// ------------------------------------------------------------ 字幕 / 音轨面板

@Composable
private fun TrackListPanel(
    ui: TvPlaybackUi,
    tab: TvPlaybackTab,
    tracks: List<TvTrack>,
    showOff: Boolean,
    offSelected: Boolean,
    note: String? = null,
    onSelect: (String?) -> Unit,
) {
    val first = ui.panelFirstRequesters[tab]
    var pending = true
    PanelColumn {
        // 诚实提示（如 embed 直出不渲染字幕）：面板顶部说明，轨道行照常可选。
        note?.let { PanelHintText(it) }
        if (showOff) {
            val isFirst = pending
            PanelOptionRow(
                label = "关",
                selected = offSelected,
                firstFocusRequester = first.takeIf { isFirst },
                onFocusChange = { if (it) ui.panelFirstItemFocused = isFirst },
            ) { onSelect(null) }
            pending = false
        }
        if (tracks.isEmpty()) {
            PanelHintText("当前片源没有可用轨道")
        } else {
            tracks.forEach { track ->
                val isFirst = pending
                PanelOptionRow(
                    label = track.title,
                    selected = track.selected,
                    firstFocusRequester = first.takeIf { isFirst },
                    onFocusChange = { if (it) ui.panelFirstItemFocused = isFirst },
                ) {
                    onSelect(track.id)
                }
                pending = false
            }
        }
    }
}

// ------------------------------------------------------------ 光盘标题面板

/**
 * 光盘标题面板（只有原盘出现「标题」标签）：一行一个标题，OK 直接切过去
 * （内核跳标题不重载）；当前标题高亮。菜单可用时标题表末尾有「盘内菜单」
 * 项（内核的合成 edition），选中它进盘菜单。
 */
@Composable
private fun DiscTitlePanel(
    ui: TvPlaybackUi,
    titles: List<TvDiscTitle>,
    onSelect: (Int) -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.TITLES]
    PanelColumn {
        if (titles.isEmpty()) {
            PanelHintText("光盘标题表还没解析出来")
        } else {
            titles.forEachIndexed { index, title ->
                PanelOptionRow(
                    label = title.label,
                    selected = title.current,
                    firstFocusRequester = first.takeIf { index == 0 },
                    onFocusChange = { if (it) ui.panelFirstItemFocused = index == 0 },
                ) { onSelect(title.index) }
            }
        }
    }
}

// ------------------------------------------------------------ 倍速面板

/** 倍速档位（与手机端循环顺序一致：1 → 1.25 → 1.5 → 2 → 0.5）。 */
internal val TvSpeedOptions = listOf(1f, 1.25f, 1.5f, 2f, 0.5f)

internal fun formatSpeed(speed: Float): String = when {
    speed % 1f == 0f -> "${speed.toInt()}.0×"
    (speed * 10f) % 1f == 0f -> "%.1f×".format(speed)
    else -> "%.2f×".format(speed)
}

@Composable
private fun SpeedPanel(
    ui: TvPlaybackUi,
    current: Float,
    onPick: (Float) -> Unit,
    onReset: () -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.SPEED]
    PanelColumn {
        TvSpeedOptions.forEachIndexed { index, speed ->
            val selected = kotlin.math.abs(current - speed) < 0.01f
            PanelOptionRow(
                label = formatSpeed(speed),
                selected = selected,
                firstFocusRequester = first.takeIf { index == 0 },
                onFocusChange = { if (it) ui.panelFirstItemFocused = index == 0 },
            ) { onPick(speed) }
        }
        if (kotlin.math.abs(current - 1f) >= 0.01f) {
            PanelOptionRow(
                label = "恢复原速",
                selected = false,
                onFocusChange = { if (it) ui.panelFirstItemFocused = false },
                onClick = onReset,
            )
        }
    }
}

// ------------------------------------------------------------ 设置面板

@Composable
private fun SettingsPanel(
    ui: TvPlaybackUi,
    state: TvPlaybackState,
    spec: TvSpec?,
    settings: TvPlaybackSettings,
    onToggleHdrPassthrough: (Boolean) -> Unit,
    onToggleAudioPassthrough: (Boolean) -> Unit,
    onToggleAutoNext: (Boolean) -> Unit,
    onToggleDecodeMode: (Boolean) -> Unit,
    onSwitchKernel: (String) -> Unit,
) {
    val first = ui.panelFirstRequesters[TvPlaybackTab.SETTINGS]
    PanelColumn {
        // 飞牛口径：左侧菜单 + 右侧子选项；TV 端用纵向开关行，每行即时生效并落盘。
        PanelSectionLabel("播放")
        if (settings.kernelSwitchable.isNotEmpty()) {
            val current = settings.currentKernel ?: settings.kernelSwitchable.first()
            val next = settings.kernelSwitchable.firstOrNull { it != current }
            val blocked = settings.kernelBlockedNote != null
            PanelKernelRow(
                label = "内核",
                value = when {
                    blocked -> settings.kernelBlockedNote.orEmpty()
                    next != null -> "当前：$current（OK 切到 $next）"
                    else -> "当前：$current"
                },
                kernel = current,
                blocked = blocked,
                enabled = next != null,
                firstFocusRequester = first,
                onFocusChange = { if (it) ui.panelFirstItemFocused = true },
            ) { if (next != null) onSwitchKernel(next) }
        }
        PanelToggleRow(
            label = "HDR 直出",
            value = if (settings.hdrPassthrough) "开启（显示端支持就直出）" else "关闭（一律 SDR）",
            checked = settings.hdrPassthrough,
            firstFocusRequester = if (settings.kernelSwitchable.isEmpty()) first else null,
            onFocusChange = { if (it) ui.panelFirstItemFocused = settings.kernelSwitchable.isEmpty() },
        ) { onToggleHdrPassthrough(!settings.hdrPassthrough) }
        PanelToggleRow(
            label = "音频直通",
            value = when {
                !settings.audioPassthrough -> "关闭（内核解码）"
                state.outputAudio != null -> state.outputAudio
                else -> "开启（设备不支持时回落解码）"
            },
            checked = settings.audioPassthrough,
            onFocusChange = { if (it) ui.panelFirstItemFocused = false },
        ) { onToggleAudioPassthrough(!settings.audioPassthrough) }
        PanelToggleRow(
            label = "自动连播",
            value = if (settings.autoNext) "开启" else "关闭",
            checked = settings.autoNext,
            onFocusChange = { if (it) ui.panelFirstItemFocused = false },
        ) { onToggleAutoNext(!settings.autoNext) }
        PanelSectionLabel("高级")
        val decodeHint = if (settings.decodeSwitchable) "OK 切换" else "当前内核不可切"
        PanelToggleRow(
            label = "解码方式",
            value = "当前：${if (settings.hardwareDecode) "硬解优先" else "软件解码"}（$decodeHint）",
            checked = settings.hardwareDecode,
            enabled = settings.decodeSwitchable,
            onFocusChange = { if (it) ui.panelFirstItemFocused = false },
        ) { if (settings.decodeSwitchable) onToggleDecodeMode(!settings.hardwareDecode) }
        spec?.let { s ->
            PanelHintText(
                "内核 ${s.kernel} · 视频 " +
                    listOfNotNull(state.videoCodec, s.resolution, s.frameRate, s.dynamicRange)
                        .joinToString(" · ").ifBlank { "—" },
            )
            s.degradation?.let { PanelHintText("降级：$it") }
            s.note?.let { PanelHintText("说明：$it") }
        }
    }
}

// ------------------------------------------------------------ 面板通用控件

@Composable
private fun PanelColumn(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 300.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        content()
    }
}

@Composable
private fun PanelHintText(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.6f),
        fontSize = 12.sp,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun PanelSectionLabel(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.45f),
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/**
 * 面板选项行：左侧选中勾（强调色）+ 文字；焦点态玻璃底 + 2dp 主色环。
 * 第一项由 [firstFocusRequester] 接住「面板打开默认选中第一项」的焦点。
 */
@Composable
private fun PanelOptionRow(
    label: String,
    selected: Boolean,
    firstFocusRequester: FocusRequester? = null,
    onFocusChange: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .then(firstFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .background(
                when {
                    focused -> Color.White.copy(alpha = 0.16f)
                    selected -> Color.White.copy(alpha = 0.10f)
                    else -> Color.White.copy(alpha = 0.06f)
                },
                shape,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Text("✓", color = palette.accentInk, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            color = if (selected) palette.accentInk else Color.White,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PanelToggleRow(
    label: String,
    value: String,
    checked: Boolean = true,
    enabled: Boolean = true,
    firstFocusRequester: FocusRequester? = null,
    onFocusChange: (Boolean) -> Unit = {},
    onToggle: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .then(firstFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onToggle,
            )
            .tvFocusRing(focused, shape)
            .background(if (focused) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f), shape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val contentAlpha = if (enabled) 1f else 0.45f
        val valueColor = when {
            !enabled -> Color.White.copy(alpha = 0.45f)
            checked -> palette.accentInk
            else -> Color.White.copy(alpha = 0.7f)
        }
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = Color.White.copy(alpha = contentAlpha),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                value,
                color = valueColor,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 开关胶囊：开 = 强调色底深字；关 = 玻璃底白字。
        Text(
            text = if (checked) "开" else "关",
            color = if (checked) palette.onAccent else Color.White.copy(alpha = 0.75f),
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier
                .background(
                    if (checked) palette.accent else Color.White.copy(alpha = 0.12f),
                    RoundedCornerShape(999.dp),
                )
                .padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}

/**
 * 内核行：右侧显示当前内核名称徽标（不是「开 / 关」——内核是 Media3 ↔ MPV
 * 二选一，不是开关）；副标题在可切换时提示下一个内核，被策略锁定时直接写原因。
 */
@Composable
private fun PanelKernelRow(
    label: String,
    value: String,
    kernel: String,
    blocked: Boolean,
    enabled: Boolean,
    firstFocusRequester: FocusRequester? = null,
    onFocusChange: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .then(firstFocusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
            )
            .tvFocusRing(focused, shape)
            .background(
                if (focused) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.06f),
                shape,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = Color.White.copy(alpha = if (enabled) 0.92f else 0.55f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(
                value,
                color = if (blocked) KernelBlockedInk else palette.accentInk,
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = kernel,
            color = if (blocked) Color.White.copy(alpha = 0.85f) else palette.onAccent,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier
                .background(
                    if (blocked) Color.White.copy(alpha = 0.14f) else palette.accent,
                    RoundedCornerShape(999.dp),
                )
                .padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

private val KernelBlockedInk = Color(0xFFFFB74D)

// ------------------------------------------------------------ 进度条 / 信息层 / 抽屉

/** 播放位置游标的三层半径：白核 / 深描边 / 外光晕（TV 远距离口径，见 [TvProgressBar]）。 */
private val TvProgressKnobCore = 8.dp
private val TvProgressKnobRing = 10.dp
private val TvProgressKnobGlow = 13.dp

/** 游标外层容器高度：要容下光晕（上下各 13dp）并留余量，条身在其中垂直居中。 */
private val TvProgressTrackHeight = 30.dp

/**
 * 播放进度条：未播底 + 已缓冲段 + 已播段（强调色）+ 播放位置游标。
 *
 * 游标（播放位置指示）按 TV 远距离观看口径画：白色实心核 + 深色描边 + 半透明
 * 外光晕——亮画面靠描边压住、暗画面靠光晕提亮，16dp 白核比旧版 10dp 小点
 *  Contrast 高一个量级；画法对齐主流 TV 播放器（YouTube / Netflix 系）的进度
 * 游标语言。游标用 [Canvas] 画在最上层、不受条身 4dp 高度约束，可上下探出
 * 条身（外层容器留垂直空间）；水平位置 clamp 在轨道内，起点 / 终点不被裁半。
 * 与既有配色（蓝播放段 / 灰未播段）协调：白核在两段上都高对比。
 */
@Composable
private fun TvProgressBar(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    accent: Color,
    knob: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxWidth()
            .height(TvProgressTrackHeight),
    ) {
        Box(
            Modifier
                // 条身满宽，水平居中等价于左对齐；垂直居中让游标上下探出对称。
                .align(Alignment.Center)
                .fillMaxWidth()
                .height(4.dp)
                .background(UnbufferedColor, RoundedCornerShape(99.dp)),
        ) {
            if (durationMs > 0) {
                Box(
                    Modifier
                        .fillMaxWidth((bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(BufferedColor.copy(alpha = 0.55f), RoundedCornerShape(99.dp)),
                )
                Box(
                    Modifier
                        .fillMaxWidth((positionMs.toFloat() / durationMs).coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(accent, RoundedCornerShape(99.dp)),
                )
            }
        }
        if (knob && durationMs > 0) {
            Canvas(Modifier.fillMaxSize()) {
                val fraction = (positionMs.toFloat() / durationMs).coerceIn(0f, 1f)
                val glow = TvProgressKnobGlow.toPx()
                // clamp 保证光晕整颗落在轨道内：0% / 100% 端点游标不被裁半。
                val cx = (size.width * fraction).coerceIn(glow, size.width - glow)
                val cy = size.height / 2f
                val center = Offset(cx, cy)
                // 外光晕：暗画面里的提亮层。
                drawCircle(Color.White.copy(alpha = 0.20f), radius = glow, center = center)
                // 深描边：亮画面里压住白核的轮廓。
                drawCircle(Color.Black.copy(alpha = 0.55f), radius = TvProgressKnobRing.toPx(), center = center)
                // 白核：远距主识别体。
                drawCircle(Color.White, radius = TvProgressKnobCore.toPx(), center = center)
            }
        }
    }
}

/**
 * 信息层（「信息」标签聚焦即显示）：随标签行下方内容区一起向下展开 / 收回，
 * 随控制层一起淡出。
 */
@Composable
private fun InfoPanel(
    title: String,
    state: TvPlaybackState,
    spec: TvSpec?,
    modifier: Modifier = Modifier,
) {
    val palette = DvTheme.palette
    Column(
        modifier
            .widthIn(min = 280.dp, max = 460.dp)
            .background(palette.surface.copy(alpha = 0.92f), RoundedCornerShape(12.dp))
            .padding(14.dp),
    ) {
        Text(title, color = palette.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(8.dp))
        spec?.let { s ->
            infoRow("内核", s.kernel)
            s.decode?.let { infoRow("解码", it) }
            s.container?.let { infoRow("容器", it) }
        }
        infoRow(
            "视频",
            listOfNotNull(state.videoCodec, spec?.resolution, spec?.frameRate, spec?.dynamicRange)
                .joinToString(" · ")
                .ifBlank { "—" },
        )
        infoRow("音轨", state.audios.firstOrNull { it.selected }?.title ?: "—")
        spec?.audioOutput?.let { infoRow("音频输出", it) }
        infoRow("字幕", state.subtitles.count { it.selected }.let { if (it > 0) "开" else "关" } +
            " / ${state.subtitles.size} 条")
        spec?.degradation?.let { infoRow("降级", it) }
        spec?.note?.let { infoRow("说明", it) }
    }
}

@Composable
private fun infoRow(label: String, value: String) {
    Row(Modifier.padding(vertical = 2.dp)) {
        Text(label, color = DvTheme.palette.muted, fontSize = 12.sp, modifier = Modifier.width(40.dp))
        Text(
            value,
            color = DvTheme.palette.text,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

internal fun clockLabel(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/**
 * 黑屏解释层文案：按真实片源信息（解码编码 / 分辨率 / 是否 Dolby Vision）组织，
 * 不硬编码片种（旧文案写死「Dolby Vision P5 4K 碟」，HDR10 片源也对不上），
 * 也不断言没证实的原因（旧文案断言「解码器显示不了画面」，实际可能只是出帧慢）。
 *
 * noVideo 的口径是「视频真的没出」（见 app-tv 的 TvPlaybackWatchdog，且画面
 * 后到会撤回），所以文案如实陈述这个事实，再给出路；信息拿不到的部分不占位。
 */
internal fun noVideoExplanation(spec: TvSpec?, videoCodec: String?): String {
    val facts = listOfNotNull(
        videoCodec?.trim()?.takeIf { it.isNotEmpty() },
        spec?.resolution?.trim()?.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")
    val desc = if (facts.isEmpty()) "" else "（$facts）"
    val range = spec?.dynamicRange.orEmpty()
    return if (range.contains("DV") || range.contains("Dolby Vision")) {
        "Dolby Vision 片源$desc：这台设备没有出画面。" +
            "可换非 Dolby Vision 片源，或换支持 Dolby Vision 的设备。"
    } else {
        "这条片源没有出画面$desc。可换一条片源，或换支持该格式的设备。"
    }
}

/**
 * 选集抽屉：剧集剧照横滑 + 季胶囊行，当前集强调色标记。内容在标签行下方展开。
 * 焦点落在「选集」标签上时抽屉已展开但焦点留在标签上；按 ↓ / OK 进内容
 * （[focusContent] = true）焦点直接落当前剧集卡（A2 口径：一次按下进内容）。
 * 单季：←→ 移焦、OK 换集、↑ 回标签行；多季：季胶囊行是 ↑ 的第一层
 * （[TvPlaybackUi.focusDrawerSeasons] → 屏幕层落当前季胶囊），胶囊上 ←→ 选季、
 * OK 换季、↓ 回剧集行。胶囊聚焦时 [TvPlaybackUi.drawerOnSeasons] 置真，
 * 键路由靠它分 ↑ 的落点。
 */
@Composable
private fun TvEpisodeDrawer(
    ui: TvPlaybackUi,
    seasons: List<TvSeason>,
    activeSeason: Int,
    episodes: List<TvEpisode>,
    focusTick: Int,
    focusContent: Boolean,
    seasonRequesters: List<FocusRequester>,
    onSeason: (Int) -> Unit,
    onPlayEpisode: (String) -> Unit,
) {
    val currentIndex = episodes.indexOfFirst { it.current }
    // 打开抽屉就把当前集滚到可见位置：正在播第 N 集时不该还从第 1 集开头摆起。
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = currentIndex.coerceAtLeast(0))
    val requesters = remember(episodes) { episodes.map { FocusRequester() } }
    // 换季 / 集列表变化（按 id 判，观看进度刷新不算）：当前集在本季就滚到当前集，
    // 不在（看别的季）就回到本季开头。
    val episodeIds = remember(episodes) { episodes.map { it.id } }
    LaunchedEffect(activeSeason, episodeIds) {
        if (episodes.isEmpty()) return@LaunchedEffect
        val target = episodes.indexOfFirst { it.current }.takeIf { it >= 0 } ?: 0
        listState.scrollToItem(target)
    }
    // 进内容（focusContent=true）焦点落当前剧集卡：滚到当前集再拿焦点，单多季一致。
    // ↑ 回季胶囊由屏幕层落焦（panelOnSeasonsRequest 时这里跳过，避免抢焦点）；
    // 焦点在季胶囊行（换季浏览中）也不抢，等 ↓ 进剧集行后（drawerOnSeasons 变假）
    // 再落定当前集（本季没有当前集就落第一集）。焦点在标签行（focusContent=false）
    // 时不抢焦点；换季后当前集不在本季时落本季第一集（不再原地不动，避免第一下 ↓
    // 落在季胶囊等中间层）。剧集卡在滚动 / 抽屉展开动画后才挂上、单次 requestFocus
    // 可能落空（以前 runCatching 静默吞掉，焦点留在标签行，要再按一次 ↓ 才被焦点
    // 系统补送进剧集行），这里逐帧重试到真正拿到焦点。
    LaunchedEffect(
        activeSeason,
        episodeIds,
        focusTick,
        focusContent,
        ui.drawerOnSeasons,
    ) {
        if (!focusContent) return@LaunchedEffect
        if (ui.panelOnSeasonsRequest) return@LaunchedEffect
        if (ui.drawerOnSeasons) return@LaunchedEffect
        withFrameNanos { }
        if (episodes.isEmpty()) return@LaunchedEffect
        val current = episodes.indexOfFirst { it.current }.takeIf { it >= 0 } ?: 0
        listState.scrollToItem(current)
        withFrameNanos { }
        var landed = false
        var attempts = 0
        while (!landed && attempts < 8) {
            if (attempts > 0) withFrameNanos { }
            landed = runCatching { requesters.getOrNull(current)?.requestFocus() }
                .getOrNull() == true
            attempts++
        }
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = TvSafeEdgePadding, vertical = 14.dp),
    ) {
        if (seasons.size > 1) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                seasons.forEachIndexed { index, season ->
                    TvBarChip(
                        label = season.title,
                        focusRequester = seasonRequesters.getOrNull(index),
                        selected = index == activeSeason,
                        onFocusedChange = { focused ->
                            // 季胶囊聚焦状态：键路由靠它分 ↑ 的落点（胶囊行 ↑ 回
                            // 标签行，剧集行 ↑ 先回胶囊行）。仅控制层可见时置位：
                            // 隐藏过渡（退场动画）里胶囊短暂重获焦点不残留标志。
                            if (ui.controlsVisible) ui.drawerOnSeasons = focused
                        },
                    ) { onSeason(index) }
                }
            }
            // contentPadding 纵向占去 8dp，收窄到 2dp 补回原 10dp 观感（同 TvCardRow
            // 口径）；空态分支无 LazyRow，那边单独补回 8dp。
            Spacer(Modifier.height(2.dp))
        }
        if (episodes.isEmpty()) {
            if (seasons.size > 1) Spacer(Modifier.height(8.dp))
            Text("这条没有选集", color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
        } else {
            // contentPadding 给焦点放大留溢出位：LazyRow 会裁掉视口外的绘制，
            // 边缘卡聚焦放大（统一 1.06 档）后探出视口，焦点环和圆角会被切
            // （同 TvCardRow 口径）。每侧增量实数核算：剧集卡宽 148dp，横向每侧
            // 4.44dp；纵向每侧 ≈3.3dp；8dp 溢出位全覆盖。行间距观感由 Spacer
            // 收窄补齐（同 TvCardRow / TvHome 口径：contentPadding 占去的间距由
            // 相邻 Spacer 减回）。
            LazyRow(
                state = listState,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                itemsIndexed(episodes) { index, ep ->
                    TvEpisodeCard(
                        ep = ep,
                        focusRequester = requesters.getOrNull(index),
                        onClick = { onPlayEpisode(ep.id) },
                    )
                }
            }
        }
        // 空态分支自带 8dp 间距；正常分支的 8dp 由 LazyRow contentPadding 底部承担。
        // 按键提示统一由外层弹出面板底部的 TvKeyHintText 承担，抽屉内不再重复一条。
    }
}

/**
 * 选集卡进度条 / 「已看完」的阈值，和手机端选集面板（`PlayerEpisodeRecord`）、
 * 观看页继续观看卡同一条规则：不到 1% 当没看过不画；≥ 98% 算看完，
 * 不画满格条（会让人以为没看完），改标「已看完」。
 */
private const val TvEpisodeProgressMin = 0.01f
private const val TvEpisodeFinishedAt = 0.98f

/**
 * 剧集卡：148dp 宽剧照 + 集号标签。焦点态放大（[tvFocusScale]）+ 2dp 主色焦点环，
 * 同观看页 / 详情页卡片语言；焦点边框只跟焦点走。当前集靠「正在播」角标 + 强调色
 * 集名表达，不画焦点式描边——否则未聚焦的当前集也像焦点卡，选集弹窗里出现两个
 * 「选中」观感。
 */
@Composable
private fun TvEpisodeCard(
    ep: TvEpisode,
    focusRequester: FocusRequester?,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .width(148.dp)
            .tvFocusScale(focused)
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(83.dp)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = ep.image,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 320,
            )
            // 播放记录（和手机端选集面板、观看页同源）：看图底部一条细进度条，
            // 收进 thumbnail 内部底边——圆头细条、左右各内缩 8dp、底边离下沿
            // 4dp，轨道与填充都按圆角裁切（与首页续播卡同款），方角端头不探出
            // 图片圆角、聚焦时不与 2dp 焦点环重叠。已看完不画条（阈值见
            // TvEpisodeProgressMin / TvEpisodeFinishedAt）。
            if (ep.progress > TvEpisodeProgressMin && ep.progress < TvEpisodeFinishedAt) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 8.dp, end = 8.dp, bottom = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.4f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(ep.progress.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(palette.accent),
                    )
                }
            }
            // 焦点边框由上方 Box 的 tvFocusRing 独家承担（只跟 focused 走）；
            // 原先这里还有一层「当前集或聚焦」的强调描边，未聚焦的当前集会被
            // 画成焦点样式，去掉。当前集辨识度交给「正在播」角标与强调色集名。
            if (ep.progress >= TvEpisodeFinishedAt) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        "已看完",
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (ep.current) {
                // 「正在播」角标：进度条内缩后底距 5→9dp，与条顶留 2dp
                // 间距，条不从角标底下穿过。
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(start = 5.dp, top = 5.dp, end = 5.dp, bottom = 9.dp)
                        .background(palette.accent, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                ) {
                    Text(
                        "正在播",
                        color = palette.onAccent,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            ep.title,
            color = if (ep.current) palette.accent else Color.White.copy(alpha = 0.75f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // 集名第二行：刮削出来的才显示；没刮削（title 空或就是集号串）不占位。
        val name = ep.name
        if (name != null) {
            Text(
                name,
                color = Color.White.copy(alpha = 0.55f),
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 控制条 / 抽屉上的胶囊：玻璃底 + 2dp 主色焦点环，OK 键激活；选中态填强调色。 */
@Composable
private fun TvBarChip(
    label: String,
    focusRequester: FocusRequester? = null,
    selected: Boolean = false,
    onFocusedChange: (Boolean) -> Unit = {},
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onFocusChanged {
                focused = it.isFocused
                onFocusedChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvFocusRing(focused, shape)
            .background(
                when {
                    selected -> palette.accent
                    focused -> palette.glassPill
                    else -> Color.White.copy(alpha = 0.10f)
                },
                shape,
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) palette.onAccent else Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

/** 底部实际输出规格胶囊：10sp 玻璃底小圆角，拿不到的不画。 */
@Composable
private fun SpecPill(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.75f),
        fontSize = 10.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.10f), RoundedCornerShape(5.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/**
 * 屏上按键提示文本：随焦点层走（标签行 / 面板内容 / 抽屉 / 季胶囊），控制条形态
 * 与弹出形态共用。内容在标签行下方展开：标签行 ↓/OK 进内容，内容里 ↑ 逐项上移、
 * 首项再 ↑ 收回标签行。
 */
@Composable
private fun TvKeyHintText(
    ui: TvPlaybackUi,
    seasons: List<TvSeason>,
    modifier: Modifier = Modifier,
) {
    Text(
        when {
            ui.panelContentFocused && ui.drawerOpen && ui.drawerOnSeasons ->
                "OK 选季 · ↓ 进剧集 · ↑ 回标签行 · BACK 隐藏控制条"
            ui.panelContentFocused && ui.drawerOpen ->
                if (seasons.size > 1) "OK 换集 · ←→ 移焦 · ↑ 回季胶囊 · BACK 隐藏控制条"
                else "OK 换集 · ←→ 移焦 · ↑ 回标签行 · BACK 隐藏控制条"
            ui.panelContentFocused -> "OK 确认 · ↑↓ 移焦 · ↑ 到顶回标签行 · BACK 隐藏控制条"
            (ui.barFocused || ui.tagRowFocused) && ui.infoOpen -> "←→ 切标签 · BACK 隐藏控制条"
            ui.barFocused || ui.tagRowFocused -> "←→ 切标签 · ↓/OK 进内容 · BACK 隐藏控制条"
            ui.live -> "OK 播放/暂停 · ↓/MENU 控制条 · 媒体键 播放/停止"
            else -> "OK 播放/暂停 · ←/→ 快进/快退（长按加速）· ↓/MENU 控制条"
        },
        color = Color.White.copy(alpha = 0.65f),
        fontSize = 11.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
