package com.dvplayer.ui.phone.screens

import androidx.compose.animation.Crossfade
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.ui.phone.R
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.PlayRecord
import com.dvplayer.design.DvGlyph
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
import com.dvplayer.data.libraryFallbackArts
import com.dvplayer.data.usePlexLibraryFallback
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.ui.HeroBackdrop
import com.dvplayer.ui.phone.ui.cleanTitle
import com.dvplayer.ui.phone.ui.RemoteImage
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.ui.ScreenHeader
import com.dvplayer.ui.phone.ui.SectionHeader
import com.dvplayer.design.SourceIcon
import com.dvplayer.ui.phone.ui.WideCard
import com.dvplayer.data.runCatchingNoCancellation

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
    onPlay: (String, String?) -> Unit,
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
    // 服务器返回的全量库；首页只显示未被隐藏的，顺序 / 别名来自 homePrefs。
    val allLibs = repo.libraryOf(sourceId)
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

    LaunchedEffect(sourceId, libIds, contentRevision, repo.watchedRevision, repo.connecting, repo.reconnecting) {
        if (repo.connecting || sourceId in repo.reconnecting) return@LaunchedEffect
        val ids = libIds.toHashSet()
        if (!state.loaded || state.contentRevision != contentRevision || state.loadedLibIds != ids) {
            // 第一次进入、源内容变了，或用户刚改了显示 / 隐藏：按新列表重拉首屏。
            // 只改顺序 / 别名时 id 集合不变，不白跑一遍网络。
            val fresh = loadSourceHome(
                repo = repo, state = state, sourceId = sourceId, libs = libs,
                preserveOnFailure = state.loaded,
            )
            if (fresh) {
                state.contentRevision = contentRevision
                state.watchedRevision = repo.watchedRevision
                state.heroUpgraded = false
            }
        } else if (state.watchedRevision != repo.watchedRevision) {
            // 详情页标记 / 取消、本地播放完成（进度跨过 95%）后返回：重拉首屏，
            // 让「已看」角标跟上（D7；播放完成这一路是 T5 回归补的）。
            // 失败保留旧数据、revision 不前进，下次返回再试。
            val fresh = loadSourceHome(
                repo = repo, state = state, sourceId = sourceId, libs = libs,
                preserveOnFailure = true,
            )
            if (fresh) {
                state.watchedRevision = repo.watchedRevision
                state.heroUpgraded = false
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
                runCatchingNoCancellation { repo.refreshCounts(sourceId) }
                state.heroUpgraded = false
                upgradeHeroes(repo, state, libs, generation)
            }
        } finally {
            state.refreshing = false
        }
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
            state = state.list,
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
                                .clip(RoundedCornerShape(99.dp))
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
                // 手机上沿用设计定稿的 392dp；平板按宽度折算，避免 720dp 宽时
                // 一张 16:9 图被拉成一条、或者 4:3 屏上 hero 占掉半屏。
                val window = LocalDvWindow.current
                // 规则在 core/media/src/layout.rs：宽屏 = 视口 58% 夹 360–560，
                // 窄屏（宽度 < 600）= 固定 392。和卡片缩放用同一个阈值。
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
                val heroProgress by remember(state.list) {
                    derivedStateOf {
                        heroScrollProgress(
                            firstVisibleIndex = state.list.firstVisibleItemIndex,
                            scrollOffsetPx = state.list.firstVisibleItemScrollOffset,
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
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(heroSlotHeight)
                        .clipToBounds()
                        // 左右滑动切换 hero：左滑下一张、右滑上一张。
                        // 用横向拖拽而不是 Pager，是因为这块已经有 Crossfade + Ken Burns
                        // 的换图动画；只要在松手时按拖动方向切 index 就能复用它们。
                        // 竖向滑动不拦截，LazyColumn 照常滚动。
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
                        // 整块都能点进详情：之前只有底部那几行字挂了 clickable，
                        // 点图片中间没反应。
                        .then(
                            if (hero != null) {
                                Modifier.clickableNoRipple { onOpenDetail(hero.id) }
                            } else {
                                Modifier
                            },
                        ),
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
                                // 和详情页同一套：上半清晰，下半渐变模糊 + 渐隐到页面
                                // 底色，标题压在柔软的画面上、和下面的列表连成一片。
                                progressiveFade = true,
                                progressiveFadeStart = 0.46f,
                            )
                        }
                    }

                    if (hero != null) {
                        // hero 底部已经渐隐到页面底色，所以文字颜色要跟着主题走：
                        // 深色下白字，浅色下深字——否则浅色主题里标题是一白片。
                        val p = DvTheme.palette
                        val onHero = if (p.isDark) DvOnImage.Primary else p.text
                        val onHeroSub = if (p.isDark) DvOnImage.Secondary else p.muted
                        // 玻璃小胶囊：半透明底 + 一圈发丝边。实心 0.22 的白是一块
                        // 灰方块，压在剧照上很硬；描边才让它像一片玻璃片。
                        val chipBg =
                            if (p.isDark) Color.White.copy(alpha = 0.13f) else Color.White.copy(alpha = 0.62f)
                        val chipLine =
                            if (p.isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.05f)
                        // 参考图版式：左下角大号中文标题 + 英文原名 + 元信息 +
                        // 两行简介 + 评分徽章。手机屏幕窄，字号按宽度折算而不是
                        // 照搬桌面像素，但层级和桌面一致。
                        val titleSize = if (window.compact) 30.sp else 40.sp
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .fillMaxWidth()
                                .clickableNoRipple { onOpenDetail(hero.id) }
                                .padding(
                                    start = 24.dp,
                                    end = 24.dp,
                                    bottom = if (heroes.size > 1) 40.dp else 16.dp,
                                )
                                // 视差：背景图留在原地、内容滚上去盖住它；文字先淡出。
                                // 与桌面版 ParallaxStage + ScrollFade 同一套关系。
                                .graphicsLayer {
                                    alpha = (1f - heroProgress / 0.55f).coerceIn(0f, 1f)
                                },
                            horizontalAlignment = Alignment.Start,
                        ) {
                            Text(
                                hero.title,
                                fontSize = titleSize,
                                lineHeight = (titleSize.value * 1.16f).sp,
                                fontWeight = FontWeight.Bold,
                                color = onHero,
                                style = TextStyle(
                                    shadow = if (p.isDark) {
                                        Shadow(Color.Black.copy(alpha = 0.45f), blurRadius = 14f)
                                    } else {
                                        null
                                    },
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Start,
                            )

                            hero.originalTitle
                                ?.takeIf { it.isNotBlank() && !it.equals(hero.title, ignoreCase = true) }
                                ?.let { original ->
                                    Text(
                                        original.uppercase(),
                                        fontSize = (titleSize.value * 0.34f).sp,
                                        fontWeight = FontWeight.SemiBold,
                                        letterSpacing = 1.sp,
                                        color = onHero.copy(alpha = 0.92f),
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
                                    fontSize = DvType.Caption.fontSize,
                                    lineHeight = 18.sp,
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
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = onHero,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(percent = 50))
                                                .background(chipBg)
                                                .border(1.dp, chipLine, RoundedCornerShape(percent = 50))
                                                .padding(horizontal = 9.dp, vertical = 3.dp),
                                        )
                                    }
                                    hero.chips.take(3).forEach { text ->
                                        val chipShape = RoundedCornerShape(6.dp)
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

                            // 动作按钮：主 = 播放 / 继续观看 · 第 N 集（墨色胶囊），
                            // 副 = 详情（玻璃胶囊）。和 mac `heroPrimaryButton` /
                            // Windows `HeroActions` 同一套版式、同一条起播规则。
                            Row(
                                modifier = Modifier.padding(top = 14.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                HeroInkPill(
                                    label = heroPlayLabel(hero.resume),
                                    resuming = hero.resume != null,
                                    onClick = { heroPlayAction(hero, onPlay, onOpenDetail) },
                                )
                                HeroGlassPill(label = "详情") { onOpenDetail(hero.id) }
                            }
                        }
                    }

                    if (heroes.size > 1) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 13.dp),
                            horizontalArrangement = Arrangement.spacedBy(0.dp),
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
                                            .clip(RoundedCornerShape(percent = 50))
                                            .background(
                                                (if (DvTheme.palette.isDark) Color.White else DvTheme.palette.text)
                                                    .copy(alpha = if (active) 0.92f else 0.30f),
                                            ),
                                    )
                                }
                            }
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
                            .clip(RoundedCornerShape(percent = 50))
                            .background(
                                if (onImage) Color.Black.copy(alpha = 0.40f) else p.surface,
                            )
                            .border(
                                1.dp,
                                if (onImage) Color.White.copy(alpha = 0.18f) else p.divider,
                                RoundedCornerShape(percent = 50),
                            )
                            .clickableNoRipple(onOpenSwitcher)
                            .padding(start = 7.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 源的种类图标（飞牛牛头 / Emby 绿三角 …），和媒体库列表的卡片同一张图。
                        SourceIcon(
                            kind = config?.kind ?: "local",
                            size = 28.dp,
                            modifier = Modifier
                                // 图标本身是圆角方块，这里再裁一次圆，让它在胶囊里像枚徽章。
                                .clip(RoundedCornerShape(percent = 30)),
                        )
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
                                    // 和桌面一致：点卡进详情，并把记录里的当前集带过去
                                    // （详情自己上溯到整部剧）。只带 parentId（季）会丢掉
                                    // 具体是哪一集，详情只能按「第一条看到一半的集」猜。
                                    onClick = { onOpenDetail(record.itemId) },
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
                                        refreshGeneration = state.refreshTick,
                                        // 别名要传进封面生成链路：拼图卡上烙的库名
                                        // 和卡片下方的文字层必须是同一个名字。
                                        displayTitle = titleOf(lib),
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
                                        refreshGeneration = state.refreshTick,
                                        displayTitle = titleOf(lib),
                                        onClick = { onOpenCategory(lib.id, titleOf(lib)) },
                                    )
                                }
                                if (pair.size == 1) {
                                    Spacer(Modifier.weight(1f))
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
                        val count = repo.counts[lib.id]?.takeIf { it > 0 } ?: row.size.toLong()
                        val title = titleOf(lib)

                        item(key = "lib-header-${lib.id}") {
                            SectionHeader(
                                title,
                                trailing = "$count",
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
                                        // 首页每库行开「已看」角标（D6 仅两处之一）。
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
                if (!myMediaMode && watches.isEmpty() && libs.isNotEmpty() &&
                    libRows.values.all { it.isEmpty() }
                ) {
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

/** 主按钮文案：和 macOS `heroPlayLabel` / Windows `HeroPlayLabel` 一字不差。 */
private fun heroPlayLabel(resume: PlayRecord?): String {
    if (resume == null) return "播放"
    val episode = resume.episodeNumber ?: 0
    return if (episode > 0) "继续观看 · 第 $episode 集" else "继续观看"
}

/**
 * 主按钮动作：和桌面 `heroPlay` 一条规则——有进度直接续播；剧集没有进度时
 * 落详情让人选集；电影 / 单文件直接起播。
 */
private fun heroPlayAction(
    hero: HeroCard,
    onPlay: (String, String?) -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val resume = hero.resume
    if (resume != null) {
        // 续播带剧集父级 id：播放页按整部剧列选集，不会退化成只有这一集。
        onPlay(resume.itemId, resume.seriesId ?: resume.parentId)
        return
    }
    val kind = hero.kind
    if (kind == "tv" || kind == "series" || kind == "season" || kind == "folder") {
        onOpenDetail(hero.id)
        return
    }
    onPlay(hero.id, null)
}

/** 墨色胶囊主按钮（同 mac `Theme.inkButton` / Windows `HeroInkPill`）。 */
@Composable
private fun HeroInkPill(
    label: String,
    resuming: Boolean,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    // 深色下是亮底深字，浅色下是深底白字——和桌面两端同一对颜色。
    val bg = p.text
    val fg = if (p.isDark) Color(0xFF0A0E16) else Color.White
    val pillShape = RoundedCornerShape(percent = 50)
    Row(
        modifier = Modifier
            .height(38.dp)
            .clip(pillShape)
            .background(bg)
            .clickableNoRipple(onClick)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(
            glyph = DvGlyph.Play,
            tint = fg,
            sizeDp = if (resuming) 14 else 11,
        )
        Text(
            label,
            color = fg,
            fontSize = DvType.CardTitle.fontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 7.dp),
        )
    }
}

/** 玻璃胶囊副按钮（同 mac 的「详情」/ Windows `HeroGlassPill`）。 */
@Composable
private fun HeroGlassPill(label: String, onClick: () -> Unit) {
    val p = DvTheme.palette
    val fg = if (p.isDark) DvOnImage.Primary else p.text
    val pillShape = RoundedCornerShape(percent = 50)
    Box(
        modifier = Modifier
            .height(38.dp)
            .clip(pillShape)
            .background(
                if (p.isDark) Color.Black.copy(alpha = 0.40f) else Color.White.copy(alpha = 0.62f),
            )
            .border(
                1.dp,
                if (p.isDark) Color.White.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.06f),
                pillShape,
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = fg,
            fontSize = DvType.CardTitle.fontSize,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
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
    refreshGeneration: Int,
    /** 本机显示名（别名或清洗过的原名）；null = 用服务器原名。 */
    displayTitle: String? = null,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    // 别名必须进封面生成链路：LibraryCollage 会把标题烙进拼图图里，
    // 不传的话图片里是旧库名、文字层是新别名，自相矛盾。
    val request = repo.libraryCoverKey(
        library, posters, backdrops, refreshGeneration, displayTitle,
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
                .clip(RoundedCornerShape(12.dp)),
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
                // 三格回退：海报不足用 backdrop 补位（PR #25 前的混排口径）。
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
            .clip(RoundedCornerShape(14.dp))
            .background(p.surface)
            .border(1.dp, p.divider, RoundedCornerShape(14.dp))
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
            corner = DvSpace.PosterRadius,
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
 */
private data class HeroCard(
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
        (d?.resolution ?: item.resolution)?.takeIf { it.isNotBlank() },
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
 * 页面会重建一次，不需要重新请求。
 */
private suspend fun loadSourceHome(
    repo: DvRepository,
    state: SourceHomeState,
    sourceId: String,
    libs: List<MediaLibrary>,
    /** 下拉刷新用：某个库这次没拉到（断网 / 超时）时保留上一次的内容。 */
    preserveOnFailure: Boolean = false,
): Boolean {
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
    var anyPage = false

    if (libs.isNotEmpty()) {
        val rows = mutableMapOf<String, List<MediaItem>>()
        for (lib in libs.take(8)) {
            val page = runCatchingNoCancellation {
                // 多取一页：hero 的候选从这里来，取太少圆点只有几个。
                repo.items(lib.id, page = 1, pageSize = 24, query = ListQuery(sort = "added", descending = true))
            }.getOrNull()
            if (page != null) anyPage = true
            rows[lib.id] = page?.items
                ?: (if (preserveOnFailure) state.libRows[lib.id].orEmpty() else emptyList())
        }
        // 整轮都没拿到（断网 / 源离线）：保留旧的 rows / heroes / candidates，
        // 别用旧行重建一份没补过详情的 hero，也别把 refreshCounts 再打一遍。
        if (preserveOnFailure && !anyPage) {
            // 整段都不动：包括「继续观看」——核心在断网时 records() 会返回空表
            // 而不是抛错，照常刷新会把这一整段清掉。
            return false
        }
        // 下面每库一行只展示前 12 个，其余留给 hero 当候选。
        state.libRows = rows.mapValues { (_, items) -> items.take(12) }
        state.libArts = rows.mapValues { (_, items) ->
            items.mapNotNull { it.posterPath?.takeIf(String::isNotBlank) }
                .filter { it.isNotBlank() }.distinct().take(24)
        }
        state.libBackdrops = rows.mapValues { (_, items) ->
            items.mapNotNull { it.backdropPath?.takeIf(String::isNotBlank) }
                .filter { it.isNotBlank() }.distinct().take(24)
        }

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
        android.util.Log.d(
            "DvHero",
            "候选 ${allItems.size} 条：${allItems.take(8).map { "${it.kind}/${it.backdropPath != null}" }}",
        )
    }

    refreshWatches(repo, state, sourceId)
    // 记录到了之后再挂一次：hero 可能是旧一轮的，续播标签要跟着最新进度。
    applyResumes(state)
    state.loadedLibIds = libs.mapTo(HashSet()) { it.id }
    state.loaded = true

    state.candidates = allItems
    return true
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
    // 有横版图 / 有简介 / 评分高的排前面；凑够几张就停，别把首屏拖太久。
    val fallback = state.heroes
    val upgraded = mutableListOf<HeroCard>()
    var publishedBackdrops = -1
    var enrichedAny = false

    fun publish() {
        if (state.heroGeneration != generation) return
        if (upgraded.isEmpty()) return
        // 横版图数量没变就不重设：每次重设都会让背景位图重算一遍，换得太勤会卡。
        val backdropNow = upgraded.count { !it.backdrop.isNullOrBlank() }
        if (backdropNow == publishedBackdrops) return
        publishedBackdrops = backdropNow
        val sorted = upgraded.sortedWith(
            compareByDescending<HeroCard> { !it.backdrop.isNullOrBlank() }
                .thenByDescending { !it.overview.isNullOrBlank() }
                .thenByDescending { it.rating },
        )
        val merged = (sorted + fallback).distinctBy { it.id }
        val withBackdrop = merged.filter { !it.backdrop.isNullOrBlank() }
        // 横版图够多就只用横版图；太少才拿竖版海报凑圆点。
        state.heroes = (if (withBackdrop.size >= 4) withBackdrop else merged).take(8)
        if (state.heroIndex !in state.heroes.indices) state.heroIndex = 0
        // 补全后的 HeroCard 是新对象：续播标签得重新挂，别丢在替换里。
        applyResumes(state)
    }

    suspend fun enrich(items: List<MediaItem>) {
        for (item in items) {
            if (state.heroGeneration != generation) return
            val d = runCatchingNoCancellation { repo.detail(item.id) }.getOrNull() ?: continue
            enrichedAny = true
            val card = heroOf(item, d)
            if (!card.backdrop.isNullOrBlank() || !card.poster.isNullOrBlank()) {
                upgraded += card
            }
        }
        publish()
    }

    fun backdropCount() = upgraded.count { !it.backdrop.isNullOrBlank() }

    // 第一轮：候选池里分批取详情。
    var processed = 0
    for (batch in allItems.take(24).chunked(3)) {
        if (state.heroGeneration != generation) return
        processed += batch.size
        enrich(batch)
        if (processed >= 24) break
        if (backdropCount() >= 8) break
    }

    // 第二轮：第一页大多是目录（detail 拿不到横版图）时，照桌面按电影 / 剧集
    // 再查一批（打散），凑够 4 张横版图就停。
    if (backdropCount() < 4) {
        outer@ for (lib in libs.take(8)) {
            if (state.heroGeneration != generation) return
            for (kind in listOf("movie", "tv")) {
                val page = runCatchingNoCancellation {
                    repo.items(
                        lib.id,
                        page = 1,
                        pageSize = 24,
                        query = ListQuery(kinds = listOf(kind), sort = "added", descending = true),
                    )
                }.getOrNull() ?: continue
                if (page.items.isEmpty()) continue
                for (batch in page.items.shuffled().chunked(3)) {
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
        "候选 ${allItems.size}，补到 ${backdropCount()} 张横版图，heroes=${state.heroes.size}",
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
 */
private class SourceHomeState {
    var contentRevision: Int = -1
    /** 上一次首屏加载时的 `DvRepository.watchedRevision`；从详情返回发现变了就重拉（D7）。 */
    var watchedRevision: Int = -1
    /** 上一次首屏是按哪些库拉的；隐藏 / 取消隐藏后和当前列表对不上就重拉。 */
    var loadedLibIds by mutableStateOf<Set<String>>(emptySet())
    var heroes by mutableStateOf<List<HeroCard>>(emptyList())
    var heroIndex by mutableIntStateOf(0)
    /** 手动切换一次 +1，用来重置 6 秒自动轮播的计时。 */
    var heroManualTick by mutableIntStateOf(0)
    var libRows by mutableStateOf<Map<String, List<MediaItem>>>(emptyMap())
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
