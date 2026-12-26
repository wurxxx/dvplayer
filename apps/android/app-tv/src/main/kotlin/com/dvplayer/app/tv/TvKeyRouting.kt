package com.dvplayer.app.tv

import android.view.KeyEvent
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvPlaybackTab
import com.dvplayer.ui.tv.TvPlaybackUi

/**
 * 播放页键路由需要的会话操作。[TvPlaybackSession] 实现它；单测用假实现
 * 替换会话，钉住 [routeTvKey] 的判定（键语义变化必须先过这里的测试）。
 */
interface TvPlaybackControls {
    /** 当前错误文案；null = 没有错误。有错时 OK 键走重试。 */
    val errorText: String?

    /** 当前播放位置（毫秒），←→ 键 seek 用。 */
    val positionMs: Long

    fun togglePause()

    fun retry()

    fun seekTo(positionMs: Long)

    /** 物理停止键：停止并退出播放。会话释放内核；页面退出由 Activity 收尾。 */
    fun stop()

    /**
     * 盘内菜单导航：菜单显示且控制层隐藏时，方向键 / OK 由 [routeTvKey] 转发
     * 到这里（mpv `discnav`，HDMV 按钮导航）；非盘片源忽略不报错。
     */
    fun discNav(action: String)
}

/**
 * 播放页物理键路由的纯函数（自 [TvPlaybackActivity.handleTvKey] 提出，
 * 判定顺序保持一致）。返回 true = 该键被消费、不进默认分发链；false =
 * 放行进默认链（View 树 / Compose 焦点系统 / OnBackPressedDispatcher）。
 *
 * 键位语义（2026-12 改：标签行聚焦即展开；内容在标签行下方展开）：
 * - 初始控制层隐藏；按上不唤出、任意键也不唤出（controlsVisible 只由 ↓ / MENU 置真）；
 * - ↓：控制层没开时唤出底部标签行并把焦点送进第一颗标签（焦点回调自动展开对应
 *   内容）；焦点在标签行时再按 ↓ 进入面板内容第一项（选集抽屉 = 剧集行，
 *   [focusPanelContent]）；
 * - MENU：同 ↓（唤出标签行；标签行聚焦时进内容，内容区聚焦时重新落第一项）；
 * - OK：标签行聚焦时进当前标签内容第一项（与 ↓ 同向）；面板 / 抽屉里交给焦点
 *   系统（选值 / 换集）；非控制态播放 / 暂停（有错重试）；媒体库加载失败时触发
 *   重新 load；
 * - ↑：不唤出控制条、不隐藏控制条。面板内容里逐项上移（放行给焦点系统），
 *   焦点在第一项（[TvPlaybackUi.panelFirstItemFocused]）时才回标签行（内容保持
 *   展开）；多季抽屉剧集行 ↑ 先回季胶囊行（[focusDrawerSeasons]）、胶囊行回
 *   标签行；标签行聚焦时无操作（控制条继续显示）；
 *   标签行聚焦时无操作（控制条继续显示）；非控制态消费但不做任何事；
 * - BACK：不在这里消费（放行进默认链的 OnBackPressedDispatcher）；Activity 在
 *   控制条可见时先隐藏控制条，隐藏时双击 BACK 退出（第一下提示「再按一次退出」，
 *   窗口内第二下才停播退出，见 [com.dvplayer.ui.tv.TvBackExitGate]）；
 * - ←→：控制层焦点里交给焦点系统（标签行里移焦切标签、内容随之切换）；
 *   非控制态 seek ±10s，长按阶梯加速（[seekStepMs]）；直播直链禁用；
 * - 物理媒体键始终有效（不让位 UI 状态）：播放 / 暂停、快进 / 快退（±10s，直播禁用）、
 *   停止（= 退出播放）、下一集 / 上一集（无选集忽略不报错）；
 * - 原盘盘内菜单（[TvPlaybackUi.discMenuActive] 且控制层隐藏）：方向四向 + OK
 *   转发给 mpv 的 `discnav`（HDMV 按钮导航）；MENU 照常唤出控制层（标题面板
 *   是直达标题的出口），BACK / 媒体键保持原语义。
 *
 * 死状态防御守卫（[focusProbe]）：控制层隐藏但焦点标志残留（隐藏过渡窗口没清
 * 干净）时，OK / ↓ / ←→ 的「交给焦点系统」透传分支会把按键吞掉——焦点已不在
 * 任何可见节点上时按了等于没按，控制栏再也唤不出来。透传前用 [focusProbe] 校验
 * 焦点确实存在于可见 view：不存在则清掉残留标志，按对应键的隐藏态语义处理
 * （↓ 唤出控制条、OK 播放/暂停、←→ seek）。控制条可见时守卫不介入（过渡帧有
 * 待落的焦点请求，误介入会抢焦点）。
 *
 * [action] / [keyCode] 取 [KeyEvent] 的 ACTION_DOWN / KEYCODE_* 值；
 * [ui] 是键位分发和 Compose 共用的 UI 状态（[TvPlaybackUi]）。
 * [ui.live]（直播直链模式）时 ←→ 与快进 / 快退 seek 键禁用（直播无时长语义）。
 *
 * [holdMs] 是 ←/→ 本次按下的已持续时长（毫秒），阶梯步长的判定依据；
 * 0 = 单击。由调用方（Activity）用 KeyEvent.eventTime 计时。
 * [seekAllowed] 是本次事件是否允许触发 seek：长按重复事件由调用方节流
 * （见 [TvPlaybackActivity] 的重复间隔），单击恒为 true。
 * [focusProbe] 是透传守卫的焦点探针（见上「死状态防御守卫」）：返回焦点是否
 * 确实存在于可见 view；null = 无探针（旧口径，透传分支不守卫）。守卫只在
 * 「控制栏隐藏但焦点标志残留」时介入。
 */
internal fun routeTvKey(
    action: Int,
    keyCode: Int,
    ui: TvPlaybackUi,
    controls: TvPlaybackControls?,
    holdMs: Long = 0,
    seekAllowed: Boolean = true,
    focusProbe: (() -> Boolean)? = null,
): Boolean {
    if (action != KeyEvent.ACTION_DOWN) return false
    // 任何按键只重置已可见控制层的 4.5s 淡出计时，不再唤出控制层。
    ui.controlsTick++
    // 盘内菜单接管画面：菜单显示且控制层隐藏时，方向四向 + OK 转发给 mpv 的
    // discnav（HDMV 按钮导航），不进 seek / 暂停语义。MENU 照常唤出控制层
    // （标题面板是直达标题的出口）；BACK / 媒体键保持原语义；控制层可见时
    // 按键归焦点系统（菜单里的面板操作）。
    if (ui.discMenuActive && !ui.controlsVisible && controls != null) {
        val nav = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "up"
            KeyEvent.KEYCODE_DPAD_DOWN -> "down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "left"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "right"
            KeyEvent.KEYCODE_DPAD_CENTER -> "select"
            else -> null
        }
        if (nav != null) {
            controls.discNav(nav)
            return true
        }
    }
    when (keyCode) {
        KeyEvent.KEYCODE_MENU -> {
            // MENU = 唤出底部标签行（同 ↓）；已可见且标签行聚焦 / 内容聚焦时进内容。
            if (!ui.controlsVisible) {
                ui.controlsVisible = true
                ui.focusBarRequested = true
                return true
            }
            if (ui.barFocused) {
                if (!ui.infoOpen) ui.focusPanelContent()
                return true
            }
            if (ui.panelFocused || ui.panelContentFocused) {
                ui.focusPanelContent()
                return true
            }
            ui.focusBarRequested = true
            return true
        }

        KeyEvent.KEYCODE_DPAD_CENTER -> {
            // 透传守卫（防死状态，同 ↓）：控制栏隐藏但焦点标志残留、且焦点已
            // 不确实存在时，不进内容也不透传——按隐藏态语义处理（暂停 / 重试）。
            if (!ui.controlsVisible &&
                (ui.barFocused || ui.drawerOpen || ui.panelOpen ||
                    ui.panelFocused || ui.panelContentFocused) &&
                focusProbe?.invoke() == false
            ) {
                ui.closeControls()
            }
            // 标签行聚焦：OK 进当前标签内容第一项（与 ↓ 同向，内容就在标签行下方）；
            // 信息标签没有内容，放行给焦点系统（点击 = 重聚焦空操作）。
            if (ui.barFocused && !ui.infoOpen) {
                ui.focusPanelContent()
                return true
            }
            // 控制层 / 面板 / 抽屉开着时 OK 交给焦点系统（选值 / 换集）。
            if (ui.drawerOpen || ui.panelOpen || ui.barFocused) {
                return false
            }
            if (controls == null) {
                // 媒体库加载失败时还没有会话：OK 触发重新 load（错误层文案
                // 写的是「按 OK 重试」）。没有重试入口就放行（旧行为）。
                val retry = ui.retryLoad ?: return false
                retry()
                return true
            }
            if (controls.errorText != null) controls.retry() else controls.togglePause()
            return true
        }

        KeyEvent.KEYCODE_DPAD_DOWN -> {
            // 透传守卫（防死状态）：控制栏隐藏但焦点标志残留（隐藏过渡窗口没清
            // 干净）时，下面的分支会把按键透传给焦点系统——焦点已不确实存在时
            // 透传 = 按键被吞、控制栏永远唤不出来。探针校验焦点确实存在于可见
            // view；不存在则清掉残留标志，落到隐藏态语义（唤出控制条）。控制条
            // 可见时不介入：过渡帧有待落的焦点请求，误介入会抢焦点。
            if (!ui.controlsVisible &&
                (ui.barFocused || ui.drawerOpen || ui.panelOpen ||
                    ui.panelFocused || ui.panelContentFocused) &&
                focusProbe?.invoke() == false
            ) {
                ui.closeControls()
            }
            // 标签行聚焦：↓ 进入当前标签的内容第一项（信息标签没有内容，吃掉不动）。
            if (ui.barFocused) {
                if (!ui.infoOpen) ui.focusPanelContent()
                return true
            }
            // 面板内容 / 抽屉里 ↓ 交给焦点系统（选项行 / 季胶囊 → 剧集行移焦）。
            if (ui.drawerOpen || ui.panelFocused || ui.panelContentFocused) return false
            if (ui.panelOpen) {
                // 面板可见但焦点不在任何处（过渡帧）：补送进当前标签内容。
                if (ui.activeTab == TvPlaybackTab.EPISODES && !ui.infoOpen) {
                    ui.focusPanelContent()
                    return true
                }
                return false
            }
            if (!ui.controlsVisible) {
                // 第一次 ↓：唤出底部标签行并聚焦第一颗标签（焦点回调自动展开内容）。
                ui.controlsVisible = true
                ui.focusBarRequested = true
                return true
            }
            // 控制条可见但焦点不在标签行：补一次送焦点。
            ui.focusBarRequested = true
            return true
        }

        KeyEvent.KEYCODE_DPAD_UP -> {
            // ↑ 不唤出控制条（非控制态什么都不做）；控制层开着时逐层收：
            // 多季抽屉剧集行 → 季胶囊行 → 标签行；普通面板内容逐项上移，
            // 首项再 ↑ 才回标签行（内容保持展开）。标签行上按 ↑ 无操作（不隐藏）。
            if (!ui.controlsVisible) return true
            if (ui.drawerOpen && ui.panelContentFocused && !ui.drawerOnSeasons) {
                ui.focusDrawerSeasons()
                return true
            }
            // 面板内容非首项：放行进焦点系统，让它把焦点移到上一项（与 ↓ 对称）。
            if (ui.drawerOpen.not() && ui.panelContentFocused && ui.panelFocused &&
                !ui.panelFirstItemFocused
            ) {
                return false
            }
            if (ui.panelFocused || ui.panelContentFocused || (ui.panelOpen && !ui.barFocused)) {
                ui.focusTabRow()
            }
            // 标签行自身上按 ↑：不隐藏、不改变焦点。
            return true
        }

        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
            // 控制层 / 面板 / 抽屉开着且焦点在里面：交给焦点系统移焦 / 切标签。
            if (ui.drawerOpen || ui.panelOpen || ui.barFocused) {
                // 透传守卫（防死状态，同 ↓）：控制栏隐藏但标志残留、且焦点已不
                // 确实存在时不透传——按隐藏态语义处理（seek）。
                if (!ui.controlsVisible && focusProbe?.invoke() == false) {
                    ui.closeControls()
                } else {
                    return false
                }
            }
            // 控制条可见但焦点不在任何处（刚唤出 / 回控制条的过渡帧）：补送焦点，别当 seek。
            if (ui.controlsVisible) {
                ui.focusBarRequested = true
                return true
            }
            if (controls == null) return false
            // 直播直链没有时长语义：seek 键吃掉不做任何事。
            if (ui.live) return true
            // 长按重复的节流窗内：消费但不 seek（阶梯时长照 holdMs 算）。
            if (!seekAllowed) return true
            val step = seekStepMs(holdMs)
            val delta = if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -step else step
            val target = (controls.positionMs + delta).coerceAtLeast(0)
            controls.seekTo(target)
            ui.seekHint = if (delta < 0) "快退 ${step / 1000}s" else "快进 ${step / 1000}s"
            return true
        }

        // ---- 物理媒体键：始终有效（主流承诺），不让位抽屉 / 面板 / 条焦点 ----

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
            // 与 OK 同义：有错重试，否则切暂停。会话缺失（还在加载 / 加载失败）
            // 时有加载重试入口就走重试，否则只消费。
            if (controls != null) {
                if (controls.errorText != null) controls.retry() else controls.togglePause()
            } else {
                ui.retryLoad?.invoke()
            }
            return true
        }

        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND -> {
            // 与 ←/→ 单击同档（10s），不做阶梯加速；直播无时长语义，只消费。
            if (ui.live) return true
            if (controls == null) return true
            val delta = if (keyCode == KeyEvent.KEYCODE_MEDIA_REWIND) -10_000L else 10_000L
            val target = (controls.positionMs + delta).coerceAtLeast(0)
            controls.seekTo(target)
            ui.seekHint = if (delta < 0) "快退 10s" else "快进 10s"
            return true
        }

        KeyEvent.KEYCODE_MEDIA_STOP -> {
            // 停止 = 退出播放（同 BACK 语义）：会话释放内核；页面退出由
            // Activity 在消费后收尾（纯函数够不到 finish）。
            controls?.stop()
            return true
        }

        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
            // 下一集 / 上一集：有选集时生效（换邻集），无则忽略不报错。
            // 入口由 Compose 层注册（读最新选集列表 / 当前集 / 播放回调），
            // null = 当前条目没有选集。
            val delta = if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) 1 else -1
            ui.playNeighborEpisode?.invoke(delta)
            return true
        }
    }
    return false
}

/**
 * ←/→ 长按阶梯步长：单击 / 短按 10s，中按（≥0.6s）30s，长按（≥1.5s）60s。
 * 持续时长按 KeyEvent.eventTime 由调用方计时；重复事件由调用方节流
 * （间隔 ≥ [TvPlaybackActivity] 的 SEEK_REPEAT_MIN_GAP_MS），阶梯不会被
 * 高频重复淹掉。松开后下一次按下从 10s 重新起算。
 */
internal fun seekStepMs(holdMs: Long): Long = when {
    holdMs < 600 -> 10_000L
    holdMs < 1_500 -> 30_000L
    else -> 60_000L
}

/**
 * 播完自动连播的下一集 id：当前集之后的邻集（当前季列表顺序）；最后一集 /
 * 当前集不在列表 / id 为空 = null（停住不切）。与物理下一集键同口径（[neighborEpisodeId]
 * 的 +1），但不跨季。
 */
internal fun autoNextEpisodeId(episodes: List<TvEpisode>): String? {
    val index = episodes.indexOfFirst { it.current }
    if (index < 0) return null
    return episodes.getOrNull(index + 1)?.id?.takeIf { it.isNotBlank() }
}

/**
 * 下一集 / 上一集键的邻集 id（delta = ±1）。没有选集 / 当前集不在列表里 /
 * 已到边界 = null（忽略不报错）。列表是当前已加载季的集列表（按集号排序），
 * 与选集抽屉同口径；不跨季换集。
 */
internal fun neighborEpisodeId(
    episodes: List<TvEpisode>,
    currentId: String,
    delta: Int,
): String? {
    if (episodes.isEmpty() || delta == 0) return null
    val index = episodes.indexOfFirst { it.id == currentId }
    if (index < 0) return null
    return episodes.getOrNull(index + delta)?.id
}
