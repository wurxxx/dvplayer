package com.dvplayer.ui.phone.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.design.DvAccent
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.data.SyncPrefs

/**
 * 设置子页面路由（item 282）：设置主页只放分组入口，点进来在本 tab 内
 * 切到对应子页面配置该组。分组与原设置页的分组标题一一对应，不增删参数。
 */
internal enum class SettingsRoute {
    Sources,
    Playback,
    Subtitle,
    Danmaku,
    Appearance,
    Discover,
    Sync,
    About,
}

/**
 * 设置页入口（item 282 改造）：主页只放分组入口（标题 + 一行摘要 / 关键
 * 当前值），点进独立子页面配置该组；返回键先回设置主页。
 *
 * 参数、默认值、持久化键全部不变，只是按原来的分组搬进子页面。
 */
@Composable
fun SettingsScreen(
    repo: DvRepository,
    appearance: AppearancePrefs,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    discover: DiscoverPrefs,
    onAddSource: () -> Unit,
    onReconnect: (String) -> Unit,
    onRemoveSource: (SourceConfig) -> Unit,
) {
    val context = LocalContext.current
    // 「关于」入口的摘要和关于子页面共用同一个版本号，这里读一次就够。
    val version = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.1.0"
    }

    // 子页面路由：旋转等配置变化不退回主页；切走 tab 再回来（本组合离开
    // 屏幕）会重建，回到主页——和设置页原本的一次性页面心智一致。
    var route by rememberSaveable { mutableStateOf<SettingsRoute?>(null) }
    // 子页面打开时返回键先回设置主页。这个 BackHandler 注册在 PhoneApp 的
    // 「tab != 0 回媒体」之后，后注册先调用，所以不会误切 tab。
    BackHandler(enabled = route != null) { route = null }

    when (route) {
        null -> SettingsHome(
            repo = repo,
            appearance = appearance,
            playback = playback,
            subtitleStyle = subtitleStyle,
            danmaku = danmaku,
            discover = discover,
            version = version,
            onOpen = { route = it },
        )

        SettingsRoute.Sources -> SettingsSourcesPage(
            repo = repo,
            onBack = { route = null },
            onAddSource = onAddSource,
            onReconnect = onReconnect,
            onRemoveSource = onRemoveSource,
        )

        SettingsRoute.Playback -> SettingsPlaybackPage(
            playback = playback,
            onBack = { route = null },
        )

        SettingsRoute.Subtitle -> SettingsSubtitlePage(
            subtitleStyle = subtitleStyle,
            onBack = { route = null },
        )

        SettingsRoute.Danmaku -> SettingsDanmakuPage(
            danmaku = danmaku,
            onBack = { route = null },
        )

        SettingsRoute.Appearance -> SettingsAppearancePage(
            appearance = appearance,
            onBack = { route = null },
        )

        SettingsRoute.Discover -> SettingsDiscoverPage(
            discover = discover,
            onBack = { route = null },
        )

        SettingsRoute.Sync -> SettingsSyncPage(
            repo = repo,
            playback = playback,
            subtitleStyle = subtitleStyle,
            danmaku = danmaku,
            onBack = { route = null },
        )

        SettingsRoute.About -> SettingsAboutPage(
            version = version,
            onBack = { route = null },
        )
    }
}

/**
 * 设置主页：只放分组入口。每行 = 图标 + 组名 + 一行摘要（关键当前值），
 * 点行进子页面。摘要都从各页同一份 prefs / repo 现值来，改完返回即时更新
 * （「同步」例外：每次进入主页重读一次 SharedPreferences，见函数内注释）。
 */
@Composable
private fun SettingsHome(
    repo: DvRepository,
    appearance: AppearancePrefs,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    discover: DiscoverPrefs,
    version: String,
    onOpen: (SettingsRoute) -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val sourceCount = remember(repo.configs) { repo.configs.size }
    // 同步摘要读实时值：SyncPrefs 是构造时一次性读 SharedPreferences 的，
    // 子页面里存的是它自己那份；主页这边不 remember 跨导航的实例，而是
    // 每次进入主页组合时新建（从「同步」子页面返回会重新走这个分支），
    // 这样拿到的是落盘后的最新地址，不会读到过期值。
    val syncSummary = remember {
        val url = SyncPrefs(context).remoteUrl.trim()
        if (url.isEmpty()) "WebDAV 未配置" else url
    }
    val accentLabel = appearance.preset?.label
        ?: if (appearance.isCustom) "自定义" else DvAccent.Default.label
    val discoverSummary = when {
        discover.tmdbConfigured && discover.pilotConfigured -> "TMDB + MoviePilot"
        discover.tmdbConfigured -> "TMDB 已配置"
        discover.pilotConfigured -> "MoviePilot 已配置"
        else -> "未配置，仅豆瓣"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = DvPageInset,
            end = DvPageInset,
            bottom = TabReserve,
        ),
    ) {
        item {
            Text(
                "设置",
                style = DvType.PageTitle,
                color = p.text,
                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
            )
        }

        item {
            CardBox {
                SettingRow(
                    glyph = DvGlyph.Folder,
                    label = "媒体源",
                    subtitle = if (sourceCount == 0) "还没有源" else "$sourceCount 个源",
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Sources) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Play,
                    label = "播放",
                    subtitle = "缓存 ${PlaybackPrefs.cacheLabel(playback.cacheMinutes)}" +
                        " · 缓冲 ${PlaybackPrefs.label(playback.bufferSizeMb)}",
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Playback) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Subtitle,
                    label = "字幕",
                    subtitle = "当前样式：${subtitleStyle.style.preset.label}",
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Subtitle) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Audio,
                    label = "弹幕",
                    subtitle = if (danmaku.settings.enabled) "已启用" else "已关闭",
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Danmaku) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Star,
                    label = "外观",
                    subtitle = "${appearance.mode.label} · $accentLabel",
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Appearance) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Link,
                    label = "发现",
                    subtitle = discoverSummary,
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Discover) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Refresh,
                    label = "同步",
                    subtitle = syncSummary,
                    showDivider = true,
                    onClick = { onOpen(SettingsRoute.Sync) },
                    trailing = { EntryChevron() },
                )
                SettingRow(
                    glyph = DvGlyph.Settings,
                    label = "关于",
                    subtitle = version,
                    showDivider = false,
                    onClick = { onOpen(SettingsRoute.About) },
                    trailing = { EntryChevron() },
                )
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
    }
}

/** 主页分组入口行尾的箭头：有语义的 affordance，用 muted（≥3:1）+ 16dp，不用 faint/12dp。 */
@Composable
private fun EntryChevron() {
    DvGlyph(
        DvGlyph.ChevronRight,
        tint = DvTheme.palette.muted,
        sizeDp = 16,
        modifier = Modifier.padding(start = 6.dp),
    )
}

// ------------------------------------------------------------------ 统一行样式
//
// 设置页风格基线（item 282 审过、视觉规格再校、协调者全量自审再校）：
//   行内边距 横 12dp / 竖 12dp（4dp 节奏，行高 ≥48dp）；图标 32dp 圆角 9dp 槽 + 8dp 间距；
//   行标题 15sp（Body）+ Medium；副标题 13sp、muted（≥4.5:1），与标题间距 4dp；
//   右侧静态当前值 13sp 一律 p.text（accent 只留给选中/激活态；添加/清除这类
//   动作链接才用 accentInk）；
//   分割线 1dp 浅色、左缩进 52dp（= 12 + 32 + 8，和新文本 x 对齐）；
//   卡片圆角 13dp。主页入口与所有子页面的设置行都走下面的 [SettingRow]。
//   可点行按压反馈用 [settingsClickable]（按下变淡 ~100ms），不用全局无反馈的 clickableNoRipple。
//   小尺寸交互点（chip/色点/文本链接）视觉可小于 48dp，但触控用
//   [minimumInteractiveComponentSize] 扩到 ≥48dp、不改布局尺寸。

/**
 * 设置页统一设置行：图标 + 标题（+ 可选副标题）+ 右侧值 / 控件。
 *
 * 主页分组入口、播放 / 关于等子页面的行都用这一条；新的设置项也加在这里，
 * 不要再各写一份内边距和字号。
 */
@Composable
internal fun SettingRow(
    glyph: DvGlyph,
    label: String,
    value: String? = null,
    subtitle: String? = null,
    showDivider: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.settingsClickable(onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBox(glyph)
        Spacer(Modifier.width(8.dp))
        if (subtitle != null) {
            Column(Modifier.weight(1f)) {
                Text(
                    label,
                    style = DvType.Body,
                    fontWeight = FontWeight.Medium,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    subtitle,
                    style = DvType.Caption,
                    fontSize = 13.sp,
                    color = p.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        } else {
            Text(
                label,
                style = DvType.Body,
                fontWeight = FontWeight.Medium,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (value != null) {
            // 静态当前值一律 p.text；accent 只留给选中/激活态，动作链接才用 accentInk。
            Text(
                value,
                style = DvType.Caption,
                fontSize = 13.sp,
                color = p.text,
            )
        }
        trailing?.invoke()
    }
    if (showDivider) {
        SettingDivider()
    }
}

/**
 * 设置行之间的分割线：1dp，左缩进默认 52dp（=12+32+8，和新文本 x 对齐）；
 * 无图标的行（开关行等）传 [indent] = 12.dp 对齐其文本 x。
 */
@Composable
internal fun SettingDivider(indent: Dp = 52.dp) {
    Box(
        Modifier
            .padding(start = indent)
            .fillMaxWidth()
            .height(1.dp)
            .background(DvTheme.palette.divider),
    )
}

/**
 * 设置页可点行的按压反馈：按下整行变淡、松手恢复，~100ms 内可见。
 *
 * 全 App 其余地方用无涟漪的 clickableNoRipple；设置页按视觉规格需要可点
 * 反馈，故只在设置页两个文件里改用这个「按下透明度」版本，不动共享组件。
 */
@Composable
internal fun Modifier.settingsClickable(onClick: () -> Unit): Modifier {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val alpha by animateFloatAsState(
        targetValue = if (pressed) 0.65f else 1f,
        animationSpec = tween(durationMillis = 100),
        label = "settingsPressAlpha",
    )
    return this
        .alpha(alpha)
        .clickable(interactionSource = interaction, indication = null, onClick = onClick)
}

/**
 * 设置页同款 chip（外观页 [ThemeModePicker] 也复用这一个，选中态观感统一）：
 * 视觉 36dp 高、8dp 圆角；选中=主题色整体填充（accent 底 + onAccent 字，≥4.5:1），
 * 未选=surfaceAlt 弱底 + muted 字；带 [settingsClickable] 按压反馈；视觉尺寸不变、
 * 触控用 [minimumInteractiveComponentSize] 扩到 ≥48dp。
 *
 * [fillWidth] = true 时视觉底铺满给定宽（分段选择器传 [Modifier.weight] 用），
 * 默认按内容宽。
 */
@Composable
internal fun SettingsChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
) {
    val p = DvTheme.palette
    Box(
        modifier = modifier
            .settingsClickable(onClick)
            .minimumInteractiveComponentSize(),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .height(36.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (selected) p.accent else p.surfaceAlt)
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                color = if (selected) p.onAccent else p.muted,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}

/**
 * 设置子页面统一的分组标题：15sp medium、p.text，默认横 12dp 内衬和卡内容对齐。
 * 弹幕/字幕/外观三页共用，卡内顶部放；自带内衬的列（[CardContentPadding]）里
 * 传 [modifier] = [Modifier] 抵消默认内衬。
 */
@Composable
internal fun GroupTitle(
    text: String,
    modifier: Modifier = Modifier.padding(horizontal = 12.dp),
) {
    Text(
        text,
        color = DvTheme.palette.text,
        style = DvType.Body,
        fontWeight = FontWeight.Medium,
        modifier = modifier,
    )
}

/** 设置卡片的容器：13dp 圆角 + 主题色底 + 一圈极浅描边。 */
@Composable
internal fun CardBox(content: @Composable () -> Unit) {
    val p = DvTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(13.dp))
            .background(p.surface)
            .border(1.dp, if (p.isDark) Color.White.copy(alpha = 0.06f) else Color.Black.copy(alpha = 0.035f), RoundedCornerShape(13.dp)),
    ) {
        content()
    }
}

/** 设置行左侧的图标槽：32dp 主色浅底、圆角 9dp + 16dp 图标（触控/对比规格）。 */
@Composable
internal fun IconBox(glyph: DvGlyph) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(p.accentSoft),
        contentAlignment = Alignment.Center,
    ) {
        DvGlyph(glyph, tint = p.accentInk, sizeDp = 16)
    }
}

/**
 * 设置页统一开关：视觉轨 44×26dp（圆角 99）+ 20dp 白滑（3dp 内边距），开=accent 轨、
 * 关=现深浅底色；滑块的横移与轨道颜色用 ~120ms 过渡。可点 Box 用 sizeIn 扩到 ≥48dp
 * 触控（视觉尺寸不变），按压反馈走 [settingsClickable]。
 */
@Composable
fun DvToggle(on: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    val pos by animateFloatAsState(
        targetValue = if (on) 1f else 0f,
        animationSpec = tween(durationMillis = 120),
        label = "toggleKnobPos",
    )
    val trackColor = if (on) p.accent
    else if (p.isDark) Color.White.copy(alpha = 0.16f)
    else Color.Black.copy(alpha = 0.13f)
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .settingsClickable { onChange(!on) },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(44.dp)
                .height(26.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(trackColor),
        ) {
            // 滑块横移行程 = 44 - 20 - 3×2 = 18dp，随 pos 插值。
            // 垂直只靠 CenterStart 居中（20dp 节点在 26dp 轨内上下各 3dp）；
            // 不能再叠 top 内衬——带内衬节点先居中又被顶下压，滑块会偏下 ~1.5dp。
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = (3 + 18 * pos).dp)
                    .size(20.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(Color.White),
            )
        }
    }
}