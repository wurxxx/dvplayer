package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.data.DvRepository
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvColors
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.launch

/** 每页条目数：与手机 CategoryScreen 同口径（一次拉完太慢，滚到底继续取）。 */
private const val TvHubLibraryPageSize = 60

/**
 * 服务器库内容页（hub 管线的库：飞牛 / Emby / Plex 等媒体服务器源）：
 * 固定头部 + 海报宫格。首页媒体库行的服务器库卡 OK 打开（覆盖层路由在宿主
 * [TvRoot]），BACK / 「返回」关覆盖层回首页。
 *
 * 取数走 [DvRepository.items]（与手机 CategoryScreen / macOS 库网格 /
 * Windows 库页同一条 hub 管线），每页 [TvHubLibraryPageSize] 条、按「添加
 * 时间」倒序（不传排序时各家服务器默认值不一样：飞牛入库倒序、Emby 按名称，
 * 桌面端首页行同口径）；「加载更多」在宫格尾部追加下一页。卡片 OK 进详情页
 * （[onOpenDetail] 由宿主路由）。
 *
 * 网盘自建库不走本页：它们有自己的宫格页 [TvCloudLibrary]（扫描 / 刮削等
 * catalog 操作），两类库的内容页由宿主 TvRoot 按库类型分发。
 *
 * 焦点纪律同 [TvCloudLibrary]：宫格卡可聚焦（焦点环 2dp 主色 + tvFocusScale），
 * 首轮条目到达落焦点第一张卡；从详情页返回落回原聚焦卡（key 已不在结果集就
 * 落第一张）。
 */
@Composable
internal fun TvHubLibrary(
    repo: DvRepository,
    libraryId: String,
    initialTitle: String,
    onOpenDetail: (String) -> Unit,
    onBack: () -> Unit,
) {
    val palette = DvTheme.palette
    val scope = rememberCoroutineScope()
    var items by remember(libraryId) { mutableStateOf<List<MediaItem>>(emptyList()) }
    var total by remember(libraryId) { mutableStateOf<Long?>(null) }
    var more by remember(libraryId) { mutableStateOf(false) }
    var page by remember(libraryId) { mutableIntStateOf(1) }
    var nextCursor by remember(libraryId) { mutableStateOf<String?>(null) }
    var loading by remember(libraryId) { mutableStateOf(true) }
    var loadingMore by remember(libraryId) { mutableStateOf(false) }
    var error by remember(libraryId) { mutableStateOf<String?>(null) }
    var refreshTick by remember(libraryId) { mutableStateOf(0) }
    // 宫格焦点：请求器页级持有（按条目 id 索引），进页落焦见上方说明。
    val gridState = rememberLazyGridState()
    val cardFocus = remember { HashMap<String, FocusRequester>() }
    // 进页合成键门控用：已有卡落过焦 = 用户已操作焦点，不再抢。
    var focusedSeen by remember(libraryId) { mutableStateOf(false) }
    val rootView = LocalView.current

    LaunchedEffect(libraryId, refreshTick) {
        loading = true
        error = null
        nextCursor = null
        runCatchingNoCancellation {
            repo.items(
                libraryId,
                page = 1,
                pageSize = TvHubLibraryPageSize,
                query = ListQuery(sort = "added", descending = true),
            )
        }.onSuccess {
            items = it.items
            total = it.total
            more = it.more
            nextCursor = it.nextCursor
            page = 1
        }.onFailure {
            items = emptyList()
            total = null
            more = false
            nextCursor = null
            error = it.message
        }
        loading = false
    }
    // 进页落焦：标准 FocusRequester 路径。指针/鼠标进页时视图层级无任何
    // 视图级焦点（touch mode），item 级 requestFocus 实测恒回 false，视图级
    // requestFocus 同样失败（API 36 实证：两种入口、多次重试均 false）；真
    // 遥控器首键却能落焦——ViewRootImpl 对无焦点层级首键走 restoreDefaultFocus。
    // 退路用框架 requestFocusFromTouch：先离开 touch mode（框架内部即走
    // leaveTouchMode → restoreDefaultFocus 的按键同款路径建立视图焦点），再
    // 请求目标卡。门控：仅进页且尚无卡落焦时发，用户已操作过焦点就不抢。
    LaunchedEffect(items.isNotEmpty()) {
        if (items.isEmpty() || focusedSeen) return@LaunchedEffect
        val focusId = items.first().id
        val landed = runCatching { cardFocus[focusId]?.requestFocus() }.getOrNull() == true
        if (!landed) {
            runCatching { rootView.requestFocusFromTouch() }
            runCatching { cardFocus[focusId]?.requestFocus() }
        }
    }

    fun loadMore() {
        if (loadingMore || !more) return
        loadingMore = true
        scope.launch {
            val cursor = nextCursor
            runCatchingNoCancellation {
                repo.items(
                    libraryId,
                    page = page + 1,
                    pageSize = TvHubLibraryPageSize,
                    query = ListQuery(sort = "added", descending = true, cursor = cursor),
                )
            }.onSuccess {
                if (cursor != null && it.nextCursor == cursor) {
                    more = false
                    error = "分页游标没有进展"
                } else {
                    items = (items + it.items).distinctBy { item -> item.id }
                    total = it.total
                    more = it.more
                    nextCursor = it.nextCursor
                    page += 1
                }
            }.onFailure { error = it.message }
            loadingMore = false
        }
    }

    // 固定头部（返回 / 标题 / 条目数）+ 宫格占剩余高度内部滚动：
    // 头部不随条目滚走（与 [TvCloudLibrary] 同版式）。
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 30.dp, vertical = 22.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TvDialogButton("返回", onClick = onBack)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    initialTitle,
                    color = palette.text,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val countLine = when {
                    loading && items.isEmpty() -> "正在读取…"
                    total != null -> "$total 个条目"
                    else -> ""
                }
                if (countLine.isNotEmpty()) {
                    Text(countLine, color = palette.faint, fontSize = 12.sp)
                }
            }
            TvDialogButton("刷新", onClick = { refreshTick++ })
        }
        Spacer(Modifier.height(10.dp))
        when {
            loading && items.isEmpty() -> Text(
                "正在读取媒体库条目…",
                color = palette.faint,
                fontSize = 14.sp,
            )
            error != null && items.isEmpty() -> Column {
                Text("读取失败：$error", color = palette.danger, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                TvDialogButton("重试", onClick = { refreshTick++ })
            }
            items.isEmpty() -> Text("这个库还没有条目", color = palette.faint, fontSize = 14.sp)
            else -> LazyVerticalGrid(
                // 2:3 海报卡按最小 124dp 铺（TV 海报宫格既有档位：TvSearch /
                // TvDiscover / TvPersonWorks 同口径；真机复查反馈 140 档偏大，
                // 收档到这一档）。
                columns = GridCells.Adaptive(minSize = 124.dp),
                state = gridState,
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                // 纵横向都给聚焦放大留溢出位（边缘卡焦点环不被视口裁切）。
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    TvHubLibraryCard(
                        item = item,
                        focusRequester = cardFocus.getOrPut(item.id) { FocusRequester() },
                        onClick = { onOpenDetail(item.id) },
                        onFocused = { focused -> if (focused) focusedSeen = true },
                    )
                }
                if (more) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            TvDialogButton(
                                if (loadingMore) "加载中…" else "加载更多",
                                onClick = { loadMore() },
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

/**
 * 已看角标判据：与手机侧 isItemWatched / WatchedProgressThreshold 同口径
 * （isWatched 为 true 或进度 ≥ 0.995 才算已看；UI 只认这两条）。
 */
private fun hubItemWatched(item: MediaItem): Boolean =
    item.isWatched == true || item.progress >= 0.995

/**
 * 服务器库宫格卡：2:3 海报 + 单行标题 + 分辨率 / 已看角标。
 *
 * 焦点纪律同 [TvWatch.kt] 的 [TvRecordCard]（真机验证过的宫格卡链）：
 * clickable、focusRequester、onFocusChanged、焦点环全部落在海报 Box 这一个
 * 可聚焦节点上，Column 只挂 tvFocusScale——宫格条目里把焦点语义挂在外层
 * Column（哪怕它 clickable）真机上焦点环 / 放大不响应，挂在内层可点击 Box
 * 上才响应；标题不单独可点（与 [TvRecordCard] 同，OK 落海报节点）。
 *
 * 放大走 1.06 档（首页封面卡同款）：卡列高约 206dp，居中放大每侧溢出约
 * 6.2dp，小于宫格 8dp 的 contentPadding，焦点环 / 标题不被视口边缘裁切。
 *
 * 角标口径同手机侧 PosterCard：右上角分辨率角标（已看角标顶掉它，同一角标
 * 位同一时刻只显示一个）；图内底边细进度条（TV 播放页选集卡同形态）。
 * 与 [TvPosterCard]（搜索 / 收藏用）的差别：本页库已按源收范围，卡面不渲染
 * 源徽标。
 */
@Composable
private fun TvHubLibraryCard(
    item: MediaItem,
    focusRequester: FocusRequester,
    onFocused: (Boolean) -> Unit,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DvRadius.Poster)
    val watched = hubItemWatched(item)
    // 跨模块属性不能 smart cast：先落局部 val。
    val resolutionBadge = item.resolution?.takeIf(String::isNotBlank)
    Column(
        Modifier
            .fillMaxWidth()
            // 统一 1.06 档 + 8dp contentPadding 的裁切核算见 doc。
            .tvFocusScale(focused),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .focusRequester(focusRequester)
                .onFocusChanged {
                    focused = it.isFocused
                    onFocused(it.isFocused)
                }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                )
                .tvFocusRing(focused, shape)
                .testTag("hub-library-card"),
        ) {
            TvImage(
                path = item.posterPath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 224,
            )
            if (watched) {
                // 「已看」角标：绿勾 + 「已看」，与手机侧 WatchedBadge / TV 详情页
                // 选集卡同形态（深色半透明底 + 固定亮绿，两主题下都够亮）。
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    DvGlyph(DvGlyph.Check, tint = DvColors.Success, sizeDp = 10)
                    Text(
                        "已看",
                        color = DvColors.Success,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            } else if (resolutionBadge != null) {
                // 分辨率角标：右上角、黑半透明底白粗字（手机侧 PosterCard 角标
                // 同形态）；已看时被上面的已看角标顶掉。
                Text(
                    resolutionBadge,
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            if (!watched && item.progress > 0.0 && item.progress < 0.995) {
                // 细进度条：收进图内底边、圆头（TV 播放页选集卡同形态）。
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 8.dp, end = 8.dp, bottom = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.4f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(item.progress.toFloat().coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(palette.accent),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.title,
            color = if (focused) palette.text else palette.subtle,
            fontSize = 13.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}