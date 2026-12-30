package com.dvplayer.ui.phone.screens

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSkeleton
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.DvRepository
import com.dvplayer.ui.phone.ui.DialogFullscreen
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.EmptyHint
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.ui.WideCard
import com.dvplayer.data.runCatchingNoCancellation

/**
 * 观看 tab：继续观看 / 收藏两个子页签。
 *
 * 「继续观看」用 `records()`——那是核心按 `lastPlayed` 排好的播放记录，
 * 比从每个库里筛进度更准（跨源也能拼在一起）。
 *
 * 之前继续观看是一排横向卡片，记录一多就要左右划，收藏还被挤到很下面；
 * 现在拆成两个页签，各自竖向滚动。记录沿用它原来的 16:9 卡（宽度自适应，
 * 手机上两列），不使用 LazyRow。
 */
@Composable
fun WatchScreen(
    repo: DvRepository,
    onPlay: (String, String?, String?) -> Unit,
    onOpenDetail: (String) -> Unit,
    revision: Int = 0,
) {
    val p = DvTheme.palette
    var records by remember { mutableStateOf<List<PlayRecord>>(emptyList()) }
    var favorites by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var showFavorites by remember { mutableStateOf(false) }
    // 待二次确认的记录：非空时弹删除确认（与删源同一套 AlertDialog 惯例）。
    var pendingRemove by remember { mutableStateOf<PlayRecord?>(null) }
    val scope = rememberCoroutineScope()
    // 两个页签各自记住滚动位置，来回切换不回到顶部。
    val continueState = rememberLazyGridState()
    val favoritesState = rememberLazyGridState()

    // 播放页是另一个 Activity，播完回来本页不会重组。监听 MainActivity 的
    // ON_RESUME 再拉一次记录，剩余时间 / 进度才不会停在上一次的值。
    var resumeTick by remember { mutableIntStateOf(0) }
    val activity = LocalContext.current as? ComponentActivity
    DisposableEffect(activity) {
        // addObserver 会按当前状态补发一次 ON_RESUME，那次不算「从播放器回来」。
        var firstResume = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (firstResume) firstResume = false else resumeTick++
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    LaunchedEffect(revision, resumeTick, repo.privacyRevision) {
        records = runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
            .filterNot { repo.isPrivateSource(it.sourceId) }
        favorites = runCatchingNoCancellation { repo.favorites() }.getOrNull()?.items.orEmpty()
            .filterNot { repo.isPrivateSource(it.sourceId) }
        loaded = true
    }

    // 确认删除后走核心的 removeRecord（reset 事件 + 源自身记录，播放单元口径）；
    // 成功就地从列表摘掉并提示，失败给出原因——删除不能静默无反应。
    fun confirmRemove(record: PlayRecord) {
        pendingRemove = null
        scope.launch {
            runCatchingNoCancellation { repo.removeRecord(record.itemId) }
                .onSuccess {
                    records = records.filterNot { it.itemId == record.itemId }
                    DvToasts.show("已移除观看记录")
                }
                .onFailure { DvToasts.show("删除失败：${it.message ?: "未知错误"}") }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.padding(horizontal = DvSpace.Gutter)) {
            Text(
                "观看",
                style = DvType.PageTitle,
                color = p.text,
                modifier = Modifier.padding(top = 10.dp),
            )
            Text(
                "继续播放没看完的，或从收藏里挑一部",
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(
                modifier = Modifier.padding(top = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DvPill(
                    text = "继续观看",
                    selected = !showFavorites,
                    badge = records.size,
                    onClick = { showFavorites = false },
                )
                DvPill(
                    text = "收藏",
                    selected = showFavorites,
                    badge = favorites.size,
                    onClick = { showFavorites = true },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        if (!loaded) {
            // 播放记录在本地，正常很快；数据没回来时先铺骨架，别让页面空着。
            WatchSkeleton(wide = !showFavorites)
        } else if (showFavorites) {
            if (favorites.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    EmptyHint(
                        glyph = DvGlyph.Heart,
                        title = "还没有收藏",
                        message = "详情页点「收藏」就会出现在这里。",
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(LocalDvWindow.current.gridColumns()),
                    state = favoritesState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = DvSpace.Gutter,
                        end = DvSpace.Gutter,
                        bottom = TabReserve,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(favorites, key = { it.id }) { item ->
                        PosterCard(
                            item = item,
                            onClick = { onOpenDetail(item.id) },
                            fillWidth = true,
                        )
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Spacer(Modifier.height(10.dp))
                    }
                }
            }
        } else {
            if (records.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    EmptyHint(
                        glyph = DvGlyph.Watch,
                        title = "还没有播放记录",
                        message = "从详情页开始播放，追到一半的内容会出现在这里。",
                    )
                }
            } else {
                LazyVerticalGrid(
                    // 16:9 卡按最小 150dp 铺：手机上两列，平板自动多列。
                    columns = GridCells.Adaptive(minSize = 150.dp),
                    state = continueState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = DvSpace.Gutter,
                        end = DvSpace.Gutter,
                        bottom = TabReserve,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(records, key = { it.itemId }) { record ->
                        Box {
                            WideCard(
                                record = record,
                                onClick = { onPlay(record.itemId, record.parentId, record.title) },
                                fillWidth = true,
                            )
                            // 删除入口：卡片右上角小垃圾桶，点了走二次确认。
                            // 叠在卡上的独立按钮：不占网格列、不改卡片本身版式；
                            // 与 macOS 记录页的逐行删除按钮对齐。
                            Box(
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(6.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.45f))
                                    .clickableNoRipple { pendingRemove = record }
                                    .padding(5.dp)
                                    .semantics { contentDescription = "删除观看记录" },
                            ) {
                                DvGlyph(DvGlyph.Trash, tint = Color.White, sizeDp = 14)
                            }
                        }
                    }
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Spacer(Modifier.height(10.dp))
                    }
                }
            }
        }
    }

    pendingRemove?.let { record ->
        // 删除前二次确认：与删源同一套惯例（surface 容器、danger 色确认按钮）。
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            containerColor = p.surface,
            title = { Text("移除这条观看记录？", style = DvType.SectionTitle, color = p.text) },
            text = {
                Column {
                    // 弹窗有自己的 window，不处理的话删除确认一出来系统栏就冒回去。
                    DialogFullscreen()
                    Text(
                        "会从这台设备的继续观看和观看历史里移除；重新播放会再产生新记录。",
                        style = DvType.Caption,
                        color = p.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { confirmRemove(record) }) {
                    Text("删除", color = p.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemove = null }) {
                    Text("取消", color = p.muted)
                }
            },
        )
    }
}

/**
 * 加载中的骨架：版式和对应页签一致（继续观看沿用 16:9 卡，收藏用海报）。
 * 只铺前三行，数据回来后直接换成真卡片，位置不跳。
 */
@Composable
private fun WatchSkeleton(wide: Boolean) {
    LazyVerticalGrid(
        columns = if (wide) {
            GridCells.Adaptive(minSize = 150.dp)
        } else {
            GridCells.Fixed(LocalDvWindow.current.gridColumns())
        },
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = DvSpace.Gutter,
            end = DvSpace.Gutter,
            bottom = TabReserve,
        ),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        userScrollEnabled = false,
    ) {
        items(if (wide) 6 else 9) {
            if (wide) SkeletonWideCard() else SkeletonPoster()
        }
    }
}

@Composable
private fun SkeletonWideCard() {
    Column(modifier = Modifier.fillMaxWidth()) {
        DvSkeleton(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f),
            corner = 10.dp,
        )
        DvSkeleton(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth(0.82f)
                .height(12.dp),
            corner = 4.dp,
        )
        DvSkeleton(
            Modifier
                .padding(top = 6.dp)
                .width(64.dp)
                .height(10.dp),
            corner = 4.dp,
        )
    }
}

@Composable
private fun SkeletonPoster() {
    Column(modifier = Modifier.fillMaxWidth()) {
        DvSkeleton(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f),
            corner = DvRadius.Poster,
        )
        DvSkeleton(
            Modifier
                .padding(top = 8.dp)
                .fillMaxWidth(0.75f)
                .height(12.dp),
            corner = 4.dp,
        )
    }
}
