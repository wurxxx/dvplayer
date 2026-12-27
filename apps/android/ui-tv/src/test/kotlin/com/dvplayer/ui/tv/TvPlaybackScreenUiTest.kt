package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 播放屏（[TvPlaybackScreen]，仅 Compose 层）的交互覆盖：控制层初始隐藏、↓ / MENU
 * 唤出底部标签行后的标签回调（选集 / 原画 / 字幕 / 音轨 / 倍速 / 设置 / 信息）、
 * 标签行 + 各内容面板（原画 / 字幕 / 音轨 / 倍速 / 设置）、选集抽屉（季胶囊 / 剧集卡 /
 * 已看完角标）、信息层（随控制层淡出）、弹出形态（面板展开时底部进度条让位、收起
 * 后恢复，标签行顶边跨标签固定）、暂停居中播放按钮、黑屏解释层、起播加载层、
 * 错误层、4.5s 淡出（焦点在标签行 / 面板里也淡出）、seek 提示自清。
 *
 * 视频槽传空内容（SurfaceView 在 app-tv 的设备回归域），TvPlaybackUi /
 * 状态全部显式注入；[FakeDvRepo] 只供 SourceBadge 读 configs。键位路由
 * （Activity 分发、焦点进出标签行）不在本层，转真盒清单。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvPlaybackScreenUiTest : TvScreenTestBase() {

    private val seekCalls = mutableListOf<Long>()
    private var pauseCalls = 0
    private var cycleAudioCalls = 0
    private var toggleSubtitleCalls = 0
    private val seasonCalls = mutableListOf<Int>()
    private val playedEpisodeCalls = mutableListOf<String>()
    private val trackCalls = mutableListOf<Pair<TvTrackPanelKind, String?>>()
    private val speedCalls = mutableListOf<Float>()
    private val aspectCalls = mutableListOf<String>()
    private val hdrCalls = mutableListOf<Boolean>()
    private val audioPassCalls = mutableListOf<Boolean>()
    private val autoNextCalls = mutableListOf<Boolean>()
    private val decodeCalls = mutableListOf<Boolean>()
    private val kernelCalls = mutableListOf<String>()
    private val discTitleCalls = mutableListOf<Int>()

    @Before
    fun setUp() {
        clearTvTestState(context)
        seekCalls.clear()
        pauseCalls = 0
        cycleAudioCalls = 0
        toggleSubtitleCalls = 0
        seasonCalls.clear()
        playedEpisodeCalls.clear()
        trackCalls.clear()
        speedCalls.clear()
        aspectCalls.clear()
        hdrCalls.clear()
        audioPassCalls.clear()
        autoNextCalls.clear()
        decodeCalls.clear()
        kernelCalls.clear()
        discTitleCalls.clear()
    }

    /** 新键位：控制层初始隐藏，测控制条 / 面板时把控制条唤出来（controlsVisible = true）。 */
    private fun visibleUi() = TvPlaybackUi().apply { controlsVisible = true }

    private fun render(
        ui: TvPlaybackUi? = null,
        title: String = "某片",
        sourceId: String = "",
        state: TvPlaybackState = TvPlaybackState(
            positionMs = 90_000,
            durationMs = 2_700_000,
            started = true,
            paused = false,
        ),
        error: String? = null,
        seasons: List<TvSeason> = emptyList(),
        activeSeason: Int = 0,
        episodes: List<TvEpisode> = emptyList(),
        episodesState: State<List<TvEpisode>>? = null,
        spec: TvSpec? = null,
        settings: TvPlaybackSettings = TvPlaybackSettings.Default,
        settingsState: State<TvPlaybackSettings>? = null,
        stateHolder: androidx.compose.runtime.MutableState<TvPlaybackState>? = null,
    ) {
        val uiState = ui ?: visibleUi()
        val repo = FakeDvRepo(context)
        if (sourceId.isNotBlank()) repo.seedSource(sourceId, "源一")
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvPlaybackScreen(
                        ui = uiState,
                        title = title,
                        sourceId = sourceId,
                        state = stateHolder?.value ?: state,
                        error = error,
                        onRetry = {},
                        onSeek = { seekCalls += it },
                        onTogglePause = { pauseCalls++ },
                        onCycleAudio = { cycleAudioCalls++ },
                        onToggleSubtitle = { toggleSubtitleCalls++ },
                        seasons = seasons,
                        activeSeason = activeSeason,
                        episodes = episodesState?.value ?: episodes,
                        onSeasonSelect = { seasonCalls += it },
                        onPlayEpisode = { playedEpisodeCalls += it },
                        spec = spec,
                        onSelectTrack = { kind, id -> trackCalls += kind to id },
                        onSelectDiscTitle = { index -> discTitleCalls += index },
                        onSetSpeed = { speedCalls += it },
                        onSetAspect = { aspectCalls += it },
                        settings = settingsState?.value ?: settings,
                        onToggleHdrPassthrough = { hdrCalls += it },
                        onToggleAudioPassthrough = { audioPassCalls += it },
                        onToggleAutoNext = { autoNextCalls += it },
                        onToggleDecodeMode = { decodeCalls += it },
                        onSwitchKernel = { kernelCalls += it },
                        video = { /* 视频槽：设备域，测试传空。 */ },
                    )
                }
            }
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
     * 起播加载形态断言：「正在加载…」提示存在（小转圈 + 文字），且没有胶囊
     * 组件——起播期只浮文字提示，不摆深色玻璃胶囊背景。
     */
    private fun assertStartupLoadingHint() {
        compose.onNodeWithText("正在加载…").assertExists()
        compose.onNodeWithTag("tvStartupLoadingHint").assertExists()
        assertEquals(
            "起播期只应摆文字提示，不应有胶囊组件",
            0,
            compose.onAllNodesWithTag("tvBufferingPill").fetchSemanticsNodes().size,
        )
    }

    // ------------------------------------------------------------ 初始隐藏

    @Test
    fun `controls start hidden and only appear after a wake key`() {
        val ui = TvPlaybackUi()
        render(ui = ui)
        // 初始隐藏：标题 / 标签行 / 时间都不在屏上。
        compose.onNodeWithText("原画").assertDoesNotExist()
        compose.onNodeWithText("信息").assertDoesNotExist()
        compose.onNodeWithText("某片").assertDoesNotExist()
        // ↓ / MENU 唤出（这里直接翻 controlsVisible，等价于路由结果）。
        ui.controlsVisible = true
        settle()
        advanceFrames()
        compose.onNodeWithText("某片").assertExists()
        compose.onNodeWithText("原画").assertExists()
        compose.onNodeWithText("信息").assertExists()
    }

    // ------------------------------------------------------------ 控制条

    @Test
    fun `control bar shows title badge clock tag row and key hint`() {
        render(sourceId = "s1")
        compose.onNodeWithText("某片").assertExists()
        compose.onNodeWithText("源一").assertExists()
        compose.onNodeWithText("01:30").assertExists()
        compose.onNodeWithText("45:00").assertExists()
        // 控制条不再有后退 / 暂停 / 前进胶囊，直接显示标签行。
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("前进 10s").assertDoesNotExist()
        compose.onNodeWithText("原画").assertExists()
        compose.onNodeWithText("字幕").assertExists()
        compose.onNodeWithText("音轨").assertExists()
        compose.onNodeWithText("倍速 · 1.0×").assertExists()
        compose.onNodeWithText("设置").assertExists()
        compose.onNodeWithText("信息").assertExists()
        // 无选集（episodesAvailable 缺省 false）：选集标签不出，别摆死标签。
        compose.onNodeWithText("选集").assertDoesNotExist()
        compose.onNodeWithText("OK 播放/暂停 · ←/→ 快进/快退（长按加速）· ↓/MENU 控制条")
            .assertExists()
    }

    @Test
    fun `top bar title shows series name with season episode badge`() {
        // 剧集顶栏标题：桌面端格式「剧名  SxxExx」（两个空格、季 / 集号两位补零），
        // 与控制条一起显示、旁边摆源徽标。标题怎么拼是纯逻辑，钉在
        // TvPlaybackActivityTest 的 episodeTopBarTitle 用例。
        render(title = "泪雨王国  S01E02", sourceId = "s1")
        compose.onNodeWithText("泪雨王国  S01E02").assertExists()
        compose.onNodeWithText("源一").assertExists()
    }

    @Test
    fun `center play button shows while paused and hides while playing`() {
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000, paused = true, started = true))
        advanceFrames()
        compose.onNodeWithContentDescription("播放").assertExists()
    }

    @Test
    fun `center play button is absent while playing`() {
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000, paused = false, started = true))
        advanceFrames()
        compose.onNodeWithContentDescription("播放").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 面板：标签行 + 内容

    @Test
    fun `audio chip opens the tab panel with audio tracks`() {
        val ui = visibleUi()
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                started = true,
                audios = listOf(
                    TvTrack("a1", "国语音轨", selected = true),
                    TvTrack("a2", "英语音轨", selected = false),
                ),
            ),
        )
        compose.onNodeWithText("音轨").performClick()
        settle()
        assertTrue(ui.panelOpen)
        assertEquals(TvPlaybackTab.AUDIO, ui.activeTab)
        // 标签行出现 + 面板内容有两条音轨。
        compose.onNodeWithText("英语音轨").assertExists()
        compose.onNodeWithText("原画").assertExists()
        // 标签聚焦即展开：面板已开，选轨回调带轨道 id；选完面板保持展开。
        compose.onNodeWithText("英语音轨").performClick()
        assertEquals(listOf(TvTrackPanelKind.AUDIO to "a2"), trackCalls)
        settle()
        assertTrue(ui.panelOpen)
        assertEquals(TvPlaybackTab.AUDIO, ui.activeTab)
    }

    // ------------------------------------------------------------ 光盘标题面板

    private fun discUi() = visibleUi().apply {
        discTitles = listOf(
            TvDiscTitle(index = 0, label = "标题 1 · 1:42:00", current = true),
            TvDiscTitle(index = 1, label = "标题 2 · 00:05:00"),
            TvDiscTitle(index = 2, label = "盘内菜单", isMenu = true),
        )
    }

    @Test
    fun `titles tab is absent without a disc title list`() {
        // 非盘片源（标题表为空）：标签行不摆死标签。
        render()
        compose.onNodeWithText("标题").assertDoesNotExist()
    }

    @Test
    fun `titles tab appears for discs`() {
        render(ui = discUi())
        compose.onNodeWithText("标题").assertExists()
    }

    @Test
    fun `titles tab opens the disc title panel and selecting switches title`() {
        val ui = discUi()
        render(ui = ui)
        compose.onNodeWithText("标题").performClick()
        settle()
        assertEquals(TvPlaybackTab.TITLES, ui.activeTab)
        assertTrue(ui.panelOpen)
        // 面板内容：标题行 + 盘内菜单项都在。
        compose.onNodeWithText("标题 1 · 1:42:00").assertExists()
        compose.onNodeWithText("标题 2 · 00:05:00").assertExists()
        compose.onNodeWithText("盘内菜单").assertExists()
        // 选行：回调带标题索引；选完面板保持展开（同选轨口径）。
        compose.onNodeWithText("标题 2 · 00:05:00").performClick()
        assertEquals(listOf(1), discTitleCalls)
        settle()
        assertTrue(ui.panelOpen)
        assertEquals(TvPlaybackTab.TITLES, ui.activeTab)
    }

    @Test
    fun `disc menu row selects the menu entry index`() {
        val ui = discUi()
        render(ui = ui)
        compose.onNodeWithText("标题").performClick()
        settle()
        compose.onNodeWithText("盘内菜单").performClick()
        // 菜单项的索引也在标题表里（内核 edition 合成项），选中即进盘菜单。
        assertEquals(listOf(2), discTitleCalls)
    }

    @Test
    fun `subtitle panel has an off row and keeps panel after selecting`() {
        val ui = visibleUi()
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                started = true,
                subtitles = listOf(
                    TvTrack("s1", "中文", selected = true),
                    TvTrack("s2", "英文", selected = false),
                ),
            ),
        )
        compose.onNodeWithText("字幕").performClick()
        settle()
        assertEquals(TvPlaybackTab.SUBTITLE, ui.activeTab)
        compose.onNodeWithText("英文").assertExists()
        // 字幕面板多一行「关」；点它交 null。
        compose.onNodeWithText("关").performClick()
        assertEquals(listOf(TvTrackPanelKind.SUBTITLE to null), trackCalls)
        settle()
        assertTrue(ui.panelOpen)
    }

    @Test
    fun `original tab shows aspect options and quality source`() {
        val ui = visibleUi()
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 60_000, started = true, videoCodec = "hev1"),
            spec = TvSpec(kernel = "MPV", resolution = "3840×2160", dynamicRange = "HDR10", note = null),
        )
        compose.onNodeWithText("原画").performClick()
        settle()
        assertEquals(TvPlaybackTab.ORIGINAL, ui.activeTab)
        compose.onNodeWithText("画面比例").assertExists()
        compose.onNodeWithText("适应").assertExists()
        compose.onNodeWithText("16:9").assertExists()
        compose.onNodeWithText("当前解码 · 硬解 · hev1").assertExists()
        compose.onNodeWithText("16:9").performClick()
        assertEquals(listOf("16:9"), aspectCalls)
    }

    @Test
    fun `speed tab sets speed and restores original`() {
        val ui = visibleUi()
        render(ui = ui)
        compose.onNodeWithText("倍速 · 1.0×").performClick()
        settle()
        assertEquals(TvPlaybackTab.SPEED, ui.activeTab)
        compose.onNodeWithText("1.5×").assertExists()
        compose.onNodeWithText("2.0×").assertExists()
        compose.onNodeWithText("0.5×").assertExists()
        compose.onNodeWithText("1.5×").performClick()
        assertEquals(listOf(1.5f), speedCalls)
        assertEquals(1.5f, ui.speed)
        settle()
        assertTrue(ui.panelOpen)
    }

    @Test
    fun `settings tab toggles passthrough options and decode mode`() {
        val ui = visibleUi()
        val state = mutableStateOf(
            TvPlaybackSettings(
                hdrPassthrough = true,
                audioPassthrough = true,
                autoNext = false,
                hardwareDecode = true,
                decodeSwitchable = true,
            ),
        )
        render(ui = ui, settingsState = state)
        compose.onNodeWithText("设置").performClick()
        settle()
        assertEquals(TvPlaybackTab.SETTINGS, ui.activeTab)
        compose.onNodeWithText("HDR 直出").assertExists()
        compose.onNodeWithText("音频直通").assertExists()
        compose.onNodeWithText("自动连播").assertExists()
        compose.onNodeWithText("解码方式").assertExists()
        // 每次回调模拟 Activity 写回：settings 状态更新，行刷新、第二次点击得到反向值。
        compose.onNodeWithText("HDR 直出").performClick()
        assertEquals(listOf(false), hdrCalls)
        state.value = state.value.copy(hdrPassthrough = false)
        settle()
        compose.onNodeWithText("关闭（一律 SDR）").assertExists()
        compose.onNodeWithText("HDR 直出").performClick()
        assertEquals(listOf(false, true), hdrCalls)
        state.value = state.value.copy(hdrPassthrough = true)
        settle()
        compose.onNodeWithText("音频直通").performClick()
        assertEquals(listOf(false), audioPassCalls)
        // 自动连播 / 解码方式在面板最下面（滚动容器限高 300dp）：滚到可见再点。
        compose.onNodeWithText("自动连播").performScrollTo()
        compose.onNodeWithText("自动连播").performClick()
        settle()
        assertEquals(listOf(true), autoNextCalls)
        // 「解码方式」行在面板最底（滚动容器限高 300dp）：滚到可见后整行点击。
        // Row 的 onClick 闭包捕获组合时的 settings（hardwareDecode=true）→ 回调 false。
        compose.onNodeWithText("解码方式").performScrollTo()
        compose.onNode(hasText("解码方式") and hasClickAction()).performClick()
        settle()
        assertEquals(listOf(false), decodeCalls)
    }

    @Test
    fun `decode mode row is inert when the kernel cannot switch decode`() {
        val ui = visibleUi()
        render(
            ui = ui,
            settings = TvPlaybackSettings(
                hardwareDecode = true,
                decodeSwitchable = false,
            ),
        )
        compose.onNodeWithText("设置").performClick()
        settle()
        compose.onNode(hasText("解码方式") and hasClickAction()).performScrollTo().performClick()
        settle()
        assertTrue(decodeCalls.isEmpty())
    }

    @Test
    fun `kernel row switches to the other kernel when clicked`() {
        val ui = visibleUi()
        val state = mutableStateOf(
            TvPlaybackSettings(
                kernelSwitchable = listOf("MPV", "Media3"),
                currentKernel = "Media3",
            ),
        )
        render(ui = ui, settingsState = state)
        compose.onNodeWithText("设置").performClick()
        settle()
        compose.onNodeWithText("内核").assertExists()
        compose.onNodeWithText("当前：Media3（OK 切到 MPV）").assertExists()
        // 右侧显示当前内核名称徽标（不是「开 / 关」开关）。
        compose.onNodeWithText("Media3").assertExists()
        compose.onNode(hasText("内核") and hasClickAction()).performClick()
        settle()
        assertEquals(listOf("MPV"), kernelCalls)
    }

    @Test
    fun `kernel row shows blocked reason and still reports click`() {
        val ui = visibleUi()
        render(
            ui = ui,
            settings = TvPlaybackSettings(
                kernelSwitchable = listOf("MPV", "Media3"),
                currentKernel = "Media3",
                kernelBlockedNote = "10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解",
            ),
        )
        compose.onNodeWithText("设置").performClick()
        settle()
        compose.onNodeWithText("10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解").assertExists()
        compose.onNodeWithText("Media3").assertExists()
        compose.onNode(hasText("内核") and hasClickAction()).performClick()
        settle()
        // 点击仍回调（由上层弹操作提示说明被阻止），不静默吞按键。
        assertEquals(listOf("MPV"), kernelCalls)
    }

    @Test
    fun `kernel row is hidden when no kernel is switchable`() {
        val ui = visibleUi()
        render(ui = ui, settings = TvPlaybackSettings(kernelSwitchable = emptyList()))
        compose.onNodeWithText("设置").performClick()
        settle()
        compose.onNodeWithText("内核").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 选集

    @Test
    fun `episode chip opens the drawer when episodes are available`() {
        val ui = visibleUi().apply { episodesAvailable = true }
        render(
            ui = ui,
            episodes = listOf(
                TvEpisode(id = "e1", title = "第 1 集", image = null, current = true),
            ),
        )
        compose.onNodeWithText("选集").assertExists()
        compose.onNodeWithText("选集").performClick()
        settle()
        assertTrue(ui.drawerOpen)
        assertTrue(ui.panelOpen)
        assertEquals(TvPlaybackTab.EPISODES, ui.activeTab)
    }

    @Test
    fun `episode chip stays away on live even with episodes`() {
        // 直播没有选集：即使 episodesAvailable 为真也不出胶囊。
        val ui = visibleUi().apply {
            live = true
            episodesAvailable = true
        }
        render(ui = ui, state = TvPlaybackState(positionMs = 0, durationMs = 0))
        compose.onNodeWithText("选集").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 规格 chips

    @Test
    fun `spec pills render the fields that are known`() {
        render(
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 90_000,
                started = true,
                videoCodec = "hev1",
            ),
            spec = TvSpec(
                kernel = "MPV",
                decode = "硬解",
                container = "MKV",
                resolution = "3840×2160",
                frameRate = "23.976fps",
                dynamicRange = "Dolby Vision",
                note = "DV P5 只播 BL",
            ),
        )
        // 一项一签：内核 / 解码 / 容器 / 编码 / 分辨率 / 帧率 / 动态范围各自独立。
        compose.onNodeWithText("MPV").assertExists()
        compose.onNodeWithText("硬解").assertExists()
        compose.onNodeWithText("MKV").assertExists()
        compose.onNodeWithText("hev1").assertExists()
        compose.onNodeWithText("3840×2160").assertExists()
        compose.onNodeWithText("23.976fps").assertExists()
        compose.onNodeWithText("Dolby Vision").assertExists()
        // 路由长文案不再上 chips（只在信息层展示）。
        compose.onNodeWithText("DV P5 只播 BL").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 信息层

    @Test
    fun `info chip opens the info layer with the session fields`() {
        val ui = visibleUi()
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                started = true,
                videoCodec = "hev1",
                audios = listOf(TvTrack("a1", "国语音轨", selected = true)),
                subtitles = listOf(
                    TvTrack("s1", "中文", selected = true),
                    TvTrack("s2", "英文", selected = false),
                ),
            ),
            spec = TvSpec(
                kernel = "MPV",
                decode = "硬解",
                container = "MKV",
                resolution = "1920×1080",
                frameRate = "23.976fps",
                dynamicRange = null,
                note = "降级原因",
            ),
        )
        compose.onNodeWithText("信息").performClick()
        settle()
        assertTrue(ui.infoOpen)
        advanceFrames()
        compose.onNodeWithText("内核").assertExists()
        // 弹出形态（信息层展开）下规格 chips 让位：MPV / 硬解 / MKV 只出现在
        // 信息层对应行各一处（信息层与 chips 同源同值，内核只此一处来源）。
        assertTextCount("MPV", 1)
        compose.onNodeWithText("解码").assertExists()
        assertTextCount("硬解", 1)
        compose.onNodeWithText("容器").assertExists()
        assertTextCount("MKV", 1)
        // 视频行：编码 · 分辨率 · 帧率拼接（动态范围缺省不占位）。
        compose.onNodeWithText("hev1 · 1920×1080 · 23.976fps").assertExists()
        compose.onNodeWithText("国语音轨").assertExists()
        compose.onNodeWithText("开 / 2 条").assertExists()
        // note 是路由说明，只进信息层「说明」行，不再上 chips；「降级」行不占位。
        compose.onNodeWithText("说明").assertExists()
        compose.onNodeWithText("降级").assertDoesNotExist()
        assertTextCount("降级原因", 1)
        // 标签聚焦即显示信息层；点其它标签自动收起信息层。
        compose.onNodeWithText("原画").performClick()
        settle()
        assertFalse(ui.infoOpen)
        assertTrue(ui.panelOpen)
    }

    @Test
    fun `info layer puts degradation under the degradation row`() {
        val ui = visibleUi()
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 60_000, started = true),
            spec = TvSpec(
                kernel = "MPV",
                resolution = "3840×2160",
                dynamicRange = "DV P5 → SDR",
                degradation = "DV P5 → SDR（需代理）",
                note = "DV 原盘 → mpv 整形",
            ),
        )
        ui.infoOpen = true
        settle()
        advanceFrames()
        compose.onNodeWithText("降级").assertExists()
        compose.onNodeWithText("说明").assertExists()
        // 弹出形态（信息层展开）下规格 chips 让位：降级原因只出现在信息层
        // 「降级」行一处；路由说明同样只进信息层「说明」行。
        assertTextCount("DV P5 → SDR（需代理）", 1)
        assertTextCount("DV 原盘 → mpv 整形", 1)
    }

    @Test
    fun `info layer shows dashes when nothing is known`() {
        val ui = visibleUi()
        render(ui = ui, state = TvPlaybackState(positionMs = 0, durationMs = 60_000, started = true))
        ui.infoOpen = true
        settle()
        advanceFrames()
        // 无 spec：内核 / 降级 / 说明行不占位；视频与音轨两行都给「—」。
        compose.onNodeWithText("内核").assertDoesNotExist()
        compose.onNodeWithText("降级").assertDoesNotExist()
        compose.onNodeWithText("说明").assertDoesNotExist()
        assertTextCount("—", 2)
        compose.onNodeWithText("关 / 0 条").assertExists()
    }

    @Test
    fun `info panel closes together with the control bar on fade`() {
        // 信息面板并入控制层：控制条淡出时一起收，不再单独悬在屏上。
        val ui = visibleUi()
        render(ui = ui)
        compose.onNodeWithText("信息").performClick()
        settle()
        assertTrue(ui.infoOpen)
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        assertFalse(ui.controlsVisible)
        assertFalse(ui.infoOpen)
        compose.onNodeWithText("关 / 0 条").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 弹出形态

    @Test
    fun `popup form hides the progress bar and restores it after close`() {
        val ui = visibleUi()
        render(ui = ui)
        // 控制条形态：时钟 + 进度条在屏。
        compose.onNodeWithText("01:30").assertExists()
        compose.onNodeWithText("45:00").assertExists()
        // 展开面板（弹出形态）：底部进度条让位，时钟收起。
        ui.focusTag(TvPlaybackTab.ORIGINAL)
        settle()
        advanceFrames()
        assertTrue(ui.panelOpen)
        compose.onNodeWithText("01:30").assertDoesNotExist()
        compose.onNodeWithText("45:00").assertDoesNotExist()
        // 收起控制层（BACK 口径）再唤出：回控制条形态，进度条恢复。
        ui.closeControls()
        settle()
        advanceFrames()
        ui.controlsVisible = true
        settle()
        advanceFrames()
        compose.onNodeWithText("01:30").assertExists()
        compose.onNodeWithText("45:00").assertExists()
    }

    @Test
    fun `popup form keeps the tag row top edge stable across tabs`() {
        val ui = visibleUi().apply { focusTag(TvPlaybackTab.ORIGINAL) }
        render(ui = ui)
        settle()
        advanceFrames()
        // 各标签内容量不同（设置面板最长、原画最短），弹出形态顶边不动：
        // 用未聚焦的「信息」标签量上沿，避开聚焦样式对节点尺寸的干扰。
        val originalTop = compose.onNodeWithText("信息").fetchSemanticsNode().boundsInRoot.top
        ui.focusTag(TvPlaybackTab.SETTINGS)
        settle()
        advanceFrames()
        val settingsTop = compose.onNodeWithText("信息").fetchSemanticsNode().boundsInRoot.top
        assertEquals(originalTop, settingsTop)
        // 内容确实换了（设置面板在屏），排除「没切换所以顶边没动」的假阳性。
        compose.onNodeWithText("HDR 直出").assertExists()
    }

    // ------------------------------------------------------------ 选集抽屉

    @Test
    fun `episode drawer replaces the bar and plays an episode`() {
        val ui = visibleUi().apply { activeTab = TvPlaybackTab.EPISODES }
        render(
            ui = ui,
            episodes = listOf(
                TvEpisode(id = "e1", title = "第 1 集", image = null, current = false),
                TvEpisode(id = "e2", title = "第 2 集", image = null, current = true),
            ),
        )
        ui.panelOpen = true
        ui.drawerOpen = true
        ui.barFocused = true
        ui.tagRowFocused = true
        settle()
        advanceFrames()
        // 抽屉（选集标签）开着时标签行仍在，旧的胶囊行不复存在。
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("原画").assertExists()
        compose.onNodeWithText("第 1 集").assertExists()
        compose.onNodeWithText("第 2 集").assertExists()
        // 当前集角标；抽屉展开但焦点还在标签行：统一只留底部一条提示（不重复）。
        compose.onNodeWithText("正在播").assertExists()
        compose.onAllNodesWithText("←→ 切标签 · ↓/OK 进内容 · BACK 隐藏控制条")
            .assertCountEquals(1)
        // 点集卡换集（卡整体可点）。
        compose.onNodeWithText("第 1 集").performClick()
        assertEquals(listOf("e1"), playedEpisodeCalls)
    }

    @Test
    fun `episode drawer opens scrolled to the current episode`() {
        val ui = visibleUi().apply {
            episodesAvailable = true
            focusTag(TvPlaybackTab.EPISODES)
        }
        render(
            ui = ui,
            episodes = (1..12).map { i ->
                TvEpisode(id = "e$i", title = "第 $i 集", image = null, current = i == 9)
            },
        )
        settle()
        advanceFrames()
        // 打开抽屉就滚到当前集：第 9 集在视口内，第 1 集已滚出视口（懒加载不组合）。
        compose.onNodeWithText("第 9 集").assertExists()
        compose.onNodeWithText("第 1 集").assertDoesNotExist()
    }

    @Test
    fun `switching to a season without the current episode scrolls to the first`() {
        val ui = visibleUi().apply {
            episodesAvailable = true
            focusTag(TvPlaybackTab.EPISODES)
        }
        val episodes = mutableStateOf(
            (1..12).map { i -> TvEpisode(id = "s1e$i", title = "第 $i 集", image = null, current = i == 9) },
        )
        render(ui = ui, episodesState = episodes)
        settle()
        advanceFrames()
        // 第 1 季滚到当前集（第 9 集）。
        compose.onNodeWithText("第 9 集").assertExists()
        compose.onNodeWithText("第 1 集").assertDoesNotExist()
        // 换到没有当前集的一季：回到本季开头，别停在上一季滚到的位置。
        episodes.value = (1..12).map { i ->
            TvEpisode(id = "s2e$i", title = "第 $i 集", image = null, current = false)
        }
        settle()
        advanceFrames()
        compose.onNodeWithText("第 1 集").assertExists()
        compose.onNodeWithText("第 9 集").assertDoesNotExist()
    }

    @Test
    fun `multi season drawer shows season chips and selects`() {
        val ui = visibleUi().apply { activeTab = TvPlaybackTab.EPISODES }
        render(
            ui = ui,
            seasons = listOf(TvSeason(id = "1", title = "第一季"), TvSeason(id = "2", title = "第二季")),
            activeSeason = 0,
            episodes = listOf(TvEpisode(id = "e1", title = "第 1 集", image = null, current = true)),
        )
        ui.panelOpen = true
        ui.drawerOpen = true
        ui.barFocused = true
        ui.tagRowFocused = true
        settle()
        advanceFrames()
        compose.onNodeWithText("第一季").assertExists()
        compose.onNodeWithText("第二季").assertExists()
        // 焦点还在标签行：统一底部提示（进内容后提示随焦点层走，见下一测试）。
        compose.onAllNodesWithText("←→ 切标签 · ↓/OK 进内容 · BACK 隐藏控制条")
            .assertCountEquals(1)
        compose.onNodeWithText("第二季").performClick()
        assertEquals(listOf(1), seasonCalls)
    }

    @Test
    fun `drawer hints follow the focused layer`() {
        // 多季进内容：焦点在剧集行 ↑ 回季胶囊；焦点在季胶囊行 ↑ 回标签行。
        // drawerOnSeasons 真机由胶囊 onFocusChanged 维护，这里直接置值钉文案。
        val ui = TvPlaybackUi().apply {
            controlsVisible = true
            episodesAvailable = true
            focusTag(TvPlaybackTab.EPISODES)
            focusPanelContent()
        }
        render(
            ui = ui,
            seasons = listOf(TvSeason(id = "1", title = "第一季"), TvSeason(id = "2", title = "第二季")),
            activeSeason = 0,
            episodes = listOf(TvEpisode(id = "e1", title = "第 1 集", image = null, current = true)),
        )
        settle()
        advanceFrames()
        compose.onAllNodesWithText("OK 换集 · ←→ 移焦 · ↑ 回季胶囊 · BACK 隐藏控制条")
            .assertCountEquals(1)
        ui.drawerOnSeasons = true
        settle()
        compose.onAllNodesWithText("OK 选季 · ↓ 进剧集 · ↑ 回标签行 · BACK 隐藏控制条")
            .assertCountEquals(1)
    }

    @Test
    fun `single season drawer content hint goes back to tag row`() {
        // 单季进内容：没有季胶囊，↑ 直接回标签行。
        val ui = TvPlaybackUi().apply {
            controlsVisible = true
            episodesAvailable = true
            focusTag(TvPlaybackTab.EPISODES)
            focusPanelContent()
        }
        render(
            ui = ui,
            episodes = listOf(TvEpisode(id = "e1", title = "第 1 集", image = null, current = true)),
        )
        settle()
        advanceFrames()
        compose.onAllNodesWithText("OK 换集 · ←→ 移焦 · ↑ 回标签行 · BACK 隐藏控制条")
            .assertCountEquals(1)
    }

    @Test
    fun `drawer without episodes hints instead of an empty list`() {
        val ui = visibleUi().apply { activeTab = TvPlaybackTab.EPISODES }
        render(ui = ui)
        ui.panelOpen = true
        ui.drawerOpen = true
        settle()
        advanceFrames()
        compose.onNodeWithText("这条没有选集").assertExists()
    }

    @Test
    fun `finished episode shows the finished badge and not the progress bar`() {
        val ui = visibleUi().apply { activeTab = TvPlaybackTab.EPISODES }
        render(
            ui = ui,
            episodes = listOf(
                TvEpisode(id = "e1", title = "第 1 集", image = null, current = false, progress = 1f),
                TvEpisode(id = "e2", title = "第 2 集", image = null, current = true, progress = 0.4f),
            ),
        )
        ui.panelOpen = true
        ui.drawerOpen = true
        settle()
        advanceFrames()
        // ≥ 98% 算看完：标「已看完」；中间进度不画角标（进度条无文本语义）。
        compose.onNodeWithText("已看完").assertExists()
        assertEquals(1, compose.onAllNodes(hasText("已看完")).fetchSemanticsNodes().size)
        // 两集卡都在：看完的那集没有「正在播」。
        compose.onNodeWithText("第 1 集").assertExists()
        compose.onNodeWithText("第 2 集").assertExists()
    }

    // ------------------------------------------------------------ 黑屏 / 加载 / 错误

    @Test
    fun `no video watchdog explains on screen`() {
        render(
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                started = true,
                noVideo = true,
                videoCodec = "dvh1",
            ),
            spec = TvSpec(
                kernel = "MPV",
                resolution = "3840×2160",
                dynamicRange = "Dolby Vision",
                note = null,
            ),
        )
        // Dolby Vision 口径的文案（纯函数口径已在 TvPlaybackTextTest，这里钉上屏）。
        compose.onNodeWithText(
            "Dolby Vision 片源（dvh1 · 3840×2160）：这台设备没有出画面。" +
                "可换非 Dolby Vision 片源，或换支持 Dolby Vision 的设备。",
        ).assertExists()
    }

    @Test
    fun `no video hint is hidden while the drawer is open`() {
        val ui = visibleUi().apply { activeTab = TvPlaybackTab.EPISODES }
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000, started = true, noVideo = true), ui = ui)
        ui.panelOpen = true
        ui.drawerOpen = true
        settle()
        advanceFrames()
        compose.onNode(hasText("没有出画面")).assertDoesNotExist()
    }

    @Test
    fun `loading phase shows loading text until playback starts`() {
        // 起播期浮「正在加载…」加载提示（小转圈 + 文字、无胶囊背景）：时长
        // 未知 / 未起播时一直显示，内核报 started 后收掉。
        render(ui = TvPlaybackUi(), state = TvPlaybackState(positionMs = 0, durationMs = 0))
        assertStartupLoadingHint()
    }

    @Test
    fun `error layer replaces the controls and states the reason`() {
        render(
            state = TvPlaybackState(positionMs = 0, durationMs = 60_000),
            error = "内核初始化失败",
        )
        compose.onNodeWithText("播放失败").assertExists()
        compose.onNodeWithText("内核初始化失败").assertExists()
        compose.onNodeWithText("按 OK 重试 · BACK 退出").assertExists()
        // 控制层让位。
        advanceFrames()
        compose.onNodeWithText("原画").assertDoesNotExist()
        compose.onNodeWithText("正在加载…").assertDoesNotExist()
    }

    @Test
    fun `error occurrence clears control layer flags like a hide path`() {
        // 出错强制控制层让位（chromeVisible 含 error == null）也是一条隐藏路径：
        // 焦点 / 面板标志必须同步清——否则残留在「可见但让位」的错位态，
        // OK / ↓ 被控制层分支吞掉（错误层写着「按 OK 重试」却按不通）。
        val ui = visibleUi().apply {
            focusTag(TvPlaybackTab.EPISODES)
            focusPanelContent()
        }
        assertTrue(ui.controlsVisible)
        assertTrue(ui.drawerOpen)
        render(ui = ui, error = "内核初始化失败")
        settle()
        assertFalse(ui.controlsVisible)
        assertFalse(ui.barFocused)
        assertFalse(ui.panelContentFocused)
        assertFalse(ui.drawerOpen)
        assertFalse(ui.panelOpen)
        compose.onNodeWithText("播放失败").assertExists()
    }

    // ------------------------------------------------------------ 淡出 / 活跃键 / seek 提示

    @Test
    fun `controls fade out after 4_5s idle and other keys do not wake them`() {
        val ui = visibleUi()
        render(ui = ui)
        compose.onNodeWithText("原画").assertExists()
        // 4.5s 无操作 + 淡出动画走完。
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        compose.onNodeWithText("原画").assertDoesNotExist()
        compose.onNodeWithText("某片").assertDoesNotExist()
        assertFalse(ui.controlsVisible)
        // 其它键（tick 自增）不再唤出控制层。
        ui.controlsTick += 1
        settle()
        advanceFrames()
        compose.onNodeWithText("原画").assertDoesNotExist()
        // 只有 ↓ / MENU 唤出（控制条可见性置真）。
        ui.controlsVisible = true
        settle()
        advanceFrames()
        compose.onNodeWithText("原画").assertExists()
    }

    @Test
    fun `纯进度控制条不展开菜单且播放中 4_5s 自动隐藏`() {
        val ui = visibleUi()
        render(ui = ui)
        settle()
        advanceFrames()
        // 第一下 ↓ 对应状态：底部标签行在控制条里，但不展开任何菜单面板
        compose.onNodeWithText("原画").assertExists()
        compose.onNodeWithText("画面比例").assertDoesNotExist()
        assertFalse(ui.panelOpen)
        assertFalse(ui.focusBarRequested)
        // 播放中 4.5s 无操作自动隐藏
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        assertFalse(ui.controlsVisible)
    }

    @Test
    fun `暂停自动显示控制条并保持进度可见 恢复后恢复自动隐藏`() {
        val ui = TvPlaybackUi()
        val pausedHolder = mutableStateOf(TvPlaybackState(positionMs = 90_000, durationMs = 2_700_000, started = true, paused = false))
        render(ui = ui, stateHolder = pausedHolder)
        settle()
        compose.onNodeWithText("原画").assertDoesNotExist()

        compose.runOnIdle { pausedHolder.value = pausedHolder.value.copy(paused = true) }
        settle()
        advanceFrames()
        assertTrue(ui.controlsVisible)
        compose.onNodeWithText("原画").assertExists()

        // 暂停期间超过 4.5s 也不自动隐藏。
        compose.mainClock.advanceTimeBy(6_000)
        advanceFrames()
        assertTrue(ui.controlsVisible)
        compose.onNodeWithText("原画").assertExists()

        // 恢复播放后回到 4.5s 自动隐藏逻辑。
        compose.runOnIdle { pausedHolder.value = pausedHolder.value.copy(paused = false) }
        settle()
        compose.mainClock.advanceTimeBy(5_000)
        advanceFrames()
        assertFalse(ui.controlsVisible)
    }

    @Test
    fun `focus bar request consumes flag and enters bar focus after a frame`() {
        val ui = TvPlaybackUi()
        render(ui = ui)
        settle()
        // 第一次 ↓：唤出控制层，同时请求把焦点送进第一颗标签（路由结果）。
        ui.controlsVisible = true
        ui.focusBarRequested = true
        settle()
        advanceFrames()
        // Robolectric 触摸模式下标签不可真实聚焦（requestFocus 静默落空），
        // 这里断言请求已在等帧后消费并走成功路径；真焦点落点由真盒清单验证。
        assertFalse("focusBarRequested 应在等帧后被消费", ui.focusBarRequested)
        assertTrue("请求执行后应标记标签行聚焦", ui.barFocused)
        // 标签聚焦即自动展开内容（默认第一个标签「原画」）。
        assertTrue("标签聚焦应自动展开面板", ui.panelOpen)
        assertEquals(TvPlaybackTab.ORIGINAL, ui.activeTab)
        compose.onNodeWithText("←→ 切标签 · ↓/OK 进内容 · BACK 隐藏控制条").assertExists()
    }

    @Test
    fun `controls fade out even while the bar holds focus`() {
        // 长时间不操作控制层自动收起：焦点在标签行里也照常淡出。
        val ui = visibleUi().apply { focusTag(TvPlaybackTab.ORIGINAL) }
        render(ui = ui)
        compose.onNodeWithText("原画").assertExists()
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        assertFalse(ui.controlsVisible)
        assertFalse(ui.panelOpen)
        compose.onNodeWithText("原画").assertDoesNotExist()
    }

    @Test
    fun `panel open fades out with the control layer after idle`() {
        val ui = visibleUi().apply { focusTag(TvPlaybackTab.SETTINGS) }
        render(ui = ui)
        compose.onNodeWithText("HDR 直出").assertExists()
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        assertFalse(ui.controlsVisible)
        assertFalse(ui.panelOpen)
        compose.onNodeWithText("HDR 直出").assertDoesNotExist()
    }

    @Test
    fun `panel content focus also fades out after idle`() {
        val ui = visibleUi().apply {
            focusTag(TvPlaybackTab.ORIGINAL)
            focusPanelContent()
        }
        render(ui = ui)
        compose.onNodeWithText("画面比例").assertExists()
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        assertFalse(ui.controlsVisible)
        assertFalse(ui.panelOpen)
        assertFalse(ui.panelContentFocused)
    }

    @Test
    fun `tab row hint follows real tag row focus not panel content`() {
        val ui = visibleUi().apply {
            focusTag(TvPlaybackTab.ORIGINAL)
            focusPanelContent()
        }
        render(ui = ui)
        compose.onNodeWithText("OK 确认 · ↑↓ 移焦 · ↑ 到顶回标签行 · BACK 隐藏控制条").assertExists()
        // 焦点自然移回标签行（胶囊 onFocusChanged 置真，不是请求标记）：提示行随之切到标签行口径。
        ui.focusTabRow()
        settle()
        compose.onNodeWithText("←→ 切标签 · ↓/OK 进内容 · BACK 隐藏控制条").assertExists()
    }

    @Test
    fun `focusing a tag auto opens its content and focusing info shows info panel`() {
        val ui = TvPlaybackUi().apply { controlsVisible = true }
        ui.focusTag(TvPlaybackTab.EPISODES)
        assertTrue(ui.panelOpen)
        assertTrue(ui.drawerOpen)
        assertEquals(TvPlaybackTab.EPISODES, ui.activeTab)
        assertTrue(ui.barFocused)
        ui.focusTag(TvPlaybackTab.ORIGINAL)
        assertTrue(ui.panelOpen)
        assertFalse(ui.drawerOpen)
        assertEquals(TvPlaybackTab.ORIGINAL, ui.activeTab)
        ui.focusInfoTag()
        assertTrue(ui.infoOpen)
        assertFalse(ui.panelOpen)
        assertFalse(ui.drawerOpen)
        ui.focusTag(TvPlaybackTab.SUBTITLE)
        assertFalse(ui.infoOpen)
        assertTrue(ui.panelOpen)
        assertEquals(TvPlaybackTab.SUBTITLE, ui.activeTab)
    }

    @Test
    fun `seek hint shows and clears itself after 0_9s`() {
        val ui = TvPlaybackUi().apply { seekHint = "快进 10s" }
        render(ui = ui)
        compose.onNodeWithText("快进 10s").assertExists()
        compose.mainClock.advanceTimeBy(1_000)
        settle()
        compose.onNodeWithText("快进 10s").assertDoesNotExist()
    }

    @Test
    fun `seek hint retrigger with same text restarts the clear timer`() {
        // 连续操作（连按 / 新一簇累计）出同文案：按 seekHintTick 重新计时，
        // 原到期点不清，距最后一次触发 0.9s 才自清。
        val ui = TvPlaybackUi()
        render(ui = ui)
        ui.showSeekHint("快进 10s")
        settle()
        compose.onNodeWithText("快进 10s").assertExists()
        // 0.8s 时同文案再触发（还在首次的 0.9s 窗内）。
        compose.mainClock.advanceTimeBy(800)
        ui.showSeekHint("快进 10s")
        settle()
        compose.onNodeWithText("快进 10s").assertExists()
        // 距首次触发 1.0s（已过原到期点）、距再触发 0.2s：仍在屏。
        compose.mainClock.advanceTimeBy(200)
        settle()
        compose.onNodeWithText("快进 10s").assertExists()
        // 距再触发 1.0s：自清。
        compose.mainClock.advanceTimeBy(800)
        settle()
        compose.onNodeWithText("快进 10s").assertDoesNotExist()
    }

    @Test
    fun `notice hint shows and clears itself after 2_6s`() {
        val ui = visibleUi()
        render(ui = ui)
        ui.showNotice("10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解")
        settle()
        compose.onNodeWithText("10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解").assertExists()
        compose.mainClock.advanceTimeBy(2_700)
        settle()
        compose.onNodeWithText("10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 直播直链

    @Test
    fun `live hides seek chips and shows the live marker`() {
        val ui = visibleUi().apply { live = true }
        render(
            ui = ui,
            title = "CCTV-1 综合",
            state = TvPlaybackState(positionMs = 90_000, durationMs = 0, started = true),
        )
        // 时长位显「直播」，不摆 00:00。
        compose.onNodeWithText("直播").assertExists()
        // seek 胶囊不出（直播无时长语义）。
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("前进 10s").assertDoesNotExist()
        // 键位提示换成直播口径（无 ←→ seek；选集胶囊也不出）。
        compose
            .onNodeWithText("OK 播放/暂停 · ↓/MENU 控制条 · 媒体键 播放/停止")
            .assertExists()
        compose.onNodeWithText("选集").assertDoesNotExist()
        // 已起播（started=true）后直播时长恒为 0 也不压起播加载层。
        compose.onNodeWithText("正在加载…").assertDoesNotExist()
    }

    @Test
    fun `live shows loading text before playback has started`() {
        val ui = visibleUi().apply { live = true }
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 0, paused = false, started = false),
        )
        // 起播连接期浮「正在加载…」加载提示（无胶囊背景），首帧出来即收。
        assertStartupLoadingHint()
    }

    @Test
    fun `live buffering after start shows the buffering hint without capsule`() {
        val ui = visibleUi().apply { live = true }
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 90_000,
                durationMs = 0,
                paused = false,
                buffering = true,
                started = true,
            ),
        )
        compose.mainClock.advanceTimeBy(300)
        advanceFrames()
        compose.onNodeWithText("正在缓冲…").assertExists()
        compose.onNodeWithText("正在加载…").assertDoesNotExist()
        // 缓冲期与起播期统一形态：转圈 + 文字、无胶囊背景。
        compose.onNodeWithTag("tvBufferingHint").assertExists()
        assertEquals(
            "缓冲期只应摆文字提示，不应有胶囊组件",
            0,
            compose.onAllNodesWithTag("tvBufferingPill").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `paused buffering does not show the buffering hint`() {
        // 暂停时内核可能仍报 buffering（暂停中 seek / paused-for-cache），
        // 用户自己按的暂停不该一直挂「正在缓冲…」。
        render(
            state = TvPlaybackState(
                positionMs = 90_000,
                durationMs = 60_000,
                paused = true,
                buffering = true,
                started = true,
            ),
        )
        compose.mainClock.advanceTimeBy(400)
        advanceFrames()
        compose.onNodeWithText("正在缓冲…").assertDoesNotExist()
        compose.onNodeWithTag("tvBufferingHint").assertDoesNotExist()
    }

    @Test
    fun `live with focused bar shows the bar hint without episodes`() {
        val ui = visibleUi().apply {
            live = true
            barFocused = true
        }
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 0, started = true),
        )
        compose.onNodeWithText("←→ 切标签 · ↓/OK 进内容 · BACK 隐藏控制条").assertExists()
    }

    @Test
    fun `non live at zero duration shows loading text`() {
        // 对照组（直播那条的普通条目）：时长未知时同样浮「正在加载…」加载提示。
        render(ui = TvPlaybackUi(), state = TvPlaybackState(positionMs = 0, durationMs = 0))
        assertStartupLoadingHint()
    }
}
