package com.dvplayer.ui.phone.screens

import com.dvplayer.core.readableResolution
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.ItemSource
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import androidx.compose.ui.unit.Dp
import com.dvplayer.ui.phone.ui.RemoteImage
import com.dvplayer.ui.phone.ui.IconAction
import com.dvplayer.core.Person
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.aspectRatio
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvOnImage
import com.dvplayer.design.DvPalette
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSafeTop
import com.dvplayer.design.DvSkeleton
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.data.TrackLabels
import com.dvplayer.data.download.DownloadIndex
import com.dvplayer.data.download.DownloadStatus
import com.dvplayer.data.download.MediaDownloadManager
import com.dvplayer.data.download.MediaDownloadPolicy
import com.dvplayer.data.episodeSectionTrailing
import com.dvplayer.data.trakt.ResumeMerge
import com.dvplayer.data.trakt.TraktClient
import com.dvplayer.data.trakt.TraktPanelState
import com.dvplayer.data.trakt.crossEpisodeProgress
import com.dvplayer.data.trakt.isTraktSeriesKind
import com.dvplayer.data.TrackPrefs
import com.dvplayer.data.childrenAll
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.PickerSheet
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import com.dvplayer.ui.phone.ui.PosterFieldBackdrop
import com.dvplayer.ui.phone.ui.runtimeLabel
import com.dvplayer.ui.phone.ui.cleanTitle
import com.dvplayer.ui.phone.ui.WatchedBadge
import com.dvplayer.ui.phone.ui.isItemWatched
import com.dvplayer.ui.phone.ui.showsEpisodeProgress
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.dvplayer.data.runCatchingNoCancellation

/**
 * 手机详情页信息区起点：屏高的 40%。
 *
 * 一张预合成位图当整个滚动内容的背景（清晰顶随内容上移 +
 * 融合带连续变柔 + 糊场延续，见 PosterFieldBackdrop）+ 保色相低 alpha
 * scrim，hero 文案居中排在这一位置往下；没有面板、没有面板上沿、没有
 * 第二条结构边。
 */
internal const val InfoTopFraction = 0.40f

/**
 * 跨源同集进度探测的并发上限：每个候选源都要跑 childrenAll + playSource，
 * 会占核心 queries / lists 槽位；多源同时下钻会把随后进入详情的 detail 主请求
 * 挤出闸门（旧探测切页取消协程也打断不了原生调用）。限 2 路，探测只影响续播
 * 时间合并，晚到不挡页面显示。开 `internal` 供单测直接钉住并发上限与取消释放。
 */
internal val CrossEpisodeProbeSlots = Semaphore(2)

/**
 * 详情页，照 macOS 的 `DetailPage` 移植；手机路径：
 *
 * - 背景是 **一张预合成位图（清晰顶随内容上移 + 融合带 + 糊场延续）+
 *   保色相低 alpha scrim**（铺满整个滚动内容，滚到底也是它；文字 / 按钮
 *   浮在上面）；
 * - hero 文案居中：标题 / meta / 简介 / 播放胶囊 / 动作行水平居中，
 *   分区标题左对齐；
 * - meta 行 = 星评 · 年 · 时长 · 单个质量 badge（CapyPlayer 形态），技术
 *   chip 排去掉（4k / DTS 等技术信息底部媒体信息已有，不丢信息）；
 * - 播放胶囊白底深字两行；动作行描线圆钮；
 * - 媒体信息 / 存储位置 / 链接 / 资源卡套半透玻璃底（低 alpha 透氛围 wash +
 *   细描边），不回实心色块。
 *
 * 背景全设备统一为海报场（PosterFieldBackdrop）；平板双栏去左海报、
 * 信息通栏，背景同口径，无图回深纯色底。
 */
@Composable
fun DetailScreen(
    repo: DvRepository,
    itemId: String,
    onBack: () -> Unit,
    /**
     * 起播回调。第 5 参 = 跨源 / Trakt 续播合并意见（秒）：null = 没有意见
     * （播放器按自己的续播点起），0 = 别处已看完、从头播，>0 = 从这一秒起播
     * （不回退本地进度，见 PlaybackActivity 的 resume_ms）。
     */
    onPlay: (String, String?, Boolean, String?, Long?) -> Unit,
    /** 「资源」卡点其它源：切到那个源的详情（桌面 SourceCard 同行为）。 */
    onOpenDetail: (String) -> Unit,
    /** 当前内存隐私会话源 id：仅当条目属于该源时放行该源自己的版本行，其余情况为 null。 */
    privateSessionSourceId: String? = null,
    /** 打开下载管理弹层（下载钮入队后 / 点进行中或已完成的任务时）。 */
    onOpenDownloads: () -> Unit = {},
) {
    // 详情页整页压在大图（它的模糊版）上：浅色主题下背景压白雾、正文和卡片走浅色，
    // 深色主题照旧。深浅和强调色都跟随 App 设置（不能自己读系统主题——那样在
    // 「固定浅色 / 固定深色」下会和其它页不一致，主题色也会掉回默认蓝）。
    DetailBody(
        repo = repo,
        itemId = itemId,
        onBack = onBack,
        onPlay = onPlay,
        onOpenDetail = onOpenDetail,
        privateSessionSourceId = privateSessionSourceId,
        onOpenDownloads = onOpenDownloads,
    )
}

@Composable
private fun DetailBody(
    repo: DvRepository,
    itemId: String,
    onBack: () -> Unit,
    onPlay: (String, String?, Boolean, String?, Long?) -> Unit,
    onOpenDetail: (String) -> Unit,
    privateSessionSourceId: String?,
    onOpenDownloads: () -> Unit = {},
) {
    val p = DvTheme.palette
    val window = LocalDvWindow.current
    // 平板（medium 及以上）：信息区通栏排，背景海报场承载主视觉。
    val twoColumn = window.medium
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // 播放结束的版本号：播放中进度只写到服务端 / 本地，详情页这份是播放前的
    // 快照。每 +1 就重取一次，让「播放 第 22 集 01:30」跟上真实进度
    // （对齐桌面版的 dvPlayerPlaybackClosed → DetailCache.drop + load()）。
    val playbackRevision by PlaybackEvents.revision.collectAsState()
    // 页面状态按（仓库, 条目 id）寄存在组合外面：Detail→Detail（演员作品 /
    // 相关影视 / 跨源资源条目）压新页时，媒体栈 AnimatedContent 会把本页移出
    // 组合，`remember` 的东西全丢；返回时直接复用缓存（CategoryState /
    // SourceListState 同一套约定，见 [DetailState]）——不重拉、不丢滚动 /
    // 选中集 / 季 / 续播定位。是否重取由守卫决定：播放修订 / 切季 / 已看修订
    // 任一变了才静默重取（续播点、已看角标、跨源可用性要跟上）。
    val state = rememberDetailState(repo, itemId, playbackRevision)
    // 「资源」跨源条目 / 版本行（含离线不可用行）：不挡首屏，到了再渲染该分栏。
    var sources by state.sources
    var currentOnly by state.currentOnly
    var pickedVersionId by state.pickedVersionId
    var versionTick by state.versionTick
    var showVersionMenu by state.showVersionMenu
    var showVersionPrefs by state.showVersionPrefs
    var playAfterVersionPick by state.playAfterVersionPick
    var playFromStartAfterPick by state.playFromStartAfterPick
    var detail by state.detail
    var favorite by state.favorite
    var watched by state.watched
    var error by state.error
    var episodes by state.episodes
    // 季 / 多季：继续观看只带季 id，详情页上溯到整部剧后显示季切换条。
    var seasons by state.seasons
    var selectedSeasonId by state.selectedSeasonId
    // 上溯时记下入口那一季，整部剧加载出来后默认选中它。
    var pendingSeasonId by state.pendingSeasonId
    var resolvedId by state.resolvedId
    // 用户点季切换时 +1：effect 重跑，详情 / 演职员按当前季重取，选中集也
    // 重新解析（媒体信息跟着新选中集重取）。
    var seasonTick by state.seasonTick
    var people by state.people
    var mediaInfo by state.mediaInfo
    // 详情页选的音轨 / 字幕：按条目存进 TrackPrefs（和桌面 trackKey 同口径），
    // 播放页起播时自动应用。初值 -1 = 没选过，媒体信息到了再按存值 / 默认轨对齐。
    var audioChoice by state.audioChoice
    var subtitleChoice by state.subtitleChoice
    var pickingAudio by state.pickingAudio
    var pickingSubtitle by state.pickingSubtitle
    var showTraktPanel by state.showTraktPanel
    // 选集：按季动态分出的快捷段要能把这一行滚过去。跟数据一起寄存，返回不丢定位。
    val episodeListState = state.episodeListState
    // 滚动内容高度（px）：手机背景预合成位图按它出图（清晰顶 + 融合带 +
    // 糊场延续铺满整个滚动内容，见 PosterFieldBackdrop）。
    var contentHeight by state.contentHeight
    var selectedRangeFrom by state.selectedRangeFrom
    // 续播集的集号与 id：集号做分段高亮的兜底，id 用于首屏自动定位到
    // 看到一半的那一集（macOS 的 autoJumpToResumeIfNeeded）。
    var resumeEpisode by state.resumeEpisode
    var resumeEpisodeId by state.resumeEpisodeId
    var didAutoJumpEpisode by state.didAutoJumpEpisode
    // 上次解析选中集时见过的播放版本号：区分「第一次进页面」和「播放结束回来」
    // ——后者要把选中集切到「刚播的那集」（见 [resolveSelectedEpisode]）。
    // 首次寄存时对齐到当前修订（[rememberDetailState] 传入）：新页面实例不把
    // 进程里早先的播放当成「播放结束回来」；返回复用时不动——它记的是本页
    // 上次见过的值。
    var lastPlaybackRevision by state.lastPlaybackRevision
    // 选中集：单击选中并高亮，媒体信息 / 播放按钮 / 轨道选择都跟着它；
    // 双击才起播。初始 = 续播集（有则）否则本季第 1 集，与原媒体信息目标同口径。
    var selectedEpisodeId by state.selectedEpisodeId
    // 轨道偏好的键：选中集优先、电影回退到条目 id（桌面版 DetailPage.trackKey
    // 同口径）——偏好按条目存，不能全应用共享一个下标。
    val trackKey = selectedEpisodeId ?: itemId
    // 播放记录表：播放按钮的集号与续播位置按 selectedEpisodeId + 这张表实时
    // 派生——单击换集后按钮文案要立刻跟，不能只在加载 effect 里
    // 算一次，否则按钮停在旧集号上。
    var playRecords by state.playRecords
    // Trakt 整片进度（仅电影）：跟详情一起寄存，返回本页不重拉。
    var traktProgress by state.traktProgress
    // 跨源同集进度最大值（仅剧集）：跟详情一起寄存，返回本页不重扫。
    var crossEpisodeBest by state.crossEpisodeBest
    // 双击判定用：上一击的集与时刻（SystemClock.uptimeMillis）。
    var lastTapEpisodeId by state.lastTapEpisodeId
    var lastTapAt by state.lastTapAt
    // 上溯后的 id：从季 / 单集进来时收藏、播放、资源都按整部剧走。
    val effectiveId = resolvedId ?: itemId
    // 版本归属的条目：电影是它自己，剧集是当前选中的那一集（有则）。
    val versionTargetId = selectedEpisodeId ?: effectiveId

    // 真正可以交给 playSource 的条目：剧集必须落到具体一集，绝不能把
    // series:/season: 容器 id 直接传给播放器；选集还没回来时优先使用详情
    // 自带的首集（playItemId），否则返回 null 由点击处拦截并提示。
    fun currentPlayableTarget(): String? {
        val d = detail
        val containerKind = d?.kind?.lowercase()
        val needsEpisode = containerKind == "series" || containerKind == "tv" || seasons.isNotEmpty()
        if (!needsEpisode) {
            return d?.playItemId?.takeIf(String::isNotBlank)
                ?: d?.singleChildId?.takeIf(String::isNotBlank)
                ?: effectiveId
        }
        return selectedEpisodeId?.takeIf { id -> episodes.any { it.id == id } }
            ?: resumeEpisodeId?.takeIf { id -> episodes.any { it.id == id } }
            ?: episodes.firstOrNull()?.id
            ?: d?.playItemId?.takeIf { it.isNotBlank() && it != d.id }
    }

    fun versionScopeFor(target: String): String {
        val ep = episodes.firstOrNull { it.id == target }
        val seasonNo = ep?.seasonNumber
            ?: seasons.firstOrNull { it.id == selectedSeasonId }?.seasonNumber
        return repo.versionPrefs.scope(
            kind = detail?.kind,
            tmdbId = detail?.tmdbId,
            imdbId = detail?.imdbId,
            title = detail?.title,
            year = detail?.releaseDate?.take(4)?.toIntOrNull(),
            season = seasonNo,
            episode = ep?.episodeNumber,
        )
    }

    fun resumeIdForVersion(target: String): String? =
        if (selectedEpisodeId != null && target == selectedEpisodeId) {
            resumeEpisodeId?.takeIf { it == target }
        } else {
            detail?.playItemId?.takeIf { it == target }
        }

    /** 这页详情是不是电影（单片）：续播合并只管电影；剧集跨源同集合并不做。 */
    fun isMovieDetail(): Boolean {
        val kind = detail?.kind?.lowercase() ?: return false
        return kind == "movie" || kind == "video"
    }

    /** 电影自己的续播点（秒）：与播放按钮文案（playTargetSeconds）同口径。 */
    fun movieOwnResumeSeconds(): Long {
        val rec = playRecords.firstOrNull { it.itemId == resumeEpisodeId }
            ?: playRecords.firstOrNull { it.itemId == effectiveId }
            ?: detail?.playItemId?.let { pid -> playRecords.firstOrNull { it.itemId == pid } }
        return rec?.positionSeconds ?: 0L
    }

    /**
     * 电影续播合并意见（跨源 + Trakt，与桌面 ApplyMergedResume 同语义）：
     * null = 没有意见（非电影 / 选中了具体集 / 没有任何跨源或 Trakt 进度），
     * 播放器按自己的续播点起；0 = 别处已看完，从头播；>0 = 起播候选秒。
     */
    fun mergedMovieStartSeconds(): Long? {
        if (selectedEpisodeId != null || !isMovieDetail()) return null
        val d = detail ?: return null
        val duration = d.runtimeSeconds ?: 0L
        val own = movieOwnResumeSeconds()
        // 记录停在片尾 = 已看完：这次从 0 起（与桌面同，先于合并判断）。
        if (own >= 5 && duration > 0 &&
            own.toDouble() / duration >= ResumeMerge.FINISHED_PROGRESS
        ) {
            return 0L
        }
        val best = ResumeMerge.bestProgress(sources.map { it.progress }, traktProgress)
        if (best <= 0.0) return null
        return ResumeMerge.resolve(
            ownSeconds = own,
            durationSeconds = duration,
            best = best,
        ).mergedStartSeconds
    }

    /**
     * 剧集续播合并意见（只比跨源同集；Trakt 不参与剧集合并，桌面同语义）：
     * null = 没有意见（电影 / 选中集不是续播集 / 没有跨源进度），播放器按
     * 自己的续播点起；0 = 别处已看完，从头播；>0 = 起播候选秒。
     *
     * own 与播放按钮文案（playTargetSeconds）同源：那一集的播放记录位置。
     */
    fun mergedEpisodeStartSeconds(): Long? {
        if (isMovieDetail()) return null
        val sel = selectedEpisodeId ?: return null
        // 只对续播集合并（选中集 == 续播集），与桌面同条件。
        if (sel != resumeEpisodeId) return null
        val best = crossEpisodeBest ?: return null
        val ep = episodes.firstOrNull { it.id == sel } ?: return null
        val duration = ep.runtimeSeconds ?: detail?.runtimeSeconds ?: 0L
        val own = playRecords.firstOrNull { it.itemId == sel }?.positionSeconds ?: 0L
        return ResumeMerge.resolve(
            ownSeconds = own,
            durationSeconds = duration,
            best = best,
        ).mergedStartSeconds
    }

    /** 起播时交给播放器的合并意见：从头播放优先（播放器会忽略续播点）。 */
    fun resumeOpinion(fromStart: Boolean): Long? =
        if (fromStart) null else (mergedMovieStartSeconds() ?: mergedEpisodeStartSeconds())

    fun startPlay(
        target: String? = null,
        parentId: String? = selectedSeasonId ?: effectiveId,
        fromStart: Boolean = false,
        title: String? = null,
    ) {
        val resolvedTarget = target?.takeIf(String::isNotBlank) ?: currentPlayableTarget()
        if (resolvedTarget == null) {
            DvToasts.show("选集还在加载，请稍候")
            return
        }
        val playTargetId = resolvedTarget
        // 只用已经为「当前这个目标」加载好的版本行解析版本偏好；版本列表还在路上
        //（跨源扫描可能很慢）或还是上一个目标的旧行时，不等也不重发跨源请求：
        // 直接按当前目标起播，避免详情刚打开时点播放很久没反应。
        // 与 macOS / Windows / TV 播放按钮同一口径：起播不等版本发现。
        val rows = if (
            playTargetId == versionTargetId &&
            state.sourcesTargetId == versionTargetId
        ) {
            sources
        } else {
            emptyList()
        }
        if (rows.isEmpty()) {
            onPlay(playTargetId, parentId, fromStart, title, resumeOpinion(fromStart))
            return
        }
        val picked = pickedVersionId?.let { id ->
            rows.firstOrNull { it.itemId == id && it.available }
        }
        val pick = repo.versionPrefs.resolve(
            rows = rows,
            scope = versionScopeFor(playTargetId),
            currentItemId = playTargetId,
            resumeItemId = resumeIdForVersion(playTargetId),
            explicitPick = picked,
        )
        if (pick.ask) {
            playAfterVersionPick = true
            playFromStartAfterPick = fromStart
            showVersionMenu = true
        } else {
            onPlay(
                pick.row.takeIf { it.available }?.itemId ?: playTargetId,
                parentId,
                fromStart,
                title,
                resumeOpinion(fromStart),
            )
        }
    }

    // 等主详情落地后再查版本 / 跨源资源：item_sources 会跨源搜索、翻页、探测
    // 候选版本，对尚未上溯的季 / 单集 id 更是白扫一轮；提前并发还会和主 detail
    // 重复请求同一条目并占住核心查询槽位。详情是首屏阻塞项，版本不挡它。
    val detailReady = detail != null
    LaunchedEffect(
        detailReady,
        versionTargetId, currentOnly, playbackRevision, resumeEpisodeId,
        episodes.size, detail?.tmdbId, detail?.kind, selectedSeasonId, versionTick, privateSessionSourceId,
    ) {
        if (!detailReady) return@LaunchedEffect
        // 指纹与 effect 键同一组值：全部没变（Detail→Detail 返回本页）→ 复用
        // 寄存的资源列表，不重发。失败不推进指纹，下次进入再试；失败期间
        // 旧列表留着（与列表页静默重拉失败留旧值同一口径）。
        val versionsKey = buildString {
            append(versionTargetId); append('|'); append(currentOnly); append('|')
            append(playbackRevision); append('|'); append(resumeEpisodeId); append('|')
            append(episodes.size); append('|'); append(detail?.tmdbId); append('|')
            append(detail?.kind); append('|'); append(selectedSeasonId); append('|')
            append(versionTick); append('|'); append(privateSessionSourceId)
        }
        if (state.versionsLoadedKey == versionsKey) return@LaunchedEffect
        runCatchingNoCancellation {
            if (privateSessionSourceId == null) repo.detailVersions(versionTargetId, currentOnly)
            else repo.detailVersions(versionTargetId, currentOnly, privateSessionSourceId)
        }.onSuccess { rows ->
            sources = rows
            state.sourcesTargetId = versionTargetId
            if (rows.isNotEmpty()) {
                val picked = pickedVersionId?.let { id ->
                    rows.firstOrNull { it.itemId == id && it.available }
                }
                val pick = repo.versionPrefs.resolve(
                    rows = rows,
                    scope = versionScopeFor(versionTargetId),
                    currentItemId = versionTargetId,
                    resumeItemId = resumeIdForVersion(versionTargetId),
                    explicitPick = picked,
                )
                pickedVersionId = pick.row
                    .takeIf { it.available && it.itemId != versionTargetId }
                    ?.itemId
            }
            state.versionsLoadedKey = versionsKey
        }
    }

    // —— Trakt 续播进度（仅电影）——
    val traktClient = remember(context) { TraktClient.shared(context) }
    var traktLoggedIn by remember {
        mutableStateOf(runCatching { traktClient.isLoggedIn() }.getOrDefault(false))
    }
    LaunchedEffect(
        effectiveId, detail?.kind, detail?.title, detail?.tmdbId, detail?.imdbId,
        playbackRevision, traktLoggedIn,
    ) {
        if (!traktLoggedIn || selectedEpisodeId != null || !isMovieDetail()) {
            traktProgress = null
            return@LaunchedEffect
        }
        val d = detail ?: return@LaunchedEffect
        val year = d.releaseDate?.take(4)?.toIntOrNull()
        // 匹配先走 TMDB / IMDb id（刮削记下的 id 不会和别的片子撞名），
        // 没有才按片名 + 年份；拿不到就当作没有进度、不参与合并。
        val match = runCatchingNoCancellation {
            traktClient.match(
                title = d.title,
                year = year,
                series = false,
                tmdbId = d.tmdbId,
                imdbId = d.imdbId,
            )
        }.getOrNull()
        traktProgress = if (match == null) {
            null
        } else {
            runCatchingNoCancellation {
                traktClient.playbackProgress(match, null, null)
            }.getOrNull()
        }
    }

    // —— Trakt 面板（评分 / 待看 / 收藏）——
    // 状态对象跟页面走（与 DetailState 同寄存约定），但每次打开弹层重新
    // load（同 macOS popover 的 .task）：匹配走库里的 TMDB / IMDb id 优先，
    // 剧集按整部剧匹配（detail 已上溯到剧，title 就是剧名）。
    val traktPanel = remember(traktClient) { TraktPanelState(traktClient) }
    LaunchedEffect(
        showTraktPanel, effectiveId, detail?.title, detail?.tmdbId, detail?.imdbId, detail?.kind,
    ) {
        if (!showTraktPanel) return@LaunchedEffect
        val d = detail ?: return@LaunchedEffect
        traktPanel.load(
            title = d.title,
            year = d.releaseDate?.take(4)?.toIntOrNull(),
            series = isTraktSeriesKind(d.kind),
            tmdbId = d.tmdbId,
            imdbId = d.imdbId,
        )
    }

    // —— 跨源同集合并（仅剧集）——
    // 选中集是续播集且多源时，去其它源找同季同集号的那一集，取最大进度
    // （桌面 loadCrossSourceEpisodeProgress 同口径；Trakt 不参与剧集合并）。
    // 列表必须用剧级行（itemSources(整部剧 id)，桌面 loadSources 同口径）：
    // sources 状态按 versionTargetId 取，选中集时是同集行（itemId 是集），
    // 而 crossEpisodeProgress 要从剧下钻找季 / 集，不能复用。
    // 条件不满足就清空意见，播放器按自己的续播点起。切季 / 换集时本 effect
    // 自动取消重跑，在飞的旧扫描不会写回新选中集。
    LaunchedEffect(
        selectedEpisodeId, resumeEpisodeId, episodes, detail?.kind,
        currentOnly, effectiveId,
    ) {
        if (isMovieDetail() || episodes.isEmpty() || currentOnly) {
            crossEpisodeBest = null
            return@LaunchedEffect
        }
        val sel = selectedEpisodeId
        if (sel == null || sel != resumeEpisodeId) {
            crossEpisodeBest = null
            return@LaunchedEffect
        }
        val ep = episodes.firstOrNull { it.id == sel }
        val number = ep?.episodeNumber
        if (ep == null || number == null) {
            // 未刮削目录没有集号：按序兜底也要个序号，没有就不合并。
            crossEpisodeBest = null
            return@LaunchedEffect
        }
        val season = ep.seasonNumber
            ?: seasons.firstOrNull { it.id == selectedSeasonId }?.seasonNumber
        // 剧级跨源行：单源不用扫（桌面 sources.count > 1 同条件）。
        val seriesRows = runCatchingNoCancellation { repo.itemSources(effectiveId) }
            .getOrDefault(emptyList())
        if (seriesRows.size <= 1) {
            crossEpisodeBest = null
            return@LaunchedEffect
        }
        val target = currentPlayableTarget()
        // 各候选源并行探测同集进度：以前逐源串行，每个源 childrenAll(+playSource)
        // 都是一串 RTT，源多时线性放大。
        val best = coroutineScope {
            seriesRows
                .filter { it.itemId != effectiveId && it.itemId != target }
                .map { src ->
                    async {
                        CrossEpisodeProbeSlots.withPermit {
                            crossEpisodeProgress(repo, src.itemId, season, number)
                        }
                    }
                }
                .map { it.await() }
                .filterNotNull()
                .maxOrNull()
        }
        crossEpisodeBest = best
    }

    LaunchedEffect(itemId, playbackRevision, seasonTick) {
        // Detail→Detail 返回（或任何离开后回到本页）：主数据已落地、播放修订 /
        // 切季 / 已看修订都没变——复用寄存状态，不重拉（骨架不闪、滚动 /
        // 选中集 / 续播定位都保住）。任一修订变了才重取：播放结束（续播点 /
        // 已看角标跟上）、切了季（选集按新季）、已看状态在外部变过（角标
        // 静默跟上，与列表页同一约定）。
        if (state.loaded &&
            state.loadedPlaybackRevision == playbackRevision &&
            state.loadedSeasonTick == seasonTick &&
            state.loadedWatchedRevision == repo.watchedRevision
        ) {
            return@LaunchedEffect
        }
        // 修订记发请求时的快照（与媒体源列表返回重拉竞态修复同一约定）：
        // 响应在飞期间修订再变，这份数据不能冒充「已跟上最新修订」，
        // 否则下次返回守卫会误判不重拉。失败不推进守卫，下次进入再试。
        val revisionAtRequest = playbackRevision
        val seasonAtRequest = seasonTick
        val watchedAtRequest = repo.watchedRevision
        runCatchingNoCancellation {
            // 要按上溯后的剧 id 重取：换季时不能退回入口那一季的单季详情。
            var d = repo.detail(effectiveId)
            // 季 / 单集上溯到整部剧：继续观看的记录只带季 id，不上溯就只有一季，
            // 没有季切换条（桌面端优化前也是这样）。
            if (resolvedId == null) {
                resolveSeries(repo, d, itemId)?.let { (seriesId, seasonId) ->
                    resolvedId = seriesId
                    if (pendingSeasonId == null) pendingSeasonId = seasonId
                    d = repo.detail(seriesId)
                }
            }
            d
        }.onSuccess { d ->
            error = null
            detail = d
            favorite = d.isFavorite == true
            watched = d.isWatched == true

            // 选集 / 续播记录 / 演职人员互不依赖，全部并行取：以前
            // records（全源）与 people 串在选集之后，每多一步就多一份 RTT。
            coroutineScope {
                val recordsDeferred = async {
                    runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
                }
                val peopleDeferred = async {
                    runCatchingNoCancellation { repo.people(d.id) }.getOrDefault(emptyList())
                }

                // 选集：先列季，再拿选中那一季的集；单季（singleChildId）少走一步。
                // 每次都重取：播放结束后集的 progress 变了，续播集要跟着换。
                // 统一走 childrenAll 分批取全：游标源第一页可能不足 200 条但仍有下一页，
                // 只取第一页会静默丢集。
                val kids = runCatchingNoCancellation {
                    repo.childrenAll(d.singleChildId ?: d.id, pageSize = 200)
                }.getOrDefault(emptyList())
                if (kids.any { it.kind == "season" }) {
                    // 多季：按季号排，默认停在入口那一季（从继续观看进来时是 S02）。
                    val sorted = kids.sortedBy { it.seasonNumber ?: 0 }
                    seasons = sorted
                    val chosen = selectedSeasonId?.takeIf { id -> sorted.any { it.id == id } }
                        ?: pendingSeasonId?.takeIf { id -> sorted.any { it.id == id } }
                        ?: sorted.firstOrNull()?.id
                    selectedSeasonId = chosen
                    pendingSeasonId = null
                    didAutoJumpEpisode = false
                    episodes = chosen?.let { id ->
                        // 分批取全（合并按 Id 去重）：单季可能超一页，以前一次取 500 会截断丢集。
                        runCatchingNoCancellation { repo.childrenAll(id) }.getOrDefault(emptyList())
                    } ?: emptyList()
                } else {
                    seasons = emptyList()
                    selectedSeasonId = null
                    pendingSeasonId = null
                    episodes = kids
                }
                // 按集号升序：接口多半按「最近添加」倒序给，直接摆出来是 E13、E12…
                episodes = episodes
                    .filter { ep -> ep.kind == "episode" || ep.isPlayable }
                    .sortedBy { ep -> ep.episodeNumber ?: Int.MAX_VALUE }

                // 续播点：剧集看有进度的那一集，电影看自己的播放记录。
                // 选哪一集的顺序见 [pickResumeEpisode]（和桌面端一致）。
                val records = recordsDeferred.await()
                playRecords = records
                val resumeEp = pickResumeEpisode(episodes, records, itemId)
                resumeEpisode = resumeEp?.episodeNumber
                resumeEpisodeId = resumeEp?.id

                // 演职人员：源不支持时返回空表，不弹错。
                people = peopleDeferred.await()

                // 选中集：单击选中、双击播放，媒体信息跟着选中集走。
                // 播放结束回来时优先「刚播的那集」——续播挑选会跳过已看完（≥99.5%）
                // 的集，跟着它挑会让媒体信息停在不一致的旧集上。
                val cameFromPlayback = playbackRevision > lastPlaybackRevision
                lastPlaybackRevision = playbackRevision
                selectedEpisodeId = resolveSelectedEpisode(
                    episodes = episodes,
                    resumeEpisodeId = resumeEp?.id,
                    fallbackId = d.playItemId ?: d.id,
                    keptSelectionId = selectedEpisodeId,
                    cameFromPlayback = cameFromPlayback,
                    lastPlayedItemId = PlaybackEvents.lastPlayedItemId.value,
                )

                // 成功才推进守卫指纹（失败下次进入再试）；修订记的是请求时快照。
                state.loaded = true
                state.loadedPlaybackRevision = revisionAtRequest
                state.loadedSeasonTick = seasonAtRequest
                state.loadedWatchedRevision = watchedAtRequest
            }
        }
            .onFailure { error = it.message }
    }

    // 媒体信息跟随选中集：选中变了就重取那一集的 mediaInfo，
    // 音轨 / 字幕选择也按那一集的轨道表重新对齐。
    //
    // 成本：核心 hub 对 mediaInfo 有 30 分钟缓存，来回切已看过的集不打服务器；
    // 重选同一集状态不变、不会触发重取（天然去重），不需要再加防抖。
    // 竞态：LaunchedEffect 换 key 会取消旧协程，回包后仍要再确认一次选中
    // 没变——快速连选多集时，旧回包不能盖掉新选中。
    LaunchedEffect(itemId, selectedEpisodeId) {
        val target = selectedEpisodeId ?: return@LaunchedEffect
        // Detail→Detail 返回本页：这一集的媒体信息已取过 → 复用寄存值，不重发
        //（音轨 / 字幕选择也不被打回默认）。取到才记指纹，取不到下次进入再试。
        if (state.mediaInfoLoadedFor == target) return@LaunchedEffect
        // 与本页其他取数口同一口径：runCatchingNoCancellation 包住，取不到
        // 媒体信息（核心不可用等）按「没有」处理，不把整页带崩。
        val info = runCatchingNoCancellation { repo.mediaInfo(target) }.getOrNull()
        if (selectedEpisodeId != target) return@LaunchedEffect
        mediaInfo = info
        if (info != null) {
            state.mediaInfoLoadedFor = target
            // 有字幕就默认选中文：没手动选过时按「简体 → 繁体 → 任意中文 →
            // 服务器默认」挑一条（和桌面版 TrackPrefs.resolveSubtitle 一致）。
            // 只改界面上的选中态，不写回 TrackPrefs——用户没表态，换一部片
            // 还要按同一规则重新挑，不能把这部片的下标粘到下一部片上。
            // 存过的下标可能越出这一集的轨道表（各集轨道布局不同）：越界就当
            // 「没选过」重新按默认规则挑，别指到别的轨上。
            val savedSubtitle = TrackPrefs.subtitleIdentity(context, trackKey)?.index ?: -1
            val subtitleSaved = if (savedSubtitle != -1 &&
                savedSubtitle != TrackPrefs.SUBTITLE_OFF &&
                savedSubtitle >= info.subtitles.size
            ) {
                -1
            } else {
                savedSubtitle
            }
            subtitleChoice = TrackLabels.resolveSubtitle(
                saved = subtitleSaved,
                subtitles = info.subtitles,
            )
            // 音轨选择：存过的下标在这一集轨道表里就直接用；没选过用服务器
            // 默认轨、再没有就第一条（桌面版 effectiveAudioIndex 同口径）——
            // 打开菜单永远有勾，不会显示成「没指定」。不写回 TrackPrefs。
            val savedAudio = TrackPrefs.audioIdentity(context, trackKey)?.index
            audioChoice = if (savedAudio != null && savedAudio in info.audios.indices) {
                savedAudio
            } else {
                info.audios.indexOfFirst { it.isDefault == true }.takeIf { it >= 0 } ?: 0
            }
        }
    }

    // 一进详情就定位到看到一半的那一集：选集行滚过去（照 macOS 的
    // autoJumpToResumeIfNeeded）。只在第一次生效，用户自己点分段后不再拉回。
    LaunchedEffect(itemId, episodes, resumeEpisodeId) {
        if (didAutoJumpEpisode || resumeEpisodeId == null) return@LaunchedEffect
        val index = episodes.indexOfFirst { it.id == resumeEpisodeId }
        if (index < 0) return@LaunchedEffect
        didAutoJumpEpisode = true
        // 用 scrollToItem 而不是 animate：打开页面时不应该看到选集行自己滑一下。
        episodeListState.scrollToItem(index)
    }

    // 没有剧照 / 海报的条目（本地文件、源没刮到图）：没有底图也没有毛玻璃，
    // 正文直接从顶上排。有没有图与背景同一派生（[resolveDetailHero]），
    // 详情还没回来时先按有图算，免得首帧先塌下去再撑开。
    // 手机用竖版图（海报）、平板用横版图（backdrop）：见 resolveDetailHero。
    val hasHero = detail?.let {
        !resolveDetailHero(it, seasons, selectedSeasonId, twoColumn).isNullOrBlank()
    } ?: true
    // 手机背景是一张预合成位图（清晰顶随内容上移 + 融合带 +
    // 糊场延续，见 PosterFieldBackdrop）铺满滚动内容 + 保色相 scrim；hero
    // 文案仍从屏高 40%（InfoTopFraction）起排。平板双栏沿用旧背景；无图回纯色底。
    val panelTop = window.height * InfoTopFraction
    val textTopPadding = when {
        twoColumn -> 0.dp
        // 没有图（本地文件 / 没刮到）：没有底图，正文从顶上排。
        !hasHero -> 30.dp
        else -> panelTop
    }
    val sheetTop = textTopPadding

    val d = detail
    // 首载加载态（还没详情、也没报错）：画可见的加载背景与海报骨架，
    // 避免海报场 path=null 时整页上半截是近黑纯色、被看成「一片黑」。
    val loading = d == null && error == null
    // 网盘目录不是「剧集」：直接进文件浏览器，别再画空的选集行。
    if (d?.kind == "folder") {
        CloudFolderScreen(
            repo = repo,
            parentId = d.id,
            title = d.title,
            onBack = onBack,
            onOpenDetail = { id -> onPlay(id, d.id, false, d.title, null) },
        )
        return
    }
    // 背景图派生（[resolveDetailHero]）：手机用竖版图（海报）、平板用横版图
    // （backdrop）。平板口径与桌面端对齐（选中季横版图 → 剧级横版图 → 海报
    // 兜底）；手机竖屏铺满宽度是海报比例，清晰区不再只剩横图那一条。进入
    // 详情也跟随初始选中季：首帧仍是剧级图，季数组到位且初始季有图时一次
    // 交叉淡化到季图（背景层旧图保持到新图就绪，见 PosterFieldBackdrop）。
    // 预合成场的清晰顶支持竖图：图高不足时融合带整条上移落进图内（见
    // posterField），不会跳过带子硬切。
    val heroPath = resolveDetailHero(d, seasons, selectedSeasonId, twoColumn)
    // 选中集的对象：meta 行时长、播放按钮、选集高亮都按它走。
    val selectedEpisode = episodes.firstOrNull { it.id == selectedEpisodeId }
    // 「标记已看」钮的已看态跟选中集走：有选中集时与选集卡角标同判据
    // （[isItemWatched]），电影 / 单集（无选中集）退回条目级 isWatched。
    // 不跟的话改选已看集后卡片有「已看」角标、钮却停在未标记态。
    val watchedActive = detailWatchedActive(selectedEpisode, watched)
    // 播放按钮的集号与续播位置按选中集实时派生：单击换集后文案
    // 立刻跟。位置取那一集的播放记录（没记录就从头发、不显示时间）；选中集
    // 还没解析出来时按原优先级兜底，和播放按钮的目标同口径。
    val playEpisodeNumber = selectedEpisode?.episodeNumber
    val playTargetSeconds = if (selectedEpisodeId == null) {
        val rec = playRecords.firstOrNull { it.itemId == resumeEpisodeId }
            ?: playRecords.firstOrNull { it.itemId == effectiveId }
            ?: d?.playItemId?.let { pid -> playRecords.firstOrNull { it.itemId == pid } }
        rec?.positionSeconds?.toInt() ?: 0
    } else {
        playRecords.firstOrNull { it.itemId == selectedEpisodeId }?.positionSeconds?.toInt() ?: 0
    }
    // 电影续播合并（跨源 + Trakt，桌面 ApplyMergedResume 同语义）与剧集
    // 跨源同集合并：有意见时播放按钮的时间跟着合并结果走；
    // 0 = 别处已看完，不显示时间。
    val mergedStartSeconds = mergedMovieStartSeconds() ?: mergedEpisodeStartSeconds()
    val displayResumeSeconds = mergedStartSeconds?.toInt() ?: playTargetSeconds
    // 播放按钮指「要播的那一集」= 选中集（单击选中、双击才播）。
    // 选中集解析出来之前（首帧 / 详情失败）按原优先级兜底：切到 S02 后不能
    // 还去播入口记录那一集（d.playItemId）。
    val playTarget = currentPlayableTarget() ?: effectiveId

    Box(
        modifier = Modifier
            .fillMaxSize()
            // 详情页恒暗底：有图时整层被 PosterFieldBackdrop
            // 盖住，无图时露这层深纯色（不跟浅色主题回浅底——文字恒白）。
            .background(Color(0xFF141419)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                // 页面滚动位置寄存在 [DetailState]：Detail→Detail 返回不回到顶部。
                .verticalScroll(state.pageScroll),
        ) {
            // 背景全设备统一：一张预合成位图（清晰顶 + 融合带 + 糊场延续）
            // 画在**滚动内容里**（PosterFieldBackdrop），清晰图随内容上移，
            // 背景场铺满整个滚动内容，滚到底也是它。平板双栏同口径
            // （布局去左海报通栏，见文件头）。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = LocalDvWindow.current.height)
                    // 量滚动内容高度：预合成背景位图按它出图。
                    .onSizeChanged { contentHeight = it.height },
            ) {
                // 一张预合成位图当整个滚动内容的背景——
                // 清晰顶随内容上移、融合带连续变柔、糊场延续到内容底部，整页
                // 连续场。画在滚动内容里（不再 viewport 固定）。无图条目不画。
                if (hasHero) {
                    // 常驻渐变底：加载时呼吸，详情已回、位图未解出时静态铺色，
                    // 避免从亮渐变掉回海报场的近黑底。
                    DetailLoadingBackdrop(Modifier.matchParentSize(), animateGlow = loading)
                    if (loading) {
                        // 加载态：配合信息区的提亮文字骨架，首帧就有可见反馈，
                        // 不再是死黑。
                        if (!twoColumn) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(panelTop)
                                    .padding(top = 20.dp, bottom = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                DvSkeleton(
                                    Modifier
                                        .fillMaxHeight()
                                        .aspectRatio(2f / 3f)
                                        .testTag("detail-loading-poster"),
                                    corner = DvRadius.Poster,
                                    forceDark = true,
                                    emphasis = 2.4f,
                                )
                            }
                        }
                    } else {
                        val viewHeightPx = with(LocalDensity.current) {
                            window.height.toPx().toInt()
                        }
                        PosterFieldBackdrop(
                            heroPath,
                            Modifier.matchParentSize(),
                            contentHeight = contentHeight,
                            viewHeight = viewHeightPx,
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = sheetTop),
                ) {
                    // 手机 / 平板同一信息块：背景海报场已承载主视觉，平板不再
                    // 在左侧单摆一张海报，信息区通栏排（手机照旧）。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = if (twoColumn) 32.dp else 0.dp,
                                top = if (twoColumn) 88.dp else 0.dp,
                            ),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(
                                    start = if (twoColumn) 0.dp else 20.dp,
                                    end = if (twoColumn) 32.dp else 20.dp,
                                    bottom = 0.dp,
                                ),
                        ) {
                            // 标题位置在所有详情页都一致，不会因为简介长短忽上忽下。
                            if (d == null) {
                                val err = error
                                if (err != null) {
                                    // 错误态保留原有文字展示；骨架屏只接加载态。
                                    Text(
                                        err,
                                        style = DvType.Caption,
                                        color = photoSubText(),
                                        modifier = Modifier.padding(vertical = 24.dp),
                                    )
                                } else {
                                    DetailSkeleton(twoColumn = twoColumn)
                                }
                            } else {
                                Column {
                                    Text(
                                        cleanTitle(d.title),
                                        fontSize = DvType.Display.fontSize,
                                        lineHeight = 36.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = photoText(),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        // 手机 hero 文案居中；平板双栏保持左对齐。
                                        modifier = Modifier.fillMaxWidth(),
                                        textAlign = if (twoColumn) {
                                            TextAlign.Start
                                        } else {
                                            TextAlign.Center
                                        },
                                    )

                                    // meta 行（CapyPlayer 形态）：星评 · 年 ·
                                    // 时长 · 单个质量 badge。技术 chip 排去掉——4k / DTS 等
                                    // 技术信息底部媒体信息已有，不丢信息。
                                    // 时长口径：优先选中集的实际时长（children
                                    // 里就有），缺了再退系列级。
                                    val metaText = listOfNotNull(
                                        d.rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                                        d.releaseDate?.take(4),
                                        runtimeLabel(selectedEpisode?.runtimeSeconds ?: d.runtimeSeconds),
                                    ).joinToString(" · ")
                                    val badge = qualityBadgeOf(d)
                                    if (metaText.isNotBlank() || badge != null) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 8.dp),
                                            horizontalArrangement = if (twoColumn) {
                                                Arrangement.spacedBy(6.dp)
                                            } else {
                                                Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                                            },
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (metaText.isNotBlank()) {
                                                Text(
                                                    metaText,
                                                    fontSize = DvType.CardTitle.fontSize,
                                                    color = photoSubText(),
                                                )
                                            }
                                            if (badge != null) QualityBadge(badge)
                                        }
                                    }

                                    // genre 行：点分隔、随主题墨色；源没给 genres 就整行
                                    // 隐藏（不留空行 / 占位）。名字按 genreLabel 映射中文，
                                    // 没收录的原样显示。
                                    val genreText = d.genres.joinToString(" · ") { genreLabel(it) }
                                    if (genreText.isNotBlank()) {
                                        Text(
                                            genreText,
                                            fontSize = DvType.CardTitle.fontSize,
                                            color = photoSubText(),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 6.dp),
                                            textAlign = if (twoColumn) {
                                                TextAlign.Start
                                            } else {
                                                TextAlign.Center
                                            },
                                        )
                                    }

                                    val overview = d.overview
                                    if (!overview.isNullOrBlank()) {
                                        Text(
                                            overview,
                                            fontSize = DvType.CardTitle.fontSize,
                                            lineHeight = 19.sp,
                                            color = photoSubText(),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 11.dp),
                                            textAlign = if (twoColumn) {
                                                TextAlign.Start
                                            } else {
                                                TextAlign.Center
                                            },
                                        )
                                    }

                                    // 白色胶囊**单行**——
                                    // 播放三角 + 「播放」（粗黑）+ 集信息同行灰字
                                    // （S1 E46 · 4:25 式，季节/集/进度 inline；电影无集
                                    // 信息只「播放」）。集号与位置跟着选中集。
                                    val playMeta = buildString {
                                        val seasonNo = seasons.firstOrNull { it.id == selectedSeasonId }?.seasonNumber
                                        playEpisodeNumber?.let { append(if (seasonNo != null) "S$seasonNo E$it" else "E$it") }
                                        if (displayResumeSeconds >= 5) {
                                            if (isNotEmpty()) append(" · ")
                                            append(formatDuration(displayResumeSeconds))
                                        }
                                    }.takeIf { it.isNotEmpty() }
                                    PlayPill(
                                        title = "播放",
                                        meta = playMeta,
                                        // 播放器第二个参数用来列同一季的选集：传当前季 id，
                                        // 传整部剧 id 会让它永远取第一季（下一集 / 高亮都会坏）。
                                        onClick = {
                                            startPlay(
                                                title = selectedEpisode?.title?.takeIf { it.isNotBlank() } ?: d.title,
                                            )
                                        },
                                        // 手机定宽：按钮不再随「播放 / 集信息」
                                        // 内容收缩，最宽态也撑得住、居中不跳；平板
                                        // 走 large 档整体放大（宽屏手机尺寸太小）。
                                        modifier = Modifier
                                            .align(Alignment.CenterHorizontally)
                                            .padding(top = 16.dp)
                                            .then(
                                                if (twoColumn) Modifier
                                                else Modifier.width(PlayPillWidth),
                                            ),
                                        large = twoColumn,
                                    )

                                    // 其余操作合并成一行：每个都是圆形底 + 图标 + 小字，不再垫整条底色。
                                    // 轨道钮只在有得选时才摆：单音轨 / 单字幕不显示。
                                    val audios = mediaInfo?.audios.orEmpty()
                                    val subtitles = mediaInfo?.subtitles.orEmpty()
                                    val showAudio = audios.size > 1
                                    val showSubtitle = subtitles.size > 1
                                    val audioActive = audioChoice in audios.indices
                                    val subtitleActive = subtitleChoice in subtitles.indices

                                    // 下载钮：只对「播放地址能直接取回文件」的源显示
                                    // （emby / jellyfin / fnos / plex / custom；strm /
                                    // 本地 / 网盘 / 直播不给）。目标与播放钮同一集 /
                                    // 同一部片；最终裁决在管理器解析播放地址后做。
                                    val downloadTargetId = currentPlayableTarget()
                                    val downloadSourceKind = downloadTargetId
                                        ?.substringBefore(':', "")
                                        ?.let { sid -> repo.configs.firstOrNull { it.id == sid }?.kind }
                                    val showDownload = MediaDownloadPolicy.canDownloadSourceKind(downloadSourceKind)
                                    val downloadTask = downloadTargetId?.let { MediaDownloadManager.taskOf(it) }
                                    val hasLocalCopy = downloadTargetId != null &&
                                        DownloadIndex.localCopyFor(downloadTargetId)
                                    // 钮的配色与文案都收进策略层纯函数：内存任务表优先，表空
                                    // （进程重启）时回落持久索引的副本存在性，见
                                    // [MediaDownloadPolicy.downloadButtonActive] / [downloadButtonLabel]。
                                    val downloadActive =
                                        MediaDownloadPolicy.downloadButtonActive(downloadTask?.status, hasLocalCopy)
                                    val downloadLabel = MediaDownloadPolicy.downloadButtonLabel(
                                        taskStatus = downloadTask?.status,
                                        taskPercent = downloadTask?.percent,
                                        hasLocalCopy = hasLocalCopy,
                                    )

                                    // 轨道钮标签写死固定字：音轨钮（Audio 字形）取
                                    // 词「音轨」、字幕钮（Subtitle 字形）取词「字幕」，
                                    // 不再拼「字幕：中文 · 简体」这类动态轨名——长尾标签
                                    // 是第四列比前三列宽的根因。当前选轨只体现在 active
                                    // 态与选择弹层里，按钮不再带轨名。
                                    // 等宽列：收藏 / 从头播放 / 标记已看 / Trakt /
                                    // 轨道钮全列同 [ActionColumnWidth] 等宽，视觉整齐；
                                    // 四字标签「从头播放 / 标记已看」与固定二字「字幕 /
                                    // 音轨」在等宽列里都完整放下。Trakt 钮只在登录时
                                    // 入列（未连接账号不显示，见 [actionColumnCount]）。
                                    // 窄屏（360dp 小屏）六钮态（登录 + 双轨道钮）总宽
                                    // 超出可用宽时退横向滚动，宽屏保持居中。
                                    BoxWithConstraints(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 16.dp),
                                    ) {
                                        val columnCount = actionColumnCount(
                                            traktLoggedIn = traktLoggedIn,
                                            showAudio = showAudio,
                                            showSubtitle = showSubtitle,
                                            showDownload = showDownload,
                                        )
                                        Row(
                                            modifier = Modifier
                                                .then(
                                                    if (actionRowWidth(columnCount) > maxWidth) {
                                                        Modifier.horizontalScroll(rememberScrollState())
                                                    } else {
                                                        Modifier.fillMaxWidth()
                                                    },
                                                ),
                                            horizontalArrangement = Arrangement.spacedBy(ActionGap, Alignment.CenterHorizontally),
                                            verticalAlignment = Alignment.Top,
                                        ) {
                                            RoundAction(
                                                glyph = if (favorite) DvGlyph.HeartFilled else DvGlyph.Heart,
                                                label = if (favorite) "已收藏" else "收藏",
                                                active = favorite,
                                                onClick = {
                                                    val next = !favorite
                                                    favorite = next
                                                    scope.launch {
                                                        runCatchingNoCancellation { repo.setFavorite(effectiveId, next) }.onFailure { err ->
                                                            favorite = !next
                                                            DvToasts.show(err.message ?: "收藏失败")
                                                        }
                                                    }
                                                },
                                                modifier = Modifier,
                                            )
                                            // 从头播放：忽略续播点从头起播。
                                            RoundAction(
                                                glyph = DvGlyph.Restart,
                                                label = "从头播放",
                                                onClick = {
                                                    startPlay(
                                                        fromStart = true,
                                                        title = selectedEpisode?.title?.takeIf { it.isNotBlank() } ?: d.title,
                                                    )
                                                },
                                                modifier = Modifier,
                                            )
                                            RoundAction(
                                                glyph = DvGlyph.CheckCircle,
                                                label = if (watchedActive) "已观看" else "标记已看",
                                                active = watchedActive,
                                                onClick = {
                                                    val next = !watchedActive
                                                    // 目标跟选中集走：有选中集就标记 / 取消那一集
                                                    // （和按钮态、选集卡角标同一对象），电影 /
                                                    // 单集没有选中集才按条目本身。
                                                    val target = selectedEpisode?.id ?: effectiveId
                                                    // 乐观更新：选中集翻列表里那一集的已看态
                                                    // （角标 + 本钮一起跟），电影 / 单集翻条目级
                                                    // 状态。记下旧值，失败只回滚目标对象、不整表
                                                    // 覆盖，免得踩掉在飞重取刚落地的新列表。
                                                    val episodeBefore = selectedEpisode
                                                    val itemWatchedBefore = watched
                                                    if (episodeBefore != null) {
                                                        episodes = withEpisodeWatched(episodes, episodeBefore.id, next)
                                                    } else {
                                                        watched = next
                                                    }
                                                    scope.launch {
                                                        runCatchingNoCancellation { repo.setWatched(target, next) }
                                                            .onSuccess {
                                                                // 标记已看后源卡口径要跟上：
                                                                // core 的 item_sources 按 is_watched 兜底成
                                                                // 看完，但本页 sources 是进页时的快照，不
                                                                // 重取源卡会停在旧进度，和动作行钮打架。
                                                                // 失败就留旧列表。
                                                                versionTick++
                                                            }
                                                            .onFailure { err ->
                                                                if (episodeBefore != null) {
                                                                    episodes = episodes.map { ep ->
                                                                        if (ep.id == episodeBefore.id) episodeBefore else ep
                                                                    }
                                                                } else {
                                                                    watched = itemWatchedBefore
                                                                }
                                                                DvToasts.show(err.message ?: "操作失败")
                                                            }
                                                    }
                                                },
                                                modifier = Modifier,
                                            )
                                            // Trakt：评分 / 待看 / 收藏（与桌面端同一入口语义；
                                            // 未登录不显示该钮——账号没连接时不出这个入口，
                                            // 登录后没匹配到不挂载）。
                                            DetailTraktAction(
                                                loggedIn = traktLoggedIn,
                                                onClick = { showTraktPanel = true },
                                            )
                                            if (showAudio) {
                                                RoundAction(
                                                    glyph = DvGlyph.Audio,
                                                    label = "音轨",
                                                    active = audioActive,
                                                    onClick = { pickingAudio = true },
                                                    modifier = Modifier,
                                                )
                                            }
                                            if (showSubtitle) {
                                                RoundAction(
                                                    glyph = DvGlyph.Subtitle,
                                                    label = "字幕",
                                                    active = subtitleActive,
                                                    onClick = { pickingSubtitle = true },
                                                    modifier = Modifier,
                                                )
                                            }
                                            // 下载：把当前这一集 / 这部电影取回本地。
                                            // 入队后按钮跟着任务状态走（排队 / 百分比 /
                                            // 已下载 / 重试），点开管理弹层看全部任务。
                                            if (showDownload) {
                                                RoundAction(
                                                    glyph = DvGlyph.Download,
                                                    label = downloadLabel,
                                                    active = downloadActive,
                                                    onClick = {
                                                        val target = currentPlayableTarget()
                                                        if (target == null) {
                                                            DvToasts.show("请先选择要下载的剧集")
                                                        } else {
                                                            when (MediaDownloadManager.taskOf(target)?.status) {
                                                                DownloadStatus.FAILED,
                                                                DownloadStatus.CANCELED,
                                                                -> MediaDownloadManager.retry(target)
                                                                null -> {
                                                                    val title = selectedEpisode?.title
                                                                        ?.takeIf { it.isNotBlank() }
                                                                        ?: d.title
                                                                    val result = MediaDownloadManager.enqueue(target, title)
                                                                    if (result == MediaDownloadManager.EnqueueResult.ALREADY_DONE) {
                                                                        DvToasts.show("已下载过这部")
                                                                    } else if (result == MediaDownloadManager.EnqueueResult.STARTED) {
                                                                        DvToasts.show("已加入下载队列")
                                                                    }
                                                                }
                                                                else -> Unit
                                                            }
                                                            onOpenDownloads()
                                                        }
                                                    },
                                                    modifier = Modifier,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 这里必须用 Spacer 而不是 Box 的 padding：双栏时 Row 的高度由
                    // 海报（300dp）决定，文字列上的 bottom padding 会被吃掉。
                    Spacer(Modifier.height(32.dp))

                    // 面板以下：媒体信息和链接，落在整页氛围 wash 上。
                    // 大屏收在 1040dp 里居中：否则三条轨道卡摊在 1280dp 上，中间全是洞。
                    Column(
                        modifier = Modifier
                            .widthIn(max = if (window.expanded) 1040.dp else Dp.Unspecified)
                            .fillMaxWidth()
                            .align(Alignment.CenterHorizontally)
                            .padding(horizontal = if (window.medium) 32.dp else 20.dp),
                    ) {
                        if (d != null) {
                            // 多季：整部剧的季切换条（继续观看进来默认停在记录那一季）。
                            if (seasons.size > 1) {
                                SectionTitle("季", trailing = "${seasons.size} 季")
                                LazyRow(
                                    modifier = Modifier.padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    items(seasons, key = { it.id }) { season ->
                                        DvPill(
                                            text = seasonLabel(season, seasons.indexOf(season)),
                                            selected = season.id == selectedSeasonId,
                                            onClick = {
                                                if (season.id != selectedSeasonId) {
                                                    selectedSeasonId = season.id
                                                    selectedRangeFrom = 0
                                                    didAutoJumpEpisode = false
                                                    // 新季没有续播集时不要停在旧季的横向偏移上。
                                                    scope.launch { episodeListState.scrollToItem(0) }
                                                    seasonTick++
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            if (episodes.isNotEmpty()) {
                                SectionTitle(
                                    "选集",
                                    // 季号与播放胶囊 S 同源（选中季的服务器 seasonNumber），
                                    // 不再报季容器数；派生口径钉在 :data 的纯函数里。
                                    trailing = episodeSectionTrailing(seasons, selectedSeasonId, episodes.size),
                                    modifier = Modifier.padding(top = 18.dp),
                                )

                                // 集数够多才分段：照桌面端按季动态切 3–10 段，
                                // 按钮自动换行（段数再多也能点回前面的段）。
                                val ranges = buildEpisodeRanges(episodes)
                                if (ranges.isNotEmpty()) {
                                    val activeRange = ranges.firstOrNull {
                                        selectedRangeFrom > 0 && it.from == selectedRangeFrom
                                    } ?: ranges.firstOrNull {
                                        // 高亮段跟着选中集走；选中集没解析出来再退续播集。
                                        (playEpisodeNumber ?: resumeEpisode ?: 1) in it.from..it.to
                                    }
                                    ?: ranges.first()
                                    FlowRow(
                                        modifier = Modifier.padding(top = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        ranges.forEach { range ->
                                            RangeChip(
                                                label = range.label,
                                                active = range == activeRange,
                                                onClick = {
                                                    selectedRangeFrom = range.from
                                                    val target = episodes.indexOfFirst {
                                                        (it.episodeNumber ?: 0) >= range.from
                                                    }
                                                    if (target >= 0) {
                                                        scope.launch {
                                                            episodeListState.animateScrollToItem(target)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }

                                LazyRow(
                                    state = episodeListState,
                                    modifier = Modifier.padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    items(episodes, key = { it.id }) { ep ->
                                        EpisodeCard(
                                            ep = ep,
                                            // 高亮跟选中集走：单击选中，双击才播放。
                                            active = ep.id == selectedEpisodeId,
                                            onClick = {
                                                val now = SystemClock.uptimeMillis()
                                                if (isEpisodeDoubleTap(lastTapEpisodeId, lastTapAt, ep.id, now)) {
                                                    // 双击：播放该集（第一击已把它选中）。
                                                    // 清掉点击记录，第三击不会再被误判成一次双击。
                                                    lastTapEpisodeId = null
                                                    lastTapAt = 0L
                                                    selectedEpisodeId = ep.id
                                                    startPlay(
                                                        target = ep.id,
                                                        parentId = selectedSeasonId ?: effectiveId,
                                                        fromStart = false,
                                                        title = ep.title,
                                                    )
                                                } else {
                                                    // 单击：只选中（高亮 + 媒体信息切到该集），不再直接起播。
                                                    lastTapEpisodeId = ep.id
                                                    lastTapAt = now
                                                    if (selectedEpisodeId != ep.id) selectedEpisodeId = ep.id
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            // 「资源」：跨源找回同一部片的条目（桌面 DetailPage 里
                            // 这个分栏也在演职人员之前）。半透玻璃卡、源名 + 当前 /
                            // 推荐标 + 分辨率 chip + 进度，点卡切源。
                            if (sources.isNotEmpty()) {
                                SectionTitle(
                                    "资源",
                                    trailing = "${sources.size} 个来源",
                                    modifier = Modifier.padding(top = 32.dp),
                                )
                                Row(
                                    modifier = Modifier.padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    DvPill(
                                        text = "仅当前版本",
                                        selected = currentOnly,
                                        onClick = {
                                            currentOnly = !currentOnly
                                            pickedVersionId = null
                                        },
                                    )
                                    DvPill(
                                        text = "选择版本",
                                        selected = false,
                                        onClick = { showVersionMenu = true },
                                    )
                                    DvPill(
                                        text = "版本偏好…",
                                        selected = false,
                                        onClick = { showVersionPrefs = true },
                                    )
                                }
                                // 资源卡一行摆放、左右滑动：全宽堆叠在手机上
                                // 一张卡摊满屏太宽，多张竖排又冗长（审阅反馈）。
                                // 卡宽定宽与其他端对齐（桌面 250 / TV 260），
                                // 滑动定位寄存 DetailState，返回不丢。
                                Row(
                                    modifier = Modifier
                                        .padding(top = 10.dp)
                                        .fillMaxWidth()
                                        .horizontalScroll(state.sourceRowScroll),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    sources.forEachIndexed { index, src ->
                                        SourceCard(
                                            source = src,
                                            current = src.itemId == itemId || src.itemId == versionTargetId,
                                            best = index == 0 && src.available,
                                            onTap = {
                                                if (src.available) {
                                                    repo.versionPrefs.remember(versionScopeFor(versionTargetId), src)
                                                    pickedVersionId = src.itemId.takeIf { it != versionTargetId }
                                                    onOpenDetail(src.itemId)
                                                }
                                            },
                                        )
                                    }
                                }
                            }

                            if (people.isNotEmpty()) {
                                SectionTitle(
                                    "演职人员",
                                    trailing = "${people.size} 位",
                                    modifier = Modifier.padding(top = 32.dp),
                                )
                                LazyRow(
                                    modifier = Modifier.padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    // 同一个演员可能同时在「演员 / 导演」里各来一条，
                                    // 只用 id 当 key 会撞（真机上就是这么崩的），带上序号。
                                    itemsIndexed(
                                        people,
                                        key = { index, person -> "$index-${person.id}" },
                                    ) { _, person ->
                                        CastCard(person)
                                    }
                                }
                            }

                            val tracks = trackCards(mediaInfo)
                            if (tracks.isNotEmpty()) {
                                SectionTitle(
                                    "媒体信息",
                                    trailing = "${tracks.size} 条轨道",
                                    // 上面是选集卡片下的「第 N 集」小字，24 + 那 8dp
                                    // 正好和其余小节的 32dp 对齐。
                                    modifier = Modifier.padding(top = 24.dp),
                                )
                                // 高度交给内容：同一行用最高那张卡拉齐，行数不写死。
                                Row(
                                    modifier = Modifier
                                        .padding(top = 10.dp)
                                        .fillMaxWidth()
                                        .horizontalScroll(state.trackRowScroll)
                                        .height(IntrinsicSize.Max),
                                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                                ) {
                                    tracks.forEach { card ->
                                        InfoCard(
                                            card.title,
                                            card.rows,
                                            glyph = card.glyph,
                                            fillHeight = true,
                                        )
                                    }
                                }
                            } else {
                                // 源没给轨道（本地目录 / 老版本服务器）：退回详情里的摘要字段。
                                // 时长口径同 meta 行：优先选中集的实际时长。
                                val info = infoCards(d, selectedEpisode?.runtimeSeconds)
                                if (info.isNotEmpty()) {
                                    SectionTitle("媒体信息", modifier = Modifier.padding(top = 24.dp))
                                    Row(
                                        modifier = Modifier
                                            .padding(top = 10.dp)
                                            .fillMaxWidth()
                                            .horizontalScroll(state.trackRowScroll)
                                            .height(IntrinsicSize.Max),
                                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                                    ) {
                                        info.forEach { (title, rows) ->
                                            InfoCard(title, rows, fillHeight = true)
                                        }
                                    }
                                }
                            }

                            // 视频存放位置：电影 / 单集给文件路径，剧集给所在目录（和桌面一致）。
                            val location = locationText(mediaInfo, d.kind)
                            if (location != null) {
                                SectionTitle("存储位置", modifier = Modifier.padding(top = 32.dp))
                                Row(
                                    modifier = Modifier
                                        .padding(top = 10.dp)
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(DvRadius.Poster))
                                        .background(glassCardFill(p))
                                        .border(1.dp, glassCardStroke(p), RoundedCornerShape(DvRadius.Poster))
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    DvGlyph(glyph = DvGlyph.Folder, tint = DvOnImage.Tertiary, sizeDp = 13)
                                    Text(
                                        location,
                                        fontSize = DvType.Micro.fontSize,
                                        lineHeight = 17.sp,
                                        color = DvOnImage.Secondary,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }

                            val links = linkButtons(d)
                            if (links.isNotEmpty()) {
                                SectionTitle("链接", modifier = Modifier.padding(top = 32.dp))
                                Row(
                                    modifier = Modifier.padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                                ) {
                                    links.forEach { (label, url) ->
                                        LinkPill(label) {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(TabReserve))
                    }
                }
            }
        }

        if (showVersionMenu) {
            VersionSheet(
                rows = sources,
                currentItemId = versionTargetId,
                pickedId = pickedVersionId,
                onSelect = { row ->
                    repo.versionPrefs.remember(versionScopeFor(versionTargetId), row)
                    pickedVersionId = row.itemId.takeIf { it != versionTargetId }
                    showVersionMenu = false
                    if (playAfterVersionPick) {
                        playAfterVersionPick = false
                        val fromStart = playFromStartAfterPick
                        playFromStartAfterPick = false
                        onPlay(
                            row.itemId,
                            selectedSeasonId ?: effectiveId,
                            fromStart,
                            episodes.firstOrNull { it.id == versionTargetId }?.title?.takeIf { it.isNotBlank() }
                                ?: detail?.title
                                ?: "",
                            resumeOpinion(fromStart),
                        )
                    }
                },
                onPrefs = {
                    showVersionMenu = false
                    playAfterVersionPick = false
                    playFromStartAfterPick = false
                    showVersionPrefs = true
                },
                onDismiss = {
                    showVersionMenu = false
                    playAfterVersionPick = false
                    playFromStartAfterPick = false
                },
            )
        }
        if (showVersionPrefs) {
            VersionPrefsSheet(repo = repo, onDismiss = { showVersionPrefs = false })
        }

        if (pickingAudio) {
            val audioOptions = mediaInfo?.audios.orEmpty()
            // 同名轨补序号（`国语音轨 1` / `国语音轨 2`），和播放页音轨面板一致。
            val labels = TrackLabels.audioLabels(
                audioOptions.map { Triple(it.language, it.title, it.codec) },
            )
            TrackPickerDialog(
                title = "选择音轨",
                options = audioOptions.mapIndexed { index, _ -> index to labels[index] },
                selected = audioChoice,
                onPick = {
                    audioChoice = it
                    // 按条目存下标 + 语言 / 标题身份（桌面版 setAudio 同口径），
                    // 播放页起播时布局变了还能按身份重找。
                    val picked = audioOptions.getOrNull(it)
                    TrackPrefs.setAudioIndex(
                        context, trackKey, it, picked?.language, picked?.title,
                    )
                    pickingAudio = false
                },
                onDismiss = { pickingAudio = false },
            )
        }

        if (pickingSubtitle) {
            val subtitleOptions = mediaInfo?.subtitles.orEmpty()
            // 同名轨补序号（`中文 1` / `中文 2`），和播放页字幕面板一致。
            val labels = TrackLabels.subtitleLabels(
                subtitleOptions.map { it.language to it.title },
            )
            TrackPickerDialog(
                title = "选择字幕",
                options = buildList {
                    add(TrackPrefs.SUBTITLE_OFF to "关闭字幕")
                    subtitleOptions.forEachIndexed { index, sub ->
                        // 外挂轨补一个「外挂」提示（桌面版字幕菜单同口径），
                        // 免得和同语言的内嵌轨分不清。
                        add(index to (labels[index] + if (sub.isExternal) "  外挂" else ""))
                    }
                },
                selected = if (subtitleChoice < 0) TrackPrefs.SUBTITLE_OFF else subtitleChoice,
                onPick = {
                    subtitleChoice = it
                    // 按条目存；「关闭」不带身份（没有对应轨）。
                    val picked = subtitleOptions.getOrNull(it)
                    TrackPrefs.setSubtitleIndex(
                        context, trackKey, it, picked?.language, picked?.title,
                    )
                    pickingSubtitle = false
                },
                onDismiss = { pickingSubtitle = false },
            )
        }

        if (showTraktPanel) {
            TraktPanelSheet(
                panel = traktPanel,
                title = cleanTitle(d?.title),
                onDismiss = { showTraktPanel = false },
            )
        }

        // 返回：黑底半透明圆，压在图上。顶部让出刘海，别被镜头挡住。
        Box(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 16.dp, top = 10.dp + DvSafeTop)
                .size(36.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.40f))
                .clickableNoRipple(onBack),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(glyph = DvGlyph.Back, tint = DvOnImage.Icon, sizeDp = 15)
        }
    }
}

/**
 * 播放胶囊定宽（手机）：旧版「播放」按钮太短、随内容收缩忽宽忽窄。
 * 定宽按最宽态取够——「播放」+ 集信息（S12 E200 · 1:23:45 级，约 190dp）都放得下，
 * 取 240dp：443dp 屏上左右留白各 ~80dp 协调，360dp 小屏也撑不爆。胶囊内内容居中，
 * 短内容（「播放 00:52」）不再把按钮拉窄。平板双栏不适用（本次只动手机）。
 */
private val PlayPillWidth = 240.dp

/** 白底深字全圆角播放胶囊：不借 accent 色相，两行（播放 / 集号）。
 *
 *  播放键是页面上唯一的大白块——深色模糊底上它自己就是最亮的一层，
 *  不需要 accent 渐变再喊一遍；浅色主题下白胶囊配深字同样成立。
 *  手机路径由调用方给 [PlayPillWidth] 定宽（内容居中）；平板传 [large]
 *  走放大档（内边距 / 三角 / 字号同步放大），仍为内容宽。
 */
@Composable
private fun PlayPill(
    title: String,
    meta: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    large: Boolean = false,
) {
    val ink = Color(0xFF17191B)
    // 白色胶囊**单行**——播放三角 + 「播放」（粗黑）
    // + 集信息同行灰字（S1 E46 · 4:25 式）。内容宽居中，不再拉通栏。
    // 平板（large）整档放大：宽屏上手机尺寸的胶囊像枚顶针，横屏尤其
    // 突兀；内边距 / 三角 / 字号按档同步放大，比例才协调。
    val padH = if (large) 36.dp else 24.dp
    val padV = if (large) 17.dp else 13.dp
    val glyphSize = if (large) 20 else 15
    val titleSize = if (large) 20.sp else DvType.SectionTitle.fontSize
    val metaSize = if (large) 14.sp else DvType.Micro.fontSize
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(Color.White)
            .clickableNoRipple(onClick)
            .padding(horizontal = padH, vertical = padV),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(glyph = DvGlyph.Play, tint = ink, sizeDp = glyphSize)
        Text(
            title,
            color = ink,
            fontSize = titleSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            modifier = Modifier.padding(start = if (large) 10.dp else 7.dp),
        )
        if (meta != null) {
            Text(
                meta,
                color = ink.copy(alpha = 0.62f),
                fontSize = metaSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = if (large) 12.dp else 8.dp),
            )
        }
    }
}

/**
 * 操作行尺寸：等宽列 + 轨道钮标签写死。
 *
 * 旧版「给轨道钮让宽」的自适应列宽 + 动态轨名标签真机上四列宽窄不一——
 * 第四列明显比前三列宽。现在全列等宽 [ActionColumnWidth]：圆钮
 * [ActionCircleSize] 居中在列内、标签放列下；轨道钮标签固定「音轨」/「字幕」，最长标签
 * 「从头播放 / 标记已看」（四字 ≈ 46dp @ Micro）在 56dp 列里也完整放下，
 * 整行不换行不截断。4 钮态总宽 4×56+3×8 = 248dp，360dp 小屏（320dp 可用）
 * 也富余。
 */
private val ActionCircleSize = 44.dp
internal val ActionColumnWidth = 56.dp
private val ActionGap = 8.dp

/**
 * 操作行总宽（纯逻辑，便于单测）：[columnCount] 个等宽列 + 列间距。
 */
internal fun actionRowWidth(
    columnCount: Int,
    column: Dp = ActionColumnWidth,
    gap: Dp = ActionGap,
): Dp {
    if (columnCount <= 0) return 0.dp
    return column * columnCount + gap * (columnCount - 1)
}

/**
 * 动作行列数（纯逻辑，便于单测）：收藏 / 从头播放 / 标记已看恒在；
 * Trakt 只在登录时入列（账号没连接不显示该钮）；下载钮只在可直连源入列；
 * 轨道钮只在有得选时摆。量宽纯函数与钮渲染同源：界面拿这一个结果既算
 * 横向滚动又驱动列数，不再各自内联拼。
 */
internal fun actionColumnCount(
    traktLoggedIn: Boolean,
    showAudio: Boolean,
    showSubtitle: Boolean,
    showDownload: Boolean = false,
): Int = 3 +
    (if (traktLoggedIn) 1 else 0) +
    (if (showDownload) 1 else 0) +
    (if (showAudio) 1 else 0) +
    (if (showSubtitle) 1 else 0)

/**
 * 圆形底 + 图标 + 小字（恢复旧版带标签）：半透深灰底
 *  + 白色图标，钮**下方带文字标签**；坐在恒暗背景场上，两主题可读。
 *  列宽全列等宽 [ActionColumnWidth]，视觉整齐。
 */
@Composable
private fun RoundAction(
    glyph: DvGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    width: Dp = ActionColumnWidth,
) {
    val p = DvTheme.palette
    Column(
        modifier = modifier.width(width).clickableNoRipple(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(ActionCircleSize)
                .clip(RoundedCornerShape(percent = 50))
                .background(Color.White.copy(alpha = if (active) 0.30f else 0.16f))
                .border(
                    1.dp,
                    if (active) Color.White.copy(alpha = 0.85f)
                    else Color.White.copy(alpha = 0.42f),
                    RoundedCornerShape(percent = 50),
                ),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(
                glyph = glyph,
                tint = if (active) p.accent else DvOnImage.Icon,
                sizeDp = 20,
                strokeWidth = if (active) 0.085f else 0.07f,
            )
        }
        Text(
            label,
            color = DvOnImage.Secondary,
            fontSize = DvType.Micro.fontSize,
            maxLines = 1,
            // 大字体档下标签可能超宽：省略号收尾，别硬切。
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/**
 * Trakt 动作钮：只在登录时渲染——账号没连接时不出这个入口（不是点了
 * 再提示），登录后点击开评分 / 待看 / 收藏弹层（见 [TraktPanelSheet]）。
 */
@Composable
internal fun DetailTraktAction(
    loggedIn: Boolean,
    onClick: () -> Unit,
) {
    if (!loggedIn) return
    RoundAction(
        glyph = DvGlyph.Trakt,
        label = "Trakt",
        onClick = onClick,
    )
}

/**
 * 详情加载态的整页底色：暗色纵向渐变 + 轻微呼吸亮带。
 *
 * 详情页背景海报场在 path=null（详情未回 / 位图未解出）时只铺一层近黑底色，
 * 真机上看起来就是整屏黑。这里作为海报场下方的常驻底色：加载时呼吸，图就绪后
 * 被 PosterFieldBackdrop 覆盖；位图未解出的空窗期也能保持渐变，不会从亮渐变
 * 突然掉回暗色。
 *
 * [animateGlow] 为 false 时静态铺色（详情已回、只等位图时用，省掉常驻动画）。
 */
@Composable
private fun DetailLoadingBackdrop(
    modifier: Modifier = Modifier,
    animateGlow: Boolean = true,
) {
    val glow by if (animateGlow) {
        val transition = rememberInfiniteTransition(label = "detailLoading")
        transition.animateFloat(
            initialValue = 0.55f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(1200, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "detailLoadingGlow",
        )
    } else {
        remember { mutableStateOf(1f) }
    }
    Box(
        modifier.background(
            Brush.verticalGradient(
                0f to Color(0xFF202331),
                0.45f to Color(0xFF14161F),
                1f to Color(0xFF08090D),
            ),
        ),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.55f)
                .background(
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = 0.055f * glow),
                        1f to Color.Transparent,
                    ),
                ),
        )
    }
}

/**
 * 详情页加载骨架：形状与真实版式一一对应——片名 / meta 行 / 风格行 /
 * 简介两行 / 播放胶囊 / 动作行（圆钮 + 标签条），全部用 [DvSkeleton]
 * 的呼吸明暗，数据回来时排版不跳（与源首页 / 观看页骨架同一口径）。
 *
 * 防闪烁：整层 180ms 淡入——核心缓存命中、详情秒回时骨架还没到全亮
 * 就被内容替换，不硬闪；加载慢时与全 app 骨架同一节奏。错误态不走
 * 这里（调用方保留原错误文字）。
 *
 * 页面底色恒暗（浅色主题也保持暗底白字），骨架强制用白并提亮（[emphasis]），
 * 否则深色主题默认 7% 白叠在近黑底上几乎不可见。
 */
@Composable
private fun DetailSkeleton(twoColumn: Boolean) {
    // 手机 hero 文案居中、平板双栏左对齐，骨架条跟着同一对齐。
    val align = if (twoColumn) Alignment.Start else Alignment.CenterHorizontally
    // 淡入从 0 起：首帧透明，之后升到全亮（见函数注的防闪烁口径）。
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val fade by animateFloatAsState(
        targetValue = if (shown) 1f else 0f,
        animationSpec = tween(180),
        label = "detailSkeletonFade",
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { alpha = fade }
            .testTag("detail-skeleton"),
    ) {
        // 片名（Display 30sp / 行高 36sp）：单行占位。
        DetailSkeletonBlock(
            Modifier.align(align).fillMaxWidth(0.62f).height(32.dp),
            corner = 8.dp,
        )
        // meta 行（★ 评分 · 年 · 时长 · 画质 badge）。
        DetailSkeletonBlock(
            Modifier.padding(top = 12.dp).align(align).fillMaxWidth(0.46f).height(15.dp),
            corner = 5.dp,
        )
        // 风格行。
        DetailSkeletonBlock(
            Modifier.padding(top = 9.dp).align(align).fillMaxWidth(0.58f).height(15.dp),
            corner = 5.dp,
        )
        // 简介两行（第二行短一截）。
        DetailSkeletonBlock(
            Modifier.padding(top = 16.dp).align(align).fillMaxWidth().height(15.dp),
            corner = 5.dp,
        )
        DetailSkeletonBlock(
            Modifier.padding(top = 9.dp).align(align).fillMaxWidth(0.58f).height(15.dp),
            corner = 5.dp,
        )
        // 播放胶囊：与 PlayPill 同宽同高（240dp 定宽；13dp 上下 padding + 20dp 行高）。
        DetailSkeletonBlock(
            Modifier.padding(top = 20.dp).align(align).width(PlayPillWidth).height(46.dp),
            corner = 23.dp,
        )
        // 动作行：收藏 / 从头播放 / 标记已看三列——与 RoundAction 同尺寸
        //（44dp 圆钮 + 56dp 等宽列 + 8dp 列距），标签用短条占位。
        Row(
            modifier = Modifier
                .padding(top = 20.dp)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(
                ActionGap,
                if (twoColumn) Alignment.Start else Alignment.CenterHorizontally,
            ),
        ) {
            repeat(3) {
                Column(
                    modifier = Modifier.width(ActionColumnWidth),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    DetailSkeletonBlock(Modifier.size(44.dp), corner = 22.dp)
                    DetailSkeletonBlock(
                        Modifier.padding(top = 6.dp).width(34.dp).height(10.dp),
                        corner = 4.dp,
                    )
                }
            }
        }
    }
}

/** 详情页骨架块：恒暗底上强制白 + 提亮，和全局 [DvSkeleton] 区分开。 */
@Composable
private fun DetailSkeletonBlock(
    modifier: Modifier = Modifier,
    corner: Dp = 12.dp,
) {
    DvSkeleton(
        modifier = modifier,
        corner = corner,
        forceDark = true,
        emphasis = 2.4f,
    )
}

/** 选集卡：16:9 缩略图 + 第 N 集 + 标题 + 进度。 */
@Composable
private fun EpisodeCard(ep: MediaItem, active: Boolean = false, onClick: () -> Unit) {
    val p = DvTheme.palette
    val number = ep.episodeNumber?.takeIf { it > 0 }
    val shape = RoundedCornerShape(DvRadius.Poster)
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(176.dp)
            .clip(RoundedCornerShape(DvRadius.Poster))
            .clickableNoRipple(interaction, onClick)
            .pressScale(interaction, pressed = 0.96f),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(shape)
                // 看到一半的那一集描个边，进详情一眼能找到（和 macOS 一致）。
                .border(2.dp, if (active) p.accent else Color.Transparent, shape),
        ) {
            RemoteImage(ep.backdropPath ?: ep.posterPath, Modifier.fillMaxSize())
            if (number != null) {
                Text(
                    "E%02d".format(number),
                    fontSize = DvType.Badge.fontSize,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(DvRadius.Badge))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            if (isItemWatched(ep)) {
                // 「已看」角标：与库列表 PosterCard、播放器选集同一形态（三端视觉一致）。
                // 看完的集不再画满格进度条，由角标表达；判定钉在 WatchedBadgeTest。
                WatchedBadge(Modifier.align(Alignment.TopEnd))
            }
            if (showsEpisodeProgress(ep.progress)) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.Black.copy(alpha = 0.4f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(ep.progress.toFloat().coerceIn(0f, 1f))
                            .fillMaxHeight()
                            // 高亮卡上进度条改成白色，和强调色描边分开。
                            .background(if (active) Color.White.copy(alpha = 0.95f) else p.accent),
                    )
                }
            }
        }
        Text(
            if (number != null) "第 $number 集" else cleanTitle(ep.title),
            fontSize = DvType.Caption.fontSize,
            color = DvOnImage.Primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** 演员卡：竖版头像 + 名字 + 角色。 */
@Composable
private fun CastCard(person: Person) {
    Column(modifier = Modifier.width(88.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(DvRadius.Control)),
        ) {
            if (person.imagePath != null) {
                RemoteImage(person.imagePath, Modifier.fillMaxSize())
            } else {
                // 无照片态：占位片随主题——深色场用白 0.08、浅色场用黑 0.06，
                // 保证在糊场 wash 上始终是一块「有意的占位」而不是隐进背景的洞
                // （旧版恒白 0.08 在浅色亮场上几乎看不见）。
                val tint = if (DvTheme.palette.isDark) {
                    Color.White.copy(alpha = 0.08f)
                } else {
                    Color.Black.copy(alpha = 0.06f)
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(tint),
                    contentAlignment = Alignment.Center,
                ) {
                    DvGlyph(glyph = DvGlyph.Star, tint = DvOnImage.Tertiary, sizeDp = 22)
                }
            }
        }
        Text(
            person.name,
            fontSize = DvType.Caption.fontSize,
            color = DvOnImage.Primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        val role = person.role ?: person.job
        if (!role.isNullOrBlank()) {
            Text(
                role,
                fontSize = DvType.Micro.fontSize,
                color = DvOnImage.Secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
    }
}

/** 单个质量 badge（CapyPlayer 的 PG chip 形态）：描线小片、不填充、白字。 */
@Composable
private fun QualityBadge(text: String) {
    val shape = RoundedCornerShape(DvRadius.Badge)
    Text(
        text = text,
        // 规格全是拉丁（1080p / SDR / DTS）；汉字会自然回落系统字体。
        fontSize = DvType.Caption.fontSize,
        // 详情页恒暗底：白字 + 描线，和动作行同一套。
        color = DvOnImage.Primary,
        modifier = Modifier
            .clip(shape)
            .border(1.dp, Color.White.copy(alpha = 0.42f), shape)
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}

/**
 * 正文颜色：详情页恒暗底——两主题下文字都压模糊
 * 暗图上，恒白；平板双栏同样压图恒白。
 */
@Composable
private fun photoText(): Color = DvOnImage.Primary

@Composable
private fun photoSubText(): Color = DvOnImage.Secondary

@Composable
private fun SectionTitle(
    text: String,
    trailing: String? = null,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text,
            fontSize = DvType.SectionTitle.fontSize,
            fontWeight = FontWeight.SemiBold,
            color = DvOnImage.Primary,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Text(
                trailing,
                style = DvType.Micro,
                color = DvOnImage.Tertiary,
                modifier = Modifier
                    .clip(RoundedCornerShape(DvRadius.Capsule))
                    .background(Color.White.copy(alpha = 0.08f))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun InfoCard(
    title: String,
    rows: List<Pair<String, String>>,
    glyph: DvGlyph? = null,
    fillHeight: Boolean = false,
) {
    InfoCardBody(title, rows, glyph, fillHeight)
}

@Composable
private fun InfoCardBody(
    title: String,
    rows: List<Pair<String, String>>,
    glyph: DvGlyph?,
    fillHeight: Boolean,
) {
    val p = DvTheme.palette
    Column(
        modifier = Modifier
            .width(220.dp)
            .then(if (fillHeight) Modifier.fillMaxHeight() else Modifier)
            .clip(RoundedCornerShape(DvRadius.Poster))
            .background(glassCardFill(p))
            .border(1.dp, glassCardStroke(p), RoundedCornerShape(DvRadius.Poster))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        // 信息卡要有底色但不回实心色块——半透玻璃底（低 alpha
        // 透氛围 wash）+ 细描边，两主题白字都读得住。
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (glyph != null) {
                DvGlyph(glyph = glyph, tint = DvOnImage.Tertiary, sizeDp = 13)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                title,
                fontSize = DvType.CardTitle.fontSize,
                color = DvOnImage.Primary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        rows.forEach { (key, value) ->
            Row(modifier = Modifier.padding(top = 5.dp)) {
                Text(key, fontSize = DvType.Micro.fontSize, color = DvOnImage.Secondary, modifier = Modifier.width(58.dp))
                Text(
                    value,
                    fontSize = DvType.Micro.fontSize,
                    color = DvOnImage.Secondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun LinkPill(label: String, onClick: () -> Unit) {
    LinkPillBody(label, onClick)
}

@Composable
private fun LinkPillBody(label: String, onClick: () -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(percent = 50))
            // 与信息卡同口径：半透玻璃底 + 描边 + 链接图标，
            // 低 alpha 透氛围、不回实心底；详情页场两主题都微暗，白字读得住。
            .background(glassCardFill(p))
            .border(
                1.dp,
                Color.White.copy(alpha = 0.42f),
                RoundedCornerShape(percent = 50),
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(glyph = DvGlyph.Link, tint = DvOnImage.Tertiary, sizeDp = 13)
        Text(label, fontSize = DvType.CardTitle.fontSize, color = DvOnImage.Primary, modifier = Modifier.padding(start = 7.dp))
    }
}

/**
 * 信息区半透玻璃底（媒体信息 / 存储位置 / 链接 / 资源卡要底色，
 * 但不许回实心大白 / 大暗块）：低 alpha 透氛围 wash，细描边勾轮廓。形态对齐
 * 桌面 SourceCard（surface 0.7 + 描边）与 CapyPlayer 资源卡（半透白玻璃
 * 带描边）；详情页场两主题都微暗，alpha 取低档两主题白字都读得住。
 */
internal fun glassCardFill(p: DvPalette): Color =
    if (p.isDark) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.14f)

internal fun glassCardStroke(p: DvPalette): Color =
    if (p.isDark) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.22f)

/**
 * 详情页「资源」卡：与桌面 DetailPage `SourceCard`、TV `TvSourceCard` 同一
 * 两行左右口径——上行源名 + 当前 / 推荐 / 不可用标（名左、标右，标单行不
 * 折行），下行分辨率 chip + 进度（看过 x% / 未看）（分辨率左、进度右）；
 * 分辨率缺省退版本标签 chip。半透玻璃底 + 细描边。手机上是定宽 250 的
 * 横滑卡（全宽堆叠太宽、多张竖排冗长），定宽与桌面 250 对齐。当前源不可点
 * （免得白刷一次详情），其它源点一下切过去。
 */
@Composable
private fun SourceCard(
    source: ItemSource,
    current: Boolean,
    best: Boolean,
    onTap: () -> Unit,
) {
    val p = DvTheme.palette
    val available = source.available
    Column(
        modifier = Modifier
            // 定宽与其他端对齐（桌面 250 / TV 260）：详情页资源区是一行
            // 横滑，不再随屏宽摊满。
            .width(250.dp)
            .clip(RoundedCornerShape(DvRadius.Poster))
            .background(glassCardFill(p))
            .border(1.dp, glassCardStroke(p), RoundedCornerShape(DvRadius.Poster))
            .then(if (current || !available) Modifier else Modifier.clickableNoRipple(onTap))
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                source.sourceName,
                fontSize = DvType.CardTitle.fontSize,
                color = if (available) DvOnImage.Primary else DvOnImage.Tertiary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                // 名占满标左侧的剩余宽度：名再长先截名、标保持单行完整。
                modifier = Modifier.weight(1f),
            )
            if (current || best) {
                SourceTag(
                    text = if (current) "当前" else "推荐",
                    fill = if (current) p.accentSoft else Color.White.copy(alpha = 0.12f),
                    ink = if (current) p.accentInk else DvOnImage.Tertiary,
                )
            }
            if (!available) {
                SourceTag(
                    text = "不可用",
                    fill = Color.White.copy(alpha = 0.10f),
                    ink = DvOnImage.Tertiary,
                )
            }
        }
        Row(
            modifier = Modifier.padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 分辨率 chip 靠左、进度靠右：分辨率缺省退版本标签（网盘文件名
            // 等），长文截断。
            val chip = readableResolution(source.resolution)
                ?: source.label?.takeIf { it.isNotBlank() }
            if (chip != null) {
                // 外层 Box 吃下进度左侧剩余宽度（兄弟节点按占位宽摆放，进度才
                // 钉右）；chip 文字槽内自然宽、左摆、超长截断。weight 挂文字上
                // + fill=false 不占位，进度会贴着 chip 走。
                Box(Modifier.weight(1f)) {
                    Text(
                        chip,
                        fontSize = DvType.Micro.fontSize,
                        color = DvOnImage.Secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(DvRadius.Badge))
                            .background(Color.White.copy(alpha = 0.10f))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            } else {
                // 无 chip 也要占位，进度才钉右。
                Spacer(Modifier.weight(1f))
            }
            Text(
                if (!available) "离线 / 不可用" else sourceProgressLabel(source.progress),
                fontSize = DvType.Micro.fontSize,
                color = DvOnImage.Tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 10.dp),
            )
        }
    }
}

/** 源进度文字（纯逻辑）：与 TV 端 sourceProgressLabel 同口径——看过给百分比、否则未看。 */
internal fun sourceProgressLabel(progress: Double): String =
    if (progress > 0.01) "看过 ${(progress * 100).toInt()}%" else "未看"

@Composable
private fun SourceTag(text: String, fill: Color, ink: Color) {
    Text(
        text,
        fontSize = DvType.Micro.fontSize,
        color = ink,
        // 标记单行不折行：空间不够时截源名，不把「当前」拆成竖排两行。
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .padding(start = 8.dp)
            .clip(RoundedCornerShape(DvRadius.Badge))
            .background(fill)
            .padding(horizontal = 6.dp, vertical = 1.5.dp),
    )
}

private data class TrackCard(
    val title: String,
    val glyph: DvGlyph,
    val rows: List<Pair<String, String>>,
)

/**
 * 把源返回的 [MediaInfo] 拆成横滑卡片：每条视频 / 音频 / 字幕轨道一张。
 *
 * 这是接口里的真实数据（编码、分辨率、帧率、比特率、语言…），
 * 不再用详情里那几个「分辨率 / 动态范围 / 声道」摘要字段。
 */
private fun trackCards(info: MediaInfo?): List<TrackCard> {
    if (info == null) return emptyList()
    val cards = mutableListOf<TrackCard>()

    info.video?.let { v ->
        val rows = listOfNotNull(
            v.codec?.takeIf { it.isNotBlank() }?.let { "编码" to it },
            when {
                (v.width ?: 0) > 0 && (v.height ?: 0) > 0 -> "分辨率" to "${v.width} x ${v.height}"
                else -> null
            },
            v.frameRate?.takeIf { it > 0 }?.let { "帧率" to "%.2f fps".format(it) },
            bitRateText(v.bitRate)?.let { "比特率" to it },
            v.colorRange?.takeIf { it.isNotBlank() }?.let { "动态范围" to it },
            v.bitDepth?.takeIf { it > 0 }?.let { "位深" to "$it bit" },
            v.profile?.takeIf { it.isNotBlank() }?.let { "配置" to it },
            v.pixelFormat?.takeIf { it.isNotBlank() }?.let { "像素格式" to it },
        )
        cards += TrackCard(v.title ?: "视频", DvGlyph.Play, rows)
    }

    // 音轨卡片标题和「选择音轨」弹窗用同一套规则：中文标题优先、未知语言码
    // 不露给用户、同名轨补序号。否则卡片叫「国语音轨」、弹窗叫 `zz-unknown`。
    val audioLabels = TrackLabels.audioLabels(
        info.audios.map { Triple(it.language, it.title, it.codec) },
    )
    info.audios.forEachIndexed { index, a ->
        val rows = listOfNotNull(
            // 语言码归一化后显示（`zz-unknown` 这种不显示）。
            TrackLabels.languageName(a.language)?.let { "语言" to it },
            a.codec?.takeIf { it.isNotBlank() }?.let { "编码" to it },
            a.channels?.takeIf { it > 0 }?.let { "声道" to "$it ch" },
            a.sampleRate?.takeIf { it > 0 }?.let { "采样率" to "$it Hz" },
            bitRateText(a.bitRate)?.let { "比特率" to it },
            a.profile?.takeIf { it.isNotBlank() }?.let { "配置" to it },
            a.layout?.takeIf { it.isNotBlank() }?.let { "布局" to it },
            if (a.isDefault) "默认" to "是" else null,
        )
        cards += TrackCard(audioLabels[index], DvGlyph.Audio, rows)
    }

    val subtitleLabels = TrackLabels.subtitleLabels(
        info.subtitles.map { it.language to it.title },
    )
    info.subtitles.forEachIndexed { index, sub ->
        val rows = listOfNotNull(
            TrackLabels.languageName(sub.language)?.let { "语言" to it },
            sub.title?.takeIf { it.isNotBlank() }?.let { "标题" to it },
            sub.codec?.takeIf { it.isNotBlank() }?.let { "编码" to it },
            sub.format?.takeIf { it.isNotBlank() }?.let { "格式" to it },
            if (sub.isBitmap) "图形字幕" to "是" else null,
            if (sub.isExternal) "外部" to "是" else null,
            if (sub.isDefault) "默认" to "是" else null,
        )
        cards += TrackCard(subtitleLabels[index], DvGlyph.Subtitle, rows)
    }

    return cards
}

/** 视频存放位置：电影 / 单集给文件路径，剧集 / 季给所在目录。 */
private fun locationText(info: MediaInfo?, kind: String?): String? {
    val raw = info?.path?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return when (kind.orEmpty().lowercase()) {
        "movie", "video", "episode" -> raw
        else -> raw.substringBeforeLast('/', raw).ifBlank { raw }
    }
}

/**
 * 音轨 / 字幕选择弹窗：底部弹出，一行一个，当前选中的打勾。
 *
 * 原来是居中 AlertDialog，列表长了上下都不方便；改 [PickerSheet] 后下拉 /
 * 点蒙层收起，列表区超长内部滚动。选项里的 Int 是轨道索引（字幕含
 * [TrackPrefs.SUBTITLE_OFF]），只是 [PickerSheet] 列表里的身份，选完原样交回。
 */
@Composable
private fun TrackPickerDialog(
    title: String,
    options: List<Pair<Int, String>>,
    selected: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    PickerSheet(
        title = title,
        options = options.map { it.second },
        selected = options.indexOfFirst { it.first == selected },
        onPick = { onPick(options[it].first) },
        onDismiss = onDismiss,
    )
}

/** 秒 → `H:MM:SS` / `M:SS`，和桌面的 MediaText.duration 一样。 */
private fun formatDuration(seconds: Int): String {
    if (seconds <= 0) return "00:00"
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

private fun bitRateText(value: Long?): String? {
    val v = value ?: return null
    if (v <= 0) return null
    return when {
        v >= 1_000_000_000 -> "%.2f Gbps".format(v / 1_000_000_000.0)
        v >= 1_000_000 -> "%.1f Mbps".format(v / 1_000_000.0)
        v >= 1_000 -> "%.0f kbps".format(v / 1_000.0)
        else -> "$v bps"
    }
}

/**
 * 单个质量 badge（CapyPlayer 形态只有一个描线小片）：分辨率 / 动态范围 /
 * 音频类型取第一个非空。技术 chip 排去掉后这些字段在底部媒体信息里仍有。
 */
private fun qualityBadgeOf(d: MediaDetail): String? =
    readableResolution(d.resolution)
        ?: d.colorRange?.takeIf { it.isNotBlank() }
        ?: d.audioType?.takeIf { it.isNotBlank() }

/**
 * 兜底信息卡：源没给轨道表（Plex / 本地 / 老版本服务器）时用详情里的摘要字段。
 *
 * [episodeRuntimeSeconds] 是选中集的实际时长：有就按它显示「时长」，
 * 没有再退系列级的 `d.runtimeSeconds`。
 */
private fun infoCards(
    d: MediaDetail,
    episodeRuntimeSeconds: Long?,
): List<Pair<String, List<Pair<String, String>>>> {
    val cards = mutableListOf<Pair<String, List<Pair<String, String>>>>()

    val video = listOfNotNull(
        readableResolution(d.resolution)?.let { "分辨率" to it },
        d.colorRange?.takeIf { it.isNotBlank() }?.let { "动态范围" to it },
    )
    if (video.isNotEmpty()) cards += "视频" to video

    val audio = listOfNotNull(
        d.audioType?.takeIf { it.isNotBlank() }?.let { "声道" to it },
    )
    if (audio.isNotEmpty()) cards += "音频" to audio

    val counts = listOfNotNull(
        d.seasonCount?.takeIf { it > 0 }?.let { "季" to "$it" },
        (d.localEpisodeCount ?: d.episodeCount)?.takeIf { it > 0 }?.let { "集" to "$it" },
        runtimeLabel(episodeRuntimeSeconds ?: d.runtimeSeconds)?.let { "时长" to it },
    )
    if (counts.isNotEmpty()) cards += "剧集" to counts

    return cards
}

private fun linkButtons(d: MediaDetail): List<Pair<String, String>> {
    val links = mutableListOf<Pair<String, String>>()
    val title = d.title.substringBefore(" - ").substringBefore("（").trim()
    if (title.isNotEmpty()) {
        links += "豆瓣" to "https://search.douban.com/movie/subject_search?search_text=${Uri.encode(title)}"
    }
    d.tmdbId?.takeIf { it.isNotBlank() }?.let {
        val kind = if (d.kind.lowercase() in setOf("movie")) "movie" else "tv"
        links += "TMDB" to "https://www.themoviedb.org/$kind/$it"
    }
    d.imdbId?.takeIf { it.isNotBlank() }?.let {
        links += "IMDb" to "https://www.imdb.com/title/$it/"
    }
    return links
}

/**
 * 详情页背景图派生：选中的季有自己的横版图（backdrop）才换季图；没有就保持
 * 剧级现状（剧 backdrop ?? 海报兜底）。[seasonId] 是选中的季；它不在季列表里
 * （缓存季 id 过期等）或没选季（电影 / 首帧季列表未到）时落剧级。空白路径不算
 * 有图。
 *
 * 网络首载、缓存命中重进、显式切季、进入跟随初始季四个入口都从这里派生，
 * 单一口径（与桌面端 macOS `DetailPage.backgroundPath` / Windows
 * `DetailBackground.Resolve` 对齐）。季条目随 children 列表已带 backdropPath，
 * 切季换背景零新增请求；季从无横版图的源（fnOS / 本地目录）天然保持剧级背景，
 * 不需要特殊处理。纯函数，可单测（DetailBackgroundResolveTest）。
 */
internal fun resolveDetailBackground(
    detail: MediaDetail?,
    seasons: List<MediaItem>,
    seasonId: String?,
): String? {
    val season = seasonId?.takeIf { it.isNotBlank() }
        ?.let { id -> seasons.firstOrNull { it.id == id } }
    season?.backdropPath?.takeIf { it.isNotBlank() }?.let { return it }
    detail?.backdropPath?.takeIf { it.isNotBlank() }?.let { return it }
    return detail?.posterPath?.takeIf { it.isNotBlank() }
}

/**
 * 详情页 hero 图派生（按设备形态）：
 *
 * - 手机（竖屏单栏）：竖版图（海报）。选中季有竖版海报就用季海报（切季
 *   跟着换），没有再取剧级海报；两者都没有才落横版图兜底
 *   （[resolveDetailBackground]：季横版图 → 剧级横版图）。竖屏下横版图
 *   铺满宽度后太矮、清晰区只剩窄窄一条，所以竖版优先；
 * - 平板（双栏）：横版图（backdrop），保持 [resolveDetailBackground] 口径
 *   （选中季横版图 → 剧级横版图 → 海报兜底），与桌面端对齐。
 *
 * [tablet] 由调用方按窗口尺寸类（`DvWindow.medium`）决定，纯函数便于单测。
 */
internal fun resolveDetailHero(
    detail: MediaDetail?,
    seasons: List<MediaItem>,
    seasonId: String?,
    tablet: Boolean,
): String? {
    if (tablet) return resolveDetailBackground(detail, seasons, seasonId)
    val season = seasonId?.takeIf { it.isNotBlank() }
        ?.let { id -> seasons.firstOrNull { it.id == id } }
    return season?.posterPath?.takeIf { it.isNotBlank() }
        ?: detail?.posterPath?.takeIf { it.isNotBlank() }
        ?: resolveDetailBackground(detail, seasons, seasonId)
}

/**
 * 季 / 单集详情上溯到整部剧，返回 (剧 id, 要选中的季 id)。
 *
 * 继续观看的记录只带季 id，直接进详情就只有一季；桌面端为此在核心里补了
 * `parentId`（季 → 剧、单集 → 季），这里照它的 `resolveSeries` 走一遍：
 * 电影 / 剧集本身返回 null，不用上溯。
 */
private suspend fun resolveSeries(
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

/**
 * 详情页的续播集，顺序照桌面端（c76ad08）：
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
    val recent = records.firstOrNull { it.itemId in byId && it.progress < 0.995 }
    if (recent != null) byId[recent.itemId]?.let { return it }
    return episodes.firstOrNull { it.progress > 0.01 && it.progress < 0.995 }
}

/**
 * 详情页的「选中集」解析（单击选中、双击播放，媒体信息跟随选中集）。
 *
 * 顺序：
 * 1. 播放结束回来（[cameFromPlayback]）优先「刚播的那集」（[lastPlayedItemId]）——
 *    续播集挑选会跳过已看完（≥99.5%）的集、回落到更旧的集，媒体信息若跟着它
 *    挑会再次和播放器不一致；
 * 2. 否则保留用户已选的（[keptSelectionId]，还在当前集列表里才有效——切季后
 *    旧季的选中集自然失效）；
 * 3. 否则续播集 → 本季第 1 集 → 播放条目兜底（与原媒体信息目标同口径）。
 */
internal fun resolveSelectedEpisode(
    episodes: List<MediaItem>,
    resumeEpisodeId: String?,
    fallbackId: String?,
    keptSelectionId: String?,
    cameFromPlayback: Boolean,
    lastPlayedItemId: String?,
): String? {
    if (cameFromPlayback &&
        lastPlayedItemId != null &&
        episodes.any { it.id == lastPlayedItemId }
    ) {
        return lastPlayedItemId
    }
    return keptSelectionId?.takeIf { id -> episodes.any { it.id == id } }
        ?: resumeEpisodeId
        ?: episodes.firstOrNull()?.id
        ?: fallbackId
}

/**
 * 「标记已看」钮的已看态（纯逻辑，便于单测）：有选中集时跟选中集走——与
 * 选集卡「已看」角标同判据（[isItemWatched]：服务器标记或进度 ≥ 99.5%）；
 * 电影 / 单集没有选中集，退回条目级 isWatched。按钮态与点击目标都按这一条
 * 走，改选已看集后钮不会停在未标记态。
 */
internal fun detailWatchedActive(selectedEpisode: MediaItem?, itemWatched: Boolean): Boolean =
    selectedEpisode?.let { isItemWatched(it) } ?: itemWatched

/**
 * 标记 / 取消已看落地后，翻集列表里那一集的已看态（纯逻辑，便于单测）：
 * 选集卡角标与动作行钮一起跟（同 [isItemWatched] 判据）。标记时进度顶满、
 * 取消时进度归零——核心的取消已看就是进度归零，不跟的话残留进度 ≥ 99.5%
 * 会让角标一直亮着。其它集原样保留。
 */
internal fun withEpisodeWatched(
    episodes: List<MediaItem>,
    episodeId: String,
    watched: Boolean,
): List<MediaItem> = episodes.map { ep ->
    if (ep.id != episodeId) {
        ep
    } else {
        ep.copy(isWatched = watched, progress = if (watched) 1.0 else 0.0)
    }
}

/** 双击窗口（毫秒）：和系统双击超时的量级一致。 */
internal const val EpisodeDoubleTapWindowMillis = 300L

/**
 * 单击选中 / 双击播放的判定：
 * 同一集在 [EpisodeDoubleTapWindowMillis] 内被点第二下才算双击。
 *
 * 单击立即生效（不等双击超时），所以第一击先选中、第二击才起播；
 * 点了别的集会重置记录，不会把两集连点误判成双击。
 */
internal fun isEpisodeDoubleTap(
    lastTappedEpisodeId: String?,
    lastTappedAtMillis: Long,
    episodeId: String,
    nowMillis: Long,
    windowMillis: Long = EpisodeDoubleTapWindowMillis,
): Boolean =
    lastTappedEpisodeId == episodeId && nowMillis - lastTappedAtMillis in 0..windowMillis

/** 季切换条的标签：有季号就按两位补零显示，没有就用标题 / 序号。 */
private fun seasonLabel(season: MediaItem, index: Int): String {
    val n = season.seasonNumber ?: return season.title.ifBlank { "第 ${index + 1} 季" }
    return "S${n.toString().padStart(2, '0')}"
}

/** 一个选集分段，标签与桌面端 Windows 一致：S2 1-34。 */
internal data class EpisodeRange(val season: Int, val from: Int, val to: Int) {
    val label: String get() = if (season > 0) "S$season $from-$to" else "$from-$to"
}

/** 不足这么多集不分段，直接看整行选集。 */
private const val MinEpisodesToSplit = 20
/** 每段大约多少集：一段差不多一屏。 */
private const val PreferredEpisodesPerRange = 100
/** 够长的季至少 / 最多切几段。 */
private const val MinEpisodeRanges = 3
private const val MaxEpisodeRanges = 10

/**
 * 按桌面端 Windows `EpisodeRanges.Build` 的规则分段：
 * 按季分组、集号去重，≥20 集才分；段数按 100 集/段夹到 3–10，
 * 边界从这一季**最小真实集号**起算，避免 101–120 这种绝对编号写出不存在的 1-30。
 * 段内没有任何真实集号就不生成按钮。
 */
internal fun buildEpisodeRanges(episodes: List<MediaItem>): List<EpisodeRange> {
    val ranges = mutableListOf<EpisodeRange>()
    episodes.groupBy { it.seasonNumber ?: 0 }
        .toSortedMap()
        .forEach { (season, items) ->
            val numbers = items
                .mapNotNull { it.episodeNumber?.takeIf { n -> n > 0 } }
                .distinct()
                .sorted()
            if (numbers.size < MinEpisodesToSplit) return@forEach
            val first = numbers.first()
            val span = numbers.last() - first + 1
            val segments = ((numbers.size + PreferredEpisodesPerRange - 1) / PreferredEpisodesPerRange)
                .coerceIn(MinEpisodeRanges, MaxEpisodeRanges)
            for (i in 0 until segments) {
                val from = first + span * i / segments
                val to = first + span * (i + 1) / segments - 1
                if (from <= to && numbers.any { it in from..to }) {
                    ranges += EpisodeRange(season, from, to)
                }
            }
        }
    return ranges
}

/** 选集分段按钮：压在图上的半透明胶囊，选中段用更亮的底。 */
@Composable
private fun RangeChip(label: String, active: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(percent = 50)
    Text(
        text = label,
        fontSize = DvType.Caption.fontSize,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        // 详情页恒暗底：白字压模糊图，active 提一档亮度。
        color = if (active) DvOnImage.Primary else DvOnImage.Secondary,
        modifier = Modifier
            .clip(shape)
            .background(Color.White.copy(alpha = if (active) 0.26f else 0.12f))
            .border(
                1.dp,
                Color.White.copy(alpha = if (active) 0.32f else 0.14f),
                shape,
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

/**
 * 详情页的展示状态：按（仓库, 条目 id）寄存在组合外面。
 *
 * Detail→Detail（演员作品 / 相关影视 / 跨源资源条目）压新页时，媒体栈
 * AnimatedContent 会把本页移出组合，`remember` 的东西全丢；返回时直接复用
 * 缓存（CategoryState / SourceListState 同一套约定）——不重拉、不丢滚动 /
 * 选中集 / 季 / 续播定位。
 *
 * 寄存边界（页面会话 vs 播放会话）：
 * - 数据与交互态（详情 / 选集 / 季 / 选中集 / 轨道选择 / 滚动位置）跟页面
 *   走，返回即恢复，不重置；
 * - 三个修订决定要不要重取：播放修订（[PlaybackEvents.revision]，续播点 /
 *   已看角标要跟上）、切季计数（[DetailBody] 的 seasonTick，选集按新季）、
 *   已看修订（[DvRepository.watchedRevision]，外部变更静默跟上）。任一变了
 *   才重取，其余状态原地保留（与列表页「筛选变重拉、修订变静默重拉」同构）。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class DetailState {
    /** 页面纵向滚动：跟数据一起寄存，返回不回到顶部。 */
    val pageScroll = ScrollState(0)

    /** 选集行横向滚动：跟数据一起寄存，返回不丢定位。 */
    val episodeListState = LazyListState()

    /** 媒体信息轨道卡行横向滚动（轨道卡 / 兜底信息卡两个分支共用一份）。 */
    val trackRowScroll = ScrollState(0)

    /** 资源卡行横向滚动：跟数据一起寄存，返回不丢定位。 */
    val sourceRowScroll = ScrollState(0)

    val sources = mutableStateOf<List<ItemSource>>(emptyList())
    val currentOnly = mutableStateOf(false)
    val pickedVersionId = mutableStateOf<String?>(null)
    val versionTick = mutableIntStateOf(0)
    val showVersionMenu = mutableStateOf(false)
    val showVersionPrefs = mutableStateOf(false)
    val playAfterVersionPick = mutableStateOf(false)
    val playFromStartAfterPick = mutableStateOf(false)
    val detail = mutableStateOf<MediaDetail?>(null)
    val favorite = mutableStateOf(false)
    val watched = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    val episodes = mutableStateOf<List<MediaItem>>(emptyList())
    val seasons = mutableStateOf<List<MediaItem>>(emptyList())
    val selectedSeasonId = mutableStateOf<String?>(null)
    val pendingSeasonId = mutableStateOf<String?>(null)
    val resolvedId = mutableStateOf<String?>(null)
    val seasonTick = mutableIntStateOf(0)
    val people = mutableStateOf<List<Person>>(emptyList())
    val mediaInfo = mutableStateOf<MediaInfo?>(null)
    val audioChoice = mutableIntStateOf(-1)
    val subtitleChoice = mutableIntStateOf(-1)
    val pickingAudio = mutableStateOf(false)
    val pickingSubtitle = mutableStateOf(false)
    /** Trakt 面板（评分 / 待看 / 收藏）底部弹层是否打开。 */
    val showTraktPanel = mutableStateOf(false)
    val contentHeight = mutableIntStateOf(0)
    val selectedRangeFrom = mutableIntStateOf(0)
    val resumeEpisode = mutableStateOf<Int?>(null)
    val resumeEpisodeId = mutableStateOf<String?>(null)
    val didAutoJumpEpisode = mutableStateOf(false)
    val lastPlaybackRevision = mutableIntStateOf(0)
    val selectedEpisodeId = mutableStateOf<String?>(null)
    val playRecords = mutableStateOf<List<PlayRecord>>(emptyList())
    /** Trakt 整片进度（0–1，仅电影）：续播合并用；没登录 / 没匹配到保持 null。 */
    val traktProgress = mutableStateOf<Double?>(null)
    /** 跨源同集进度的最大值（0–1，仅剧集）：续播合并用；非续播集 / 单源 /
     * 没找到保持 null（Trakt 不参与剧集合并）。 */
    val crossEpisodeBest = mutableStateOf<Double?>(null)
    val lastTapEpisodeId = mutableStateOf<String?>(null)
    val lastTapAt = mutableStateOf(0L)

    // —— 守卫：以下字段只决定「返回 / 重进时重不重取」，不参与渲染 ——
    /** 主数据（详情 / 选集 / 记录 / 演职员）成功落地过至少一次。 */
    var loaded = false

    /** 上次成功落地时的播放修订 / 切季计数 / 已看修订快照（请求时记的）。 */
    var loadedPlaybackRevision = -1
    var loadedSeasonTick = -1
    var loadedWatchedRevision = -1

    /** 资源列表上次成功拉取时的键（与版本 effect 的键同一组值）。 */
    var versionsLoadedKey: String? = null

    /**
     * [sources] 当前对应的版本目标（versionTargetId 快照）。切集 / 切季 / 详情
     * 落地后目标已变、新版本行还没回来时，旧行不能拿来给新目标解析版本。
     */
    var sourcesTargetId: String? = null

    /** 媒体信息已成功取到的选中集 id；取不到不记，下次进入再试。 */
    var mediaInfoLoadedFor: String? = null
}

/**
 * 详情页状态缓存：按（仓库, 条目 id）寄存；最多留 8 份，淘汰的下次进入
 * 重取。只在主线程组合里读写，无需加锁。仓库进键：一个 App 一份仓库，
 * 单测每个用例换仓库实例即天然隔离，不会串状态。
 */
private val detailStates =
    object : LinkedHashMap<Pair<DvRepository, String>, DetailState>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<DvRepository, String>, DetailState>,
        ): Boolean = size > MAX_CACHED_DETAIL_STATES
    }

private const val MAX_CACHED_DETAIL_STATES = 8

/**
 * 取（或新建）本页的寄存状态。[playbackRevision] 只在首次建状态时用：
 * 「上次见过的播放修订」对齐到当前值，新页面实例不把进程里早先的播放
 * 当成「播放结束回来」（cameFromPlayback 只对页面活着期间的播放生效）。
 */
@Composable
private fun rememberDetailState(
    repo: DvRepository,
    itemId: String,
    playbackRevision: Int,
): DetailState = remember(repo, itemId) {
    detailStates.getOrPut(repo to itemId) {
        DetailState().apply { lastPlaybackRevision.value = playbackRevision }
    }
}
