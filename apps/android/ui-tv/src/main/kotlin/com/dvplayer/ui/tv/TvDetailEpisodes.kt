package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.data.childrenAll
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvColors
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.async

/**
 * TV 详情页的剧集列表（选集 / 季切换）：数据口径与手机详情页同一条管线，
 * 卡片与胶囊用 TV 遥控器语言（焦点放大 + 2dp 主色焦点环）。
 *
 * 取数（[TvDetailScreen] 的详情 effect 内调用 [loadDetailEpisodes]）：
 * 季 / 单集入口先上溯到整部剧（[resolveSeries]，继续观看的记录只带季 id，
 * 不上溯就只有一季），再列季、拿选中那一季的集；单季（singleChildId）少走
 * 一步。集按集号升序、分批取全合并按 Id 去重（[DvRepository.childrenAll]）。
 * 续播集挑选顺序照桌面端 / 手机端（[pickResumeEpisode]）。
 */

/** 「已看」的进度阈值（手机详情页选集卡 / macOS / Windows 详情页同一条）：≥ 99.5% 算已看。 */
internal const val EpisodeWatchedThreshold = 0.995

/** 选集卡细进度条起画阈值：≤ 1% 算还没开始看，不画条（三端详情页同口径）。 */
internal const val EpisodeProgressMinFraction = 0.01

/**
 * 「已看」判定：服务器标记已看（Emby `UserData.Played` / 飞牛 `watched`），
 * 或进度 ≥ [EpisodeWatchedThreshold]。没看过 / 源不支持时核心省略 isWatched，
 * 只认 true（与手机侧 isItemWatched 同口径）。
 */
internal fun isEpisodeWatched(item: MediaItem): Boolean =
    item.isWatched == true || item.progress >= EpisodeWatchedThreshold

/**
 * 选集卡细进度条画不画：没开始（≤1%）和已看完（≥99.5%）都不画——满格条会
 * 让人以为没看完，看完了的交给角标表达（macOS / Windows 详情页同口径）。
 */
internal fun showsEpisodeProgress(progress: Double): Boolean =
    progress > EpisodeProgressMinFraction && progress < EpisodeWatchedThreshold

/**
 * 详情页的续播集，顺序照桌面端（手机侧 pickResumeEpisode 同口径）：
 * 1. 入口就是某一集（继续观看卡带来的当前集）→ 先认它，0% 也认；
 * 2. 否则认这一季里最近播放的一集（`records` 已按 lastPlayed 倒序）；
 * 3. 最后才退回「第一条看到一半的集」——服务器上残留的旧进度会让详情页
 *    和继续观看卡显示不同的集。
 */
internal fun pickResumeEpisode(
    episodes: List<MediaItem>,
    records: List<PlayRecord>,
    entryId: String,
): MediaItem? {
    val byId = episodes.associateBy { it.id }
    byId[entryId]?.let { return it }
    val recent = records.firstOrNull { it.itemId in byId && it.progress < EpisodeWatchedThreshold }
    if (recent != null) byId[recent.itemId]?.let { return it }
    return episodes.firstOrNull { it.progress > EpisodeProgressMinFraction && it.progress < EpisodeWatchedThreshold }
}

/**
 * 详情页的「选中集」解析（高亮 / 播放按钮 / 版本解析都跟它走）。
 *
 * 顺序：保留用户已选的（[keptSelectionId]，还在当前集列表里才有效——切季
 * 后旧季的选中集自然失效）→ 续播集 → 本季第 1 集 → 播放条目兜底。
 * TV 没有手机侧「播放结束回来切到刚播的那集」那一支：详情页不订阅播放
 * 事件，退出播放重进详情会重跑取数 effect，续播集自然跟上。
 */
internal fun resolveSelectedEpisode(
    episodes: List<MediaItem>,
    resumeEpisodeId: String?,
    fallbackId: String?,
    keptSelectionId: String?,
): String? =
    keptSelectionId?.takeIf { id -> episodes.any { it.id == id } }
        ?: resumeEpisodeId
        ?: episodes.firstOrNull()?.id
        ?: fallbackId

/**
 * 季 / 单集详情上溯到整部剧，返回 (剧 id, 要选中的季 id)；
 * 电影 / 剧集本身返回 null，不用上溯。判定纯函数 [seriesTarget]，
 * 父级详情取不到（源不支持）返回 null。
 */
internal suspend fun resolveSeries(
    repo: DvRepository,
    detail: MediaDetail?,
    requestedId: String,
): Pair<String, String?>? {
    val d = detail ?: return null
    val kind = d.kind.lowercase()
    if (kind != "season" && kind != "episode") return null
    val parent = d.parentId?.takeIf { it.isNotBlank() && it != requestedId } ?: return null
    val parentDetail = runCatchingNoCancellation { repo.detail(parent) }.getOrNull() ?: return null
    return seriesTarget(d, parentDetail, requestedId)
}

/** 纯逻辑：给定季 / 单集详情和它父级的详情，算出剧 id 与要选中的季。 */
internal fun seriesTarget(
    detail: MediaDetail,
    parent: MediaDetail,
    requestedId: String,
): Pair<String, String?>? {
    val kind = detail.kind.lowercase()
    if (kind != "season" && kind != "episode") return null
    val parentId = detail.parentId?.takeIf { it.isNotBlank() && it != requestedId } ?: return null
    return when (parent.kind.lowercase()) {
        "season" -> {
            // 单集的父级是季，再上一层才是剧。
            val seriesId = parent.parentId?.takeIf { it.isNotBlank() } ?: return null
            seriesId to if (kind == "episode") parentId else null
        }
        "series", "tv", "folder" -> parentId to if (kind == "season") detail.id else null
        else -> null
    }
}

/** 季切换胶囊的标签：有季号就按两位补零显示，没有就用标题 / 序号（手机侧同口径）。 */
internal fun seasonTabLabel(season: MediaItem, index: Int): String {
    val n = season.seasonNumber ?: return season.title.ifBlank { "第 ${index + 1} 季" }
    return "S${n.toString().padStart(2, '0')}"
}

/** 选集卡的主标签：有集号给「第 N 集」，没有退标题（手机侧 EpisodeCard 同口径）。 */
internal fun episodeLabel(ep: MediaItem, index: Int): String {
    val n = ep.episodeNumber?.takeIf { it > 0 } ?: return ep.title
    return "第 $n 集"
}

/** 选集卡第二行的集名：刮削出来的才显示；没刮削（空串或就是主标签串）不占位。 */
internal fun episodeName(ep: MediaItem, index: Int): String? {
    val label = episodeLabel(ep, index)
    return ep.title.trim().takeIf { it.isNotBlank() && it != label }
}

/**
 * 详情页剧集列表的取数（在详情 effect 的成功分支里调用）：列季 → 拿选中
 * 那一季的集 → 续播集 / 选中集解析。失败一律退空列表，不挡详情首屏。
 */
internal suspend fun loadDetailEpisodes(
    repo: DvRepository,
    detail: MediaDetail,
    entryId: String,
    seasons: List<MediaItem>,
    selectedSeasonId: String?,
    pendingSeasonId: String?,
    keptSelectionId: String?,
): EpisodeLists {
    // 续播记录（全源）与选集列表并行取：以前等选集全部翻完页才发 records，
    // 慢源记录会拖住首屏选集就绪。
    return kotlinx.coroutines.coroutineScope {
        val recordsDeferred = async {
            runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
        }
        // 统一走 childrenAll 分批取全：游标源第一页可能不足 200 条但仍有下一页，
        // 只取第一页会静默丢集。
        val kids = runCatchingNoCancellation {
            repo.childrenAll(detail.singleChildId ?: detail.id, pageSize = 200)
        }.getOrDefault(emptyList())
        val outSeasons: List<MediaItem>
        val chosen: String?
        val outEpisodes: List<MediaItem>
        if (kids.any { it.kind == "season" }) {
            // 多季：按季号排，默认停在入口那一季（从继续观看进来时是 S02）。
            val sorted = kids.sortedBy { it.seasonNumber ?: 0 }
            outSeasons = sorted
            chosen = selectedSeasonId?.takeIf { id -> sorted.any { it.id == id } }
                ?: pendingSeasonId?.takeIf { id -> sorted.any { it.id == id } }
                ?: sorted.firstOrNull()?.id
            // 分批取全（合并按 Id 去重）：单季可能超一页，一次取 500 会截断丢集。
            outEpisodes = chosen?.let { id ->
                runCatchingNoCancellation { repo.childrenAll(id) }.getOrDefault(emptyList())
            } ?: emptyList()
        } else {
            outSeasons = emptyList()
            chosen = null
            outEpisodes = kids
        }
        // 按集号升序：接口多半按「最近添加」倒序给，直接摆出来是 E13、E12…
        val episodes = outEpisodes
            .filter { ep -> ep.kind == "episode" || ep.isPlayable }
            .sortedBy { ep -> ep.episodeNumber ?: Int.MAX_VALUE }
        // 续播点：剧集看有进度的那一集，电影看自己的播放记录。
        val records = recordsDeferred.await()
        val resumeEp = pickResumeEpisode(episodes, records, entryId)
        // 电影自己的续播点（秒）：跨源 / Trakt 续播合并裁决用（与手机详情页
        // movieOwnResumeSeconds 同口径）；剧集 / 没有记录为 null。
        val ownResumeSeconds = if (detail.kind == "movie" || detail.kind == "video") {
            records.firstOrNull {
                it.itemId == detail.playItemId || it.itemId == detail.id || it.itemId == entryId
            }?.positionSeconds
        } else {
            null
        }
        EpisodeLists(
            seasons = outSeasons,
            selectedSeasonId = chosen,
            episodes = episodes,
            resumeEpisodeId = resumeEp?.id,
            selectedEpisodeId = resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = resumeEp?.id,
                fallbackId = detail.playItemId ?: detail.id,
                keptSelectionId = keptSelectionId,
            ),
            ownResumeSeconds = ownResumeSeconds,
            records = records,
        )
    }
}

/**
 * 播放按钮副文案（与手机详情页 PlayPill 的 meta 同口径）：
 * 剧集给「S1 E2 · 00:22」，电影有续播进度给「00:22」，没进度时为空不占位。
 * 秒数取 [records] 里目标条目的 positionSeconds，门槛 5 秒（手机同款）。
 */
internal fun detailPlayMeta(
    selectedEpisode: MediaItem?,
    seasons: List<MediaItem>,
    selectedSeasonId: String?,
    records: List<PlayRecord>,
    targetId: String,
): String? {
    val seasonNo = seasons.firstOrNull { it.id == selectedSeasonId }?.seasonNumber
    val episodeNo = selectedEpisode?.episodeNumber?.takeIf { it > 0 }
    val positionSeconds = records.firstOrNull { it.itemId == targetId }
        ?.positionSeconds
        ?.takeIf { it >= 5 }
        ?: 0L
    return buildString {
        if (episodeNo != null) append(if (seasonNo != null) "S$seasonNo E$episodeNo" else "E$episodeNo")
        if (positionSeconds > 0) {
            if (isNotEmpty()) append(" · ")
            append(clockLabel(positionSeconds * 1000))
        }
    }.takeIf { it.isNotEmpty() }
}

/** [loadDetailEpisodes] 的一次产出：季 / 选中季 / 集 / 续播集 / 选中集 / 电影自有续播点 / 播放记录。 */
internal data class EpisodeLists(
    val seasons: List<MediaItem>,
    val selectedSeasonId: String?,
    val episodes: List<MediaItem>,
    val resumeEpisodeId: String?,
    val selectedEpisodeId: String?,
    /** 电影自己的续播点（秒）；剧集 / 无记录为 null。合并裁决的 own 值。 */
    val ownResumeSeconds: Long? = null,
    val records: List<PlayRecord> = emptyList(),
)

/**
 * 季切换行：标题 + 季胶囊横排（多季才渲染，单季没有可切的）。胶囊用
 * [TvPill]（焦点环 + 选中态），OK 换季；行内横向滚动防季多裁切。
 */
@Composable
internal fun TvSeasonStrip(
    seasons: List<MediaItem>,
    selectedSeasonId: String?,
    onSelectSeason: (MediaItem) -> Unit,
) {
    val palette = DvTheme.palette
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "季",
                color = palette.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "${seasons.size} 季",
                color = palette.faint,
                fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            seasons.forEachIndexed { index, season ->
                TvPill(
                    text = seasonTabLabel(season, index),
                    selected = season.id == selectedSeasonId,
                    onClick = { onSelectSeason(season) },
                )
            }
        }
    }
}

/**
 * 选集行：标题 + 集数尾标 + 卡片横排。卡片 OK 起播该集（TV 遥控器形态，
 * 不做手机侧单击选中 / 双击播放的区分）。选中集强调色标签 + 进页自动滚到
 * 续播集（[TvDetailScreen] 的 episodeListState）。
 */
@Composable
internal fun TvEpisodeStrip(
    episodes: List<MediaItem>,
    trailing: String,
    selectedEpisodeId: String?,
    listState: LazyListState,
    episodeFocusRequester: (String) -> FocusRequester,
    onPlayEpisode: (MediaItem) -> Unit,
) {
    val palette = DvTheme.palette
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "选集",
                color = palette.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                trailing,
                color = palette.faint,
                fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        // contentPadding 给焦点放大留溢出位：LazyRow 会裁掉视口外的绘制，
        // 边缘卡放大后探出视口会被切角（同演职人员行口径）。
        LazyRow(
            state = listState,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        ) {
            itemsIndexed(episodes, key = { _, ep -> ep.id }) { index, ep ->
                TvEpisodeCard(
                    ep = ep,
                    index = index,
                    selected = ep.id == selectedEpisodeId,
                    focusRequester = episodeFocusRequester(ep.id),
                    onClick = { onPlayEpisode(ep) },
                )
            }
        }
    }
}

/**
 * 选集卡：16:9 剧照 + 集号角标 + 已看角标 + 细进度条，卡下「第 N 集」
 * （选中集强调色）+ 集名第二行。数据口径同手机侧 EpisodeCard（E 角标 /
 * 已看角标 / 进度条阈值），卡片语言同 TV 播放页选集卡（焦点放大 + 焦点环、
 * 进度条收进图内底边）。
 */
@Composable
private fun TvEpisodeCard(
    ep: MediaItem,
    index: Int,
    selected: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    val number = ep.episodeNumber?.takeIf { it > 0 }
    Column(
        Modifier
            .width(160.dp)
            .focusRequester(focusRequester)
            .tvFocusScale(focused)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = ep.backdropPath ?: ep.posterPath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 320,
            )
            if (number != null) {
                // 集号角标：同手机侧 E01 形态（左上、黑半透明底）。
                Text(
                    "E%02d".format(number),
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            if (isEpisodeWatched(ep)) {
                // 「已看」角标：绿勾 + 「已看」，与手机侧 WatchedBadge 同形态
                // （深色半透明底 + 固定亮绿，两主题下都够亮）。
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
            }
            if (showsEpisodeProgress(ep.progress)) {
                // 细进度条：收进图内底边、圆头、左右内缩（TV 播放页选集卡同款）。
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
                            .fillMaxWidth(ep.progress.toFloat().coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(palette.accent),
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        val label = episodeLabel(ep, index)
        Text(
            label,
            color = if (selected) palette.accent else palette.subtle,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val name = episodeName(ep, index)
        if (name != null) {
            Text(
                name,
                color = palette.faint,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}