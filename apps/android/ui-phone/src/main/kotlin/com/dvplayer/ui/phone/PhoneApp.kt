package com.dvplayer.ui.phone

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.dvplayer.core.CatalogNode
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvScaffold
import com.dvplayer.design.DvTab
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.AppearanceMode
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.UpdatePrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.data.download.DownloadProgressPacing
import com.dvplayer.data.download.MediaDownloadManager
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.data.runAndroidAutoSync
import com.dvplayer.ui.phone.data.SourceKindCatalog
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.data.SourceKindGroup
import com.dvplayer.ui.phone.screens.AddSourceKindDialog
import com.dvplayer.ui.phone.screens.AddSourceSheet
import com.dvplayer.ui.phone.screens.CustomSourceImportSheet
import com.dvplayer.ui.phone.screens.CustomSourceManageSheet
import com.dvplayer.ui.phone.screens.DownloadsSheet
import com.dvplayer.ui.phone.screens.SourceSwitchSheet
import com.dvplayer.ui.phone.screens.busyOf
import com.dvplayer.ui.phone.screens.CategoryScreen
import com.dvplayer.ui.phone.screens.DiscoverScreen
import com.dvplayer.ui.phone.screens.PrivateFlowController
import com.dvplayer.ui.phone.screens.PrivateSourceDialogs
import com.dvplayer.ui.phone.screens.MyMediaScreen
import com.dvplayer.ui.phone.screens.PhoneUpdateController
import com.dvplayer.ui.phone.screens.DetailScreen
import com.dvplayer.ui.phone.screens.IptvScreen
import com.dvplayer.ui.phone.screens.SearchScreen
import com.dvplayer.ui.phone.screens.SettingsScreen
import com.dvplayer.ui.phone.screens.UpdateDialog
import com.dvplayer.ui.phone.screens.UpdateUiState
import com.dvplayer.ui.phone.screens.appVersionName
import com.dvplayer.ui.phone.screens.SourceHomeScreen
import com.dvplayer.ui.phone.screens.SourceLiveScreen
import com.dvplayer.ui.phone.screens.cloud.CloudAccountHomeScreen
import com.dvplayer.ui.phone.screens.cloud.CloudFolderScreen
import com.dvplayer.ui.phone.screens.cloud.CloudLibraryScreen
import com.dvplayer.ui.phone.screens.SourceListScreen
import com.dvplayer.ui.phone.screens.WatchScreen
import com.dvplayer.ui.phone.ui.DialogFullscreen
import com.dvplayer.ui.phone.ui.LocalRepo
import com.dvplayer.ui.phone.ui.PhoneTransitions
import com.dvplayer.ui.phone.ui.rememberPageTransitionsEnabled
import com.dvplayer.ui.phone.ui.routeFadeTransform
import com.dvplayer.ui.phone.ui.routePopTransform
import com.dvplayer.ui.phone.ui.routePushTransform
import com.dvplayer.ui.phone.ui.tabSwitchTransform
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 媒体 tab 里的页面栈。 */
sealed interface PhoneRoute {
    data object Sources : PhoneRoute
    data class SourceHome(val sourceId: String) : PhoneRoute
    data class Category(val sourceId: String, val libraryId: String, val title: String) : PhoneRoute
    data class Detail(val itemId: String) : PhoneRoute
    data class MyMedia(val sourceId: String) : PhoneRoute
    /** 「我的媒体」的排序 / 改名 / 隐藏管理页。 */
    data class ManageMedia(val sourceId: String) : PhoneRoute
    /** 网盘目录浏览（115 / 夸克 catalog page）；私有会话子路由携带归属源 id。 */
    data class CloudFolder(val sourceId: String, val node: CatalogNode?, val privateSourceId: String? = null) : PhoneRoute
    /** 自建网盘媒体库海报墙 / 管理工作台；ownerSourceId 记录归属源（每次压栈必填，旧数据/测试可为空）。 */
    data class CloudLibrary(
        val libraryId: Long,
        val title: String,
        val manager: Boolean = false,
        val ownerSourceId: String? = null,
    ) : PhoneRoute
}

/** 路由是否属于指定源的库页、子页面或条目详情（用于源隐藏时清栈）。 */
internal fun routeBelongsToSource(route: PhoneRoute, sourceId: String): Boolean = when (route) {
    PhoneRoute.Sources -> false
    is PhoneRoute.SourceHome -> route.sourceId == sourceId
    is PhoneRoute.Category -> route.sourceId == sourceId
    is PhoneRoute.MyMedia -> route.sourceId == sourceId
    is PhoneRoute.ManageMedia -> route.sourceId == sourceId
    is PhoneRoute.CloudFolder -> route.sourceId == sourceId || route.privateSourceId == sourceId
    is PhoneRoute.CloudLibrary -> route.ownerSourceId == sourceId
    is PhoneRoute.Detail -> route.itemId.substringBefore(':') == sourceId
}

/**
 * 常规路由是否允许渲染：隐私源相关路由必须匹配当前内存隐私会话 id；
 * 持久指针与已挂载状态都不参与授权。
 */
internal fun canRenderRouteForSession(
    route: PhoneRoute,
    privateSessionSourceId: String?,
    isPrivateSource: (String) -> Boolean,
): Boolean = when (route) {
    PhoneRoute.Sources -> true
    is PhoneRoute.SourceHome -> !isPrivateSource(route.sourceId) || privateSessionSourceId == route.sourceId
    is PhoneRoute.Category -> !isPrivateSource(route.sourceId) || privateSessionSourceId == route.sourceId
    is PhoneRoute.MyMedia -> !isPrivateSource(route.sourceId) || privateSessionSourceId == route.sourceId
    is PhoneRoute.ManageMedia -> !isPrivateSource(route.sourceId) || privateSessionSourceId == route.sourceId
    is PhoneRoute.CloudFolder -> {
        val ownerOk = !isPrivateSource(route.sourceId) || privateSessionSourceId == route.sourceId
        val scopedOk = route.privateSourceId == null || privateSessionSourceId == route.privateSourceId
        ownerOk && scopedOk
    }
    is PhoneRoute.CloudLibrary -> {
        val owner = route.ownerSourceId
        owner == null || !isPrivateSource(owner) || privateSessionSourceId == owner
    }
    is PhoneRoute.Detail -> {
        val sid = route.itemId.substringBefore(':')
        !isPrivateSource(sid) || privateSessionSourceId == sid
    }
}

internal fun hasPrivateRootRoute(routes: List<PhoneRoute>, sessionSourceId: String): Boolean =
    routes.any { it is PhoneRoute.SourceHome && it.sourceId == sessionSourceId }

/** 持久源指针是否因指向刚设为隐私的源而需要重置。 */
internal fun shouldResetSourcePointer(
    pointerSourceId: String?,
    targetId: String,
    isPrivate: (String) -> Boolean,
): Boolean = pointerSourceId == targetId && isPrivate(targetId)

/** 持久源指针失效时回退到第一个非隐私源；无可用非隐私源返回 null。 */
internal fun normalFallbackSourceId(
    pointerSourceId: String?,
    normalConfigs: List<SourceConfig>,
): String? = pointerSourceId?.takeIf { id -> normalConfigs.any { it.id == id } }
    ?: normalConfigs.firstOrNull()?.id

/** 媒体栈内页面过渡的方向。 */
internal enum class RouteDirection {
    /** 压栈：新页从前进方向轻推入。 */
    Forward,

    /** 退栈：被退的页反向淡出。 */
    Backward,

    /** 栈顶替换（换源，深度不变）：纯淡入淡出。 */
    Replace,
}

/**
 * 媒体 tab 的页面栈，带过渡方向。
 *
 * 栈本身仍是路由列表；包一层只为在压栈 / 退栈 / 替换栈顶前先把方向记下来，
 * 换页动画据此选推入还是反向淡出。方向在栈变化前同步写入，动画启动时读到的
 * 就是最近一次栈操作的方向。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class MediaStack(initial: PhoneRoute) {
    val routes = mutableStateListOf(initial)

    var direction by mutableStateOf(RouteDirection.Replace)
        private set

    val size: Int get() = routes.size

    fun push(route: PhoneRoute) {
        // 与栈顶相同的路由不再压入：列表项连击、或从观看 / 搜索标签再进已位于
        // 栈顶的同一详情，都会把同一路由压两次。媒体栈只渲染栈顶，多出来的一层
        // 是返回键第一下按不出反应的幻影层；同 id 的两层还会共享同一份寄存的
        // 页面状态（滚动 / 选中集等），去重从源头避免这种共享。
        if (routes.last() == route) return
        direction = RouteDirection.Forward
        routes.add(route)
    }

    fun pop() {
        direction = RouteDirection.Backward
        routes.removeAt(routes.lastIndex)
    }

    fun replaceTop(route: PhoneRoute) {
        direction = RouteDirection.Replace
        routes[routes.lastIndex] = route
    }

    /** 清回只剩根 `Sources`，后续返回不会落进任何残留库页或详情页。 */
    fun resetToSources() {
        direction = RouteDirection.Replace
        routes.clear()
        routes.add(PhoneRoute.Sources)
    }

    /** 切到指定普通源首页并收口返回栈为 `[Sources, SourceHome(sourceId)]`。 */
    fun switchToSourceHome(sourceId: String) {
        direction = RouteDirection.Replace
        routes.clear()
        routes.add(PhoneRoute.Sources)
        routes.add(PhoneRoute.SourceHome(sourceId))
    }

    /** 移除栈内属于指定源的所有路由（保留根 `Sources` 与其它源路由）。 */
    fun removeSourceRoutes(sourceId: String) {
        val before = routes.toList()
        val kept = before.filterNot { it !is PhoneRoute.Sources && routeBelongsToSource(it, sourceId) }
        if (kept == before) return
        direction = RouteDirection.Replace
        routes.clear()
        routes.addAll(kept.ifEmpty { listOf(PhoneRoute.Sources) })
    }
}

/**
 * 手机端隐私会话与媒体栈的联动状态：进入 / 退出隐私会话、切 tab、系统返回与
 * 源切换器选普通源都在这里收口，界面与测试共用同一份生产逻辑。
 */
internal class PhonePrivateSession(
    val stack: MediaStack = MediaStack(PhoneRoute.Sources),
) {
    var sessionSourceId by mutableStateOf<String?>(null)

    fun enter(sourceId: String) {
        stack.switchToSourceHome(sourceId)
        sessionSourceId = sourceId
    }

    fun exit() {
        sessionSourceId = null
        stack.resetToSources()
    }

    fun onTabSelected(next: Int) {
        if (next != 0 && sessionSourceId != null) exit()
    }

    fun handleBackOnMediaTab() {
        val top = stack.routes.lastOrNull()
        if (sessionSourceId != null && top is PhoneRoute.SourceHome && top.sourceId == sessionSourceId) {
            exit()
        } else {
            stack.pop()
        }
    }

    fun handleBackOnOtherTab() {
        if (sessionSourceId != null) exit()
    }

    fun onSwitcherBackToLibrary() {
        if (sessionSourceId != null) exit() else stack.pop()
    }

    fun onNormalSourcePicked(sourceId: String, currentId: String, onMarkOpened: () -> Unit) {
        if (sessionSourceId != null) {
            onMarkOpened()
            sessionSourceId = null
            stack.switchToSourceHome(sourceId)
        } else if (sourceId != currentId) {
            onMarkOpened()
            stack.replaceTop(PhoneRoute.SourceHome(sourceId))
        }
    }

    fun onSourceMarkedPrivate(sourceId: String) {
        if (sessionSourceId == sourceId) sessionSourceId = null
        stack.removeSourceRoutes(sourceId)
    }

    fun syncWithStack(isPrivateSource: (String) -> Boolean) {
        val sid = sessionSourceId ?: return
        if (!hasPrivateRootRoute(stack.routes, sid) || !isPrivateSource(sid)) {
            sessionSourceId = null
        }
    }
}

/** 源列表 / 设置页的「添加」只加网盘与媒体服务器；直播去直播页加。 */
private val serverKindGroups = setOf(SourceKindGroup.Storage, SourceKindGroup.Media)

private fun phoneTabs(showUpdateBadge: Boolean) = listOf(
    DvTab("媒体", DvGlyph.Media),
    DvTab("直播", DvGlyph.Live),
    DvTab("观看", DvGlyph.Watch),
    DvTab("发现", DvGlyph.Star),
    DvTab("搜索", DvGlyph.Search),
    DvTab("设置", DvGlyph.Settings, badge = showUpdateBadge),
)

/**
 * 手机端入口。
 *
 * 四个 tab：媒体（源列表 → 源首页 → 分类 → 详情）/ 观看 / 搜索 / 设置。
 * 媒体 tab 内部是栈，切到别的 tab 再回来会停在原处。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
/**
 * [onPlay] 第二个参数是「这部剧」的条目 id（剧集播放时用来取同季的其他集）；
 * 电影没有父级，传 null。第三个参数 = 从头播放（忽略续播点，详情页「从头播放」钮）。
 * 第四个参数 = 已知片名（打开阶段播放器壳顶栏直接显示，不先闪空白）。
 * 第五个参数 = 跨源 / Trakt 续播合并意见（秒）：null 无意见、0 从头播、>0 起播候选。
 */
fun PhoneApp(
    onPlay: (String, String?, Boolean, String?, Long?) -> Unit = { _, _, _, _, _ -> },
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit = { _, _, _, _ -> },
    injectedRepo: DvRepository? = null,
    /** 截图 / UI 测试可关掉启动联网检查，避免后台请求拖慢用例。 */
    autoCheckUpdate: Boolean = true,
) {
    val context = LocalContext.current
    val repo = injectedRepo ?: remember { DvRepository(context) }
    // 外观偏好：设置页改、这里读，Compose 状态一变整页立刻跟着换色。
    val appearance = remember { AppearancePrefs(context) }
    // 媒体库页面的版式 / 排序 / 最近打开，和源配置分开存。
    val libraryPrefs = remember { LibraryPrefs(context) }
    // 首页媒体库的顺序 / 别名 / 隐藏，按源各一份。
    val homePrefs = remember { HomeLibraryPrefs(context) }
    val playbackPrefs = remember { PlaybackPrefs(context) }
    val subtitleStylePrefs = remember { SubtitleStylePrefs(context) }
    val danmakuPrefs = remember { DanmakuPrefs(context) }
    val discoverPrefs = remember { DiscoverPrefs(context) }
    val searchPrefs = remember { SearchPrefs(context) }
    val discoverStore = remember { DiscoverStore(context, repo) }
    val darkTheme = when (appearance.mode) {
        AppearanceMode.System -> isSystemInDarkTheme()
        AppearanceMode.Dark -> true
        AppearanceMode.Light -> false
    }
    // 播放页（另一个 Activity）取剧照要复用这个仓库的位图缓存。
    LaunchedEffect(repo) { DvRepoHolder.repo = repo }
    val scope = rememberCoroutineScope()
    // 应用内更新：状态挂在顶层，启动时后台查一次；设置页关于 / tab 红点共用。
    val appVersion = remember { appVersionName(context) }
    val updatePrefs = remember { UpdatePrefs(context) }
    val updateController = remember(appVersion, updatePrefs) {
        PhoneUpdateController(
            context = context,
            scope = scope,
            version = appVersion,
            prefs = updatePrefs,
        )
    }
    val syncLocalChange: () -> Unit = {
        scope.launch {
            runAndroidAutoSync(context, repo, playbackPrefs, subtitleStylePrefs, danmakuPrefs, homePrefs, discoverPrefs, true)
        }
    }

    LaunchedEffect(Unit) { repo.connect() }
    // 下载管理器装上仓库引用：详情页下载钮、全局进行中胶囊、下载弹层都走它。
    LaunchedEffect(repo) { MediaDownloadManager.install(repo) }
    // 下载管理弹层：详情页下载钮与全局胶囊共用这一个开关（同时只开一个）。
    var downloadsOpen by remember { mutableStateOf(false) }
    // 目录写操作后唤醒现有 WebDAV 自动同步（与源编辑 / 设置同一套 runner）。
    LaunchedEffect(repo) {
        repo.onCatalogLocalChange = { syncLocalChange() }
    }
    androidx.compose.runtime.DisposableEffect(repo) {
        onDispose { repo.onCatalogLocalChange = null }
    }
    val syncLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    var syncResumed by remember { mutableStateOf(false) }
    // 是否经历过一次 pause：区分「启动后首次 resume」（启动建连正在跑，
    // 不用补检查）与「回前台」（圆点快照可能过期，要补一轮静默健康检查）。
    var seenPause by remember { mutableStateOf(false) }
    var foregroundRevision by remember { mutableIntStateOf(0) }
    androidx.compose.runtime.DisposableEffect(syncLifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            when (event) {
                androidx.lifecycle.Lifecycle.Event.ON_RESUME -> {
                    syncResumed = true
                    if (seenPause) foregroundRevision++
                }
                androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> {
                    syncResumed = false
                    seenPause = true
                }
                else -> Unit
            }
        }
        syncLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { syncLifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // 回前台补一轮静默健康检查：源列表圆点是启动建连时的一次性快照，
    // 网络变好 / 变差后要能自动反映，不等用户手动刷新（见
    // DvRepository.silentRefresh：不占手动刷新的转圈 / 灰点语义）。
    LaunchedEffect(foregroundRevision) {
        if (foregroundRevision > 0) repo.silentRefresh()
    }
    if (autoCheckUpdate) {
        // 启动后后台查一次更新：不挡启动；查到新版时若还在前台就弹更新框，
        // 在播放页 / 后台时只记下状态，回来由设置 tab 红点承接。
        val canPromptUpdate: () -> Boolean = {
            syncLifecycleOwner.lifecycle.currentState.isAtLeast(
                androidx.lifecycle.Lifecycle.State.RESUMED,
            )
        }
        LaunchedEffect(updateController) {
            updateController.check(force = false, prompt = true, canPrompt = canPromptUpdate)
        }
        LaunchedEffect(foregroundRevision) {
            if (foregroundRevision > 0) {
                updateController.check(force = false, prompt = true, canPrompt = canPromptUpdate)
            }
        }
    }
    LaunchedEffect(syncResumed) {
        if (!syncResumed) return@LaunchedEffect
        runAndroidAutoSync(context, repo, playbackPrefs, subtitleStylePrefs, danmakuPrefs, homePrefs, discoverPrefs, true)
        while (true) {
            kotlinx.coroutines.delay(60_000)
            if (syncResumed) {
                runAndroidAutoSync(context, repo, playbackPrefs, subtitleStylePrefs, danmakuPrefs, homePrefs, discoverPrefs, false)
            }
        }
    }

    var tab by remember { mutableStateOf(0) }
    val stack = remember { MediaStack(PhoneRoute.Sources) }
    val privateSession = remember(stack) { PhonePrivateSession(stack) }
    var addingSource by remember { mutableStateOf(false) }
    // 自定义源走独立导入 / 管理面板，不进普通服务器表单。
    var customImportOpen by remember { mutableStateOf(false) }
    // 统一「添加」弹框选中的类型；新增表单不再自己切类型。
    var addingKind by remember { mutableStateOf<String?>(null) }
    var addPickerOpen by remember { mutableStateOf(false) }
    // 当前入口允许的类型分组：服务器列表 / 设置页只加网盘与媒体服务器。
    var addPickerGroups by remember {
        mutableStateOf(setOf(SourceKindGroup.Storage, SourceKindGroup.Media))
    }
    // 打开统一「添加」弹框，只展示这个入口允许的分组。
    fun openAddPicker(groups: Set<SourceKindGroup>) {
        addPickerGroups = groups
        addPickerOpen = true
    }
    // 从「添加」弹框选了直播：切到直播 tab 后由 IptvScreen 展开订阅表单。
    var iptvAddOpen by remember { mutableStateOf(false) }
    // 编辑 / 删除走同一份配置；添加和编辑共用一个弹窗（有 initial 就是编辑）。
    var editingSource by remember { mutableStateOf<SourceConfig?>(null) }
    // 从隐私管理弹层进入编辑的隐藏源 id；保存 / 取消后回到该源的管理弹层。
    var editingPrivateSourceId by remember { mutableStateOf<String?>(null) }
    var deletingSource by remember { mutableStateOf<SourceConfig?>(null) }
    // 源首页左上角「源名 ▾」弹出的切换面板。
    var switchingSource by remember { mutableStateOf(false) }
    // 观看 tab 每次切进来都重新拉：收藏 / 播放进度是别的页面改的，
    // 停留在 tab 里的状态会过期。
    var watchRevision by remember { mutableIntStateOf(0) }
    // 发现页盖着外部资料页时，顶部 inset 要让位，行为对齐媒体库详情页。
    var discoverDetailOpen by remember { mutableStateOf(false) }
    // 发现页命中的资源详情：盖在根层而不是切到媒体 tab，返回时自然留在发现页。
    var discoverResourceId by remember { mutableStateOf<String?>(null) }
    // 隐藏入口流程与内存隐私会话：只活在本进程内存，绝不写持久当前源指针。
    val privateFlow = remember { PrivateFlowController() }

    fun reopenPrivateManage(sourceId: String?) {
        if (sourceId != null && repo.isPrivateSource(sourceId)) {
            privateFlow.showManage(sourceId)
        }
    }

    fun onSourceMarkedPrivate(sourceId: String) {
        privateSession.onSourceMarkedPrivate(sourceId)
        val selection = repo.searchScopePrefs.selection
        if (shouldResetSourcePointer(selection.sourceId, sourceId, repo::isPrivateSource)) {
            repo.searchScopePrefs.clearSelection()
        }
    }

    // 持久搜索范围若意外指向隐私源则重置回非隐私默认（只作普通面回退，不授权展示）。
    LaunchedEffect(repo.privacyRevision, repo.sourcesRevision) {
        val pointer = repo.searchScopePrefs.selection.sourceId
        if (pointer != null && repo.isPrivateSource(pointer)) {
            repo.searchScopePrefs.clearSelection()
        }
    }

    // 兜底观察：隐私根路由已不在栈上（例如被动退栈或源被删）时清空内存会话 id。
    LaunchedEffect(privateSession.sessionSourceId, stack.routes.toList(), repo.privacyRecords) {
        privateSession.syncWithStack(repo::isPrivateSource)
    }

    // 键盘弹起时收起浮空 tab：它要么挡住键盘，要么浮在键盘上沿，两种都不好看。
    // 用 isImeVisible 而不是量 ime 高度——API 28 上 ime inset 拿不到高度。
    val keyboardOpen = WindowInsets.isImeVisible

    // 只有带大图的源首页 / 详情页从屏幕顶上铺下来；网盘首页没有 hero，必须
    // 继续由 DvScaffold 让出状态栏，否则「网盘」标题和右上角账号胶囊会钻进
    // 系统状态栏，下面的内容也会贴着刘海显示。
    val topRoute = stack.routes.lastOrNull()
    val heroPage = tab == 0 && when (topRoute) {
        is PhoneRoute.SourceHome -> {
            val cfg = repo.configs.firstOrNull { it.id == topRoute.sourceId }
            // 与 macOS / Windows 同口径：自定义源只要有直播库就直接进直播视图，
            // 不再要求「所有库都是直播」（央视频满足，混合源此前被漏掉）。
            val hasLive = cfg != null && SourceKindCatalog.isCustom(cfg.kind) &&
                repo.libraryOf(topRoute.sourceId).any { it.category == "live" }
            cfg?.kind != "p115" && cfg?.kind != "quark" && !hasLive
        }
        is PhoneRoute.Detail -> true
        else -> false
    }

    // 返回：源首页的页面栈先退，退到只剩根页就交给系统（退出应用）；
    // 其他 tab 一律先回媒体 tab。
    //
    // 注意系统返回手势能不能生效，取决于 MainActivity 有没有把导航条藏起来——
    // 沉浸模式（hide(navigationBars())）会让系统关闭返回手势，边缘滑动被它拿
    // 去「唤出系统栏」，应用连事件都收不到。所以那边必须保留导航条。
    BackHandler(enabled = tab == 0 && stack.size > 1) {
        privateSession.handleBackOnMediaTab()
    }
    BackHandler(enabled = tab != 0) {
        privateSession.handleBackOnOtherTab()
        tab = 0
    }

    DvTheme(darkTheme = darkTheme, accent = appearance.accentBase) {
        CompositionLocalProvider(LocalRepo provides repo) {
            SystemBarIcons(dark = DvTheme.palette.isDark)
            val hasUpdate = updateController.state is UpdateUiState.Available
            val tabs = remember(hasUpdate) { phoneTabs(hasUpdate) }
            Box(Modifier.fillMaxSize()) {
                DvScaffold(
                    tabs = tabs,
                    selectedTab = tab,
                    onTab = { next ->
                        privateSession.onTabSelected(next)
                        if (next == 2 && tab != 2) watchRevision += 1
                        tab = next
                    },
                    showTab = !keyboardOpen,
                    backdropKey = tab to stack.routes.lastOrNull(),
                    topInset = !heroPage && !discoverDetailOpen,
                    // 搜索照参考图单独做成右侧的圆形按钮，胶囊里只留三个页签。
                    detachedTab = 4,
                ) {
                    // 主导航换页：纯淡入 + 轻微垂直位移；系统关闭动画时直接切换。
                    val pageTransitionsEnabled = rememberPageTransitionsEnabled()
                    val pageOffsetPx = with(LocalDensity.current) { PhoneTransitions.OFFSET.roundToPx() }
                    val tabContent: @Composable (Int) -> Unit = { current ->
                        when (current) {
                            0 -> MediaHost(
                                repo = repo,
                                prefs = libraryPrefs,
                                homePrefs = homePrefs,
                                stack = stack,
                                privateSessionSourceId = privateSession.sessionSourceId,
                                onOpenWatch = {
                                    if (privateSession.sessionSourceId != null) privateSession.exit()
                                    watchRevision += 1
                                    // #20 在索引 1 插了直播 tab：观看现在是 2。
                                    tab = 2
                                },
                                onPlay = onPlay,
                                onPlayLive = onPlayLive,
                                onAddSource = { openAddPicker(serverKindGroups) },
                                onEditSource = { cfg ->
                                    if (!repo.isPrivateSource(cfg.id)) editingSource = cfg
                                },
                                onDeleteSource = { deletingSource = it },
                                onOpenSwitcher = { switchingSource = true },
                                onPrivateEntry = { privateFlow.openList() },
                                onOpenDownloads = { downloadsOpen = true },
                            )
                            1 -> IptvScreen(
                                onPlay = onPlayLive,
                                // 直播页的「添加」直接展开订阅表单，不再弹通用类型框。
                                onAdd = { iptvAddOpen = true },
                                openAdd = iptvAddOpen,
                                onOpenAddConsumed = { iptvAddOpen = false },
                            )
                            2 -> WatchScreen(
                                repo = repo,
                                revision = watchRevision,
                                onPlay = { id, sid, title -> onPlay(id, sid, false, title, null) },
                                onOpenDetail = { id ->
                                    if (!repo.isPrivateSource(id.substringBefore(':'))) {
                                        stack.push(PhoneRoute.Detail(id))
                                        tab = 0
                                    }
                                },
                            )
                            3 -> DiscoverScreen(
                                prefs = discoverPrefs,
                                store = discoverStore,
                                onOpenDetail = { discoverResourceId = it },
                                onDetailOpenChange = { discoverDetailOpen = it },
                                onPlayLive = onPlayLive,
                            )
                            4 -> SearchScreen(
                                repo = repo,
                                search = searchPrefs,
                                onOpenDetail = { id ->
                                    if (!repo.isPrivateSource(id.substringBefore(':'))) {
                                        stack.push(PhoneRoute.Detail(id))
                                        tab = 0
                                    }
                                },
                            )
                            else -> SettingsScreen(
                                repo = repo,
                                appearance = appearance,
                                playback = playbackPrefs,
                                subtitleStyle = subtitleStylePrefs,
                                danmaku = danmakuPrefs,
                                discover = discoverPrefs,
                                onLocalChange = syncLocalChange,
                                onAddSource = { openAddPicker(serverKindGroups) },
                                onReconnect = { scope.launch { repo.reconnect(it) } },
                                // 设置页里那个旧列表的删除也走同一套二次确认。
                                onRemoveSource = { deletingSource = it },
                                updateController = updateController,
                            )
                        }
                    }
                    if (pageTransitionsEnabled) {
                        AnimatedContent(
                            targetState = tab,
                            transitionSpec = { tabSwitchTransform(pageOffsetPx) },
                            label = "tabSwitch",
                        ) { current -> tabContent(current) }
                    } else {
                        tabContent(tab)
                    }
                }

                // 注册在 DvScaffold 之后：详情盖着时返回键先关它，不会把 tab 切到媒体首页。
                BackHandler(enabled = discoverResourceId != null) {
                    discoverResourceId = null
                }
                // 盖在发现页上的详情：进出做淡入 / 反向淡出。退场动画期间还要渲染
                // 内容，所以 id 单独记一份，等动画放完再清；系统关闭动画时直接切换。
                val overlayTransitionsEnabled = rememberPageTransitionsEnabled()
                val overlayOffsetPx = with(LocalDensity.current) { PhoneTransitions.OFFSET.roundToPx() }
                var overlayDetailId by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(discoverResourceId) {
                    val id = discoverResourceId
                    if (id != null) {
                        overlayDetailId = id
                    } else {
                        // 比退场动画多留一点，动画放完再清内容。
                        delay(PhoneTransitions.ENTER_MS + 60L)
                        overlayDetailId = null
                    }
                }
                val overlayContent: @Composable (String) -> Unit = { id ->
                    DetailScreen(
                        repo = repo,
                        itemId = id,
                        onBack = { discoverResourceId = null },
                        onPlay = onPlay,
                        // 「资源」卡切源：盖在发现页根层上换条目，返回留发现页。
                        onOpenDetail = { discoverResourceId = it },
                        onOpenDownloads = { downloadsOpen = true },
                    )
                }
                if (overlayTransitionsEnabled) {
                    AnimatedVisibility(
                        visible = discoverResourceId != null,
                        enter = fadeIn(tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING)) +
                            slideInHorizontally(
                                tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING),
                            ) { overlayOffsetPx },
                        exit = slideOutHorizontally(
                            tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING),
                        ) { overlayOffsetPx } +
                            fadeOut(tween(PhoneTransitions.ENTER_MS, easing = PhoneTransitions.EASING)),
                        label = "discoverDetail",
                    ) {
                        val id = overlayDetailId
                        if (id != null) {
                            overlayContent(id)
                        }
                    }
                } else {
                    discoverResourceId?.let { id -> overlayContent(id) }
                }

                // 源首页左上角「源名 ▾」的切换面板：挂在根层级，蒙层盖住整个窗口。
                if (switchingSource && stack.routes.lastOrNull() is PhoneRoute.SourceHome) {
                    val currentId = (stack.routes.last() as PhoneRoute.SourceHome).sourceId
                    SourceSwitchSheet(
                        configs = repo.normalConfigs,
                        connections = repo.connections,
                        currentId = currentId,
                        busy = { id -> busyOf(repo, id, repo.connections[id]) },
                        onPick = { config, connected ->
                            switchingSource = false
                            if (!repo.isPrivateSource(config.id)) {
                                if (!connected) {
                                    scope.launch { repo.reconnect(config.id) }
                                } else {
                                    privateSession.onNormalSourcePicked(config.id, currentId) {
                                        libraryPrefs.markOpened(config.id)
                                    }
                                }
                            }
                        },
                        onBackToLibrary = {
                            // 先复位再退栈：不然 switchingSource 还是 true，下次
                            // 再进源首页时这个面板会自己又弹出来。
                            switchingSource = false
                            privateSession.onSwitcherBackToLibrary()
                        },
                        onAddSource = {
                            switchingSource = false
                            openAddPicker(serverKindGroups)
                        },
                        onDismiss = { switchingSource = false },
                    )
                }

                val editingCustom = editingSource?.takeIf { SourceKindCatalog.isCustom(it.kind) }
                if (editingCustom == null && (addingSource || editingSource != null)) {
                    val initial = editingSource
                    AddSourceSheet(
                        initial = initial,
                        presetKind = addingKind,
                        initialCollage = initial?.let { repo.libraryCollagePrefs[it.id] }
                            ?: com.dvplayer.data.LibraryCollageOptions(),
                        privacyLocked = initial != null && initial.id == editingPrivateSourceId,
                        onDismiss = {
                            val privateEditId = editingPrivateSourceId
                            addingSource = false
                            addingKind = null
                            editingSource = null
                            editingPrivateSourceId = null
                            reopenPrivateManage(privateEditId)
                        },
                        onConfirm = { config, collage, isPrivate, privacyPassword ->
                            val privateEditId = editingPrivateSourceId
                            val wasEditing = initial != null
                            if (privateEditId != null) {
                                val result = repo.updatePrivateSourceConfig(config)
                                val failure = result.exceptionOrNull()
                                if (failure != null) {
                                    failure.message ?: "保存源失败"
                                } else {
                                    repo.libraryCollagePrefs.save(config.id, collage)
                                    editingSource = null
                                    editingPrivateSourceId = null
                                    syncLocalChange()
                                    reopenPrivateManage(privateEditId)
                                    null
                                }
                            } else if (isPrivate) {
                                val result = repo.savePrivateSource(config, privacyPassword)
                                val failure = result.exceptionOrNull()
                                if (failure != null) {
                                    failure.message ?: "保存隐私服务器失败"
                                } else {
                                    repo.libraryCollagePrefs.save(config.id, collage)
                                    addingSource = false
                                    addingKind = null
                                    editingSource = null
                                    onSourceMarkedPrivate(config.id)
                                    syncLocalChange()
                                    null
                                }
                            } else {
                                val failure = runCatching { repo.addSource(config, collage) }
                                    .exceptionOrNull()
                                if (failure != null) {
                                    val msg = failure.message ?: "保存源失败"
                                    DvToasts.show(msg, DvToastDuration.LONG_MS)
                                    msg
                                } else {
                                    addingSource = false
                                    addingKind = null
                                    editingSource = null
                                    syncLocalChange()
                                    scope.launch {
                                        if (wasEditing) repo.reconnect(config.id) else repo.connect()
                                    }
                                    null
                                }
                            }
                        },
                    )
                }

                if (customImportOpen) {
                    CustomSourceImportSheet(
                        dataDir = context.filesDir.absolutePath,
                        onDismiss = { customImportOpen = false },
                        onImported = { config, privacyOn, privacyPassword ->
                            val failure = runCatching { repo.addSource(config) }.exceptionOrNull()
                            if (failure != null) {
                                failure.message ?: "保存源失败"
                            } else {
                                if (privacyOn) {
                                    val prResult = repo.savePrivateSource(config, privacyPassword)
                                    if (prResult.exceptionOrNull() != null) {
                                        prResult.exceptionOrNull()?.message ?: "保存隐私服务器失败"
                                    } else {
                                        customImportOpen = false
                                        syncLocalChange()
                                        null
                                    }
                                } else {
                                    customImportOpen = false
                                    syncLocalChange()
                                    scope.launch { repo.reconnect(config.id) }
                                    null
                                }
                            }
                        },
                    )
                }

                editingCustom?.let { config ->
                    CustomSourceManageSheet(
                        config = config,
                        dataDir = config.dataDir.ifBlank { context.filesDir.absolutePath },
                        onDismiss = {
                            val privateEditId = editingPrivateSourceId
                            editingSource = null
                            editingPrivateSourceId = null
                            reopenPrivateManage(privateEditId)
                        },
                        onReconnect = { id ->
                            // 未解锁的隐藏源不能重连：reconnect 会把它挂进主 hub。
                            if (!repo.isPrivateSource(id) || id in repo.unlockedPrivateIds) {
                                scope.launch { repo.reconnect(id) }
                            }
                        },
                        onRequestDelete = {
                            editingSource = null
                            editingPrivateSourceId = null
                            deletingSource = config
                        },
                    )
                }

                if (addPickerOpen) {
                    AddSourceKindDialog(
                        onDismiss = { addPickerOpen = false },
                        allowedGroups = addPickerGroups,
                        onPick = { kind ->
                            addPickerOpen = false
                            val normalized = SourceKindCatalog.normalize(kind)
                            if (SourceKindCatalog.isCustom(normalized)) {
                                // 自定义源：专用导入面板，不进普通服务器 / 网盘表单。
                                addingSource = false
                                addingKind = null
                                customImportOpen = true
                            } else {
                                addingKind = normalized
                                addingSource = true
                            }
                            tab = 0
                        },
                    )
                }

                deletingSource?.let { config ->
                    RemoveSourceDialog(
                        config = config,
                        onDismiss = { deletingSource = null },
                        onConfirm = {
                            deletingSource = null
                            libraryPrefs.forget(config.id)
                            // 首页库配置（别名 / 排序 / 隐藏）一起清掉，
                            // 不然下次加回同一个 id 会带着旧配置回来。
                            homePrefs.forget(config.id)
                            if (SourceKindCatalog.isCustom(config.kind)) {
                                // 自定义源先清核心侧实例 / 私有资产，再删配置与安全存储密钥。
                                scope.launch {
                                    repo.removeCustomSource(config)
                                    repo.connect()
                                }
                            } else {
                                repo.removeSource(config.id)
                                scope.launch { repo.connect() }
                            }
                        },
                    )
                }

                // 下载管理弹层：详情页下载钮 / 全局胶囊点开，看全部任务与进度。
                if (downloadsOpen) {
                    DownloadsSheet(onDismiss = { downloadsOpen = false })
                }

                // 下载进行中提示：tab 栏上方的小胶囊（有排队 / 下载中的任务才出现），
                // 点开出下载管理弹层。完成 / 失败走应用内通知，不常驻。
                val downloadTasks = MediaDownloadManager.tasks
                if (DownloadProgressPacing.activeCount(downloadTasks) > 0 && !keyboardOpen) {
                    val pillText = DownloadProgressPacing.activeSummary(downloadTasks)
                    val pillPalette = DvTheme.palette
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = TabReserve + 60.dp)
                            .clip(RoundedCornerShape(DvRadius.Capsule))
                            .background(pillPalette.surface.copy(alpha = 0.92f))
                            .clickableNoRipple { downloadsOpen = true }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        DvGlyph(
                            glyph = DvGlyph.Download,
                            tint = pillPalette.accent,
                            sizeDp = 15,
                        )
                        Text(
                            pillText.orEmpty(),
                            style = DvType.Micro,
                            color = pillPalette.text,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }

                PrivateSourceDialogs(
                    repo = repo,
                    controller = privateFlow,
                    onUnlocked = { id ->
                        tab = 0
                        privateSession.enter(id)
                    },
                    onEdit = { cfg ->
                        privateFlow.close()
                        editingPrivateSourceId = cfg.id
                        editingSource = cfg
                    },
                )

                // 更新弹层挂根层：启动自动查到新版时不一定在设置页，离开关于页
                // 也不影响下载 / 关闭状态。
                updateController.dialog?.let { release ->
                    UpdateDialog(
                        currentVersion = appVersion,
                        release = release,
                        downloading = updateController.state as? UpdateUiState.Downloading,
                        onDismiss = { updateController.dismissDialog() },
                        onOpenPage = { updateController.openDownloadPage(release) },
                        onDownload = { updateController.downloadAndInstall(release) },
                    )
                }

                // 统一暗色应用内通知的宿主：页面与弹层里经 DvToasts.show 触发的
                // 全部通知在此显示（替代系统 Toast 的白底卡片）；底部居中、浮在
                // 浮动 tab 栏上方，最顶层、不参与焦点、不拦截按键。独立窗口的
                // 弹层（CloudSheet / AlertDialog / UpdateDialog）与播放页各挂
                // 自己的宿主，多宿主独立渲染、只有最上层可见。
                DvToastHost(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = TabReserve + 12.dp),
                )
            }
        }
    }
}

/**
 * 系统栏图标颜色跟着内容页深浅走。
 *
 * 窗口是 edge-to-edge 的，状态栏 / 导航栏底色由 DvScaffold 自己画；图标只有黑白两档，
 * 浅色背景必须切黑图标，否则白图标压在浅底上等于消失。
 */
@Composable
private fun SystemBarIcons(dark: Boolean) {
    val view = LocalView.current
    val windowBackground = DvTheme.palette.background
    if (view.isInEditMode) return
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
        // 键盘弹出时导航栏会临时回来；透明的话露出的是输入法自己那块黑底，
        // 所以给导航栏一个和页面同色不透明的底。
        window.navigationBarColor = windowBackground.toArgb()
    }
}

@Composable
private fun MediaHost(
    repo: DvRepository,
    prefs: LibraryPrefs,
    homePrefs: HomeLibraryPrefs,
    stack: MediaStack,
    privateSessionSourceId: String?,
    onOpenWatch: () -> Unit,
    onPlay: (String, String?, Boolean, String?, Long?) -> Unit,
    onPlayLive: (String, String, String, String) -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onOpenSwitcher: () -> Unit,
    onPrivateEntry: () -> Unit,
    onOpenDownloads: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val route = stack.routes.last()
    val topAllowed = canRenderRouteForSession(route, privateSessionSourceId, repo::isPrivateSource)
    LaunchedEffect(route, privateSessionSourceId, topAllowed, repo.privacyRecords) {
        if (!canRenderRouteForSession(route, privateSessionSourceId, repo::isPrivateSource)) {
            stack.resetToSources()
        }
    }
    val routeContent: @Composable (PhoneRoute) -> Unit = { current ->
        if (!canRenderRouteForSession(current, privateSessionSourceId, repo::isPrivateSource)) {
            // 不匹配会话的隐私路由不渲染任何内容，由上方副作用收口回 Sources。
            Box(Modifier.fillMaxSize())
        } else when (current) {
            is PhoneRoute.Sources -> SourceListScreen(
                repo = repo,
                prefs = prefs,
                onOpenSource = { id ->
                    if (!repo.isPrivateSource(id)) {
                        prefs.markOpened(id)
                        stack.push(PhoneRoute.SourceHome(id))
                    }
                },
                onReconnect = { id -> if (!repo.isPrivateSource(id)) scope.launch { repo.reconnect(id) } },
                onAddSource = onAddSource,
                onEditSource = { cfg -> if (!repo.isPrivateSource(cfg.id)) onEditSource(cfg) },
                onDeleteSource = { cfg -> if (!repo.isPrivateSource(cfg.id)) onDeleteSource(cfg) },
                // 手动换线路：写回设置后重连这一条。下一轮连接会用上新的 base，
                // 万一还是连不上，核心会继续按备用线路往下试。
                onSwitchLine = { config, line ->
                    if (!repo.isPrivateSource(config.id) && repo.switchLine(config.id, line)) {
                        scope.launch { repo.reconnect(config.id) }
                    }
                },
                onPrivateEntry = onPrivateEntry,
            )

            is PhoneRoute.SourceHome -> {
                val cfg = repo.configs.firstOrNull { it.id == current.sourceId }
                val isPrivateSession = repo.isPrivateSource(current.sourceId) &&
                    privateSessionSourceId == current.sourceId
                val hasLive = cfg != null && SourceKindCatalog.isCustom(cfg.kind) &&
                    repo.libraryOf(current.sourceId).any { it.category == "live" }
                if (cfg?.kind == "p115" || cfg?.kind == "quark") {
                    val scopedCatalog = remember(repo, current.sourceId, isPrivateSession) {
                        if (isPrivateSession) repo.catalog.scopedForSource(current.sourceId) else repo.catalog
                    }
                    CloudAccountHomeScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        catalog = scopedCatalog,
                        privateSourceId = if (isPrivateSession) current.sourceId else null,
                        onOpenSwitcher = onOpenSwitcher,
                        onOpenFiles = { node ->
                            stack.push(
                                PhoneRoute.CloudFolder(
                                    current.sourceId,
                                    node,
                                    privateSourceId = if (isPrivateSession) current.sourceId else null,
                                ),
                            )
                        },
                        onOpenLibrary = { id, title ->
                            stack.push(
                                PhoneRoute.CloudLibrary(
                                    id,
                                    title,
                                    ownerSourceId = current.sourceId,
                                ),
                            )
                        },
                        onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                        onOpenWatch = onOpenWatch,
                    )
                } else if (hasLive) {
                    // 有直播库的自定义源直接进入直播指南（与 macOS / Windows 一致），
                    // 不再先铺一层无意义的频道海报首页 / 通用详情页。
                    val first = repo.libraryOf(current.sourceId).firstOrNull {
                        it.category == "live" && it.id.isNotBlank()
                    }
                    SourceLiveScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        libraryId = first?.id.orEmpty(),
                        title = first?.title?.ifBlank { cfg?.name ?: "直播" } ?: (cfg?.name ?: "直播"),
                        onBack = { stack.pop() },
                        onPlayLive = onPlayLive,
                        onPlayItem = { itemId, name -> onPlay(itemId, null, false, name, null) },
                    )
                } else SourceHomeScreen(
                    repo = repo,
                    sourceId = current.sourceId,
                    homePrefs = homePrefs,
                    onOpenCategory = { libId, title -> stack.push(PhoneRoute.Category(current.sourceId, libId, title)) },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    onOpenSwitcher = onOpenSwitcher,
                    onOpenMyMedia = { stack.push(PhoneRoute.MyMedia(current.sourceId)) },
                    onOpenWatch = onOpenWatch,
                )
            }

            is PhoneRoute.MyMedia -> {
                val cfg = repo.configs.firstOrNull { it.id == current.sourceId }
                val isPrivateSession = repo.isPrivateSource(current.sourceId) &&
                    privateSessionSourceId == current.sourceId
                if (cfg?.kind == "p115" || cfg?.kind == "quark") {
                    val scopedCatalog = remember(repo, current.sourceId, isPrivateSession) {
                        if (isPrivateSession) repo.catalog.scopedForSource(current.sourceId) else repo.catalog
                    }
                    CloudAccountHomeScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        catalog = scopedCatalog,
                        privateSourceId = if (isPrivateSession) current.sourceId else null,
                        onOpenSwitcher = onOpenSwitcher,
                        onOpenFiles = { node ->
                            stack.push(
                                PhoneRoute.CloudFolder(
                                    current.sourceId,
                                    node,
                                    privateSourceId = if (isPrivateSession) current.sourceId else null,
                                ),
                            )
                        },
                        onOpenLibrary = { id, title ->
                            stack.push(
                                PhoneRoute.CloudLibrary(
                                    id,
                                    title,
                                    ownerSourceId = current.sourceId,
                                ),
                            )
                        },
                        onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                        onOpenWatch = onOpenWatch,
                    )
                } else SourceHomeScreen(
                    repo = repo,
                    sourceId = current.sourceId,
                    homePrefs = homePrefs,
                    onOpenCategory = { libId, title -> stack.push(PhoneRoute.Category(current.sourceId, libId, title)) },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    onOpenSwitcher = onOpenSwitcher,
                    onOpenMyMedia = { stack.push(PhoneRoute.ManageMedia(current.sourceId)) },
                    onOpenWatch = onOpenWatch,
                    myMediaMode = true,
                    onBack = { stack.pop() },
                    onManageMedia = { stack.push(PhoneRoute.ManageMedia(current.sourceId)) },
                )
            }

            is PhoneRoute.ManageMedia -> MyMediaScreen(
                repo = repo,
                prefs = homePrefs,
                sourceId = current.sourceId,
                onBack = { stack.pop() },
                onOpenCategory = { libId, title -> stack.push(PhoneRoute.Category(current.sourceId, libId, title)) },
            )

            is PhoneRoute.Category -> {
                val liveLibrary = repo.libraryOf(current.sourceId)
                    .firstOrNull { it.id == current.libraryId && it.category == "live" }
                if (liveLibrary != null) {
                    SourceLiveScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        libraryId = current.libraryId,
                        title = current.title.ifBlank { liveLibrary.title },
                        onBack = { stack.pop() },
                        onPlayLive = onPlayLive,
                        onPlayItem = { itemId, name -> onPlay(itemId, null, false, name, null) },
                    )
                } else {
                    CategoryScreen(
                        repo = repo,
                        sourceId = current.sourceId,
                        libraryId = current.libraryId,
                        title = current.title,
                        onBack = { stack.pop() },
                        onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    )
                }
            }

            is PhoneRoute.CloudFolder -> {
                val cfg = repo.configs.firstOrNull { it.id == current.sourceId }
                val scopedSource = current.privateSourceId
                CloudFolderScreen(
                    repo = repo,
                    parentId = current.node?.itemId ?: "${current.sourceId}:root",
                    title = current.node?.name ?: cfg?.name ?: "我的文件",
                    onBack = { stack.pop() },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    sourceId = current.sourceId,
                    startNode = current.node,
                    catalog = remember(repo, scopedSource) { scopedSource?.let { repo.catalog.scopedForSource(it) } ?: repo.catalog },
                    privateSourceId = scopedSource,
                    onOpenLibrary = { id, title, manager ->
                        stack.push(PhoneRoute.CloudLibrary(id, title, manager, ownerSourceId = current.sourceId))
                    },
                )
            }

            is PhoneRoute.CloudLibrary -> {
                val scopedSource = current.ownerSourceId?.takeIf {
                    repo.isPrivateSource(it) && privateSessionSourceId == it
                }
                CloudLibraryScreen(
                    repo = repo,
                    libraryId = current.libraryId,
                    initialTitle = current.title,
                    initialManager = current.manager,
                    onBack = { stack.pop() },
                    onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                    onOpenFolder = { node ->
                        stack.push(PhoneRoute.CloudFolder(node.source, node, privateSourceId = scopedSource))
                    },
                    catalog = remember(repo, scopedSource) { scopedSource?.let { repo.catalog.scopedForSource(it) } ?: repo.catalog },
                    privateSourceId = scopedSource,
                )
            }

            is PhoneRoute.Detail -> DetailScreen(
                repo = repo,
                itemId = current.itemId,
                onBack = { stack.pop() },
                onPlay = onPlay,
                // 「资源」卡切源：压一页进栈，返回键退回来。
                onOpenDetail = { stack.push(PhoneRoute.Detail(it)) },
                privateSessionSourceId = privateSessionSourceId,
                onOpenDownloads = onOpenDownloads,
            )
        }
    }

    // 系统关闭动画时直接切换；否则按栈操作的方向选过渡：
    // 压栈 = 从前进方向轻推入，退栈 = 反向淡出，换源替换栈顶 = 纯淡入淡出。
    if (!rememberPageTransitionsEnabled()) {
        routeContent(route)
        return
    }
    val offsetPx = with(LocalDensity.current) { PhoneTransitions.OFFSET.roundToPx() }
    AnimatedContent(
        targetState = route,
        transitionSpec = {
            when (stack.direction) {
                RouteDirection.Forward -> routePushTransform(offsetPx)
                RouteDirection.Backward -> routePopTransform(offsetPx)
                RouteDirection.Replace -> routeFadeTransform()
            }
        },
        label = "mediaRoute",
    ) { current -> routeContent(current) }
}

/**
 * 删除源前的二次确认。
 *
 * 删了要重建 hub 才会从库里消失，顺手清掉「最近打开」，免得下次又冒出来。
 */
@Composable
private fun RemoveSourceDialog(
    config: SourceConfig,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val p = DvTheme.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        title = { Text("删除「${config.name}」？", style = DvType.SectionTitle, color = p.text) },
        text = {
            Column {
                // 弹窗有自己的 window，不处理的话删源确认一出来系统栏就冒回去了。
                DialogFullscreen()
                Text(
                    if (SourceKindCatalog.isCustom(config.kind)) {
                        "会从这台设备移除这个自定义源及其私有资产；订阅原站和已导入的直播不受影响。之后想用可以重新添加。"
                    } else {
                        "会从这台设备移除这个源，服务器本身的数据和账号不受影响。之后想用可以重新添加。"
                    },
                    style = DvType.Caption,
                    color = p.muted,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("删除", color = p.danger)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = p.muted)
            }
        },
    )
}
