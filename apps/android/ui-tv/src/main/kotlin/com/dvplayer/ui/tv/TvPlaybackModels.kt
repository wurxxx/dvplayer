package com.dvplayer.ui.tv

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

/**
 * 播放页的跨组件 UI 状态：Activity 的键位分发和 Compose 共用。
 *
 * 控制层交互（2026-12 改：标签行聚焦即展开）：
 * - [controlsVisible] 控制层外壳（标题 + 底部标签行 / 面板 / 进度条）。初始隐藏；
 *   按上不唤出、任意键也不唤出；只有 ↓ / MENU 能唤出。播放中 4.5s 无操作自动淡出
 *   （焦点在标签行 / 面板 / 抽屉里也照常淡出），BACK 隐藏。
 * - 底部标签行（[barFocused]）：选集 / 原画 / 字幕 / 音轨 / 倍速 / 设置 / 信息。
 *   焦点落在标签上即自动展开对应内容（[focusTag]，选集 = 剧集抽屉，其它 = 面板
 *   [panelOpen]）；←→ 移焦切标签，内容随之切换；↓ / OK 进内容区；信息标签聚焦
 *   即显示信息层（[infoOpen]）。
 * - 面板内容（[panelFocused] / [panelContentFocused]）：↑ 逐项上移，首项再 ↑
 *   回标签行（多季抽屉剧集行 ↑ 先回季胶囊行）；OK 确认 / 选项操作；BACK 隐藏
 *   控制条。
 * - [drawerOpen] 选集抽屉（选集标签聚焦即展开：标签行下方剧集横滑卡 + 季胶囊行；
 *   进内容焦点落剧集行，[drawerOnSeasons] 标记胶囊行聚焦）。
 */
class TvPlaybackUi {
    /** 每次有按键自增：控制层已可见时重置 4.5s 自动隐藏计时（不再唤出）。 */
    var controlsTick by mutableIntStateOf(0)

    /** 控制层当前是否可见（屏幕负责自动隐藏）。初始隐藏：按上 / 任意键都不唤出。 */
    var controlsVisible by mutableStateOf(false)

    /** 焦点在底部标签行：←→ 切标签、↓ 进面板内容，不再当 seek。 */
    var barFocused by mutableStateOf(false)

    /** Activity 请求把焦点送进底部标签行（屏幕收到后真正 requestFocus）。 */
    var focusBarRequested by mutableStateOf(false)

    /** seek 的浮动提示：「快进 10s」/「快退 20s」等按住累计预览。 */
    var seekHint by mutableStateOf<String?>(null)

    /**
     * 每次 [showSeekHint] 自增：同文案重复触发（连续点按、新一簇累计、松开重赋）
     * 也能重新计时，操作期间提示持续在屏（同 [noticeTick] 的口径）。
     */
    var seekHintTick by mutableIntStateOf(0)

    /** 显示一条 0.9s 自动消失的 seek 提示（屏幕层负责渲染 / 清除）。 */
    fun showSeekHint(text: String) {
        seekHint = text
        seekHintTick++
    }

    /** 一次性操作提示（如切内核被阻止的原因）：屏幕居中浮层，2.6s 自动消失。 */
    var noticeHint by mutableStateOf<String?>(null)

    /** 每次调用 [showNotice] 自增：重复同一文案也能重新计时并再次弹出。 */
    var noticeTick by mutableIntStateOf(0)

    /** 显示一条 2.6s 自动消失的操作提示（屏幕层负责渲染 / 清除）。 */
    fun showNotice(text: String) {
        noticeHint = text
        noticeTick++
    }

    /** 标签对应的内容面板是否展开（焦点落在标签上自动展开；滑入动画见屏幕层）。 */
    var panelOpen by mutableStateOf(false)

    /** 面板当前标签页（[panelOpen] 为真时有效）。默认第一个标签页「原画」。 */
    var activeTab by mutableStateOf(TvPlaybackTab.ORIGINAL)

    /** 焦点在面板内容里（标签行下方的选项区）：↑ 首项回标签行由 Activity 键路由处理。 */
    var panelFocused by mutableStateOf(false)

    /**
     * 面板内容焦点是否在第一项（各面板首行 onFocusChanged 维护；其它行聚焦置假）。
     * 键路由靠它分 ↑ 的落点：非首项放行给焦点系统逐项上移，首项才请求回标签行。
     */
    var panelFirstItemFocused by mutableStateOf(false)

    /** 每次请求把焦点落进面板内容第一项 / 回标签行时自增。 */
    var panelFocusTick by mutableIntStateOf(0)

    /** 信息层（「信息」标签聚焦即显示，随控制层淡出）。 */
    var infoOpen by mutableStateOf(false)

    /** 选集抽屉：焦点落在「选集」标签上时就是它（底部横滑剧集卡）。 */
    var drawerOpen by mutableStateOf(false)

    /** 当前条目有没有选集（季或集）：没有就不让抽屉开，别弹一个空壳。 */
    var episodesAvailable by mutableStateOf(false)

    /**
     * 盘内菜单当前是否显示（会话轮询内核翻过来；Activity 镜像到界面状态）。
     * 显示且控制层隐藏时，方向四向 + OK 由键路由转发给盘菜单（见 [TvKeyRouting]
     * 的 routeTvKey）；控制层可见时按键归焦点系统。
     */
    var discMenuActive by mutableStateOf(false)

    /**
     * 光盘标题行（只有原盘非空；会话解析内核标题表后由 Activity 镜像）。
     * 非空时标签行出现「标题」标签（直选标题 / 进盘内菜单）。
     */
    var discTitles: List<TvDiscTitle> by mutableStateOf(emptyList())

    /**
     * 物理下一集 / 上一集键入口：±1 换邻集。播放层组合时注册（回调里读最新
     * 选集列表 / 当前集），离场时清掉；null = 当前条目没有选集（忽略不报错）。
     */
    var playNeighborEpisode: ((Int) -> Unit)? by mutableStateOf(null)

    /**
     * IPTV 直播直链模式：无时长语义（←→ seek 禁用、时长位显「直播」）、
     * 无选集。起播加载层照常走（用 state.started 判定起播完成，不看时长）。
     */
    var live by mutableStateOf(false)

    /**
     * 媒体库条目加载失败（还没有会话）时的重试入口：OK / 播放键触发重新
     * load。null = 当前不在加载失败态（正常由会话的 retry 处理）。
     */
    var retryLoad: (() -> Unit)? by mutableStateOf(null)

    /** 当前会话倍速（1f = 正常）；倍速面板写入，控制条显示当前值。 */
    var speed by mutableStateOf(1f)

    /** 当前画面比例（空串 = 适应）；「原画」标签页写入。 */
    var aspectMode by mutableStateOf("")

    /** 当前解码方式：true = 软解（设置面板切换「解码方式」）。 */
    var softwareDecode by mutableStateOf(false)

    /** 标签行里某个标签的请求器：聚焦标签 / 面板 ↑ 回标签行时落焦点。 */
    val tabRequesters: Map<TvPlaybackTab, FocusRequester> =
        TvPlaybackTab.entries.associateWith { FocusRequester() }

    /** 底部「信息」标签的焦点请求器（不属于面板标签页）。 */
    val infoFocusRequester = FocusRequester()

    /** 面板内容区第一项的请求器（与标签行分开，避免同一 FocusRequester 挂两个节点）。 */
    val panelFirstRequesters: Map<TvPlaybackTab, FocusRequester> =
        TvPlaybackTab.entries.associateWith { FocusRequester() }

    /**
     * 真实焦点是否在底部标签行：标签胶囊获得焦点时置真（[focusTag] / [focusInfoTag]）。
     */
    var tagRowFocused by mutableStateOf(false)

    /** 面板内容区（非标签行）是否持有焦点（↑ 回标签行的判断）。 */
    var panelContentFocused by mutableStateOf(false)

    /**
     * 是否请求把焦点落进标签行而不是内容第一项：只由 [focusTabRow] 置位，屏幕层
     * LaunchedEffect 落焦时消费清零。它是请求标记；真实焦点状态看 [tagRowFocused]
     * （标签胶囊 onFocusChanged 回调维护）与 [panelContentFocused]。
     */
    var panelOnTabRowRequest by mutableStateOf(false)

    /**
     * 抽屉焦点在季胶囊行（而不是剧集行）：胶囊 onFocusChanged 维护、剧集行聚焦置假。
     * 键路由靠它分 ↑ 的落点（剧集行 ↑ 先回季胶囊行，胶囊行 ↑ 回标签行）。
     */
    var drawerOnSeasons by mutableStateOf(false)

    /**
     * 是否请求把焦点落进抽屉季胶囊行：只由 [focusDrawerSeasons] 置位，屏幕层
     * LaunchedEffect 落焦时消费清零（单季没有胶囊，屏幕层回退落标签行）。
     */
    var panelOnSeasonsRequest by mutableStateOf(false)

    /**
     * 标签获得焦点：自动展开对应内容（选集 = 抽屉；其它 = 面板），不再需要 OK 确认。
     *
     * 仅控制层可见时生效：隐藏过渡（退场动画）里节点可能短暂仍持焦点，焦点回调
     * 此刻再置位会让焦点标志残留在隐藏态——键路由的透传分支会因此把按键交给
     * 焦点系统吞掉（控制栏再也唤不出来的死状态）。隐藏态的重入一律忽略。
     */
    fun focusTag(tab: TvPlaybackTab) {
        if (!controlsVisible) return
        activeTab = tab
        panelOpen = true
        drawerOpen = tab == TvPlaybackTab.EPISODES
        infoOpen = false
        barFocused = true
        tagRowFocused = true
        panelFocused = false
        panelContentFocused = false
        panelFirstItemFocused = false
        panelOnTabRowRequest = false
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
    }

    /**
     * 底部「信息」标签获得焦点：自动显示信息层，收起面板内容。
     * 仅控制层可见时生效（同 [focusTag]：隐藏态的焦点回调重入一律忽略）。
     */
    fun focusInfoTag() {
        if (!controlsVisible) return
        infoOpen = true
        panelOpen = false
        drawerOpen = false
        barFocused = true
        tagRowFocused = true
        panelFocused = false
        panelContentFocused = false
        panelFirstItemFocused = false
        panelOnTabRowRequest = false
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
    }

    /** 打开面板指定标签页并同步清掉信息层（触屏点击 / 测试直接置态）。 */
    fun openPanel(tab: TvPlaybackTab) {
        focusTag(tab)
    }

    /**
     * 切标签（面板内容随之换）：焦点留在标签行不动
     * （不增 panelFocusTick，免得抢走标签行焦点）。
     */
    fun selectTab(tab: TvPlaybackTab) {
        activeTab = tab
        infoOpen = false
        drawerOpen = tab == TvPlaybackTab.EPISODES
        panelOpen = true
        tagRowFocused = true
        panelContentFocused = false
        panelFocused = false
        panelFirstItemFocused = false
        panelOnTabRowRequest = false
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
    }

    /**
     * 从标签行进入面板内容（↓ / OK / MENU）：请求把焦点落进当前标签内容第一项。
     * 选集抽屉的内容第一项是剧集行（当前集卡），季胶囊行在 ↑ 的第一层才落。
     */
    fun focusPanelContent() {
        panelOpen = true
        drawerOpen = activeTab == TvPlaybackTab.EPISODES
        infoOpen = false
        barFocused = false
        tagRowFocused = false
        panelFocused = true
        panelContentFocused = true
        // 非抽屉面板进入内容即落第一项（首行 onFocusChanged 会再确认）；抽屉不适用。
        panelFirstItemFocused = activeTab != TvPlaybackTab.EPISODES
        panelOnTabRowRequest = false
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
        panelFocusTick++
    }

    /** 面板内容 / 抽屉 ↑ 回标签行：把焦点落回当前标签胶囊，内容保持展开。 */
    fun focusTabRow() {
        barFocused = true
        tagRowFocused = true
        panelFocused = false
        panelContentFocused = false
        panelFirstItemFocused = false
        panelOnTabRowRequest = true
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
        panelFocusTick++
    }

    /**
     * 抽屉剧集行 ↑ 回季胶囊行（多季才有胶囊；单季由屏幕层回退落标签行）：
     * 请求标记置位 + 焦点请求自增，屏幕层落焦到当前季胶囊。
     */
    fun focusDrawerSeasons() {
        panelOnSeasonsRequest = true
        barFocused = false
        tagRowFocused = false
        panelFocused = true
        panelContentFocused = true
        panelFirstItemFocused = false
        panelFocusTick++
    }

    /** 收起面板（换集 / 隐藏控制层前）。 */
    fun closePanel() {
        panelOpen = false
        panelFocused = false
        tagRowFocused = false
        panelContentFocused = false
        panelFirstItemFocused = false
        panelOnTabRowRequest = false
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
        drawerOpen = false
    }

    /** 请求屏幕把面板焦点重新拉回当前标签内容第一项（切标签 / 进面板）。 */
    fun requestPanelFocus() {
        panelFocusTick++
    }

    /** 关闭控制层时顺带清掉焦点 / 面板 / 信息层（BACK / 自动隐藏控制条）。 */
    fun closeControls() {
        controlsVisible = false
        barFocused = false
        panelFocused = false
        tagRowFocused = false
        panelContentFocused = false
        panelFirstItemFocused = false
        panelOnTabRowRequest = false
        panelOnSeasonsRequest = false
        drawerOnSeasons = false
        panelOpen = false
        drawerOpen = false
        infoOpen = false
        focusBarRequested = false
    }
}

/** 控制面板标签页（底部标签行：选集 / 标题 / 原画 / 字幕 / 音轨 / 倍速 / 设置）。 */
enum class TvPlaybackTab(val label: String) {
    /** 选集（有剧集才出现；底部剧集横滑抽屉）。 */
    EPISODES("选集"),
    /** 光盘标题（只有原盘出现；直选标题 / 进盘内菜单）。 */
    TITLES("标题"),
    /** 原画：画面比例 / 画质。 */
    ORIGINAL("原画"),
    SUBTITLE("字幕"),
    AUDIO("音轨"),
    SPEED("倍速"),
    SETTINGS("设置"),
}

/** 界面用的一条轨道（app-tv 的会话翻好递过来）。 */
data class TvTrack(val id: String, val title: String, val selected: Boolean)

/** 光盘标题面板的一行（app-tv 的会话解析 mpv 标题表后递过来）。 */
data class TvDiscTitle(
    /** 标题索引（切标题回调的参数；与内核 `edition` 属性同一口径）。 */
    val index: Int,
    /** 展示文案，如 `标题 1 · 1:42:00` / `盘内菜单`。 */
    val label: String,
    /** 是否当前正在播的标题（面板高亮）。 */
    val current: Boolean = false,
    /** 盘内菜单项（选中 = 进盘菜单，而不是播某个标题）。 */
    val isMenu: Boolean = false,
)

/** 轨道 / 字幕面板的种类（选轨回调的 kind 参数；与 [TvPlaybackTab] 对应）。 */
enum class TvTrackPanelKind { AUDIO, SUBTITLE }

/** 播放页实际输出规格：底部 chips 和信息层同源。 */
data class TvSpec(
    /** 当前内核（MPV / Media3）。 */
    val kernel: String,
    /** 实际生效的解码方式：`硬解` / `软解`；拿不到为 null。 */
    val decode: String? = null,
    /** 容器格式（按片源探测，如 MKV）；未知 / 非 MKV 为 null。 */
    val container: String? = null,
    /** 分辨率，如 3840×2160（与帧率分开展示）；拿不到为 null。 */
    val resolution: String?,
    /** 帧率，如 23.976fps；拿不到为 null。 */
    val frameRate: String? = null,
    /** 动态范围：优先显示内核回报的实际输出（[TvPlaybackState.outputVideo]，如
     * `DV P5 → SDR` / `HDR10` / `HDR10 → SDR`）；还没拿到时退回片源声称格式。 */
    val dynamicRange: String?,
    /** 降级原因（如 `DV P5 → SDR（需代理）`、`Media3 失败 → 回退 mpv`）；没降级为 null。 */
    val degradation: String? = null,
    /** 路由说明（如 `MKV → mpv 硬解（seek 可靠）`、`正在以软件解码重试…`）；
     * 只在信息层 / 设置面板展示，不进底部 chips；无说明为 null。 */
    val note: String? = null,
    /** 实际音频输出（如 `EAC3 直通` / `EAC3 解码 · 5.1`）；拿不到为 null。 */
    val audioOutput: String? = null,
) {
    /** 内核是否 mpv：解码方式热切仅 mpv 支持（见 [TvPlaybackSettings.decodeSwitchable]）。 */
    val isMpv: Boolean get() = kernel.equals("MPV", ignoreCase = true)
}

/**
 * 底部规格 chips 的内容：内核 / 解码方式 / 容器 / 视频编码 / 分辨率 / 帧率 /
 * 动态范围 / 降级原因，一项一签；拿不到的不占位。路由长文案（[TvSpec.note]）
 * 不进 chips（只在信息层展示），内核只出现一次。
 */
internal fun specPillTexts(spec: TvSpec?, videoCodec: String?): List<String> =
    listOfNotNull(
        spec?.kernel,
        spec?.decode,
        spec?.container,
        videoCodec,
        spec?.resolution,
        spec?.frameRate,
        spec?.dynamicRange,
        spec?.degradation,
    ).map(String::trim).filter(String::isNotEmpty)

/** 设置面板的开关键当前值（由 app-tv 从 PlaybackPrefs 递过来）。 */
data class TvPlaybackSettings(
    /** HDR 直出（总开关）；关掉后一律 SDR。 */
    val hdrPassthrough: Boolean = true,
    /** 音频直通（AC3 / EAC3 / DTS / DTS-HD / TrueHD）。 */
    val audioPassthrough: Boolean = true,
    /** 播完自动下一集（有选集才生效）；默认开。 */
    val autoNext: Boolean = true,
    /** 当前解码方式：true = 硬解优先（默认），false = 软解。 */
    val hardwareDecode: Boolean = true,
    /** 是否允许切换解码方式（拿不到内核能力时禁用）。 */
    val decodeSwitchable: Boolean = true,
    /**
     * 播放中可切换的内核（仅 MPV ↔ Media3；原盘 / 直播不提供）。
     * null = 不显示内核切换行；非空 = 显示「内核」行，点击回调
     * [TvPlaybackScreen] 的 onSwitchKernel(kernel)。
     */
    val kernelSwitchable: List<String> = emptyList(),
    /** 当前生效的内核（[kernelSwitchable] 里的一项）。 */
    val currentKernel: String? = null,
    /**
     * 当前内核无法切到另一个内核的原因（如 GL ES 2.x 上 10-bit 无法用 MPV GL
     * 渲染）：非空时设置面板「内核」行直接显示该说明，点击仍回调 onSwitchKernel
     * 以弹一次操作提示说明原因。
     */
    val kernelBlockedNote: String? = null,
) {
    companion object {
        val Default = TvPlaybackSettings()
    }
}

/** 选集抽屉里的一集：剧照 + 集号标签 + 集名（服务端刮削才有）+ 是否当前集。 */
data class TvEpisode(
    val id: String,
    val title: String,
    val name: String? = null,
    val image: String?,
    val current: Boolean,
    /**
     * 已看进度 0..1（核心 records()，和手机端选集面板、观看页同源）。
     * 0 = 没看过 / 记录没取到；卡上不画进度。
     */
    val progress: Float = 0f,
)

/** 选集抽屉里的一个季；单季 / 电影时列表为空，抽屉不显示季胶囊。 */
data class TvSeason(val id: String, val title: String)

/** 播放页观察的状态；只留 TV 控制层要用的字段。 */
data class TvPlaybackState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val paused: Boolean = true,
    val ended: Boolean = false,
    /** 内核正在等缓存 / 缓冲（mpv `paused-for-cache`、Media3 `STATE_BUFFERING`）。 */
    val buffering: Boolean = false,
    /**
     * 内核已起播（Media3 `STATE_READY` / mpv 播放位置开始推进）；直播等无时长流
     * 时长恒为 0，用这个信号结束起播加载层。一旦置真不再回退。
     */
    val started: Boolean = false,
    val bufferedMs: Long = 0,
    val audios: List<TvTrack> = emptyList(),
    val subtitles: List<TvTrack> = emptyList(),
    val videoCodec: String? = null,
    /** 内核回报的实际视频输出（HDR / DV / SDR 与直出 / 降级），见 PlayerEngine.outputInfo。 */
    val outputVideo: String? = null,
    /** 内核回报的实际音频输出（直通 / 解码），见 PlayerEngine.outputInfo。 */
    val outputAudio: String? = null,
    /** 片源显示宽高比（已含 PAR / 旋转）；未知为 null。embed 直出按它定 Surface 尺寸。 */
    val videoAspect: Float? = null,
    /** 起播 15s 后内核仍没有真实出视频（黑屏看门狗），界面要解释原因；画面后到会撤回。 */
    val noVideo: Boolean = false,
    /**
     * 内核回报的实际解码方式（true=硬解 / false=软解；null=还没回报，解码器未起
     * 或视频链重建中）。规格行解码 chip 优先跟它：运行期硬解失败落软解
     * （mpv auto-safe / Media3 解码器回退）时指示要跟上，不能挂着硬解。
     */
    val hardwareDecode: Boolean? = null,
)
