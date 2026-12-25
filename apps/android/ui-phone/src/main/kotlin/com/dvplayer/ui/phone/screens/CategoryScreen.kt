package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.FilterDefinition
import com.dvplayer.core.Genre
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.appearStagger
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.CloudNodes
import com.dvplayer.data.DvRepository
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.ScreenHeader
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import com.dvplayer.data.runCatchingNoCancellation

private val CategoryOptions = listOf("全部", "剧集", "电影", "风格", "文件夹")

private val SortOptions = listOf(
    "added" to "最近添加",
    "name" to "名称",
    "rating" to "评分",
    "release" to "年份",
)

/** 静默刷新只替换首屏；新首屏优先，旧尾页按 ID 去重，避免 Compose key 冲突。 */
internal fun mergeRefreshedCategoryItems(
    firstPage: List<MediaItem>,
    tail: List<MediaItem>,
): List<MediaItem> = (firstPage + tail).distinctBy { it.id }

/** 静默刷新后的列表与「旧尾页是否保留」判定结果。 */
internal data class SilentRefreshMerge(
    val items: List<MediaItem>,
    val firstPageCount: Int,
    /** false 表示整表换成新首屏，page / hasMore / nextCursor 必须跟着重置。 */
    val keptTail: Boolean,
)

/**
 * 静默刷新（只为跟「已看」角标）拿回新首屏后，决定旧尾页能不能留：
 * - 分页靠不透明游标（旧状态 nextCursor != null）：游标只编码位置，续页照旧，
 *   尾页保留；
 * - 首屏内容没变（新旧首屏 id 序列一致）：offset 分页的页码仍对齐，尾页保留；
 * - 其它情况（offset 分页且首屏已变化、新首屏告知没有下一页）：旧尾页的页码 /
 *   游标 / hasMore 全部失效——留着会跳项、重项，还挂着过期的「加载更多」，
 *   整表替换成新首屏，loadMore 从新首屏重新续页。
 */
internal fun mergeSilentRefreshedPage(
    firstPage: List<MediaItem>,
    more: Boolean,
    previousItems: List<MediaItem>,
    previousFirstPageCount: Int,
    previousNextCursor: String?,
): SilentRefreshMerge {
    val firstPageUnchanged =
        previousItems.take(previousFirstPageCount).map { it.id } == firstPage.map { it.id }
    val keepTail = more && (previousNextCursor != null || firstPageUnchanged)
    return if (keepTail) {
        SilentRefreshMerge(
            items = mergeRefreshedCategoryItems(firstPage, previousItems.drop(previousFirstPageCount)),
            firstPageCount = firstPage.size,
            keptTail = true,
        )
    } else {
        SilentRefreshMerge(items = firstPage, firstPageCount = firstPage.size, keptTail = false)
    }
}

/**
 * Changing a filter invalidates its downstream values and every cursor derived from them.
 *
 * 选中值按 [List] 存：单选（type = select）至多一个值，多选（type = multi）可多个；
 * 空列表即未选，键直接移除。[value] 为 null 表示清除该条件；多选时传入某个
 * 选项值表示切换它（已选则移除、未选则加入），单选时表示替换（点已选中的取消）。
 * 父条件任何变化（包括多选增删任一值）都清整条下游链。
 */
internal fun updatedFilterSelection(
    current: Map<String, List<String>>,
    filters: List<FilterDefinition>,
    key: String,
    value: String?,
): Map<String, List<String>> {
    val isMulti = filters.firstOrNull { it.key == key }?.type == "multi"
    val previous = current[key].orEmpty()
    val newValues = when {
        value == null -> emptyList()
        isMulti -> if (value in previous) previous - value else previous + value
        else -> if (previous == listOf(value)) emptyList() else listOf(value)
    }
    val upstreamChanged = previous != newValues
    val next = current.toMutableMap()
    if (newValues.isEmpty()) next.remove(key) else next[key] = newValues
    if (upstreamChanged) {
        val queue = mutableListOf(key)
        val visited = mutableSetOf(key)
        while (queue.isNotEmpty()) {
            val parent = queue.removeAt(0)
            filters.forEach { filter ->
                if (filter.dependsOn == parent && visited.add(filter.key)) {
                    next.remove(filter.key)
                    queue += filter.key
                }
            }
        }
    }
    var changed = true
    while (changed) {
        changed = false
        filters.forEach { filter ->
            val dependency = filter.dependsOn
            if (dependency != null && !next.containsKey(dependency) && next.containsKey(filter.key)) {
                next.remove(filter.key)
                changed = true
            }
        }
    }
    return next
}

/**
 * 把选中的动态条件编码成协议的 [ListQuery.filters]：单选为 JSON 字符串，
 * 多选（type = multi）为字符串数组。未选中的键不发送。
 */
internal fun buildFilterQuery(
    selected: Map<String, List<String>>,
    definitions: List<FilterDefinition>,
): Map<String, JsonElement> {
    val typeByKey = definitions.associate { it.key to it.type }
    return selected.mapNotNull { (key, values) ->
        if (values.isEmpty()) return@mapNotNull null
        val element = if (typeByKey[key] == "multi") {
            JsonArray(values.map { JsonPrimitive(it) })
        } else {
            JsonPrimitive(values.first())
        }
        key to element
    }.toMap()
}

/**
 * 新筛选定义到手后，把选中值裁到仍然合法的子集：
 * - 条件键不在新定义里 → 整键移除；
 * - 选项值不在新定义的选项里 → 移除该值（选项为空即没有仍然合法的值，
 *   选中值只能来自此前定义给出的选项，新定义不给了就是失效）；
 * - 上游条件被移除 → 下游链整条清除（与 [updatedFilterSelection] 同口径）。
 *
 * 幂等：对同一份定义反复调用，结果不再变化。
 */
internal fun retainValidFilterSelection(
    current: Map<String, List<String>>,
    definitions: List<FilterDefinition>,
): Map<String, List<String>> {
    if (current.isEmpty()) return current
    val byKey = definitions.associateBy { it.key }
    val next = current.mapNotNull { (key, values) ->
        val definition = byKey[key] ?: return@mapNotNull null
        val kept = values.filter { value -> definition.options.any { it.value == value } }
        if (kept.isEmpty()) null else key to kept
    }.toMap().toMutableMap()
    var changed = true
    while (changed) {
        changed = false
        definitions.forEach { filter ->
            val dependency = filter.dependsOn
            if (dependency != null && !next.containsKey(dependency) && next.containsKey(filter.key)) {
                next.remove(filter.key)
                changed = true
            }
        }
    }
    return next
}

/**
 * 飞牛返回的是 TMDB 英文风格名，界面上按桌面端 Windows `GenreLabel` 显示中文。
 * 没收录的名字原样显示（Emby / 本地源可能直接给中文或自定义风格）。
 */
internal fun genreLabel(title: String): String = when (title) {
    "Action" -> "动作"
    "Adventure" -> "冒险"
    "Animation" -> "动画"
    "Comedy" -> "喜剧"
    "Crime" -> "犯罪"
    "Documentary" -> "纪录"
    "Drama" -> "剧情"
    "Family" -> "家庭"
    "Fantasy" -> "奇幻"
    "History" -> "历史"
    "Horror" -> "恐怖"
    "Music" -> "音乐"
    "Mystery" -> "悬疑"
    "Romance" -> "爱情"
    "Science Fiction" -> "科幻"
    "TV Movie" -> "电视电影"
    "Thriller" -> "惊悚"
    "War" -> "战争"
    "War & Politics" -> "战争与政治"
    "Western" -> "西部"
    "Action & Adventure" -> "动作冒险"
    "Sci-Fi & Fantasy" -> "科幻奇幻"
    "Kids" -> "儿童"
    "News" -> "新闻"
    "Reality" -> "真人秀"
    "Soap" -> "肥皂剧"
    "Talk" -> "脱口秀"
    "Sports" -> "体育"
    "Finance" -> "财经"
    "Education" -> "教育"
    "Lifestyle" -> "生活"
    "Local" -> "本地"
    "Others" -> "其他"
    else -> title
}

/**
 * 分类列表：一个库里的全部条目。
 *
 * 排序走 `ListQuery.sort`（核心只支持 added / name / rating / release 四种）。
 * 分页 60 一条，滚动接近底部自动取下一页（无限滚动）——Emby 上一个库几百部
 * 很正常，一次拉完要等太久；底部「加载更多」按钮保留为手动兜底（自动加载
 * 失败后也靠它重试）。
 */
@Composable
fun CategoryScreen(
    repo: DvRepository,
    sourceId: String,
    libraryId: String,
    title: String,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()

    // 列表 / 筛选 / 滚动位置按（源, 库）寄存在组合外面：进详情会把本页移出
    // 组合，`remember` 的东西全丢；返回时直接复用缓存，不再重拉首屏
    //（SourceHomeScreen 首屏缓存同一套约定，见 [CategoryState]）。
    val state = rememberCategoryState(sourceId, libraryId)
    // 网盘源：直接进 catalog page 目录浏览器（不拉旧 children、不取直链）。
    val sourceConfig = remember(sourceId) { repo.configs.firstOrNull { it.id == sourceId } }
    val sourceKind = sourceConfig?.kind.orEmpty()
    val isCloud = sourceKind == "p115" || sourceKind == "quark"
    var cloudFolder by remember(libraryId) { mutableStateOf<Pair<String, String>?>(null) }
    if (isCloud && sourceConfig != null) {
        CloudFolderScreen(
            repo = repo,
            parentId = "${sourceConfig.id}:root",
            title = title.ifBlank { sourceConfig.name },
            onBack = onBack,
            onOpenDetail = onOpenDetail,
            sourceId = sourceConfig.id,
            startNode = CloudNodes.root(sourceConfig),
        )
        return
    }

    val kinds = when (state.category) {
        "剧集" -> listOf("tv", "series")
        "电影" -> listOf("movie")
        "文件夹" -> listOf("folder")
        else -> emptyList()
    }
    val query = ListQuery(
        kinds = kinds,
        genre = state.genre.takeIf { state.category == "风格" },
        sort = state.sort,
        descending = state.desc,
        filters = buildFilterQuery(state.selectedFilters, state.filters),
    )
    // 筛选指纹：分类 / 风格 / 动态条件 / 排序 / 升降序全同 → 返回本页时不重拉。
    val queryKey = buildString {
        append(state.category); append('|')
        append(state.genre.orEmpty()); append('|')
        append(state.selectedFilters.toSortedMap().entries.joinToString { "${it.key}=${it.value.joinToString(",")}" }); append('|')
        append(state.sort); append('|')
        append(state.desc)
    }

    // 自定义源 v2 动态筛选定义按（源, 库范围, 已选上游值）取：只有被其它条件
    // 依赖（dependsOn）的键变化才重取，下游条件自身的选中不改变上游定义。
    val upstreamSelectionKey = state.selectedFilters.entries
        .filter { (key, _) -> state.filters.any { filter -> filter.dependsOn == key } }
        .sortedBy { it.key }
        .joinToString("|") { (key, values) -> "$key=${values.joinToString(",")}" }
    LaunchedEffect(sourceId, libraryId, sourceKind, upstreamSelectionKey) {
        if (sourceKind != "custom") return@LaunchedEffect
        // 进详情再返回会重跑 effect：指纹没变就不重取，定义和选中值都保留。
        if (state.filtersKey == upstreamSelectionKey) return@LaunchedEffect
        // generation 作废已过期的请求：范围 / 选中值再变时旧响应整段丢弃。
        val generation = ++state.filtersGeneration
        val filterQuery = ListQuery(filters = buildFilterQuery(state.selectedFilters, state.filters))
        val res = runCatchingNoCancellation {
            repo.customFiltersScoped(sourceId, scopeId = libraryId, query = filterQuery)
        }
        if (!isActive || generation != state.filtersGeneration) return@LaunchedEffect
        res.onSuccess { definitions ->
            state.filtersKey = upstreamSelectionKey
            // 刷新期间旧定义不清空（多选编码 buildFilterQuery 依赖它），
            // 新定义到手再整段替换。
            state.filters = definitions
            // 新定义作废已经不存在的条件 / 选项，选中值裁到仍然合法的子集。
            state.selectedFilters = retainValidFilterSelection(state.selectedFilters, definitions)
        }
        // 失败不记指纹、旧定义原样保留：筛选能力缺失只影响筛选行，不阻断网格；
        // 下次返回本页会再试一次。
    }

    // 风格列表按需取：桌面端也是切到「风格」才拉 genres；取过就复用
    //（状态寄存在组合外，返回不重拉）。
    LaunchedEffect(libraryId, state.category) {
        if (state.category == "风格" && state.genres.isEmpty()) {
            state.genres = runCatchingNoCancellation { repo.genres(libraryId) }.getOrDefault(emptyList())
        }
    }

    LaunchedEffect(
        libraryId, state.category, state.genre, state.sort, state.desc,
        state.selectedFilters,
        repo.watchedRevision,
    ) {
        val cached = state.loadedKey == queryKey
        if (cached && state.watchedRevision == repo.watchedRevision) {
            // 从详情返回本页：筛选没变、观看状态也没变——列表和滚动位置
            // 都还在手里，直接复用，不重拉首屏。
            return@LaunchedEffect
        }
        // 只有观看状态变了（详情里标记 / 取消已看、播放完成）才静默重拉：
        // 旧列表先留着、滚动不丢，回来后整表替换，让「已看」角标跟上。
        val silent = cached
        val hadMultiplePages = state.items.size > state.firstPageCount
        val previousFirstPageCount = state.firstPageCount
        if (!silent) {
            // 换筛选条件就先清掉旧列表 / 分页：请求期间不能拿上一屏冒充结果，
            // 失败后也不能让「加载更多」按旧 page 追加到新 query 上。
            // generation 前进作废所有进行中的续页：旧续页晚回来整段丢弃。
            state.generation++
            state.items = emptyList()
            state.total = 0
            state.page = 1
            state.firstPageCount = 0
            state.hasMore = false
            state.nextCursor = null
            state.error = null
        }
        // loading 两条路径都置位：静默重拉期间也挡住「加载更多」，
        // 免得旧页追加和整表替换打架（列表非空，不会闪「加载中…」文字）。
        state.loading = true
        // 列表马上整表替换，上一轮自动加载的失败标记不再有意义。
        state.autoLoadFailed = false
        // 观看修订记发请求时的快照：响应在飞期间观看状态再变化，这份
        // 列表不能冒充「已跟上最新修订」，否则返回时守卫误判不重拉。
        val watchedAtRequest = repo.watchedRevision
        val res = runCatchingNoCancellation {
            repo.items(libraryId, page = 1, pageSize = 60, query = query)
        }
        // repo.items 是阻塞 JNI，旧协程取消后仍可能晚到；别让它写回错误 / loading。
        if (!isActive) return@LaunchedEffect
        res.onSuccess {
            if (silent && hadMultiplePages) {
                // 静默刷新只替换首屏；旧尾页留不留、分页状态重不重置，判据见
                // [mergeSilentRefreshedPage]：offset 分页且首屏已变化时，旧尾页的
                // 页码 / 游标 / hasMore 全部失效，必须整表换成新首屏。
                val merged = mergeSilentRefreshedPage(
                    firstPage = it.items,
                    more = it.more,
                    previousItems = state.items,
                    previousFirstPageCount = previousFirstPageCount,
                    previousNextCursor = state.nextCursor,
                )
                state.items = merged.items
                state.firstPageCount = merged.firstPageCount
                state.total = it.total
                if (!merged.keptTail) {
                    // 整表换新首屏：「加载更多」从新首屏重新续页，不沿用旧页码 / 游标。
                    state.page = 1
                    state.hasMore = it.more
                    state.nextCursor = it.nextCursor
                }
            } else {
                state.items = it.items
                state.total = it.total
                state.hasMore = it.more
                state.nextCursor = it.nextCursor
                state.page = 1
                state.firstPageCount = it.items.size
            }
            state.error = null
            state.loadedKey = queryKey
            state.watchedRevision = watchedAtRequest
        }.onFailure {
            // 静默重拉失败保留旧列表、不弹错（下次返回再试）；首拉失败才显错误。
            if (!silent) state.error = it.message
        }
        state.loading = false
    }

    fun loadMore(fromAuto: Boolean = false) {
        val cursor = state.nextCursor
        launchCategoryPageLoad(scope, state, fromAuto) { page ->
            repo.items(
                libraryId,
                page = page,
                pageSize = 60,
                query = query.copy(cursor = cursor),
            )
        }
    }

    // 滚动指纹：最后一个可见条目的下标，随滚动变化，用来唤醒自动加载。
    val lastVisibleIndex by remember(state.grid) {
        derivedStateOf {
            state.grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        }
    }

    // 无限滚动：最后一个可见条目进入网格末尾的预取阈值就自动取下一页。
    // 判定在触发时读最新布局信息（不缓存）：追加一页后 total 变大，effect
    // 按新数据复查，不会在已经离底很远时继续连拉。
    LaunchedEffect(
        lastVisibleIndex, state.items.size, state.hasMore, state.loading,
        state.autoLoadFailed, queryKey,
    ) {
        if (
            shouldAutoLoadMore(
                lastVisibleIndex = lastVisibleIndex,
                totalItemCount = state.grid.layoutInfo.totalItemsCount,
                hasMore = state.hasMore,
                loading = state.loading,
                blocked = state.autoLoadFailed,
            )
        ) {
            loadMore(fromAuto = true)
        }
    }

    val folder = cloudFolder
    if (isCloud && folder != null) {
        CloudFolderScreen(
            repo = repo,
            parentId = folder.first,
            title = folder.second,
            onBack = { cloudFolder = null },
            onOpenDetail = onOpenDetail,
        )
        return
    }

    LazyVerticalGrid(
        // 照 macOS 的浏览页：标题 + 筛选 + 海报网格，没有大图 hero。
        // 滚动状态寄存在组合外（state.grid）：进详情返回不丢位置。
        state = state.grid,
        columns = GridCells.Fixed(LocalDvWindow.current.gridColumns()),
        modifier = Modifier
            .fillMaxSize()
            // 测试定位用（同播放器进度条的 testTag 口径）。
            .testTag("category-grid"),
        contentPadding = PaddingValues(
            start = DvSpace.Gutter,
            end = DvSpace.Gutter,
            bottom = TabReserve,
        ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            ScreenHeader(
                title = title,
                subtitle = buildString {
                    if (state.total > 0) append("${state.total} 部")
                    if (state.total > 0) append(" · ")
                    append(SortOptions.firstOrNull { it.first == state.sort }?.second.orEmpty())
                },
                onBack = onBack,
            )
        }

        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // 类型筛选：和桌面浏览页一致，切类型时清掉旧的风格选择。
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CategoryOptions.forEach { name ->
                        DvPill(
                            text = name,
                            selected = state.category == name,
                            onClick = {
                                state.category = name
                                state.genre = null
                            },
                        )
                    }
                }
                if (state.category == "风格" && state.genres.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        state.genres.forEach { g ->
                            DvPill(
                                text = genreLabel(g.title),
                                selected = state.genre == g.id,
                                onClick = {
                                    state.genre =
                                        if (state.genre == g.id) null else g.id
                                },
                            )
                        }
                    }
                }
                state.filters.forEach { filter ->
                    val dependency = filter.dependsOn
                    if (dependency == null || state.selectedFilters.containsKey(dependency)) {
                        val selectedValues = state.selectedFilters[filter.key].orEmpty()
                        FlowRow(
                            modifier = Modifier.padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val label = filter.label.ifBlank { filter.key }
                            DvPill(
                                text = "$label：全部",
                                selected = selectedValues.isEmpty(),
                                onClick = {
                                    state.selectedFilters = updatedFilterSelection(
                                        state.selectedFilters, state.filters, filter.key, null,
                                    )
                                },
                            )
                            filter.options.forEach { option ->
                                val value = option.value
                                DvPill(
                                    text = "$label · ${option.label.ifBlank { value }}",
                                    selected = value in selectedValues,
                                    onClick = {
                                        // 多选切换单个值、单选替换整组，统一走
                                        // updatedFilterSelection 清下游链。
                                        state.selectedFilters = updatedFilterSelection(
                                            state.selectedFilters, state.filters, filter.key, value,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = 8.dp, bottom = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SortOptions.forEach { (value, label) ->
                        DvPill(
                            text = label,
                            selected = state.sort == value,
                            onClick = { state.sort = value },
                        )
                    }
                    Spacer(Modifier.width(2.dp))
                    DvPill(
                        text = if (state.desc) "降序" else "升序",
                        selected = false,
                        onClick = { state.desc = !state.desc },
                    )
                }
            }
        }

            // 换筛选 / 排序后旧列表已清空，请求期间给个提示，别让页面像是被清掉了。
            if (state.loading && state.items.isEmpty() && state.error == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                        Text("加载中…", style = DvType.Caption, color = p.faint)
                    }
                }
            }

            if (state.error != null) {
                val err = state.error
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                        Text("加载失败：$err", style = DvType.Caption, color = p.danger)
                    }
                }
            }

            if (state.items.isEmpty() && !state.loading && state.error == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                        Text("没有匹配的条目", style = DvType.Caption, color = p.faint)
                    }
                }
            }

            itemsIndexed(state.items, key = { _, it -> it.id }) { index, item ->
                PosterCard(
                    item = item,
                    onClick = {
                        if (isCloud && item.kind == "folder") {
                            cloudFolder = item.id to item.title
                        } else {
                            onOpenDetail(item.id)
                        }
                    },
                    // 首屏逐张淡入（每张晚 26ms），滚回来不重播。
                    modifier = Modifier.appearStagger(index),
                    fillWidth = true,
                    // 库内 Grid 开「已看」角标（仅两处之一）。
                    showsWatchedBadge = true,
                )
            }

            if (state.hasMore) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 14.dp)
                            .clickableNoRipple { loadMore() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (state.loading) "加载中…" else "加载更多",
                            style = DvType.Caption,
                            color = p.accentInk,
                        )
                    }
                }
            }

            item(span = { GridItemSpan(maxLineSpan) }) {
                Spacer(Modifier.height(8.dp))
            }
    }
}

/**
 * 分类页的界面状态：按（源, 库）寄存在组合外面。
 *
 * 首页 → 详情会把分类页从组合里移除，`remember` 的东西全丢；照
 * [SourceHomeState] 的约定寄存到这里，返回时直接复用——列表、筛选、
 * 滚动位置都保住，也不再重拉首屏（已看角标靠 [DvRepository.watchedRevision]
 * 变化时静默重拉跟进）。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class CategoryState {
    /** 网格滚动状态：跟列表一起寄存，返回不回到顶部。 */
    val grid = LazyGridState()
    var items by mutableStateOf<List<MediaItem>>(emptyList())
    var total by mutableStateOf(0L)
    var page by mutableIntStateOf(1)
    var firstPageCount by mutableIntStateOf(0)
    var sort by mutableStateOf("added")
    var desc by mutableStateOf(true)
    var category by mutableStateOf("全部")
    var genre by mutableStateOf<String?>(null)
    var genres by mutableStateOf<List<Genre>>(emptyList())
    var filters by mutableStateOf<List<FilterDefinition>>(emptyList())
    /** 上次成功取筛选定义时的上游选中指纹；与当前一致 → 返回本页不重取。 */
    var filtersKey by mutableStateOf<String?>(null)
    /** 筛选定义请求代次：范围 / 上游选中变化时 +1，作废已过期的响应。 */
    var filtersGeneration by mutableIntStateOf(0)
    /** 动态条件选中值：单选至多一个、多选（type = multi）可多个；空列表即未选。 */
    var selectedFilters by mutableStateOf<Map<String, List<String>>>(emptyMap())
    var nextCursor by mutableStateOf<String?>(null)
    /** 查询代次：换筛选/排序时 +1，作废进行中的续页，防止旧结果污染新查询。 */
    var generation by mutableIntStateOf(0)
    var loading by mutableStateOf(true)
    var hasMore by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    /** 自动取下一页失败过一次：停止自动重试，手动「加载更多」或换筛选后恢复。 */
    var autoLoadFailed by mutableStateOf(false)
    /** 已成功取回首屏的筛选指纹；与当前一致且观看状态没变 → 返回不重拉。 */
    var loadedKey: String? = null
    /** 上次取首屏时的 [DvRepository.watchedRevision]；变了就静默重拉对角标。 */
    var watchedRevision by mutableIntStateOf(-1)
}

/**
 * 取下一页并追加。in-flight 标记在这里同步置位（不在协程里）：自动与手动
 * 同一帧先后触发时，后一次被这个标记挡掉，避免同一页请求发两遍；正常完成
 * 或失败时由协程体复位标记。
 *
 * 协程若在启动前就被取消（触发与退出页面同帧的帧级时序），协程体不会执行，
 * 标记无法在协程体内复位；复位放在重进该库的 [rememberCategoryState]——
 * 那时旧 scope 必已取消，重置安全。
 *
 * [fetch] 是 suspend 函数类型，进不了非挂起的 inline lambda，用不了
 * [runCatchingNoCancellation]；这里直接 try/catch，契约与它一致：
 * [CancellationException] 原样重抛，其余 [Throwable] 包进 [Result.failure]。
 */
internal fun launchCategoryPageLoad(
    scope: CoroutineScope,
    state: CategoryState,
    fromAuto: Boolean,
    fetch: suspend (page: Int) -> Page<MediaItem>,
) {
    if (state.loading || !state.hasMore) return
    if (fromAuto && state.autoLoadFailed) return
    state.autoLoadFailed = false
    state.loading = true
    val page = state.page + 1
    val generation = state.generation
    val cursor = state.nextCursor
    scope.launch {
        val result = try {
            Result.success(fetch(page))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            Result.failure(throwable)
        }
        // 查询已变（generation 前进）：旧续页整段丢弃，连 loading 都不碰——
        // 新查询的首屏 effect 自己管理 loading，这里置 false 会误把它提前放行。
        if (generation != state.generation) return@launch
        result
            .onSuccess {
                state.error = null
                if (cursor != null && it.nextCursor == cursor) {
                    state.hasMore = false
                    state.error = "分页游标没有进展"
                } else {
                    state.items = (state.items + it.items).distinctBy { item -> item.id }
                    state.page += 1
                    state.hasMore = it.more
                    state.nextCursor = it.nextCursor
                }
            }.onFailure {
                // 自动加载失败就停手（避免在底部反复重试打服务器）；
                // 手动入口保留错误提示，点「加载更多」即重试。
                if (fromAuto) state.autoLoadFailed = true else state.error = it.message
            }
        state.loading = false
    }
}

/**
 * 分类页状态缓存：最多留 8 个库（最近使用的优先），淘汰的库下次进入重拉。
 * 只在主线程组合里读写，无需加锁。开 `internal` 供单测注入寄存状态。
 */
internal val categoryStates = object : LinkedHashMap<String, CategoryState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CategoryState>,
    ): Boolean = size > MAX_CACHED_CATEGORY_STATES
}

private const val MAX_CACHED_CATEGORY_STATES = 8

@Composable
private fun rememberCategoryState(sourceId: String, libraryId: String): CategoryState =
    remember(sourceId, libraryId) {
        val key = "$sourceId/$libraryId"
        val cached = categoryStates[key]
        categoryStates.getOrPut(key) { CategoryState() }.also {
            if (cached != null) {
                // 再次进入该库的组合时旧 scope 必已取消：旧 scope 留下的
                // loading（如协程启动前被取消的帧级时序）在这里复位，
                // 快路径早退就不会把分页锁死。
                it.loading = false
            }
        }
    }

/** 网格末尾还剩多少个条目时开始自动取下一页（手机 3 列约两到三行）。 */
private const val AUTO_LOAD_PREFETCH_ITEMS = 8

/**
 * 滚动接近底部时是否自动取下一页：最后一个可见条目进入网格末尾的预取
 * 阈值，且还有下一页、没有在飞请求、自动加载没被失败停掉。纯函数，
 * 供单测直接驱动。
 */
internal fun shouldAutoLoadMore(
    lastVisibleIndex: Int,
    totalItemCount: Int,
    hasMore: Boolean,
    loading: Boolean,
    blocked: Boolean,
    prefetch: Int = AUTO_LOAD_PREFETCH_ITEMS,
): Boolean {
    if (lastVisibleIndex < 0) return false
    if (!hasMore || loading || blocked) return false
    return lastVisibleIndex >= totalItemCount - prefetch
}
