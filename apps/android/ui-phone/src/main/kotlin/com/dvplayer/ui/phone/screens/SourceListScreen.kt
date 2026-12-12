package com.dvplayer.ui.phone.screens

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DvCore
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import android.widget.Toast
import com.dvplayer.core.Native
import com.dvplayer.core.SourceCounts
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.data.LibrarySort
import com.dvplayer.data.LibraryView
import com.dvplayer.data.SourceAddress
import com.dvplayer.data.SourceState
import com.dvplayer.data.friendlyError
import com.dvplayer.data.sourceBrandColor
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.data.sourceState
import androidx.compose.runtime.rememberCoroutineScope
import com.dvplayer.design.SourceIcon
import com.dvplayer.ui.phone.ui.PrimaryButton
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
 * 两种版式（网格 / 列表）共用同一张卡的数据：品牌图标、名称、类型、上次打开、
 * 库名 + 条目数、状态点、⋯ 菜单。版式只决定排法，不换信息。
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
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val trouble = repo.connections.count { !it.value.ok } +
        (repo.configs.size - repo.connections.size).coerceAtLeast(0)

    // 线路上下文：卡片上的线路胶囊和 ⋯ 菜单都打开同一个弹层。
    var lineSheetConfig by remember { mutableStateOf<SourceConfig?>(null) }

    // 卡片副标题（当前线路别名）和库统计：先读缓存立即显示，再在后台刷新。
    val context = LocalContext.current
    val cacheDir = remember(context) { context.cacheDir.absolutePath }
    val scope = rememberCoroutineScope()
    val discover = remember(context) { DiscoverPrefs(context) }
    val syncJson = remember { Json { encodeDefaults = true; explicitNulls = false } }

    fun scrape(config: SourceConfig) {
        // 源级刮削按批跑完整个库；同一 Toast 更新进度，不排队刷屏。
        val progressToast = Toast.makeText(
            context, "正在刮削「${config.name}」…", Toast.LENGTH_SHORT,
        )
        progressToast.show()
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
                    Toast.makeText(context, error, Toast.LENGTH_LONG).show()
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
                    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
                    return@launch
                }
                progressToast.setText("刮削中 $next/$total…")
                progressToast.show()
                if (next <= offset) {
                    Toast.makeText(context, "刮削失败：批次进度没有前进", Toast.LENGTH_LONG).show()
                    return@launch
                }
                offset = next
            }
        }
    }

    var lineNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var sourceCounts by remember { mutableStateOf<Map<String, SourceCounts>>(emptyMap()) }
    val connectedKey = repo.connections.filterValues { it.ok }.keys.sorted().joinToString(",")
    // lineNames 也要进 key：只改别名时 id / kind / base / lines 都不变，
    // 不拼进去的话卡片会一直滞留旧别名。按 key 排序保证同一状态拼出同一个串。
    val cardDataKey = repo.configs.joinToString("|") {
        val names = it.lineNames.entries
            .sortedBy { entry -> entry.key }
            .joinToString(",") { entry -> "${entry.key}=${entry.value}" }
        "${it.id}:${it.kind}:${it.base}:${it.lines.joinToString(",")}:$names"
    } + "#" + connectedKey + "#" + repo.connecting + "#" + repo.reconnecting.size

    LaunchedEffect(cardDataKey) {
        val configs = repo.configs
        val live = configs.map { it.id }.toSet()
        lineNames = lineNames.filterKeys { it in live }
        sourceCounts = sourceCounts.filterKeys { it in live }

        val cached = withContext(Dispatchers.IO) {
            configs.mapNotNull { config ->
                runCatching { DvCore.cachedSourceCounts(config, cacheDir) }
                    .getOrNull()
                    ?.let { config.id to it }
            }
        }
        if (cached.isNotEmpty()) sourceCounts = sourceCounts + cached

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
        lineNames = names

        // 一轮建连 / 重连还没结束就别统计，等状态落定再拉。
        if (repo.connecting || repo.reconnecting.isNotEmpty()) return@LaunchedEffect
        val targets = configs.filter {
            SourceAddress.supportsLines(it.kind) && repo.connections[it.id]?.ok == true
        }
        if (targets.isEmpty()) return@LaunchedEffect
        val fresh = coroutineScope {
            targets.map { config ->
                async(Dispatchers.IO) {
                    runCatching { DvCore.sourceCounts(config, cacheDir) }
                        .getOrNull()
                        ?.let { config.id to it }
                }
            }.awaitAll()
        }
        sourceCounts = sourceCounts + fresh.filterNotNull()
    }

    // 排序只在「连接状态 / 打开记录 / 配置」变了之后重算，滚动不重排。
    val ordered = remember(repo.configs, prefs.sort, prefs.openedRevision) {
        when (prefs.sort) {
            LibrarySort.Custom -> repo.configs
            LibrarySort.Name -> repo.configs.sortedBy { it.name.lowercase() }
            LibrarySort.Recent -> repo.configs.sortedWith(
                compareByDescending<SourceConfig> { repo.connections[it.id]?.ok == true }
                    .thenByDescending { prefs.lastOpened(it.id) }
                    .thenBy { it.name.lowercase() },
            )
        }
    }

    // 长按拖动排序：只在同组内换位，拖动即切到「自定义」排序并写回配置。
    val reorder = remember(repo) {
        SourceReorderState(
            sameGroup = { a, b ->
                val ka = repo.configs.firstOrNull { it.id == a }?.kind
                val kb = repo.configs.firstOrNull { it.id == b }?.kind
                SourceAddress.supportsLines(ka.orEmpty()) == SourceAddress.supportsLines(kb.orEmpty())
            },
            move = { from, to ->
                prefs.chooseSort(LibrarySort.Custom)
                repo.moveSource(from, to)
            },
        )
    }

    // 删源后旧卡不再组合、矩形没人覆写；残留矩形被拖动指针压住时会调
    // move(id, 已删id)——moveSource 静默 no-op，形成死区。configs 一变就把
    // 已不存在的 id 剪掉。prune 只写 bounds（组合期无人读它），不引发重组；
    // prune 不改 configs，LaunchedEffect 也不会循环触发。
    LaunchedEffect(repo.configs) {
        reorder.prune(repo.configs.mapTo(mutableSetOf()) { it.id })
    }

    Column(modifier = modifier.fillMaxSize()) {
        LibraryHeader(
            total = repo.configs.size,
            connected = repo.connections.count { it.value.ok },
            trouble = trouble,
            connecting = repo.connecting,
            view = prefs.view,
            sort = prefs.sort,
            onAdd = onAddSource,
            onRefresh = { repo.configs.forEach { onReconnect(it.id) } },
            onToggleView = {
                // 先清旧版式的矩形再切视图。放在点击回调里保证早于视图状态
                // 变化、也早于新版式布局回写；若改挂声明式副作用，副作用与
                // onGloballyPositioned 回写的先后没有保证，可能误抹新矩形。
                reorder.reset()
                prefs.toggleView()
            },
            onSort = { prefs.chooseSort(it) },
        )

        when {
            repo.configs.isEmpty() && repo.ready -> {
                EmptySourceHint(onAddSource, Modifier.weight(1f))
            }

            prefs.view == LibraryView.Grid -> LibraryGrid(
                configs = ordered,
                repo = repo,
                lineNames = lineNames,
                sourceCounts = sourceCounts,
                onOpenSource = onOpenSource,
                onReconnect = onReconnect,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                onScrapeSource = { scrape(it) },
                onSwitchLine = onSwitchLine,
                onOpenLines = { lineSheetConfig = it },
                reorder = reorder,
                modifier = Modifier.weight(1f),
            )

            else -> LibraryList(
                configs = ordered,
                repo = repo,
                lineNames = lineNames,
                sourceCounts = sourceCounts,
                onOpenSource = onOpenSource,
                onReconnect = onReconnect,
                onEditSource = onEditSource,
                onDeleteSource = onDeleteSource,
                onScrapeSource = { scrape(it) },
                onSwitchLine = onSwitchLine,
                onOpenLines = { lineSheetConfig = it },
                reorder = reorder,
                modifier = Modifier.weight(1f),
            )
        }
    }

    lineSheetConfig?.let { config ->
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
    connecting: Boolean,
    view: LibraryView,
    sort: LibrarySort,
    onAdd: () -> Unit,
    onRefresh: () -> Unit,
    onToggleView: () -> Unit,
    onSort: (LibrarySort) -> Unit,
) {
    val p = DvTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = DvPageInset, end = DvPageInset, top = 10.dp),
    ) {
        // 标题 + 数量在左，工具条在右，同一行。标题不再垂直居中于胶囊——
        // 那样它的顶边会被压低 6dp，和设置 / 观看页的标题对不齐。用 Top 对齐，
        // 左列自己排「标题 + 数量」，下面的正文从行底（胶囊高度）开始。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "媒体库",
                    style = DvType.PageTitle,
                    color = p.text,
                )
                Text(
                    text = buildString {
                        append("$total 个源")
                        if (total > 0) append(" · $connected 个已连接")
                        if (connecting) append(" · 正在连接")
                        else if (trouble > 0) append(" · $trouble 个需要处理")
                    },
                    style = DvType.Micro,
                    color = if (trouble > 0 && !connecting) p.warning else p.faint,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            LibraryToolbar(
                view = view,
                sort = sort,
                connecting = connecting,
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
    connecting: Boolean,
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
        ToolbarButton(DvGlyph.Refresh, "重新连接", onRefresh, spinning = connecting)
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
            .clickableNoRipple(onClick),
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
                fontSize = 13.sp,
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
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onScrapeSource: ((SourceConfig) -> Unit)? = null,
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    onOpenLines: (SourceConfig) -> Unit = {},
    reorder: SourceReorderState,
    modifier: Modifier = Modifier,
) {
    val window = LocalDvWindow.current
    val columns = when {
        window.wide -> 5
        window.expanded -> 4
        window.medium -> 3
        else -> 2
    }
    val groups = remember(configs) { groupSources(configs) }
    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(
            start = DvPageInset,
            end = DvPageInset,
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
                SourceGridCard(
                    config = config,
                    conn = conn,
                    busy = busyOf(repo, config.id, conn),
                    lineName = lineNames[config.id],
                    stats = sourceCounts[config.id],
                    onClick = {
                        if (conn?.ok == true) onOpenSource(config.id) else onReconnect(config.id)
                    },
                    onReconnect = { onReconnect(config.id) },
                    onEdit = { onEditSource(config) },
                    onDelete = { onDeleteSource(config) },
                    onScrape = if (config.kind == "strm") ({ onScrapeSource?.invoke(config) }) else null,
                    hasLines = onSwitchLine != null &&
                        SourceAddress.supportsLines(config.kind) && config.allLines.size > 1,
                    onOpenLines = { onOpenLines(config) },
                    dragModifier = reorder.modifier(config.id),
                    dragging = reorder.draggingId == config.id,
                )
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
    onOpenSource: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onScrapeSource: ((SourceConfig) -> Unit)? = null,
    onSwitchLine: ((SourceConfig, String) -> Unit)? = null,
    onOpenLines: (SourceConfig) -> Unit = {},
    reorder: SourceReorderState,
    modifier: Modifier = Modifier,
) {
    val groups = remember(configs) { groupSources(configs) }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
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
                SourceListRow(
                    config = config,
                    conn = conn,
                    busy = busyOf(repo, config.id, conn),
                    lineName = lineNames[config.id],
                    stats = sourceCounts[config.id],
                    onClick = {
                        if (conn?.ok == true) onOpenSource(config.id) else onReconnect(config.id)
                    },
                    onReconnect = { onReconnect(config.id) },
                    onEdit = { onEditSource(config) },
                    onDelete = { onDeleteSource(config) },
                    onScrape = if (config.kind == "strm") ({ onScrapeSource?.invoke(config) }) else null,
                    hasLines = onSwitchLine != null &&
                        SourceAddress.supportsLines(config.kind) && config.allLines.size > 1,
                    onOpenLines = { onOpenLines(config) },
                    dragModifier = reorder.modifier(config.id),
                    dragging = reorder.draggingId == config.id,
                )
            }
        }
    }
}

/** 长按拖动排序的临时状态：记录每张卡在根布局里的位置，拖到哪张上就换到哪。
 *
 * 目标变化才 move：move 之后 Lazy 要下一帧才重排并更新 bounds，期间触摸事件
 * （采样率常高于帧率）会多次命中旧矩形的同一目标，没有守卫就会反复换回 /
 * 换过去，最终落位取决于事件与布局的时序。lastTarget 记下最近一次 move 的
 * 目标防重入，拖动手势开始时复位。
 */
private class SourceReorderState(
    private val sameGroup: (String, String) -> Boolean,
    private val move: (String, String) -> Unit,
) {
    private val bounds = mutableStateMapOf<String, Rect>()
    var draggingId by mutableStateOf<String?>(null)
    private var pointer = Offset.Zero
    private var lastTarget: String? = null

    /**
     * 剪掉已不存在的 id 的矩形。删源后旧卡不再组合，矩形没人覆写，残留下来
     * 会被拖动指针压住：move(id, 已删id) 被 moveSource 静默 no-op，形成指针
     * 移不开的死区。repo.configs 变化时调用；只写 bounds，组合期没人读它，
     * 不会引发重组。先收集再删，避免边迭代 SnapshotStateMap 边改。
     */
    fun prune(live: Set<String>) {
        val stale = bounds.keys.filterNot { it in live }
        if (stale.isEmpty()) return
        stale.forEach { bounds.remove(it) }
    }

    /**
     * 切视图（网格 ↔ 列表）时全量复位：旧版式的矩形在新版式下全部失效，
     * 新视图组合出的卡会经 onGloballyPositioned 重新写入。调用点在视图
     * 状态变化之前，保证不会误抹新版式刚写好的矩形。
     */
    fun reset() {
        bounds.clear()
        draggingId = null
        lastTarget = null
        pointer = Offset.Zero
    }

    fun modifier(id: String): Modifier = Modifier
        .onGloballyPositioned { bounds[id] = it.boundsInRoot() }
        .pointerInput(id) {
            detectDragGesturesAfterLongPress(
                onDragStart = { offset ->
                    draggingId = id
                    lastTarget = null
                    pointer = (bounds[id]?.topLeft ?: Offset.Zero) + offset
                },
                onDrag = { change, amount ->
                    change.consume()
                    pointer += amount
                    // 指针压住多个矩形时取中心距指针最近者、同距按 id 定序：
                    // SnapshotStateMap 迭代顺序无保证，firstOrNull 选不出
                    // 稳定目标；「离谁中心近就算谁的」与视觉直觉一致且确定。
                    val target = bounds.entries
                        .filter { it.key != id && it.value.contains(pointer) }
                        .minWith(
                            compareBy(
                                { entry ->
                                    val c = entry.value.center
                                    (pointer.x - c.x) * (pointer.x - c.x) +
                                        (pointer.y - c.y) * (pointer.y - c.y)
                                },
                                { it.key },
                            )
                        )
                        ?.key
                    if (target != null && target != lastTarget && sameGroup(id, target)) {
                        move(id, target)
                        lastTarget = target
                    }
                },
                onDragEnd = { draggingId = null },
                onDragCancel = { draggingId = null },
            )
        }
}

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

@Composable
private fun SourceGridCard(
    config: SourceConfig,
    conn: SourceConnection?,
    busy: Boolean,
    lineName: String?,
    stats: SourceCounts?,
    onClick: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onScrape: (() -> Unit)? = null,
    hasLines: Boolean = false,
    onOpenLines: () -> Unit = {},
    dragModifier: Modifier = Modifier,
    dragging: Boolean = false,
) {
    val p = DvTheme.palette
    val state = sourceState(conn, busy)
    val connected = state == SourceState.Connected
    val tint = sourceBrandColor(config.kind, p.accent)
    val shape = RoundedCornerShape(20.dp)
    val interaction = remember { MutableInteractionSource() }

    // 高度由内容决定：12dp 内衬 + 图标/名称行 + 副标题行 + 计数行，不再设固定高。
    // 两列网格卡宽约 160–200dp，自然高度落在 ~96–112dp，横扁比例。
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val scale = if (dragging) 1.04f else 1f
                scaleX = scale
                scaleY = scale
            }
            .sourceCardSurface(tint, shape)
            .pressScale(interaction, pressed = 0.98f)
            .clickableNoRipple(interaction, onClick)
            .then(dragModifier)
            .padding(12.dp),
    ) {
        // 图标、名称、状态点、⋯ 同一行且垂直居中：点与标题文字的视觉中心
        // 落在同一水平线上（图标槽 32dp 是行高的基准）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            SourceIcon(config.kind, 32.dp)
            Spacer(Modifier.width(7.dp))
            Text(
                config.name,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            CardOnlineDot(connected)
            SourceMenu(
                state = state,
                hit = 30.dp,
                glyphSize = 13,
                onReconnect = onReconnect,
                onEdit = onEdit,
                onDelete = onDelete,
                onScrape = onScrape,
                hasLines = hasLines,
                onOpenLines = if (hasLines) onOpenLines else null,
            )
        }

        Spacer(Modifier.height(8.dp))

        val subtitle = lineName ?: shortAddress(config.base)
        if (hasLines) {
            LineChip(
                name = subtitle,
                count = config.allLines.size,
                fontSize = 9.5.sp,
                onClick = onOpenLines,
            )
        } else {
            Text(
                if (SourceAddress.supportsLines(config.kind)) subtitle
                else sourceSubtitle(config.kind, config.base, config.paths),
                fontSize = 9.5.sp,
                color = p.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(6.dp))

        CountsLine(stats, fontSize = 9.5.sp)
        if (state == SourceState.Failed) {
            // 网格卡只有 ~130dp 宽：完整错误一行放不下，取逗号前那半句，
            // 后半句是操作提示，放列表 / 点一下重试里说。
            Text(
                friendlyError(conn?.error).substringBefore('，'),
                fontSize = 9.5.sp,
                color = p.danger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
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
    onClick: () -> Unit,
    onReconnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onScrape: (() -> Unit)? = null,
    hasLines: Boolean = false,
    onOpenLines: () -> Unit = {},
    dragModifier: Modifier = Modifier,
    dragging: Boolean = false,
) {
    val p = DvTheme.palette
    val state = sourceState(conn, busy)
    val connected = state == SourceState.Connected
    val tint = sourceBrandColor(config.kind, p.accent)
    val shape = RoundedCornerShape(20.dp)
    val interaction = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer {
                val scale = if (dragging) 1.02f else 1f
                scaleX = scale
                scaleY = scale
            }
            .sourceCardSurface(tint, shape)
            .pressScale(interaction, pressed = 0.98f)
            .clickableNoRipple(interaction, onClick)
            .then(dragModifier)
            .padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceIcon(config.kind, 36.dp)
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
            if (hasLines) {
                LineChip(
                    name = subtitle,
                    count = config.allLines.size,
                    fontSize = 10.sp,
                    onClick = onOpenLines,
                    modifier = Modifier.padding(top = 3.dp),
                )
            } else {
                Text(
                    if (SourceAddress.supportsLines(config.kind)) subtitle
                    else sourceSubtitle(config.kind, config.base, config.paths),
                    fontSize = 10.sp,
                    color = p.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            if (state == SourceState.Failed) {
                Text(
                    "连接失败 · 点一下重试",
                    fontSize = 10.sp,
                    color = p.danger,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
        CountsLine(
            stats,
            fontSize = 9.5.sp,
            alignEnd = true,
            modifier = Modifier.padding(start = 8.dp),
        )
        CardOnlineDot(connected, modifier = Modifier.padding(start = 6.dp))
        SourceMenu(
            state = state,
            hit = 32.dp,
            glyphSize = 15,
            onReconnect = onReconnect,
            onEdit = onEdit,
            onDelete = onDelete,
            hasLines = hasLines,
            onOpenLines = if (hasLines) onOpenLines else null,
        )
    }
}

/** 在线点：绿 = 已连接，灰 = 未连接 / 连接中；不画红色警示。
 *  垂直落位由调用方经 [modifier] 决定：网格卡与列表卡都不传偏移，
 *  两视图都靠行内 CenterVertically 与标题 / 计数 / ⋯ 同光心线。 */
@Composable
private fun CardOnlineDot(connected: Boolean, modifier: Modifier = Modifier) {
    val p = DvTheme.palette
    Box(
        modifier
            .size(6.dp)
            .clip(CircleShape)
            .background(if (connected) p.success else p.faint),
    )
}

/** 「电影:5234  剧集:859」；没有统计时整行不画，不放 0 占位。 */
@Composable
private fun CountsLine(
    stats: SourceCounts?,
    fontSize: androidx.compose.ui.unit.TextUnit,
    alignEnd: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    val text = stats?.displayText ?: return
    Text(
        text,
        fontSize = fontSize,
        color = p.muted,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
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
            .border(2.dp, ring, CircleShape),
    )
}

/** 卡片上的当前线路胶囊：`别名 · N 条 · ⌄`，点开线路选择器。 */
@Composable
private fun LineChip(
    name: String,
    count: Int,
    fontSize: androidx.compose.ui.unit.TextUnit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickableNoRipple(onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            name,
            fontSize = fontSize,
            color = p.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(
            " · $count 条",
            fontSize = fontSize,
            color = p.faint,
        )
        Spacer(Modifier.width(2.dp))
        DvGlyph(DvGlyph.ChevronDown, tint = p.faint, sizeDp = 8)
    }
}

/** 去掉协议，只留 host:port；卡片上不重复写 https://。 */
private fun shortAddress(raw: String): String = raw.trim()
    .removePrefix("https://")
    .removePrefix("http://")
    .trimEnd('/')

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
