package com.dvplayer.ui.tv

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.TvKeyboardMode
import com.dvplayer.data.TvKeyboardPrefs
import com.dvplayer.data.TvSourcePrefs
import com.dvplayer.data.UpdateChecker
import com.dvplayer.data.UpdatePrefs
import com.dvplayer.design.DvAccentPreset
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastHost
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 设置页的交互覆盖：媒体源区块（空态 / 源行 / 切源弹层 / 添加入口 /
 * 存储权限行的状态展示、跳转意图与 ON_RESUME 重校验）、
 * 发现字段输入弹层（落盘与行值翻转）、播放区块（缓存 / 缓冲档位弹层、
 * 两个开关）、输入区块（键盘行两值展示；无可用 IME 时系统键盘选不上、
 * 留在屏幕键盘）、外观（自定义色恢复默认、色块选色）、关于区块（下载加速
 * 缺省与编辑落盘）与自动更新检查（断网落「检查失败」）、更新弹层本体的
 * 文案与按钮契约（只有「下载」「取消」，下载中不响应 BACK）。
 *
 * 设置页组合即发更新检查（真实网络）：整类 [blockNetworkFast] 把网络按
 * 死端口接管，检查快速失败、状态确定；[unblockNetwork] 收尾。偏好文件
 * clearTvTestState 不管的播放 / 外观两份在 setUp 里手清，用例各落默认值。
 * 色块 / 开关无文本语义：按「可点且无文本」节点的组合序定位（播放区块
 * 两枚开关在前、外观区块七枚色块在后），点击前先滚到底让目标进视口。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvSettingsUiTest : TvScreenTestBase() {

    private lateinit var repo: FakeDvRepo
    private lateinit var playback: PlaybackPrefs
    private lateinit var appearance: AppearancePrefs
    private lateinit var discoverPrefs: DiscoverPrefs
    private lateinit var sourcePrefs: TvSourcePrefs
    private lateinit var keyboardPrefs: TvKeyboardPrefs

    @Before
    fun setUp() {
        blockNetworkFast()
        // 更新检查缓存是 JVM 级单例（Robolectric 同配置类共享类加载器）：套件里
        // 别的用例泄漏到还原窗口之外的真实检查会把结果缓存 TTL 分钟——命中
        // Available 时点「检查更新」被更新弹层劫持（只开弹层不再检查），「检查
        // 失败」永远不出现，断网断言失效。先清空，保证本类状态只由断网夹具决定。
        UpdateChecker.clearResultCache()
        clearTvTestState(context)
        listOf("dv_playback", "dv_appearance", "dv_update", "dv_tv_keyboard").forEach { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        repo = FakeDvRepo(context)
        playback = PlaybackPrefs(context)
        appearance = AppearancePrefs(context)
        discoverPrefs = DiscoverPrefs(context)
        sourcePrefs = TvSourcePrefs(context)
        keyboardPrefs = TvKeyboardPrefs(context)
    }

    @After
    fun tearDown() {
        // 在飞检查协程（组合即发的自动检查走 IO 线程）先收敛再还原代理：
        // 漏到 unblock 之后会发真实请求，且成功结果进 10 分钟缓存、污染
        // 同沙箱后续测试类的自动检查。
        compose.waitForIdle()
        Thread.sleep(200)
        unblockNetwork()
    }

    private fun renderSettings() {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    Box {
                        TvSettingsScreen(repo, playback, appearance, discoverPrefs, sourcePrefs, keyboardPrefs)
                        // 应用内通知宿主：生产里在 TvRoot 根部，这里直组设置页，
                        // 宿主随组合补上（替代系统 Toast 的暗色通知在此落屏）。
                        DvToastHost(Modifier.align(Alignment.BottomCenter).padding(bottom = 56.dp))
                    }
                }
            }
        }
    }

    private fun awaitText(text: String) {
        awaitUi {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun assertTextCount(text: String, expected: Int) {
        assertEquals(
            "文本「$text」应出现 $expected 处",
            expected,
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size,
        )
    }

    /**
     * 可点且无文本语义的节点：媒体源区块「跨源搜索聚合」尾随开关 +
     * 播放区块五枚开关 + 外观区块主题色色块（组合序即此序）。
     * 色块 / 开关没有任何文本锚点，只能按序定位。
     */
    private val bareClickables = SemanticsMatcher("clickable without text") { node ->
        SemanticsActions.OnClick in node.config &&
            SemanticsProperties.Text !in node.config
    }

    /** 主滚动容器（整页竖向滚动，弹层打开时页面里只有这一个）。 */
    private val pageScroller = hasScrollAction() and
        SemanticsMatcher("vertical scroll container") { node ->
            SemanticsProperties.VerticalScrollAxisRange in node.config
        }

    /** 设置页主滚动容器滚到底：播放 / 外观 / 关于区块进视口再点。 */
    private fun scrollSettingsToBottom() {
        compose.onNode(pageScroller).performSemanticsAction(SemanticsActions.ScrollBy) {
            scrollBy -> scrollBy(0f, 10_000f)
        }
        settle()
        advanceFrames()
    }

    /**
     * 把目标行滚进视口。verticalScroll 对折叠线下的内容不布局（bounds 全
     * 零），点击也就落不到行上——先滚到达标再点。
     */
    private fun scrollSettingsIntoView(text: String) {
        val viewportH = context.resources.displayMetrics.heightPixels.toFloat()
        repeat(12) {
            val node = compose.onAllNodes(hasText(text)).fetchSemanticsNodes()
                .firstOrNull { it.boundsInRoot.height > 0f }
            if (node != null) {
                val b = node.boundsInRoot
                if (b.top >= 0f && b.bottom <= viewportH) return
                val delta = if (b.bottom > viewportH) b.bottom - viewportH + 40f else b.top - 40f
                compose.onNode(pageScroller).performSemanticsAction(SemanticsActions.ScrollBy) {
                    scrollBy -> scrollBy(0f, delta)
                }
            } else {
                // 还没布局（在折叠线下）：往下滚一段再试。
                compose.onNode(pageScroller).performSemanticsAction(SemanticsActions.ScrollBy) {
                    scrollBy -> scrollBy(0f, 600f)
                }
            }
            settle()
        }
        error("目标行「$text」滚不进视口")
    }

    // ------------------------------------------------------------ 媒体源

    @Test
    fun `empty media group shows the hint and the all-sources default`() {
        renderSettings()
        compose.onNodeWithText("还没有源").assertExists()
        // 没设过当前源：行值是「全部源」。
        compose.onNodeWithText("全部源").assertExists()
    }

    @Test
    fun `seeded sources render rows with idle status`() {
        repo.seedSource("s1", "客厅")
        repo.seedSource("s2", "书房")
        renderSettings()
        compose.onNodeWithText("客厅").assertExists()
        compose.onNodeWithText("书房").assertExists()
        // 两条源行都是未连接；Trakt 账号行没登录也显示「未连接」（第三处）。
        assertTextCount("未连接", 3)
    }

    @Test
    fun `add source row opens the kind picker and cancel closes it`() {
        renderSettings()
        compose.onNodeWithText("选择源类型").assertDoesNotExist()
        compose.onNodeWithText("添加源").performClick()
        compose.onNodeWithText("选择源类型").assertExists()
        compose.onNodeWithText("取消").performClick()
        settle()
        compose.onNodeWithText("选择源类型").assertDoesNotExist()
    }

    @Test
    fun `current source row switches and clears the active source`() {
        repo.seedSource("s1", "客厅")
        renderSettings()
        compose.onNodeWithText("当前源").performClick()
        compose.onNodeWithText("切换源").assertExists()
        // 弹层选项「客厅」与源行重名：取后组合的那个（弹层在源行之后组合）。
        compose.onAllNodes(hasText("客厅"))[1].performClick()
        settle()
        assertEquals("s1", sourcePrefs.activeSourceId)
        compose.onNodeWithText("切换源").assertDoesNotExist()
        // 行值已变成源名：再开弹层，「全部源」只剩弹层里一个匹配。
        compose.onNodeWithText("当前源").performClick()
        compose.onNodeWithText("全部源").performClick()
        settle()
        assertEquals("", sourcePrefs.activeSourceId)
    }

    @Test
    fun `source row opens the action menu`() {
        repo.seedSource("s1", "客厅")
        renderSettings()
        compose.onNodeWithText("客厅").performClick()
        compose.onNodeWithText("编辑").assertExists()
        compose.onNodeWithText("重新连接").assertExists()
        compose.onNodeWithText("删除").assertExists()
        compose.onNodeWithText("取消").assertExists()
    }

    // ------------------------------------------------------------ Trakt

    @Test
    fun `trakt account row without credentials guides to the credential fields`() {
        renderSettings()
        scrollSettingsIntoView("Trakt 账号")
        // Robolectric 下的天然缺省：构建没带内置凭据、设置里也没填——
        // 两行凭据输入要显示（与手机侧设置页出输入框同一条件）。
        compose.onNodeWithText("Trakt Client ID").assertExists()
        compose.onNodeWithText("Trakt Client Secret").assertExists()
        // 无凭据时点账号行不发起设备码登录，提示先填凭据（与桌面端
        // 未配置时禁用连接按钮同语义：点不出 NotConfigured 报错）。
        compose.onNodeWithText("Trakt 账号").performClick()
        settle()
        compose.onNodeWithText("先填 Trakt 应用凭据（Client ID / Secret）").assertExists()
    }

    // ------------------------------------------------------------ 存储权限

    @Test
    fun `storage permission row shows the ungranted state and guidance`() {
        renderSettings()
        scrollSettingsIntoView("存储权限")
        // 缺省未授权；引导文案按 API 档指向「所有文件访问」（sdk 35 走 30+ 档）。
        compose.onNodeWithText("未授权").assertExists()
        compose.onNodeWithText("所有文件访问", substring = true).assertExists()
    }

    @Test
    fun `storage permission row opens the per-app all files access page`() {
        renderSettings()
        scrollSettingsIntoView("存储权限")
        compose.onNodeWithText("存储权限").performClick()
        // 30+ 档：跳本应用专属的「所有文件访问」设置页（带 package: 数据）。
        val started = org.robolectric.Shadows.shadowOf(compose.activity).nextStartedActivity
        assertNotNull(started)
        assertEquals(
            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            started.action,
        )
        assertEquals("package:${context.packageName}", started.dataString)
    }

    @Test
    fun `returning from the settings page revalidates the storage permission row`() {
        renderSettings()
        scrollSettingsIntoView("存储权限")
        compose.onNodeWithText("存储权限").performClick()
        // 从设置页回来时没开：重校验后仍是未授权。
        compose.onNodeWithText("未授权").assertExists()
        // 「系统设置」里授予后回前台（ON_RESUME）：重校验，行值跟上。
        allFilesAccessQuery = { true }
        val registry = compose.activity.lifecycle as androidx.lifecycle.LifecycleRegistry
        registry.currentState = androidx.lifecycle.Lifecycle.State.STARTED
        compose.waitForIdle()
        registry.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        compose.waitForIdle()
        compose.onNodeWithText("已授权").assertExists()
        compose.onNodeWithText("未授权").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 发现

    @Test
    fun `tmdb key input saves and flips the row value`() {
        renderSettings()
        compose.onNodeWithText("TMDB API Key").performClick()
        // 输入弹层：空草稿给占位。
        compose.onNodeWithText("在这里输入…").assertExists()
        compose.onNodeWithText("a").performClick()
        compose.onNodeWithText("b").performClick()
        compose.onNodeWithText("c").performClick()
        compose.onNodeWithText("完成").performClick()
        settle()
        assertEquals("abc", discoverPrefs.tmdbApiKey)
        compose.onNodeWithText("已填").assertExists()
        compose.onNodeWithText("在这里输入…").assertDoesNotExist()
    }

    @Test
    fun `tmdb key dialog echoes the saved value masked and the eye reveals it`() {
        // TMDB Key 是敏感字段：弹层预填已存值但脱敏回显（非空白、非明文），
        // 眼睛切换明文 ↔ 脱敏，只影响回显。
        discoverPrefs.saveTmdb("key123", "")
        renderSettings()
        compose.onNodeWithText("TMDB API Key").performClick()
        compose.onNodeWithText("•".repeat(6)).assertExists()
        compose.onNodeWithText("key123").assertDoesNotExist()
        compose.onNodeWithContentDescription("显示明文").performClick()
        compose.onNodeWithText("key123").assertExists()
        compose.onNodeWithContentDescription("隐藏明文").performClick()
        compose.onNodeWithText("key123").assertDoesNotExist()
        compose.onNodeWithText("•".repeat(6)).assertExists()
    }

    // ------------------------------------------------------------ 播放

    @Test
    fun `cache duration picker updates the pref and the row value`() {
        renderSettings()
        scrollSettingsIntoView("缓存时长")
        compose.onNodeWithText("缓存时长").performClick()
        compose.onNodeWithText("30 分钟").performClick()
        settle()
        assertEquals(30, playback.cacheMinutes)
        // 弹层收起（副标题撤下），行值跟上。
        compose.onNodeWithText("只预读这些分钟，小片不拉满；改完下一次播放生效。").assertDoesNotExist()
        compose.onNodeWithText("30 分钟").assertExists()
    }

    @Test
    fun `buffer picker updates the pref`() {
        renderSettings()
        scrollSettingsIntoView("播放缓冲")
        compose.onNodeWithText("播放缓冲").performClick()
        compose.onNodeWithText("2 GB").performClick()
        settle()
        assertEquals(2048, playback.bufferSizeMb)
        compose.onNodeWithText("播放缓冲").assertExists()
    }

    @Test
    fun `decode preference picker offers three tiers and updates the pref`() {
        renderSettings()
        scrollSettingsIntoView("解码方式")
        compose.onNodeWithText("解码方式").performClick()
        // 弹层只有三档：旧 mpv 子档（embed / GL / 软解）不再是选项。
        compose.onNodeWithText("mpv 硬解（embed）").assertDoesNotExist()
        compose.onNodeWithText("mpv 硬解（GL）").assertDoesNotExist()
        compose.onNodeWithText("mpv 软解").assertDoesNotExist()
        compose.onNodeWithText("mpv").performClick()
        settle()
        assertEquals("MPV", playback.decodePreference)
        // 弹层收起，行值跟上。
        compose.onNodeWithText("mpv").assertExists()
        // 再开弹层选 Media3：三档都可切。
        compose.onNodeWithText("解码方式").performClick()
        compose.onNodeWithText("Media3").performClick()
        settle()
        assertEquals("MEDIA3", playback.decodePreference)
    }

    @Test
    fun `switch controls flip the playback prefs`() {
        renderSettings()
        // 组合序：无文本可点节点先是媒体源区块「跨源搜索聚合」尾随开关，
        // 再是播放区块五枚开关（HDR10+ / HDR 直出 / 音频直通 / 自动下一集 /
        // 预加载下一集）。页面较长，顶部开关可能滚出视口：不先滚到底，
        // 逐个从顶部滚进视口再点。
        val hdrBefore = playback.hdr10PlusToMedia3
        scrollSettingsIntoView("HDR10+ 切 Media3")
        compose.onAllNodes(bareClickables)[1].performClick()
        settle()
        assertEquals("HDR10+ 开关应翻转", !hdrBefore, playback.hdr10PlusToMedia3)
        val hdrOutBefore = playback.hdrPassthrough
        scrollSettingsIntoView("HDR 直出")
        compose.onAllNodes(bareClickables)[2].performClick()
        settle()
        assertEquals("HDR 直出开关应翻转", !hdrOutBefore, playback.hdrPassthrough)
        val audioBefore = playback.audioPassthrough
        scrollSettingsIntoView("音频直通")
        compose.onAllNodes(bareClickables)[3].performClick()
        settle()
        assertEquals("音频直通开关应翻转", !audioBefore, playback.audioPassthrough)
        val autoBefore = playback.autoNext
        scrollSettingsIntoView("播完自动下一集")
        compose.onAllNodes(bareClickables)[4].performClick()
        settle()
        assertEquals("自动下一集开关应翻转", !autoBefore, playback.autoNext)
        val prefetchBefore = playback.prefetchNextEpisode
        scrollSettingsIntoView("预加载下一集")
        compose.onAllNodes(bareClickables)[5].performClick()
        settle()
        assertEquals("预加载下一集开关应翻转", !prefetchBefore, playback.prefetchNextEpisode)
    }

    // ------------------------------------------------------------ 输入 / 键盘

    @Test
    fun `keyboard row defaults to screen keyboard and picker lists both modes`() {
        renderSettings()
        scrollSettingsIntoView("键盘")
        // 缺省档：屏幕键盘。
        compose.onNodeWithText("屏幕键盘").assertExists()
        compose.onNodeWithText("键盘").performClick()
        compose.onNodeWithText("屏幕键盘是应用内拼音键盘；系统键盘使用设备输入法。改动即时生效。").assertExists()
        // 两个选项都在（没有可用 IME 时「系统键盘」仍可见，选了再提示回退）。
        compose.onNodeWithText("系统键盘").assertExists()
        compose.onNodeWithText("取消").performClick()
        settle()
    }

    @Test
    fun `picking system keyboard without a usable ime stays on screen`() {
        renderSettings()
        scrollSettingsIntoView("键盘")
        compose.onNodeWithText("键盘").performClick()
        compose.onNodeWithText("系统键盘").performClick()
        settle()
        // Robolectric 环境没有可用 IME：选项点了也留在屏幕键盘（提示后回退，
        // 不留死路），弹层收起。
        assertEquals(TvKeyboardMode.Screen, keyboardPrefs.mode)
        compose.onNodeWithText("屏幕键盘是应用内拼音键盘；系统键盘使用设备输入法。改动即时生效。")
            .assertDoesNotExist()
        // 回退提示走统一暗色应用内通知（替代系统 Toast 的白底卡片）：
        // 弹层收起后提示仍在屏上。
        compose.onNodeWithText("未检测到可用输入法，保持屏幕键盘").assertExists()
    }

    @Test
    fun `saved system mode shows on the row`() {
        // 行值跟着偏好走：已落盘「系统键盘」时行值即系统键盘（可用性判定
        // 在输入处与选择时各有一道，这里只钉展示）。
        keyboardPrefs.chooseMode(TvKeyboardMode.System)
        renderSettings()
        scrollSettingsIntoView("键盘")
        compose.onNodeWithText("系统键盘").assertExists()
        assertEquals("system", keyboardPrefs.mode.id)
    }

    // ------------------------------------------------------------ 外观

    @Test
    fun `swatch click picks the preset`() {
        renderSettings()
        scrollSettingsToBottom()
        // 缺省未设置：行值是蓝。跨源开关 + 五枚播放开关之后的第一枚色块是琥珀。
        compose.onNodeWithText("蓝").assertExists()
        compose.onAllNodes(bareClickables)[6].performClick()
        settle()
        assertEquals(DvAccentPreset.Amber, appearance.preset)
        compose.onNodeWithText("琥珀").assertExists()
    }

    @Test
    fun `custom accent shows the reset row and resets to default`() {
        appearance.setCustom(0x123456, persist = true)
        renderSettings()
        compose.onNodeWithText("自定义").assertExists()
        scrollSettingsToBottom()
        compose.onNodeWithText("恢复默认主题色").performClick()
        settle()
        compose.onNodeWithText("恢复默认主题色").assertDoesNotExist()
        compose.onNodeWithText("蓝").assertExists()
        assertEquals(null, appearance.preset)
        assertEquals(false, appearance.isCustom)
    }

    // ------------------------------------------------------------ 关于 / 更新

    @Test
    fun `about group shows version core and the blocked update check`() {
        renderSettings()
        compose.onNodeWithText("版本").assertExists()
        compose.onNodeWithText("核心").assertExists()
        // 核心 .so 不在 JVM 测试里：DvCore.version 兜底「unavailable（原因）」，
        // 原因随环境变化，按前缀匹配。
        awaitUi {
            compose.onAllNodes(SemanticsMatcher("core version unavailable") { node ->
                SemanticsProperties.Text in node.config &&
                    node.config[SemanticsProperties.Text].any { it.text.startsWith("unavailable") }
            }).fetchSemanticsNodes().isNotEmpty()
        }
        // 组合自动检查可能命中套件共享的更新缓存（TTL 10 分钟，Robolectric
        // 同配置类共享类加载器），未必落失败态；手动检查走 force 路径绕过
        // 缓存，断网夹具下必败。检查未收敛时点击是空操作，重试到失败态出现。
        scrollSettingsIntoView("检查更新")
        val deadline = System.currentTimeMillis() + 15_000
        var failed = false
        while (!failed && System.currentTimeMillis() < deadline) {
            compose.onNodeWithText("检查更新").performClick()
            settle()
            failed = compose.onAllNodes(hasText("检查失败")).fetchSemanticsNodes().isNotEmpty()
            if (!failed) Thread.sleep(100)
        }
        assertTrue("更新检查应在断网下落到失败态", failed)
    }

    @Test
    fun `download proxy row defaults to gh-proxy and the input dialog saves an edit`() {
        renderSettings()
        scrollSettingsIntoView("下载加速")
        // 缺省值与手机 / 桌面端一致：gh-proxy 前缀。
        compose.onNodeWithText("https://gh-proxy.org/").assertExists()
        compose.onNodeWithText("下载加速").performClick()
        // 输入弹层：草稿回显当前值。行节点合并了标题 / 说明 / 值三段文本，
        // 草稿节点只含代理值一段，按这个形状区分（不依赖组合顺序）。
        compose.onNode(dialogDraftMatcher("https://gh-proxy.org/")).assertExists()
        // 追加一个字符后保存：落盘 + 行值跟上（编辑即存，同手机侧）。
        compose.onNodeWithText("z").performClick()
        compose.onNodeWithText("完成").performClick()
        settle()
        assertEquals("https://gh-proxy.org/z", UpdatePrefs(context).githubProxy)
        compose.onNodeWithText("https://gh-proxy.org/z").assertExists()
        // BACK / 取消不落盘：重开弹层退出不改值。
        compose.onNodeWithText("下载加速").performClick()
        compose.onNode(dialogDraftMatcher("https://gh-proxy.org/z")).assertExists()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals("https://gh-proxy.org/z", UpdatePrefs(context).githubProxy)
    }

    /** 文本节点只含 [text] 一段（设置行的值节点合并了多段文本，天然区分）。 */
    private fun dialogDraftMatcher(text: String) = SemanticsMatcher("single-text $text") { node ->
        SemanticsProperties.Text in node.config &&
            node.config[SemanticsProperties.Text].singleOrNull()?.text == text
    }

    // ------------------------------------------------------------ 更新弹层（直接组）

    private val release = UpdateChecker.Release(
        version = "0.2.0",
        notes = "# 标题\n- 修复一\n- 新增二\n",
        apkUrl = "https://example.com/apk",
        sizeBytes = 52 * 1024 * 1024,
    )

    @Test
    fun `update dialog shows version size and parsed notes with download and cancel only`() {
        var dismissed = 0
        var downloaded = 0
        compose.setContent {
            DvTheme(darkTheme = true) {
                TvUpdateDialog(
                    version = "0.1.0",
                    release = release,
                    downloading = null,
                    onDismiss = { dismissed++ },
                    onDownload = { downloaded++ },
                )
            }
        }
        compose.onNodeWithText("发现新版本 0.2.0").assertExists()
        compose.onNodeWithText("当前 0.1.0 · 安装包 52 MB").assertExists()
        // 更新内容与手机端同一份解析：# 行成标题、列表符剥掉、不再原样透传。
        compose.onNodeWithText("标题").assertExists()
        compose.onNodeWithText("修复一").assertExists()
        compose.onNodeWithText("新增二").assertExists()
        compose.onNodeWithText("# 标题").assertDoesNotExist()
        compose.onNodeWithText("- 修复一").assertDoesNotExist()
        // 按钮契约：只有「下载」「取消」，没有手机端的「下载页」手动下载入口。
        compose.onNodeWithText("下载").performClick()
        assertEquals(1, downloaded)
        compose.onNodeWithText("取消").performClick()
        assertEquals(1, dismissed)
    }

    @Test
    fun `update dialog downloading state shows progress and disables both buttons`() {
        compose.setContent {
            DvTheme(darkTheme = true) {
                TvUpdateDialog(
                    version = "0.1.0",
                    release = release,
                    downloading = TvUpdateFlow.Downloading(
                        release,
                        done = 25L * 1024 * 1024,
                        total = 100L * 1024 * 1024,
                    ),
                    onDismiss = {},
                    onDownload = {},
                )
            }
        }
        compose.onNodeWithText("正在下载 0.2.0").assertExists()
        compose.onNodeWithText("25 MB / 100 MB").assertExists()
        compose.onNodeWithText("下载中…").assertExists()
        // 两钮置灰不可点：下载语义下不挂点击（遥控 OK 落上去不触发回调）。
        assertFalse(
            "下载中「取消」不该可点",
            compose.onAllNodes(hasText("取消")).fetchSemanticsNodes()
                .any { SemanticsActions.OnClick in it.config },
        )
        assertFalse(
            "下载中「下载」不该可点",
            compose.onAllNodes(hasText("下载中…")).fetchSemanticsNodes()
                .any { SemanticsActions.OnClick in it.config },
        )
    }

    @Test
    fun `back dismisses the update dialog`() {
        var dismissed = 0
        compose.setContent {
            DvTheme(darkTheme = true) {
                TvUpdateDialog(
                    version = "0.1.0",
                    release = release,
                    downloading = null,
                    onDismiss = { dismissed++ },
                    onDownload = {},
                )
            }
        }
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals(1, dismissed)
    }

    @Test
    fun `back does not dismiss the update dialog while downloading`() {
        var dismissed = 0
        compose.setContent {
            DvTheme(darkTheme = true) {
                TvUpdateDialog(
                    version = "0.1.0",
                    release = release,
                    downloading = TvUpdateFlow.Downloading(release, 0, release.sizeBytes),
                    onDismiss = { dismissed++ },
                    onDownload = {},
                )
            }
        }
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertEquals("下载中 BACK 不该关弹层", 0, dismissed)
    }
}