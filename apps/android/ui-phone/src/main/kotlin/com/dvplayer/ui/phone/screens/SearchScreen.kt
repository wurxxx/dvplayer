package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dvplayer.core.MediaItem
import com.dvplayer.core.SearchMeta
import com.dvplayer.data.DvRepository
import com.dvplayer.data.SearchAggregate
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.SearchScopeKinds
import com.dvplayer.data.SearchScopeMember
import com.dvplayer.data.SearchScopePlan
import com.dvplayer.data.SearchScopeSelection
import com.dvplayer.data.SearchScopes
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.screens.cloud.CloudButton
import com.dvplayer.ui.phone.screens.cloud.CloudNotice
import com.dvplayer.ui.phone.screens.cloud.CloudSheet
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.PosterCard
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class ScopeLibraryItem(
    val sourceId: String,
    val sourceName: String,
    val libraryId: String,
    val title: String,
    val cloud: Boolean,
)

private const val SEARCH_LIMIT = 60

/**
 * 聚合搜索：范围条（全部 / 单源 / 单库 / 自定义聚合 / 关闭跨源）持久化在
 * [com.dvplayer.data.SearchScopePrefs]；执行统一走 `hub_discover` 并支持增量
 * 分页与部分源失败提示（不再调用旧 `hub_search`）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(
    repo: DvRepository,
    search: SearchPrefs,
    onOpenDetail: (String) -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var failures by remember { mutableStateOf<List<String>>(emptyList()) }
    var coverage by remember { mutableStateOf<String?>(null) }
    var lastMeta by remember { mutableStateOf<SearchMeta?>(null) }
    var indexStalled by remember { mutableStateOf(false) }
    var hasMore by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var searchOffset by remember { mutableStateOf(0) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var searchGeneration by remember { mutableStateOf(0) }
    var scopeDialog by remember { mutableStateOf(false) }
    var libraries by remember { mutableStateOf<List<ScopeLibraryItem>>(emptyList()) }
    var librariesLoaded by remember { mutableStateOf(false) }
    var aggregateEditor by remember { mutableStateOf<SearchAggregate?>(null) }
    var aggregateCreating by remember { mutableStateOf(false) }
    var selectTick by remember { mutableStateOf(0) }

    val scopePrefs = repo.searchScopePrefs
    val sourceIds = remember(repo.configs) { repo.configs.mapTo(HashSet()) { it.id } }
    val sourceNames = remember(repo.configs) { repo.configs.associate { it.id to it.name } }
    val plan: SearchScopePlan = remember(
        scopePrefs.selection, scopePrefs.aggregates, scopePrefs.disableCrossSource,
        repo.configs, selectTick,
    ) {
        scopePrefs.resolve(
            sourceIds = sourceIds,
            sourceNames = sourceNames,
            lastSourceId = repo.configs.firstOrNull()?.id,
        )
    }
    val browsingAll = plan.sources.isEmpty() && plan.libraries.isEmpty() && plan.crossSource

    suspend fun loadLibrariesIfNeeded() {
        if (librariesLoaded) return
        val server = repo.libraries
            .filter { it.category != "cloud" && it.category != "hidden" }
            .map { lib ->
                ScopeLibraryItem(
                    sourceId = lib.sourceId,
                    sourceName = sourceNames[lib.sourceId] ?: "媒体源",
                    libraryId = lib.id,
                    title = lib.title,
                    cloud = false,
                )
            }
        val cloud = runCatchingNoCancellation { repo.catalog.home() }.getOrNull()?.libraries.orEmpty()
            .flatMap { lib ->
                lib.roots.map { it.source }.distinct().mapNotNull { owner ->
                    if (owner !in sourceIds) null else ScopeLibraryItem(
                        sourceId = owner,
                        sourceName = sourceNames[owner] ?: "媒体源",
                        libraryId = "catalog:${lib.id}",
                        title = lib.name,
                        cloud = true,
                    )
                }
            }
        libraries = server + cloud
        librariesLoaded = true
    }

    LaunchedEffect(repo.catalogRevision) {
        librariesLoaded = false
        libraries = emptyList()
    }
    LaunchedEffect(scopeDialog, repo.catalogRevision) {
        if (scopeDialog) runCatching { loadLibrariesIfNeeded() }
    }

    fun SearchMeta.coverageLabel(stalled: Boolean = false): String? {
        val indexed = indexedCount?.takeIf { it >= 0 }
        val total = totalCount?.takeIf { it >= 0 }
        return buildList {
            if (indexed != null) {
                add(if (total != null) "已索引 $indexed / $total" else "已索引 $indexed 条")
            }
            if (indexing == true) add(if (stalled) "索引未完成" else "正在更新索引")
            if (degraded == true) add("搜索结果可能不完整")
        }.joinToString(" · ").ifEmpty { null }
    }

    suspend fun runSearch(reset: Boolean) {
        val q = query.trim()
        if (!reset && (searching || loadingMore || !hasMore)) return
        val generation = if (reset) {
            searchGeneration++
            searchGeneration
        } else {
            searchGeneration
        }
        if (reset) {
            nextCursor = null
            coverage = null
            lastMeta = null
            indexStalled = false
        }
        val requestCursor = if (reset) null else nextCursor
        val requestOffset = if (reset || requestCursor != null) 0 else searchOffset
        if (q.isEmpty() && browsingAll) {
            results = emptyList()
            searched = false
            error = null
            failures = emptyList()
            hasMore = false
            return
        }
        if (plan.empty) {
            results = emptyList()
            searched = true
            error = null
            failures = emptyList()
            hasMore = false
            return
        }
        if (reset) {
            searching = true
            // 新查询作废进行中的续页：旧续页晚回来时因 generation 不符整段丢弃，
            // 不会走到这里把 loadingMore 置回 false——这里不同步清掉，
            // loadingMore 就会永久卡 true，「加载更多」再也触发不了。
            loadingMore = false
            searched = false
            error = null
            failures = emptyList()
            results = emptyList()
            hasMore = false
            searchOffset = 0
            delay(if (q.isEmpty()) 0 else 280)
            if (generation != searchGeneration) return
            if (q.isNotEmpty()) search.remember(q)
        } else {
            loadingMore = true
        }
        runCatchingNoCancellation {
            repo.discover(
                query = q,
                sources = plan.sources,
                libraries = plan.libraries,
                offset = requestOffset,
                limit = SEARCH_LIMIT,
                cursor = requestCursor,
            )
        }.onSuccess { result ->
            if (generation != searchGeneration) return
            results = if (reset) {
                result.items.distinctBy { it.id }
            } else {
                (results + result.items).distinctBy { it.id }
            }
            searchOffset = requestOffset + SEARCH_LIMIT
            nextCursor = result.nextCursor
            failures = result.errors
            if (result.meta != null) {
                lastMeta = result.meta
                coverage = result.meta?.coverageLabel(stalled = false)
            }
            error = null
            hasMore = result.more && result.items.isNotEmpty()
        }.onFailure { err ->
            if (generation != searchGeneration) return
            error = err.message ?: "搜索失败"
            if (reset) results = emptyList()
            searchOffset = 0
            nextCursor = null
            hasMore = false
        }
        if (generation == searchGeneration) {
            if (reset) {
                searching = false
                searched = true
            } else {
                loadingMore = false
            }
        }
    }

    LaunchedEffect(query, plan, selectTick, repo.catalogRevision) {
        runSearch(reset = true)
    }

    LaunchedEffect(lastMeta?.indexing, indexStalled, query, plan, searchGeneration) {
        val q = query.trim()
        if (q.isEmpty() || lastMeta?.indexing != true || indexStalled) return@LaunchedEffect
        val generation = searchGeneration
        var prev = lastMeta?.indexedCount
        repeat(30) {
            delay(1200)
            if (generation != searchGeneration) return@LaunchedEffect
            val resp = runCatchingNoCancellation {
                repo.discover(
                    query = q,
                    sources = plan.sources,
                    libraries = plan.libraries,
                    offset = 0,
                    limit = SEARCH_LIMIT,
                    cursor = null,
                )
            }.getOrNull()
            if (generation != searchGeneration) return@LaunchedEffect
            if (resp == null) {
                indexStalled = true
                coverage = lastMeta?.coverageLabel(stalled = true)
                return@LaunchedEffect
            }
            if (resp.items.isNotEmpty()) {
                results = resp.items.distinctBy { it.id }
            }
            failures = resp.errors
            nextCursor = resp.nextCursor
            hasMore = resp.more && resp.items.isNotEmpty()
            val meta = resp.meta ?: return@LaunchedEffect
            lastMeta = meta
            val stalled = meta.indexing == true && prev != null && meta.indexedCount != null &&
                meta.indexedCount!! <= prev!!
            coverage = meta.coverageLabel(stalled = stalled)
            if (meta.indexing != true || stalled) {
                indexStalled = stalled
                return@LaunchedEffect
            }
            prev = meta.indexedCount
        }
        if (generation == searchGeneration) {
            indexStalled = true
            coverage = lastMeta?.coverageLabel(stalled = true)
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(LocalDvWindow.current.gridColumns()),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = DvSpace.Gutter,
            end = DvSpace.Gutter,
            bottom = TabReserve,
        ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(modifier = Modifier.padding(top = 10.dp)) {
                Text("搜索", style = DvType.PageTitle, color = p.text)
                Row(
                    modifier = Modifier
                        .padding(top = 11.dp)
                        .widthIn(max = 560.dp)
                        .fillMaxWidth()
                        .height(36.dp)
                        .clip(RoundedCornerShape(DvRadius.Control))
                        .background(p.surface)
                        .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    DvGlyph(DvGlyph.Search, tint = p.faint, sizeDp = 13)
                    Spacer(Modifier.width(7.dp))
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = DvType.Caption.copy(color = p.text),
                        cursorBrush = SolidColor(p.accent),
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            Box {
                                if (query.isEmpty()) {
                                    Text("搜索剧集、电影、演员", style = DvType.Caption, color = p.faint)
                                }
                                inner()
                            }
                        },
                    )
                    if (query.isNotEmpty()) {
                        Text(
                            "清除",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .clickableNoRipple { query = "" },
                        )
                    }
                }
                Row(
                    modifier = Modifier.padding(top = 8.dp).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DvPill(
                        text = "范围：${plan.title}" + if (plan.empty) "（不可用）" else "",
                        selected = true,
                        onClick = { scopeDialog = true },
                    )
                    if (scopePrefs.disableCrossSource) {
                        Text("跨源聚合已关闭", style = DvType.Micro, color = p.faint)
                    }
                }
            }
        }

        if (!searched && search.history.isNotEmpty() && query.isBlank() && browsingAll) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(modifier = Modifier.padding(top = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "搜索历史",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "清空",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier
                                .clip(RoundedCornerShape(DvRadius.Badge))
                                .clickableNoRipple { search.clear() }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    FlowRow(
                        modifier = Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        search.history.forEach { word ->
                            DvPill(word, selected = false, onClick = { query = word })
                        }
                    }
                }
            }
        }

        coverage?.let { label ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(label, style = DvType.Micro, color = p.faint)
            }
        }

        if (plan.empty) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                CloudNotice("这个范围里还没有可用的库 · 换个范围，或先在媒体源里添加库")
            }
        } else if (query.isBlank() && browsingAll) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                CloudNotice("搜索所有媒体库中的内容 · 输入片名、剧名或关键词")
            }
        } else if (searching && results.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                CloudNotice("搜索中…")
            }
        } else if (searched && results.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                // 主消息只讲搜索结论：整体失败报错误，否则「没有找到」。单源失败
                // 不再顶替主消息——全部范围零命中又恰有一个源失败时，整屏只剩该源
                // 报错会和「范围仍停在旧单源」无法区分；降级成行内提示后，
                // 「搜遍了全部」与「哪个源没响应」同屏可见。
                CloudNotice(
                    if (error != null) error!! else "没有找到「$query」",
                    error = error != null,
                )
                if (failures.isNotEmpty()) {
                    Text(
                        failures.joinToString(" · "),
                        style = DvType.Micro,
                        color = p.warning,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
        }

        if (results.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${results.size} 个结果",
                            style = DvType.Micro,
                            color = p.faint,
                            fontWeight = FontWeight.Medium,
                        )
                        if (error != null) {
                            Spacer(Modifier.width(8.dp))
                            Text(error!!, style = DvType.Micro, color = p.warning)
                        }
                    }
                    if (failures.isNotEmpty()) {
                        Text(
                            failures.joinToString(" · "),
                            style = DvType.Micro,
                            color = p.warning,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                }
            }
            items(results, key = { it.id }) { item ->
                PosterCard(
                    item = item,
                    onClick = { onOpenDetail(item.id) },
                    fillWidth = true,
                )
            }
            if (hasMore) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                        CloudButton(
                            text = if (loadingMore) "加载中…" else "加载更多",
                            enabled = !loadingMore,
                            onClick = { scope.launch { runSearch(reset = false) } },
                        )
                    }
                }
            }
        }

        item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.height(10.dp)) }
    }

    if (scopeDialog) {
        SearchScopeSheet(
            repo = repo,
            libraries = libraries,
            plan = plan,
            onDismiss = { scopeDialog = false },
            onChanged = { selectTick++ },
            onEditAggregate = { aggregate ->
                scopeDialog = false
                aggregateCreating = aggregate == null
                aggregateEditor = aggregate ?: SearchAggregate(
                    id = SearchScopes.newAggregateId(scopePrefs.aggregates),
                    name = "",
                )
            },
        )
    }
    val editing = aggregateEditor
    if (editing != null) {
        SearchAggregateEditor(
            repo = repo,
            libraries = libraries,
            initial = editing,
            creating = aggregateCreating,
            onDismiss = { aggregateEditor = null },
            onSaved = { saved ->
                aggregateEditor = null
                scopePrefs.upsertAggregate(saved)
                scopePrefs.select(
                    SearchScopeSelection(
                        kind = SearchScopeKinds.Aggregate,
                        aggregateId = saved.id,
                        title = saved.name,
                    ),
                )
                selectTick++
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchScopeSheet(
    repo: DvRepository,
    libraries: List<ScopeLibraryItem>,
    plan: SearchScopePlan,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    onEditAggregate: (SearchAggregate?) -> Unit,
) {
    val p = DvTheme.palette
    val prefs = repo.searchScopePrefs
    val selection = prefs.selection
    fun pick(next: SearchScopeSelection) {
        prefs.select(next)
        onChanged()
    }
    CloudSheet(title = "搜索范围", onDismiss = onDismiss) {
        Text("当前：${plan.title}", style = DvType.Micro, color = p.muted)
        if (!prefs.disableCrossSource) {
            CloudButton(
                text = "所有媒体库",
                primary = selection.kind == SearchScopeKinds.All,
                onClick = { pick(SearchScopeSelection()) },
            )
        } else {
            Text("跨源聚合已关闭；最多只查当前源。", style = DvType.Micro, color = p.warning)
        }
        FieldLabel("按源搜索")
        repo.configs.forEach { cfg ->
            CloudButton(
                text = "整个源 · ${cfg.name}",
                primary = selection.kind == SearchScopeKinds.Source && selection.sourceId == cfg.id,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    pick(
                        SearchScopeSelection(
                            kind = SearchScopeKinds.Source,
                            sourceId = cfg.id,
                            title = cfg.name,
                        ),
                    )
                },
            )
            val libs = libraries.filter { it.sourceId == cfg.id }
            libs.forEach { lib ->
                CloudButton(
                    text = "    ${lib.title}" + if (lib.cloud) "（网盘）" else "",
                    primary = selection.kind == SearchScopeKinds.Library &&
                        selection.sourceId == lib.sourceId &&
                        selection.libraryId == lib.libraryId,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        pick(
                            SearchScopeSelection(
                                kind = SearchScopeKinds.Library,
                                sourceId = lib.sourceId,
                                libraryId = lib.libraryId,
                                title = lib.title,
                            ),
                        )
                    },
                )
            }
        }
        CloudButton(
            text = if (prefs.disableCrossSource) "允许跨源搜索（关闭中）→ 点击恢复" else "关闭跨源聚合（只查当前源）",
            onClick = {
                prefs.chooseDisableCrossSource(!prefs.disableCrossSource)
                if (!prefs.disableCrossSource && prefs.selection.kind == SearchScopeKinds.All) {
                    prefs.select(
                        SearchScopeSelection(
                            kind = SearchScopeKinds.Source,
                            sourceId = repo.configs.firstOrNull()?.id,
                            title = repo.configs.firstOrNull()?.name,
                        ),
                    )
                }
                onChanged()
            },
        )
        if (!prefs.disableCrossSource) {
            FieldLabel("自定义聚合")
            prefs.aggregates.forEachIndexed { index, aggregate ->
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(DvRadius.Control))
                        .background(
                            if (selection.kind == SearchScopeKinds.Aggregate && selection.aggregateId == aggregate.id) p.accentSoft
                            else p.surfaceAlt
                        )
                        .padding(8.dp),
                ) {
                    Text(
                        aggregate.name,
                        style = DvType.Caption,
                        fontWeight = FontWeight.SemiBold,
                        color = if (selection.kind == SearchScopeKinds.Aggregate && selection.aggregateId == aggregate.id) p.accentInk else p.text,
                    )
                    Text(
                        "${aggregate.members.size} 个成员",
                        style = DvType.Micro,
                        color = p.faint,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CloudButton("选择", onClick = {
                            pick(
                                SearchScopeSelection(
                                    kind = SearchScopeKinds.Aggregate,
                                    aggregateId = aggregate.id,
                                    title = aggregate.name,
                                ),
                            )
                        })
                        CloudButton("编辑", onClick = { onEditAggregate(aggregate) })
                        CloudButton("上移", enabled = index > 0, onClick = {
                            prefs.moveAggregate(aggregate.id, -1); onChanged()
                        })
                        CloudButton("下移", enabled = index < prefs.aggregates.lastIndex, onClick = {
                            prefs.moveAggregate(aggregate.id, 1); onChanged()
                        })
                        CloudButton("删除", onClick = {
                            prefs.removeAggregate(aggregate.id); onChanged()
                        })
                    }
                }
            }
            CloudButton("+ 新建聚合", glyph = DvGlyph.Plus, onClick = { onEditAggregate(null) })
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    val p = DvTheme.palette
    Text(text, style = DvType.CardTitle, color = p.text, modifier = Modifier.padding(top = 6.dp))
}

@Composable
private fun SearchAggregateEditor(
    repo: DvRepository,
    libraries: List<ScopeLibraryItem>,
    initial: SearchAggregate,
    creating: Boolean,
    onDismiss: () -> Unit,
    onSaved: (SearchAggregate) -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var members by remember(initial.id) { mutableStateOf(initial.members) }
    var error by remember { mutableStateOf<String?>(null) }
    fun toggle(member: SearchScopeMember) {
        val index = members.indexOfFirst { it.sourceId == member.sourceId && it.libraryId == member.libraryId }
        members = if (index >= 0) members.filterIndexed { i, _ -> i != index } else members + member
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        title = { Text(if (creating) "新建聚合" else "编辑聚合", style = DvType.SectionTitle, color = p.text) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("名称", style = DvType.Micro) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("包含的库（勾「整个源」表示该源的全部库）", style = DvType.Micro, color = p.muted, modifier = Modifier.padding(top = 8.dp))
                repo.configs.forEach { cfg ->
                    val whole = SearchScopeMember(cfg.id, null, "整个源")
                    val wholeOn = members.any { it.sourceId == cfg.id && it.libraryId == null }
                    Row(
                        Modifier.fillMaxWidth().clickableNoRipple { toggle(whole) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DvGlyph(if (wholeOn) DvGlyph.CheckCircle else DvGlyph.Folder, tint = if (wholeOn) p.accentInk else p.faint, sizeDp = 15)
                        Spacer(Modifier.width(8.dp))
                        Text("整个源 · ${cfg.name}", style = DvType.Caption, color = p.text)
                    }
                    libraries.filter { it.sourceId == cfg.id }.forEach { lib ->
                        val member = SearchScopeMember(lib.sourceId, lib.libraryId, lib.title)
                        val on = members.any { it.sourceId == member.sourceId && it.libraryId == member.libraryId }
                        Row(
                            Modifier.fillMaxWidth().padding(start = 18.dp).clickableNoRipple { toggle(member) }.padding(vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            DvGlyph(if (on) DvGlyph.CheckCircle else DvGlyph.Folder, tint = if (on) p.accentInk else p.faint, sizeDp = 14)
                            Spacer(Modifier.width(8.dp))
                            Text(lib.title + if (lib.cloud) "（网盘）" else "", style = DvType.Caption, color = p.text)
                        }
                    }
                }
                error?.let { Text(it, style = DvType.Micro, color = p.danger) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmed = name.trim()
                if (trimmed.isEmpty()) { error = "请填写聚合名称"; return@TextButton }
                if (members.isEmpty()) { error = "至少选择一个源或库"; return@TextButton }
                onSaved(initial.copy(name = trimmed, members = members.distinctBy { it.sourceId to it.libraryId }))
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
