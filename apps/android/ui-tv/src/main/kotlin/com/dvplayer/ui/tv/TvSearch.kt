package com.dvplayer.ui.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.MediaItem
import com.dvplayer.data.SearchAggregate
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.SearchScopeKinds
import com.dvplayer.data.SearchScopeMember
import com.dvplayer.data.SearchScopeSelection
import com.dvplayer.data.SearchScopes
import com.dvplayer.data.ScopeLibraryItem
import com.dvplayer.data.buildScopeLibraries
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * TV 搜索页：搜索框 + 键盘 + 范围胶囊 + 结果网格。
 *
 * 键盘按设置页「键盘」选项分两档（[LocalTvKeyboardMode]）：屏幕键盘
 * （默认，[TvKeyboard]）/ 系统键盘（设备 IME，[TvImeInput]）；没有可用
 * IME 时回退屏幕键盘并提示。搜索管线两档共用。
 *
 * 双通道搜索：
 * - **服务端通道**（原有管线）：300ms 防抖 → [com.dvplayer.data.DvRepository.discover]，
 *   范围取值（全部 / 单个源 / 单个库 / 自定义聚合）与关闭跨源开关复用
 *   [com.dvplayer.data.SearchScopePrefs] 落盘；部分源失败通过 [DiscoveryResult.errors]
 *   明示——只作行内提示，不顶替空态的「没有找到」主消息（顶替会让「全部零命中」
 *   与「范围停在旧单源」无法区分）；空词只在范围不是「全部」时浏览该范围（避免空词全库扫）。
 * - **本地首字母通道**：hub 就绪后按范围分页拉标题建首字母索引（[TvInitialIndexCache]
 *   进程级缓存，大库到 [INITIAL_INDEX_ITEM_LIMIT] 即停、不全量硬扫）；查询词为纯字母
 *   （[isInitialQuery]）时立即按子序列规则（[matchesInitials]）本地过滤，不等防抖。
 *
 * 合并口径（[mergeSearchResults]）：本地首字母结果在前先出，服务端结果按条目 id
 * 去重后补充在后——两路都不出重复条目（搜索重复条目曾崩过页面）。中文查询 /
 * 拼音键盘上屏的汉字不走本地过滤，仍由服务端通道与键盘候选承担。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TvSearchScreen(search: SearchPrefs, onOpenDetail: (String) -> Unit) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    val context = LocalContext.current
    // 系统键盘档：用户选了且设备有可用 IME 才走 IME；否则回退屏幕键盘。
    val useIme = tvUseSystemKeyboard(LocalTvKeyboardMode.current, tvHasUsableIme(context))
    TvImeFallbackNotice()
    val scopePrefs = repo.searchScopePrefs
    val coroutineScope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var serverResults by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searched by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // 部分源失败的行内提示（计数文案）。与 [error]（整轮失败）分开存：
    // 空态主消息只讲搜索结论，失败提示不得顶替它——否则「搜遍了全部但
    // 零命中」与「范围还停在旧单源」在屏幕上无法区分。
    var failureNote by remember { mutableStateOf<String?>(null) }
    var inputOpen by remember { mutableStateOf(true) }
    var scopeOpen by remember { mutableStateOf(false) }
    var editingAggregate by remember { mutableStateOf<SearchAggregate?>(null) }
    var creatingAggregate by remember { mutableStateOf(false) }
    var scopeLibraries by remember { mutableStateOf<List<ScopeLibraryItem>>(emptyList()) }

    // 输入模式里 BACK 先收键盘 / 范围弹层。
    BackHandler(enabled = inputOpen) { inputOpen = false }

    val sourceIds = remember(repo.configs.toList()) { repo.configs.map { it.id }.toSet() }
    val sourceNames = remember(repo.configs.toList()) {
        repo.configs.associate { it.id to it.name }
    }
    val plan = remember(scopePrefs.selection, scopePrefs.aggregates, scopePrefs.disableCrossSource, sourceIds) {
        scopePrefs.resolve(sourceIds, sourceNames, repo.configs.firstOrNull()?.id)
    }
    val browsingScope = plan.sources.isNotEmpty() || plan.libraries.isNotEmpty() || !plan.crossSource

    LaunchedEffect(scopeOpen, scopePrefs.selection, scopePrefs.aggregates, sourceIds) {
        if (!scopeOpen && scopeLibraries.isNotEmpty()) return@LaunchedEffect
        runCatchingNoCancellation {
            val cloudHome = repo.catalog.home()
            buildScopeLibraries(repo, cloudHome, sourceIds, sourceNames)
        }.onSuccess { scopeLibraries = it }
    }

    // ---------------------------------------------------------- 本地首字母索引
    // 汉字→首字母映射：内置词典构建一次，进程内复用（口径见 [buildCharInitials]）。
    val charInitials = remember { buildCharInitials(PinyinIndex.BUILTIN) }
    // 索引条目：null = 未就绪（hub 没好 / 范围不可用 / 拉取中）。就绪前本地通道
    // 不出结果，行为完全退化为原服务端管线。
    var titleItems by remember { mutableStateOf<List<MediaItem>?>(null) }

    // 索引拉取：hub 就绪后按当前范围分页拉标题，进程级缓存（键 = 范围签名）。
    // 大库不全量硬扫：拉到 [INITIAL_INDEX_ITEM_LIMIT] 或没有更多即停；首页失败
    // 不缓存（下次进页面重试），部分成功缓存已拉到的部分。
    LaunchedEffect(repo.ready, plan) {
        titleItems = null
        if (!repo.ready || plan.empty) return@LaunchedEffect
        val key = initialIndexKey(plan)
        TvInitialIndexCache.get(key)?.let {
            titleItems = it
            return@LaunchedEffect
        }
        val fetched = mutableListOf<MediaItem>()
        var offset = 0
        var cursor: String? = null
        var anyPage = false
        while (fetched.size < INITIAL_INDEX_ITEM_LIMIT) {
            val requestCursor = cursor
            val page = runCatchingNoCancellation {
                repo.discover(
                    query = "",
                    sources = plan.sources,
                    libraries = plan.libraries,
                    offset = if (requestCursor == null) offset else 0,
                    limit = INITIAL_INDEX_PAGE_SIZE,
                    cursor = requestCursor,
                )
            }.getOrNull() ?: break
            anyPage = true
            if (page.items.isEmpty()) break
            fetched += page.items
            val nextCursor = page.nextCursor
            if (nextCursor != null) {
                if (nextCursor == requestCursor) break
                cursor = nextCursor
            } else {
                cursor = null
                offset += page.items.size
            }
            if (!page.more) break
        }
        val deduped = fetched.distinctBy { it.id }
        if (anyPage) TvInitialIndexCache.put(key, deduped)
        titleItems = deduped
    }

    // 本地首字母结果：查询一变即算（无防抖），先于服务端出。
    val localResults = remember(query, titleItems, charInitials) {
        titleItems?.let { filterByInitials(it, query, charInitials) }.orEmpty()
    }
    // 双通道合并：本地在前 + 服务端按 id 去重补充（见 [mergeSearchResults]）。
    val results = remember(localResults, serverResults) {
        mergeSearchResults(localResults, serverResults)
    }

    // 300ms 防抖：每敲一个字都打一次，Emby 上会很慢（同手机侧）。
    LaunchedEffect(query, plan, scopePrefs.selection) {
        val q = query.trim()
        if (q.isEmpty() && !browsingScope) {
            serverResults = emptyList()
            searching = false
            searched = false
            error = null
            failureNote = null
            return@LaunchedEffect
        }
        if (plan.empty) {
            serverResults = emptyList()
            searching = false
            searched = true
            error = "这个范围里还没有可用的媒体库"
            failureNote = null
            return@LaunchedEffect
        }
        serverResults = emptyList()
        searched = false
        searching = true
        delay(300)
        runCatchingNoCancellation {
            repo.discover(q, plan.sources, plan.libraries, 0, 60)
        }.onSuccess { result ->
            // 服务端结果也按 id 去重：同页重复条目会让结果网格 key 冲突崩页。
            serverResults = result.items.distinctBy { it.id }
            error = null
            failureNote = if (result.errors.isNotEmpty()) {
                if (result.errors.size == 1) "有 1 个源没响应" else "有 ${result.errors.size} 个源没响应"
            } else {
                null
            }
        }.onFailure {
            error = it.message
            failureNote = null
        }
        searching = false
        searched = true
        if (q.isNotEmpty()) search.remember(q)
    }

    // 收键盘后的落焦：有结果落第一张卡，没结果落「输入/收起」胶囊。
    val landingFocus = remember { FocusRequester() }
    LaunchedEffect(inputOpen, results.isEmpty()) {
        if (!inputOpen) runCatching { landingFocus.requestFocus() }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // ------------------------------------------------------------ 搜索框
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .background(palette.surface, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DvGlyph(DvGlyph.Search, tint = palette.faint, sizeDp = 15)
                Spacer(Modifier.width(9.dp))
                if (query.isEmpty()) {
                    Text("搜索剧集、电影、演员", color = palette.faint, fontSize = 15.sp)
                } else {
                    Text(
                        query,
                        color = palette.text,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (query.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    TvBarAction(text = "清除") { query = "" }
                }
                Spacer(Modifier.weight(1f))
                TvBarAction(
                    text = if (inputOpen) "收起" else "输入",
                    focusRequester = if (!inputOpen && results.isEmpty()) landingFocus else null,
                    onClick = { inputOpen = !inputOpen },
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvBarAction(text = "范围：${plan.title}") { scopeOpen = true }
                if (scopePrefs.disableCrossSource) {
                    Spacer(Modifier.width(10.dp))
                    Text("跨源聚合已关闭", color = palette.faint, fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(12.dp))

            if (inputOpen) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (useIme) {
                        // 系统键盘档：输入框即搜索词回显（防抖搜索照常随
                        // 输入触发）；「搜索」键收输入态，与屏幕键盘主键同语义。
                        TvImeInput(
                            value = query,
                            onValueChange = { query = it },
                            onDone = { inputOpen = false },
                            modifier = Modifier.widthIn(max = 640.dp),
                            placeholder = "搜索剧集、电影、演员",
                            doneLabel = "搜索",
                        )
                    } else {
                        TvKeyboard(
                            onType = { query += it },
                            onBackspace = { query = query.dropLast(1) },
                            onClear = { query = "" },
                            onSearch = { inputOpen = false },
                            chinese = true,
                        )
                    }
                }
            } else {
                val showHistory = query.isBlank() && !searched && !browsingScope && search.history.isNotEmpty()
                when {
                    showHistory -> HistoryBlock(
                        history = search.history,
                        onPick = { query = it },
                        onClearHistory = { search.clear() },
                    )
                    // 有结果直接上网格：本地首字母结果不等防抖 / 服务端（双通道
                    // 里本地先出），服务端还在跑也不挡结果展示。
                    results.isNotEmpty() -> SearchResultsGrid(results, failureNote, onOpenDetail, landingFocus)
                    searching -> CenterText("搜索中…")
                    // 空态主消息只讲搜索结论；部分源失败降级成下方行内提示，
                    // 不顶替主消息（顶替会让「全部零命中」与「范围停在旧单源」
                    // 在屏幕上无法区分，与手机搜索页同口径）。
                    searched -> Box(
                        Modifier.fillMaxSize().padding(top = 40.dp),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                error ?: if (query.isBlank()) "该范围暂无内容" else "没有找到「$query」",
                                color = if (error != null) palette.danger else palette.faint,
                                fontSize = 14.sp,
                            )
                            failureNote?.let { note ->
                                Text(
                                    note,
                                    color = palette.warning,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                        }
                    }
                    else -> SearchResultsGrid(results, failureNote, onOpenDetail, landingFocus)
                }
            }
        }

        if (scopeOpen) {
            TvScopeDialog(
                planTitle = plan.title,
                libraries = scopeLibraries,
                selection = scopePrefs.selection,
                aggregates = scopePrefs.aggregates,
                disableCrossSource = scopePrefs.disableCrossSource,
                sources = repo.configs.map { it.id to it.name },
                onSelect = {
                    scopePrefs.select(it)
                    scopeOpen = false
                },
                onToggleCross = { enabled ->
                    scopePrefs.chooseDisableCrossSource(!enabled)
                },
                onCreateAggregate = {
                    scopeOpen = false
                    creatingAggregate = true
                },
                onEditAggregate = { aggregate ->
                    scopeOpen = false
                    editingAggregate = aggregate
                },
                onMoveAggregate = { id, delta -> scopePrefs.moveAggregate(id, delta) },
                onDeleteAggregate = { id -> scopePrefs.removeAggregate(id) },
                onDismiss = { scopeOpen = false },
            )
        }
    }

    if (creatingAggregate || editingAggregate != null) {
        TvAggregateEditor(
            repo = repo,
            cloudHome = null,
            libraries = scopeLibraries,
            initial = editingAggregate,
            creating = creatingAggregate,
            onSave = { aggregate ->
                scopePrefs.upsertAggregate(aggregate)
                scopePrefs.select(
                    SearchScopeSelection(
                        kind = SearchScopeKinds.Aggregate,
                        aggregateId = aggregate.id,
                        title = aggregate.name,
                    ),
                )
                creatingAggregate = false
                editingAggregate = null
            },
            onDismiss = {
                creatingAggregate = false
                editingAggregate = null
            },
        )
    }
}

/**
 * 搜索结果网格：计数行（+ 部分源失败的行内提示）+ 海报卡网格。首张卡接落焦
 * 请求器（收键盘后的初始焦点）。
 */
@Composable
private fun SearchResultsGrid(
    results: List<MediaItem>,
    failureNote: String?,
    onOpenDetail: (String) -> Unit,
    landingFocus: FocusRequester,
) {
    val palette = DvTheme.palette
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${results.size} 个结果",
                color = palette.muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            if (failureNote != null) {
                Spacer(Modifier.width(8.dp))
                Text(failureNote!!, color = palette.warning, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 124.dp),
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            // contentPadding 给焦点放大留溢出位：网格裁掉视口外的绘制，边缘卡
            // 聚焦放大（统一 1.06 档）后探出视口会被切环切角（同宫格页口径）。
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
        ) {
            items(results, key = { it.id }) { item ->
                TvPosterCard(
                    item = item,
                    onClick = { onOpenDetail(item.id) },
                    modifier = Modifier.fillMaxWidth(),
                    focusRequester =
                        if (results.firstOrNull()?.id == item.id) landingFocus else null,
                )
            }
        }
    }
}

@Composable
private fun TvScopeDialog(
    planTitle: String,
    libraries: List<ScopeLibraryItem>,
    selection: SearchScopeSelection,
    aggregates: List<SearchAggregate>,
    disableCrossSource: Boolean,
    sources: List<Pair<String, String>>,
    onSelect: (SearchScopeSelection) -> Unit,
    onToggleCross: (Boolean) -> Unit,
    onCreateAggregate: () -> Unit,
    onEditAggregate: (SearchAggregate) -> Unit,
    onMoveAggregate: (String, Int) -> Unit,
    onDeleteAggregate: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    BackHandler(enabled = true) { onDismiss() }
    DialogShell {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text("搜索范围", color = palette.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text("当前：$planTitle", color = palette.faint, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            TvScopeOption(
                text = "所有媒体库",
                selected = selection.kind == SearchScopeKinds.All,
                onClick = { onSelect(SearchScopeSelection()) },
            )
            sources.forEach { (id, name) ->
                TvScopeOption(
                    text = "整个源 · $name",
                    selected = selection.kind == SearchScopeKinds.Source && selection.sourceId == id,
                    onClick = {
                        onSelect(
                            SearchScopeSelection(
                                kind = SearchScopeKinds.Source,
                                sourceId = id,
                                title = name,
                            ),
                        )
                    },
                )
            }
            libraries.forEach { lib ->
                TvScopeOption(
                    text = "库 · ${lib.sourceName} / ${lib.title}${if (lib.cloud) "（网盘）" else ""}",
                    selected = selection.kind == SearchScopeKinds.Library &&
                        selection.libraryId == lib.libraryId && selection.sourceId == lib.sourceId,
                    onClick = {
                        onSelect(
                            SearchScopeSelection(
                                kind = SearchScopeKinds.Library,
                                sourceId = lib.sourceId,
                                libraryId = lib.libraryId,
                                title = "${lib.sourceName} / ${lib.title}",
                            ),
                        )
                    },
                )
            }
            if (aggregates.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("自定义聚合", color = palette.faint, fontSize = 12.sp)
                aggregates.forEach { agg ->
                    TvScopeOption(
                        text = "聚合 · ${agg.name}",
                        selected = selection.kind == SearchScopeKinds.Aggregate &&
                            selection.aggregateId == agg.id,
                        onClick = {
                            onSelect(
                                SearchScopeSelection(
                                    kind = SearchScopeKinds.Aggregate,
                                    aggregateId = agg.id,
                                    title = agg.name,
                                ),
                            )
                        },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(start = 12.dp, bottom = 6.dp)) {
                        TvDialogButton("上移", onClick = { onMoveAggregate(agg.id, -1) })
                        TvDialogButton("下移", onClick = { onMoveAggregate(agg.id, 1) })
                        TvDialogButton("编辑", onClick = { onEditAggregate(agg) })
                        TvDialogButton("删除", color = palette.danger, onClick = { onDeleteAggregate(agg.id) })
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvDialogButton("新建聚合", onClick = onCreateAggregate)
                TvDialogButton(
                    text = if (disableCrossSource) "开启跨源聚合" else "关闭跨源聚合",
                    onClick = { onToggleCross(disableCrossSource) },
                )
                TvDialogButton("关闭", onClick = onDismiss)
            }
            if (disableCrossSource) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "跨源聚合已关闭：搜索只查当前源，聚合范围暂不可用。",
                    color = palette.faint,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun TvScopeOption(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(9.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(if (focused) palette.glass else Color.Transparent, shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text,
            color = if (selected) palette.accentInk else palette.text,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (selected) DvGlyph(DvGlyph.Check, tint = palette.accentInk, sizeDp = 13)
    }
}

@Composable
private fun TvAggregateEditor(
    repo: com.dvplayer.data.DvRepository,
    cloudHome: com.dvplayer.core.CatalogHome?,
    libraries: List<ScopeLibraryItem>,
    initial: SearchAggregate?,
    creating: Boolean,
    onSave: (SearchAggregate) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = DvTheme.palette
    val sourceIds = remember(repo.configs.toList()) { repo.configs.map { it.id }.toSet() }
    val sourceNames = remember(repo.configs.toList()) {
        repo.configs.associate { it.id to it.name }
    }
    var name by remember(initial) { mutableStateOf(initial?.name ?: "我的聚合") }
    val members = remember(initial) {
        mutableStateListOf<SearchScopeMember>().apply {
            initial?.members?.forEach { add(it) }
        }
    }
    var editingName by remember { mutableStateOf(false) }
    val aggregateId = remember(initial) {
        initial?.id ?: SearchScopes.newAggregateId(repo.searchScopePrefs.aggregates)
    }

    fun toggle(member: SearchScopeMember) {
        val index = members.indexOfFirst {
            it.sourceId == member.sourceId && it.libraryId == member.libraryId
        }
        if (index >= 0) members.removeAt(index) else members.add(member)
    }

    fun selected(member: SearchScopeMember): Boolean = members.any {
        it.sourceId == member.sourceId && it.libraryId == member.libraryId
    }

    BackHandler(enabled = true) {
        if (editingName) editingName = false else onDismiss()
    }

    if (editingName) {
        TvInputDialog(
            title = "聚合名称",
            initial = name,
            onConfirm = {
                name = it.trim().ifEmpty { "未命名聚合" }
                editingName = false
            },
            onDismiss = { editingName = false },
            chinese = true,
        )
        return
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 600.dp)
                .heightIn(max = 600.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                if (creating) "新建搜索聚合" else "编辑搜索聚合",
                color = palette.text,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            TvDialogButton(text = "名称：$name", onClick = { editingName = true })
            Spacer(Modifier.height(10.dp))
            Text("勾选参与聚合的源或媒体库", color = palette.faint, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            repo.configs.forEach { cfg ->
                val member = SearchScopeMember(cfg.id, null, cfg.name)
                TvScopeOption(
                    text = "整个源 · ${cfg.name}",
                    selected = selected(member),
                    onClick = { toggle(member) },
                )
            }
            libraries.forEach { lib ->
                val member = SearchScopeMember(lib.sourceId, lib.libraryId, lib.title)
                TvScopeOption(
                    text = "库 · ${lib.sourceName} / ${lib.title}${if (lib.cloud) "（网盘）" else ""}",
                    selected = selected(member),
                    onClick = { toggle(member) },
                )
            }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvDialogButton(
                    "保存",
                    color = palette.accentInk,
                    onClick = {
                        onSave(
                            SearchAggregate(
                                id = aggregateId,
                                name = name.trim().ifEmpty { "未命名聚合" },
                                members = members.toList(),
                            ),
                        )
                    },
                )
                TvDialogButton("取消", onClick = onDismiss)
            }
        }
    }
}

/** 历史词块：标题 + 清空 + 词胶囊（同手机侧「搜索历史」的口径）。 */
@Composable
private fun HistoryBlock(
    history: List<String>,
    onPick: (String) -> Unit,
    onClearHistory: () -> Unit,
) {
    val palette = DvTheme.palette
    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("搜索历史", color = palette.faint, fontSize = 13.sp, modifier = Modifier.weight(1f))
            TvBarAction(text = "清空", onClick = onClearHistory)
        }
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            history.forEach { word ->
                TvPill(text = word, selected = false, onClick = { onPick(word) })
            }
        }
    }
}

@Composable
private fun CenterText(text: String, color: Color? = null) {
    val palette = DvTheme.palette
    Box(Modifier.fillMaxSize().padding(top = 40.dp), contentAlignment = Alignment.TopCenter) {
        Text(text, color = color ?: palette.muted, fontSize = 14.sp)
    }
}
