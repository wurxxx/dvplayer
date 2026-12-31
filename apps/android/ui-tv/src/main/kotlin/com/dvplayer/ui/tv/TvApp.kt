package com.dvplayer.ui.tv

import android.view.ViewTreeObserver
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.TvKeyboardPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.R
import kotlinx.coroutines.delay

/** 侧边抽屉的导航项，镜像手机端六个页签（docs/M2-ANDROID.md §10）：直播紧随首页，与手机同 index 语义。 */
private val TvTabs = listOf("首页", "直播", "观看", "发现", "搜索", "设置")

/** 抽屉 / 路由用的设置页页签下标（与 [TvTabs] 对齐）。 */
private const val TvTabSettings = 5

/** 左右安全边：真机看 48dp 偏宽，收到 32dp（仍留 overscan 余量）。 */
internal val TvSafeEdge = 32.dp

/**
 * TV 端入口：侧边导航抽屉 + 六个页面（导航改遥控器菜单键弹出抽屉，无常驻顶栏）。
 *
 * 顶栏（含 logo / 页签 / 源入口）撤掉：导航改为按遥控器的菜单键从侧边弹出
 * 抽屉；遥控器设置键进应用内设置页（路由口径见 [tvNavKeyFor]）。首页「当前源」
 * 胶囊悬浮盖在 Hero 左上、随内容滚动，OK 直接跳设置页的
 * 媒体源区块（源管理不再做弹出层）；胶囊左侧另有一枚设置按钮，OK 打开与
 * 菜单键同一套侧边抽屉（无源 / 有源态都可见）；没有源时首页显示添加源引导，
 * 不留空白首页。
 * 仅深色：TV 暗环境观看，不跟手机双档外观（见概念稿与 UI-DESIGN §5）。焦点环
 * 2dp 主色、永不隐藏。
 *
 * 偏好实例与手机侧同源（[:data] 的 [SearchPrefs] / [PlaybackPrefs] /
 * [AppearancePrefs]）：主题色喂给 [DvTheme]，设置页改了整棵界面立刻跟着换。
 */
@Composable
fun TvApp(
    onOpenDetail: (String) -> Unit,
    onPlayItem: (String) -> Unit,
    /** 直播频道行 OK 起播：直链 + 标题 + 请求头 JSON + 代理（同手机 extras 约定）。 */
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit =
        { _, _, _, _ -> },
    /** 隐私会话覆盖层内打开详情：把会话源 id 一并带出，默认回退到普通详情入口。 */
    onOpenPrivateDetail: (itemId: String, privateSourceId: String) -> Unit =
        { itemId, _ -> onOpenDetail(itemId) },
) {
    val context = LocalContext.current
    // 挂到 holder 上：播放页 Activity 共用同一个仓库（和手机侧 PhoneApp 同款）。
    val repo = remember { DvRepository(context).also { DvRepoHolder.repo = it } }
    // 当前源（手动切源）：空 = 全部源聚合；设置页媒体源区块切换后首页跟着重拉。
    val sourcePrefs = remember { TvSourcePrefs(context) }
    // 首页聚合 feed：当前源非空时只聚合它（手机侧不构造 HomeFeed，零影响）。
    val feed = remember { HomeFeed(repo) { sourcePrefs.activeSourceId.ifBlank { null } } }
    // 发现页的豆瓣 / TMDB：与手机侧 PhoneApp 同一套 prefs + store。
    val discoverPrefs = remember { DiscoverPrefs(context) }
    val discoverStore = remember { DiscoverStore(context, repo) }
    val appearance = remember { AppearancePrefs(context) }
    val playback = remember { PlaybackPrefs(context) }
    val searchPrefs = remember { SearchPrefs(context) }
    // 键盘模式（屏幕键盘 / 系统键盘）：设置页切换即时生效，当前值经
    // LocalTvKeyboardMode 喂给全部文本输入处。
    val keyboardPrefs = remember { TvKeyboardPrefs(context) }
    androidx.compose.runtime.LaunchedEffect(Unit) { repo.connect() }
    TvHomeFeedEffect(repo, sourcePrefs, feed)
    DvTheme(darkTheme = true, accent = appearance.accentBase) {
        CompositionLocalProvider(
            LocalDvRepo provides repo,
            LocalTvKeyboardMode provides keyboardPrefs.mode,
        ) {
            TvRoot(
                feed,
                sourcePrefs,
                discoverPrefs,
                discoverStore,
                appearance,
                playback,
                searchPrefs,
                keyboardPrefs,
                onOpenDetail,
                onPlayItem,
                onPlayLive = onPlayLive,
                onOpenPrivateDetail = onOpenPrivateDetail,
            )
        }
    }
}

/**
 * 首页聚合 feed 的重拉接线：ready / 源修订 / 连接状态 / 当前源 / 重试计数
 * 任一变化就重拉一轮。
 *
 * `internal`：竞态回归测试直接组 fake 仓库 + feed 调它（与 [TvRoot] 同口径），
 * 不必经 [TvApp] 的整包装配。
 *
 * [DvRepository.connecting] 与 [DvRepository.reconnecting] 也在 keys 里：源被
 * 删除后的整表重连是异步的，sourcesRevision 变化立刻触发的那次重拉会撞上正在
 * 重建的空 hub（records 返回空、行卡在「暂无内容」），而重连结束后 ready /
 * sourcesRevision / activeSourceId 都不再变化、没有任何触发点再拉一轮——行卡死
 * 到下次启动。重连开始 / 结束各触发一次重拉后，结束的那次打在重建完成的 hub
 * 上，行自愈。添加源的单源重连（reconnecting）是同一断点、同一修法。
 *
 * [com.dvplayer.data.HomeFeed.retryTick] 是首页错误态「重试」的入口：按一次
 * +1、这里重拉一轮——重试与首拉走同一条 load 路径（effect 单飞：重拉取消在
 * 跑的一轮；heroGeneration 世代守卫作废旧一轮结果），不另起加载入口。
 */
@Composable
internal fun TvHomeFeedEffect(
    repo: DvRepository,
    sourcePrefs: TvSourcePrefs,
    feed: HomeFeed,
) {
    // 连接就绪后拉一次聚合 feed；行内是流式填充，不等最慢的源。
    // 源被添加 / 删除后（sourcesRevision 变了）重拉一轮，首页不用等下次启动；
    // 手动切源（activeSourceId 变了）同样重拉，首页立刻换成新源的数据。
    androidx.compose.runtime.LaunchedEffect(
        repo.ready,
        repo.sourcesRevision,
        repo.connecting,
        repo.reconnecting,
        sourcePrefs.activeSourceId,
        feed.retryTick,
    ) {
        if (repo.ready) feed.load()
    }
    // 播放结束（最后一次上报落地后 PlaybackEvents.revision +1）或已看状态变化：
    // 静默刷新两行——只更新「继续观看」进度 / 已看角标；不重排 hero、不中途把
    // 空 / 半成品行发出去，从播放页返回首页时不会整页重新刷新、焦点也不丢。
    val playbackRevision by PlaybackEvents.revision.collectAsState()
    val watchedRevision = repo.watchedRevision
    var seenPlaybackRevision by remember { mutableIntStateOf(playbackRevision) }
    var seenWatchedRevision by remember { mutableIntStateOf(watchedRevision) }
    androidx.compose.runtime.LaunchedEffect(
        playbackRevision,
        watchedRevision,
        repo.ready,
        // 切源 / 源增删 / 重连时取消在途静默刷新：旧源快照不覆盖新源主刷新
        // （HomeFeed.load 内部也串行化了完整刷新与静默刷新）。
        sourcePrefs.activeSourceId,
        repo.sourcesRevision,
        repo.connecting,
        repo.reconnecting,
    ) {
        if (!repo.ready) return@LaunchedEffect
        val changed = playbackRevision != seenPlaybackRevision || watchedRevision != seenWatchedRevision
        seenPlaybackRevision = playbackRevision
        seenWatchedRevision = watchedRevision
        if (changed) feed.load(silent = true)
    }
}

/**
 * TV 根骨架：tab 路由 + 侧边抽屉 + BACK 两级语义。
 *
 * `internal`：骨架交互的 Robolectric 测试直接组 prefs / feed 调它，不必经
 * [TvApp] 的整包装配（TvApp 只多一层 DvTheme / 建仓 / connect / feed 首拉）。
 *
 * [liveStore] 是直播页的数据接缝（null 时按应用目录建真实核心包装）：测试
 * 注入种子数据替身，直播页交互不必碰 JNI。
 */
@Composable
internal fun TvRoot(
    feed: HomeFeed,
    sourcePrefs: TvSourcePrefs,
    discoverPrefs: DiscoverPrefs,
    discoverStore: DiscoverStore,
    appearance: AppearancePrefs,
    playback: PlaybackPrefs,
    searchPrefs: SearchPrefs,
    keyboard: TvKeyboardPrefs,
    onOpenDetail: (String) -> Unit,
    onPlayItem: (String) -> Unit,
    liveStore: TvLiveStore? = null,
    /** 直播频道行 OK 起播（透传给 [TvLiveScreen]，路由在宿主 MainActivity）。 */
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit =
        { _, _, _, _ -> },
    /** 隐私会话内打开详情（带会话源 id），默认回退普通详情入口。 */
    onOpenPrivateDetail: (itemId: String, privateSourceId: String) -> Unit =
        { itemId, _ -> onOpenDetail(itemId) },
) {
    val palette = DvTheme.palette
    val repo = LocalDvRepo.current
    val context = LocalContext.current
    val liveStore = liveStore ?: remember(context) {
        IptvCoreTvLiveStore(com.dvplayer.core.IptvCore(context.filesDir.absolutePath))
    }
    // 频道行 MENU 键动作槽位：直播页有频道行聚焦且无弹层时非空（收藏动作），
    // 菜单键经它改路由；空时保持开合抽屉的既有语义。
    val liveRowMenuAction = remember { mutableStateOf<(() -> Unit)?>(null) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var drawerOpen by rememberSaveable { mutableStateOf(false) }
    // 设置页入口计数：递增即触发设置页把焦点送进媒体源区块。
    var sourceFocusTick by rememberSaveable { mutableIntStateOf(0) }
    // 媒体库宫格页覆盖层：首页封面卡 OK 打开（记住目标库），BACK / 返回关回首页。
    // 不做第七个 tab（导航结构不动），与设置页网盘工作台同款覆盖层接法。
    // 变量名 / 类型与未合并批次的 TvApp 改动兼容（libraryOpen Boolean）。
    var libraryOpen by rememberSaveable { mutableStateOf(false) }
    // 覆盖层目标库（封面卡点击时写入）：宫格页按它拉条目，标题先亮后补。
    var libraryId by rememberSaveable { mutableLongStateOf(0L) }
    var libraryTitle by rememberSaveable { mutableStateOf("") }
    // 服务器库内容页覆盖层：首页媒体库行的服务器库卡 OK 打开（飞牛等 hub 库
    // 没有 catalog 宫格页，条目走 hub items 管线）；BACK / 返回关回首页。
    var hubLibraryOpen by rememberSaveable { mutableStateOf(false) }
    var hubLibraryId by rememberSaveable { mutableStateOf("") }
    var hubLibraryTitle by rememberSaveable { mutableStateOf("") }
    // 首页覆盖层（媒体库宫格 / 服务器库内容页）关闭计数：递增通知首页把焦点
    // 还给打开覆盖层的那张库卡，不落回默认首个可聚焦项。
    var homeFocusTick by remember { mutableIntStateOf(0) }
    // 内存态隐私会话源 id 与隐藏入口弹窗链状态：绝不 rememberSaveable、绝不写持久当前源。
    var privateSourceId by remember { mutableStateOf<String?>(null) }
    var privateFlow by remember { mutableStateOf<TvPrivateFlow>(TvPrivateFlow.None) }
    val privateAnchorFocus = remember { FocusRequester() }
    // 播放按钮焦点请求器：进首页初始焦点落它（信息区第一个可交互元素；
    // 环不能干等顶部胶囊）。
    val heroPlayFocus = remember { FocusRequester() }
    // 设置页统一入口（设置键 / 首页源胶囊 / 抽屉「源管理」/ 无源引导）：
    // 跳设置 tab 并把环送进媒体源区块首行「当前源」（页面顶部第一区块）。
    // 每次进入都要送焦点，用计数而不是布尔，避免重复进入不触发。
    val openSettingsPage: () -> Unit = {
        drawerOpen = false
        tab = TvTabSettings
        sourceFocusTick++
    }
    // 菜单 / 设置键根拦截 hook 挂接（Activity window.callback 包装层用，
    // 键码路由口径见 [tvNavKeyFor]）。菜单键有动态语义：直播页频道行聚焦
    // 时做行内动作（收藏，见 [TvLiveScreen]），否则开合抽屉。
    DisposableEffect(Unit) {
        TvKeyHook.onMenuKey = {
            val rowAction = liveRowMenuAction.value
            if (rowAction != null) rowAction() else drawerOpen = !drawerOpen
        }
        TvKeyHook.onSettingsKey = openSettingsPage
        onDispose {
            TvKeyHook.onMenuKey = null
            TvKeyHook.onSettingsKey = null
        }
    }
    // BACK 语义（对齐手机侧 PhoneApp，叠两层）：侧边抽屉开着先收抽屉；非首页的
    // tab 再回首页；首页（抽屉关着）双击 BACK 退出应用——第一下暗色应用内提示
    // 「再按一次退出」（[TvExitHint]），窗口内第二下才退出（同播放页口径，见
    // [TvBackExitGate]）。
    // 用 enabled 互斥保证同一时刻只有一个 handler 生效；页内弹层（搜索键盘 /
    // 设置弹层 / 源管理弹层组 / 媒体库覆盖层）自己的 BackHandler 组合得更晚、
    // 先命中，BACK 永远先收页内弹层。
    // 逐层退出（收抽屉 / 回首页 / 关覆盖层）不算退出双击：状态一变就 [TvBackExitGate.reset]，
    // 下一次 BACK 重新从第一下起算（那些操作说明用户另有意图，不应累积成退出）。
    val exitGate = remember { TvBackExitGate() }
    val privateFlowVisible = privateSourceId != null || privateFlow != TvPrivateFlow.None
    androidx.compose.runtime.LaunchedEffect(tab, drawerOpen) {
        if (tab != TvTabSettings || drawerOpen) {
            privateSourceId = null
            privateFlow = TvPrivateFlow.None
        }
    }
    // 隐私 overlay / 弹窗全部关闭后把焦点送回设置页「媒体源」长按锚点。
    var privateWasVisible by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(privateFlowVisible) {
        if (privateFlowVisible) {
            privateWasVisible = true
        } else if (privateWasVisible) {
            privateWasVisible = false
            if (tab == TvTabSettings) {
                delay(32)
                runCatching { privateAnchorFocus.requestFocus() }
            }
        }
    }
    // 暗色退出提示的触发计数（SHOW_HINT 递增，[TvExitHint] 据此显示并自动消失）。
    var exitHintTick by remember { mutableIntStateOf(0) }
    // Activity 引用在组合期取好（CompositionLocal 只能在 composable 上下文读），
    // 退出双击的回调里直接用。
    val activity = androidx.activity.compose.LocalActivity.current
    androidx.compose.runtime.LaunchedEffect(drawerOpen, tab, libraryOpen, hubLibraryOpen, privateFlowVisible) {
        exitGate.reset()
    }
    BackHandler(enabled = drawerOpen) { drawerOpen = false }
    BackHandler(enabled = !drawerOpen && tab != 0 && privateSourceId == null) { tab = 0 }
    BackHandler(enabled = !drawerOpen && tab == 0 && !libraryOpen && !hubLibraryOpen && privateSourceId == null) {
        when (exitGate.onBack()) {
            TvBackExitGate.Decision.SHOW_HINT -> exitHintTick++
            TvBackExitGate.Decision.EXIT ->
                activity?.finish()
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        // 页级切换：淡入为主 + 轻微位移；系统减少动态效果时直接切换。
        TvPageSwitch(pageKey = tab, modifier = Modifier.fillMaxSize()) {
            if (tab == 0) {
                // 首页：内容全屏铺满（Hero 从视口顶开始，没有顶栏让位）。
                // 「当前源」胶囊悬浮盖在 Hero 左上、随内容滚动（组合在
                // HomeScreen 内），OK 跳设置页的媒体源区块（源管理入口，
                // 弹出层观感已撤）。
                val activeId = tvNormalActiveSourceId(sourcePrefs.activeSourceId, repo.normalConfigs)
                HomeScreen(
                    feed = feed,
                    onOpenDetail = onOpenDetail,
                    onPlayItem = onPlayItem,
                    onAddSource = openSettingsPage,
                    heroPlayFocus = heroPlayFocus,
                    sourceLabel = repo.normalConfigs.firstOrNull { it.id == activeId }?.name ?: "全部源",
                    // 源胶囊左侧设置按钮：开侧边抽屉（与菜单键同一套 TvNavDrawer）。
                    onOpenDrawer = { drawerOpen = true },
                    // 行区首行封面卡：写目标库并开宫格页覆盖层。
                    onOpenLibrary = { id, title ->
                        libraryId = id
                        libraryTitle = title
                        libraryOpen = true
                    },
                    // 服务器库卡：写目标库并开内容页覆盖层（hub 条目管线）。
                    onOpenHubLibrary = { id, title ->
                        hubLibraryId = id
                        hubLibraryTitle = title
                        hubLibraryOpen = true
                    },
                    activeSourceId = activeId,
                    focusRestoreTick = homeFocusTick,
                    homeActive = !libraryOpen && !hubLibraryOpen &&
                        privateSourceId == null && privateFlow == TvPrivateFlow.None && !drawerOpen,
                )
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = TvSafeEdge, vertical = TvSafeEdge),
                ) {
                    when (tab) {
                        1 -> TvLiveScreen(liveStore, liveRowMenuAction, onPlayLive = onPlayLive)
                        2 -> TvWatchScreen(sourcePrefs, onPlayItem, onOpenDetail)
                        3 -> TvDiscoverScreen(discoverPrefs, discoverStore, onOpenDetail)
                        4 -> TvSearchScreen(searchPrefs, onOpenDetail)
                        else -> TvSettingsScreen(
                            repo = repo,
                            playback = playback,
                            appearance = appearance,
                            discoverPrefs = discoverPrefs,
                            sourcePrefs = sourcePrefs,
                            keyboard = keyboard,
                            sourceFocusTick = sourceFocusTick,
                            onOpenDetail = onOpenDetail,
                            onPlayItem = onPlayItem,
                            onPlayLive = onPlayLive,
                            privateAnchorFocus = privateAnchorFocus,
                            onPrivateLongPress = {
                                if (privateFlow == TvPrivateFlow.None && privateSourceId == null &&
                                    repo.liveHiddenConfigs.isNotEmpty()
                                ) {
                                    privateFlow = TvPrivateFlow.SourceList()
                                }
                            },
                        )
                    }
                }
            }
        }
        // 隐私会话覆盖层：渲染在全局 rememberSaveable 宫格 overlay 之前，库网格用 overlay
        // 内部普通 remember 状态，绝不与全局 hubLibraryOpen 共享，也不跨 Activity 重建恢复。
        if (privateSourceId != null) {
            TvPrivateSessionOverlay(
                repo = repo,
                sourceId = privateSourceId!!,
                onClose = { privateSourceId = null },
                onOpenDetail = { itemId -> onOpenPrivateDetail(itemId, privateSourceId!!) },
            )
        }
        // 媒体库宫格页覆盖层：首页封面卡打开，盖在页面内容上、抽屉之下。
        // 页内操作弹层（搜索 / 匹配 / 刮削等）的 BackHandler 组合更晚先命中，
        // BACK 先收弹层；再按一次关整层回首页。
        if (libraryOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(palette.background),
            ) {
                BackHandler(enabled = true) {
                    libraryOpen = false
                    homeFocusTick++
                }
                TvCloudLibrary(
                    repo = repo,
                    libraryId = libraryId,
                    initialTitle = libraryTitle,
                    onOpenDetail = onOpenDetail,
                    onBack = {
                        libraryOpen = false
                        homeFocusTick++
                    },
                )
            }
        }
        // 服务器库内容页覆盖层：首页媒体库行的服务器库卡打开（飞牛等 hub 库），
        // 盖在页面内容上、抽屉之下；BACK 先收本页回首页（与宫格页同语义）。
        if (hubLibraryOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(palette.background),
            ) {
                BackHandler(enabled = true) {
                    hubLibraryOpen = false
                    homeFocusTick++
                }
                TvHubLibrary(
                    repo = repo,
                    libraryId = hubLibraryId,
                    initialTitle = hubLibraryTitle,
                    onOpenDetail = onOpenDetail,
                    onBack = {
                        hubLibraryOpen = false
                        homeFocusTick++
                    },
                )
            }
        }
        // 隐藏入口弹窗链（列表 / 密码 / 管理 / 解锁），只挂一份且互斥渲染内部层。
        if (privateFlow != TvPrivateFlow.None) {
            TvPrivateSourceDialogs(
                repo = repo,
                flow = privateFlow,
                onFlowChange = { privateFlow = it },
                onOpenSource = { cfg ->
                    privateFlow = TvPrivateFlow.None
                    privateSourceId = cfg.id
                },
                onClose = { privateFlow = TvPrivateFlow.None },
            )
        }
        // 侧边导航抽屉：菜单键弹出，含品牌标 + 六个页签 + 源管理入口。
        TvNavDrawer(
            open = drawerOpen,
            selected = tab,
            onSelect = { next ->
                drawerOpen = false
                tab = next
            },
            onManageSources = openSettingsPage,
            onClose = { drawerOpen = false },
        )
        // 双击 BACK 退出的暗色应用内提示：屏幕底部居中（系统 Toast 同位置），
        // 最顶层、不参与焦点。
        TvExitHint(
            text = TvBackExitGate.HINT_TEXT,
            tick = exitHintTick,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 56.dp),
        )
        // 统一暗色应用内通知的宿主：页面与弹层里经 DvToasts.show 触发的全部
        // 通知在此显示（替代系统 Toast 的白底卡片）；与退出提示同位（底部
        // 居中），最顶层、不参与焦点、不拦截按键。
        DvToastHost(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 56.dp),
        )
    }
    // 初始焦点落播放按钮（环不能干等顶部胶囊；播放是
    // 信息区第一个可交互元素，ATV 惯例首焦点给主操作）。启动动画期间窗口
    // 还没拿到焦点，直接 requestFocus 会静默失败；等窗口焦点真正到了再要，
    // 且只要一次。
    val view = LocalView.current
    DisposableEffect(Unit) {
        var requested = false
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && !requested && tab == 0) {
                requested = true
                runCatching { heroPlayFocus.requestFocus() }
            }
        }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose { view.viewTreeObserver.removeOnWindowFocusChangeListener(listener) }
    }
}

/**
 * 侧边导航抽屉：菜单键弹出。品牌标 + 六个页签 + 源管理；选中态玻璃填充，
 * 焦点态 2dp 主色环。抽屉打开时焦点落第一项，BACK / 点蒙层收起。
 */
@Composable
private fun TvNavDrawer(
    open: Boolean,
    selected: Int,
    onSelect: (Int) -> Unit,
    onManageSources: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = DvTheme.palette
    val firstItemFocus = remember { FocusRequester() }
    AnimatedVisibility(
        visible = open,
        enter = slideInHorizontally(initialOffsetX = { -it }) + fadeIn(tween(180)),
        exit = slideOutHorizontally(targetOffsetX = { -it }) + fadeOut(tween(140)),
        label = "tvNavDrawer",
    ) {
        // 蒙层与抽屉是叠放关系（Box），不是并排（Row）：Row 里蒙层
        // fillMaxSize 会吃光宽度，把抽屉列挤成 0 宽。
        Box(Modifier.fillMaxSize()) {
            // 蒙层：点一下收起（TV 上点击即 OK 语义的触屏等价）。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClose,
                    ),
            )
            Column(
                Modifier
                    .align(Alignment.TopStart)
                    .width(208.dp)
                    .fillMaxHeight()
                    // 半透明深色（非纯色）：透出背后内容一层氛围，
                    // 比实色 surface 更贴近 TV 氛围感；0.78 太透，
                    // 取 0.9：微透即可。
                    .background(palette.surface.copy(alpha = 0.9f))
                    .padding(horizontal = 12.dp, vertical = 20.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // 品牌标：不能 painterResource(mipmap/ic_launcher)——API 26+ 资源
                    // 解析到 adaptive-icon XML，painterResource 只认 Vector / 位图，
                    // 直接 IllegalArgumentException 崩抽屉（模拟器实测；存量 bug，
                    // 与中文输入无关但挡住搜索页唯一导航）。照自适应图标两层在
                    // Compose 里复刻：渐变橙底（同 ic_launcher_background 色值）
                    // + 矢量摄像机前景。
                    Box(
                        Modifier
                            .size(26.dp)
                            .background(
                                Brush.verticalGradient(listOf(Color(0xFFFEC045), Color(0xFFF6A204))),
                                RoundedCornerShape(7.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_launcher_foreground),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(9.dp))
                    Text("DVPlayer", color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(18.dp))
                TvTabs.forEachIndexed { index, label ->
                    TvDrawerItem(
                        label = label,
                        selected = index == selected,
                        focusRequester = if (index == 0) firstItemFocus else null,
                        onClick = { onSelect(index) },
                    )
                    Spacer(Modifier.height(6.dp))
                }
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(Color.White.copy(alpha = 0.08f)),
                )
                Spacer(Modifier.height(12.dp))
                TvDrawerItem(
                    label = "源管理",
                    selected = false,
                    onClick = onManageSources,
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    "菜单键开合抽屉",
                    color = palette.faint,
                    fontSize = 11.sp,
                )
            }
        }
    }
    // 抽屉弹出时焦点落第一项：不抢焦点的话 DPAD 会留在原页面节点上。
    androidx.compose.runtime.LaunchedEffect(open) {
        if (open) runCatching { firstItemFocus.requestFocus() }
    }
}

/** 抽屉单项：整行可聚焦可点击，选中 / 焦点态玻璃填充，焦点环 2dp 主色。 */
@Composable
private fun TvDrawerItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Row(
        Modifier
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            // 选中 / 焦点底色铺满整行（只包文字的胶囊
            // 在宽抽屉里太碎，整行玻璃条才稳）。
            .fillMaxWidth()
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
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (selected || focused) palette.text else palette.muted,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}
