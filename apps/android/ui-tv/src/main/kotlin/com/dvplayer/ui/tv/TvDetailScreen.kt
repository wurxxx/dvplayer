package com.dvplayer.ui.tv

import com.dvplayer.core.readableResolution
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.draw.clip

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.core.ItemSource
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToasts
import com.dvplayer.design.genreLabel
import com.dvplayer.data.episodeSectionTrailing
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.data.trakt.ResumeMerge
import com.dvplayer.data.trakt.TraktClient
import com.dvplayer.data.trakt.TraktPanelState
import com.dvplayer.data.trakt.crossEpisodeProgress
import com.dvplayer.data.trakt.isTraktSeriesKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * TV 详情页：整屏剧照铺底 + 左海报右文字 + 播放按钮，海报下方按数据追加
 * 播放源行与演职人员行。
 *
 * 信息区层级对齐手机详情页 hero 文案区：类型徽标 / 标题 / 英文
 * 原名 / meta / 评分胶囊 + 类型透明标签 / 简介 / 播放按钮；缺数据的行
 * 不渲染。底部压暗的终点色吃氛围主色（取色同手机详情页氛围 wash 机制，
 * 见 [rememberAmbientTint]），无图回退纯黑。播放按钮保留、数据一到焦点
 * 默认落播放按钮的约定不变。
 *
 * 路由约定（docs/M2-ANDROID.md §10）：首页只有「继续观看」行直接进播放，
 * 其余媒体（最近添加卡片、Hero 轮播）都先落这里。取数照手机侧同一条
 * [com.dvplayer.data.DvRepository.detail] 管线；播放按钮把 playItemId
 * （剧集里是续播的那一集）交给播放页，续播点由播放页自己取。
 *
 * 动作行三钮（手机详情页同语义）：播放 / 收藏 / 标记已看。收藏与标记已看
 * 都是玻璃胶囊两态——收藏走 [com.dvplayer.data.DvRepository.setFavorite]，
 * 标记已看走 [com.dvplayer.data.DvRepository.setWatched]（同一数据层，
 * 服务端与本地记录都落核心）；均乐观更新、失败回滚并提示。已看态以强调色
 * 图标 + 文字 + 更亮底区分未看态。
 *
 * 播放源行（手机详情页「资源」分栏同数据源 [com.dvplayer.data.DvRepository.itemSources]）：
 * 列出同一部片在各源的条目，单源也显示一行、单集 / 单季核心回空不渲染；
 * 每个源一枚可聚焦源卡，←→ 在源间移焦换源、OK 用该源条目起播，焦点环即
 * 当前选中指示，打开条目所属源另带「当前」标。源行与 hero / 版本行同属
 * 滚动内容，随内容一起滚。
 *
 * 滚动 / 焦点约定：整页（hero、版本行、播放源行、演职人员行）随焦点整体
 * 滚动；verticalScroll 对焦点只做最小滚入视图，焦点下移再回到顶部控制行
 * 时 hero 顶部会保持截半、而顶部之上没有可聚焦锚点，故焦点落到顶部控制行
 * （播放 / 收藏 / 标记已看）时主动复位回顶（同首页 Hero 动作钮口径），
 * 回顶即 hero 完整显示、方向键上可回到最顶。
 *
 * 演职人员行（手机详情页同数据源 [com.dvplayer.data.DvRepository.people]）：
 * 头像 + 名字 + 角色横排，OK 取该演职人员的作品列表
 * （[com.dvplayer.data.DvRepository.personWorks]）进 [TvPersonWorksOverlay]；
 * 作品为空提示不进页。作品列表里 OK 某部作品交 [onOpenDetail] 开它的详情。
 * 弹层开着时 BACK 先收弹层，再按详情页默认行为退出。
 */
/** 隐私会话内打开 TV 详情时由宿主经 Intent extra 传入的会话源 id。 */
const val TV_DETAIL_PRIVATE_SESSION_EXTRA = "private_session_source"

@Composable
fun TvDetailScreen(
    itemId: String,
    /**
     * 起播回调。第二个参数 = 跨源 / Trakt 续播合并意见（秒）：null = 没有意见
     * （播放器按自己的续播点起），0 = 别处已看完、从头播，>0 = 起播候选秒。
     */
    onPlay: (String, Long?) -> Unit,
    /** 演职人员作品列表选中某部作品的落点：打开该作品的详情。 */
    onOpenDetail: (String) -> Unit,
    /** 内存隐私会话源 id：非空且与条目源前缀一致时放行本源版本行；默认 null 全量排除隐私版本。 */
    privateSessionSourceId: String? = null,
) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    // 收藏 / 标记已看切换要发仓库请求、失败要应用内通知；演职人员作品异步取。
    val scope = rememberCoroutineScope()
    // 播放页关闭且最后一次进度上报落地后 +1：重取详情 / 选集 / 播放源，
    // 播放按钮上的续播时间与各集进度条、源卡百分比才会跟上刚看的进度。
    val playbackRevision by PlaybackEvents.revision.collectAsState()
    var detail by remember(itemId) { mutableStateOf<MediaDetail?>(null) }
    var loading by remember(itemId) { mutableStateOf(true) }
    var failed by remember(itemId) { mutableStateOf(false) }
    // 收藏态：初始值跟着详情里的 isFavorite 走（同手机侧）。
    var favorite by remember(itemId) { mutableStateOf(false) }
    // 已看态：初始值跟着详情里的 isWatched 走（同手机侧标记已看钮）。
    var watched by remember(itemId) { mutableStateOf(false) }
    // 播放源：手机详情页「资源」分栏同一条 itemSources 链路；不挡首屏，
    // 空（单集 / 单季 / hub 未加载）就不渲染该行。
    var sources by remember(itemId) { mutableStateOf<List<ItemSource>>(emptyList()) }
    var currentOnly by remember(itemId) { mutableStateOf(false) }
    var pickedVersionId by remember(itemId) { mutableStateOf<String?>(null) }
    var versionTick by remember(itemId) { mutableStateOf(0) }
    var showVersionSheet by remember(itemId) { mutableStateOf(false) }
    var showVersionPrefs by remember(itemId) { mutableStateOf(false) }
    var playAfterVersionPick by remember(itemId) { mutableStateOf(false) }
    // 版本弹层关闭后把焦点还给打开它的按钮：弹层是页面内覆盖层而非独立
    // Dialog 窗口，聚焦节点被移除后 Compose 会把焦点丢回页面首个可聚焦项
    // （季切换胶囊），必须显式记住触发按钮并在弹层退出后重新聚焦。
    var pendingVersionFocus by remember(itemId) { mutableStateOf<FocusRequester?>(null) }
    val versionListFocus = remember(itemId) { FocusRequester() }
    val versionPrefsFocus = remember(itemId) { FocusRequester() }
    val playButtonFocus = remember(itemId) { FocusRequester() }
    // 选集卡按 ep.id 取 FocusRequester：选集起播弹出「每次询问」版本弹层时，
    // 关闭后把焦点还给刚操作的选集卡（不是页面首个可聚焦项）。
    val episodeFocus = remember(itemId) { mutableMapOf<String, FocusRequester>() }
    fun episodeFocusFor(id: String): FocusRequester = episodeFocus.getOrPut(id) { FocusRequester() }
    LaunchedEffect(showVersionSheet, showVersionPrefs) {
        if (!showVersionSheet && !showVersionPrefs) {
            pendingVersionFocus?.let { target ->
                pendingVersionFocus = null
                // 等弹层节点从焦点树真正移除后再落焦，否则同步 requestFocus
                // 会被随后到达的焦点清理覆盖掉。
                androidx.compose.runtime.withFrameNanos { }
                runCatching { target.requestFocus() }
            }
        }
    }
    // 演职人员：源不支持时回空表，不渲染该行（同手机侧）。
    var people by remember(itemId) { mutableStateOf<List<Person>>(emptyList()) }
    // 演职人员作品弹层：选中的人 + 取回的作品；worksLoading 防重复进入。
    var worksPerson by remember { mutableStateOf<Person?>(null) }
    var works by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var worksLoading by remember { mutableStateOf(false) }
    // 剧集列表（选集 / 季切换），口径同手机详情页：季 / 单集入口先上溯到
    // 整部剧，再列季、拿选中那一季的集；空（电影 / 单集 / 源不支持）不渲染。
    var episodes by remember(itemId) { mutableStateOf<List<MediaItem>>(emptyList()) }
    var seasons by remember(itemId) { mutableStateOf<List<MediaItem>>(emptyList()) }
    var selectedSeasonId by remember(itemId) { mutableStateOf<String?>(null) }
    // 上溯时记下入口那一季，整部剧加载出来后默认选中它。
    var pendingSeasonId by remember(itemId) { mutableStateOf<String?>(null) }
    // 上溯后的 id：从季 / 单集进来时收藏、播放、资源都按整部剧走。
    var resolvedId by remember(itemId) { mutableStateOf<String?>(null) }
    // 用户点季切换时 +1：取数 effect 重跑，集按当前季重取。
    var seasonTick by remember(itemId) { mutableStateOf(0) }
    // 续播集的 id：首屏选集行自动定位到看到一半的那一集用。
    var resumeEpisodeId by remember(itemId) { mutableStateOf<String?>(null) }
    // 电影自己的续播点（秒）：跨源 / Trakt 续播合并裁决的 own 值（loadDetailEpisodes 带出）。
    var ownResumeSeconds by remember(itemId) { mutableStateOf<Long?>(null) }
    // Trakt 整片进度（0–1，仅电影）：续播合并用；没登录 / 没匹配到保持 null。
    var traktProgress by remember(itemId) { mutableStateOf<Double?>(null) }
    // 跨源同集进度的最大值（0–1，仅剧集）：续播合并用；非续播集 / 单源 /
    // 没找到保持 null（Trakt 不参与剧集合并）。
    var crossEpisodeBest by remember(itemId) { mutableStateOf<Double?>(null) }
    // Trakt 面板（评分 / 待看 / 收藏）弹层是否打开。
    var showTraktPanel by remember(itemId) { mutableStateOf(false) }
    // 播放记录快照：播放按钮的续播时间（detailPlayMeta）取它。
    var playRecords by remember(itemId) { mutableStateOf<List<PlayRecord>>(emptyList()) }
    // 选中集：高亮 / 播放按钮 / 播放源 / 版本解析都跟它走；初始 = 续播集。
    var selectedEpisodeId by remember(itemId) { mutableStateOf<String?>(null) }
    var didAutoJumpEpisode by remember(itemId) { mutableStateOf(false) }
    // 选集行滚动状态：进页定位到续播集、换季回零用（同手机侧）。
    val episodeListState = rememberLazyListState()
    LaunchedEffect(itemId, seasonTick, playbackRevision) {
        loading = true
        failed = false
        runCatchingNoCancellation {
            // 要按上溯后的剧 id 重取：换季时不能退回入口那一季的单季详情。
            var d = repo.detail(resolvedId ?: itemId)
            // 季 / 单集上溯到整部剧：继续观看的记录只带季 id，不上溯就只有一季。
            if (resolvedId == null) {
                resolveSeries(repo, d, itemId)?.let { (seriesId, seasonId) ->
                    resolvedId = seriesId
                    if (pendingSeasonId == null) pendingSeasonId = seasonId
                    d = repo.detail(seriesId)
                }
            }
            d
        }.onSuccess { d ->
            detail = d
            favorite = d.isFavorite == true
            watched = d.isWatched == true
            loading = false
            val lists = loadDetailEpisodes(
                repo = repo,
                detail = d,
                entryId = itemId,
                seasons = seasons,
                selectedSeasonId = selectedSeasonId,
                pendingSeasonId = pendingSeasonId,
                keptSelectionId = selectedEpisodeId,
            )
            seasons = lists.seasons
            selectedSeasonId = lists.selectedSeasonId
            pendingSeasonId = null
            // 多季重取（换季）后选集行重新允许自动定位到续播集。
            if (lists.seasons.isNotEmpty()) didAutoJumpEpisode = false
            episodes = lists.episodes
            resumeEpisodeId = lists.resumeEpisodeId
            selectedEpisodeId = lists.selectedEpisodeId
            ownResumeSeconds = lists.ownResumeSeconds
            playRecords = lists.records
        }.onFailure {
            failed = true
            loading = false
        }
    }
    // 一进详情就定位到看到一半的那一集（照手机侧 / macOS 的
    // autoJumpToResumeIfNeeded）。只在第一次生效，换季后重取会重置。
    LaunchedEffect(itemId, episodes, resumeEpisodeId) {
        if (didAutoJumpEpisode || resumeEpisodeId == null) return@LaunchedEffect
        val index = episodes.indexOfFirst { it.id == resumeEpisodeId }
        if (index < 0) return@LaunchedEffect
        didAutoJumpEpisode = true
        // 用 scrollToItem 而不是 animate：打开页面时不应该看到选集行自己滑一下。
        episodeListState.scrollToItem(index)
    }
    // 播放源独立异步取，但不能「取一次就完」：建连是流式异步的，core 的
    // 跨源搜索会跳过还没连上的源，取得太早会回空（hub 没建好）或部分
    // （缺源），一次取到就定格。先确保建连、等连接结果全部落定再取；
    // 仍空再退避重试两轮（瞬态失败）。等落定设超时兜底，不吊死在坏源上。
    var connectionsReady by remember(itemId) { mutableStateOf(false) }
    LaunchedEffect(itemId) {
        if (!repo.ready && !repo.connecting) repo.connect()
        withTimeoutOrNull(10_000) {
            snapshotFlow {
                !repo.connecting && repo.connections.keys.containsAll(repo.normalConfigs.map { it.id })
            }.filter { it }.first()
        }
        connectionsReady = true
    }
    // 版本归属的条目：电影是它自己，剧集是当前选中的那一集（有则），
    // 同手机侧 versionTargetId 口径。
    val versionTargetId = selectedEpisodeId ?: detail?.playItemId ?: itemId
    // 版本作用域：剧集按季 + 集分开记（VersionPrefs.scope 的约定，同手机侧
    // versionScopeFor）；集不在列表里（未加载）退选中季的季号，无季（电影）
    // 则不带季集号。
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
    LaunchedEffect(
        versionTargetId,
        currentOnly,
        detail?.kind,
        detail?.tmdbId,
        versionTick,
        connectionsReady,
        playbackRevision,
    ) {
        if (!connectionsReady || versionTargetId.isBlank()) return@LaunchedEffect
        val rows = runCatchingNoCancellation {
            repo.detailVersions(versionTargetId, currentOnly, privateSessionSourceId)
        }.getOrDefault(emptyList())
        // 剧集在部分源（如飞牛）上 item_sources 找不到集坐标会回空；退到
        // current_versions 至少保留当前源这一行（core 对电影 / 单集保证有
        // 自身行），再不行才退剧级 itemSources。否则整条「播放源」区消失，
        // 用户看不到当前片来自哪个库、也没法从源卡起播。
        val resolved = if (rows.isNotEmpty()) {
            rows
        } else {
            val current = runCatchingNoCancellation {
                repo.detailVersions(versionTargetId, true, privateSessionSourceId)
            }.getOrDefault(emptyList())
            current.ifEmpty {
                if (currentOnly) {
                    emptyList()
                } else {
                    runCatching {
                        repo.itemSources(resolvedId ?: itemId, privateSessionSourceId)
                    }.getOrDefault(emptyList())
                }
            }
        }
        sources = resolved
        if (resolved.isNotEmpty()) {
            val picked = pickedVersionId?.let { id ->
                resolved.firstOrNull { it.itemId == id && it.available }
            }
            val pick = repo.versionPrefs.resolve(
                rows = resolved,
                scope = versionScopeFor(versionTargetId),
                currentItemId = versionTargetId,
                resumeItemId = detail?.playItemId?.takeIf { it == versionTargetId },
                explicitPick = picked,
            )
            pickedVersionId = pick.row
                .takeIf { it.available && it.itemId != versionTargetId }
                ?.itemId
        }
    }
    // 演职人员跟详情走（详情 id 才是路由键），独立异步取。
    val detailId = detail?.id
    LaunchedEffect(detailId) {
        people = if (detailId == null) {
            emptyList()
        } else {
            repo.people(detailId)
        }
    }

    // —— 跨源 / Trakt 续播合并（仅电影，桌面 ApplyMergedResume 同语义）——

    /** 这页详情是不是电影（单片）：合并只管电影；剧集跨源同集合并不做。 */
    fun isMovieDetail(): Boolean {
        val kind = detail?.kind?.lowercase() ?: return false
        return kind == "movie" || kind == "video"
    }

    /**
     * 电影续播合并意见：null = 没有意见（非电影 / 有选集 / 没有任何跨源或
     * Trakt 进度），播放器按自己的续播点起；0 = 别处已看完，从头播；
     * >0 = 起播候选秒（播放器与自然续播点取较晚，不回退）。
     */
    fun mergedMovieStartSeconds(): Long? {
        // TV 的 selectedEpisodeId 对电影也会兜底成影片自身 id（resolveSelectedEpisode），
        // 「有选集」才是剧集的判据。
        if (episodes.isNotEmpty() || !isMovieDetail()) return null
        val d = detail ?: return null
        val duration = d.runtimeSeconds ?: 0L
        val own = ownResumeSeconds ?: 0L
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
     * own 用续播集的索引进度 × 片长（[MediaItem.progress] 是本源已看比例，
     * 播放结束重取列表后更新，与手机侧 records 口径同源）。
     */
    fun mergedEpisodeStartSeconds(): Long? {
        if (isMovieDetail() || episodes.isEmpty()) return null
        val sel = selectedEpisodeId ?: return null
        // 只对续播集合并（选中集 == 续播集），与桌面同条件。
        if (sel != resumeEpisodeId) return null
        val best = crossEpisodeBest ?: return null
        val ep = episodes.firstOrNull { it.id == sel } ?: return null
        val duration = ep.runtimeSeconds ?: detail?.runtimeSeconds ?: 0L
        val own = (ep.progress * duration).toLong()
        return ResumeMerge.resolve(
            ownSeconds = own,
            durationSeconds = duration,
            best = best,
        ).mergedStartSeconds
    }

    /** 续播合并意见统一入口：电影 = 跨源 + Trakt 整片进度，剧集 = 跨源同集。 */
    fun mergedStartSeconds(): Long? =
        mergedMovieStartSeconds() ?: mergedEpisodeStartSeconds()

    val context = LocalContext.current
    val traktClient = remember { TraktClient.shared(context) }
    var traktLoggedIn by remember {
        mutableStateOf(runCatching { traktClient.isLoggedIn() }.getOrDefault(false))
    }
    // Trakt 整片进度（仅电影）：登录后匹配条目、取 /sync/playback 进度参与合并。
    // 没登录保持 null，跨源进度仍参与合并（无账号也可测）。
    LaunchedEffect(
        resolvedId, detail?.kind, detail?.title, detail?.tmdbId, detail?.imdbId,
        traktLoggedIn,
    ) {
        if (!traktLoggedIn || !isMovieDetail()) {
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
    // 状态对象跟页面走，每次打开弹层重新 load（同手机侧 / macOS popover）：
    // 匹配走库里的 TMDB / IMDb id 优先，剧集按整部剧匹配（detail 已上溯到剧）。
    val traktPanel = remember(traktClient) { TraktPanelState(traktClient) }
    LaunchedEffect(
        showTraktPanel, resolvedId, detail?.kind, detail?.title,
        detail?.tmdbId, detail?.imdbId,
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
    // 条件不满足就清空意见，播放器按自己的续播点起。
    LaunchedEffect(
        selectedEpisodeId, resumeEpisodeId, episodes, detail?.kind,
        currentOnly, resolvedId,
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
        val currentId = resolvedId ?: itemId
        // 剧级跨源行：单源不用扫（桌面 sources.count > 1 同条件）。
        val seriesRows = runCatchingNoCancellation { repo.itemSources(currentId) }
            .getOrDefault(emptyList())
        if (seriesRows.size <= 1) {
            crossEpisodeBest = null
            return@LaunchedEffect
        }
        // 各候选源并行探测同集进度（与手机详情页同口径），别逐源串行叠 RTT。
        val best = kotlinx.coroutines.coroutineScope {
            seriesRows
                .filter { it.itemId != currentId && it.itemId != sel }
                .map { src ->
                    async {
                        crossEpisodeProgress(repo, src.itemId, season, number)
                    }
                }
                .map { it.await() }
                .filterNotNull()
                .maxOrNull()
        }
        crossEpisodeBest = best
    }

    // 作品弹层 / 版本弹层开着时 BACK 先收弹层（逐层退出），关着时不拦截、走默认退出。
    BackHandler(enabled = worksPerson != null || showVersionSheet || showVersionPrefs) {
        when {
            showVersionSheet -> {
                showVersionSheet = false
                playAfterVersionPick = false
            }
            showVersionPrefs -> showVersionPrefs = false
            else -> worksPerson = null
        }
    }

    fun openPersonWorks(person: Person) {
        if (worksLoading) return
        worksLoading = true
        scope.launch {
            val items = runCatchingNoCancellation { repo.personWorks(person.id) }
                .getOrDefault(emptyList())
            worksLoading = false
            if (items.isEmpty()) {
                // 源没给这个人的作品数据：提示不进页（桌面端作品浮层同口径）。
                DvToasts.show("没有找到 ${person.name} 的作品")
            } else {
                works = items
                worksPerson = person
            }
        }
    }

    // 选集卡 OK：选中该集并起播（TV 遥控器形态，OK 直接播，不做手机侧
    // 单击选中 / 双击播放的区分）。版本解析同播放按钮口径：这一集的版本行
    // 没加载过（播放源行是 versionTargetId 的快照）就按目标现取一次
    // （同手机侧 startPlay）；多版本又设了询问才借版本弹层，选完再播。
    fun playEpisode(ep: MediaItem) {
        selectedEpisodeId = ep.id
        scope.launch {
            val rows = if (ep.id == versionTargetId) sources else emptyList()
            val loaded = if (rows.isNotEmpty()) rows else {
                runCatchingNoCancellation {
                    repo.detailVersions(ep.id, currentOnly, privateSessionSourceId)
                }
                    .getOrDefault(emptyList())
            }
            val available = loaded.filter { it.available }
            if (available.isEmpty()) {
                // 选集起播：剧集跨源同集合并不做（遗留），不带合并意见。
                onPlay(ep.id, null)
                return@launch
            }
            val picked = pickedVersionId?.takeIf { ep.id == versionTargetId }
                ?.let { id -> available.firstOrNull { it.itemId == id } }
            val pick = repo.versionPrefs.resolve(
                rows = available,
                scope = versionScopeFor(ep.id),
                currentItemId = ep.id,
                resumeItemId = resumeEpisodeId?.takeIf { it == ep.id },
                explicitPick = picked,
            )
            if (pick.ask) {
                // 弹层里的「当前」标与弹层收起后的源行都随 versionTargetId
                // 重取自愈（上面 effect 的键带着它）。
                sources = available
                pendingVersionFocus = episodeFocusFor(ep.id)
                playAfterVersionPick = true
                showVersionSheet = true
            } else {
                onPlay(pick.row.itemId.ifBlank { ep.id }, null)
            }
        }
    }

    // 整页滚动状态：焦点回到顶部控制行时复位回顶用（见 DetailInfo 的
    // onControlsFocusChange）。verticalScroll 自身只对焦点做最小滚入视图，
    // 复位必须主动做，否则焦点下移再上移回不了顶、hero 截半。
    val scrollState = rememberScrollState()
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        val d = detail
        when {
            d == null && loading -> {
                CenterHint("正在连接媒体源…", palette.muted)
            }
            d == null -> {
                CenterHint("详情加载失败", palette.muted, hint = "按 BACK 返回")
            }
            else -> {
                // 氛围取色（同手机详情页氛围 wash 机制，见 TvAmbient）：底部压暗
                // 的终点色吃氛围主色，暗部带上影片主色；无图 / 取色失败回纯黑。
                val ambient = rememberAmbientTint(repo, d.backdropPath ?: d.posterPath)
                TvImage(
                    path = d.backdropPath ?: d.posterPath,
                    modifier = Modifier.fillMaxSize(),
                    shape = RectangleShape,
                    widthPx = 1280,
                )
                // 底部压暗 + 左侧渐晕：详情页内容信息量大，原单层线性透明→82%
                // 在亮剧照中段仍很透，标题 / 简介 / 选集都压在亮图上发虚。
                // 改成两段叠加：纵向早压暗、约 60% 屏高起收进近乎不透明的氛围
                // 暗底（下方季 / 选集 / 播放源 / 演职人员落在实底上）；左侧再叠
                // 一层横向渐晕托住左对齐的标题 / 原名 / meta，右侧仍保留剧照。
                val scrimEnd = detailScrimEnd(ambient)
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to scrimEnd.copy(alpha = 0.22f),
                                0.25f to scrimEnd.copy(alpha = 0.44f),
                                0.45f to scrimEnd.copy(alpha = 0.70f),
                                0.60f to scrimEnd.copy(alpha = 0.90f),
                                0.72f to scrimEnd.copy(alpha = 0.98f),
                                1f to scrimEnd.copy(alpha = 1f),
                            ),
                        ),
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.horizontalGradient(
                                0f to scrimEnd.copy(alpha = 0.52f),
                                0.45f to scrimEnd.copy(alpha = 0.30f),
                                0.78f to Color.Transparent,
                            ),
                        ),
                )
                // 内容可滚动：hero 随内容定高（背景剧照整屏铺底），季 / 选集 /
                // 版本行 / 播放源 / 演职人员依次往下，区块间距统一 16dp。
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 44.dp, vertical = 30.dp),
                ) {
                    // hero 高度随内容走：以前强制「视口高 - 60dp」整屏居中，
                    // 动作行下面吊一大块空档（实机审阅反馈）；背景剧照/压暗
                    // 渐变在底层 fillMaxSize，不受影响，整屏沉浸感保留。
                    Box(
                        Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row {
                            // 左海报：竖版完整露出（桌面端横幅同款约定，不裁切）。
                            TvImage(
                                path = d.posterPath ?: d.backdropPath,
                                modifier = Modifier
                                    .width(168.dp)
                                    .height(252.dp),
                                shape = RoundedCornerShape(12.dp),
                                widthPx = 480,
                            )
                            Spacer(Modifier.width(30.dp))
                            val playDefaultId = selectedEpisodeId ?: d.playItemId ?: d.id
                            val playMeta = detailPlayMeta(
                                selectedEpisode = episodes.firstOrNull { it.id == playDefaultId },
                                seasons = seasons,
                                selectedSeasonId = selectedSeasonId,
                                records = playRecords,
                                targetId = playDefaultId,
                            )
                            DetailInfo(
                                Modifier.weight(1f),
                                d,
                                playDefaultId = playDefaultId,
                                playMeta = playMeta,
                                onOpenTrakt = { showTraktPanel = true },
                                traktLoggedIn = traktLoggedIn,
                                favorite = favorite,
                                onToggleFavorite = {
                                    // 乐观更新 + 失败回滚（与手机侧详情收藏钮同管线同口径）。
                                    val next = !favorite
                                    favorite = next
                                    scope.launch {
                                        runCatchingNoCancellation { repo.setFavorite(d.id, next) }
                                            .onFailure { err ->
                                                favorite = !next
                                                DvToasts.show(err.message ?: "收藏失败")
                                            }
                                    }
                                },
                                watched = watched,
                                onToggleWatched = {
                                    // 乐观更新 + 失败回滚（与手机侧标记已看钮同管线同口径）。
                                    val next = !watched
                                    watched = next
                                    scope.launch {
                                        runCatchingNoCancellation { repo.setWatched(d.id, next) }
                                            .onSuccess {
                                                // 标记已看后源卡口径要跟上：core 的
                                                // item_sources 按 is_watched 兜底成看完，但本页
                                                // sources 是进页时的快照，不重取源卡会停在旧
                                                // 进度，和动作行按钮打架。失败就留旧列表。
                                                sources = runCatching {
                                                    repo.itemSources(itemId, privateSessionSourceId)
                                                }.getOrDefault(sources)
                                            }
                                            .onFailure { err ->
                                                watched = !next
                                                DvToasts.show(err.message ?: "操作失败")
                                            }
                                    }
                                },
                                onPlay = { defaultId ->
                                    val available = sources.filter { it.available }
                                    if (available.isEmpty()) {
                                        onPlay(defaultId, mergedStartSeconds())
                                    } else {
                                        val picked = pickedVersionId?.let { id ->
                                            available.firstOrNull { it.itemId == id }
                                        }
                                        val pick = repo.versionPrefs.resolve(
                                            rows = available,
                                            scope = versionScopeFor(versionTargetId),
                                            currentItemId = versionTargetId,
                                            resumeItemId = defaultId.takeIf { it == versionTargetId },
                                            explicitPick = picked,
                                        )
                                        if (pick.ask) {
                                            pendingVersionFocus = playButtonFocus
                                            playAfterVersionPick = true
                                            showVersionSheet = true
                                        } else {
                                            onPlay(
                                                pick.row.itemId.ifBlank { defaultId },
                                                mergedStartSeconds(),
                                            )
                                        }
                                    }
                                },
                                onControlsFocusChange = { hasFocus ->
                                    // 焦点落顶部控制行（播放 / 收藏 / 标记已看）=
                                    // 回顶路径的终点：页面复位回顶，回顶即 hero
                                    // 完整显示（同首页 Hero 动作钮 / 源胶囊口径）。
                                    if (hasFocus) scope.launch { scrollState.scrollTo(0) }
                                },
                                playFocusRequester = playButtonFocus,
                            )
                        }
                    }
                    // 季切换行（多季才有）与选集行：插在 hero 与版本控制行之间，
                    // 顺序同手机详情页（季 → 选集 → 资源 → 演职人员）。
                    if (seasons.size > 1) {
                        Spacer(Modifier.height(16.dp))
                        TvSeasonStrip(
                            seasons = seasons,
                            selectedSeasonId = selectedSeasonId,
                            onSelectSeason = { season ->
                                if (season.id != selectedSeasonId) {
                                    selectedSeasonId = season.id
                                    didAutoJumpEpisode = false
                                    // 新季没有续播集时不要停在旧季的横向偏移上。
                                    scope.launch { episodeListState.scrollToItem(0) }
                                    seasonTick++
                                }
                            },
                        )
                    }
                    if (episodes.isNotEmpty()) {
                        Spacer(Modifier.height(16.dp))
                        TvEpisodeStrip(
                            episodes = episodes,
                            // 季号与手机详情页 / 播放胶囊 S 同源（选中季的服务器
                            // seasonNumber）；派生口径钉在 :data 的纯函数里。
                            trailing = episodeSectionTrailing(seasons, selectedSeasonId, episodes.size),
                            selectedEpisodeId = selectedEpisodeId,
                            listState = episodeListState,
                            episodeFocusRequester = ::episodeFocusFor,
                            onPlayEpisode = ::playEpisode,
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TvPill(
                            text = if (currentOnly) "仅当前版本 · 开" else "仅当前版本",
                            selected = currentOnly,
                            onClick = {
                                currentOnly = !currentOnly
                                versionTick++
                            },
                        )
                        Spacer(Modifier.width(10.dp))
                        TvPill(
                            text = "版本列表",
                            selected = false,
                            modifier = Modifier.focusRequester(versionListFocus),
                            onClick = {
                                pendingVersionFocus = versionListFocus
                                playAfterVersionPick = false
                                showVersionSheet = true
                            },
                        )
                        Spacer(Modifier.width(10.dp))
                        TvPill(
                            text = "版本偏好",
                            selected = false,
                            modifier = Modifier.focusRequester(versionPrefsFocus),
                            onClick = {
                                pendingVersionFocus = versionPrefsFocus
                                showVersionPrefs = true
                            },
                        )
                    }
                    if (sources.isNotEmpty()) {
                        Spacer(Modifier.height(16.dp))
                        TvSourceStrip(
                            sources = sources,
                            currentItemId = versionTargetId,
                            onPlaySource = { src ->
                                if (src.available) {
                                    pickedVersionId = src.itemId
                                    repo.versionPrefs.remember(versionScopeFor(versionTargetId), src)
                                    versionTick++
                                    onPlay(src.itemId, mergedStartSeconds())
                                }
                            },
                        )
                    }
                    if (people.isNotEmpty()) {
                        Spacer(Modifier.height(16.dp))
                        TvCastStrip(people = people, onOpenPerson = ::openPersonWorks)
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
        if (showVersionSheet) {
            TvVersionSheet(
                rows = sources,
                currentItemId = versionTargetId,
                currentOnly = currentOnly,
                onToggleCurrentOnly = {
                    currentOnly = !currentOnly
                    versionTick++
                },
                onPick = { row ->
                    pickedVersionId = row.itemId
                    repo.versionPrefs.remember(versionScopeFor(versionTargetId), row)
                    showVersionSheet = false
                    versionTick++
                    if (playAfterVersionPick) {
                        playAfterVersionPick = false
                        onPlay(row.itemId, mergedStartSeconds())
                    }
                },
                onDismiss = {
                    showVersionSheet = false
                    playAfterVersionPick = false
                },
            )
        }
        if (showVersionPrefs) {
            TvVersionPrefsDialog(
                prefs = repo.versionPrefs,
                sourceOptions = repo.normalConfigs.map { it.id to it.name },
                onDismiss = { showVersionPrefs = false },
            )
        }
        if (showTraktPanel) {
            TvTraktDialog(
                panel = traktPanel,
                title = d?.title.orEmpty(),
                onDismiss = { showTraktPanel = false },
            )
        }
        // 演职人员作品弹层：整屏覆盖，BACK 收（上面 BackHandler）。
        worksPerson?.let { person ->
            TvPersonWorksOverlay(
                person = person,
                works = works,
                onClose = { worksPerson = null },
                onOpenItem = { id ->
                    worksPerson = null
                    onOpenDetail(id)
                },
            )
        }
    }
}

@Composable
private fun CenterHint(text: String, color: Color, hint: String? = null) {
    val palette = DvTheme.palette
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = color, fontSize = 14.sp)
        if (hint != null) {
            Spacer(Modifier.height(6.dp))
            Text(hint, color = palette.faint, fontSize = 12.sp)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DetailInfo(
    modifier: Modifier,
    d: MediaDetail,
    favorite: Boolean,
    onToggleFavorite: () -> Unit,
    watched: Boolean,
    onToggleWatched: () -> Unit,
    /** 播放按钮起播的条目：剧集是当前选中集（续播集起步），电影是 playItemId / 自身。 */
    playDefaultId: String,
    /** 播放按钮副文案（集号 · 续播时间，同手机 PlayPill meta）；null 不显示。 */
    playMeta: String? = null,
    onPlay: (String) -> Unit,
    /** 打开 Trakt 面板（评分 / 待看 / 收藏）：控制行 Trakt 钮点击。 */
    onOpenTrakt: () -> Unit,
    /** Trakt 是否已连接账号：没连接时控制行不渲染 Trakt 钮（不是点了提示）。 */
    traktLoggedIn: Boolean,
    /** 顶部控制行（播放 / 收藏 / 标记已看 / Trakt）焦点态变化：落到其上时上层复位滚动回顶。 */
    onControlsFocusChange: (Boolean) -> Unit = {},
    /** 播放按钮的 FocusRequester：版本弹层关闭后把焦点还回这里。 */
    playFocusRequester: FocusRequester? = null,
) {
    val palette = DvTheme.palette
    val fallbackPlayFocus = remember { FocusRequester() }
    val playFocus = playFocusRequester ?: fallbackPlayFocus
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    // 数据一到焦点就落播放按钮：TV 上少按一次键，BACK 仍是唯一退路。
    LaunchedEffect(d.id) { playFocus.requestFocus() }
    Column(modifier) {
        // 类型标走中性色：主色留给焦点环 / 选中 / 「当前」等交互态，
        // 元信息不抢强调（手机 / 桌面同款标签也是中性，四端口径一致）。
        Text(
            kindLabel(d.kind),
            color = palette.muted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            d.title,
            color = Color.White,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // 比较前 trim：服务端 originalTitle 常带尾空格，不 trim 会摆一行重复标题。
        val original = d.originalTitle?.takeIf { it.isNotBlank() && it.trim() != d.title.trim() }
        if (original != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                original,
                color = Color.White.copy(alpha = 0.75f),
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val meta = detailMeta(d)
        if (meta.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                meta,
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 评分 + 类型透明标签（同首页 Hero：★ 评分胶囊 + 类型 chips，换行排）；
        // 源没给评分与 genres 就整行不渲染，不留空位。
        val genres = d.genres.filter { it.isNotBlank() }
        val rating = d.rating?.takeIf { it > 0 }
        if (rating != null || genres.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (rating != null) TvRatingBadge(rating)
                genres.forEach { genre -> TvGenreChip(genreLabel(genre)) }
            }
        }
        val overview = d.overview?.takeIf { it.isNotBlank() }
        if (overview != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                overview,
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 13.5.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 播放按钮走顶栏同款玻璃胶囊语言；焦点态 2dp 主色环 + 提亮填充。
            // 初始焦点仍落播放钮（上面 playFocus 的约定不变）。
            Box(
                Modifier
                    .focusRequester(playFocus)
                    .onFocusChanged {
                        focused = it.isFocused
                        onControlsFocusChange(it.isFocused)
                    }
                    .clickable(interactionSource = interactionSource, indication = null) {
                        android.util.Log.i("DvTvPlayback", "detail onPlay=$playDefaultId")
                        onPlay(playDefaultId)
                    }
                    .tvGlassOverImage(shape, focused)
                    .tvFocusRing(focused, shape)
                    .padding(horizontal = 30.dp, vertical = 11.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("播放", color = palette.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    if (playMeta != null) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            playMeta,
                            color = palette.text.copy(alpha = 0.62f),
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.width(12.dp))
            // 收藏钮：播放钮右侧，DPAD 右移即达，不打乱原有焦点序。
            TvFavoriteButton(
                favorite = favorite,
                onClick = onToggleFavorite,
                onFocusChange = onControlsFocusChange,
            )
            Spacer(Modifier.width(12.dp))
            // 标记已看钮：收藏钮右侧（手机侧动作行同语义：标记 / 清除标记切换）。
            TvWatchedButton(
                watched = watched,
                onClick = onToggleWatched,
                onFocusChange = onControlsFocusChange,
            )
            // Trakt 钮：评分 / 待看 / 收藏（与桌面端同一入口语义；未登录
            // 不显示该钮——账号没连接时不出这个入口，登录后没匹配到不挂载）。
            // 焦点序排在最后，不打乱原有播放 / 收藏 / 已看的焦点环。
            if (traktLoggedIn) {
                Spacer(Modifier.width(12.dp))
                TvTraktButton(
                    onClick = onOpenTrakt,
                    onFocusChange = onControlsFocusChange,
                )
            }
        }
    }
}

/**
 * 收藏钮：心形两态 + 文字（与手机侧详情收藏钮同口径：未收藏「收藏」空心，
 * 已收藏「已收藏」实心提主色）；玻璃胶囊底 + 焦点环 2dp 主色，同播放钮语言。
 */
@Composable
private fun TvFavoriteButton(
    favorite: Boolean,
    onClick: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvGlassOverImage(shape, focused)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(
            if (favorite) DvGlyph.HeartFilled else DvGlyph.Heart,
            tint = if (favorite) palette.accent else palette.text,
            sizeDp = 15,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            if (favorite) "已收藏" else "收藏",
            color = palette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 标记已看钮：勾圆两态 + 文字（手机侧详情动作行同口径：未看「标记已看」，
 * 已看「已观看」）；已看态强调色图标 + 文字 + 更亮玻璃底，未看态常规色，
 * 两态一眼可分。焦点环 2dp 主色，同播放 / 收藏钮语言。
 */
@Composable
private fun TvWatchedButton(
    watched: Boolean,
    onClick: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvGlassOverImage(shape, watched || focused)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(
            DvGlyph.CheckCircle,
            tint = if (watched) palette.accent else palette.text,
            sizeDp = 15,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            detailWatchedLabel(watched),
            color = if (watched) palette.accent else palette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/** 标记已看钮文字（纯逻辑）：与手机侧动作行同口径。 */
internal fun detailWatchedLabel(watched: Boolean): String =
    if (watched) "已观看" else "标记已看"

/**
 * Trakt 钮：控制行最右（播放 / 收藏 / 已看之后），DPAD 右移即达；
 * 只在 Trakt 已连接账号时渲染（见 [DetailInfo] 的 traktLoggedIn 口径）。
 * 玻璃胶囊底 + Trakt 字形 + 文字，焦点环 2dp 主色，同其余三钮语言。
 * 点击开 Trakt 面板弹层（评分 / 待看 / 收藏，见 [TvTraktDialog]）。
 */
@Composable
private fun TvTraktButton(
    onClick: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .tvGlassOverImage(shape, focused)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 18.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(
            DvGlyph.Trakt,
            tint = palette.text,
            sizeDp = 15,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            "Trakt",
            color = palette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

/**
 * 播放源行：标题 + 源卡排。数据同手机详情页「资源」分栏
 * （itemSources：同一部片在各源的条目；单源一行、单集 / 单季回空不渲染）。
 * 源卡用 FlowRow 换行排：源多时折到下一行，一枚不落地全可见（横排 LazyRow
 * 源多时尾部裁切、一眼看不全，已废）。卡逐枚可聚焦，焦点序即阅读顺序
 * （左→右、上→下），DPAD 方向键跨行移焦自然；OK 用该源条目起播；焦点环是
 * 当前选中指示，打开条目所属源另带「当前」标。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TvSourceStrip(
    sources: List<ItemSource>,
    currentItemId: String,
    onPlaySource: (ItemSource) -> Unit,
) {
    val palette = DvTheme.palette
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "播放源",
                color = palette.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "${sources.size} 个来源",
                color = palette.faint,
                fontSize = 12.sp,
            )
        }
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val firstAvailable = sources.indexOfFirst { it.available }
            sources.forEachIndexed { index, src ->
                TvSourceCard(
                    source = src,
                    current = src.itemId == currentItemId,
                    // 推荐标同手机侧规则：列表首位可用且非当前（离线行不推荐）。
                    best = index == firstAvailable && firstAvailable >= 0 && !src.itemId.equals(currentItemId),
                    onClick = { onPlaySource(src) },
                )
            }
        }
    }
}

/**
 * 源卡：长方形圆角（全圆胶囊改矩形，圆角收敛 10dp，照设置页行 / 玻璃胶囊的
 * 矩形语言），严格两行左右布局（四端统一口径）——上行源名 + 当前 / 推荐标
 * （名左、标右，标单行不折行），下行分辨率 chip + 进度（看过 x% / 未看）
 * （分辨率左、进度右）；分辨率缺省退版本标签 chip（网盘文件名等），不再
 * 单独占一行。字段集不变、不自己发明字段（推荐 = 列表首位且非当前，同手机
 * 侧规则）。玻璃底见 [tvGlassOverImage]（剧照上提底色），焦点环 2dp 主色，
 * 当前源即使未聚焦也带「当前」标与略亮底。焦点放大用 [tvFocusScale]；
 * FlowRow 换行与焦点序在外层 [TvSourceStrip]，这里不动。
 */
@Composable
private fun TvSourceCard(
    source: ItemSource,
    current: Boolean,
    best: Boolean,
    onClick: () -> Unit,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    val active = focused || current
    val available = source.available
    Column(
        Modifier
            .tvFocusScale(focused)
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = available,
                onClick = onClick,
            )
            .tvGlassOverImage(shape, active)
            .tvFocusRing(focused, shape)
            // 定宽：行内两端摆放（名左 / 标右、分辨率左 / 进度右）要有确定
            // 宽度才拉得开，窄内容不随字缩。260dp 比旧 208dp 加宽：源名与
            // 标记、分辨率与进度两端摆放都不挤，四端视觉口径对齐桌面 250。
            .width(260.dp)
            .padding(horizontal = 18.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                source.sourceName,
                color = if (!available) palette.faint else if (active) palette.text else palette.subtle,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (current || best) {
                Spacer(Modifier.width(10.dp))
                // 当前 / 推荐标：同手机 SourceTag 形态（小圆角填充 + 文字），名右。
                // maxLines 钉死单行：源名再长也先截名、不截标，杜绝「当 / 前」竖排。
                Text(
                    if (current) "当前" else "推荐",
                    color = if (current) palette.accentInk else palette.muted,
                    fontSize = 11.sp,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(
                            if (current) palette.accentSoft else Color.White.copy(alpha = 0.12f),
                        )
                        .padding(horizontal = 6.dp, vertical = 1.5.dp),
                )
            }
        }
        Row(
            Modifier.padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 分辨率 chip：同手机 SourceCard 形态（小圆角 + 淡白底），靠左；
            // 源没给分辨率退版本标签（网盘文件名 / 离线提示），长文截断。
            val chip = readableResolution(source.resolution)
                ?: source.label?.takeIf { it.isNotBlank() }
            if (chip != null) {
                // 外层 Box 吃下进度左侧的全部剩余宽度（fill 默认 true，兄弟节点
                // 按占位宽摆放，进度才钉右）；chip 文字在槽内自然宽、左摆，
                // 超长（标签兜底）截断。weight 直接挂在文字上 + fill=false 只
                // 约束自身，不占位，进度会贴着 chip 走（实机审阅反馈）。
                Box(Modifier.weight(1f)) {
                    Text(
                        chip,
                        color = if (available) palette.subtle else palette.faint,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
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
                color = palette.faint,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
    }
}

/**
 * 剧照上的磨砂玻璃底：半透深色 + 白色薄罩 + 1dp 白色发丝描边（同首页 hero
 * 透明标签语言）。旧版垫 82% 不透明页面底色形成实心黑块，压在亮剧照上很生硬；
 * 现在底色透出、按焦点 / 选中态略提亮，白字靠深色半透层保持可读。
 */
private fun Modifier.tvGlassOverImage(
    shape: RoundedCornerShape,
    active: Boolean,
): Modifier = this
    .background(Color.Black.copy(alpha = if (active) 0.30f else 0.40f), shape)
    .background(Color.White.copy(alpha = if (active) 0.16f else 0.10f), shape)
    .border(1.dp, Color.White.copy(alpha = if (active) 0.30f else 0.20f), shape)

/** 源进度文字（纯逻辑）：同手机侧 SourceCard 口径——看过给百分比、否则未看。 */
internal fun sourceProgressLabel(progress: Double): String =
    if (progress > 0.01) "看过 ${(progress * 100).toInt()}%" else "未看"

/**
 * 演职人员行：标题 + 头像卡横排。数据同手机详情页「演职人员」分栏
 * （repo.people：源不支持时回空表不渲染）。卡片 OK 取该人的作品列表
 * 进 [TvPersonWorksOverlay]。
 */
@Composable
private fun TvCastStrip(
    people: List<Person>,
    onOpenPerson: (Person) -> Unit,
) {
    val palette = DvTheme.palette
    Column {
        Text(
            "演职人员",
            color = palette.text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(10.dp))
        // contentPadding 给焦点放大留溢出位：LazyRow 会裁掉视口外的绘制，
        // 边缘卡放大后左右 / 上下探出视口会被切角。
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        ) {
            // 同一人可能同时在演员 / 导演各来一条，只用 id 当 key 会撞，
            // 带序号（手机侧演职人员行同口径）。
            itemsIndexed(people, key = { index, person -> "$index-${person.id}" }) { _, person ->
                TvCastCard(person = person, onClick = { onOpenPerson(person) })
            }
        }
    }
}

/**
 * 演职人员卡：竖版头像（2:3）+ 名字 + 角色（手机侧 CastCard 同数据口径，
 * 角色缺省取 role 再取 job）；无头像露卡片底色。焦点放大用
 * [tvFocusScale] + 焦点环 2dp 主色（同首页行卡语言）。
 */
@Composable
private fun TvCastCard(person: Person, onClick: () -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Column(
        Modifier
            .width(88.dp)
            .tvFocusScale(focused)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = person.imagePath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 176,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            person.name,
            color = palette.subtle,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        val role = personRoleLabel(person)
        if (role != null) {
            Spacer(Modifier.height(1.dp))
            Text(
                role,
                color = palette.faint,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 演职人员卡角色文字（纯逻辑）：role 缺省取 job（手机侧 CastCard 同口径）。 */
internal fun personRoleLabel(person: Person): String? =
    person.role?.takeIf { it.isNotBlank() } ?: person.job?.takeIf { it.isNotBlank() }

/** 元信息一行：年份 · 时长 · 分辨率 · HDR · 季集 · 状态，缺哪项跳哪项；评分走独立胶囊。 */
internal fun detailMeta(d: MediaDetail): String = listOfNotNull(
    d.releaseDate?.take(4)?.takeIf { it.isNotBlank() },
    d.runtimeSeconds?.takeIf { it > 0 }?.let(::runtimeLabel),
    readableResolution(d.resolution),
    d.colorRange?.takeIf { it.isNotBlank() },
    d.seasonCount?.takeIf { it > 0 }?.let { "$it 季" },
    d.episodeCount?.takeIf { it > 0 }?.let { "$it 集" },
    d.status?.takeIf { it.isNotBlank() },
).joinToString(" · ")

internal fun runtimeLabel(seconds: Long): String = when {
    seconds < 3600 -> "${seconds / 60} 分钟"
    else -> buildString {
        append(seconds / 3600).append(" 小时")
        val minutes = (seconds % 3600) / 60
        if (minutes > 0) append(" ").append(minutes).append(" 分")
    }
}

/** kind 是核心保留字符串（Models.kt），新类型不炸：兜底原样展示。 */
internal fun kindLabel(kind: String): String = when (kind) {
    "movie" -> "电影"
    "series", "season", "episode" -> "剧集"
    "collection" -> "合集"
    "channel" -> "频道"
    "programme" -> "节目"
    "video" -> "视频"
    else -> kind
}
