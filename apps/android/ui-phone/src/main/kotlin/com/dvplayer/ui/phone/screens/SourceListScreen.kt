package com.dvplayer.ui.phone.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DvCore
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.core.Native
import com.dvplayer.core.CatalogProfile
import com.dvplayer.core.SourceCounts
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LastPlayedStore
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.data.aggregateLastPlayed
import com.dvplayer.data.LibrarySort
import com.dvplayer.data.LibraryView
import com.dvplayer.data.SourceAddress
import com.dvplayer.data.SourceState
import com.dvplayer.data.sourceErrorLine
import com.dvplayer.data.sourceBrandColor
import com.dvplayer.ui.phone.ui.rememberCustomSourceVersion
import com.dvplayer.data.sourceOfflineIndexText
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.data.sourceState
import com.dvplayer.data.sourceUsable
import com.dvplayer.data.relativeTime
import androidx.compose.runtime.rememberCoroutineScope
import com.dvplayer.design.SourceIcon
import com.dvplayer.ui.phone.ui.SourceConfigIcon
import com.dvplayer.ui.phone.ui.PrimaryButton
import com.dvplayer.ui.phone.ui.rememberRelativeTimeNow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * 媒体库首页 = 源列表。
 *
 * 源卡片而不是源内容：一个 App 挂三四个源时，先让用户选「去哪」，比把所有源的
 * 内容混在一条流里清楚。统计数字按服务器原样显示（Emby 的库名叫什么就显示什么）。
 *
 * 两种版式（网格 / 列表）共用同一张卡的数据：品牌图标、名称、类型、最后播放、
 * 库名 + 条目数、状态点、⋯ 菜单。版式只决定排法，不换信息。
 * 「上次打开」只参与排序，不上卡。
 */
@Composable
fun SourceListScreen(
    repo: DvRepository,
    prefs: LibraryPrefs,
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    /** 手动切换某条源的线路。null 表示不支持（设置页里的旧列表）。 */
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    /** 长按「媒体库」标题呼出隐私入口；仅在存在存活隐藏源且流程空闲时触发。 */
    onPrivateEntry: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val normalConfigs = repo.normalConfigs
    val trouble = normalConfigs.count { cfg ->
        val conn = repo.connections[cfg.id]
        !sourceUsable(conn)
    }

    // 线路上下文：卡片上的线路胶囊和 ⋯ 菜单都打开同一个弹层。
    var lineSheetConfig by remember { mutableStateOf<SourceConfig?>(null) }

    // 卡片展示数据（网盘资料 / 线路别名 / 库统计 / 最后播放）与滚动位置按
    // 仓库实例寄存在组合外面：从源首页返回会把本页移出组合，`remember` 的
    // 东西全丢、首屏闪一下空数据；返回时直接复用缓存（CategoryState 同一套
    // 约定，见 [SourceListState]）。本页是媒体栈唯一的根页，缓存按仓库实例
    // 寄存（一个 App 一份仓库）。
    val state = rememberSourceListState(repo)

    // 卡片副标题（当前线路别名）和库统计：先读缓存立即显示，再在后台刷新。
    val context = LocalContext.current
    val cacheDir = remember(context) { context.cacheDir.absolutePath }
    // 「最后播放」磁盘快照：与库统计同一套 cache-first 思路（统计缓存在核心
    // stats.rs，这里按源聚合的展示数据缓存在应用侧）。
    val lastPlayedStore = remember(context) { LastPlayedStore.forContext(context) }
    val scope = rememberCoroutineScope()
    val discover = remember(context) { DiscoverPrefs(context) }
    val syncJson = remember { Json { encodeDefaults = true; explicitNulls = false } }

    // 网盘账号资料卡：只缓存展示字段（头像 Base64 / 昵称 / 会员 / 容量），离线失败保留旧值并给提示。
    // 资料按源取一次就寄存在 state 里：返回本页不重发（手动刷新按钮才重取）。
    val cloudProfileKey = normalConfigs
        .filter { it.kind == "p115" || it.kind == "quark" }
        .joinToString("|") { "${it.id}:${it.kind}:${it.name}" }
    LaunchedEffect(cloudProfileKey, state.profileTick) {
        // 资料键与刷新计数都没变（从源首页返回）：复用缓存，不重发请求。
        if (state.profilesLoadedKey == cloudProfileKey &&
            state.profilesLoadedTick == state.profileTick
        ) {
            return@LaunchedEffect
        }
        val targets = normalConfigs.filter { it.kind == "p115" || it.kind == "quark" }
        val live = targets.mapTo(mutableSetOf()) { it.id }
        state.cloudProfiles = state.cloudProfiles.filterKeys { it in live }
        state.cloudProfileErrors = state.cloudProfileErrors.filterKeys { it in live }
        // 刷新计数记发请求时的快照：响应在飞期间用户再点刷新，这一轮
        // 旧结果不能冒充新一轮的（与 CloudFolderScreen.fetchPage 同一约定）。
        val tickAtRequest = state.profileTick
        val refresh = tickAtRequest > 0
        // 各源并发拉资料、完成一个点亮一个（与 TV 逐卡拉取同口径）；
        // 串行 await 会让整页资料时间变成各源网络耗时之和。
        repo.catalog.profiles(refresh) { id, result ->
            result.onSuccess {
                state.cloudProfiles = state.cloudProfiles + (id to it)
                state.cloudProfileErrors = state.cloudProfileErrors - id
            }.onFailure {
                state.cloudProfileErrors = state.cloudProfileErrors + (id to "账号资料暂时无法刷新")
            }
        }
        state.profilesLoadedKey = cloudProfileKey
        state.profilesLoadedTick = tickAtRequest
    }

    fun scrape(config: SourceConfig) {
        // 源级刮削按批跑完整个库；同一条应用内通知刷新进度，不排队刷屏。
        DvToasts.show("正在刮削「${config.name}」…")
        scope.launch {
            var offset = 0
            var total = 0
            var scraped = 0
            var skipped = 0
            while (true) {
                val payload = buildJsonObject {
                    put("config", syncJson.encodeToJsonElement(SourceConfig.serializer(), config))
                    put("online", config.onlineScrape)
                    put("tmdbApiKey", discover.tmdbApiKey)
                    put("language", "zh-CN")
                    put("proxy", discover.tmdbProxy)
                    put("offset", offset)
                    put("limit", 200)
                }
                val result = withContext(Dispatchers.IO) {
                    Native.scrapeSource(payload.toString())
                }
                val root = runCatching {
                    syncJson.parseToJsonElement(result).jsonObject
                }.getOrNull()
                if (root?.get("ok")?.jsonPrimitive?.booleanOrNull != true) {
                    val error = root?.get("error")?.jsonPrimitive?.content ?: "刮削失败"
                    DvToasts.show(error, DvToastDuration.LONG_MS)
                    return@launch
                }
                val data = root["data"]?.jsonObject
                total = data?.get("total")?.jsonPrimitive?.intOrNull ?: total
                scraped += data?.get("scraped")?.jsonPrimitive?.intOrNull ?: 0
                skipped += data?.get("skipped")?.jsonPrimitive?.intOrNull ?: 0
                val next = data?.get("nextOffset")?.jsonPrimitive?.intOrNull ?: total
                if (data?.get("done")?.jsonPrimitive?.booleanOrNull ?: true) {
                    val text = "已刮削 $scraped 条" +
                        if (skipped > 0) "，跳过 $skipped 条" else ""
                    DvToasts.show(text)
                    return@launch
                }
                DvToasts.show("刮削中 $next/$total…")
                if (next <= offset) {
                    DvToasts.show("刮削失败：批次进度没有前进", DvToastDuration.LONG_MS)
                    return@launch
                }
                offset = next
            }
        }
    }

    val connectedKey = normalConfigs
        .filter { sourceUsable(repo.connections[it.id]) }
        .map { it.id }
        .sorted()
        .joinToString(",")
    // lineNames 也要进 key：只改别名时 id / kind / base / lines 都不变，
    // 不拼进去的话卡片会一直滞留旧别名。按 key 排序保证同一状态拼出同一个串。
    val cardDataKey = normalConfigs.joinToString("|") {
        val names = it.lineNames.entries
            .sortedBy { entry -> entry.key }
            .joinToString(",") { entry -> "${entry.key}=${entry.value}" }
        "${it.id}:${it.kind}:${it.base}:${it.lines.joinToString(",")}:$names"
    } + "#" + connectedKey + "#" + repo.connecting + "#" + repo.reconnecting.size

    LaunchedEffect(cardDataKey) {
        // 配置 / 连接状态都没变（从源首页返回）：统计与线路别名复用缓存，
        // 不再读磁盘快照、不重发统计请求。
        if (state.loadedCardDataKey == cardDataKey) return@LaunchedEffect
        val configs = normalConfigs
        val live = configs.map { it.id }.toSet()
        state.lineNames = state.lineNames.filterKeys { it in live }
        state.sourceCounts = state.sourceCounts.filterKeys { it in live }

        val cached = withContext(Dispatchers.IO) {
            configs.mapNotNull { config ->
                runCatching { DvCore.cachedSourceCounts(config, cacheDir) }
                    .getOrNull()
                    ?.let { config.id to it }
            }
        }
        if (cached.isNotEmpty()) state.sourceCounts = state.sourceCounts + cached

        val names = withContext(Dispatchers.IO) {
            configs
                .filter { SourceAddress.supportsLines(it.kind) }
                .mapNotNull { config ->
                    runCatching { DvCore.inspectLines(config) }
                        .getOrNull()
                        ?.firstOrNull { it.current }
                        ?.let { config.id to it.name }
                }
                .toMap()
        }
        state.lineNames = names

        // 一轮建连 / 重连还没结束就别统计，等状态落定再拉。
        if (repo.connecting || repo.reconnecting.isNotEmpty()) return@LaunchedEffect
        val targets = configs.filter {
            SourceAddress.supportsLines(it.kind) && repo.connections[it.id]?.ok == true
        }
        if (targets.isEmpty()) {
            state.loadedCardDataKey = cardDataKey
            return@LaunchedEffect
        }
        val fresh = coroutineScope {
            targets.map { config ->
                async(Dispatchers.IO) {
                    // 走 repo 的 hub 实例：另起实例重登顶掉浏览在用的 token。
                    runCatching { repo.sourceCounts(config, cacheDir) }
                        .getOrNull()
                        ?.let { config.id to it }
                }
            }.awaitAll()
        }
        state.sourceCounts = state.sourceCounts + fresh.filterNotNull()
        state.loadedCardDataKey = cardDataKey
    }

    // 「最后播放」cache-first：首次组合先读磁盘快照立即显示，不等网络；
    // 连接落定后（首连 / 重连结束 / 从源首页退回本页）再后台刷 records()
    // 并回写快照。一轮建连 / 重连没结束不刷，避免逐条点亮的过程中反复拉；
    // 连接状态进 key：轮末 connecting 翻转时这里会重跑，不会漏掉刷新。
    // 快照只读一次（寄存在 state）；records 刷新是返回本页时的有意重取
    //（播放完回来「最后播放」要跟上）。
    LaunchedEffect(Unit) {
        if (state.snapshotLoaded) return@LaunchedEffect
        val snapshot = withContext(Dispatchers.IO) { lastPlayedStore.load() }
            .filterKeys { !repo.isPrivateSource(it) }
        if (snapshot.isNotEmpty() && state.lastPlayedBySource.isEmpty()) {
            state.lastPlayedBySource = snapshot
        }
        state.snapshotLoaded = true
    }

    // 进本页（含从其它 tab / 源首页返回）补一轮静默健康检查：圆点是启动
    // 建连时的一次性快照，网络变好 / 变差后要能自动反映，不等用户手动
    // 刷新。静默轮不占手动刷新的转圈 / 灰点语义；启动首组合时配置还没
    // 加载（或启动建连在跑），会被 [DvRepository.silentRefresh] 的门跳过。
    // 与下面的 records 刷新 effect 的协同：静默轮轮中置起
    // [DvRepository.silentlyRefreshing]（records 让路）、落定时
    // [DvRepository.silentRevision] +1（records 重跑的触发键）——从播放器
    // 返回（宿主回前台补检查）与进本页两条路都收敛成静默轮落定后恰好
    // 拉一遍 records，不会一轮之内拉两遍。触发键用单调修订号而不是旗标：
    // 快轮次的旗标升起 / 回落可能整个发生在组合未被推进的窗口里，键值
    // 复原、effect 不重跑，这一轮的重拉就丢了。
    LaunchedEffect(Unit) { repo.silentRefresh() }

    LaunchedEffect(
        connectedKey,
        repo.connecting,
        repo.reconnecting,
        repo.silentRevision,
        repo.privacyRevision,
    ) {
        // 任何一轮在跑都不拉；静默轮落定后靠 silentRevision 键变重跑（见上）。
        if (repo.connecting || repo.reconnecting.isNotEmpty() || repo.silentlyRefreshing) {
            return@LaunchedEffect
        }
        val normalIds = repo.normalConfigs.mapTo(mutableSetOf()) { it.id }
        if (normalIds.isEmpty()) {
            state.lastPlayedBySource = emptyMap()
            return@LaunchedEffect
        }
        val records = runCatching { repo.records() }.getOrDefault(emptyList())
            .filter { !repo.isPrivateSource(it.sourceId) }
        val fresh = aggregateLastPlayed(records)
        // 「这轮有回话」= records() 返回了该源的条目。区分两种「没有新值」：
        // 有回话但确实没有 last_played → 清掉旧快照（服务器那边的记录没了
        // 就该跟着没，否则卡片永远停在旧值）；这轮没回话（未连接 / 失败）
        // → 旧值照留，不在网络抖动时把已有数据刷没。
        val answered = records.mapTo(mutableSetOf()) { it.sourceId }
        val live = normalIds
        val merged = withContext(Dispatchers.IO) {
            // 以磁盘快照为底而不是内存状态：内存那份可能还没读到快照。
            val base = lastPlayedStore.load()
            val stale = live.filterTo(mutableSetOf()) { id ->
                repo.connections[id]?.ok == true && id in answered && id !in fresh
            }
            val result = ((base - stale) + fresh).filterKeys { it in live }
            lastPlayedStore.save(result)
            result
        }
        state.lastPlayedBySource = merged
    }

    // 排序只在「连接状态 / 打开记录 / 非隐私配置」变了之后重算，滚动不重排。
    val ordered = remember(normalConfigs, prefs.sort, prefs.openedRevision) {
        when (prefs.sort) {
            LibrarySort.Custom -> normalConfigs
            LibrarySort.Name -> normalConfigs.sortedBy { it.name.lowercase() }
            LibrarySort.Recent -> normalConfigs.sortedWith(
                compareByDescending<SourceConfig> { repo.connections[it.id]?.ok == true }
                    .thenByDescending { prefs.lastOpened(it.id) }
                    .thenBy { it.name.lowercase() },
            )
        }
    }

    // 长按拖动排序：像手机桌面一样实时把同组卡片挤开；拖动期间只改界面预览，
    // 松手时一次写回可见源顺序并切到「自定义」排序（隐私源原下标不动）。
    val reorder = remember(repo) {
        SourceReorderState(
            sameGroup = { a, b ->
                val ka = repo.normalConfigs.firstOrNull { it.id == a }?.kind
                val kb = repo.normalConfigs.firstOrNull { it.id == b }?.kind
                SourceAddress.supportsLines(ka.orEmpty()) == SourceAddress.supportsLines(kb.orEmpty())
            },
            commitOrder = { order ->
                prefs.chooseSort(LibrarySort.Custom)
                repo.reorderVisibleSources(order)
            },
        )
    }
    SideEffect { reorder.updateBaseOrder(ordered.map { it.id }) }
    val previewOrder = reorder.previewOrder
    val shown = remember(ordered, previewOrder) {
        if (previewOrder == null) {
            ordered
        } else {
            val byId = ordered.associateBy { it.id }
            val next = previewOrder.mapNotNull { byId[it] }
            if (next.size == ordered.size) next else ordered
        }
    }

    LaunchedEffect(normalConfigs) {
        reorder.prune(normalConfigs.mapTo(mutableSetOf()) { it.id })
    }

    Column(modifier = modifier.fillMaxSize()) {
        LibraryHeader(
            total = normalConfigs.size,
            connected = normalConfigs.count {
                sourceUsable(repo.connections[it.id])
            },
            trouble = trouble,
            // 转圈 / 「正在连接」覆盖两种在途：启动整表连接与手动重连。
            // 此前只接 `connecting`，手动刷新全程零反馈（按钮不转、文案不变）。
            busy = repo.connecting || repo.reconnecting.isNotEmpty(),
            view = prefs.view,
            sort = prefs.sort,
            onAdd = onAddSource,
            onRefresh = {
                // 全量重连是明确的用户动作，结束必须给回执：此前只有圆点
                // 灰一下，快源下瞬逝，用户感知「点了没反应」。
                scope.launch {
                    val result = repo.refreshAll()
                    if (result.total > 0) {
                        DvToasts.show("已重连 ${result.total} 源 · ${result.succeeded} 成功")
                    }
                }
            },
            onToggleView = {
                // 先清旧版式的矩形再切视图。放在点击回调里保证早于视图状态
                // 变化、也早于新版式布局回写；若改挂声明式副作用，副作用与
                // onGloballyPositioned 回写的先后没有保证，可能误抹新矩形。
                reorder.reset()
                prefs.toggleView()
            },
            onSort = { prefs.chooseSort(it) },
            onTitleLongPress = {
                if (repo.liveHiddenConfigs.isNotEmpty()) onPrivateEntry()
            },
        )

        when {
            normalConfigs.isEmpty() && repo.ready -> {
                EmptySourceHint(onAddSource, Modifier.weight(1f))
            }

            prefs.view == LibraryView.Grid -> LibraryGrid(
                configs = shown,
                repo = repo,
                lineNames = state.lineNames,
                sourceCounts = state.sourceCounts,
                lastPlayedBySource = state.lastPlayedBySource,
                onOpenSource = onOpenSource,
                onReconnect = onReconnect,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                onScrapeSource = { scrape(it) },
                onSwitchLine = onSwitchLine,
                onOpenLines = { lineSheetConfig = it },
                cloudProfiles = state.cloudProfiles,
                cloudProfileErrors = state.cloudProfileErrors,
                onRefreshProfile = { id ->
                    state.profileTick++
                    state.cloudProfileErrors = state.cloudProfileErrors - id
                },
                reorder = reorder,
                scrollState = state.gridScroll,
                modifier = Modifier.weight(1f),
            )

            else -> LibraryList(
                configs = shown,
                repo = repo,
                lineNames = state.lineNames,
                sourceCounts = state.sourceCounts,
                lastPlayedBySource = state.lastPlayedBySource,
                onOpenSource = onOpenSource,
                onReconnect = onReconnect,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                onScrapeSource = { scrape(it) },
                onSwitchLine = onSwitchLine,
                onOpenLines = { lineSheetConfig = it },
                cloudProfiles = state.cloudProfiles,
                cloudProfileErrors = state.cloudProfileErrors,
                onRefreshProfile = { id ->
                    state.profileTick++
                    state.cloudProfileErrors = state.cloudProfileErrors - id
                },
                reorder = reorder,
                scrollState = state.listScroll,
                modifier = Modifier.weight(1f),
            )
        }
    }

    lineSheetConfig?.takeIf { !repo.isPrivateSource(it.id) }?.let { config ->
        LineSheet(
            config = config,
            onDismiss = { lineSheetConfig = null },
            onSwitch = { url ->
                onSwitchLine?.invoke(config, url)
                lineSheetConfig = null
            },
        )
    }
}

// ------------------------------------------------------------------ 头部

@Composable
private fun LibraryHeader(
    total: Int,
    connected: Int,
    trouble: Int,
    busy: Boolean,
    view: LibraryView,
    sort: LibrarySort,
    onAdd: () -> Unit,
    onRefresh: () -> Unit,
    onToggleView: () -> Unit,
    onSort: (LibrarySort) -> Unit,
    onTitleLongPress: () -> Unit = {},
) {
    val p = DvTheme.palette
    // 顶栏是页面 chrome，宽屏也铺满整个窗口（标题贴左、工具条贴右），
    // 不跟着正文收进可读宽度列——否则大屏上顶栏悬在中间、两侧留白像没铺满。
    // 正文（卡片网格/列表）仍按 DvPageInset 收进可读宽度，阅读体验不变。
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = DvSpace.Gutter, end = DvSpace.Gutter, top = 10.dp),
    ) {
        // 标题 + 数量在左，工具条在右，同一行。标题不再垂直居中于胶囊——
        // 那样它的顶边会被压低 6dp，和设置 / 观看页的标题对不齐。用 Top 对齐，
        // 左列自己排「标题 + 数量」，下面的正文从行底（胶囊高度）开始。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val haptic = LocalHapticFeedback.current
                Text(
                    "媒体库",
                    style = DvType.PageTitle,
                    color = p.text,
                    modifier = Modifier.pointerInput(Unit) {
                        detectTapGestures(
                            onLongPress = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onTitleLongPress()
                            },
                        )
                    },
                )
                Text(
                    text = buildString {
                        append("$total 个源")
                        if (total > 0) append(" · $connected 个已连接")
                        if (busy) append(" · 正在连接")
                        else if (trouble > 0) append(" · $trouble 个需要处理")
                    },
                    style = DvType.Micro,
                    color = if (trouble > 0 && !busy) p.warning else p.faint,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            LibraryToolbar(
                view = view,
                sort = sort,
                busy = busy,
                onAdd = onAdd,
                onRefresh = onRefresh,
                onToggleView = onToggleView,
                onSort = onSort,
            )
        }
        // 胶囊底部到正文之间的呼吸；比原来的 12dp 少一点，因为数量行已经在线内。
        Box(Modifier.height(10.dp))
    }
}

@Composable
private fun LibraryToolbar(
    view: LibraryView,
    sort: LibrarySort,
    busy: Boolean,
    onAdd: () -> Unit,
    onRefresh: () -> Unit,
    onToggleView: () -> Unit,
    onSort: (LibrarySort) -> Unit,
) {
    val p = DvTheme.palette
    val shape = CircleShape
    var menu by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (p.isDark) p.glass else Color.White.copy(alpha = 0.72f))
            .border(
                1.dp,
                if (p.isDark) p.glassHighlight else Color.Black.copy(alpha = 0.06f),
                shape,
            )
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ToolbarButton(DvGlyph.Plus, "添加", onAdd)
        ToolbarButton(DvGlyph.Refresh, "重新连接", onRefresh, spinning = busy)
        Box(
            Modifier
                .padding(horizontal = 3.dp)
                .width(1.dp)
                .height(16.dp)
                .background(p.divider),
        )
        ToolbarButton(
            glyph = if (view == LibraryView.Grid) DvGlyph.Grid else DvGlyph.ListRows,
            label = if (view == LibraryView.Grid) "切换到列表" else "切换到网格",
            onClick = onToggleView,
            active = true,
        )
        Box {
            ToolbarButton(DvGlyph.More, "更多", onClick = { menu = true })
            DropdownMenu(
                expanded = menu,
                onDismissRequest = { menu = false },
                containerColor = p.surface,
            ) {
                MenuRow("最近打开", checked = sort == LibrarySort.Recent) {
                    menu = false
                    onSort(LibrarySort.Recent)
                }
                MenuRow("自定义（长按拖动）", checked = sort == LibrarySort.Custom) {
                    menu = false
                    onSort(LibrarySort.Custom)
                }
                MenuRow("名称", checked = sort == LibrarySort.Name) {
                    menu = false
                    onSort(LibrarySort.Name)
                }
            }
        }
    }
}

@Composable
private fun ToolbarButton(
    glyph: DvGlyph,
    label: String,
    onClick: () -> Unit,
    active: Boolean = false,
    spinning: Boolean = false,
) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .then(
                if (active) {
                    Modifier.background(if (p.isDark) Color.White.copy(alpha = 0.10f) else BlackTint)
                } else {
                    Modifier
                },
            )
            .clickableNoRipple(onClick)
            // 图标钮此前没有任何语义标识（读屏说不出、自动化也点不中），
            // 把已有的 label 挂成 contentDescription。
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (spinning) {
            val transition = rememberInfiniteTransition(label = "refresh")
            val angle by transition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
                label = "refreshAngle",
            )
            DvGlyph(glyph, tint = p.accentInk, sizeDp = 15, modifier = Modifier.rotate(angle))
        } else {
            DvGlyph(
                glyph,
                tint = if (active) p.text else p.muted,
                sizeDp = 15,
            )
        }
    }
}

private val BlackTint = Color.Black.copy(alpha = 0.06f)

@Composable
private fun MenuRow(
    label: String,
    checked: Boolean,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    DropdownMenuItem(
        text = {
            Text(
                label,
                style = DvType.Control,
                color = when {
                    danger -> p.danger
                    else -> p.text
                },
            )
        },
        trailingIcon = if (checked) {
            { DvGlyph(DvGlyph.Check, tint = p.accentInk, sizeDp = 14) }
        } else {
            null
        },
        onClick = onClick,
    )
}

@Composable
private fun MenuDivider() {
    val p = DvTheme.palette
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .height(1.dp)
            .background(p.divider),
    )
}

// ------------------------------------------------------------------ 列表 / 网格

@Composable
private fun LibraryGrid(
    configs: List<SourceConfig>,
    repo: DvRepository,
    lineNames: Map<String, String>,
    sourceCounts: Map<String, SourceCounts>,
    lastPlayedBySource: Map<String, Long>,
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onScrapeSource: ((SourceConfig) -> Unit)? = null,
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    onOpenLines: (SourceConfig) -> Unit = {},
    cloudProfiles: Map<String, CatalogProfile> = emptyMap(),
    cloudProfileErrors: Map<String, String> = emptyMap(),
    onRefreshProfile: ((String) -> Unit)? = null,
    reorder: SourceReorderState,
    scrollState: LazyGridState,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val haptics = LocalHapticFeedback.current
    val groups = remember(configs) { groupSources(configs) }
    // 列数按网格自身实际宽度分档（BoxWithConstraints），不依赖可能滞后的
    // LocalDvWindow，保证大屏上卡片加列、铺满整个窗口宽度。
    BoxWithConstraints(modifier = modifier) {
        val columns = when {
            maxWidth >= 1200.dp -> 5
            maxWidth >= 840.dp -> 4
            maxWidth >= 600.dp -> 3
            else -> 2
        }
        LazyVerticalGrid(
            // 滚动状态由调用方寄存（SourceListState）：返回本页不回到顶部。
            state = scrollState,
            columns = GridCells.Fixed(columns),
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { reorder.updateContainer(it.boundsInRoot()) },
        contentPadding = PaddingValues(
            start = DvSpace.Gutter,
            end = DvSpace.Gutter,
            bottom = TabReserve,
        ),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        groups.forEach { group ->
            item(
                key = "group-${group.title}",
                span = { GridItemSpan(maxLineSpan) },
            ) {
                GroupHeading(group.title)
            }
            items(group.sources, key = { it.id }) { config ->
                val conn = repo.connections[config.id]
                val dragging = reorder.draggingId == config.id
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (dragging) Modifier else Modifier.animateItem())
                        .zIndex(if (dragging) 2f else 0f)
                        .onGloballyPositioned { reorder.updateBounds(config.id, it.boundsInRoot()) },
                ) {
                    if (dragging) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clip(RoundedCornerShape(DvRadius.Card))
                                .background(p.accent.copy(alpha = 0.10f))
                                .border(
                                    1.5.dp,
                                    p.accent.copy(alpha = 0.65f),
                                    RoundedCornerShape(DvRadius.Card),
                                ),
                        )
                    }
                    SourceGridCard(
                        config = config,
                        conn = conn,
                        busy = busyOf(repo, config.id, conn),
                        lineName = lineNames[config.id],
                        stats = sourceCounts[config.id],
                        lastPlayed = lastPlayedBySource[config.id],
                        profile = cloudProfiles[config.id],
                        profileError = cloudProfileErrors[config.id],
                        onRefreshProfile = if (config.kind == "p115" || config.kind == "quark") {
                            { onRefreshProfile?.invoke(config.id) }
                        } else null,
                        onClick = {
                            if (sourceUsable(conn)) onOpenSource(config.id) else onReconnect(config.id)
                        },
                        onReconnect = { onReconnect(config.id) },
                        onEdit = { onEditSource(config) },
                        onDelete = { onDeleteSource(config) },
                        onScrape = if (config.kind == "strm") ({ onScrapeSource?.invoke(config) }) else null,
                        hasLines = onSwitchLine != null &&
                            SourceAddress.supportsLines(config.kind) && config.allLines.size > 1,
                        onOpenLines = { onOpenLines(config) },
                        dragModifier = reorder.modifier(config.id, haptics),
                        dragging = dragging,
                        dragOffset = if (dragging) reorder.dragOffset else Offset.Zero,
                    )
                }
            }
        }
    }
    }
}

@Composable
private fun LibraryList(
    configs: List<SourceConfig>,
    repo: DvRepository,
    lineNames: Map<String, String>,
    sourceCounts: Map<String, SourceCounts>,
    lastPlayedBySource: Map<String, Long>,
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onScrapeSource: ((SourceConfig) -> Unit)? = null,
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    onOpenLines: (SourceConfig) -> Unit = {},
    cloudProfiles: Map<String, CatalogProfile> = emptyMap(),
    cloudProfileErrors: Map<String, String> = emptyMap(),
    onRefreshProfile: ((String) -> Unit)? = null,
    reorder: SourceReorderState,
    scrollState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val haptics = LocalHapticFeedback.current
    val groups = remember(configs) { groupSources(configs) }
    LazyColumn(
        // 滚动状态由调用方寄存（SourceListState）：返回本页不回到顶部。
        state = scrollState,
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned { reorder.updateContainer(it.boundsInRoot()) },
        contentPadding = PaddingValues(
            start = DvPageInset,
            end = DvPageInset,
            bottom = TabReserve,
        ),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        groups.forEach { group ->
            item(key = "group-${group.title}") {
                GroupHeading(group.title)
            }
            items(group.sources, key = { it.id }) { config ->
                val conn = repo.connections[config.id]
                val dragging = reorder.draggingId == config.id
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (dragging) Modifier else Modifier.animateItem())
                        .zIndex(if (dragging) 2f else 0f)
                        .onGloballyPositioned { reorder.updateBounds(config.id, it.boundsInRoot()) },
                ) {
                    if (dragging) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .clip(RoundedCornerShape(DvRadius.Card))
                                .background(p.accent.copy(alpha = 0.10f))
                                .border(
                                    1.5.dp,
                                    p.accent.copy(alpha = 0.65f),
                                    RoundedCornerShape(DvRadius.Card),
                                ),
                        )
                    }
                    SourceListRow(
                        config = config,
                        conn = conn,
                        busy = busyOf(repo, config.id, conn),
                        lineName = lineNames[config.id],
                        stats = sourceCounts[config.id],
                        lastPlayed = lastPlayedBySource[config.id],
                        profile = cloudProfiles[config.id],
                        profileError = cloudProfileErrors[config.id],
                        onRefreshProfile = if (config.kind == "p115" || config.kind == "quark") {
                            { onRefreshProfile?.invoke(config.id) }
                        } else null,
                        onClick = {
                            if (sourceUsable(conn)) onOpenSource(config.id) else onReconnect(config.id)
                        },
                        onReconnect = { onReconnect(config.id) },
                        onEdit = { onEditSource(config) },
                        onDelete = { onDeleteSource(config) },
                        onScrape = if (config.kind == "strm") ({ onScrapeSource?.invoke(config) }) else null,
                        hasLines = onSwitchLine != null &&
                            SourceAddress.supportsLines(config.kind) && config.allLines.size > 1,
                        onOpenLines = { onOpenLines(config) },
                        dragModifier = reorder.modifier(config.id, haptics),
                        dragging = dragging,
                        dragOffset = if (dragging) reorder.dragOffset else Offset.Zero,
                    )
                }
            }
        }
    }
}

/** 长按拖动排序的临时状态：像手机桌面一样实时重排同组卡片。
 *
 * 拖动期间只改 [previewOrder]（界面预览），位置由外层 Box 的 `animateItem`
 * 平滑让位；卡片跟随手指平移，当前落点留描边占位；松手才一次写回顺序。
 * 目标用被拖卡片中心（不是触点）判断，跨组卡片不参与换位。
 */
private class SourceReorderState(
    private val sameGroup: (String, String) -> Boolean,
    private val commitOrder: (List<String>) -> Unit,
) {
    private val bounds = mutableMapOf<String, Rect>()
    var draggingId by mutableStateOf<String?>(null)
    var dragOffset by mutableStateOf(Offset.Zero)
    var previewOrder by mutableStateOf<List<String>?>(null)
    private var baseOrder: List<String> = emptyList()
    private var containerBounds: Rect? = null
    private var visualTopLeft = Offset.Zero
    private var layoutTopLeft = Offset.Zero
    private var cardSize = Size.Zero

    fun updateBaseOrder(order: List<String>) {
        if (draggingId == null) baseOrder = order
    }

    fun updateBounds(id: String, rect: Rect) {
        bounds[id] = rect
        if (draggingId == id && (rect.left != layoutTopLeft.x || rect.top != layoutTopLeft.y)) {
            // 重排后卡片实际落位与预测略有偏差时保持手指下的视觉位置不动。
            layoutTopLeft = rect.topLeft
            dragOffset = visualTopLeft - layoutTopLeft
        }
    }

    fun updateContainer(rect: Rect) {
        containerBounds = rect
    }

    /**
     * 剪掉已不存在的 id 的矩形。删源后旧卡不再组合，矩形没人覆写；残留下来
     * 会被拖动中心命中，形成死区。可见源列表变化时调用。
     */
    fun prune(live: Set<String>) {
        val stale = bounds.keys.filterNot { it in live }
        if (stale.isNotEmpty()) stale.forEach { bounds.remove(it) }
        if (draggingId != null && previewOrder?.any { it !in live } == true) {
            reset()
        }
    }

    /**
     * 切视图（网格 ↔ 列表）时全量复位：旧版式的矩形在新版式下全部失效，
     * 新视图组合出的卡会经 onGloballyPositioned 重新写入。调用点在视图
     * 状态变化之前，保证不会误抹新版式刚写好的矩形。
     */
    fun reset() {
        bounds.clear()
        clearingDrag()
    }

    private fun clearingDrag() {
        draggingId = null
        dragOffset = Offset.Zero
        previewOrder = null
        containerBounds = null
        visualTopLeft = Offset.Zero
        layoutTopLeft = Offset.Zero
        cardSize = Size.Zero
    }

    fun modifier(id: String, haptics: HapticFeedback): Modifier = Modifier
        .pointerInput(id) {
            val margin = 8.dp.toPx()
            detectDragGesturesAfterLongPress(
                onDragStart = { _ ->
                    val rect = bounds[id] ?: return@detectDragGesturesAfterLongPress
                    val base = if (id in baseOrder) baseOrder else bounds.keys.toList()
                    if (base.isEmpty()) return@detectDragGesturesAfterLongPress
                    draggingId = id
                    baseOrder = base
                    previewOrder = base
                    visualTopLeft = rect.topLeft
                    layoutTopLeft = rect.topLeft
                    cardSize = rect.size
                    dragOffset = Offset.Zero
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                },
                onDrag = { change, amount ->
                    change.consume()
                    visualTopLeft += amount
                    dragOffset = visualTopLeft - layoutTopLeft
                    hoverTo(id, margin)
                },
                onDragEnd = {
                    val finalOrder = previewOrder
                    val changed = finalOrder != null && finalOrder != baseOrder
                    clearingDrag()
                    if (changed) commitOrder(finalOrder!!)
                },
                onDragCancel = { clearingDrag() },
            )
        }

    private fun hoverTo(id: String, margin: Float) {
        val current = previewOrder ?: return
        val container = containerBounds ?: return
        val center = visualTopLeft + Offset(cardSize.width / 2f, cardSize.height / 2f)
        if (!container.expandedContains(center, margin * 2f)) return
        // 指针落在别的分组卡片上时不做换位，避免跨组拖动把本组卡片甩到边缘。
        val overOther = bounds.any { (key, rect) ->
            key != id && !sameGroup(id, key) && rect.expandedContains(center, margin)
        }
        if (overOther) return
        val rects = bounds.filter { sameGroup(id, it.key) }.values
        if (rects.isEmpty()) return
        val groupOrder = current.filter { sameGroup(id, it) }
        if (groupOrder.size <= 1) return
        // 目标按「网格槽位」而不是最近卡片中心判定：两列网格的行距常小于列距，
        // 拖到末行空白槽时最近中心可能是上一行最后一张卡，导致落不到末尾。
        val rowTops = mutableListOf<Float>()
        rects.forEach { rect ->
            if (rowTops.none { kotlin.math.abs(it - rect.top) <= 4f }) rowTops.add(rect.top)
        }
        rowTops.sort()
        val rowCenters = rowTops.map { top ->
            val members = rects.filter { kotlin.math.abs(it.top - top) <= 4f }
            (top + members.maxOf { it.bottom }) / 2f
        }
        val colLefts = mutableListOf<Float>()
        rects.forEach { rect ->
            if (colLefts.none { kotlin.math.abs(it - rect.left) <= 4f }) colLefts.add(rect.left)
        }
        colLefts.sort()
        val colCenters = colLefts.map { left ->
            val members = rects.filter { kotlin.math.abs(it.left - left) <= 4f }
            (left + members.maxOf { it.right }) / 2f
        }
        val row = rowCenters.indices.minByOrNull { kotlin.math.abs(rowCenters[it] - center.y) } ?: return
        val col = colCenters.indices.minByOrNull { kotlin.math.abs(colCenters[it] - center.x) } ?: return
        val slot = (row * colLefts.size + col).coerceIn(0, groupOrder.lastIndex)
        val targetId = groupOrder[slot]
        if (targetId == id) return
        val from = current.indexOf(id)
        val to = current.indexOf(targetId)
        val targetRect = bounds[targetId] ?: return
        if (from < 0 || to < 0 || from == to) return
        val next = current.toMutableList()
        next.add(to, next.removeAt(from))
        previewOrder = next
        layoutTopLeft = targetRect.topLeft
        // 卡片尺寸不变、槽位已确定时立即更新自身矩形，避免下一帧拖动事件仍按旧槽算目标。
        bounds[id] = Rect(targetRect.topLeft, cardSize)
        dragOffset = visualTopLeft - layoutTopLeft
    }
}

private fun Rect.expandedContains(point: Offset, margin: Float): Boolean =
    point.x >= left - margin &&
        point.x <= right + margin &&
        point.y >= top - margin &&
        point.y <= bottom + margin

private data class SourceGroup(val title: String, val sources: List<SourceConfig>)

/** 媒体服务器在前、本地与网络存储在後；组内保持用户配置顺序。 */
private fun groupSources(configs: List<SourceConfig>): List<SourceGroup> {
    val servers = configs.filter { SourceAddress.supportsLines(it.kind) }
    val storage = configs.filterNot { SourceAddress.supportsLines(it.kind) }
    return buildList {
        if (servers.isNotEmpty()) add(SourceGroup("媒体服务器", servers))
        if (storage.isNotEmpty()) add(SourceGroup("本地与网络存储", storage))
    }
}

@Composable
private fun GroupHeading(title: String) {
    val p = DvTheme.palette
    Text(
        title,
        style = DvType.Caption,
        color = p.faint,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp, start = 2.dp),
    )
}

internal fun busyOf(repo: DvRepository, id: String, conn: SourceConnection?): Boolean =
    (repo.connecting && conn == null) || id in repo.reconnecting

// ------------------------------------------------------------------ 卡片

/**
 * 列表卡小字（计数行）行高上限：真机中文字形（Android 9 CJK fallback 字体、
 * 含字体内边距）自然行高 ~2.5em，显式行盒避免文字把行撑高；列表卡保持 18sp。
 */
private val MetaLineHeight = 18.sp

/**
 * 宫格卡小字（线路行 / 延迟 / 错误 / 最后播放 / 计数）行盒：
 * 11.5sp 字号配 16sp 行高（约 1.4 倍），字形墨迹完整落在行盒内不裁字；
 * 三行 meta 共用同一行盒，跨卡、同卡各位置一致。
 */
private val GridMetaLineHeight = 16.sp

/**
 * 宫格卡 meta 行间距与槽高：
 * 线路行 → 最后播放/资料 → 计数三行按同一节拍排布——行盒 16dp + 上下
 * 行间距 2dp，资料槽高 26dp（单行文字在其中垂直居中，18dp 头像也容得下；
 * 两行资料自然撑高槽，不裁字）。行距 = 16 + 2 + (26-16)/2 = 23dp；
 * 空行按同款式空文本留槽占位不塌，卡高在全状态恒定；错误信息不占槽，
 * inline 在线路行后面（连上了同一位置是延迟）。
 */
private val GridMetaRowGap = 2.dp
private val GridMetaSlotHeight = 16.dp
private val GridProfileSlotHeight = 26.dp

/**
 * 「最后播放 X 前」一行文案。时间源读在最小作用域：回前台校正只重组这一行
 * 文本，不牵动整张卡与网格重组——老设备上过渡期重组会丢渲染层。
 */
@Composable
private fun lastPlayedLabel(lastPlayed: Long): String {
    val now = rememberRelativeTimeNow()
    return "最后播放 ${relativeTime(lastPlayed, now)}"
}

/**
 * 宫格源卡（高度统一）：名称行 + 副标题行固定，最后播放 / 计数
 * 两行各占 [GridMetaSlotHeight] 固定槽——两行都是异步数据（records 快照、
 * 库统计），按用「有数据才画」会让卡高与行位置随数据到达跳动。
 * 现在空行也留槽：卡高恒定、同名行跨卡同一 Y（行没内容也要占位，
 * 位置才统一）。计数行恒有字（缺失显示「—」，与「管理我的媒体」同口径）。
 * 连接错误不占槽：inline 在线路行后面（连上了同一位置显示当前延迟），
 * 错误态与正常态行结构一致、卡高不跳。
 */
@Composable
private fun SourceGridCard(
    config: SourceConfig,
    conn: SourceConnection?,
    busy: Boolean,
    lineName: String?,
    stats: SourceCounts?,
    lastPlayed: Long? = null,
    profile: CatalogProfile? = null,
    profileError: String? = null,
    onRefreshProfile: (() -> Unit)? = null,
    onClick: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onScrape: (() -> Unit)? = null,
    hasLines: Boolean = false,
    onOpenLines: () -> Unit = {},
    dragModifier: Modifier = Modifier,
    dragging: Boolean = false,
    dragOffset: Offset = Offset.Zero,
) {
    val p = DvTheme.palette
    val state = sourceState(conn, busy)
    // 错误摘要在重连期间也显示：整页灰的时候也要能看到失败原因。
    val errorLine = sourceErrorLine(conn)
    val tint = sourceBrandColor(config.kind, p.accent)
    val cardShape = RoundedCornerShape(DvRadius.Card)
    val interaction = remember { MutableInteractionSource() }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(if (dragging) 2f else 0f)
            .graphicsLayer {
                val scale = if (dragging) 1.04f else 1f
                scaleX = scale
                scaleY = scale
                translationX = if (dragging) dragOffset.x else 0f
                translationY = if (dragging) dragOffset.y else 0f
                shadowElevation = if (dragging) 16.dp.toPx() else 0f
                this.shape = cardShape
                clip = false
            }
            .sourceCardSurface(tint, cardShape)
            .then(
                if (dragging) {
                    Modifier.border(1.dp, p.accent.copy(alpha = 0.85f), cardShape)
                } else {
                    Modifier
                },
            )
            .then(if (dragging) Modifier else Modifier.pressScale(interaction, pressed = 0.98f))
            .clickableNoRipple(interaction, onClick)
            .then(dragModifier)
            .padding(10.dp),
    ) {
        // 两列窄卡里把状态点叠到图标右下角、⋯收窄到 28dp，名称最多两行；
        // 避免「MiniSer…」「Debian-…」这种一进页面就被截断的标题。
        Row(verticalAlignment = Alignment.Top) {
            Box {
                SourceConfigIcon(config, 30.dp)
                // 四态点（连接中琥珀色呼吸）替代旧的两态点：手动重连时点
                // 立即有「连接中」反馈，不再只有结果出来才变。
                StateDot(
                    state,
                    size = 8.dp,
                    modifier = Modifier.align(Alignment.BottomEnd),
                    ring = if (p.isDark) Color(0xFF0B0F16) else p.surface,
                    ringWidth = 1.5.dp,
                )
            }
            Spacer(Modifier.width(7.dp))
            Text(
                config.name,
                fontSize = DvType.Control.fontSize,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).heightIn(min = 34.dp),
            )
            SourceMenu(
                state = state,
                hit = 28.dp,
                glyphSize = 13,
                onReconnect = onReconnect,
                onEdit = onEdit,
                onDelete = onDelete,
                onScrape = onScrape,
                hasLines = hasLines,
                onOpenLines = if (hasLines) onOpenLines else null,
                onRefreshProfile = onRefreshProfile,
            )
        }

        Spacer(Modifier.height(8.dp))

        val subtitle = lineName ?: shortAddress(config.base)
        val latency = conn?.latencyMs
        // 延迟跟线路同一行：线路名占剩余宽度、可省略，延迟固定在右；没延迟就不画这段。
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (hasLines) {
                LineChip(
                    name = subtitle,
                    count = config.allLines.size,
                    onClick = onOpenLines,
                    modifier = Modifier.weight(1f, fill = false),
                    lineHeight = GridMetaLineHeight,
                )
            } else {
                val customVersion = rememberCustomSourceVersion(config)
                Text(
                    when {
                        config.kind == "custom" -> customVersion ?: "自定义源"
                        SourceAddress.supportsLines(config.kind) -> subtitle
                        else -> sourceSubtitle(config.kind, config.base, config.paths)
                    },
                    fontSize = DvType.Micro.fontSize,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = GridMetaLineHeight,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            // 线路后面跟状态后缀：连上了显示当前延迟；
            // 失败时同一位置显示错误信息，不再单占一行。两段都按剩余宽度
            // 均分（weight fill=false）：线路名可省略、错误末尾省略，
            // 整行不换行。
            if (conn?.ok == true && latency != null) {
                Spacer(Modifier.width(5.dp))
                Text(
                    latencyLabel(latency),
                    fontSize = DvType.Micro.fontSize,
                    color = p.muted,
                    maxLines = 1,
                    lineHeight = GridMetaLineHeight,
                    modifier = Modifier.weight(1f, fill = false),
                )
            } else if (conn?.offlineIndex == true) {
                Spacer(Modifier.width(5.dp))
                Text(
                    sourceOfflineIndexText(conn) ?: "网盘离线，仅可浏览本机索引",
                    fontSize = DvType.Micro.fontSize,
                    color = p.warning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = GridMetaLineHeight,
                    modifier = Modifier.weight(1f, fill = false),
                )
            } else if (errorLine != null) {
                Spacer(Modifier.width(5.dp))
                Text(
                    errorLine,
                    fontSize = DvType.Micro.fontSize,
                    color = p.danger,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = GridMetaLineHeight,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
        }
        // 最后播放 / 计数两行各占槽（只设下限、行高自然）：空行也留槽占位，
        // 同名行跨卡同一 Y（有 / 没最后播放、正常 / 出错态位置都统一），
        // 卡高全状态恒定。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = GridMetaRowGap)
                .heightIn(min = GridProfileSlotHeight),
            contentAlignment = Alignment.CenterStart,
        ) {
            // 网盘卡片优先显示账号资料摘要（头像/昵称/会员/容量/提示）；其它源保留「最后播放」。
            val profileLine = cloudProfileSummary(config, profile, profileError)
            val avatarProfile = profile?.takeIf { (config.kind == "p115" || config.kind == "quark") && it.avatar.isNotBlank() }
            if (avatarProfile != null && profileLine != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CloudProfileAvatar(avatarProfile, 18.dp)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        profileLine,
                        fontSize = DvType.Micro.fontSize,
                        color = if (profileError != null) p.warning else p.faint,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = GridMetaLineHeight,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            } else {
                Text(
                    profileLine ?: if (lastPlayed != null && lastPlayed > 0) {
                        lastPlayedLabel(lastPlayed)
                    } else {
                        ""
                    },
                    fontSize = DvType.Micro.fontSize,
                    color = if (profileError != null) p.warning else p.faint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = GridMetaLineHeight,
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = GridMetaRowGap)
                .heightIn(min = GridMetaSlotHeight),
        ) {
            // 库统计：没加载出来显示「—」（与「管理我的媒体」同口径）。
            CountsLine(stats, placeholder = "—", lineHeight = GridMetaLineHeight)
        }
    }
}

@Composable
private fun SourceListRow(
    config: SourceConfig,
    conn: SourceConnection?,
    busy: Boolean,
    lineName: String?,
    stats: SourceCounts?,
    lastPlayed: Long? = null,
    profile: CatalogProfile? = null,
    profileError: String? = null,
    onRefreshProfile: (() -> Unit)? = null,
    onClick: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onScrape: (() -> Unit)? = null,
    hasLines: Boolean = false,
    onOpenLines: () -> Unit = {},
    dragModifier: Modifier = Modifier,
    dragging: Boolean = false,
    dragOffset: Offset = Offset.Zero,
) {
    val p = DvTheme.palette
    val state = sourceState(conn, busy)
    // 错误摘要在重连期间也显示：整页灰的时候也要能看到失败原因。
    val errorLine = sourceErrorLine(conn)
    val tint = sourceBrandColor(config.kind, p.accent)
    val cardShape = RoundedCornerShape(DvRadius.Card)
    val interaction = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .zIndex(if (dragging) 2f else 0f)
            .graphicsLayer {
                val scale = if (dragging) 1.02f else 1f
                scaleX = scale
                scaleY = scale
                translationX = if (dragging) dragOffset.x else 0f
                translationY = if (dragging) dragOffset.y else 0f
                shadowElevation = if (dragging) 14.dp.toPx() else 0f
                this.shape = cardShape
                clip = false
            }
            .sourceCardSurface(tint, cardShape)
            .then(
                if (dragging) {
                    Modifier.border(1.dp, p.accent.copy(alpha = 0.85f), cardShape)
                } else {
                    Modifier
                },
            )
            .then(if (dragging) Modifier else Modifier.pressScale(interaction, pressed = 0.98f))
            .clickableNoRipple(interaction, onClick)
            .then(dragModifier)
            .padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceConfigIcon(config, 36.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                config.name,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val subtitle = lineName ?: shortAddress(config.base)
            val latency = conn?.latencyMs
            // 延迟跟线路同一行：线路名占剩余宽度、可省略，延迟固定在右；没延迟就不画这段。
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 3.dp),
            ) {
                if (hasLines) {
                    LineChip(
                        name = subtitle,
                        count = config.allLines.size,
                        onClick = onOpenLines,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                } else {
                    Text(
                        if (SourceAddress.supportsLines(config.kind)) subtitle
                        else sourceSubtitle(config.kind, config.base, config.paths),
                        fontSize = DvType.Micro.fontSize,
                        color = p.faint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                // 线路后面跟状态后缀（与宫格卡同规则）：
                // 连上了这个位置是当前延迟，失败时是错误文案；整行不换行。
                if (conn?.ok == true && latency != null) {
                    Spacer(Modifier.width(5.dp))
                    Text(
                        latencyLabel(latency),
                        fontSize = DvType.Micro.fontSize,
                        color = p.muted,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                } else if (conn?.offlineIndex == true) {
                    Spacer(Modifier.width(5.dp))
                    Text(
                        sourceOfflineIndexText(conn) ?: "网盘离线，仅可浏览本机索引",
                        fontSize = DvType.Micro.fontSize,
                        color = p.warning,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                } else if (errorLine != null) {
                    Spacer(Modifier.width(5.dp))
                    Text(
                        errorLine,
                        fontSize = DvType.Micro.fontSize,
                        color = p.danger,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
            // 网盘卡片显示账号摘要；其它源保留「最后播放 X 前」（没记录整行不画）。
            val profileLine = cloudProfileSummary(config, profile, profileError)
            if (profileLine != null) {
                val avatarProfile = profile?.takeIf {
                    (config.kind == "p115" || config.kind == "quark") && it.avatar.isNotBlank()
                }
                Row(
                    modifier = Modifier.padding(top = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (avatarProfile != null) {
                        CloudProfileAvatar(avatarProfile, 20.dp)
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(
                        profileLine,
                        fontSize = DvType.Micro.fontSize,
                        color = if (profileError != null) p.warning else p.faint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            } else if (lastPlayed != null && lastPlayed > 0) {
                Text(
                    lastPlayedLabel(lastPlayed),
                    fontSize = DvType.Micro.fontSize,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
        CountsLine(
            stats,
            alignEnd = true,
            modifier = Modifier.padding(start = 8.dp),
        )
        StateDot(state, size = 6.dp, modifier = Modifier.padding(start = 6.dp))
        SourceMenu(
            state = state,
            hit = 32.dp,
            glyphSize = 15,
            onReconnect = onReconnect,
            onEdit = onEdit,
            onDelete = onDelete,
            hasLines = hasLines,
            onOpenLines = if (hasLines) onOpenLines else null,
            onRefreshProfile = onRefreshProfile,
        )
    }
}

/** 「电影:5234  剧集:859」；没有统计时默认整行不画，不放 0 占位。
 *  [placeholder]：统计缺失时改显示它（宫格卡恒占一行、配定高卡
 *  统一卡高）；null = 旧行为整行不画，列表卡沿用。 */
@Composable
private fun CountsLine(
    stats: SourceCounts?,
    alignEnd: Boolean = false,
    placeholder: String? = null,
    modifier: Modifier = Modifier,
    lineHeight: TextUnit = MetaLineHeight,
) {
    val p = DvTheme.palette
    val text = stats?.displayText ?: placeholder ?: return
    Text(
        text,
        fontSize = DvType.Micro.fontSize,
        color = p.muted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        lineHeight = lineHeight,
        textAlign = if (alignEnd) androidx.compose.ui.text.style.TextAlign.End else null,
        modifier = modifier,
    )
}

/** 卡片底：深色是「比页面亮一档 + 左上角一团源色」，浅色是白卡 + 更淡的源色。 */
@Composable
internal fun Modifier.sourceCardSurface(tint: Color, shape: RoundedCornerShape): Modifier {
    val p = DvTheme.palette
    val tintAlpha = if (p.isDark) 0.26f else 0.12f
    val top = if (p.isDark) Color(0xFF0B0F16) else Color.White
    val bottom = if (p.isDark) Color(0xFF0A0D14) else p.surface
    val line = if (p.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f)
    return this
        .clip(shape)
        .drawBehind {
            drawRect(Brush.verticalGradient(listOf(top, bottom)))
            drawRect(
                Brush.radialGradient(
                    colors = listOf(tint.copy(alpha = tintAlpha), Color.Transparent),
                    center = Offset.Zero,
                    radius = size.maxDimension * 1.05f,
                ),
            )
            // 顶边 1dp 高光：中间亮、两头淡，像一片玻璃的棱。
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(
                        Color.Transparent,
                        Color.White.copy(alpha = if (p.isDark) 0.14f else 0.55f),
                        Color.Transparent,
                    ),
                ),
                size = Size(size.width, 1.dp.toPx()),
            )
        }
        .border(1.dp, line, shape)
}

@Composable
internal fun StateDot(
    state: SourceState,
    size: Dp,
    modifier: Modifier = Modifier,
    ring: Color = Color.Transparent,
    ringWidth: Dp = 2.dp,
) {
    val p = DvTheme.palette
    val color = when (state) {
        SourceState.Connected -> p.success
        SourceState.Connecting -> p.warning
        SourceState.Failed -> p.danger
        SourceState.Idle -> p.faint
    }
    val alpha = if (state == SourceState.Connecting) {
        val transition = rememberInfiniteTransition(label = "dot")
        val v by transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "dotAlpha",
        )
        v
    } else {
        1f
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
            .border(ringWidth, ring, CircleShape),
    )
}

/** 卡片上的当前线路胶囊：`别名 · N 条 · ⌄`，点开线路选择器。 */
@Composable
private fun LineChip(
    name: String,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    lineHeight: TextUnit = DvType.Micro.lineHeight,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(DvRadius.Badge))
            .clickableNoRipple(onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name,
            style = DvType.Micro,
            lineHeight = lineHeight,
            color = p.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            " · $count 条",
            style = DvType.Micro,
            lineHeight = lineHeight,
            color = p.faint,
        )
        Spacer(Modifier.width(2.dp))
        DvGlyph(DvGlyph.ChevronDown, tint = p.faint, sizeDp = 8)
    }
}

/** 网盘账号头像：核心返回的 Base64 直接解码显示，不落盘；失败回退首字。 */
@Composable
private fun CloudProfileAvatar(profile: CatalogProfile, size: Dp) {
    val p = DvTheme.palette
    val bitmap = remember(profile.avatar) {
        if (profile.avatar.isBlank()) null else runCatching {
            val bytes = Base64.decode(profile.avatar.substringAfterLast(',', profile.avatar), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(p.surfaceAlt),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                profile.displayName.trim().take(1).ifBlank { "网" },
                fontSize = DvType.Micro.fontSize,
                color = p.muted,
            )
        }
    }
}

/** 网盘卡片一行摘要：昵称/userId · 会员 · 容量；失败时显示提示。 */
private fun cloudProfileSummary(
    config: SourceConfig,
    profile: CatalogProfile?,
    error: String?,
): String? {
    if (config.kind != "p115" && config.kind != "quark") return null
    if (error != null) return error
    if (profile == null) return null
    return buildString {
        profile.displayName.takeIf { it.isNotBlank() }?.let { append(it) }
        profile.membership.takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append(" · ")
            append(it)
        }
        val total = profile.total
        val used = profile.used
        if (total != null && total > 0 && used != null) {
            if (isNotEmpty()) append(" · ")
            append("${com.dvplayer.data.CloudNodes.formatSize(used)} / ${com.dvplayer.data.CloudNodes.formatSize(total)}")
        }
        profile.warning.takeIf { it.isNotBlank() }?.let {
            if (isNotEmpty()) append(" · ")
            append(it)
        }
    }.ifEmpty { null }
}

/** 去掉协议，只留 host:port；卡片上不重复写 https://。 */
private fun shortAddress(raw: String): String = raw.trim()
    .removePrefix("https://")
    .removePrefix("http://")
    .trimEnd('/')

/** 延迟措辞与线路弹层一致：不足 1 ms 显示 <1 ms。 */
private fun latencyLabel(ms: Long): String = if (ms < 1) "<1 ms" else "$ms ms"

/** 卡片右上角的 ⋯：打开 / 重连 / 编辑 / 删除。 */
@Composable
private fun SourceMenu(
    state: SourceState,
    hit: Dp,
    glyphSize: Int,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    /** STRM 库才有手动刮削。 */
    onScrape: (() -> Unit)? = null,
    /** 多于一条线路时才显示「切换线路」。 */
    hasLines: Boolean = false,
    onOpenLines: (() -> Unit)? = null,
    /** 网盘源刷新账号资料。 */
    onRefreshProfile: (() -> Unit)? = null,
) {
    val p = DvTheme.palette
    var expanded by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(hit)
                .clip(CircleShape)
                .clickableNoRipple { expanded = true },
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(DvGlyph.More, tint = p.faint, sizeDp = glyphSize)
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = p.surface,
        ) {
            MenuRow(if (state == SourceState.Failed) "重试连接" else "重新连接", checked = false) {
                expanded = false
                onReconnect()
            }
            // 多线路：不再在菜单里平铺地址（主副标题会重复），直接开同一个
            // 线路选择器，类型 / 延迟 / 当前线路都在那边看清。
            if (hasLines && onOpenLines != null) {
                MenuDivider()
                MenuRow("切换线路…", checked = false) {
                    expanded = false
                    onOpenLines()
                }
            }
            if (onRefreshProfile != null) {
                MenuDivider()
                MenuRow("刷新账号资料", checked = false) {
                    expanded = false
                    onRefreshProfile()
                }
            }
            if (onScrape != null) {
                MenuDivider()
                MenuRow("刮削并缓存", checked = false) {
                    expanded = false
                    onScrape()
                }
            }
            MenuDivider()
            MenuRow("编辑", checked = false) {
                expanded = false
                onEdit()
            }
            MenuDivider()
            MenuRow("删除", checked = false, danger = true) {
                expanded = false
                onDelete()
            }
        }
    }
}

@Composable
private fun EmptySourceHint(onAddSource: () -> Unit, modifier: Modifier = Modifier) {
    val p = DvTheme.palette
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = DvSpace.Gutter, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        SourceIcon("local", 44.dp)
        Spacer(Modifier.height(10.dp))
        Text("还没有媒体源", style = DvType.SectionTitle, color = p.text)
        Text(
            "添加飞牛影视、Emby、Jellyfin、Plex 或本地文件夹，\n源里的电影和剧集会按库列出来。",
            style = DvType.Caption,
            color = p.faint,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp),
        )
        Spacer(Modifier.height(12.dp))
        Row {
            PrimaryButton("添加", onAddSource, glyph = DvGlyph.Plus)
        }
    }
}

/**
 * 源列表页的展示状态：按仓库实例寄存在组合外面。
 *
 * 媒体栈 AnimatedContent 压栈 / 退栈会把本页移出组合，`remember` 的东西全丢；
 * 照 [CategoryState] 的约定寄存到这里，返回时网盘资料 / 线路别名 / 库统计 /
 * 最后播放 / 滚动位置都保住，不再闪一下空数据。本页是媒体栈唯一的根页
 * （[PhoneRoute.Sources]），一个 App 只有一份仓库，缓存按仓库实例寄存。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class SourceListState {
    /** 网格 / 列表滚动状态：跟卡片一起寄存，返回不回到顶部。 */
    val gridScroll = LazyGridState()
    val listScroll = LazyListState()
    /** 网盘账号资料卡展示字段（头像 / 昵称 / 会员 / 容量）。 */
    var cloudProfiles by mutableStateOf<Map<String, CatalogProfile>>(emptyMap())
    var cloudProfileErrors by mutableStateOf<Map<String, String>>(emptyMap())
    /** 手动刷新资料计数：卡片「刷新」按钮 +1，触发一次强制刷新。 */
    var profileTick by mutableIntStateOf(0)
    /** 已成功取回资料的源集合指纹；与当前一致且计数没变 → 返回不重发。 */
    var profilesLoadedKey: String? = null
    var profilesLoadedTick: Int = -1
    /** sourceId → 当前线路别名。 */
    var lineNames by mutableStateOf<Map<String, String>>(emptyMap())
    /** sourceId → 库统计（电影 / 剧集数）。 */
    var sourceCounts by mutableStateOf<Map<String, SourceCounts>>(emptyMap())
    /** 已完成统计的卡片数据指纹；与当前一致 → 返回不读快照、不重发统计。 */
    var loadedCardDataKey: String? = null
    /** sourceId → 该源最近一次播放的时间（epoch 毫秒）；没有记录就不放 key。 */
    var lastPlayedBySource by mutableStateOf<Map<String, Long>>(emptyMap())
    /** 磁盘快照只读一次。 */
    var snapshotLoaded by mutableStateOf(false)
}

/**
 * 源列表状态缓存：按仓库实例寄存（一个 App 一份仓库）；最多留 8 份，
 * 淘汰的下次进入重取。只在主线程组合里读写，无需加锁。
 */
private val sourceListStates = object : LinkedHashMap<DvRepository, SourceListState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<DvRepository, SourceListState>,
    ): Boolean = size > MAX_CACHED_SOURCE_LIST_STATES
}

private const val MAX_CACHED_SOURCE_LIST_STATES = 8

@Composable
private fun rememberSourceListState(repo: DvRepository): SourceListState =
    remember(repo) {
        sourceListStates.getOrPut(repo) { SourceListState() }
    }
