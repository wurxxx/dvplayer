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
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.Genre
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.appearStagger
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.DvRepository
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.ScreenHeader
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.dvplayer.data.runCatchingNoCancellation

private val CategoryOptions = listOf("全部", "剧集", "电影", "风格", "文件夹")

private val SortOptions = listOf(
    "added" to "最近添加",
    "name" to "名称",
    "rating" to "评分",
    "release" to "年份",
)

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
 * 分页 60 一条，滚到底部继续取——Emby 上一个库几百部很正常，一次拉完要等太久。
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

    var items by remember(libraryId) { mutableStateOf<List<MediaItem>>(emptyList()) }
    var total by remember(libraryId) { mutableStateOf(0L) }
    var page by remember(libraryId) { mutableStateOf(1) }
    var sort by remember(libraryId) { mutableStateOf("added") }
    var desc by remember(libraryId) { mutableStateOf(true) }
    // 照 macOS 浏览页：全部 / 剧集 / 电影 / 风格 / 文件夹，风格再按 genre 筛。
    var category by remember(libraryId) { mutableStateOf("全部") }
    var genre by remember(libraryId) { mutableStateOf<String?>(null) }
    var genres by remember(libraryId) { mutableStateOf<List<Genre>>(emptyList()) }
    var loading by remember(libraryId) { mutableStateOf(true) }
    var hasMore by remember(libraryId) { mutableStateOf(false) }
    var error by remember(libraryId) { mutableStateOf<String?>(null) }
    // 网盘源：点目录进入云端文件浏览器，不冒充「剧集详情」。
    val sourceKind = remember(sourceId) {
        repo.configs.firstOrNull { it.id == sourceId }?.kind.orEmpty()
    }
    val isCloud = sourceKind == "p115" || sourceKind == "quark"
    var cloudFolder by remember(libraryId) { mutableStateOf<Pair<String, String>?>(null) }

    val kinds = when (category) {
        "剧集" -> listOf("tv", "series")
        "电影" -> listOf("movie")
        "文件夹" -> listOf("folder")
        else -> emptyList()
    }
    val query = ListQuery(
        kinds = kinds,
        genre = genre.takeIf { category == "风格" },
        sort = sort,
        descending = desc,
    )

    // 风格列表按需取：桌面端也是切到「风格」才拉 genres。
    LaunchedEffect(libraryId, category) {
        if (category == "风格" && genres.isEmpty()) {
            genres = runCatchingNoCancellation { repo.genres(libraryId) }.getOrDefault(emptyList())
        }
    }

    LaunchedEffect(libraryId, category, genre, sort, desc) {
        // 换筛选条件就先清掉旧列表 / 分页：请求期间不能拿上一屏冒充结果，
        // 失败后也不能让「加载更多」按旧 page 追加到新 query 上。
        items = emptyList()
        total = 0
        page = 1
        hasMore = false
        loading = true
        error = null
        val res = runCatchingNoCancellation {
            repo.items(libraryId, page = 1, pageSize = 60, query = query)
        }
        // repo.items 是阻塞 JNI，旧协程取消后仍可能晚到；别让它写回错误 / loading。
        if (!isActive) return@LaunchedEffect
        res.onSuccess {
            items = it.items
            total = it.total
            hasMore = it.hasMore
        }.onFailure {
            error = it.message
        }
        loading = false
    }

    fun loadMore() {
        if (loading || !hasMore) return
        scope.launch {
            loading = true
            runCatchingNoCancellation {
                repo.items(libraryId, page = page + 1, pageSize = 60, query = query)
            }.onSuccess {
                items = items + it.items
                page += 1
                hasMore = it.hasMore
            }
            loading = false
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
            ScreenHeader(
                title = title,
                subtitle = buildString {
                    if (total > 0) append("$total 部")
                    if (total > 0) append(" · ")
                    append(SortOptions.firstOrNull { it.first == sort }?.second.orEmpty())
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
                            selected = category == name,
                            onClick = {
                                category = name
                                genre = null
                            },
                        )
                    }
                }
                if (category == "风格" && genres.isNotEmpty()) {
                    FlowRow(
                        modifier = Modifier.padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        genres.forEach { g ->
                            DvPill(
                                text = genreLabel(g.title),
                                selected = genre == g.id,
                                onClick = { genre = if (genre == g.id) null else g.id },
                            )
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
                            selected = sort == value,
                            onClick = { sort = value },
                        )
                    }
                    Spacer(Modifier.width(2.dp))
                    DvPill(
                        text = if (desc) "降序" else "升序",
                        selected = false,
                        onClick = { desc = !desc },
                    )
                }
            }
        }

            // 换筛选 / 排序后旧列表已清空，请求期间给个提示，别让页面像是被清掉了。
            if (loading && items.isEmpty() && error == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                        Text("加载中…", style = DvType.Caption, color = p.faint)
                    }
                }
            }

            if (error != null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                        Text("加载失败：$error", style = DvType.Caption, color = p.danger)
                    }
                }
            }

            if (items.isEmpty() && !loading && error == null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                        Text("没有匹配的条目", style = DvType.Caption, color = p.faint)
                    }
                }
            }

            itemsIndexed(items, key = { _, it -> it.id }) { index, item ->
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
                    // 库内 Grid 开「已看」角标（D6 仅两处之一）。
                    showsWatchedBadge = true,
                )
            }

            if (hasMore) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 14.dp)
                            .clickableNoRipple { loadMore() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (loading) "加载中…" else "加载更多",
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
