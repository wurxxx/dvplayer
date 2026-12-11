package com.dvplayer.ui.phone

import android.app.Activity
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.dvplayer.core.SourceConfig
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvScaffold
import com.dvplayer.design.DvTab
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.data.AppearanceMode
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepoHolder
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.SearchPrefs
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.data.SourceKindCatalog
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.data.SourceKindGroup
import com.dvplayer.ui.phone.screens.AddSourceKindDialog
import com.dvplayer.ui.phone.screens.AddSourceSheet
import com.dvplayer.ui.phone.screens.SourceSwitchSheet
import com.dvplayer.ui.phone.screens.busyOf
import com.dvplayer.ui.phone.screens.CategoryScreen
import com.dvplayer.ui.phone.screens.DiscoverScreen
import com.dvplayer.ui.phone.screens.MyMediaScreen
import com.dvplayer.ui.phone.screens.DetailScreen
import com.dvplayer.ui.phone.screens.IptvScreen
import com.dvplayer.ui.phone.screens.SearchScreen
import com.dvplayer.ui.phone.screens.SettingsScreen
import com.dvplayer.ui.phone.screens.SourceHomeScreen
import com.dvplayer.ui.phone.screens.SourceListScreen
import com.dvplayer.ui.phone.screens.WatchScreen
import com.dvplayer.ui.phone.ui.DialogFullscreen
import com.dvplayer.ui.phone.ui.LocalRepo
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
}

/** 源列表 / 设置页的「添加」只加网盘与媒体服务器；直播去直播页加。 */
private val serverKindGroups = setOf(SourceKindGroup.Storage, SourceKindGroup.Media)

private val PhoneTabs = listOf(
    DvTab("媒体", DvGlyph.Media),
    DvTab("直播", DvGlyph.Live),
    DvTab("观看", DvGlyph.Watch),
    DvTab("发现", DvGlyph.Star),
    DvTab("搜索", DvGlyph.Search),
    DvTab("设置", DvGlyph.Settings),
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
 * 电影没有父级，传 null。
 */
fun PhoneApp(
    onPlay: (String, String?) -> Unit = { _, _ -> },
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit = { _, _, _, _ -> },
) {
    val context = LocalContext.current
    val repo = remember { DvRepository(context) }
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

    LaunchedEffect(Unit) { repo.connect() }

    var tab by remember { mutableStateOf(0) }
    val stack = remember { mutableStateListOf<PhoneRoute>(PhoneRoute.Sources) }
    var addingSource by remember { mutableStateOf(false) }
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

    // 键盘弹起时收起浮空 tab：它要么挡住键盘，要么浮在键盘上沿，两种都不好看。
    // 用 isImeVisible 而不是量 ime 高度——API 28 上 ime inset 拿不到高度。
    val keyboardOpen = WindowInsets.isImeVisible

    // 源首页 / 详情页整页是大图：从屏幕最顶上铺下来，不能有那 12dp 呼吸。
    val topRoute = stack.lastOrNull()
    val heroPage = tab == 0 &&
        (topRoute is PhoneRoute.SourceHome || topRoute is PhoneRoute.Detail)

    // 返回：源首页的页面栈先退，退到只剩根页就交给系统（退出应用）；
    // 其他 tab 一律先回媒体 tab。
    //
    // 注意系统返回手势能不能生效，取决于 MainActivity 有没有把导航条藏起来——
    // 沉浸模式（hide(navigationBars())）会让系统关闭返回手势，边缘滑动被它拿
    // 去「唤出系统栏」，应用连事件都收不到。所以那边必须保留导航条。
    BackHandler(enabled = tab == 0 && stack.size > 1) {
        stack.removeAt(stack.lastIndex)
    }
    BackHandler(enabled = tab != 0) {
        tab = 0
    }

    DvTheme(darkTheme = darkTheme, accent = appearance.accentBase) {
        CompositionLocalProvider(LocalRepo provides repo) {
            SystemBarIcons(dark = DvTheme.palette.isDark)
            Box(Modifier.fillMaxSize()) {
                DvScaffold(
                    tabs = PhoneTabs,
                    selectedTab = tab,
                    onTab = { next ->
                        if (next == 2 && tab != 2) watchRevision += 1
                        tab = next
                    },
                    showTab = !keyboardOpen,
                    backdropKey = tab to stack.lastOrNull(),
                    topInset = !heroPage && !discoverDetailOpen,
                    // 搜索照参考图单独做成右侧的圆形按钮，胶囊里只留三个页签。
                    detachedTab = 4,
                ) {
                    when (tab) {
                        0 -> MediaHost(
                            repo = repo,
                            prefs = libraryPrefs,
                            homePrefs = homePrefs,
                            stack = stack,
                            onOpenWatch = {
                                watchRevision += 1
                                // #20 在索引 1 插了直播 tab：观看现在是 2。
                                tab = 2
                            },
                            onPlay = onPlay,
                            onAddSource = { openAddPicker(serverKindGroups) },
                            onEditSource = { editingSource = it },
                            onDeleteSource = { deletingSource = it },
                            onOpenSwitcher = { switchingSource = true },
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
                            onPlay = onPlay,
                            onOpenDetail = { stack.add(PhoneRoute.Detail(it)); tab = 0 },
                        )
                        3 -> DiscoverScreen(
                            prefs = discoverPrefs,
                            store = discoverStore,
                            onOpenDetail = { discoverResourceId = it },
                            onDetailOpenChange = { discoverDetailOpen = it },
                        )
                        4 -> SearchScreen(
                            repo = repo,
                            search = searchPrefs,
                            onOpenDetail = { stack.add(PhoneRoute.Detail(it)); tab = 0 },
                        )
                        else -> SettingsScreen(
                            repo = repo,
                            appearance = appearance,
                            playback = playbackPrefs,
                            subtitleStyle = subtitleStylePrefs,
                            danmaku = danmakuPrefs,
                            discover = discoverPrefs,
                            onAddSource = { openAddPicker(serverKindGroups) },
                            onReconnect = { scope.launch { repo.reconnect(it) } },
                            // 设置页里那个旧列表的删除也走同一套二次确认。
                            onRemoveSource = { deletingSource = it },
                        )
                    }
                }

                // 注册在 DvScaffold 之后：详情盖着时返回键先关它，不会把 tab 切到媒体首页。
                BackHandler(enabled = discoverResourceId != null) {
                    discoverResourceId = null
                }
                discoverResourceId?.let { id ->
                    DetailScreen(
                        repo = repo,
                        itemId = id,
                        onBack = { discoverResourceId = null },
                        onPlay = onPlay,
                    )
                }

                // 源首页左上角「源名 ▾」的切换面板：挂在根层级，蒙层盖住整个窗口。
                if (switchingSource && stack.lastOrNull() is PhoneRoute.SourceHome) {
                    val currentId = (stack.last() as PhoneRoute.SourceHome).sourceId
                    SourceSwitchSheet(
                        configs = repo.configs,
                        connections = repo.connections,
                        currentId = currentId,
                        busy = { id -> busyOf(repo, id, repo.connections[id]) },
                        onPick = { config, connected ->
                            switchingSource = false
                            if (!connected) {
                                // 没连上的源先重连（和媒体库列表「点一下重试」一样），
                                // 连上后用户再点一次切过去。
                                scope.launch { repo.reconnect(config.id) }
                            } else if (config.id != currentId) {
                                // 换源 = 把栈顶这一页换成目标源的首页，深度不变：
                                // 再按返回仍然回媒体库列表，不会因为换了源就多出一层。
                                libraryPrefs.markOpened(config.id)
                                stack[stack.lastIndex] = PhoneRoute.SourceHome(config.id)
                            }
                        },
                        onBackToLibrary = {
                            // 先复位再退栈：不然 switchingSource 还是 true，下次
                            // 再进源首页时这个面板会自己又弹出来。
                            switchingSource = false
                            stack.removeAt(stack.lastIndex)
                        },
                        onAddSource = {
                            switchingSource = false
                            openAddPicker(serverKindGroups)
                        },
                        onDismiss = { switchingSource = false },
                    )
                }

                if (addingSource || editingSource != null) {
                    val initial = editingSource
                    AddSourceSheet(
                        initial = initial,
                        presetKind = addingKind,
                        initialCollage = initial?.let { repo.libraryCollagePrefs[it.id] }
                            ?: com.dvplayer.data.LibraryCollageOptions(),
                        onDismiss = {
                            addingSource = false
                            addingKind = null
                            editingSource = null
                        },
                        onConfirm = { config, collage ->
                            val wasEditing = initial != null
                            // 先落盘再收弹框：Keystore 写失败时弹框留在原处、
                            // 提示原因，用户填的内容不丢。
                            val failure = runCatching { repo.addSource(config, collage) }
                                .exceptionOrNull()
                            if (failure != null) {
                                Toast.makeText(
                                    context,
                                    failure.message ?: "保存源失败",
                                    Toast.LENGTH_LONG,
                                ).show()
                                return@AddSourceSheet
                            }
                            addingSource = false
                            addingKind = null
                            editingSource = null
                            // 编辑就只重连这一条（顺带把新密码 / 新地址用上），
                            // 新增才整体重连——都是一次登录，差别只是别把别的源也重来一遍。
                            scope.launch {
                                if (wasEditing) repo.reconnect(config.id) else repo.connect()
                            }
                        },
                    )
                }

                if (addPickerOpen) {
                    AddSourceKindDialog(
                        onDismiss = { addPickerOpen = false },
                        allowedGroups = addPickerGroups,
                        onPick = { kind ->
                            addPickerOpen = false
                            addingKind = SourceKindCatalog.normalize(kind)
                            addingSource = true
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
                            repo.removeSource(config.id)
                            scope.launch { repo.connect() }
                        },
                    )
                }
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
    stack: MutableList<PhoneRoute>,
    onOpenWatch: () -> Unit,
    onPlay: (String, String?) -> Unit,
    onAddSource: () -> Unit,
    onEditSource: (SourceConfig) -> Unit,
    onDeleteSource: (SourceConfig) -> Unit,
    onOpenSwitcher: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val route = stack.last()

    when (route) {
        is PhoneRoute.Sources -> SourceListScreen(
            repo = repo,
            prefs = prefs,
            onOpenSource = {
                prefs.markOpened(it)
                stack.add(PhoneRoute.SourceHome(it))
            },
            onReconnect = { scope.launch { repo.reconnect(it) } },
            onAddSource = onAddSource,
            onEditSource = onEditSource,
            onDeleteSource = onDeleteSource,
            // 手动换线路：写回设置后重连这一条。下一轮连接会用上新的 base，
            // 万一还是连不上，核心会继续按备用线路往下试。
            onSwitchLine = { config, line ->
                if (repo.switchLine(config.id, line)) {
                    scope.launch { repo.reconnect(config.id) }
                }
            },
        )

        is PhoneRoute.SourceHome -> SourceHomeScreen(
            repo = repo,
            sourceId = route.sourceId,
            homePrefs = homePrefs,
            onPlay = onPlay,
            onOpenCategory = { libId, title -> stack.add(PhoneRoute.Category(route.sourceId, libId, title)) },
            onOpenDetail = { stack.add(PhoneRoute.Detail(it)) },
            onOpenSwitcher = onOpenSwitcher,
            onOpenMyMedia = { stack.add(PhoneRoute.MyMedia(route.sourceId)) },
            onOpenWatch = onOpenWatch,
        )

        is PhoneRoute.MyMedia -> SourceHomeScreen(
            repo = repo,
            sourceId = route.sourceId,
            homePrefs = homePrefs,
            onPlay = onPlay,
            onOpenCategory = { libId, title -> stack.add(PhoneRoute.Category(route.sourceId, libId, title)) },
            onOpenDetail = { stack.add(PhoneRoute.Detail(it)) },
            onOpenSwitcher = onOpenSwitcher,
            onOpenMyMedia = { stack.add(PhoneRoute.ManageMedia(route.sourceId)) },
            onOpenWatch = onOpenWatch,
            myMediaMode = true,
            onBack = { stack.removeAt(stack.lastIndex) },
            onManageMedia = { stack.add(PhoneRoute.ManageMedia(route.sourceId)) },
        )

        is PhoneRoute.ManageMedia -> MyMediaScreen(
            repo = repo,
            prefs = homePrefs,
            sourceId = route.sourceId,
            onBack = { stack.removeAt(stack.lastIndex) },
            onOpenCategory = { libId, title -> stack.add(PhoneRoute.Category(route.sourceId, libId, title)) },
        )

        is PhoneRoute.Category -> CategoryScreen(
            repo = repo,
            sourceId = route.sourceId,
            libraryId = route.libraryId,
            title = route.title,
            onBack = { stack.removeAt(stack.lastIndex) },
            onOpenDetail = { stack.add(PhoneRoute.Detail(it)) },
        )

        is PhoneRoute.Detail -> DetailScreen(
            repo = repo,
            itemId = route.itemId,
            onBack = { stack.removeAt(stack.lastIndex) },
            onPlay = onPlay,
        )
    }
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
                    "会从这台设备移除这个源，服务器本身的数据和账号不受影响。之后想用可以重新添加。",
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
