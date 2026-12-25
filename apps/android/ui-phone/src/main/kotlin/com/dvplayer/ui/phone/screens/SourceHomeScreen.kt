package com.dvplayer.ui.phone.screens

import com.dvplayer.core.readableResolution
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshState
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.HomeSection
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import android.os.SystemClock
import com.dvplayer.ui.phone.R
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.PlayRecord
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSkeleton
import com.dvplayer.design.DvSafeTop
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.appearStagger
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.DvOnImage
import com.dvplayer.data.DvRepository
import com.dvplayer.data.SourceHomeSnapshot
import com.dvplayer.data.continueDetailId
import com.dvplayer.data.homePosterFetchWidthPx
import com.dvplayer.data.libraryFallbackArts
import com.dvplayer.data.randomizeHeroOrder
import com.dvplayer.data.usePlexLibraryFallback
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.ui.HeroBackdrop
import com.dvplayer.ui.phone.ui.ambientWashColor
import com.dvplayer.ui.phone.ui.heroFetchWidthPx
import com.dvplayer.ui.phone.ui.rememberAmbientColor
import com.dvplayer.ui.phone.ui.cleanTitle
import com.dvplayer.ui.phone.ui.RemoteImage
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.ui.ScreenHeader
import com.dvplayer.ui.phone.ui.SectionHeader
import com.dvplayer.design.SourceIcon
import com.dvplayer.ui.phone.ui.SourceConfigIcon
import com.dvplayer.ui.phone.ui.WideCard
import com.dvplayer.data.runCatchingNoCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 单个源的首页。
 *
 * 四段：最新入库（hero）→ 继续观看 → 我的媒体（库入口）→ 每个库一行。
 * 分类直接用服务器返回的库名和顺序，不做统一映射。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourceHomeScreen(
    repo: DvRepository,
    sourceId: String,
    homePrefs: HomeLibraryPrefs,
    // 顶部不放返回键了：返回走系统手势 / 返回键，或点「源名 ⌄」弹出的面板里
    // 那一行「返回媒体库列表」。
    onOpenCategory: (String, String) -> Unit,
    onOpenDetail: (String) -> Unit,
    /** 左上角「源名 ▾」点开：由上层弹出整个窗口的切换面板。 */
    onOpenSwitcher: () -> Unit,
    /** 「我的媒体 ›」：打开全部库的斜切拼图卡清单。 */
    onOpenMyMedia: () -> Unit,
    /** 「继续观看 ›」：切到观看记录页。 */
    onOpenWatch: () -> Unit,
    /** 库卡清单模式：隐藏 hero / 继续观看 / 库入口卡。 */
    myMediaMode: Boolean = false,
    onBack: (() -> Unit)? = null,
    /** 清单右上角「管理」。 */
    onManageMedia: () -> Unit = {},
) {
    val p = DvTheme.palette
    // Hero 和桌面一样是一组（跨库挑带图的条目），底部圆点切换 + 定时轮播。
    // 状态按源缓存在页面外面：进详情再返回时不用重新拉一遍。
    val state = rememberSourceHomeState(sourceId)
    // 滚动状态两个画面各用各的：首页与库清单是两段不同画面，过渡期间若共用
    // 一个 LazyListState 会互相污染排版账目，见 SourceHomeState.wallList。
    val listState = if (myMediaMode) state.wallList else state.list
    val heroes = state.heroes
    val heroIndex = state.heroIndex
    val libRows = state.libRows
    val watches = state.watches
    val loaded = state.loaded
    // 每个库前三张海报，用来拼 macOS 那种「三格海报 + 库名」的大卡。
    val libArts = state.libArts
    val libBackdrops = state.libBackdrops

    // 卡片尺寸：宽屏取 core 规格的原始值，窄屏按 core 给出的系数缩小。
    // 规则本身在 core/media/src/layout.rs，这里只做一次换算。
    val windowWidthDp = LocalDvWindow.current.width.value
    val wideWindow = windowWidthDp >= 600f
    val cardScale = if (wideWindow) 1f else 2f / 3f
    val libraryCardWidth = (300f * cardScale).dp
    val libraryCardHeight = (150f * cardScale).dp
    val wideCardWidth = (300f * cardScale).dp
    // 间距同样分两档，取自 core Metrics：桌面 row_span 16 / page_margin 40，
    // 窄屏按设计稿收窄（手机上 16dp 的行距会让一行只剩一张半）。
    val rowSpan = if (wideWindow) 16.dp else 8.dp
    val gutter = if (wideWindow) 40.dp else DvSpace.Gutter
    // 库卡清单一行两张：按窗口宽度二分，卡片比首页那一行小。
    val wallGap = 8.dp
    val wallCardWidth = ((windowWidthDp - DvSpace.Gutter.value * 2 - wallGap.value) / 2f)
        .coerceIn(120f, 300f).dp

    val config = repo.configs.firstOrNull { it.id == sourceId }
    // 服务器返回的全量库；过滤核心的 hidden 分类，顺序 / 别名来自 homePrefs。
    val allLibs = remember(repo.libraries, sourceId) {
        repo.libraryOf(sourceId).filterNot { it.category == "hidden" }
    }
    val resolved = remember(allLibs, homePrefs.revision) {
        homePrefs.resolve(sourceId, allLibs, ::cleanTitle)
    }
    val libs = remember(resolved) { resolved.filterNot { it.hidden }.map { it.library } }
    val libTitles = remember(resolved) { resolved.associate { it.library.id to it.title } }
    val hiddenCount = remember(resolved) { resolved.count { it.hidden } }
    val libIds = remember(libs) { libs.map { it.id } }
    val contentRevision = repo.sourceContentRevision(sourceId)

    // 别名已经是用户起好的名字，不再过一次文件名清洗；只有没别名时才回退到 cleanTitle。
    fun titleOf(lib: MediaLibrary): String = libTitles[lib.id] ?: cleanTitle(lib.title)

    // 自定义源 v2 栏目的「更多」按 moreId / moreTarget 分派（与 macOS
    // customSectionMore 同口径），判定见 [resolveSectionMore]：显式 list / item
    // 优先，缺省走旧的库引用分派；入口显隐和点击共用同一个解析结果。
    fun openSectionMore(target: SectionMoreTarget) {
        when (target) {
            is SectionMoreTarget.Category -> onOpenCategory(target.id, titleOf(target.library))
            is SectionMoreTarget.CategoryTitle -> onOpenCategory(target.id, target.title)
            is SectionMoreTarget.Detail -> onOpenDetail(target.id)
        }
    }

    val sourceConnected = repo.connections[sourceId]?.ok == true
    LaunchedEffect(
        sourceId, libIds, contentRevision, repo.watchedRevision,
        repo.connecting, repo.reconnecting, sourceConnected,
    ) {
        // 门控放宽（对齐桌面端 early refresh）：本源已连上且库列表在手就开拉
        // 首屏，不再等整轮建连（含最慢源）走完；判据见 [sourceHomeGateOpen]。
        if (!sourceHomeGateOpen(
                connecting = repo.connecting,
                sourceReconnecting = sourceId in repo.reconnecting,
                sourceConnected = sourceConnected,
                hasLibraries = libs.isNotEmpty(),
            )
        ) return@LaunchedEffect
        val ids = libIds.toHashSet()
        if (!state.loaded || state.contentRevision != contentRevision || state.loadedLibIds != ids) {
            // 第一次进入、源内容变了，或用户刚改了显示 / 隐藏：按新列表重拉首屏。
            // 只改顺序 / 别名时 id 集合不变，不白跑一遍网络。
            if (!state.loaded) {
                // cache-first 先显：首屏拉取前先显上一次磁盘快照（第二次启动
                // 内容秒出），本 effect 接着后台刷新；网络全失败时快照保留。
                applyCachedHome(repo, state, sourceId, libs)
            }
            val fresh = loadSourceHome(
                repo = repo, state = state, sourceId = sourceId, libs = libs,
                preserveOnFailure = state.loaded,
            )
            if (fresh) {
                state.contentRevision = contentRevision
                state.watchedRevision = repo.watchedRevision
                state.heroUpgraded = false
                persistCachedHome(repo, state, sourceId)
            }
        } else if (state.watchedRevision != repo.watchedRevision) {
            // 详情页标记 / 取消、本地播放完成（进度跨过 95%）后返回：重拉首屏，
            // 让「已看」角标跟上。
            // 失败保留旧数据、revision 不前进，下次返回再试。
            val fresh = loadSourceHome(
                repo = repo, state = state, sourceId = sourceId, libs = libs,
                preserveOnFailure = true,
            )
            if (fresh) {
                state.watchedRevision = repo.watchedRevision
                state.heroUpgraded = false
                persistCachedHome(repo, state, sourceId)
            }
        } else if (!myMediaMode) {
            // 列表 / hero 用缓存，不再请求；继续观看是本地的播放记录，
            // 刚从播放页回来时进度可能变了，顺手刷一次。清单页不渲染继续观看。
            refreshWatches(repo, state, sourceId)
        }
        // 清单页不渲染 hero，不再为它分批拉详情（省网络请求）。
        if (myMediaMode || state.heroUpgraded) return@LaunchedEffect
        upgradeHeroes(repo = repo, state = state, libs = libs, generation = ++state.heroGeneration)
    }

    // 有多个时每 6 秒换一张（桌面版也是自动轮播）。
    // 手动滑动 / 点圆点会 bump heroManualTick，把计时重置——否则刚滑完
    // 可能 0.1 秒后又被自动轮播顶走。
    LaunchedEffect(heroes.size, state.heroManualTick) {
        // 清单页不渲染 hero，轮播空转没有意义。
        if (myMediaMode || heroes.size <= 1) return@LaunchedEffect
        while (true) {
            kotlinx.coroutines.delay(6_000)
            state.heroIndex = (state.heroIndex + 1) % heroes.size
        }
    }

    // 下拉刷新：下拉超过阈值松手，tick +1 触发下面这一段重拉。
    // 用 tick 而不是在 onRefresh 里直接起协程，组合里只负责改状态。
    // consumedTick 记已经处理过的 tick：从详情返回时 LaunchedEffect 会带着同一个
    // tick 重启一次，不记就会每回来一次都自动刷一次。
    val pull = rememberPullToRefreshState()
    LaunchedEffect(state.refreshTick) {
        if (state.refreshTick == state.consumedTick || !state.loaded) {
            return@LaunchedEffect
        }
        state.consumedTick = state.refreshTick
        try {
            // 失败时保留原内容：网络断了不该把首页刷成「这个源里还没有内容」，
            // 也不该用没补过详情的旧行重建 hero。
            val fresh = loadSourceHome(repo, state, sourceId, libs, preserveOnFailure = true)
            if (fresh) {
                // 作废还在跑的首屏 hero 补全：它拿的是刷新前的候选，晚回来会把
                // 刚刷新的 hero 覆盖回旧数据。放在确认有数据之后，失败时就不
                // 会白白作废还没跑完的首屏补全（那一轮还能把 hero 补完）。
                val generation = ++state.heroGeneration
                persistCachedHome(repo, state, sourceId)
                state.heroUpgraded = false
                upgradeHeroes(repo, state, libs, generation)
            }
        } finally {
            state.refreshing = false
        }
    }

    // 媒体首页下部背景纯色部分换详情同口径的氛围
    // wash——色源 = 当前轮播 hero 条目的海报，复用详情 rememberAmbientColor /
    // ambientCache（同一套取色算法、同一张缓存，不另复制一份漂移）。wash 只
    // 接管 hero 下沿往下的纯色区，hero / 继续观看 / 我的媒体 / 库行 / 底部 nav
    // 全部不动。视口高度用 BoxWithConstraints 实量（LocalDvWindow.height 是
    // scaffold 内容高、不是视口，真机调过一轮才抓住）：渐变起点锚在 hero 未滚
    // 时底边——hero 底边只会上移，该区域刷色恒等于 hero 渐隐终点色，交界 C0
    // 连续、任何滚动态零缝；滚动后 tint 区向下展开即 wash。
    // 渐隐终点 / ramp 顶从页面底色改 wash(0.5)
    // 合成色——image→wash 直连、消掉 hero 下沿那条白 band（浅色主题页面底色
    // 近白最明显）；wash 层顶同值，零缝不变量原样成立。空库 / 无图：ambient
    // 为 null → washTint 恒页面底色，wash(0.5) 也恒等于页面底色，等价现态。
    // 浅色主题 wash 走浅档 alpha（ambientWashColor 内 0.19–0.30 压主题底色），
    // 深字坐 wash 上读得住；深色档同详情。
    val washWindow = LocalDvWindow.current
    val washHeroSlot = if (washWindow.width < 600.dp) 392.dp
    else (washWindow.height * 0.58f).coerceIn(360.dp, 560.dp)
    val washHero = if (myMediaMode) null
    else heroes.getOrNull(heroIndex) ?: heroes.firstOrNull()
    val washAmbient = if (myMediaMode) null
    else rememberAmbientColor(repo, washHero?.backdrop ?: washHero?.poster)
    // 轮播换条目 wash 颜色跟着过渡，整页不跳色。
    val washTint by animateColorAsState(
        targetValue = washAmbient ?: DvTheme.palette.background,
        animationSpec = tween(450),
        label = "homeAmbientWash",
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val vpPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val pageWidthPx = constraints.maxWidth
        // 括号必须包住整个除法：否则 coerce 链 binds 到分母上（真机调过一轮）。
        val washRampStart = (with(LocalDensity.current) { washHeroSlot.toPx() } / vpPx)
            .coerceIn(0.35f, 0.75f)
        // ramp 顶 = wash(0.5) 合成色，与 hero 渐隐终点（ProgressiveFadeBackdrop
        // 的 pageColor）同值：hero 底边与 wash 层交界 C0 连续；无 ambient 时
        // 两值都退化为页面底色，兜底不变。
        val washTop = ambientWashColor(p.background, washTint, p.isDark, 0.5f)
        val washBrush = Brush.verticalGradient(
            0f to washTop,
            washRampStart to washTop,
            0.85f to ambientWashColor(p.background, washTint, p.isDark, 0.7f),
            1f to ambientWashColor(p.background, washTint, p.isDark, 1f),
        )
        // 首屏预取：快照 / 新数据先显后，把 hero 与第一行海报提前送进并发取图
        // 通道（单飞去重，与卡片组合共享在途任务、不会重复下载），预热内存缓存，
        // 卡片组合时直接画出。hero 宽与 HeroBackdrop 量的是同一容器宽、第一行
        // 与海报卡 / 拼贴素材同宽，缓存键才能对上。
        val posterDensity = LocalDensity.current.density
        LaunchedEffect(state.loaded, sourceId, pageWidthPx) {
            if (!state.loaded || myMediaMode) return@LaunchedEffect
            val hero = heroes.getOrNull(heroIndex) ?: heroes.firstOrNull()
            repo.prefetchImages(
                listOfNotNull(hero?.backdrop, hero?.poster).filter { it.isNotBlank() },
                heroFetchWidthPx(pageWidthPx),
            )
            val firstRow = libs.firstNotNullOfOrNull { lib ->
                libRows[lib.id]?.takeIf { it.isNotEmpty() }
            }
            repo.prefetchImages(
                firstRow.orEmpty().mapNotNull { it.posterPath?.takeIf(String::isNotBlank) },
                homePosterFetchWidthPx(posterDensity),
            )
        }
        if (!myMediaMode) {
            // 视口锚定的 wash 垫在内容底下：LazyColumn 透明、直接透出来。
            Box(Modifier.matchParentSize().background(washBrush))
        }
        PullToRefreshBox(
        isRefreshing = state.refreshing,
        onRefresh = {
            if (state.loaded && !state.refreshing) {
                // 同步置位：下一帧 PullToRefreshBox 就把指示器停在刷新位，
                // 不会先弹回去再浮出来（effect 跑起来要晚一帧）。
                state.refreshing = true
                state.refreshTick++
            }
        },
        state = pull,
        modifier = Modifier.fillMaxSize(),
        indicator = {
            RefreshIndicator(
                state = pull,
                refreshing = state.refreshing,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = TabReserve),
        ) {
            if (myMediaMode) {
                item {
                    ScreenHeader(
                        title = "我的媒体",
                        onBack = onBack,
                        subtitle = "${libs.size} 个媒体库",
                        modifier = Modifier.padding(
                            start = DvSpace.Gutter, end = DvSpace.Gutter,
                            top = 8.dp, bottom = 4.dp,
                        ),
                    ) {
                        Text(
                            "管理",
                            style = DvType.Caption,
                            color = p.accent,
                            modifier = Modifier
                                .clip(RoundedCornerShape(DvRadius.Capsule))
                                .clickableNoRipple { onManageMedia() }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            if (!myMediaMode) {
            // 顶部大图：和详情页同一套「上半清晰、往下渐模糊」，标题压在图的下沿。
            item {
                val hero = heroes.getOrNull(heroIndex) ?: heroes.firstOrNull()
                // 手机图区 392dp；平板按宽度折算，避免 720dp 宽时一张 16:9 图
                // 被拉成一条、或者 4:3 屏上 hero 占掉半屏。
                val window = LocalDvWindow.current
                // 规则在 core/media/src/layout.rs：宽屏 = 视口 58% 夹 360–560。
                val heroHeight = if (window.width < 600.dp) {
                    392.dp
                } else {
                    (window.height * 0.58f).coerceIn(360.dp, 560.dp)
                }
                // 源里没有带图的条目（本地目录常见）时别留一整屏空白：只留一条
                // 放返回键和源名的窄栏，下面的列表整体上移。首屏数据回来前先按
                // 正常高度铺骨架，免得一进来只有一条细缝。
                val heroPresent = hero != null || !loaded
                // 首屏数据回来前后 hero 会从骨架高度收到 96dp（没有带图条目时），
                // 直接跳会像页面塌了一下；过渡一下。
                val heroSlotHeight by animateDpAsState(
                    targetValue = if (heroPresent) heroHeight else 96.dp,
                    animationSpec = tween(220),
                    label = "heroSlotHeight",
                )
                // 视差进度：hero 是列表第一项，它被滚走多少 / 自身高度。
                // derivedStateOf 只在这个值变化时才触发重组，滚下面的列表不重算。
                val density = LocalDensity.current.density
                val heroProgress by remember(listState) {
                    derivedStateOf {
                        heroScrollProgress(
                            firstVisibleIndex = listState.firstVisibleItemIndex,
                            scrollOffsetPx = listState.firstVisibleItemScrollOffset,
                            heroHeightPx = heroSlotHeight.value * density,
                        )
                    }
                }
                // Ken Burns：每换一张图，从 1.0 在 6.5 秒里慢慢推到 1.045。只给 hero，
                // 列表不动——低端机上整屏缩放会掉帧。换图时归位，所以看不到回弹。
                val kenBurns = remember { Animatable(1f) }
                LaunchedEffect(hero?.id) {
                    kenBurns.snapTo(1f)
                    kenBurns.animateTo(1.045f, tween(6_500, easing = LinearEasing))
                }
                // 渐隐几何：0.46 起、smoothstep 到底；图区 392dp。文案块为图内
                // overlay（块底贴齐图底、标题落渐隐起点下方），圆点坐图下 wash。
                // 轮播控件 = 图区 + 文案块整体：横向拖拽切图、整块点进详情都挂在
                // 这一层（文案区滑动 / 点击也响应）。竖向不拦截，LazyColumn 照常滚。
                // 零缝不变量不动。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (heroPresent && heroes.size > 1) {
                                Modifier.pointerInput(heroes.size) {
                                    var dragged = 0f
                                    detectHorizontalDragGestures(
                                        onDragStart = { dragged = 0f },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            dragged += dragAmount
                                        },
                                        onDragEnd = {
                                            val threshold = size.width * 0.12f
                                            val count = heroes.size
                                            if (count > 1) {
                                                when {
                                                    dragged <= -threshold -> {
                                                        state.heroIndex = (state.heroIndex + 1) % count
                                                        state.heroManualTick++
                                                    }
                                                    dragged >= threshold -> {
                                                        state.heroIndex =
                                                            (state.heroIndex - 1 + count) % count
                                                        state.heroManualTick++
                                                    }
                                                }
                                            }
                                            dragged = 0f
                                        },
                                        onDragCancel = { dragged = 0f },
                                    )
                                }
                            } else {
                                Modifier
                            },
                        )
                        .then(
                            if (hero != null) {
                                Modifier.clickableNoRipple { onOpenDetail(hero.id) }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(heroSlotHeight)
                        .clipToBounds(),
                ) {
                    if (!loaded && hero == null) {
                        // 首屏还没拉到数据：先铺一块呼吸的骨架，避免「黑一下再蹦出来」。
                        DvSkeleton(Modifier.fillMaxSize(), corner = 0.dp)
                    } else {
                        Crossfade(
                            targetState = heroIndex,
                            animationSpec = tween(650),
                            label = "heroCrossfade",
                        ) { index ->
                            val shown = heroes.getOrNull(index)
                            // hero 渐隐终点收进 wash(0.5) 合成色
                            // （image→wash 直连、消白 band），与 wash 层顶同口径
                            // 同值——静止态交界 C0 连续零缝。按 shown 条目各取各
                            // 的氛围色（Crossfade 期间旧 hero 保持自己的终点色）。
                            val shownAmbient =
                                rememberAmbientColor(repo, shown?.backdrop ?: shown?.poster)
                            HeroBackdrop(
                                path = shown?.backdrop ?: shown?.poster,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        scaleX = kenBurns.value
                                        scaleY = kenBurns.value
                                        // 视差：列表滚 1px，背景只跟着上移 0.55px，
                                        // 剩下的位移由后面的内容盖上来（桌面版同款）。
                                        translationY = heroProgress * heroSlotHeight.value *
                                            density * 0.55f
                                    },
                                // 和详情页同一套：上半清晰，下半渐变模糊 + 渐隐
                                // 进 wash 合成色，标题压在柔软的画面上、和下面的
                                // 列表连成一片。
                                // 渐隐几何：0.46 起、smoothstep 到底。零缝不变。
                                progressiveFade = true,
                                progressiveFadeStart = 0.46f,
                                ambient = shownAmbient,
                            )
                        }
                    }



                    // 左右圆形切换箭头：和 macOS / Windows 一致的元素。
                    // 手机上主要靠左右滑动；箭头在窄屏会压住文字，所以只在大屏 /
                    // 平板显示（compact=false），交互与桌面一致：点一下切一张。
                    if (heroes.size > 1 && !window.compact) {
                        val arrowBg = if (DvTheme.palette.isDark) {
                            Color.Black.copy(alpha = 0.40f)
                        } else {
                            Color.White.copy(alpha = 0.62f)
                        }
                        val arrowFg = if (DvTheme.palette.isDark) DvOnImage.Primary
                        else DvTheme.palette.text
                        HeroArrow(Alignment.CenterStart, arrowBg, arrowFg) {
                            state.heroIndex = (state.heroIndex - 1 + heroes.size) % heroes.size
                            state.heroManualTick++
                        }
                        HeroArrow(Alignment.CenterEnd, arrowBg, arrowFg) {
                            state.heroIndex = (state.heroIndex + 1) % heroes.size
                            state.heroManualTick++
                        }
                    }

                    // 没有带图条目时 hero 只剩一条 96dp 的窄栏（本地目录常见）。
                    // 此时底下不是剧照，而是页面底色：返回键和白字都要换成普通页
                    // 的样式，否则白字压在浅色底上几乎看不见。
                    val onImage = hero != null
                    // 左上角只有一枚「媒体库图标 + 源名 ⌄」胶囊，点开从底部弹出媒体库
                    // 列表，既能直接切到别的源，也能回媒体库列表——所以顶部不再放
                    // 单独的返回键（系统返回手势 / 返回键仍然能回媒体库列表）。
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            // 沉浸式下状态栏 inset 是 0，靠刘海安全边把它压到镜头下面。
                            .padding(start = 16.dp, top = 10.dp + DvSafeTop)
                            .height(40.dp)
                            .clip(RoundedCornerShape(DvRadius.Capsule))
                            .background(
                                if (onImage) Color.Black.copy(alpha = 0.40f) else p.surface,
                            )
                            .border(
                                1.dp,
                                if (onImage) Color.White.copy(alpha = 0.18f) else p.divider,
                                RoundedCornerShape(DvRadius.Capsule),
                            )
                            .clickableNoRipple(onOpenSwitcher)
                            .padding(start = 7.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 源的种类图标（飞牛牛头 / Emby 绿三角 …），自定义源优先用清单内嵌图标。
                        val sourceIconModifier = Modifier
                            // 图标本身是圆角方块，这里再裁一次圆，让它在胶囊里像枚徽章。
                            .clip(RoundedCornerShape(percent = 30))
                        if (config != null) {
                            SourceConfigIcon(config, 28.dp, sourceIconModifier)
                        } else {
                            SourceIcon("local", 28.dp, sourceIconModifier)
                        }
                        Text(
                            config?.name ?: sourceId,
                            fontSize = DvType.SectionTitle.fontSize,
                            fontWeight = FontWeight.SemiBold,
                            color = if (onImage) Color.White else p.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(start = 9.dp)
                                // 源名太长时别把胶囊撑满整行，留出右边下拉箭头的位置。
                                .widthIn(max = 200.dp),
                        )
                        DvGlyph(
                            glyph = DvGlyph.ChevronDown,
                            tint = if (onImage) DvOnImage.Icon else p.text,
                            sizeDp = 13,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }

                if (hero != null) {
                    // 文字颜色跟着主题走：标题带坐渐隐起点下方一点的可见图区，
                    // 墨色每主题固定。
                    val p = DvTheme.palette
                    // 文案块为图内 overlay：块底贴齐图底，标题落渐隐起点下方、
                    // 坐渐隐前段图色残高；圆点在图下 wash 上。墨色每主题固定：
                    // 浅色近黑系 p.text / p.subtle（wash 上 14.5 / 7.7:1），
                    // 深色白系 Primary / Secondary（11.9 / 7.2:1）。chips 随主题
                    // 配浅 / 深胶囊。
                    val onHero = if (p.isDark) DvOnImage.Primary else p.text
                    val onHeroSub = if (p.isDark) DvOnImage.Secondary else p.subtle
                    // 玻璃小胶囊：半透明底 + 一圈发丝边。实心 0.22 的白是一块
                    // 灰方块，压在剧照上很硬；描边才让它像一片玻璃片。
                    val chipBg =
                        if (p.isDark) Color.White.copy(alpha = 0.13f) else Color.White.copy(alpha = 0.62f)
                    val chipLine =
                        if (p.isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.05f)
                    // 版式：左下角大号中文标题 + 英文原名 + 元信息 +
                    // 两行简介 + 评分徽章。手机屏幕窄，字号按宽度折算而不是
                    // 照搬桌面像素，但层级和桌面一致。
                    // 字号按 ui-ux-pro-max 规范收进 26-28sp 档（原 30）。
                    val titleSize = if (window.compact) 28.sp else 40.sp
                    Column(
                        modifier = Modifier
                            // 文案块为图内 overlay：块底贴齐图底（bottom=0），标题
                            // 自然落在渐隐起点（0.46H）附近、坐渐隐前段图色残高；
                            // 圆点在图下 wash 上。轮播总高 ≈392dp + 圆点，列表卡
                            // 可见。块高随简介行数微变、底对齐不溢出（clipToBounds）。
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .clickableNoRipple { onOpenDetail(hero.id) }
                            .padding(
                                start = 24.dp,
                                end = 24.dp,
                                bottom = 0.dp,
                            ),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        Text(
                            hero.title,
                            fontSize = titleSize,
                            lineHeight = (titleSize.value * 1.16f).sp,
                            fontWeight = FontWeight.Bold,
                            color = onHero,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Start,
                        )
                        // 效果层撤净后对比度纯靠色 / 字号（见 onHero 注）。

                        hero.originalTitle
                            ?.takeIf { it.isNotBlank() && !it.equals(hero.title, ignoreCase = true) }
                            ?.let { original ->
                                Text(
                                    original.uppercase(),
                                    // 原名归副档：12.5sp + 副色（规范 12-13sp）。
                                    fontSize = DvType.Caption.fontSize,
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 1.sp,
                                    color = onHeroSub,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }

                        if (hero.meta.isNotBlank()) {
                            Text(
                                hero.meta,
                                fontSize = DvType.Caption.fontSize,
                                color = onHeroSub,
                                maxLines = 1,
                                textAlign = TextAlign.Start,
                                modifier = Modifier.padding(top = 7.dp),
                            )
                        }

                        hero.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                            Text(
                                overview,
                                // 简介正文档：15sp / 行高 1.5（规范）。
                                fontSize = DvType.Body.fontSize,
                                lineHeight = 22.5.sp,
                                color = onHeroSub,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Start,
                                modifier = Modifier.padding(top = 7.dp),
                            )
                        }

                        if (hero.chips.isNotEmpty() || hero.rating > 0) {
                            Row(
                                modifier = Modifier.padding(top = 9.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (hero.rating > 0) {
                                    // 评分徽章：和桌面同一颗星 + 数值的胶囊，
                                    // 星与数字同色（白）、11.5，与 mac / Windows 一致。
                                    Text(
                                        "★ %.1f".format(hero.rating),
                                        fontSize = DvType.Micro.fontSize,
                                        fontWeight = FontWeight.SemiBold,
                                        color = onHero,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(DvRadius.Capsule))
                                            .background(chipBg)
                                            .border(1.dp, chipLine, RoundedCornerShape(DvRadius.Capsule))
                                            .padding(horizontal = 9.dp, vertical = 3.dp),
                                    )
                                }
                                hero.chips.take(3).forEach { text ->
                                    val chipShape = RoundedCornerShape(DvRadius.Badge)
                                    Text(
                                        text,
                                        fontSize = DvType.Caption.fontSize,
                                        color = onHero,
                                        modifier = Modifier
                                            .clip(chipShape)
                                            .background(chipBg)
                                            .border(1.dp, chipLine, chipShape)
                                            .padding(horizontal = 9.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        // 播放 / 详情两钮移除；进详情
                        // 入口 = 整块 clickable（外层轮播 Column 挂横拖 + 点击）。
                    }
                }
                }
                if (heroes.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        heroes.indices.forEach { index ->
                            val active = index == heroIndex
                            val dotWidth by animateDpAsState(
                                targetValue = if (active) 16.dp else 6.dp,
                                label = "heroDot",
                            )
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clickableNoRipple {
                                        state.heroIndex = index
                                        state.heroManualTick++
                                    }
                                    // 视觉上只有 6dp，可点区撑到 48dp。
                                    .minimumInteractiveComponentSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(dotWidth)
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(DvRadius.Capsule))
                                        .background(
                                            (if (DvTheme.palette.isDark) Color.White else DvTheme.palette.text)
                                                .copy(alpha = if (active) 0.92f else 0.30f),
                                        ),
                                )
                            }
                        }
                    }
                }
                }
            }
            }

            if (!loaded) {
                // 首屏数据（继续观看 / 我的媒体 / 每库第一行）要按库逐个请求，
                // 慢的时候会空好几秒：先按真实版式铺骨架，数据回来位置不跳。
                // 清单页铺清单自己的骨架，不是首页版式——否则短暂版式错位。
                if (myMediaMode) {
                    item { MyMediaWallSkeleton(wallCardWidth, wallGap) }
                } else {
                    item { HomeSkeleton(libs, gutter, rowSpan) }
                }
            } else {
                if (!myMediaMode && watches.isNotEmpty()) {
                    item {
                        SectionHeader(
                            "继续观看",
                            // 计数文案和 mac `SectionTitle` / Windows `ContinueCount`
                            // 同一串：「全部 N 个」，非空就有。
                            trailing = "全部 ${watches.size} 个",
                            onTrailing = onOpenWatch,
                            modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
                        )
                    }
                    item {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = gutter),
                            horizontalArrangement = Arrangement.spacedBy(rowSpan),
                        ) {
                            itemsIndexed(watches, key = { _, it -> it.itemId }) { index, record ->
                                WideCard(
                                    record = record,
                                    width = wideCardWidth,
                                    modifier = Modifier.appearStagger(index, maxIndex = 4),
                                    // 和桌面一致：单集记录取它所在的季 / 剧进详情
                                    // （详情上溯整部剧后按播放记录选中当集）。直接带单集
                                    // id 会让只认剧 id 的自定义源报「剧集 ID 无效」。
                                    onClick = { onOpenDetail(record.continueDetailId()) },
                                )
                            }
                        }
                    }
                }

                if (!myMediaMode && allLibs.isNotEmpty()) {
                    item {
                        SectionHeader(
                            "我的媒体",
                            // 计数和 mac / Windows 同一口径：全量库数（含隐藏），
                            // 不带单位；箭头由 SectionHeader 统一画（UI-DESIGN §6.3）。
                            trailing = "${allLibs.size}",
                            onTrailing = onOpenMyMedia,
                            modifier = Modifier.padding(top = 15.dp, bottom = 8.dp),
                        )
                    }
                    if (libs.isNotEmpty()) {
                        item {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = gutter),
                                horizontalArrangement = Arrangement.spacedBy(rowSpan),
                            ) {
                                items(libs, key = { it.id }) { lib ->
                                    LibraryCard(
                                        repo = repo,
                                        library = lib,
                                        cardWidth = libraryCardWidth,
                                        cardHeight = libraryCardHeight,
                                        posters = libArts[lib.id].orEmpty(),
                                        backdrops = libBackdrops[lib.id].orEmpty(),
                                        // 别名要传进封面生成链路：拼图卡上烙的库名
                                        // 和卡片下方的文字层必须是同一个名字。
                                        displayTitle = titleOf(lib),
                                        onArtworkLoaded = { loadedPosters, loadedBackdrops ->
                                            if (loadedPosters.isNotEmpty() && state.libArts[lib.id].isNullOrEmpty()) {
                                                state.libArts = state.libArts + (lib.id to loadedPosters)
                                            }
                                            if (loadedBackdrops.isNotEmpty() && state.libBackdrops[lib.id].isNullOrEmpty()) {
                                                state.libBackdrops = state.libBackdrops + (lib.id to loadedBackdrops)
                                            }
                                        },
                                        onClick = { onOpenCategory(lib.id, titleOf(lib)) },
                                    )
                                }
                            }
                        }
                    } else if (hiddenCount > 0) {
                        // 全隐藏时不能把栏目一起藏掉：那样入口没了，用户再也恢复不了。
                        item { AllLibrariesHidden(hiddenCount, onOpenMyMedia) }
                    }
                }

                if (myMediaMode) {
                    if (libs.isEmpty() && hiddenCount > 0) {
                        item { AllLibrariesHidden(hiddenCount, onManageMedia) }
                    }
                    if (libs.isEmpty() && hiddenCount == 0) {
                        item {
                            Box(Modifier.fillMaxWidth().padding(32.dp),
                                contentAlignment = Alignment.Center) {
                                Text("这个源还没有媒体库", style = DvType.Caption, color = p.faint)
                            }
                        }
                    }
                    libs.chunked(2).forEach { pair ->
                        item(key = "my-media-row-${pair.first().id}") {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = DvSpace.Gutter, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(wallGap),
                            ) {
                                pair.forEach { lib ->
                                    LibraryCard(
                                        repo = repo,
                                        library = lib,
                                        cardWidth = wallCardWidth,
                                        cardHeight = wallCardWidth * 0.5f,
                                        posters = libArts[lib.id].orEmpty(),
                                        backdrops = libBackdrops[lib.id].orEmpty(),
                                        displayTitle = titleOf(lib),
                                        onArtworkLoaded = { loadedPosters, loadedBackdrops ->
                                            if (loadedPosters.isNotEmpty() && state.libArts[lib.id].isNullOrEmpty()) {
                                                state.libArts = state.libArts + (lib.id to loadedPosters)
                                            }
                                            if (loadedBackdrops.isNotEmpty() && state.libBackdrops[lib.id].isNullOrEmpty()) {
                                                state.libBackdrops = state.libBackdrops + (lib.id to loadedBackdrops)
                                            }
                                        },
                                        onClick = { onOpenCategory(lib.id, titleOf(lib)) },
                                    )
                                }
                                if (pair.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                } else if (state.customHomeLoaded) {
                    // 自定义源 v2 结构化首页：栏目直接按 HomeSection 渲染，
                    // 不伪造成 MediaLibrary——栏目 id 是核心编码的结构化标识，
                    // 不是媒体库 id，不能走库行的缓存 / 计数 / 别名管线。
                    state.customSections.forEach { section ->
                        val row = libRows[section.id].orEmpty()
                        if (row.isEmpty()) return@forEach
                        // 入口显隐和点击用同一个解析结果：解析不到目标就不画
                        // 「更多」，避免点上去没反应的死按钮。
                        val more = resolveSectionMore(
                            section.moreId, allLibs, libs, section.moreTarget, section.title,
                        )

                        item(key = "section-header-${section.id}") {
                            SectionHeader(
                                section.title,
                                trailing = section.itemCount?.takeIf { it >= 0 }?.toString()
                                    ?: more?.let { "更多" },
                                onTrailing = if (more != null) { { openSectionMore(more) } } else null,
                                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                            )
                        }
                        item(key = "section-row-${section.id}") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = gutter),
                                horizontalArrangement = Arrangement.spacedBy(rowSpan),
                            ) {
                                itemsIndexed(row, key = { _, it -> it.id }) { index, item ->
                                    PosterCard(
                                        item = item,
                                        onClick = { onOpenDetail(item.id) },
                                        modifier = Modifier.appearStagger(index),
                                        showsWatchedBadge = true,
                                    )
                                }
                            }
                        }
                    }
                } else {
                    // 每个库一行（参考图里的「影视 2416」）：不再放一条笼统的「最近添加」。
                    // 箭头由 SectionHeader 统一画（UI-DESIGN §6.3），文案里不再拼 ›。
                    libs.forEach { lib ->
                        val row = libRows[lib.id].orEmpty()
                        if (row.isEmpty()) return@forEach
                        val title = titleOf(lib)

                        item(key = "lib-header-${lib.id}") {
                            SectionHeader(
                                title,
                                trailing = lib.itemCount?.takeIf { it >= 0 }?.toString() ?: "更多",
                                onTrailing = { onOpenCategory(lib.id, title) },
                                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                            )
                        }
                        item(key = "lib-row-${lib.id}") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = gutter),
                                horizontalArrangement = Arrangement.spacedBy(rowSpan),
                            ) {
                                itemsIndexed(row, key = { _, it -> it.id }) { index, item ->
                                    PosterCard(
                                        item = item,
                                        onClick = { onOpenDetail(item.id) },
                                        modifier = Modifier.appearStagger(index),
                                        // 首页每库行开「已看」角标（仅两处之一）。
                                        showsWatchedBadge = true,
                                    )
                                }
                            }
                        }
                    }
                }

                // 「这个源里还没有内容」只在真的任何一行都没有内容时出现：
                // 本地源常常没有带图的条目（heroes 为空），但列表里是有东西的。
                // 全部隐藏是另一回事，上面已经有恢复入口。
                // 自定义源 home 成功返回空 feed 也是「还没有内容」，不回退成错误。
                val homeRowSourceEmpty = if (state.customHomeLoaded) {
                    state.customSections.isEmpty() || libRows.values.all { it.isEmpty() }
                } else {
                    libs.isNotEmpty() && libRows.values.all { it.isEmpty() }
                }
                if (!myMediaMode && watches.isEmpty() && homeRowSourceEmpty) {
                    item {
                        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                            Text("这个源里还没有内容", style = DvType.Caption, color = p.faint)
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(8.dp)) }
        }
        }
    }
}

/**
 * 自定义源 v2 栏目「更多」的分派判定（纯函数，供单测直接驱动）。
 *
 * 与 macOS `customSectionMore` 同口径：
 * - 空 moreId → null（不显示入口）；
 * - 显式 moreTarget = "list" → 进网格：命中同源真实库按老口径（首页可见才进，
 *   隐藏库仍不给入口）；没命中任何真实库也进网格，标题用栏目名
 *   （[SectionMoreTarget.CategoryTitle]）；
 * - 显式 moreTarget = "item" → [SectionMoreTarget.Detail]（按条目进详情）；
 *   更目标撞上已隐藏的真实库仍不给入口；
 * - 缺省 / 未知 moreTarget → 旧分派：命中同源真实库且首页可见 → Category，
 *   隐藏 → null，不命中任何同源真实库 → Detail。
 *
 * 只按明确的库引用分派，[allLibs] 是同源真实库全量、[visibleLibs] 是首页可见子集；
 * 不靠更目标是否出现在当前展示的栏目列表里猜类型。
 */
internal sealed interface SectionMoreTarget {
    data class Category(val id: String, val library: MediaLibrary) : SectionMoreTarget
    /** 显式 list 但 moreId 不是枚举出的真实库：按栏目名进网格。 */
    data class CategoryTitle(val id: String, val title: String) : SectionMoreTarget
    data class Detail(val id: String) : SectionMoreTarget
}

internal fun resolveSectionMore(
    moreId: String?,
    allLibs: List<MediaLibrary>,
    visibleLibs: List<MediaLibrary>,
    moreTarget: String? = null,
    sectionTitle: String = "",
): SectionMoreTarget? {
    if (moreId.isNullOrBlank()) return null
    val realLib = allLibs.firstOrNull { it.id == moreId }
    val visibleLib = visibleLibs.firstOrNull { it.id == moreId }
    when (moreTarget) {
        "list" -> {
            if (realLib != null) {
                // 真实库：首页可见才给入口，隐藏库不能因 feed 出现而绕过隐藏。
                return visibleLib?.let { SectionMoreTarget.Category(moreId, it) }
            }
            // 不是枚举出的真实库：显式 list 也进网格，标题用栏目名。
            return SectionMoreTarget.CategoryTitle(moreId, cleanTitle(sectionTitle))
        }
        "item" -> {
            // 显式按条目进详情；撞上已隐藏的真实库仍不给入口。
            if (realLib != null && visibleLib == null) return null
            return SectionMoreTarget.Detail(moreId)
        }
        else -> {
            // 缺省 / 未知值：旧分派口径。
            if (realLib == null) return SectionMoreTarget.Detail(moreId)
            return visibleLib?.let { SectionMoreTarget.Category(moreId, it) }
        }
    }
}

/**
 * Hero 左右圆形切换箭头：40dp 玻璃圆钮，和桌面版同尺寸。
 * 只在非 compact（平板 / 折叠展开）显示，窄屏留给左右滑。
 */
@Composable
private fun BoxScope.HeroArrow(
    align: Alignment,
    background: Color,
    foreground: Color,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .align(align)
            .padding(horizontal = 12.dp)
            .size(40.dp)
            .clip(CircleShape)
            .background(background)
            .border(1.dp, Color.White.copy(alpha = 0.18f), CircleShape)
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        DvGlyph(
            // 设计系统里没有 ChevronLeft：`Back` 就是同一条左尖折线。
            glyph = if (align == Alignment.CenterStart) DvGlyph.Back else DvGlyph.ChevronRight,
            tint = foreground,
            sizeDp = 18,
        )
    }
}

@Composable
private fun LibraryCard(
    repo: DvRepository,
    library: MediaLibrary,
    cardWidth: Dp = 300.dp,
    cardHeight: Dp = 150.dp,
    posters: List<String>,
    backdrops: List<String>,
    /** 本机显示名（别名或清洗过的原名）；null = 用服务器原名。 */
    displayTitle: String? = null,
    onArtworkLoaded: ((List<String>, List<String>) -> Unit)? = null,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    // 自定义源结构化首页可能没有给每个真实媒体库配对应栏目；卡片本身可见且
    // 缺封面时按需拉一页（最多 6 条），补齐拼贴图而不增加首屏全量请求。
    LaunchedEffect(library.id, library.posterPath, posters.isEmpty(), backdrops.isEmpty()) {
        if (onArtworkLoaded != null &&
            library.posterPath.isNullOrBlank() &&
            posters.isEmpty() &&
            backdrops.isEmpty()
        ) {
            val page = runCatchingNoCancellation {
                repo.items(library.id, page = 1, pageSize = 6)
            }.getOrNull()
            if (page != null && page.items.isNotEmpty()) {
                val loadedPosters = posterArtsOf(page.items)
                val loadedBackdrops = backdropArtsOf(page.items)
                if (loadedPosters.isNotEmpty() || loadedBackdrops.isNotEmpty()) {
                    onArtworkLoaded(loadedPosters, loadedBackdrops)
                }
            }
        }
    }
    // 别名必须进封面生成链路：LibraryCollage 会把标题烙进拼图图里，
    // 不传的话图片里是旧库名、文字层是新别名，自相矛盾。
    val request = repo.libraryCoverKey(
        library, posters, backdrops, displayTitle,
    )
    var cover by remember(request) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(request) {
        cover = request?.let { repo.libraryCover(it) }
    }
    // Plex 没有可用的库封面；关闭海报墙后统一用品牌回退图，库名画在下面。
    // 判据与 macOS / Windows 一致：只看「拼贴未启用」。不能用「封面 key 为空」——
    // connecting / reconnecting / 源未就绪时 key 也为空，拼贴开着也会闪过回退图。
    val sourceKind = repo.configs.firstOrNull { it.id == library.sourceId }?.kind
    val plexFallback = usePlexLibraryFallback(
        repo.libraryCollagePrefs[library.sourceId].enabled, sourceKind,
    )
    Column(
        modifier = Modifier
            .width(cardWidth)
            .semantics(mergeDescendants = true) {
                contentDescription = displayTitle?.takeIf { it.isNotBlank() } ?: library.title
            }
            .clickableNoRipple(onClick),
    ) {
        Box(
            modifier = Modifier
                // 2:1；宽高由 core 的 Metrics 换算（窄屏 2/3）。
                .fillMaxWidth()
                .height(cardHeight)
                .clip(RoundedCornerShape(DvRadius.Poster)),
        ) {
            val generated = cover
            if (generated != null) {
                Image(
                    bitmap = generated.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else if (plexFallback) {
                Image(
                    painter = painterResource(R.drawable.plex_library_fallback),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else if (!library.posterPath.isNullOrBlank()) {
                RemoteImage(library.posterPath, Modifier.fillMaxSize())
            } else Row(modifier = Modifier.fillMaxSize()) {
                // 三格回退：海报不足用 backdrop 补位（拆两列前的混排口径）。
                val arts = libraryFallbackArts(posters, backdrops)
                if (arts.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxSize().background(
                            Brush.linearGradient(
                                listOf(p.accent.copy(alpha = 0.20f), p.surfaceAlt),
                            ),
                        ),
                    )
                } else {
                    arts.forEach { art ->
                        RemoteImage(art, Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
        }

        // 图上不再写库名；合集封面自身带标题，只有没生成合集时在下面补小标题。
        // 别名优先（与 semantics、封面生成链路同一个名字）。
        // alpha=0 也保留高度，生成封面后卡片高度不跳。
        Text(
            displayTitle?.takeIf { it.isNotBlank() } ?: cleanTitle(library.title),
            fontSize = DvType.Caption.fontSize,
            lineHeight = 16.sp,
            color = p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .padding(start = 2.dp, top = 7.dp, end = 2.dp)
                .alpha(if (cover == null) 1f else 0f),
        )
    }
}

/**
 * 「我的媒体」全部被隐藏时的占位卡。
 *
 * 栏目头保留（否则连「管理」入口都没了），条位换成这张可点的提示。
 */
@Composable
private fun AllLibrariesHidden(hidden: Int, onClick: () -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DvSpace.Gutter)
            .clip(RoundedCornerShape(DvRadius.Card))
            .background(p.surface)
            .border(1.dp, p.divider, RoundedCornerShape(DvRadius.Card))
            .clickableNoRipple(onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "媒体库已全部隐藏",
                fontSize = DvType.Body.fontSize,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
            )
            Text(
                "$hidden 个媒体库不在首页显示",
                style = DvType.Micro,
                color = p.muted,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        Text("管理", style = DvType.Caption, color = p.accent)
        DvGlyph(
            DvGlyph.ChevronRight,
            tint = p.accent,
            sizeDp = 12,
            modifier = Modifier.padding(start = 2.dp),
        )
    }
}

/**
 * 库卡清单的骨架：一行两张 2:1 卡，和清单版式一致。
 *
 * 清单页不渲染 hero / 继续观看，不能铺首页那套 [HomeSkeleton]，
 * 否则数据回来前会先闪一屏对不上的版式。
 */
@Composable
private fun MyMediaWallSkeleton(cardWidth: Dp, gap: Dp) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        repeat(3) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = DvSpace.Gutter, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                repeat(2) {
                    DvSkeleton(
                        Modifier
                            .width(cardWidth)
                            .aspectRatio(2f),
                        corner = 12.dp,
                    )
                }
            }
        }
    }
}

/**
 * 源首页首屏骨架：继续观看 / 我的媒体 / 每个库一行，尺寸和真实卡片一致。
 *
 * [libs] 是连接源时已经拿到的，用来决定铺几行；还没拿到就铺一行泛型。
 * 每块都用 [DvSkeleton]（呼吸明暗），数据回来时排版不跳。
 */
@Composable
private fun HomeSkeleton(libs: List<MediaLibrary>, gutter: Dp, rowSpan: Dp) {
    Column(Modifier.fillMaxWidth()) {
        // 继续观看：16:9 大卡，和 WideCard 同宽。
        SkeletonSectionTitle(Modifier.padding(top = 14.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = gutter),
            horizontalArrangement = Arrangement.spacedBy(rowSpan),
        ) {
            repeat(2) { SkeletonWideCard() }
        }

        // 我的媒体：和 LibraryCard 同尺寸（300×150）。
        SkeletonSectionTitle(Modifier.padding(top = 15.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = gutter),
            horizontalArrangement = Arrangement.spacedBy(rowSpan),
        ) {
            repeat(2) {
                DvSkeleton(
                    Modifier
                        .width(300.dp)
                        .height(150.dp),
                    corner = 12.dp,
                )
            }
        }

        // 每库一行：有些源库很多，骨架只铺前两行，剩下的等数据回来再出。
        val rows = libs.size.coerceIn(1, 2)
        repeat(rows) {
            SkeletonSectionTitle(Modifier.padding(top = 16.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = gutter),
                horizontalArrangement = Arrangement.spacedBy(rowSpan),
            ) {
                repeat(5) { SkeletonPoster() }
            }
        }
    }
}

@Composable
private fun SkeletonSectionTitle(modifier: Modifier = Modifier) {
    Box(
        modifier
            .padding(horizontal = DvSpace.Gutter)
            .padding(bottom = 8.dp),
    ) {
        DvSkeleton(
            Modifier
                .width(84.dp)
                .height(15.dp),
            corner = 5.dp,
        )
    }
}

@Composable
private fun SkeletonWideCard() {
    Column(Modifier.width(200.dp)) {
        DvSkeleton(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f),
            corner = 10.dp,
        )
        DvSkeleton(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth(0.7f)
                .height(10.dp),
            corner = 4.dp,
        )
    }
}

@Composable
private fun SkeletonPoster() {
    Column(Modifier.width(104.dp)) {
        DvSkeleton(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f),
            corner = DvRadius.Poster,
        )
        DvSkeleton(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth(0.72f)
                .height(10.dp),
            corner = 4.dp,
        )
    }
}

/**
 * hero 被滚走的比例（0 = 完整可见，1 = 完全滚出）。
 *
 * 纯函数：不碰 Compose 状态，方便单测。列表滚过第一项之后一律按 1 算。
 */
internal fun heroScrollProgress(
    firstVisibleIndex: Int,
    scrollOffsetPx: Int,
    heroHeightPx: Float,
): Float {
    if (firstVisibleIndex > 0) return 1f
    if (heroHeightPx <= 0f) return 1f
    return (scrollOffsetPx / heroHeightPx).coerceIn(0f, 1f)
}

/**
 * 首页 hero 的一张卡（对应桌面的 `HeroItem`）。
 *
 * 列表项常常没有横版图和动态范围，这里在详情回来之后补全，
 * 所以 meta / chips 在这里就拼好，UI 只负责显示。
 *
 * 开 `internal`：[SourceHomeState] 的类型参数要跟着一起开（单测口径）。
 */
internal data class HeroCard(
    val id: String,
    val title: String,
    val meta: String,
    val chips: List<String>,
    val overview: String?,
    val backdrop: String?,
    val poster: String?,
    val rating: Double,
    /** 原名（英文 / 韩文）：参考图版式里作为中文标题下面的副标题。 */
    val originalTitle: String? = null,
    /** 条目类型（movie / series / episode…）：主按钮决定「起播」还是「进详情选集」。 */
    val kind: String = "",
    /** 未看完的观看记录：有就出「继续观看 · 第 N 集」，和 mac / Windows 一条规则。 */
    val resume: PlayRecord? = null,
)

private fun heroOf(item: MediaItem, d: MediaDetail? = null): HeroCard {
    val rating = (d?.rating ?: item.rating) ?: 0.0
    val year = (d?.releaseDate ?: item.releaseDate)?.take(4)?.takeIf { it.length == 4 }
    val kind = when ((d?.kind ?: item.kind).lowercase()) {
        "movie" -> "电影"
        "tv", "series", "episode" -> "剧集"
        "collection" -> "合集"
        "channel" -> "频道"
        "programme" -> "节目"
        "video" -> "视频"
        else -> ""
    }
    val episodes = d?.episodeCount ?: item.episodeCount
        ?: d?.localEpisodeCount ?: item.localEpisodeCount
    // 评分不进这一行：hero 上有独立的星级徽章（和 macOS / Windows 一致）。
    val meta = listOfNotNull(
        year,
        kind.takeIf { it.isNotBlank() },
        episodes?.takeIf { it > 0 }?.let { "$it 集" },
    ).joinToString(" · ")

    val chips = listOfNotNull(
        readableResolution(d?.resolution ?: item.resolution),
        d?.colorRange?.takeIf { it.isNotBlank() },
        d?.audioType?.takeIf { it.isNotBlank() },
    )

    return HeroCard(
        id = item.id,
        title = cleanTitle(item.title),
        meta = meta,
        chips = chips,
        overview = d?.overview ?: item.overview,
        backdrop = d?.backdropPath ?: item.backdropPath,
        poster = d?.posterPath ?: item.posterPath,
        rating = rating,
        // 列表项没有 originalTitle（只有详情有），补全详情后才有。
        originalTitle = d?.originalTitle,
        kind = (d?.kind ?: item.kind).lowercase(),
    )
}

/**
 * 首屏数据：每个库第一页 + 继续观看，先把页面撑起来（hero 之后再补详情）。
 *
 * 放在 [SourceHomeScreen] 外面，是因为这些结果要按源缓存：从详情返回时
 * 页面会重建一次，不需要重新请求。开 `internal` 供单测直接驱动
 * （与 [DvRepository] 取数口开 `open` 同一注入口径）。
 */
internal suspend fun loadSourceHome(
    repo: DvRepository,
    state: SourceHomeState,
    sourceId: String,
    libs: List<MediaLibrary>,
    /** 下拉刷新用：某个库这次没拉到（断网 / 超时）时保留上一次的内容。 */
    preserveOnFailure: Boolean = false,
): Boolean {
    val isCustom = repo.configs.firstOrNull { it.id == sourceId }?.kind == "custom"
    val customFeed = if (isCustom) {
        runCatchingNoCancellation { repo.customHome(sourceId) }.getOrNull()
    } else {
        null
    }
    // customHome 成功（含成功返回空 feed）才算有结构化首页；能力缺失 / 请求失败
    // 回退旧库行。成功空 feed 不等于能力缺失，不回退成错误或库行。
    val customHomeLoaded = isCustom && customFeed != null
    val customSections = customFeed?.sections.orEmpty()

    // 刷新（preserveOnFailure）时 customHome 失败、但上次成功的结构化首页还在
    // 手里：整段保留上次的栏目 / hero / 继续观看，不清空、不回退成库行——与下面
    // 库行路径「整轮都没拿到」同一口径。返回 false：revision 不前进，下次返回
    // 页面再试；首次加载（没有旧内容）仍回退旧库行。
    if (isCustom && !customHomeLoaded && preserveOnFailure && state.customHomeLoaded) {
        return false
    }

    if (customHomeLoaded) {
        // 结构化首页：栏目内容直接来自 home feed，不按媒体库逐个拉列表。
        // 栏目 id 是核心编码的结构化标识，不是媒体库 id——不伪造成 MediaLibrary。
        // 防御旧核心 / 畸形 feed：栏目 id 或行内条目 id 重复会撞 Compose key
        //（item(key = "section-…")、itemsIndexed(key = { it.id })）直接崩溃；
        // 新核心会在协议层拒绝重复 id，这里按 id 去重（留首个）兜底。
        val sections = customSections.distinctBy { it.id }
        state.customHomeLoaded = true
        state.customSections = sections
        val rows = sections.associate { section ->
            section.id to section.items.distinctBy { it.id }.take(12)
        }
        state.libRows = rows
        // 栏目 id 不写进 libArts / libBackdrops（避免撞上同 id 的真实媒体库）；
        // 但若栏目的 moreId 明确指向某个真实媒体库（且不是 item 详情），用该栏目
        // 的素材回填「我的媒体」库卡封面，既零额外请求也不污染未关联的真实库。
        val realLibIds = libs.mapTo(HashSet()) { it.id }
        var nextLibArts = state.libArts
        var nextLibBackdrops = state.libBackdrops
        sections.forEach { section ->
            val targetLibId = section.moreId?.takeIf {
                section.moreTarget != "item" && it in realLibIds
            } ?: return@forEach
            val items = rows[section.id].orEmpty()
            val sectionPosters = posterArtsOf(items)
            val sectionBackdrops = backdropArtsOf(items)
            if (sectionPosters.isNotEmpty() && nextLibArts[targetLibId].isNullOrEmpty()) {
                nextLibArts = nextLibArts + (targetLibId to sectionPosters)
            }
            if (sectionBackdrops.isNotEmpty() && nextLibBackdrops[targetLibId].isNullOrEmpty()) {
                nextLibBackdrops = nextLibBackdrops + (targetLibId to sectionBackdrops)
            }
        }
        state.libArts = nextLibArts
        state.libBackdrops = nextLibBackdrops

        val allItems = rows.values.flatten()
            .filter { !it.backdropPath.isNullOrBlank() || !it.posterPath.isNullOrBlank() }
            .distinctBy { it.id }
            .shuffled()
        val previousId = state.heroes.getOrNull(state.heroIndex)?.id
        val next = allItems.take(8).map { heroOf(it) }.toMutableList()
        if (previousId != null) {
            val at = next.indexOfFirst { it.id == previousId }
            val keep = state.heroIndex
            if (at >= 0 && at != keep && keep in next.indices) {
                next.add(keep, next.removeAt(at))
            }
        }
        state.heroes = next
        if (state.heroIndex !in next.indices) state.heroIndex = 0
        applyResumes(state)
        refreshWatches(repo, state, sourceId)
        applyResumes(state)
        state.loadedLibIds = libs.mapTo(HashSet()) { it.id }
        state.loaded = true
        state.candidates = allItems
        return true
    }

    // 非结构化首页（普通源 / 自定义源无 home 能力或请求失败）：按媒体库拉首屏。
    state.customHomeLoaded = false
    state.customSections = emptyList()

    if (libs.isEmpty()) {
        // 全部隐藏 / 这个源没有库：首页不能还挂着上一轮的 hero 和库行，
        // 否则用户隐藏完回来看见「幽灵」内容。继续观看仍按本地记录刷。
        state.libRows = emptyMap()
        state.libArts = emptyMap()
        state.heroes = emptyList()
        state.candidates = emptyList()
        state.heroIndex = 0
        state.loadedLibIds = emptySet()
        refreshWatches(repo, state, sourceId)
        state.loaded = true
        return true
    }

    var allItems: List<MediaItem> = emptyList()

    if (libs.isNotEmpty()) {
        // 每库并行拉（桌面端 home 同样每库并行）：核心对列表类请求限 2 路并发
        // （LIST_CONCURRENCY），并行发 8 个库服务器也只会同时收 2 个——串行是
        // N 个来回，并行约 ceil(N/2) 个来回，首屏不再随库数线性变长。
        // pageSize 与桌面端同取 12（正好一行；hero 候选池 8 库仍够挑）。
        val pages = fetchHomePages(libs.take(8)) { lib ->
            repo.items(
                lib.id, page = 1, pageSize = 12,
                query = ListQuery(sort = "added", descending = true),
            )
        }
        val anyPage = pages.values.any { it != null }
        val rows = pages.mapValues { (libId, page) ->
            page?.items
                ?: (if (preserveOnFailure) state.libRows[libId].orEmpty() else emptyList())
        }
        // 整轮都没拿到（断网 / 源离线）：保留旧的 rows / heroes / candidates，
        // 别用旧行重建一份没补过详情的 hero。
        if (preserveOnFailure && !anyPage) {
            // 整段都不动：包括「继续观看」——核心在断网时 records() 会返回空表
            // 而不是抛错，照常刷新会把这一整段清掉。
            return false
        }
        // 每库一行只展示前 12 个（页大小就是 12，take 是防将来改页大小的兜底）。
        state.libRows = rows.mapValues { (_, items) -> items.take(12) }
        state.libArts = rows.mapValues { (_, items) -> posterArtsOf(items) }
        state.libBackdrops = rows.mapValues { (_, items) -> backdropArtsOf(items) }

        // 和桌面一样：候选打散，不再固定拿每个库「最新入库」的前几条。
        // 只要求有图；目录条目在后面拉详情时跳过。
        allItems = rows.values.flatten()
            .filter { !it.backdropPath.isNullOrBlank() || !it.posterPath.isNullOrBlank() }
            .distinctBy { it.id }
            .shuffled()

        // 下拉刷新时把原来那张 hero 挪到当前 index 上：index 一变，Crossfade
        // 会换一个 slot，新 slot 还没图，会先黑一下。位置不动、条目也尽量不动，
        // 旧图就能一直垫着直到新图解码完。
        val previousId = state.heroes.getOrNull(state.heroIndex)?.id
        val next = allItems.take(8).map { heroOf(it) }.toMutableList()
        if (previousId != null) {
            val at = next.indexOfFirst { it.id == previousId }
            val keep = state.heroIndex
            if (at >= 0 && at != keep && keep in next.indices) {
                next.add(keep, next.removeAt(at))
            }
        }
        state.heroes = next
        if (state.heroIndex !in next.indices) state.heroIndex = 0
        // 记录通常比列表先回来（同一份连接），但首屏两条是并发拉的：
        // 这里再挂一次，保证第一帧就能出「继续观看 · 第 N 集」。
        applyResumes(state)
    }

    refreshWatches(repo, state, sourceId)
    // 记录到了之后再挂一次：hero 可能是旧一轮的，续播标签要跟着最新进度。
    applyResumes(state)
    state.loadedLibIds = libs.mapTo(HashSet()) { it.id }
    state.loaded = true

    state.candidates = allItems
    return true
}

/**
 * 源首页首屏是否允许开拉。
 *
 * 门控放宽（对齐桌面端 early refresh）：
 * - 整轮建连进行中（[connecting]）时，只有「本源已连上（[sourceConnected]）
 *   且库列表已在手（[hasLibraries]）」才放行——核心是「谁先连完谁先挂」，
 *   先连上的源不必陪最慢的源把整轮拖完；
 * - 本源正在单独重连（[sourceReconnecting]）一律等它落定，避免拿半新不旧
 *   的库列表拉首屏；
 * - 整轮建连已结束（`!connecting`）时维持旧口径：直接放行。
 *
 * 纯函数，不碰 Compose / 核心，方便单测门控时序。
 */
internal fun sourceHomeGateOpen(
    connecting: Boolean,
    sourceReconnecting: Boolean,
    sourceConnected: Boolean,
    hasLibraries: Boolean,
): Boolean {
    if (sourceReconnecting) return false
    if (!connecting) return true
    return sourceConnected && hasLibraries
}

/**
 * 每库第一页**并行**拉取（原来是 for 循环串行）。
 *
 * 桌面端 home 同样每库并行；核心对列表类请求限 2 路并发（LIST_CONCURRENCY），
 * 这里并行发出后由核心闸门排队，服务器不会被打爆。某个库失败只让它自己回
 * null（调用方按 preserveOnFailure 决定保留旧行还是清空），不连累别的库。
 *
 * 返回 `libId → 该库第一页`（失败为 null），键序与入参一致。
 */
internal suspend fun fetchHomePages(
    libs: List<MediaLibrary>,
    fetch: suspend (MediaLibrary) -> Page<MediaItem>,
): Map<String, Page<MediaItem>?> = coroutineScope {
    libs.map { lib ->
        async(Dispatchers.IO) {
            lib.id to runCatchingNoCancellation { fetch(lib) }.getOrNull()
        }
    }.awaitAll().toMap()
}

/** 一行海报墙素材：去空、去重、至多 24 张（拼图卡用）。 */
internal fun posterArtsOf(items: List<MediaItem>): List<String> =
    items.mapNotNull { it.posterPath?.takeIf(String::isNotBlank) }
        .filter { it.isNotBlank() }.distinct().take(24)

/** 一行背景素材：口径同 [posterArtsOf]，取 backdropPath。 */
internal fun backdropArtsOf(items: List<MediaItem>): List<String> =
    items.mapNotNull { it.backdropPath?.takeIf(String::isNotBlank) }
        .filter { it.isNotBlank() }.distinct().take(24)

/**
 * cache-first 先显：首屏拉取前把上一次的磁盘快照铺进界面（第二次启动内容秒出），
 * 本 effect 接着后台刷新；快照缺失 / 损坏 / 库列表对不上就什么都不做，回骨架等网络。
 *
 * 库列表对不上（用户隐藏 / 新增 / 服务器增删了库）时不先显：行数据会和当前
 * 列表错位，宁可等这一轮网络拉全。
 */
internal suspend fun applyCachedHome(
    repo: DvRepository,
    state: SourceHomeState,
    sourceId: String,
    libs: List<MediaLibrary>,
) {
    if (libs.isEmpty()) return
    val snap = withContext(Dispatchers.IO) { repo.homeStore.load(sourceId) } ?: return
    if (snap.libIds.toSet() != libs.mapTo(HashSet()) { it.id }) return
    state.libRows = snap.rows.mapValues { (_, items) -> items.take(12) }
    state.libArts = snap.rows.mapValues { (_, items) -> posterArtsOf(items) }
    state.libBackdrops = snap.rows.mapValues { (_, items) -> backdropArtsOf(items) }
    state.candidates = snap.candidates
    // hero 从候选重建（与 loadSourceHome 同口径：打散后的前 8 张）。
    state.heroes = snap.candidates.take(8).map { heroOf(it) }
    state.heroIndex = 0
    state.watches = snap.watches
    applyResumes(state)
    state.loadedLibIds = libs.mapTo(HashSet()) { it.id }
    state.loaded = true
}

/** 首屏拉取成功后把当前展示数据落盘，供下次启动先显（见 [SourceHomeStore]）。 */
internal suspend fun persistCachedHome(
    repo: DvRepository,
    state: SourceHomeState,
    sourceId: String,
) {
    // 结构化首页（含成功空 feed）的栏目 id 不是媒体库 id；
    // 不写入旧快照，避免下次启动错配。
    if (state.customHomeLoaded) return
    val snap = SourceHomeSnapshot(
        libIds = state.loadedLibIds.toList(),
        rows = state.libRows,
        candidates = state.candidates,
        watches = state.watches,
        savedAt = System.currentTimeMillis(),
    )
    withContext(Dispatchers.IO) { repo.homeStore.save(sourceId, snap) }
}

/** 继续观看取本地播放记录，很便宜；每次进页面都刷，播放进度不会停在旧值。 */
private suspend fun refreshWatches(repo: DvRepository, state: SourceHomeState, sourceId: String) {
    // 读失败（核心正忙 / 刚断网）就保留上一次的列表：下拉刷新失败时
    // 「继续观看」不该整段消失。
    val records = runCatchingNoCancellation { repo.records() }.getOrNull() ?: return
    state.watches = records.filter { it.sourceId == sourceId }.take(8)
}

/**
 * 给每张 hero 挂上「未看完」的观看记录：主按钮据此显示「继续观看 · 第 N 集」。
 *
 * 判定和 macOS `resumeRecord(for:)` / Windows `_continueRecords` 同一条规则：
 * 记录条目本身或它的父级（季）对上 hero，进度在 1%–98% 之间。
 * 没有记录就把按钮还原成「播放」，避免上一次的记录挂在新一屏上。
 */
private fun applyResumes(state: SourceHomeState) {
    val records = state.watches
    if (records.isEmpty()) {
        if (state.heroes.any { it.resume != null }) {
            state.heroes = state.heroes.map { it.copy(resume = null) }
        }
        return
    }
    val byItem = records.associateBy { it.itemId }
    val byParent = records.mapNotNull { record -> record.parentId?.let { it to record } }.toMap()
    val next = state.heroes.map { hero ->
        val record = byItem[hero.id] ?: byParent[hero.id]
        val resume = record?.takeIf { it.durationSeconds > 0 && it.progress in 0.01..0.98 }
        if (resume?.itemId == hero.resume?.itemId) hero else hero.copy(resume = resume)
    }
    if (next != state.heroes) state.heroes = next
}

/** 照 macOS 的 `upgradeHeroes`：分批拉详情，补横版图 / 简介 / 评分。 */
private suspend fun upgradeHeroes(
    repo: DvRepository,
    state: SourceHomeState,
    libs: List<MediaLibrary>,
    /** 调用时的世代号；中途有更新的刷新就作废，旧结果不再写回。 */
    generation: Int,
) {
    val allItems = state.candidates
    if (allItems.isEmpty()) {
        if (state.heroGeneration == generation) state.heroUpgraded = true
        return
    }

    // 照桌面的 upgradeHeroes：列表项常常只有竖版海报，分批取详情补横版图，
    // 发布时按「有无横版图」组内随机化（组内打散、横版图卡仍排前，见
    // [randomizeHeroOrder]）；凑够几张就停，别把首屏拖太久。
    val fallback = state.heroes
    val upgraded = mutableListOf<HeroCard>()
    var publishedBackdrops = -1
    var enrichedAny = false
    var enrichedOk = 0
    val startedAt = SystemClock.elapsedRealtime()
    val deadline = startedAt + 2_500L

    fun publish() {
        if (state.heroGeneration != generation) return
        if (upgraded.isEmpty()) return
        // 横版图数量没变就不重设：每次重设都会让背景位图重算一遍，换得太勤会卡。
        val backdropNow = upgraded.count { !it.backdrop.isNullOrBlank() }
        if (backdropNow == publishedBackdrops) return
        publishedBackdrops = backdropNow
        // 组内随机化：按「有无横版图」分组、组内打散、跨档按画质档拼接。
        // 旧「横版图 > 简介 > 评分」全局稳定排序让高评分的横版图卡恒排前，候选
        // 打散被架空、轮播来回总是那几个；简介 / 评分是条目固定属性，画质档只认
        // 横版图（hero 首屏主视觉）。详见 [randomizeHeroOrder]。
        val sorted = randomizeHeroOrder(upgraded) { !it.backdrop.isNullOrBlank() }
        val merged = (sorted + fallback).distinctBy { it.id }
        val withBackdrop = merged.filter { !it.backdrop.isNullOrBlank() }
        // 横版图够多就只用横版图；太少才拿竖版海报凑圆点。
        state.heroes = (if (withBackdrop.size >= 4) withBackdrop else merged).take(8)
        if (state.heroIndex !in state.heroes.indices) state.heroIndex = 0
        // 补全后的 HeroCard 是新对象：续播标签得重新挂，别丢在替换里。
        applyResumes(state)
    }

    suspend fun enrich(items: List<MediaItem>) {
        if (items.isEmpty()) return
        val results = coroutineScope {
            items.map { item ->
                async {
                    item to runCatchingNoCancellation { repo.detail(item.id) }.getOrNull()
                }
            }.awaitAll()
        }
        if (state.heroGeneration != generation) return
        for ((item, d) in results) {
            if (d == null) continue
            enrichedAny = true
            enrichedOk++
            val card = heroOf(item, d)
            if (!card.backdrop.isNullOrBlank() || !card.poster.isNullOrBlank()) {
                upgraded += card
            }
        }
        publish()
    }

    fun backdropCount() = upgraded.count { !it.backdrop.isNullOrBlank() }

    // 第一轮：小批量并发取详情。两种提前收工：
    // 1) 前两条详情都没有横版图（榜单源通常只给竖版海报）→ 第二轮也拿不到，
    //    直接停止，避免为了补图串行打 24~48 次 detail；
    // 2) 凑够 4 张横版图或总耗时超预算。
    var processed = 0
    val firstCandidates = allItems.distinctBy { it.id }.take(8)
    var cursor = 0
    while (cursor < firstCandidates.size && processed < 8 && SystemClock.elapsedRealtime() < deadline) {
        if (state.heroGeneration != generation) return
        val batch = firstCandidates.drop(cursor).take(2)
        cursor += batch.size
        processed += batch.size
        enrich(batch)
        if (state.heroGeneration != generation) return
        if (backdropCount() >= 4) break
        if (processed >= 2 && backdropCount() == 0) break
        if (processed >= 2 && enrichedOk == 0) break
    }

    // 第二轮：第一页大多是目录（detail 拿不到横版图）时，照桌面按电影 / 剧集
    // 再查一批（打散），凑够 4 张横版图就停。只有第一轮确实拿到过横版图才补。
    if (backdropCount() in 1..3 && SystemClock.elapsedRealtime() < deadline) {
        outer@ for (lib in libs.take(8)) {
            if (state.heroGeneration != generation) return
            for (kind in listOf("movie", "tv")) {
                if (SystemClock.elapsedRealtime() >= deadline) break@outer
                val page = runCatchingNoCancellation {
                    repo.items(
                        lib.id,
                        page = 1,
                        pageSize = 24,
                        query = ListQuery(kinds = listOf(kind), sort = "added", descending = true),
                    )
                }.getOrNull() ?: continue
                if (page.items.isEmpty()) continue
                for (batch in page.items.shuffled().take(4).chunked(2)) {
                    if (SystemClock.elapsedRealtime() >= deadline) break@outer
                    enrich(batch)
                    if (state.heroGeneration != generation) return
                    if (backdropCount() >= 4) break@outer
                }
            }
        }
    }
    if (state.heroGeneration != generation) return
    android.util.Log.i(
        "DvHero",
        "候选 ${allItems.size}，补到 ${backdropCount()} 张横版图，heroes=${state.heroes.size}，耗时 ${SystemClock.elapsedRealtime() - startedAt}ms",
    )
    publish()
    // 一条详情都没补到（断网 / 源离线）就别标成「已升级」，下次进页面还能再试。
    if (enrichedAny) state.heroUpgraded = true
}

/**
 * 源首页的界面状态。
 *
 * 首页 → 详情会把首页从组合里移除，`remember` 的东西全丢；
 * 按 sourceId 把它寄存在这里，返回时直接复用（滚动位置一起保住）。
 *
 * 开 `internal` 供单测直接构造（见 [loadSourceHome] 的注入口径说明）。
 */
internal class SourceHomeState {
    var contentRevision: Int = -1
    /** 上一次首屏加载时的 `DvRepository.watchedRevision`；从详情返回发现变了就重拉。 */
    var watchedRevision: Int = -1
    /** 上一次首屏是按哪些库拉的；隐藏 / 取消隐藏后和当前列表对不上就重拉。 */
    var loadedLibIds by mutableStateOf<Set<String>>(emptySet())
    var heroes by mutableStateOf<List<HeroCard>>(emptyList())
    var heroIndex by mutableIntStateOf(0)
    /** 手动切换一次 +1，用来重置 6 秒自动轮播的计时。 */
    var heroManualTick by mutableIntStateOf(0)
    var libRows by mutableStateOf<Map<String, List<MediaItem>>>(emptyMap())
    /** 自定义源 v2 结构化首页是否已成功取回（含成功空 feed）；false 走旧库行。 */
    var customHomeLoaded by mutableStateOf(false)
    var customSections by mutableStateOf<List<HomeSection>>(emptyList())
    var libArts by mutableStateOf<Map<String, List<String>>>(emptyMap())
    var libBackdrops by mutableStateOf<Map<String, List<String>>>(emptyMap())
    var watches by mutableStateOf<List<PlayRecord>>(emptyList())
    var candidates by mutableStateOf<List<MediaItem>>(emptyList())
    var loaded by mutableStateOf(false)
    var heroUpgraded by mutableStateOf(false)
    /** hero 补全的世代号：下拉刷新 +1，让还在跑的旧一轮结果作废。 */
    var heroGeneration by mutableIntStateOf(0)
    /** 正在下拉刷新：转圈显示到首屏数据（含 hero 补详情）都回来。 */
    var refreshing by mutableStateOf(false)
    /** 每次下拉松手 +1，触发一次重新拉取。 */
    var refreshTick by mutableIntStateOf(0)
    /** 已经处理过的 refreshTick，防止从详情返回时把同一 tick 再刷一遍。 */
    var consumedTick by mutableIntStateOf(0)
    val list = LazyListState()
    /**
     * 库清单页（myMediaMode）的滚动状态，与首页 [list] 分开持有。
     *
     * 首页和库清单是栈上两段不同画面，页面过渡（AnimatedContent）期间两个
     * LazyColumn 会同时挂在 state 上；共用一个 LazyListState 时退场画面的
     * 排版 / 滚动账目会污染回到场的画面——回到首页后滚动链一直断到下一次
     * 数据驱动重排版为止，表现为短暂不能上下滑动（点击不受影响）。各持各的
     * 状态后互不干扰，首页滚动位置也能在进出清单页时保住。
     */
    val wallList = LazyListState()
}

private val sourceHomeStates = mutableMapOf<String, SourceHomeState>()

@Composable
private fun rememberSourceHomeState(sourceId: String): SourceHomeState =
    remember(sourceId) { sourceHomeStates.getOrPut(sourceId) { SourceHomeState() } }

/**
 * 下拉刷新的小转圈：玻璃圆片 + 主题色圆弧。
 *
 * 底板和 hero 上的标签同一套材质（深色半透明白 + 发丝描边），不再用不透明的
 * 页面色——那种压在剧照上像一块黑饼。下拉时弧线随拉动比例变长，刷新时匀速转。
 */
@Composable
private fun RefreshIndicator(
    state: PullToRefreshState,
    refreshing: Boolean,
    modifier: Modifier = Modifier,
) {
    val fraction = state.distanceFraction.coerceIn(0f, 1f)
    if (!refreshing && fraction <= 0.01f) return

    val p = DvTheme.palette
    // 和 hero 胶囊同款：深色下淡白玻璃，浅色下更实的白 + 淡黑描边。
    val glassBg = if (p.isDark) Color.White.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.62f)
    val glassLine = if (p.isDark) Color.White.copy(alpha = 0.24f) else Color.Black.copy(alpha = 0.06f)
    // 下拉时从指示器上方 18dp 处滑进来；刷新开始后固定住。
    val appear = if (refreshing) 1f else fraction
    Box(
        modifier = modifier
            .padding(top = 8.dp + DvSafeTop)
            .offset(y = if (refreshing) 0.dp else (appear * 18f - 18f).dp)
            .graphicsLayer { alpha = (appear * 3f).coerceIn(0f, 1f) }
            .size(40.dp)
            .clip(CircleShape)
            .background(glassBg)
            .border(1.dp, glassLine, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (refreshing) {
            SpinningArc(p.accent)
        } else {
            Canvas(Modifier.size(16.dp)) {
                drawArc(
                    color = p.accent,
                    startAngle = -90f,
                    sweepAngle = 40f + 260f * fraction,
                    useCenter = false,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
    }
}

@Composable
private fun SpinningArc(color: Color) {
    val spin = rememberInfiniteTransition(label = "refreshSpin")
    val angle by spin.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "refreshAngle",
    )
    Canvas(Modifier.size(16.dp)) {
        drawArc(
            color = color,
            startAngle = angle - 90f,
            sweepAngle = 110f,
            useCenter = false,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}
