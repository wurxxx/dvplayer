package com.dvplayer.ui.tv

import android.view.ViewTreeObserver
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.Text
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.data.HomeCard
import com.dvplayer.data.HomeFeed
import com.dvplayer.data.HomeHero
import com.dvplayer.data.HomeRow
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.genreLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * TV 首页：Hero 轮播 + 跨源聚合行（继续观看 / 最近添加）。
 *
 * Hero 占视口大部分高度、底部留一条露出带让行区首屏可见（纯 Hero 不行）；
 * 导航走遥控器菜单键弹出的侧边抽屉（顶栏已撤）。「当前源」胶囊悬浮在 Hero
 * 左上（盖在 Hero 图上、与 Hero 信息区同层），随内容一起滚动；它与 Hero
 * 动作钮同属滚动内容子树，焦点 traversal 自然上下往返，↑ 回到胶囊 / Hero
 * 动作钮时页面复位回顶，回顶即 Hero 完整可见。胶囊 OK 跳设置页媒体源区块。
 * 胶囊左侧一枚设置按钮（齿轮），OK 打开与菜单键同一套侧边抽屉；无源 / 有源
 * 态都可见（入口常量存在）。
 * 信息区构成
 * 对齐手机首页 Hero（SourceHomeScreen）：大号标题（≤2 行）→ 英文原名（大写
 * 小字）→ meta 一行 → 简介（≤2 行）→ 评分徽章 ★ + 类型 chips（≤3 个玻璃
 * 小胶囊）；缺数据的行不渲染、不留空位。Hero 提供播放 / 详情两个入口钮；
 * 行卡「继续观看」直接进播放（路由约定 docs/M2-ANDROID.md §10）。
 *
 * Hero 取数来自 [HomeFeed.heroes]（照手机端管线：候选打散 + 详情补全），
 * 候选池为空回退续播卡；约 6s 一换 crossfade，聚焦暂停，safeIndex 兜底。
 * 指示点居中（图下沿）。Hero 下方卡片行区域铺首页下部 wash——氛围取色
 * 同手机「媒体首页下部 wash」（色源 = 当前帧展示图，随换帧联动）；
 * 无 hero / 无图回退纯色，不留整屏空白。
 *
 * 首屏状态机（Hero 区同一槽位，原位淡入淡出）：加载窗口（feed 在途 / 首轮
 * 数据未发布，含 ready 已翻但 effect 未启动的间隙窗）出居中静默加载胶囊；
 * 一轮加载跑完且全源失败（无可聚合的源 / 全部取数失败）且屏上无内容时，
 * 胶囊停转、原位换错误态（文案 + 重试，重试重跑加载）；源列表为空走添加源
 * 引导；已连上的源没有库 / items 为空属合法空态（行区「暂无内容」占位）。
 */
@Composable
fun HomeScreen(
    feed: HomeFeed,
    onOpenDetail: (String) -> Unit,
    onPlayItem: (String) -> Unit,
    /** 没有源时的引导按钮入口：跳设置页媒体源区块（不留空白首页）。 */
    onAddSource: () -> Unit,
    /** 播放按钮焦点请求器：TvRoot 的初始焦点落它（信息区第一个可交互元素）。 */
    heroPlayFocus: FocusRequester,
    /** 悬浮源胶囊标签（当前源名或「全部源」）；胶囊 OK 同 onAddSource 跳设置页。 */
    sourceLabel: String = "全部源",
    /** 源胶囊左侧设置按钮入口：打开侧边抽屉（与遥控器菜单键同一套抽屉）。 */
    onOpenDrawer: () -> Unit = {},
    /** 封面卡行库卡 OK：直达该库宫格页（库 id + 显示名；路由在宿主 TvRoot）。 */
    onOpenLibrary: (libraryId: Long, title: String) -> Unit = { _, _ -> },
    /** 当前激活源 id（手动切源）；null = 全部源。媒体库行的服务器库按它收范围。 */
    activeSourceId: String? = null,
    /** 服务器库卡 OK：进该库内容页（库 id + 显示名；路由在宿主 TvRoot）。 */
    onOpenHubLibrary: (libraryId: String, title: String) -> Unit = { _, _ -> },
    /** 首页覆盖层（媒体库宫格 / 内容页）关闭时递增：把焦点还给打开它的库卡。 */
    focusRestoreTick: Int = 0,
    /** 首页当前在最上层（无覆盖层 / 抽屉）：窗口重获焦点时才把焦点还给上次的卡。 */
    homeActive: Boolean = true,
) {
    val palette = DvTheme.palette
    val repo = LocalDvRepo.current
    val context = LocalContext.current
    // 滚动自持（顶栏撤掉后 TvRoot 不再有焦点桥，顶栏 DOWN/UP 桥连同
    // 「焦点回 Hero 复位滚动」的特判一起退役）。
    val scrollState = rememberScrollState()
    // 首页最后拿到焦点的那张可还原卡（库卡 / 继续观看 / 最近添加）：从播放页、
    // 详情页回来或媒体库覆盖层关闭后按它把焦点请回去，不落回默认首个可聚焦项。
    // 卡片行额外记 rowKey + itemId + 原下标：静默刷新把播完 / 已看的卡从行里
    // 移除时，按当前请求器表回退到同列邻近卡，不请一个已脱离节点的旧请求器。
    var lastHomeFocus by remember { mutableStateOf<FocusRequester?>(null) }
    var lastHomeCard by remember { mutableStateOf<HomeCardFocus?>(null) }
    val rowCardFocus = remember {
        mutableStateOf<Map<String, Map<String, FocusRequester>>>(emptyMap())
    }
    // 逐行列表状态：跨行导航要把目标行滚到目标列后焦点才落得上去
    // （LazyRow 只合成视口窗口内的卡），按行 key 创建后复用。
    val rowListStates = remember {
        mutableStateOf<Map<String, LazyListState>>(emptyMap())
    }
    val slides = remember(feed.heroes, feed.rows) {
        val heroes = feed.heroes
        if (heroes.isNotEmpty()) {
            heroes
        } else {
            feed.rows.firstOrNull { it.key == "resume" }?.cards.orEmpty().take(4).map {
                // 续播回退帧：标题优先核心补齐的剧名，meta 承载集号（S01E07），
                // kicker「继续观看」是 UI 唯一显示的小标签（常规帧的类型信息由 chips 承担）。
                HomeHero(
                    itemId = it.itemId,
                    kicker = "继续观看",
                    title = it.title,
                    meta = it.subtitle.orEmpty(),
                    image = it.posterPath,
                    detailId = it.detailId,
                )
            }
        }
    }
    // 加载态（阶段二：不再用骨架块）：见下方 [homeLoading] / [coverRowVisible]
    // 的计算处（依赖 catalog 管线状态，声明在后）。
    // 轮播状态放在这一层：下部 wash 要按当前帧的图取氛围色。
    // 不以 slides 为键：hero 会渐进替换（基础卡 → 补全卡），索引要留住，
    // 别每次数据更新都跳回第一屏；列表变短时 safeIndex 兜回有效位。
    var index by remember { mutableIntStateOf(0) }
    var focused by remember { mutableStateOf(false) }
    val safeIndex = index.coerceIn(0, (slides.size - 1).coerceAtLeast(0))
    LaunchedEffect(slides.size) {
        while (true) {
            delay(6000)
            // 聚焦暂停：焦点在时别把用户正在读的帧抽走（失焦后自动续播）。
            // 空池守卫：协程提到 HomeScreen 层后空库也会跑（原来 TvHero 只在
            // 非空时组合），% 0 会除零崩。
            val count = slides.size
            if (count > 0 && !focused) index = (index + 1) % count
        }
    }
    // 下部 wash 色源 = 当前帧展示图（同手机「媒体首页下部 wash」机制）；
    // 无 hero / 无图返回 null，回退页面纯色。
    val ambient = rememberAmbientTint(repo, slides.getOrNull(safeIndex)?.image)
    // 媒体库封面卡行数据：异步拉（与网盘工作台同一条 catalog.home 管线），不挡首屏；
    // 未就绪 / 失败时封面卡行按状态显示骨架 / 失败提示。本机显示偏好（顺序 / 别名 /
    // 隐藏）套在服务器库列表上（与手机侧首页库卡同口径），管理弹层改动即时重渲染。
    val libraryPrefs = remember(context) { TvHomeLibraryPrefs(context) }
    var catalogLibraries by remember { mutableStateOf<List<CatalogLibrary>?>(null) }
    var catalogLoading by remember { mutableStateOf(false) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(repo.ready, repo.catalogRevision, repo.sourcesRevision) {
        if (!repo.ready) {
            catalogLibraries = null
            return@LaunchedEffect
        }
        catalogLoading = true
        runCatchingNoCancellation { repo.catalog.home() }
            .onSuccess {
                catalogLibraries = it.libraries
                catalogError = null
            }
            .onFailure { catalogError = it.message }
        catalogLoading = false
    }
    // 媒体库行 · 服务器库（hub 管线）：与 HomeFeed 同一取数口——每个已连接
    // 源取 libraryOf（飞牛 / Emby / Plex 等源的库，如飞牛 GET /mediadb/list）；
    // 手动切到单源时只收该源（Windows LibrariesPage 的 sourceOk 过滤同口径）。
    // 排除 cloud 类：那是网盘源的根伪库，由 catalog 管线承载（Windows / 手机
    // 搜索范围 / macOS scope catalog 同口径），不与网盘库重复出现。
    // 组合期内联算（不做 remember）：connections / libraries 都是快照状态，
    // 读取即跟踪，connect 完成 / 源增删后自动重算；源数量个位数，代价可忽略。
    val hubLibraries = run {
        val connected = repo.connections.filterValues { it.ok }.keys.toList()
            .filter { !repo.isPrivateSource(it) }
        val scope = if (activeSourceId != null) {
            connected.filter { it == activeSourceId }
        } else {
            connected
        }
        scope.flatMap { repo.libraryOf(it) }
            .filter { it.category != "cloud" && !repo.isPrivateSource(it.sourceId) }
    }
    // 封面卡行 / 管理弹层共用的合并条目：两条管线按偏好条目顺序排成一份
    // （无配置时服务器库在前、网盘库在后），排序 / 改名 / 隐藏对两管线
    // 同口径生效。偏好 revision 进 remember 键：管理弹层改动即时重算。
    val libraryCards = remember(catalogLibraries, hubLibraries, libraryPrefs.revision) {
        libraryPrefs.resolveMerged(catalogLibraries.orEmpty(), hubLibraries)
    }
    // 加载态计算（无骨架块版）：
    // - 无源引导态（ready 且无源）不是加载态，不参与；
    // - homeLoading：feed 加载中或首轮数据未发布（connect 进行中 / ready 刚翻
    //   true 但 load 还没被 effect 启动）。该窗口 Hero 区中央出静默加载胶囊
    //  （与播放页加载胶囊同一视觉语言），数据到达原位淡入淡出——没有骨架
    //   呼吸块、没有退场再亮起的空窗帧；
    // - homeError：错误态（全源失败）。至少一轮 load 已跑完（loadAllFailed 只在
    //   轮末写、轮首清——effect 未启动的间隙窗 rows 为空、走 homeLoading 的胶囊，
    //   不回空白帧也不出错误态）、本轮空手而归（没有任何可聚合的源，或所有可
    //   聚合的源取数都失败）且屏上无内容（hero / 续播回退帧都没有）。与
    //   homeLoading 互斥（错误态要求不在加载）；重试经 feed.retry() → 重拉接线
    //   再跑一轮 load，复用首拉的单飞与 heroGeneration 世代守卫。已连上的源
    //   没有库 / items 为空属合法空态（loadAllFailed 为 false），照走「暂无内容」行；
    // - 封面卡行走自己的 catalog 管线：ready 前、或 catalog 在途且一张卡都还
    //   没有时不组合（避免抢先闪「还没有媒体库。」空态）；卡 / 空态 / 错误态
    //   落定后整行原位淡入。catalog 在途但已有卡（服务器库先回、网盘还在拉）
    //   照常组合，卡到了自然补进 LazyRow；
    // - 聚合行等 feed 首轮发布（rows 非空整块淡入），不拿 ready 当条件
    //   （load 每轮都会发布，失败也发空行），不卡占位；错误态期间不组合
    //   （两行「暂无内容」占位与错误文案矛盾）。
    val noSourceGuide = repo.ready && repo.normalConfigs.isEmpty()
    val homeLoading = !noSourceGuide && (feed.loading || feed.rows.isEmpty())
    val homeError = !noSourceGuide && !homeLoading &&
        feed.loadAllFailed && slides.isEmpty()
    // catalog 管线已启动（在途）或已返回（库列表 / 错误任一非 null）：
    // ready 翻 true 的那一帧 effect 还没跑，封面行此时不组合。
    val catalogStarted = catalogLoading || catalogLibraries != null || catalogError != null
    val coverRowVisible =
        repo.ready && catalogStarted && !homeError &&
            !(catalogLoading && libraryCards.isEmpty() && catalogError == null)
    var manageLibraries by remember { mutableStateOf(false) }
    // 管理弹层关闭时递增：弹层关闭后焦点不在首页任何卡上，等一帧把环还给
    // 打开弹层前的最后焦点（同媒体库覆盖层关闭的 focusRestoreTick）。
    var manageRestoreTick by remember { mutableIntStateOf(0) }
    // 初始焦点：数据就绪后落播放按钮。TvRoot 的窗口焦点监听太早——那时 Hero
    // 还没组合，requestFocus 静默失败，TV 焦点系统把初始环给了当时唯一可聚焦
    // 的顶部胶囊（环干等胶囊）。这里在 Hero 组合出来后补要一次；
    // 焦点请求可能被系统 bring-into-view 顺带滚动（首屏顶部被切），延迟复位
    // 回顶。
    //
    // 用户接管优先：重试窗口（最多 ~5s）内一旦按过方向键，环就不再抢回播放
    // 按钮、滚动也不再复位回顶——否则用户正往行里下移焦点被拽回顶部，体感
    // 就是「按下没反应 / 焦点乱跳」。
    var userNavigated by remember { mutableStateOf(false) }
    val focusScope = rememberCoroutineScope()
    // 焦点还原两条触发：
    // 1) 首页跳详情 / 播放 Activity 再返回：本 Activity 窗口重新拿到焦点后把焦点
    //    还给离开前那张卡（等一帧，避开系统 / Compose 回前台时的默认落焦）；
    // 2) 首页内媒体库覆盖层关闭（focusRestoreTick +1）：节点移除后等一帧再请焦。
    val homeActiveNow = homeActive && !manageLibraries
    val homeView = LocalView.current
    fun restoreHomeFocus() {
        focusScope.launch {
            androidx.compose.runtime.withFrameNanos { }
            fun tryFocus(requester: FocusRequester): Boolean =
                runCatching { requester.requestFocus() }.getOrDefault(false)
            suspend fun focusCard(rowKey: String, card: HomeCard, index: Int): FocusRequester? {
                val requester = rowCardFocus.value[rowKey]?.get(card.itemId) ?: return null
                if (tryFocus(requester)) return requester
                // LazyRow 视口外尚未合成：滚到目标列后再请一次。
                val state = rowListStates.value[rowKey] ?: return null
                state.scrollToItem(index)
                androidx.compose.runtime.withFrameNanos { }
                return if (tryFocus(requester)) requester else null
            }
            val tracked = lastHomeCard
            if (tracked != null) {
                val resolved = resolveHomeCardFocus(tracked, feed.rows, rowCardFocus.value)
                if (resolved != null) {
                    val (rowKey, index) = resolved
                    val card = feed.rows.firstOrNull { it.key == rowKey }?.cards?.getOrNull(index)
                    if (card != null) {
                        val focused = focusCard(rowKey, card, index)
                        if (focused != null) {
                            lastHomeFocus = focused
                            lastHomeCard = HomeCardFocus(rowKey, card.itemId, index)
                            return@launch
                        }
                    }
                }
                // 原卡被移除且行内回退没落上（或整行消失）：先试旧请求器（若只是
                // 请求器表尚未合并，同 itemId 复用的旧请求器仍有效），再退到首个
                // 有卡行的首卡，最后回 Hero 播放钮。
                lastHomeFocus?.let { if (tryFocus(it)) return@launch }
                val fallbackRow = feed.rows.firstOrNull { it.cards.isNotEmpty() }
                val fallbackCard = fallbackRow?.cards?.firstOrNull()
                if (fallbackRow != null && fallbackCard != null) {
                    val focused = focusCard(fallbackRow.key, fallbackCard, 0)
                    if (focused != null) {
                        lastHomeFocus = focused
                        lastHomeCard = HomeCardFocus(fallbackRow.key, fallbackCard.itemId, 0)
                        return@launch
                    }
                }
                if (tryFocus(heroPlayFocus)) {
                    lastHomeFocus = heroPlayFocus
                    lastHomeCard = null
                }
                return@launch
            }
            val target = lastHomeFocus ?: return@launch
            if (tryFocus(target)) return@launch
            if (tryFocus(heroPlayFocus)) lastHomeFocus = heroPlayFocus
        }
    }
    androidx.compose.runtime.DisposableEffect(homeView, homeActiveNow) {
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (!hasFocus || !homeActiveNow) return@OnWindowFocusChangeListener
            if (lastHomeFocus == null && lastHomeCard == null) return@OnWindowFocusChangeListener
            restoreHomeFocus()
        }
        homeView.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose { homeView.viewTreeObserver.removeOnWindowFocusChangeListener(listener) }
    }
    androidx.compose.runtime.LaunchedEffect(focusRestoreTick, manageRestoreTick) {
        if (focusRestoreTick <= 0 && manageRestoreTick <= 0) return@LaunchedEffect
        if (lastHomeFocus == null && lastHomeCard == null) return@LaunchedEffect
        restoreHomeFocus()
    }
    androidx.compose.runtime.LaunchedEffect(slides.isNotEmpty()) {
        if (slides.isNotEmpty()) {
            // 两层保险：TvRoot 的窗口焦点监听 + 这里的轮询。requestFocus 在窗口
            // 焦点到达前会「成功但落空」（实测环时有时无），所以重试
            // 条件用真实焦点态（轮播暂停用的 focused，按钮 onFocusChanged 喂）
            // ——看到环真上了播放、或用户已接管，才停；最多 ~5s。成功后延迟复位滚动。
            focusScope.launch {
                var tries = 0
                while (tries < 25 && !focused && !userNavigated) {
                    runCatching { heroPlayFocus.requestFocus() }
                    tries++
                    delay(200)
                }
                if (!userNavigated) {
                    delay(150)
                    scrollState.scrollTo(0)
                }
            }
        }
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.nativeKeyEvent.keyCode in DPAD_KEY_CODES) userNavigated = true
                false
            },
    ) {
        val density = LocalDensity.current
        // 首屏不能是纯 Hero（ATV 惯例：行区在 Hero 下方可见）：Hero 仍是
        // 主视觉但让出视口底部一条露出带（= 一行卡片行完整高度：行标题 + 海报 +
        // 卡片标题 ≈ 210dp），继续观看 / 最近添加首屏就可见，往下滚再沉浸。
        // 胶囊悬浮盖在 Hero 左上、不占内容流高度。
        val rowPeek = 195.dp
        val heroHeight = with(density) {
            (constraints.maxHeight - rowPeek.toPx()).coerceAtLeast(0f).toDp()
        }
        // wash 颜色跟换帧过渡（同手机 homeAmbientWash 口径），整页不跳色。
        val washTint by animateColorAsState(
            targetValue = ambient ?: palette.background,
            animationSpec = tween(600),
            label = "tvHomeAmbientWash",
        )
        val heroFraction =
            (with(density) { heroHeight.toPx() } / constraints.maxHeight.toFloat()).coerceIn(0f, 1f)
        val viewportHeight = with(density) { constraints.maxHeight.toDp() }
        val washTop = palette.background.mixedWith(washTint, tvAmbientWashAlpha(0.5f))
        // 氛围玻璃 wash（手机「媒体首页下部 wash」同口径）：视口锚定、垫在滚动
        // 内容底下；wash 层顶 = wash(0.5) 合成色、与 Hero 渐隐终点同值零缝；向视口
        // 底加深（alpha 0.30→0.27→0.255，手机深色档）。无图时 tint = 底色、
        // wash 恒底色。
        val washBrush = Brush.verticalGradient(
            0f to washTop,
            heroFraction to washTop,
            0.85f to palette.background.mixedWith(washTint, tvAmbientWashAlpha(0.85f)),
            1f to palette.background.mixedWith(washTint, tvAmbientWashAlpha(1f)),
        )
        Box(Modifier.matchParentSize().background(washBrush))
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scrollState),
        ) {
            if (noSourceGuide) {
                // 没有源：显示添加源引导（不留空白首页），
                // 按钮跳设置页媒体源区块；连上源后 feed 重拉、引导自动退场。
                // 引导占满视口高度、内容居中；胶囊同 Hero 态口径悬浮在顶部。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(viewportHeight),
                ) {
                    TvHomeNoSourceGuide(height = viewportHeight, onAddSource = onAddSource)
                    TvHomeSourceChipRow(
                        modifier = Modifier.align(Alignment.TopStart),
                        label = sourceLabel,
                        onClick = onAddSource,
                        onOpenDrawer = onOpenDrawer,
                    )
                }
            } else {
                // Hero 区：加载窗口（homeLoading）、错误态（homeError）或已有轮播时
                // 占位盒恒为 heroHeight——轮播到达时下方行区不上下跳；窗口内无内容
                // 只出静默加载胶囊（居中），错误态出文案 + 重试（居中），胶囊、错误态
                // 与 Hero 各自淡入淡出、原位切换，无骨架块、无整屏硬切。加载结束仍无
                // 轮播（空库）时盒收到内容高度、行区贴顶（与旧空版式同）。胶囊同真实
                // 态口径悬浮左上。
                // 三层（Hero / 胶囊 / 错误态）互斥（胶囊与错误态只在无轮播时在场，
                // 且 homeLoading 与 homeError 互斥），同放一个全尺寸 Column 里纵向排：
                // AnimatedVisibility 是 ColumnScope 扩展，Box 直下不能调。
                Box(
                    Modifier
                        .fillMaxWidth()
                        .then(
                            if (homeLoading || homeError || slides.isNotEmpty()) {
                                Modifier.height(heroHeight)
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    Column(Modifier.fillMaxSize()) {
                        AnimatedVisibility(
                            visible = slides.isNotEmpty(),
                            enter = fadeIn(tween(320)),
                            exit = fadeOut(tween(200)),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            TvHero(
                                slides = slides,
                                index = safeIndex,
                                onControlsFocusChange = { hasFocus ->
                                    focused = hasFocus
                                    // 焦点回到 Hero 动作钮 = 回顶路径的终点之一：
                                    // 页面复位回顶，Hero 完整可见。
                                    if (hasFocus) focusScope.launch { scrollState.scrollTo(0) }
                                },
                                onPlay = { hero -> onPlayItem(hero.itemId) },
                                onDetail = { hero -> onOpenDetail(hero.detailId) },
                                onActionFocused = {
                                    lastHomeFocus = it
                                    lastHomeCard = null
                                },
                                fadeEnd = washTop,
                                playFocus = heroPlayFocus,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        AnimatedVisibility(
                            visible = homeLoading && slides.isEmpty(),
                            enter = fadeIn(tween(240)),
                            exit = fadeOut(tween(200)),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            Box(
                                Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                TvHomeLoadingPill(Modifier.testTag("tvHomeLoadingPill"))
                            }
                        }
                        AnimatedVisibility(
                            visible = homeError && slides.isEmpty(),
                            enter = fadeIn(tween(240)),
                            exit = fadeOut(tween(200)),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            Box(
                                Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                TvHomeErrorState(
                                    Modifier.testTag("tvHomeErrorState"),
                                    reason = feed.loadError,
                                    onRetry = { feed.retry() },
                                )
                            }
                        }
                    }
                    TvHomeSourceChipRow(
                        modifier = Modifier.align(Alignment.TopStart),
                        label = sourceLabel,
                        onClick = onAddSource,
                        onOpenDrawer = onOpenDrawer,
                        onFocusChange = { hasFocus ->
                            // 焦点落胶囊 / 设置按钮 = 回顶路径终点：页面复位回顶，Hero 完整可见。
                            // 这两个控件不参与「返回还原到上次卡片」：清掉卡片记录，
                            // 免得窗口重获焦点时把环从当前位置拉回旧卡。
                            if (hasFocus) {
                                lastHomeFocus = null
                                lastHomeCard = null
                                focusScope.launch { scrollState.scrollTo(0) }
                            }
                        },
                    )
                }
            }
            // 卡片行区域：背景由视口锚定的氛围 wash 层接管（见 washBrush，垫在
            // 内容底下）；无图回退页面纯色，不留整屏空白。无源引导态不渲染行
            // （引导已占满，空行是噪音）。
            if (!noSourceGuide) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TvSafeEdge, vertical = 14.dp),
                ) {
                // 媒体库封面卡行：行区第一行、首屏可见（行区本就留了露出带）；
                // 服务器库卡 OK 进内容页（TvHubLibrary）、网盘库卡直达宫格页，
                // 「管理」开排序 / 改名 / 隐藏弹层（两条管线的库都管，
                // 只改本机首页显示）。无源引导态不渲染行区，封面卡行随之一并不出现。
                // ready 前 / catalog 在途且一张卡都还没有时不组合（避免抢先闪
                // 「还没有媒体库。」空态）；卡 / 空态 / 错误态落定后整行原位淡入
                // （无骨架占位）。
                AnimatedVisibility(
                    visible = coverRowVisible,
                    enter = fadeIn(tween(280)),
                ) {
                    Column {
                        TvLibraryHomeRow(
                            cards = libraryCards,
                            loading = catalogLoading,
                            error = catalogError,
                            onOpenLibrary = { item -> onOpenLibrary(item.lib.id, item.title) },
                            onManage = { manageLibraries = true },
                            onOpenHubLibrary = { item ->
                                onOpenHubLibrary(item.lib.id, item.title)
                            },
                            onCardFocused = {
                                lastHomeFocus = it
                                lastHomeCard = null
                            },
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                }
                // 跨行焦点导航：navRows = 有卡片的行（空行不参与导航）；逐卡焦点
                // 请求器按「行 key + 卡片 itemId」创建 / 复用——feed 流式填充、
                // 静默刷新重排（如播过的续播卡移到最前）后仍是同一张卡的请求器，
                // 焦点还原不会落到同列的另一张卡上。
                val navRows = feed.rows.filter { it.cards.isNotEmpty() }
                val navScope = rememberCoroutineScope()
                val rowCardSignature = navRows.joinToString("|") { row ->
                    row.key + ":" + row.cards.joinToString(",") { it.itemId }
                }
                androidx.compose.runtime.LaunchedEffect(rowCardSignature) {
                    rowCardFocus.value = mergeRowCardFocusRequesters(rowCardFocus.value, navRows)
                    val oldStates = rowListStates.value
                    rowListStates.value = navRows.associate { row ->
                        row.key to (oldStates[row.key] ?: LazyListState())
                    }
                    // 正在聚焦的续播卡被静默刷新移除（播完 / 已看）：窗口仍在首页
                    // 时立刻按同列邻近卡回补焦点，不等下一次返回 / 覆盖层关闭。
                    val tracked = lastHomeCard
                    val trackedGone = tracked != null && (
                        navRows.firstOrNull { it.key == tracked.rowKey }
                            ?.cards?.none { it.itemId == tracked.itemId } ?: true
                        )
                    if (trackedGone && homeActiveNow && homeView.hasWindowFocus()) {
                        restoreHomeFocus()
                    }
                }
                var navRowIndex = 0
                // 聚合行（继续观看 / 最近添加）：feed 首轮未发布时整块不组合
                // （无占位块）；rows 非空后整块原位淡入，后续流式填充在同一
                // 组合内追加、不重淡。错误态期间整块不组合（两行「暂无内容」
                // 占位与错误文案矛盾；错误态退场后 rows 已非空，照常淡入）。
                AnimatedVisibility(
                    visible = feed.rows.isNotEmpty() && !homeError,
                    enter = fadeIn(tween(280)),
                ) {
                    Column {
                        feed.rows.forEach { row ->
                            val ri = if (row.cards.isEmpty()) -1 else navRowIndex.also { navRowIndex++ }
                            val cardFocusRequesters =
                                rowCardFocusList(rowCardFocus.value, row).orEmpty()
                            // 路由约定：继续观看行直接进播放，其余行先落详情页。
                            TvCardRow(
                                title = row.title,
                                cards = row.cards,
                                emptyText = "暂无内容",
                                onOpenItem = { card ->
                                    if (row.key == "resume") onPlayItem(card.itemId) else onOpenDetail(card.itemId)
                                },
                                cardFocusRequesters = cardFocusRequesters,
                                listState = rowListStates.value[row.key],
                                onVerticalNav =
                                    if (ri >= 0) { ci, down ->
                                        val targetRi = if (down) ri + 1 else ri - 1
                                        val target = navRows.getOrNull(targetRi)
                                        if (target == null) {
                                            // 无相邻行（首行 UP / 末行 DOWN）：放行进默认
                                            // 焦点搜索，UP 回轮播、行末停住。
                                            false
                                        } else {
                                            // 目标行卡更少时列下标收口到末列。目标卡可能不
                                            // 在 LazyRow 合成窗口内：先滚到该列、滚完再请
                                            // 焦点，否则请求器未挂载会落空；吞键避免回落
                                            // 到会误落的几何搜索（见 TvRowCard 注释）。
                                            val index = ci.coerceAtMost(target.cards.size - 1)
                                            val state = rowListStates.value[target.key]
                                            val requester = rowCardFocus.value[target.key]
                                                ?.get(target.cards[index].itemId)
                                            if (state != null && requester != null) {
                                                navScope.launch {
                                                    state.scrollToItem(index)
                                                    runCatching { requester.requestFocus() }
                                                }
                                            }
                                            true
                                        }
                                    } else null,
                                onCardFocused = { card, index, requester ->
                                    if (requester != null) {
                                        lastHomeFocus = requester
                                        lastHomeCard = HomeCardFocus(row.key, card.itemId, index)
                                    }
                                },
                            )
                            // 行间观感间距保持 18dp：两行 LazyRow 的 contentPadding 纵向
                            // 各占 8dp（共 16dp），行间隔距收窄到 10dp 补齐。
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                }
                }
            }
        }
        // 媒体库管理弹层：封面卡行「管理」打开，盖在首页内容之上（自带
        // BackHandler 组合更晚先命中，BACK 先收弹层）。两条管线合并管理，
        // 排序 / 改名 / 隐藏按统一库键落偏好（只改本机首页显示）。
        if (manageLibraries) {
            val keys = libraryCards.map { it.key }
            TvLibraryManagerDialog(
                cards = libraryCards,
                onMove = { from, to -> libraryPrefs.move(keys, from, to) },
                onRename = { key, alias -> libraryPrefs.rename(keys, key, alias) },
                onHide = { key, hidden -> libraryPrefs.setHidden(keys, key, hidden) },
                onReset = { libraryPrefs.reset() },
                onClose = {
                    manageLibraries = false
                    manageRestoreTick++
                },
            )
        }
    }
}

/** 首页卡片行最后聚焦的卡：行 key + 卡片 itemId + 聚焦时下标（移除时按列回退）。 */
internal data class HomeCardFocus(val rowKey: String, val itemId: String, val index: Int)

/**
 * 按当前行与请求器表解析焦点还原目标（行 key + 卡下标）。
 *
 * 原卡还在（可能已被重排）按 itemId 命中；被静默刷新移除（播完 / 已看）时
 * 回退到同一行的同列邻近卡（下标收口到行尾）；整行消失则回退到首个有卡的行。
 * 请求器表还没合并到当前卡时返回 null，调用方再退旧请求器 / 首卡。
 */
internal fun resolveHomeCardFocus(
    tracked: HomeCardFocus,
    rows: List<HomeRow>,
    focus: Map<String, Map<String, FocusRequester>>,
): Pair<String, Int>? {
    val sameRow = rows.firstOrNull { it.key == tracked.rowKey && it.cards.isNotEmpty() }
    val row = sameRow ?: rows.firstOrNull { it.cards.isNotEmpty() } ?: return null
    val rowFocus = focus[row.key] ?: return null
    val sameIndex = if (sameRow != null) {
        row.cards.indexOfFirst { it.itemId == tracked.itemId }
    } else {
        -1
    }
    val index = if (sameIndex >= 0) {
        sameIndex
    } else {
        tracked.index.coerceIn(0, row.cards.size - 1)
    }
    val card = row.cards[index]
    if (!rowFocus.containsKey(card.itemId)) return null
    return row.key to index
}

/**
 * 逐行逐卡焦点请求器表：按「行 key + 卡片 itemId」索引并复用。按下标复用会让
 * 继续观看按 lastPlayed 重排后，焦点还原落到同列的另一张卡上；按 itemId 复用
 * 后同一张卡始终是同一个 [FocusRequester]。
 */
internal fun mergeRowCardFocusRequesters(
    old: Map<String, Map<String, FocusRequester>>,
    rows: List<HomeRow>,
): Map<String, Map<String, FocusRequester>> = rows.associate { row ->
    val prev = old[row.key].orEmpty()
    row.key to row.cards.associate { card ->
        card.itemId to (prev[card.itemId] ?: FocusRequester())
    }
}

/** 行内逐卡请求器（与 `row.cards` 对齐）；表未就绪 / 缺卡时回 null（不挂请求器）。 */
internal fun rowCardFocusList(
    focus: Map<String, Map<String, FocusRequester>>,
    row: HomeRow,
): List<FocusRequester>? {
    val rowMap = focus[row.key] ?: return null
    if (!row.cards.all { rowMap.containsKey(it.itemId) }) return null
    return row.cards.map { rowMap.getValue(it.itemId) }
}

/**
 * 首页静默加载胶囊：与播放页加载胶囊同一视觉语言（深色玻璃底 + 转圈 + 文案），
 * 加载窗口居中在 Hero 区；数据到达原位淡出（无骨架块、无横扫高光）。
 */
@Composable
private fun TvHomeLoadingPill(modifier: Modifier = Modifier) {
    TvBufferingPill(
        text = "正在加载…",
        large = true,
        modifier = modifier,
    )
}

/**
 * 首页加载错误态（全源失败）：一轮 load 跑完且空手而归（没有任何可聚合的源，
 * 或所有可聚合的源取数都失败）且屏上无内容时，加载胶囊停转退场，Hero 区原位
 * 淡入错误文案 + 重试按钮。版式语言与无源引导一致（图标 + 标题 + 一句话 +
 * 玻璃胶囊按钮）；初始焦点落重试（主操作，同无源引导的添加源钮），单发
 * 焦点请求在节点未挂上时会被吞，照 Hero 口径轮询补要；重入（重试再次
 * 失败）环仍缺失、按一次方向键即回（已知次要项）。
 *
 * 重试走 [HomeFeed.retry] → 重拉接线再跑一轮 load（复用首拉的单飞与
 * heroGeneration 世代守卫）；新一轮在途时 homeLoading 接管（胶囊回来），
 * 成功则错误态原位淡出、内容淡入。effect 未启动的间隙窗不进本态——
 * 那个窗口仍显示胶囊，不回空白帧。
 */
@Composable
private fun TvHomeErrorState(
    modifier: Modifier = Modifier,
    reason: String? = null,
    onRetry: () -> Unit,
) {
    val palette = DvTheme.palette
    val retryFocus = remember { FocusRequester() }
    // 初始焦点落重试：单发 requestFocus 在节点未挂上时会被吞（冷启动实测
    // 全树无聚焦，无源引导同），照 Hero 初始焦点的口径轮询补要几次；已聚焦
    // 节点上的 requestFocus 是空操作。已知次要项：重入（重试再次失败）旧实例
    // 退出后焦点归属被清，轮询仍接不上（实测重入后全树无聚焦节点），按一次
    // 方向键焦点即回来，不阻断重试路径本身。
    LaunchedEffect(Unit) {
        repeat(5) {
            runCatching { retryFocus.requestFocus() }
            delay(150)
        }
    }
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        DvGlyph(DvGlyph.Refresh, tint = palette.faint, sizeDp = 30)
        Spacer(Modifier.height(12.dp))
        Text(
            "内容加载失败",
            color = palette.text,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            // 有具体原因（如源的媒体库读取失败）就展示原因，否则给通用提示。
            reason?.takeIf { it.isNotBlank() }
                ?: "媒体源暂时无法访问，请检查网络或媒体源设置后重试。",
            color = palette.muted,
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(18.dp))
        TvDialogButton("重试", focusRequester = retryFocus, onClick = onRetry)
    }
}

/**
 * 无源引导（用户没有源时不留空白首页）：图标 + 一句话 +
 * 「添加源」玻璃胶囊按钮，OK 跳设置页媒体源区块。语言与设置页空态一致。
 */
@Composable
private fun TvHomeNoSourceGuide(height: Dp, onAddSource: () -> Unit) {
    val palette = DvTheme.palette
    // 无源态初始焦点落「添加源」按钮（主操作）。
    val addFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { addFocus.requestFocus() } }
    Column(
        Modifier
            .fillMaxWidth()
            .height(height),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        DvGlyph(DvGlyph.Plus, tint = palette.faint, sizeDp = 34)
        Spacer(Modifier.height(14.dp))
        Text("还没有源", color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            "先添加一个媒体源，首页才会展示内容。",
            color = palette.muted,
            fontSize = 13.sp,
        )
        Spacer(Modifier.height(20.dp))
        TvHomeAddSourceButton(focusRequester = addFocus, onClick = onAddSource)
    }
}

/** 无源引导里的「＋ 添加源」按钮：玻璃胶囊 + 焦点环 2dp 主色（同全局口径）。 */
@Composable
private fun TvHomeAddSourceButton(
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier
            .focusRequester(focusRequester)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(if (focused) palette.glassPill else palette.glass, shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(DvGlyph.Plus, tint = if (focused) palette.text else palette.muted, sizeDp = 13)
        Spacer(Modifier.width(7.dp))
        Text("添加源", color = if (focused) palette.text else palette.muted, fontSize = 14.sp)
    }
}

/**
 * 源胶囊 + 左侧设置按钮的组合行：设置按钮在胶囊左边，OK 打开侧边抽屉
 * （与遥控器菜单键同一套抽屉、行为一致）。悬浮盖在 Hero 图左上 / 无源引导
 * 顶部、随内容一起滚动（见 [HomeScreen]）；左上安全边距由本行承担。
 * 胶囊与设置按钮同属滚动内容子树，焦点 traversal 自然上下往返，无需显式
 * 键路由；无源 / 有源态都渲染（入口常量存在）。
 */
@Composable
private fun TvHomeSourceChipRow(
    modifier: Modifier = Modifier,
    label: String,
    onClick: () -> Unit,
    onOpenDrawer: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    Row(
        modifier.padding(start = TvSafeEdge, top = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TvHomeSettingsButton(onOpenDrawer = onOpenDrawer, onFocusChange = onFocusChange)
        Spacer(Modifier.width(10.dp))
        TvHomeSourceChip(
            modifier = Modifier,
            label = label,
            onClick = onClick,
            onFocusChange = onFocusChange,
        )
    }
}

/**
 * 源胶囊左侧的设置按钮：齿轮图标 + 玻璃底 + 发丝边 + 焦点环 2dp 主色
 * （同 TV 现有按钮惯例，焦点态清晰）；OK 打开侧边抽屉（同菜单键唤起的
 * [TvNavDrawer]，开合与焦点管理一致——抽屉弹出时焦点落第一项）。
 */
@Composable
private fun TvHomeSettingsButton(
    onOpenDrawer: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onOpenDrawer)
            .background(palette.glass, shape)
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        DvGlyph(
            DvGlyph.Settings,
            tint = if (focused) palette.text else palette.subtle,
            sizeDp = 16,
        )
    }
}

/**
 * 首页源胶囊：玻璃底 + 发丝边 + 焦点环；OK 跳设置页媒体源区块。
 *
 * 悬浮盖在 Hero 图左上（与 Hero 信息区同层、位在最顶上）、随内容一起滚动
 * （见 [HomeScreen]）。与 Hero 动作钮同属滚动内容子树，焦点 traversal 自然
 * 上下往返，无需显式键路由。胶囊是单枚入口，没有并列源项，←→ 不动。
 */
@Composable
private fun TvHomeSourceChip(
    modifier: Modifier,
    label: String,
    onClick: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(palette.glass, shape)
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = if (focused) palette.text else palette.subtle,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.width(6.dp))
        DvGlyph(
            DvGlyph.ChevronDown,
            tint = if (focused) palette.text else palette.muted,
            sizeDp = 12,
        )
    }
}

@Composable
private fun TvHero(
    slides: List<HomeHero>,
    index: Int,
    onControlsFocusChange: (Boolean) -> Unit,
    onPlay: (HomeHero) -> Unit,
    onDetail: (HomeHero) -> Unit,
    onActionFocused: ((FocusRequester) -> Unit)? = null,
    fadeEnd: Color,
    playFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    val palette = DvTheme.palette
    // 空池守卫：AnimatedVisibility 退场动画期间 slides 可能已翻空（如删源
    // 重拉），此时不组合任何内容（旧版 TvHero 只在非空时组合，同口径）。
    val hero = slides.getOrNull(index) ?: return
    // 详情钮自持焦点请求器（点击搬环 + DPAD 落点共用）。
    val detailFocus = remember { FocusRequester() }
    // 外层 Box 只是视觉容器（图 + 压暗 + 指示点），不挂焦点：指针点 Hero 图 /
    // 信息区空白处时把焦点环搬到播放按钮（实测点按钮 / 点空白
    // 焦点不动，环干等顶部胶囊）。pointerInput 不引入可聚焦语义，DPAD 焦点
    // 搜索不受影响。
    Box(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                waitForUpOrCancellation() ?: return@awaitEachGesture
                runCatching { playFocus.requestFocus() }
            }
        },
    ) {
        AnimatedContent(
            targetState = index,
            label = "hero",
            transitionSpec = { fadeIn(tween(500)) togetherWith fadeOut(tween(500)) },
        ) { i ->
            TvImage(
                path = slides[i].image,
                modifier = Modifier.fillMaxSize(),
                shape = RectangleShape,
                widthPx = 1280,
            )
        }
        // 底部渐隐：从 30% 起用 smoothstep 逐段沉到 wash(0.5) 合成色——渐变带
        // 占 hero 高度 70%（原 45% 起线性淡出偏短、下沿像一刀切），前段留图色、
        // 中段慢沉、末段收进与视口氛围 wash 层顶同值零缝（image→wash 直连）。
        // 白字可读性由标题暗影承担（同手机深档口径）。
        val fadeBrush = remember(fadeEnd) {
            val fadeStart = 0.30f
            val steps = 12
            val stops = buildList {
                add(0f to fadeEnd.copy(alpha = 0f))
                add(fadeStart to fadeEnd.copy(alpha = 0f))
                for (i in 1..steps) {
                    val t = i / steps.toFloat()
                    val y = fadeStart + (1f - fadeStart) * t
                    val ease = t * t * (3f - 2f * t)
                    add(y to fadeEnd.copy(alpha = ease))
                }
            }
            Brush.verticalGradient(*stops.toTypedArray())
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(fadeBrush),
        )
        // 信息区（左下）：构成对齐手机首页 Hero；缺数据的行不渲染、不留空位。
        // 信息块自身不聚焦、不可点击：焦点落点在下方的播放 / 详情按钮
        // （整块可聚焦环位不对）；图区同样不挂焦点。
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = 48.dp, end = 48.dp, bottom = 44.dp)
                .widthIn(max = 640.dp),
        ) {
            // 小标签只在续播回退帧显示（同手机「继续观看 · 第 N 集」的提示语义）；
            // 常规帧 kicker 是类型标签，类型信息已由下方 chips 承担。
            if (hero.kicker == "继续观看") {
                Text(
                    hero.kicker,
                    color = palette.accentInk,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
            }
            Text(
                hero.title,
                color = Color.White,
                fontSize = 28.sp,
                lineHeight = 32.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                // 深档标题暗影（手机口径：黑 45% / blur 14）：hero 渐隐终点是
                // wash 合成色而非近黑，白字靠这层暗影压住亮剧照。
                style = TextStyle(
                    shadow = Shadow(
                        Color.Black.copy(alpha = 0.45f),
                        blurRadius = with(LocalDensity.current) { 14.dp.toPx() },
                    ),
                ),
            )
            // 原名归副档：大写小字 + 加宽字距（同手机）。比较前 trim：
            // 服务端 originalTitle 常带尾空格，不 trim 会摆一行重复标题。
            hero.originalTitle
                ?.takeIf { it.isNotBlank() && it.trim() != hero.title.trim() }
                ?.let { original ->
                    Text(
                        original.uppercase(),
                        color = Color.White.copy(alpha = 0.66f),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            if (hero.meta.isNotBlank()) {
                Text(
                    hero.meta,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 5.dp),
                )
            }
            hero.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                Text(
                    overview,
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 5.dp),
                )
            }
            if (hero.rating > 0 || hero.chips.isNotEmpty()) {
                Row(
                    Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hero.rating > 0) {
                        // 评分徽章：星 + 数值胶囊（同手机 / 桌面）；星与数字同色。
                        TvRatingBadge(hero.rating)
                    }
                    hero.chips.take(3).forEach { genre ->
                        TvGenreChip(genreLabel(genre))
                    }
                }
            }
            // 动作行：播放 / 详情两钮——焦点落点。播放直进
            // 播放、详情进详情页；续播回退帧与两钮语义一致，不再特殊路由。
            Row(
                Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TvHeroAction(
                    text = "播放",
                    filled = true,
                    focusRequester = playFocus,
                    onControlsFocusChange = onControlsFocusChange,
                    onFocused = { onActionFocused?.invoke(playFocus) },
                    onClick = { onPlay(hero) },
                )
                TvHeroAction(
                    text = "详情",
                    filled = false,
                    focusRequester = detailFocus,
                    onControlsFocusChange = onControlsFocusChange,
                    onFocused = { onActionFocused?.invoke(detailFocus) },
                    onClick = { onDetail(hero) },
                )
            }
        }
        // 指示点：居中在图下沿（原右下角，默认方案移到居中，对齐 ATV / 手机端）。
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            slides.forEachIndexed { i, _ ->
                Box(
                    Modifier
                        .size(width = if (i == index) 18.dp else 5.dp, height = 5.dp)
                        .background(
                            if (i == index) palette.accent else Color.White.copy(alpha = 0.35f),
                            RoundedCornerShape(99.dp),
                        ),
                )
            }
        }
    }
}

/**
 * Hero 动作按钮：播放 = 白胶囊深字（同手机播放胶囊），详情 = 玻璃胶囊
 * （低 alpha 白底 + 发丝描边，同信息区 chips 语言）；焦点环 2dp 主色画在内侧、
 * 永不隐藏（UI-DESIGN §5）。按钮承载焦点与点击，信息块自身不聚焦。
 */
@Composable
private fun TvHeroAction(
    text: String,
    filled: Boolean,
    focusRequester: FocusRequester,
    onControlsFocusChange: (Boolean) -> Unit,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val pill = RoundedCornerShape(percent = 50)
    Box(
        Modifier
            .focusRequester(focusRequester)
            .onFocusChanged {
                focused = it.isFocused
                onControlsFocusChange(it.isFocused)
                if (it.isFocused) onFocused?.invoke()
            }
            .clip(pill)
            .background(if (filled) Color.White else Color.White.copy(alpha = 0.13f))
            .then(
                if (filled) {
                    Modifier
                } else {
                    Modifier.border(1.dp, Color.White.copy(alpha = 0.16f), pill)
                },
            )
            .tvFocusRing(focused, pill)
            // 指针点击（鼠标 / 触屏）也要把焦点环搬到本钮：实测
            // 点按钮焦点不动、环干等顶部胶囊。先 requestFocus 再执行动作。
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    focusRequester.requestFocus()
                    onClick()
                },
            )
            .padding(horizontal = 20.dp, vertical = 7.dp),
    ) {
        Text(
            text,
            color = if (filled) Color.Black.copy(alpha = 0.85f) else Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
