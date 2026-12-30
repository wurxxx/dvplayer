package com.dvplayer.ui.tv

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.material3.Text
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvSkeleton
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.data.runCatchingNoCancellation

/**
 * TV 观看页：继续观看 / 观看历史 / 收藏三个子页签。
 *
 * 继续观看 / 观看历史数据都走 hub 的 [com.dvplayer.data.DvRepository.records]
 * （核心按 lastPlayed 排好的播放记录，跨源拼好，与手机侧 WatchScreen 同一
 * 条管线）：继续观看只列没看完的（有进度且未到 97%），观看历史列全部。
 * 收藏走 [com.dvplayer.data.DvRepository.favorites]（与手机
 * 侧同一条管线，不另造数据层）：2:3 海报卡，OK 落详情页；空了给引导文案。
 *
 * 与手机侧的差异：手机是「继续观看 + 收藏」两档，TV 这轮是「继续观看 +
 * 观看历史 + 收藏」三档——记录的两个视图不变，收藏档补齐手机同款管线。
 *
 * 当前源（TV 手动切源，[TvSourcePrefs]）非空时只列该源的记录 / 收藏；id
 * 不在配置里（源被删）退回全部。页头标题块已去掉（2026-12-14），
 * 子页签胶囊就是页面第一行。
 *
 * 刷新时机同手机侧：进入页签拉一次（组合重启即拉），从播放页 / 详情页
 * 回来靠 ON_RESUME 再拉一次，剩余时间 / 进度 / 收藏列表才不会停在上一次的值。
 */
/** 观看页三视图：继续观看 / 观看历史 / 收藏。 */
private enum class WatchView { CONTINUE, HISTORY, FAVORITES }

@Composable
fun TvWatchScreen(
    sourcePrefs: TvSourcePrefs,
    onPlayItem: (String) -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val repo = LocalDvRepo.current
    var records by remember { mutableStateOf<List<PlayRecord>>(emptyList()) }
    var favorites by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf(WatchView.CONTINUE) }
    // 待二次确认的记录：非空时弹删除确认（TvConfirmDialog，初始焦点落「取消」）。
    var pendingRemove by remember { mutableStateOf<PlayRecord?>(null) }
    val scope = rememberCoroutineScope()

    // 播放页是另一个 Activity，播完回来本页不会重组：监听 ON_RESUME 重拉。
    // 官方读法是 LocalActivity（lint ContextCastToActivity：LocalContext 不应
    // 强转 Activity）；LocalActivity 给的是框架 Activity 类型，没有 lifecycle
    // API，这里宿主必为 ComponentActivity（TV 三个 Activity 都是），安全转型
    // 取 LifecycleOwner。非 Activity 宿主（预览等）下为 null，observer 不挂。
    var resumeTick by remember { mutableIntStateOf(0) }
    val activity = LocalActivity.current as? androidx.activity.ComponentActivity
    DisposableEffect(activity) {
        // addObserver 会按当前状态补发一次 ON_RESUME，那次不算「从播放器回来」。
        var firstResume = true
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                if (firstResume) firstResume = false else resumeTick++
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

    androidx.compose.runtime.LaunchedEffect(resumeTick, repo.privacyRevision, repo.sourcesRevision) {
        records = runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
        favorites = runCatchingNoCancellation { repo.favorites() }.getOrNull()?.items.orEmpty()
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

    // 当前源（手动切源）非空时只列该源的记录 / 收藏；id 不在配置里（源被删）
    // 退回全部。持久当前源指向隐藏源时也退回全部；记录与收藏始终剔除隐私源。
    val activeId = scopedSourceId(sourcePrefs.activeSourceId, repo.normalConfigs)
    val privacyRevision = repo.privacyRevision
    val storeHealthy = repo.privacyStoreHealthy
    val normalRecords = remember(records, privacyRevision, storeHealthy) {
        records.filterNot { repo.isPrivateSource(it.sourceId) }
    }
    val normalFavorites = remember(favorites, privacyRevision, storeHealthy) {
        favorites.filterNot { repo.isPrivateSource(it.sourceId) }
    }
    val scoped = remember(normalRecords, activeId) {
        filterBySource(normalRecords, activeId) { it.sourceId }
    }
    val scopedFavorites = remember(normalFavorites, activeId) {
        filterBySource(normalFavorites, activeId) { it.sourceId }
    }
    // 继续观看：有进度且没看到尾的；观看历史：全部记录（核心已按最近排序）；
    // 收藏：全部收藏条目（核心排序，与手机侧观看页收藏档同源）。
    val continueRecords = remember(scoped) { continueViewOf(scoped) }
    // 记录视图（继续观看 / 观看历史）的列表；收藏视图不走它——条目类型不同。
    val shown = if (view == WatchView.HISTORY) scoped else continueRecords

    Column(Modifier.fillMaxSize()) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TvPill(
                text = "继续观看",
                selected = view == WatchView.CONTINUE,
                badge = continueRecords.size,
                onClick = { view = WatchView.CONTINUE },
            )
            TvPill(
                text = "观看历史",
                selected = view == WatchView.HISTORY,
                badge = scoped.size,
                onClick = { view = WatchView.HISTORY },
            )
            TvPill(
                text = "收藏",
                selected = view == WatchView.FAVORITES,
                badge = scopedFavorites.size,
                onClick = { view = WatchView.FAVORITES },
            )
        }
        Spacer(Modifier.height(16.dp))

        when {
            !loaded -> WatchSkeleton(poster = view == WatchView.FAVORITES)
            // 收藏视图整档处理：空了给引导文案，文案与手机侧同款。
            view == WatchView.FAVORITES -> if (scopedFavorites.isEmpty()) {
                TvEmptyHint(
                    glyph = DvGlyph.Heart,
                    title = "还没有收藏",
                    message = "详情页点「收藏」就会出现在这里。",
                )
            } else {
                LazyVerticalGrid(
                    // 收藏是 2:3 海报卡（TvPosterCard，搜索页同款）：比记录卡窄一档。
                    columns = GridCells.Adaptive(minSize = 140.dp),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    // contentPadding 给焦点放大留溢出位：网格裁掉视口外的绘制，
                    // 边缘卡聚焦放大（统一 1.06 档）后探出视口会被切环切角。
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    items(scopedFavorites, key = { it.id }) { item ->
                        TvPosterCard(
                            item = item,
                            onClick = { onOpenDetail(item.id) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            shown.isEmpty() -> TvEmptyHint(
                glyph = DvGlyph.Watch,
                title = if (view == WatchView.HISTORY) "还没有播放记录" else "没有继续观看的内容",
                message = if (view == WatchView.HISTORY) {
                    "从详情页开始播放，看过的内容会出现在这里。"
                } else {
                    "把片子追到一半，它会出现在这里。"
                },
            )
            else -> LazyVerticalGrid(
                // 16:9 宽卡按最小 200dp 铺：960dp 画布四列，卡片够大遥控好点。
                columns = GridCells.Adaptive(minSize = 200.dp),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                // contentPadding 给焦点放大留溢出位：网格裁掉视口外的绘制，
                // 边缘宽卡聚焦放大（统一 1.06 档，每侧溢出 ≤6.8dp）不被切。
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                items(shown, key = { it.itemId }) { record ->
                    TvRecordCard(record, onPlay = { onPlayItem(record.itemId) }, onRemove = { pendingRemove = record })
                }
            }
        }
    }

    pendingRemove?.let { record ->
        // 删除确认弹层：源管理同款（初始焦点落「取消」）。
        TvConfirmDialog(
            title = "移除观看记录",
            message = "「${recordTitle(record)}」会从记录列表移除；重新播放会再产生新记录。",
            confirmText = "删除",
            onConfirm = { confirmRemove(record) },
            onDismiss = { pendingRemove = null },
        )
    }
}

/**
 * 继续观看 / 观看历史的 16:9 卡：横版剧照优先（缺了回退海报），源徽标标出处，
 * 底部进度条 + 剩余时间角标（与首页续播卡同一套语言）。OK 直接进播放
 * （路由约定：记录就是续播，不绕详情页）；长按 OK（500ms）请求删除，
 * 与隐私标题长按同一套三态机（[TvLongPressStateMachine]）。
 */
@Composable
private fun TvRecordCard(record: PlayRecord, onPlay: () -> Unit, onRemove: () -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    // 长按删除接线：DOWN 不消费（短按仍走普通点击进播放），触发后消费 UP
    // 阻止再合成一次点击；失焦 / 移除取消计时。
    val machine = remember { TvLongPressStateMachine() }
    var timerJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val currentOnRemove by rememberUpdatedState(onRemove)
    DisposableEffect(Unit) {
        onDispose { timerJob?.cancel() }
    }
    Column(Modifier.fillMaxWidth().tvFocusScale(focused)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                // 显式可聚焦：长按删除要在聚焦卡上收 OK 按键（与源管理行、
                // 隐私标题长按同一口径——clickable 不保证成为焦点目标）。
                .focusable()
                .onFocusChanged { focusState ->
                    focused = focusState.isFocused
                    if (!focusState.isFocused) {
                        timerJob?.cancel()
                        timerJob = null
                        machine.handle(TvLongPressEvent.Cancelled)
                    }
                }
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.DirectionCenter && event.key != Key.Enter) {
                        return@onPreviewKeyEvent false
                    }
                    when (event.type) {
                        KeyEventType.KeyDown -> {
                            if (machine.state == TvLongPressState.Idle) {
                                machine.handle(TvLongPressEvent.Pressed)
                                timerJob?.cancel()
                                timerJob = scope.launch {
                                    delay(TvLongPressHoldMs)
                                    val fired = machine.handle(TvLongPressEvent.Timeout)
                                    if (fired.trigger) currentOnRemove()
                                }
                            }
                            false
                        }
                        KeyEventType.KeyUp -> {
                            timerJob?.cancel()
                            timerJob = null
                            val fired = machine.state == TvLongPressState.Fired
                            machine.handle(TvLongPressEvent.Released)
                            fired
                        }
                        else -> false
                    }
                }
                .clickable(interactionSource = interactionSource, indication = null, onClick = onPlay)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = record.backdropPath?.takeIf { it.isNotBlank() } ?: record.posterPath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 480,
            )
            SourceBadge(record.sourceId, Modifier.align(Alignment.TopStart).padding(6.dp))
            // 聚焦时提示长按删除入口（可发现性；与剩余时间角标同款底色语言）。
            if (focused) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "长按 OK 删除",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            // 进度条收进 thumbnail 内部底边：圆头细条、左右各内缩 8dp、
            // 底边离下沿 4dp，轨道与填充都按圆角裁切（与首页续播卡同款）。
            // 原先贴底边整幅绘制且不裁切：方角端头探出图片圆角压在边框上，
            // 聚焦时又与 2dp 焦点环重叠；收进后焦点 / 非焦点两态都不碰边框。
            if (record.progress > 0.0) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 8.dp, end = 8.dp, bottom = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.5f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(record.progress.coerceIn(0.0, 1.0).toFloat())
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(palette.accent),
                    )
                }
            }
            // 剩余时间 / 已看完角标：压在进度条上方右下角；进度条内缩后
            // 上移 2dp（bottom 7→9），与条顶留 2dp 间距。
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 6.dp, bottom = 9.dp)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(
                    text = if (record.progress >= 0.98 || record.durationSeconds <= 0) {
                        "已看完"
                    } else {
                        remainingLabel(record.durationSeconds - record.positionSeconds)
                    },
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            recordTitle(record),
            color = palette.subtle,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val sub = recordSub(record)
        if (sub.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                sub,
                color = palette.faint,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 加载中的骨架：版式跟当前视图一致（记录 16:9 卡 / 收藏 2:3 海报），数据回来后直接换成真卡片。 */
@Composable
private fun WatchSkeleton(poster: Boolean = false) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = if (poster) 140.dp else 200.dp),
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        // 与真卡网格同 contentPadding：数据到达换真卡时版式不跳。
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
        userScrollEnabled = false,
    ) {
        items(8) {
            Column(Modifier.fillMaxWidth()) {
                DvSkeleton(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(if (poster) 2f / 3f else 16f / 9f),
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
    }
}

// ------------------------------------------------------------------ 记录文案
// 标题 / 副标题按 TV 口径拼：与手机侧（ui-phone Components.kt 的
// recordTitle / recordSub）结构相似、文案各自独立——手机用 cleanTitle + 集文件名
// 回退 + clockLabel（「还剩 24:15」），TV 用原标题 + remainingLabel（「剩 3 分钟」）。

/** 继续观看卡的标题：优先核心补齐的剧名「剧名 · 第 N 集」；季集号由副标题负责，不重复。 */
internal fun recordTitle(record: PlayRecord): String {
    val series = record.seriesTitle?.trim().orEmpty()
    val episode = record.episodeNumber?.takeIf { it > 0 }
    if (series.isNotEmpty()) {
        return if (episode != null) "$series · 第 $episode 集" else series
    }
    return record.title
}

/** 副标题：`S05E01 · 剩 24 分钟` / `已看完`；剩余时间永远显示。 */
internal fun recordSub(record: PlayRecord): String {
    val parts = mutableListOf<String>()
    val episode = record.episodeNumber?.takeIf { it > 0 }
    if (episode != null) {
        val season = record.seasonNumber?.takeIf { it > 0 }
        parts += if (season != null) "S%02dE%02d".format(season, episode) else "E%02d".format(episode)
    }
    val left = (record.durationSeconds - record.positionSeconds).coerceAtLeast(0)
    parts += if (record.progress >= 0.98 || record.durationSeconds <= 0) {
        "已看完"
    } else {
        remainingLabel(left)
    }
    return parts.joinToString(" · ")
}

// ------------------------------------------------------------------ 三视图分类与按源过滤

/**
 * 当前源（手动切源，[TvSourcePrefs]）的生效 id：activeId 还在配置里才生效；
 * 空、或源被删（id 不在 configs 里）退回 null = 全部源（跨源聚合）。
 */
internal fun scopedSourceId(activeId: String, configs: List<SourceConfig>): String? =
    activeId.takeIf { id -> configs.any { it.id == id } }

/**
 * 记录 / 收藏按当前源过滤：activeId 为 null 全量放行；否则只留
 * sourceIdOf 命中的条目。records / favorites 本身是 hub 级跨源的，
 * 过滤在客户端做、不用重拉。
 */
internal fun <T> filterBySource(
    items: List<T>,
    activeId: String?,
    sourceIdOf: (T) -> String,
): List<T> =
    if (activeId == null) items else items.filter { sourceIdOf(it) == activeId }

/**
 * 继续观看视图：有进度且没看到尾的（0.97 阈值）；时长未知（0）按没看完
 * 处理。观看历史视图不走这个过滤（全部记录，核心已按最近排序）；收藏
 * 视图条目类型不同，也不走。
 */
internal fun continueViewOf(records: List<PlayRecord>): List<PlayRecord> =
    records.filter {
        it.positionSeconds > 0 &&
            (it.durationSeconds == 0L || it.progress < 0.97)
    }