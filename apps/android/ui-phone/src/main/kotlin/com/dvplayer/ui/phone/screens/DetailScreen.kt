package com.dvplayer.ui.phone.screens

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.widget.Toast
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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import androidx.compose.ui.unit.Dp
import com.dvplayer.ui.phone.ui.RemoteImage
import com.dvplayer.ui.phone.ui.IconAction
import com.dvplayer.core.Person
import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.aspectRatio
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvOnImage
import com.dvplayer.design.DvSafeTop
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.data.TrackLabels
import com.dvplayer.data.TrackPrefs
import com.dvplayer.data.childrenAll
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.PickerSheet
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import com.dvplayer.ui.phone.ui.HeroBackdrop
import com.dvplayer.ui.phone.ui.runtimeLabel
import com.dvplayer.ui.phone.ui.cleanTitle
import com.dvplayer.ui.phone.ui.WatchedBadge
import com.dvplayer.ui.phone.ui.isItemWatched
import com.dvplayer.ui.phone.ui.showsEpisodeProgress
import kotlinx.coroutines.launch
import com.dvplayer.data.runCatchingNoCancellation

/**
 * 详情页，照 macOS 的 `DetailPage` 移植：
 *
 * - 背景是一张图，上半清晰、往下渐模糊（`HeroBackdrop`），文字和按钮直接浮在图上；
 * - 标题、年份、chips、简介、操作按钮贴着图的下沿排；
 * - 操作是一排胶囊按钮（主按钮强调色，其余半透明），手机放不下就横向滑；
 * - 图下方是页面底色，放媒体信息和链接。
 */
@Composable
fun DetailScreen(
    repo: DvRepository,
    itemId: String,
    onBack: () -> Unit,
    onPlay: (String, String?) -> Unit,
) {
    // 详情页整页压在大图（它的模糊版）上：浅色主题下背景压白雾、正文和卡片走浅色，
    // 深色主题照旧。深浅和强调色都跟随 App 设置（不能自己读系统主题——那样在
    // 「固定浅色 / 固定深色」下会和其它页不一致，主题色也会掉回默认蓝）。
    DetailBody(repo = repo, itemId = itemId, onBack = onBack, onPlay = onPlay)
}

@Composable
private fun DetailBody(
    repo: DvRepository,
    itemId: String,
    onBack: () -> Unit,
    onPlay: (String, String?) -> Unit,
) {
    val p = DvTheme.palette
    val window = LocalDvWindow.current
    // 平板是「左海报 + 右信息」，海报尺寸同时决定背景从哪里开始糊。
    val twoColumn = window.medium
    val posterWidth = if (window.expanded) 250.dp else 200.dp
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var detail by remember(itemId) { mutableStateOf<MediaDetail?>(null) }
    var favorite by remember(itemId) { mutableStateOf(false) }
    var watched by remember(itemId) { mutableStateOf(false) }
    var error by remember(itemId) { mutableStateOf<String?>(null) }
    var episodes by remember(itemId) { mutableStateOf<List<MediaItem>>(emptyList()) }
    // 季 / 多季：继续观看只带季 id，详情页上溯到整部剧后显示季切换条。
    var seasons by remember(itemId) { mutableStateOf<List<MediaItem>>(emptyList()) }
    var selectedSeasonId by remember(itemId) { mutableStateOf<String?>(null) }
    // 上溯时记下入口那一季，整部剧加载出来后默认选中它。
    var pendingSeasonId by remember(itemId) { mutableStateOf<String?>(null) }
    var resolvedId by remember(itemId) { mutableStateOf<String?>(null) }
    // 用户点季切换时 +1：effect 重跑，详情 / 演职员按当前季重取，选中集也
    // 重新解析（媒体信息跟着新选中集重取）。
    var seasonTick by remember { mutableIntStateOf(0) }
    var people by remember(itemId) { mutableStateOf<List<Person>>(emptyList()) }
    var mediaInfo by remember(itemId) { mutableStateOf<MediaInfo?>(null) }
    // 详情页选的音轨 / 字幕：按条目存进 TrackPrefs（和桌面 trackKey 同口径），
    // 播放页起播时自动应用。初值 -1 = 没选过，媒体信息到了再按存值 / 默认轨对齐。
    var audioChoice by remember { mutableIntStateOf(-1) }
    var subtitleChoice by remember { mutableIntStateOf(-1) }
    var pickingAudio by remember { mutableStateOf(false) }
    var pickingSubtitle by remember { mutableStateOf(false) }
    // 选集：按季动态分出的快捷段要能把这一行滚过去。
    val episodeListState = rememberLazyListState()
    var selectedRangeFrom by remember(itemId) { mutableIntStateOf(0) }
    // 续播集的集号与 id：集号做分段高亮的兜底，id 用于首屏自动定位到
    // 看到一半的那一集（macOS 的 autoJumpToResumeIfNeeded）。
    var resumeEpisode by remember(itemId) { mutableStateOf<Int?>(null) }
    var resumeEpisodeId by remember(itemId) { mutableStateOf<String?>(null) }
    var didAutoJumpEpisode by remember(itemId) { mutableStateOf(false) }
    // 播放结束的版本号：播放中进度只写到服务端 / 本地，详情页这份是播放前的
    // 快照。每 +1 就重取一次，让「播放 第 22 集 01:30」跟上真实进度
    // （对齐桌面版的 dvPlayerPlaybackClosed → DetailCache.drop + load()）。
    val playbackRevision by PlaybackEvents.revision.collectAsState()
    // 上次解析选中集时见过的播放版本号：区分「第一次进页面」和「播放结束回来」
    // ——后者要把选中集切到「刚播的那集」（见 [resolveSelectedEpisode]，item 177）。
    var lastPlaybackRevision by remember(itemId) { mutableIntStateOf(playbackRevision) }
    // 选中集（item 177）：单击选中并高亮，媒体信息 / 播放按钮 / 轨道选择都跟着它；
    // 双击才起播。初始 = 续播集（有则）否则本季第 1 集，与原媒体信息目标同口径。
    var selectedEpisodeId by remember(itemId) { mutableStateOf<String?>(null) }
    // 轨道偏好的键：选中集优先、电影回退到条目 id（桌面版 DetailPage.trackKey
    // 同口径）——偏好按条目存，不能全应用共享一个下标。
    val trackKey = selectedEpisodeId ?: itemId
    // 播放记录表：播放按钮的集号与续播位置按 selectedEpisodeId + 这张表实时
    // 派生（item 177）——单击换集后按钮文案要立刻跟，不能只在加载 effect 里
    // 算一次，否则按钮停在旧集号上。
    var playRecords by remember(itemId) { mutableStateOf<List<PlayRecord>>(emptyList()) }
    // 双击判定用：上一击的集与时刻（SystemClock.uptimeMillis）。
    var lastTapEpisodeId by remember(itemId) { mutableStateOf<String?>(null) }
    var lastTapAt by remember(itemId) { mutableStateOf(0L) }
    // 上溯后的 id：从季 / 单集进来时收藏、播放、资源都按整部剧走。
    val effectiveId = resolvedId ?: itemId

    LaunchedEffect(itemId, playbackRevision, seasonTick) {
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

            // 选集：先列季，再拿选中那一季的集；单季（singleChildId）少走一步。
            // 每次都重取：播放结束后集的 progress 变了，续播集要跟着换。
            val kids = runCatchingNoCancellation {
                repo.children(d.singleChildId ?: d.id, pageSize = 200).items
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
            val records = runCatchingNoCancellation { repo.records() }.getOrDefault(emptyList())
            playRecords = records
            val resumeEp = pickResumeEpisode(episodes, records, itemId)
            resumeEpisode = resumeEp?.episodeNumber
            resumeEpisodeId = resumeEp?.id

            // 演职人员：源不支持时返回空表，不弹错。
            people = repo.people(d.id)

            // 选中集（item 177）：单击选中、双击播放，媒体信息跟着选中集走。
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
        }
            .onFailure { error = it.message }
    }

    // 媒体信息跟随选中集（item 177）：选中变了就重取那一集的 mediaInfo，
    // 音轨 / 字幕选择也按那一集的轨道表重新对齐。
    //
    // 成本：核心 hub 对 mediaInfo 有 30 分钟缓存，来回切已看过的集不打服务器；
    // 重选同一集状态不变、不会触发重取（天然去重），不需要再加防抖。
    // 竞态：LaunchedEffect 换 key 会取消旧协程，回包后仍要再确认一次选中
    // 没变——快速连选多集时，旧回包不能盖掉新选中。
    LaunchedEffect(itemId, selectedEpisodeId) {
        val target = selectedEpisodeId ?: return@LaunchedEffect
        val info = repo.mediaInfo(target)
        if (selectedEpisodeId != target) return@LaunchedEffect
        mediaInfo = info
        if (info != null) {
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

    // 背景图实际占的高度（由 HeroBackdrop 量出来）：手机的文字从图下沿往下排，
    // 首帧还没量到时先按 240dp 兜底。
    var backdropImageHeight by remember(itemId) { mutableStateOf(0.dp) }
    // 没有剧照 / 海报的条目（本地文件、源没刮到图）不要留那 240dp 的空位：
    // 图高量到 0 就说明确实没图，正文直接从顶上排。详情还没回来时先按有图算，
    // 免得首帧先塌下去再撑开。
    val hasHero = detail?.let {
        !(it.backdropPath ?: it.posterPath).isNullOrBlank()
    } ?: true
    val textTopPadding = when {
        twoColumn -> 0.dp
        // 图片底边已经渐隐到页面底色，文字紧贴着排即可——中间留白会断开
        // 「图 → 文字」的连贯性（用户看到的那块空白就是它）。
        backdropImageHeight > 0.dp -> backdropImageHeight + 8.dp
        hasHero -> 248.dp
        else -> 30.dp
    }
    // 手机：信息层是一张压在图上沿的板子——从图下沿往上盖 [sheetOverlap]，
    // 图的下边缘收在板子后面，不再是一条「渐变刚好走完」的直线。
    // 平板是双栏、文字本来就压在模糊图上，不套这层。
    //
    // [sheetOverlap] 只用来「收边」：压在图上那一小段是为了让图的下沿不要
    // 硬切，不能大——压得越多，图上的人/物就被雾化得越高，看着像被拉长了。
    // 过渡带的高度交给 [GlassTail] 那条模糊尾带，它在图片下方，不碰图片本身。
    val sheetOverlap = 24.dp
    val sheetTop = if (twoColumn) 0.dp else (textTopPadding - 8.dp - sheetOverlap).coerceAtLeast(0.dp)

    val d = detail
    // 网盘目录不是「剧集」：直接进文件浏览器，别再画空的选集行。
    if (d?.kind == "folder") {
        CloudFolderScreen(
            repo = repo,
            parentId = d.id,
            title = d.title,
            onBack = onBack,
            onOpenDetail = { id -> onPlay(id, d.id) },
        )
        return
    }
    // 选中集的对象：meta 行时长、播放按钮、选集高亮都按它走。
    val selectedEpisode = episodes.firstOrNull { it.id == selectedEpisodeId }
    // 播放按钮的集号与续播位置按选中集实时派生（item 177）：单击换集后文案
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
    // 播放按钮指「要播的那一集」= 选中集（item 177：单击选中、双击才播）。
    // 选中集解析出来之前（首帧 / 详情失败）按原优先级兜底：切到 S02 后不能
    // 还去播入口记录那一集（d.playItemId）。
    val playTarget = selectedEpisodeId
        ?: resumeEpisodeId
        ?: episodes.firstOrNull()?.id
        ?: d?.playItemId
        ?: d?.singleChildId
        ?: effectiveId

    Box(modifier = Modifier.fillMaxSize().background(p.background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            // 背景分两种：
            // - 手机：图按宽度完整显示在顶部，图的下沿一段渐变收到页面底色
            //   （浅色白 / 深色黑），正文排在底色上。不做模糊、不做延伸。
            // - 平板：双栏，海报和文字都压在图上，图要铺满第一屏并在下部
            //   继续模糊，否则白字会落到浅底上看不清。
            Box(modifier = Modifier.fillMaxWidth().heightIn(min = LocalDvWindow.current.height)) {
                if (twoColumn) {
                    val heroBlock = 88.dp + posterWidth * 1.5f + 26.dp
                    HeroBackdrop(
                        path = d?.backdropPath ?: d?.posterPath,
                        modifier = Modifier.matchParentSize(),
                        fitWhole = true,
                        blurStart = 0.32f,
                        blurEnd = 0.58f,
                        blurStartDp = heroBlock + 20.dp,
                        blurEndDp = heroBlock + 280.dp,
                        fadeStartDp = 310.dp,
                        fadeEndDp = 500.dp,
                    )
                } else {
                    HeroBackdrop(
                        path = d?.backdropPath ?: d?.posterPath,
                        modifier = Modifier.matchParentSize(),
                        imageOnly = true,
                        // 手机的文字从图下沿往下排；图高由背景量出来回调上来。
                        onImageHeight = { backdropImageHeight = it },
                        // 图下面接一条糊掉的延续，板子的半透明渐变压在它上面。
                        glassTail = true,
                    )
                }
                // 内容整块往上提 sheetOverlap，压在图上 = 一张信息板。
                //
                // 板子不是一块纯色：一层半透明渐变（从「全透」压到页面底色）
                // + 一小段强调色冷光。渐变的头 56dp 压在剧照上（图被压暗但还
                // 看得见），后面压的是 HeroBackdrop 接在图下面的模糊尾带，所以
                // 颜色从图里一路流进页面底色——这才是「玻璃」，而不是一条把图
                // 切开的实心板。
                //
                // 这里**不能**给板子裁圆角：圆角会把渐变也裁掉，于是圆角处的
                // 压暗突然消失，看起来就像板子在图上投了一道弧形阴影。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = sheetTop)
                        .then(
                            if (twoColumn || !hasHero) {
                                // 双栏不套板子；没有图时也没东西可压，画出来只是
                                // 凭空多一道高光线。
                                Modifier
                            } else {
                                // 颜色延续带已经在 HeroBackdrop 的位图里渐变到页面
                                // 底色了（图片 → 底边色 → 背景色），这里再压一层
                                // 半透明渐变只会把过渡带重复压暗一次，反而更脏。
                                Modifier
                            },
                        ),
                ) {
                    // 平板：左海报 + 右信息并排，标题不再孤零零地漂在大图上；
                    // 手机（compact）保持原样：图 240dp，文字照旧往下排。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(
                                start = if (twoColumn) 32.dp else 0.dp,
                                top = if (twoColumn) 88.dp else sheetOverlap + 8.dp,
                            ),
                        horizontalArrangement = Arrangement.spacedBy(if (twoColumn) 28.dp else 0.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        if (twoColumn) {
                            RemoteImage(
                                path = d?.posterPath ?: d?.backdropPath,
                                modifier = Modifier
                                    .width(posterWidth)
                                    .aspectRatio(2f / 3f)
                                    .clip(RoundedCornerShape(14.dp)),
                            )
                        }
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
                                Text(
                                    error ?: "加载中…",
                                    style = DvType.Caption,
                                    color = photoSubText(),
                                    modifier = Modifier.padding(vertical = 24.dp),
                                )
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
                                    )

                                    // 时长口径（item 177）：优先选中集的实际时长（children 里就有），
                                    // 缺了再退系列级——短剧的 TMDB 系列片长 45 分钟、每集实际
                                    // 24 分钟，显示系列级值会和播放器对不上。
                                    val meta = listOfNotNull(
                                        d.releaseDate?.take(4),
                                        runtimeLabel(selectedEpisode?.runtimeSeconds ?: d.runtimeSeconds),
                                        d.status?.takeIf { it.isNotBlank() },
                                        d.rating?.takeIf { it > 0 }?.let { "%.1f 分".format(it) },
                                    ).joinToString(" · ")
                                    if (meta.isNotBlank()) {
                                        Text(
                                            meta,
                                            fontSize = DvType.CardTitle.fontSize,
                                            color = photoSubText(),
                                            modifier = Modifier.padding(top = 8.dp),
                                        )
                                    }

                                    val chips = chipsOf(d)
                                    if (chips.isNotEmpty()) {
                                        Row(
                                            modifier = Modifier.padding(top = 9.dp),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            chips.take(5).forEach { Chip(it) }
                                        }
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
                                            modifier = Modifier.padding(top = 11.dp),
                                        )
                                    }

                                    // 播放：白色整条胶囊，位置不变；看过的带「第 N 集 01:53」。
                                    // 集号与位置跟着选中集（= 要播的那一集，item 177）。
                                    val playLabel = buildString {
                                        append("播放")
                                        playEpisodeNumber?.let { append(" 第 $it 集") }
                                        if (playTargetSeconds >= 5) {
                                            append(" ${formatDuration(playTargetSeconds)}")
                                        }
                                    }
                                    PlayPill(
                                        text = playLabel,
                                        // 播放器第二个参数用来列同一季的选集：传当前季 id，
                                        // 传整部剧 id 会让它永远取第一季（下一集 / 高亮都会坏）。
                                        onClick = { onPlay(playTarget, selectedSeasonId ?: effectiveId) },
                                        modifier = Modifier
                                            .align(Alignment.CenterHorizontally)
                                            .padding(top = 16.dp),
                                    )

                                    // 其余操作合并成一行：每个都是圆形底 + 图标 + 小字，不再垫整条底色。
                                    // 只在有得选时才摆按钮：单音轨 / 单字幕 / 没配 Trakt 都不显示。
                                    val audios = mediaInfo?.audios.orEmpty()
                                    val subtitles = mediaInfo?.subtitles.orEmpty()
                                    val showAudio = audios.size > 1
                                    val showSubtitle = subtitles.size > 1
                                    val audioActive = audioChoice in audios.indices
                                    val subtitleActive = subtitleChoice in subtitles.indices

                                    // 入口按钮带当前轨名（item 223）：格式对齐桌面详情页
                                    // （macOS DetailPage.audioLabel / Windows SeriesPage
                                    // .UpdateTrackButtons）：「音轨：粤语」「字幕：中文」
                                    // 「字幕：关」。名字用本端 TrackLabels 同一套规则
                                    // （音轨 audioName、字幕 subtitleLabel，和弹层列表
                                    // 里的名字同源）。媒体信息没回来 / 没有对应轨时退化
                                    // 回固定文案，不露空。选完弹层 audioChoice /
                                    // subtitleChoice 立即更新，这里跟着重组即时刷新。
                                    val audioLabel = mediaInfo?.audios?.getOrNull(audioChoice)?.let {
                                        "音轨：" + TrackLabels.audioName(it.language, it.title, it.codec)
                                    } ?: "音轨"
                                    val subtitleLabel = when {
                                        subtitleChoice == TrackPrefs.SUBTITLE_OFF -> "字幕：关"
                                        else -> mediaInfo?.subtitles?.getOrNull(subtitleChoice)?.let {
                                            "字幕：" + TrackLabels.subtitleLabel(it.language, it.title)
                                        }
                                    } ?: "字幕"

                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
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
                                                        Toast.makeText(context, err.message ?: "收藏失败", Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            },
                                            modifier = Modifier,
                                        )
                                        RoundAction(
                                            glyph = DvGlyph.CheckCircle,
                                            label = if (watched) "已观看" else "标记已看",
                                            active = watched,
                                            onClick = {
                                                val next = !watched
                                                watched = next
                                                scope.launch {
                                                    runCatchingNoCancellation { repo.setWatched(effectiveId, next) }.onFailure { err ->
                                                        watched = !next
                                                        Toast.makeText(context, err.message ?: "操作失败", Toast.LENGTH_SHORT).show()
                                                    }
                                                }
                                            },
                                            modifier = Modifier,
                                        )
                                        if (showAudio) {
                                            RoundAction(
                                                glyph = DvGlyph.Audio,
                                                label = audioLabel,
                                                active = audioActive,
                                                onClick = { pickingAudio = true },
                                                modifier = Modifier,
                                                width = TrackActionWidth,
                                            )
                                        }
                                        if (showSubtitle) {
                                            RoundAction(
                                                glyph = DvGlyph.Subtitle,
                                                label = subtitleLabel,
                                                active = subtitleActive,
                                                onClick = { pickingSubtitle = true },
                                                modifier = Modifier,
                                                width = TrackActionWidth,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // 这里必须用 Spacer 而不是 Box 的 padding：双栏时 Row 的高度由
                    // 海报（300dp）决定，文字列上的 bottom padding 会被吃掉。
                    Spacer(Modifier.height(32.dp))

                    // 图下方：媒体信息和链接。它们也压在图的下半部，滚过图之后才落在底色上。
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
                                    trailing = if (selectedSeasonId != null) {
                                        "${seasons.size} 季 · ${episodes.size} 集"
                                    } else {
                                        "${episodes.size} 集"
                                    },
                                    modifier = Modifier.padding(top = 18.dp),
                                )

                                // 集数够多才分段：照桌面端按季动态切 3–10 段，
                                // 按钮自动换行（段数再多也能点回前面的段）。
                                val ranges = buildEpisodeRanges(episodes)
                                if (ranges.isNotEmpty()) {
                                    val activeRange = ranges.firstOrNull {
                                        selectedRangeFrom > 0 && it.from == selectedRangeFrom
                                    } ?: ranges.firstOrNull {
                                        // 高亮段跟着选中集走（item 177）；选中集没解析出来再退续播集。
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
                                            // 高亮跟选中集走（item 177）：单击选中，双击才播放。
                                            active = ep.id == selectedEpisodeId,
                                            onClick = {
                                                val now = SystemClock.uptimeMillis()
                                                if (isEpisodeDoubleTap(lastTapEpisodeId, lastTapAt, ep.id, now)) {
                                                    // 双击：播放该集（第一击已把它选中）。
                                                    // 清掉点击记录，第三击不会再被误判成一次双击。
                                                    lastTapEpisodeId = null
                                                    lastTapAt = 0L
                                                    onPlay(ep.id, selectedSeasonId ?: effectiveId)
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
                                        .horizontalScroll(rememberScrollState())
                                        .height(IntrinsicSize.Max),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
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
                                // 时长口径同 meta 行：优先选中集的实际时长（item 177）。
                                val info = infoCards(d, selectedEpisode?.runtimeSeconds)
                                if (info.isNotEmpty()) {
                                    SectionTitle("媒体信息", modifier = Modifier.padding(top = 24.dp))
                                    Row(
                                        modifier = Modifier
                                            .padding(top = 10.dp)
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .height(IntrinsicSize.Max),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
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
                                    modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    DvGlyph(glyph = DvGlyph.Folder, tint = p.faint, sizeDp = 13)
                                    Text(
                                        location,
                                        fontSize = DvType.Micro.fontSize,
                                        lineHeight = 17.sp,
                                        color = p.muted,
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

/** 白色胶囊播放键：模糊背景上最亮的那一层。 */
@Composable
private fun PlayPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // 强调色渐变胶囊：顶部提亮、底部压深，再加一圈白色细描边。纯白 / 纯黑
    // 的实心胶囊在深色页面上像贴纸，渐变 + 描边才有「灯从上面打下来」的立体感。
    val p = DvTheme.palette
    val pillShape = RoundedCornerShape(percent = 50)
    val fill = Brush.verticalGradient(
        listOf(
            lerp(p.accent, Color.White, 0.18f),
            p.accent,
            lerp(p.accent, Color.Black, 0.20f),
        ),
    )
    // 宽度写死：续播文案长短（第几集 / 时间）不再让按钮忽大忽小。
    Row(
        modifier = modifier
            .width(208.dp)
            .height(50.dp)
            .clip(pillShape)
            .background(fill)
            .border(1.dp, Color.White.copy(alpha = 0.20f), pillShape)
            .clickableNoRipple(onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(glyph = DvGlyph.Play, tint = p.onAccent, sizeDp = 17)
        Text(
            text,
            color = p.onAccent,
            fontSize = DvType.SectionTitle.fontSize,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 7.dp),
        )
    }
}

/**
 * 音轨 / 字幕按钮（带轨名，item 223）的列宽。
 *
 * 「音轨：国语音轨」这类 7 字名在 Micro（11.5sp）下约 82dp；操作行最坏
 * 情况四个按钮同排：62+62+82+82+10×3 = 318dp，360dp 屏扣掉左右 20dp
 * 边距（320dp）还放得下。再宽就得挤掉收藏 / 已看了。
 */
private val TrackActionWidth = 82.dp

/** 圆形底 + 图标 + 小字：操作行里每个按钮各自带一个圆，不共用一条底色。
 *
 *  [width] 默认 62dp；音轨 / 字幕要带当前轨名（item 223），用更宽的
 *  [TrackActionWidth]。
 */
@Composable
private fun RoundAction(
    glyph: DvGlyph,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    width: Dp = 62.dp,
) {
    val p = DvTheme.palette
    Column(
        modifier = modifier.width(width).clickableNoRipple(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(percent = 50))
                .background(
                    when {
                        active -> p.accent.copy(alpha = 0.26f)
                        onLightPage() -> p.glassPill
                        else -> p.surface.copy(alpha = if (p.isDark) 0.44f else 0.52f)
                    },
                )
                .border(
                    1.dp,
                    if (onLightPage()) Color.Black.copy(alpha = 0.08f)
                    else Color.White.copy(alpha = 0.16f),
                    RoundedCornerShape(percent = 50),
                ),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(
                glyph = glyph,
                // 这几个按钮压在照片上，不能用调色板里的灰（浅色主题下几乎看不见），
                // 统一走白色 alpha，和 GlassAction 一致。
                tint = if (active) p.accent else if (onLightPage()) p.text else DvOnImage.Icon,
                sizeDp = 22,
                strokeWidth = if (active) 0.085f else 0.07f,
            )
        }
        Text(
            label,
            color = if (active) p.accent else photoSubText(),
            fontSize = DvType.Micro.fontSize,
            maxLines = 1,
            // 带轨名的按钮（item 223）名字可能超宽：省略号收尾，别硬切。
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** 圆形玻璃按钮 + 小字，参考图里收藏 / 已观看的样子。 */
@Composable
private fun GlassAction(
    glyph: DvGlyph,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    Column(
        modifier = modifier.width(62.dp).clickableNoRipple(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(percent = 50))
                .background(
                    if (active) p.accent.copy(alpha = 0.26f)
                    else Color.White.copy(alpha = if (p.isDark) 0.14f else 0.44f),
                )
                .border(
                    1.dp,
                    Color.White.copy(alpha = 0.22f),
                    RoundedCornerShape(percent = 50),
                ),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(
                glyph = glyph,
                tint = if (active) p.accent else DvOnImage.Icon,
                sizeDp = 21,
                strokeWidth = if (active) 0.085f else 0.07f,
            )
        }
        Text(
            label,
            color = if (active) p.accent else DvOnImage.Secondary,
            fontSize = DvType.Micro.fontSize,
            modifier = Modifier.padding(top = 7.dp),
        )
    }
}

/** 选集卡：16:9 缩略图 + 第 N 集 + 标题 + 进度。 */
@Composable
private fun EpisodeCard(ep: MediaItem, active: Boolean = false, onClick: () -> Unit) {
    val p = DvTheme.palette
    val number = ep.episodeNumber?.takeIf { it > 0 }
    val shape = RoundedCornerShape(DvSpace.PosterRadius)
    val interaction = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(176.dp)
            .clip(RoundedCornerShape(DvSpace.PosterRadius))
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
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
            if (isItemWatched(ep)) {
                // 「已看」角标：与库列表 PosterCard、播放器选集同一形态（口径 b，三端视觉一致）。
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
            color = if (active) p.accentInk else p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** 演员卡：竖版头像 + 名字 + 角色。 */
@Composable
private fun CastCard(person: Person) {
    val p = DvTheme.palette
    Column(modifier = Modifier.width(88.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(9.dp)),
        ) {
            if (person.imagePath != null) {
                RemoteImage(person.imagePath, Modifier.fillMaxSize())
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(p.surface),
                    contentAlignment = Alignment.Center,
                ) {
                    DvGlyph(glyph = DvGlyph.Star, tint = p.faint, sizeDp = 22)
                }
            }
        }
        Text(
            person.name,
            fontSize = DvType.Caption.fontSize,
            color = p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        val role = person.role ?: person.job
        if (!role.isNullOrBlank()) {
            Text(
                role,
                fontSize = DvType.Micro.fontSize,
                color = p.muted.copy(alpha = 0.85f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 1.dp),
            )
        }
    }
}

/** 主按钮强调色底，其余半透明玻璃胶囊 —— 和 macOS 的 Primary/SecondaryButtonStyle 一致。 */
@Composable
private fun ActionPill(
    glyph: DvGlyph,
    label: String,
    primary: Boolean = false,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    val background = when {
        primary -> p.accent
        active -> p.accent.copy(alpha = 0.26f)
        else -> p.surface.copy(alpha = 0.55f)
    }
    val content = when {
        primary -> p.onAccent
        active -> p.accent
        else -> DvOnImage.Primary
    }
    Row(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(background)
            .border(
                width = 1.dp,
                color = when {
                    primary -> Color.Transparent
                    p.isDark -> Color.White.copy(alpha = 0.10f)
                    else -> Color.Black.copy(alpha = 0.08f)
                },
                shape = RoundedCornerShape(10.dp),
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(glyph = glyph, tint = content, sizeDp = 14)
        Text(
            label,
            color = content,
            fontSize = DvType.CardTitle.fontSize,
            fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(start = 7.dp),
        )
    }
}

/** 图上的一行小标签：white 0.18 底。 */
@Composable
private fun Chip(text: String) {
    val p = DvTheme.palette
    val onImage = LocalDvWindow.current.medium
    val shape = RoundedCornerShape(5.dp)
    Text(
        text = text,
        // 规格全是拉丁（720p / SDR / 1080×1920）；「26 集」的汉字会自然回落系统字体。
        fontSize = DvType.Caption.fontSize,
        color = if (onImage) DvOnImage.Primary else p.subtle,
        modifier = Modifier
            .clip(shape)
            // 落在板子上时用「一档浅底 + 1dp 发丝边」：深色下原来的白 0.22
            // 是一块实心灰，和纯黑背景拼在一起很硬。
            .background(
                when {
                    onImage -> Color.White.copy(alpha = 0.18f)
                    p.isDark -> Color.White.copy(alpha = 0.06f)
                    else -> p.surface
                },
            )
            .then(
                if (onImage) {
                    Modifier
                } else {
                    Modifier.border(
                        1.dp,
                        if (p.isDark) Color.White.copy(alpha = 0.10f)
                        else Color.Black.copy(alpha = 0.06f),
                        shape,
                    )
                },
            )
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/**
 * 正文颜色：平板双栏时文字压在图上（恒白）；手机上文字落在图的下面、
 * 页面底色上——浅色主题用正文色，深色主题仍然是白字。
 */
@Composable
private fun photoText(): Color =
    if (LocalDvWindow.current.medium) DvOnImage.Primary else DvTheme.palette.text

@Composable
private fun photoSubText(): Color =
    if (LocalDvWindow.current.medium) DvOnImage.Secondary else DvTheme.palette.muted

/** 手机上浅色主题：文字在浅色底上，胶囊/圆底要换成白玻璃。 */
@Composable
private fun onLightPage(): Boolean =
    !LocalDvWindow.current.medium && !DvTheme.palette.isDark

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
            color = p.text,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Text(
                trailing,
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier
                    .clip(RoundedCornerShape(99.dp))
                    .background(
                        if (p.isDark) Color.White.copy(alpha = 0.07f)
                        else Color.Black.copy(alpha = 0.045f),
                    )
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
            .clip(RoundedCornerShape(14.dp))
            // 照 macOS 的 MediaInfoCard：详情页整页是模糊大图，卡片用半透明，
            // 让底下的画面透一点出来；实心 surfaceAlt 会变成一块死黑的板子，
            // 和暖色调的背景也接不上。深色下 0.80 是「能看出底下有画面、但不再透字」
            // 的厚度；浅色主题下卡是白的，给到 0.92 才是真的白玻璃。
            .background(
                if (p.isDark) p.surface.copy(alpha = 0.80f)
                else Color.White.copy(alpha = 0.92f),
            )
            .border(
                1.dp,
                if (p.isDark) Color.White.copy(alpha = 0.07f) else Color.Black.copy(alpha = 0.06f),
                RoundedCornerShape(14.dp),
            )
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (glyph != null) {
                DvGlyph(glyph = glyph, tint = p.faint, sizeDp = 13)
                Spacer(Modifier.width(6.dp))
            }
            Text(
                title,
                fontSize = DvType.CardTitle.fontSize,
                color = p.subtle,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        rows.forEach { (key, value) ->
            Row(modifier = Modifier.padding(top = 5.dp)) {
                Text(key, fontSize = DvType.Micro.fontSize, color = p.faint, modifier = Modifier.width(58.dp))
                Text(
                    value,
                    fontSize = DvType.Micro.fontSize,
                    color = p.subtle,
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
            .background(
                if (p.isDark) p.surface.copy(alpha = 0.80f)
                else Color.White.copy(alpha = 0.92f),
            )
            .border(
                1.dp,
                if (p.isDark) Color.White.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.06f),
                RoundedCornerShape(percent = 50),
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(glyph = DvGlyph.Link, tint = p.muted, sizeDp = 13)
        Text(label, fontSize = DvType.CardTitle.fontSize, color = p.text, modifier = Modifier.padding(start = 7.dp))
    }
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
 * 音轨 / 字幕选择弹窗：底部弹出（item 217），一行一个，当前选中的打勾。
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

private fun chipsOf(d: MediaDetail): List<String> {
    val kind = when (d.kind.lowercase()) {
        "movie" -> "电影"
        "series", "tv" -> "剧集"
        "season" -> "季"
        "episode" -> "剧集"
        else -> "视频"
    }
    return listOfNotNull(
        kind,
        d.resolution?.takeIf { it.isNotBlank() },
        d.audioType?.takeIf { it.isNotBlank() },
        d.colorRange?.takeIf { it.isNotBlank() },
        (d.localEpisodeCount ?: d.episodeCount)?.takeIf { it > 0 }?.let { "$it 集" },
    )
}

/**
 * 兜底信息卡：源没给轨道表（Plex / 本地 / 老版本服务器）时用详情里的摘要字段。
 *
 * [episodeRuntimeSeconds] 是选中集的实际时长（item 177）：有就按它显示「时长」，
 * 没有再退系列级的 `d.runtimeSeconds`。
 */
private fun infoCards(
    d: MediaDetail,
    episodeRuntimeSeconds: Long?,
): List<Pair<String, List<Pair<String, String>>>> {
    val cards = mutableListOf<Pair<String, List<Pair<String, String>>>>()

    val video = listOfNotNull(
        d.resolution?.takeIf { it.isNotBlank() }?.let { "分辨率" to it },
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
 * 详情页的「选中集」解析（item 177：单击选中、双击播放，媒体信息跟随选中集）。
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

/** 双击窗口（毫秒）：和系统双击超时的量级一致。 */
internal const val EpisodeDoubleTapWindowMillis = 300L

/**
 * 单击选中 / 双击播放的判定（item 177）：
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
    val p = DvTheme.palette
    val shape = RoundedCornerShape(percent = 50)
    Text(
        text = label,
        fontSize = DvType.Caption.fontSize,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        // 选集总落在图的下沿之后（页面底色上），跟着正文色走：
        // 深色主题白字，浅色主题深色字。
        color = if (active) p.text else p.muted,
        modifier = Modifier
            .clip(shape)
            .background(
                when {
                    !LocalDvWindow.current.medium -> {
                        // 手机：压在图外时是白胶囊，压在图上时仍是白色半透。
                        if (onLightPage()) Color.White.copy(alpha = if (active) 0.92f else 0.55f)
                        else Color.White.copy(alpha = if (active) 0.26f else 0.12f)
                    }
                    else -> Color.White.copy(alpha = if (active) 0.26f else 0.12f)
                },
            )
            .border(
                1.dp,
                if (onLightPage()) {
                    Color.Black.copy(alpha = if (active) 0.10f else 0.06f)
                } else {
                    Color.White.copy(alpha = if (active) 0.32f else 0.14f)
                },
                shape,
            )
            .clickableNoRipple(onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}
