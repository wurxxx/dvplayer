package com.dvplayer.ui.phone.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DvCore
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.ApkUpdater
import com.dvplayer.data.AppearanceMode
import com.dvplayer.data.AppearancePrefs
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.data.UpdateChecker
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.design.DvAccent
import com.dvplayer.design.DvAccentPreset
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvSlider
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.SourceIcon
import com.dvplayer.design.TabReserve
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.player.SubtitleStyleEditor
import com.dvplayer.ui.phone.ui.PickerSheet
import com.dvplayer.ui.phone.ui.ScreenHeader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * 设置子页面统一框架（item 282）：ScreenHeader（返回 + 标题，与媒体库
 * 二级页同一契约）+ 内容 + 底部浮空 tab 预留。左右留白与设置主页同为
 * [DvPageInset]，宽屏时收进可读宽度居中。
 *
 * `content` 与 [LazyColumn] 的 content 同型：普通（非 @Composable）的
 * [LazyListScope] lambda——组合发生在各 `item { }` 里。
 */
@Composable
internal fun SettingsSubPage(
    title: String,
    onBack: () -> Unit,
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = DvPageInset,
            end = DvPageInset,
            bottom = TabReserve,
        ),
    ) {
        item { ScreenHeader(title = title, onBack = onBack) }
        content()
        item { Spacer(Modifier.height(12.dp)) }
    }
}

/** 设置子页面卡片的统一内衬：横 12dp / 竖 12dp（4dp 节奏），和 [SettingRow] 同一基线。 */
private val CardContentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp)

// ------------------------------------------------------------------ 媒体源

/** 「媒体源」子页面：源列表（重连 / 删除）+ 添加入口。 */
@Composable
internal fun SettingsSourcesPage(
    repo: DvRepository,
    onBack: () -> Unit,
    onAddSource: () -> Unit,
    onReconnect: (String) -> Unit,
    onRemoveSource: (SourceConfig) -> Unit,
) {
    val p = DvTheme.palette
    SettingsSubPage(title = "媒体源", onBack = onBack) {
        item {
            // repo.configs 是用户拖出来的扁平顺序（repository 不再统一排序，
            // 媒体库列表的自定义排序依赖它）；这里没有排序控件，
            // 照 #34 之前 repository 排序的口径按名称显示。
            val sources = remember(repo.configs) { repo.configs.sortedBy { it.name } }
            CardBox {
                sources.forEachIndexed { index, cfg ->
                    val conn = repo.connections[cfg.id]
                    SourceRow(
                        kind = cfg.kind,
                        name = cfg.name,
                        detail = sourceSubtitle(cfg.kind, cfg.base, cfg.paths),
                        failed = conn != null && !conn.ok,
                        onClick = { onReconnect(cfg.id) },
                        onRemove = { onRemoveSource(cfg) },
                        showDivider = index != sources.lastIndex,
                    )
                }
                if (sources.isEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .settingsClickable(onAddSource)
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "还没有源，点这里添加",
                            style = DvType.Caption,
                            fontSize = 13.sp,
                            color = p.muted,
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingsClickable(onAddSource)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconBox(DvGlyph.Plus)
                    Spacer(Modifier.width(8.dp))
                    Text("添加", style = DvType.Caption, fontSize = 13.sp, color = p.accentInk)
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 播放

/** 「播放」子页面：内核、缓存、缓冲与两个播放开关。 */
@Composable
internal fun SettingsPlaybackPage(
    playback: PlaybackPrefs,
    onBack: () -> Unit,
) {
    SettingsSubPage(title = "播放", onBack = onBack) {
        item {
            CardBox {
                SettingRow(DvGlyph.Media, "默认内核", "自动", showDivider = true)
                CacheDurationRow(playback, showDivider = true)
                BufferSizeRow(playback, showDivider = true)
                SettingRow(DvGlyph.CheckCircle, "HDR10+ 切 Media3", null, showDivider = true) {
                    DvToggle(playback.hdr10PlusToMedia3) { playback.chooseHdr10PlusToMedia3(it) }
                }
                SettingRow(DvGlyph.Play, "播完自动下一集", null, showDivider = false) {
                    DvToggle(playback.autoNext) { playback.chooseAutoNext(it) }
                }
            }
        }
    }
}

/**
 * 缓存时长（item 164）：点开选 2 / 5 / 10 / 30 分钟或「无限制」。
 *
 * 预读按「分钟数」约束：预算 = min(「播放缓冲」MB 硬上限, 估算码率 × 分钟数)，
 * 几百兆的小片不再被一次性整文件拉满。默认 10 分钟；「无限制」= 旧行为
 * （只受 MB 上限）。改完下一次播放生效。
 *
 * item 217：选择弹层从锚定的 DropdownMenu 改成底部弹出（[PickerSheet]），
 * 手机上更好点，档位说明也放进了弹层标题下。
 * item 282：行排版并入设置页统一的 [SettingRow]。
 */
@Composable
private fun CacheDurationRow(prefs: PlaybackPrefs, showDivider: Boolean) {
    var sheet by remember { mutableStateOf(false) }
    SettingRow(
        glyph = DvGlyph.Clock,
        label = "缓存时长",
        value = PlaybackPrefs.cacheLabel(prefs.cacheMinutes),
        subtitle = "只预读这些分钟，小片不拉满",
        showDivider = showDivider,
        onClick = { sheet = true },
    )
    if (sheet) {
        // 「无限制」（0）排在最后：日常用分钟档，它只是逃生门。
        val minutes = PlaybackPrefs.CacheMinuteOptions + 0
        PickerSheet(
            title = "缓存时长",
            subtitle = "只预读这些分钟，小片不拉满；改完下一次播放生效。",
            options = minutes.map { PlaybackPrefs.cacheLabel(it) },
            selected = minutes.indexOf(prefs.cacheMinutes),
            onPick = {
                prefs.chooseCacheMinutes(minutes[it])
                sheet = false
            },
            onDismiss = { sheet = false },
        )
    }
}

/**
 * 播放缓冲（单文件缓存的 MB 硬上限）：点开选 256 MB ～ 4 GB。
 *
 * 预读预算 = min(本上限, 估算码率 × 「缓存时长」)，见 [CacheDurationRow]。
 * 高档码率片仍被这里兜住（原盘调大）；小体积片由分钟档约束，不再整文件拉满。
 * 改完下一次播放生效。
 *
 * item 217：和 [CacheDurationRow] 一起，选择弹层改成底部弹出（[PickerSheet]）。
 * item 282：行排版并入设置页统一的 [SettingRow]。
 */
@Composable
private fun BufferSizeRow(prefs: PlaybackPrefs, showDivider: Boolean) {
    var sheet by remember { mutableStateOf(false) }
    SettingRow(
        glyph = DvGlyph.Refresh,
        label = "播放缓冲",
        value = PlaybackPrefs.label(prefs.bufferSizeMb),
        subtitle = "单文件缓存上限，原盘调大",
        showDivider = showDivider,
        onClick = { sheet = true },
    )
    if (sheet) {
        val options = PlaybackPrefs.BufferOptions
        PickerSheet(
            title = "播放缓冲",
            subtitle = "单文件缓存上限，原盘调大；改完下一次播放生效。",
            options = options.map { PlaybackPrefs.label(it) },
            selected = options.indexOf(prefs.bufferSizeMb),
            onPick = {
                prefs.chooseBuffer(options[it])
                sheet = false
            },
            onDismiss = { sheet = false },
        )
    }
}

// ------------------------------------------------------------------ 字幕

/** 「字幕」子页面：三端同一套字幕外观控件。 */
@Composable
internal fun SettingsSubtitlePage(
    subtitleStyle: SubtitleStylePrefs,
    onBack: () -> Unit,
) {
    // 字幕设置自行拆卡（cards=true），这里不再包外层单卡。
    SettingsSubPage(title = "字幕", onBack = onBack) {
        item {
            SubtitleStyleEditor(
                style = subtitleStyle.style,
                onStyleChange = { subtitleStyle.update(it) },
                onReset = { subtitleStyle.reset() },
                cards = true,
            )
        }
    }
}

// ------------------------------------------------------------------ 弹幕

/** 「弹幕」子页面：开关、显示设置、匹配选项、搜索记录、自定义 API、关键词屏蔽。 */
@Composable
internal fun SettingsDanmakuPage(
    danmaku: DanmakuPrefs,
    onBack: () -> Unit,
) {
    // 弹幕设置自行拆成四张卡（启用/显示参数/加载行为/转换与来源），
    // 这里不再包外层单卡。
    SettingsSubPage(title = "弹幕", onBack = onBack) {
        item { DanmakuSettingsSection(danmaku) }
    }
}

// ------------------------------------------------------------------ 外观

/** 「外观」子页面：主题（跟随系统 / 深色 / 浅色）+ 主题色（预设与自定义）。 */
@Composable
internal fun SettingsAppearancePage(
    appearance: AppearancePrefs,
    onBack: () -> Unit,
) {
    val p = DvTheme.palette
    SettingsSubPage(title = "外观", onBack = onBack) {
        item {
            CardBox {
                Column(Modifier.padding(CardContentPadding)) {
                    // 分组标题迁到弹幕/字幕同款卡内纯文本（去图标），三页统一。
                    GroupTitle("主题", Modifier)
                    Spacer(Modifier.height(8.dp))
                    ThemeModePicker(appearance.mode) { appearance.chooseMode(it) }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
        item {
            CardBox {
                Column(Modifier.padding(CardContentPadding)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GroupTitle("主题色", Modifier.weight(1f))
                        Text(
                            text = appearance.preset?.label
                                ?: if (appearance.isCustom) "自定义" else DvAccent.Default.label,
                            style = DvType.Caption,
                            fontSize = 13.sp,
                            color = p.text,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    AccentSwatches(appearance)
                    if (appearance.isCustom) {
                        Spacer(Modifier.height(12.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(p.divider),
                        )
                        Spacer(Modifier.height(12.dp))
                        CustomAccentEditor(appearance)
                    }
                }
            }
        }
    }
}

/**
 * 跟随系统 / 深色 / 浅色：直接复用 [SettingsChip]（等宽分段），和弹幕字体/类型、
 * 字幕预设同一组件同一选中态，不留两种观感。
 */
@Composable
private fun ThemeModePicker(current: AppearanceMode, onPick: (AppearanceMode) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppearanceMode.entries.forEach { mode ->
            SettingsChip(
                label = mode.label,
                selected = mode == current,
                onClick = { onPick(mode) },
                modifier = Modifier.weight(1f),
                fillWidth = true,
            )
        }
    }
}

/**
 * 7 个预设 + 1 个自定义。
 *
 * 只存主色，文字色 / 选中块底 / 填充上的字都由 `DvAccent` 派生，所以这里
 * 只画圆圈本身，不各配一套色。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccentSwatches(appearance: AppearancePrefs) {
    val selectedPreset = appearance.preset ?: DvAccent.Default
    // Owner 定夺排一行：8 个 44dp 触控盒 + 2dp 间距 = 366dp，443dp 屏卡内容
    // 宽 ~381dp 放得下（48dp 要 398dp 放不下，宽度与触控只能取其一）。
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        DvAccentPreset.entries.forEach { preset ->
            Swatch(
                selected = !appearance.isCustom && selectedPreset == preset,
                fill = Color(preset.argb),
                onClick = { appearance.choosePreset(preset) },
            )
        }
        // 自定义：RGB 色环，点一下把当前主色带进自定义区（不变色，接着拖滑块）。
        Swatch(
            selected = appearance.isCustom,
            brush = Brush.sweepGradient(
                listOf(
                    Color(0xFFE5484D),
                    Color(0xFFF59E0B),
                    Color(0xFF22C55E),
                    Color(0xFF0891B2),
                    Color(0xFF2563EB),
                    Color(0xFF7C3AED),
                    Color(0xFFE5484D),
                ),
            ),
            onClick = {
                if (!appearance.isCustom) {
                    appearance.setCustom(AppearancePrefs.rgbOf(appearance.accentBase), persist = true)
                }
            },
        )
    }
}

@Composable
private fun Swatch(
    selected: Boolean,
    onClick: () -> Unit,
    fill: Color? = null,
    brush: Brush? = null,
) {
    val p = DvTheme.palette
    val onSwatch = DvAccent.derive(fill ?: Color.White, p.isDark, p.background).onFill
    // 可点 Box 44dp（单行放得下的最大触控盒），视觉色块仍 26dp。
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .settingsClickable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        // 选中的外圈比色块大一圈，不改变布局尺寸。
        if (selected) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, p.text.copy(alpha = 0.86f), CircleShape),
            )
        }
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .then(
                    if (brush != null) Modifier.background(brush)
                    else Modifier.background(fill ?: p.surfaceAlt),
                )
                .border(
                    1.dp,
                    Color.White.copy(alpha = if (p.isDark) 0.18f else 0.40f),
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) DvGlyph(DvGlyph.Check, tint = onSwatch, sizeDp = 13, strokeWidth = 0.12f)
        }
    }
}

/**
 * 自定义主题色：预览条 + RGB 三根滑块。
 *
 * 拖动时每帧都改 `appearance`（整页实时换色），松手才落盘；「恢复默认」直接清掉存储。
 */
@Composable
private fun CustomAccentEditor(appearance: AppearancePrefs) {
    val p = DvTheme.palette
    var rgb by remember { mutableIntStateOf(AppearancePrefs.rgbOf(appearance.accentBase)) }

    fun apply(next: Int) {
        rgb = next
        appearance.setCustom(next, persist = false)
    }

    AccentPreview(appearance.accentBase)

    Spacer(Modifier.height(4.dp))
    ChannelSlider(
        label = "R",
        value = (rgb shr 16) and 0xFF,
        tint = Color(0xFFE5484D),
        onDrag = { apply((rgb and 0x00FFFF) or (it shl 16)) },
    ) { appearance.persistAccent() }
    ChannelSlider(
        label = "G",
        value = (rgb shr 8) and 0xFF,
        tint = Color(0xFF22C55E),
        onDrag = { apply((rgb and 0xFF00FF) or (it shl 8)) },
    ) { appearance.persistAccent() }
    ChannelSlider(
        label = "B",
        value = rgb and 0xFF,
        tint = Color(0xFF2563EB),
        onDrag = { apply((rgb and 0xFFFF00) or it) },
    ) { appearance.persistAccent() }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        Text(
            text = "恢复默认",
            fontSize = 13.sp,
            color = p.accentInk,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .settingsClickable {
                    appearance.resetAccent()
                    rgb = AppearancePrefs.rgbOf(appearance.accentBase)
                }
                .minimumInteractiveComponentSize()
                .padding(horizontal = 8.dp, vertical = 5.dp),
        )
    }
}

/** 派生出来的四档在真实底色上的样子：填充、文字、填充上的字。 */
@Composable
private fun AccentPreview(base: Color) {
    val p = DvTheme.palette
    val colors = remember(base, p.isDark) { DvAccent.derive(base, p.isDark, p.background) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DvSpace.ControlRadius))
            .background(p.surfaceAlt)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(colors.fill),
        )
        Spacer(Modifier.width(8.dp))
        Text("主色预览", style = DvType.Micro, color = colors.ink)
        Spacer(Modifier.weight(1f))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(99.dp))
                .background(colors.fill)
                .padding(horizontal = 9.dp, vertical = 3.dp),
        ) {
            Text("Aa", style = DvType.Micro, color = colors.onFill)
        }
    }
}

/** 单通道 0–255 滑块：轨道按通道着色，数字跟着走。 */
@Composable
private fun ChannelSlider(
    label: String,
    value: Int,
    tint: Color,
    onDrag: (Int) -> Unit,
    onRelease: () -> Unit,
) {
    val p = DvTheme.palette
    Row(verticalAlignment = Alignment.CenterVertically) {
        // 单字符 R/G/B 标签列，宽度归到 4dp 节奏（12dp）。
        Text(label, style = DvType.Micro, color = p.muted, modifier = Modifier.width(12.dp))
        DvSlider(
            progress = value / 255f,
            onProgress = { onDrag((it * 255f).roundToInt().coerceIn(0, 255)) },
            onRelease = onRelease,
            tint = tint,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 2.dp),
        )
        Text(
            text = value.toString(),
            style = DvType.Micro,
            color = p.faint,
            textAlign = TextAlign.End,
            modifier = Modifier.width(26.dp),
        )
    }
}

// ------------------------------------------------------------------ 发现

/** 「发现」子页面：TMDB Key / 代理、MoviePilot 地址 / Token。 */
@Composable
internal fun SettingsDiscoverPage(
    discover: DiscoverPrefs,
    onBack: () -> Unit,
) {
    SettingsSubPage(title = "发现", onBack = onBack) {
        item {
            CardBox {
                Column(Modifier.padding(CardContentPadding)) {
                    DiscoverSettingsCard(discover)
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 同步

/** 「同步」子页面：WebDAV 远端、口令、同步项清单。 */
@Composable
internal fun SettingsSyncPage(
    repo: DvRepository,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    onBack: () -> Unit,
) {
    SettingsSubPage(title = "同步", onBack = onBack) {
        item {
            // item 282：补上统一卡片内衬——原来这一段直接贴着卡片边。
            CardBox {
                Column(Modifier.padding(CardContentPadding)) {
                    SyncSettingsSection(
                        repo = repo,
                        playback = playback,
                        subtitleStyle = subtitleStyle,
                        danmaku = danmaku,
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------ 关于

/**
 * 「关于」子页面：版本、共享核心版本、检查更新。
 *
 * 更新检查原来挂在设置页进入时自动查一次；入口搬进本子页面后，检查跟着
 * 搬到进入「关于」时触发，逻辑不变（命中缓存瞬时返回，手动检查走 force）。
 */
@Composable
internal fun SettingsAboutPage(
    version: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    // 共享核心版本（bug 211/213 之后加）：jniLibs 里的 .so 旧没旧，
    // 这里一眼能看，不用解包 APK 才知道。
    val coreVersion = remember { DvCore.version }

    // 更新检查：进本子页面自动查一次（命中缓存就是瞬时的），点「检查更新」走 force。
    val scope = rememberCoroutineScope()
    var updateState by remember { mutableStateOf<UpdateUiState>(UpdateUiState.Idle) }
    var updateDialog by remember { mutableStateOf<UpdateChecker.Release?>(null) }

    fun checkUpdate(force: Boolean) {
        if (updateState is UpdateUiState.Checking || updateState is UpdateUiState.Downloading) return
        updateState = UpdateUiState.Checking
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                // 拆包后同一版有多个 APK，传设备 ABI 让检查挑能装的那个。
                UpdateChecker.check(
                    currentVersion = version,
                    abis = Build.SUPPORTED_ABIS.toList(),
                    force = force,
                )
            }
            updateState = result.toUiState()
            // 手动检查才发现新版就弹窗；自动检查只把状态写在行里，不打断用户。
            (updateState as? UpdateUiState.Available)?.let { if (force) updateDialog = it.release }
        }
    }

    fun downloadAndInstall(release: UpdateChecker.Release) {
        if (updateState is UpdateUiState.Downloading) return
        // Android 8+ 装 APK 要用户单独授权；没授权先跳授权页，回来再点一次。
        if (!ApkUpdater.canInstall(context)) {
            Toast.makeText(context, "请先允许 DVPlayer 安装未知应用", Toast.LENGTH_LONG).show()
            ApkUpdater.openInstallPermission(context)
            return
        }
        updateState = UpdateUiState.Downloading(release, 0, release.sizeBytes)
        scope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    ApkUpdater.prune(context, release)
                    ApkUpdater.download(context, release) { done, total ->
                        updateState = UpdateUiState.Downloading(release, done, total)
                    }
                }
                updateState = UpdateUiState.Available(release)
                updateDialog = null
                ApkUpdater.install(context, apk)
            } catch (err: CancellationException) {
                // 页面销毁 / 重建时协程被取消：下载已停，别弹一个假的「下载失败」。
                throw err
            } catch (err: Exception) {
                updateState = UpdateUiState.Available(release)
                Toast.makeText(context, err.message ?: "下载失败", Toast.LENGTH_LONG).show()
            }
        }
    }

    LaunchedEffect(Unit) { checkUpdate(force = false) }

    SettingsSubPage(title = "关于", onBack = onBack) {
        item {
            CardBox {
                SettingRow(DvGlyph.Star, "版本", version, showDivider = true)
                SettingRow(DvGlyph.Grid, "核心", coreVersion, showDivider = true)
                UpdateRow(updateState) {
                    when (val state = updateState) {
                        is UpdateUiState.Available -> updateDialog = state.release
                        is UpdateUiState.Checking, is UpdateUiState.Downloading -> Unit
                        else -> checkUpdate(force = true)
                    }
                }
            }
        }
    }

    updateDialog?.let { release ->
        UpdateDialog(
            currentVersion = version,
            release = release,
            downloading = updateState as? UpdateUiState.Downloading,
            onDismiss = { if (updateState !is UpdateUiState.Downloading) updateDialog = null },
            onOpenPage = {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.pageUrl)))
                }.onFailure {
                    Toast.makeText(context, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
                }
            },
            onDownload = { downloadAndInstall(release) },
        )
    }
}

// ------------------------------------------------------------------ 源行

@Composable
private fun SourceRow(
    kind: String,
    name: String,
    detail: String,
    failed: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    showDivider: Boolean,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .settingsClickable(onClick)
            // 视觉规格：内衬对齐设置行基线 12/12，图标槽 32dp 与分割线缩进对齐。
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceIcon(kind, 32.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = DvType.Body,
                fontWeight = FontWeight.Medium,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail,
                style = DvType.Caption,
                fontSize = 13.sp,
                color = p.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (failed) "删除" else "重连",
            fontSize = 13.sp,
            color = if (failed) p.danger else p.muted,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .settingsClickable(if (failed) onRemove else onClick)
                .minimumInteractiveComponentSize()
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
    if (showDivider) {
        SettingDivider()
    }
}