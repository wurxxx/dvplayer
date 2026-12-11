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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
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
import com.dvplayer.design.DvAccent
import com.dvplayer.design.DvAccentPreset
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvSlider
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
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
import com.dvplayer.design.SourceIcon
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.player.SubtitleStyleEditor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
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
    val p = DvTheme.palette
    val context = LocalContext.current
    val version = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.1.0"
    }
    // 共享核心版本（bug 211/213 之后加）：jniLibs 里的 .so 旧没旧，
    // 设置页一眼能看，不用解包 APK 才知道。
    val coreVersion = remember { DvCore.version }

    // 更新检查：进设置页自动查一次（命中缓存就是瞬时的），点「检查更新」走 force。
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

        // 媒体源
        item { GroupLabel("媒体源") }
        item {
            CardBox {
                repo.configs.forEachIndexed { index, cfg ->
                    val conn = repo.connections[cfg.id]
                    SourceRow(
                        kind = cfg.kind,
                        name = cfg.name,
                        detail = sourceSubtitle(cfg.kind, cfg.base, cfg.paths),
                        ok = conn?.ok == true,
                        failed = conn != null && !conn.ok,
                        connecting = repo.connecting && conn == null,
                        onClick = { onReconnect(cfg.id) },
                        onRemove = { onRemoveSource(cfg) },
                        showDivider = index != repo.configs.lastIndex,
                    )
                }
                if (repo.configs.isEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickableNoRipple(onAddSource)
                            .padding(horizontal = 10.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("还没有源，点这里添加", style = DvType.Caption, color = p.faint)
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickableNoRipple(onAddSource)
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconBox(DvGlyph.Plus)
                    Spacer(Modifier.width(9.dp))
                    Text("添加", style = DvType.Caption, color = p.accentInk)
                }
            }
        }

        // 播放
        item { GroupLabel("播放") }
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

        // 字幕
        item { GroupLabel("字幕") }
        item {
            CardBox {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 12.dp)) {
                    SubtitleStyleEditor(
                        style = subtitleStyle.style,
                        onStyleChange = { subtitleStyle.update(it) },
                        onReset = { subtitleStyle.reset() },
                    )
                }
            }
        }

        // 弹幕
        item { GroupLabel("弹幕") }
        item {
            CardBox {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 12.dp)) {
                    DanmakuSettingsSection(danmaku)
                }
            }
        }

        // 外观
        item { GroupLabel("外观") }
        item {
            CardBox {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 11.dp)) {
                    SettingLabel(DvGlyph.Settings, "主题")
                    Spacer(Modifier.height(9.dp))
                    ThemeModePicker(appearance.mode) { appearance.chooseMode(it) }
                }
            }
        }
        item {
            CardBox {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 11.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SettingLabel(DvGlyph.Star, "主题色", Modifier.weight(1f))
                        Text(
                            text = appearance.preset?.label
                                ?: if (appearance.isCustom) "自定义" else DvAccent.Default.label,
                            style = DvType.Micro,
                            color = p.faint,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    AccentSwatches(appearance)
                    if (appearance.isCustom) {
                        Spacer(Modifier.height(11.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(p.divider),
                        )
                        Spacer(Modifier.height(11.dp))
                        CustomAccentEditor(appearance)
                    }
                }
            }
        }

        // 发现
        item { GroupLabel("发现") }
        item {
            CardBox {
                Column(Modifier.padding(horizontal = 10.dp, vertical = 11.dp)) {
                    DiscoverSettingsCard(discover)
                }
            }
        }

        // 关于
        item { GroupLabel("同步") }
        item {
            CardBox {
                SyncSettingsSection(
                    repo = repo,
                    playback = playback,
                    subtitleStyle = subtitleStyle,
                    danmaku = danmaku,
                )
            }
        }

        item { GroupLabel("关于") }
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

        item { Spacer(Modifier.height(12.dp)) }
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

/**
 * 缓存时长（item 164）：点开选 2 / 5 / 10 / 30 分钟或「无限制」。
 *
 * 预读按「分钟数」约束：预算 = min(「播放缓冲」MB 硬上限, 估算码率 × 分钟数)，
 * 几百兆的小片不再被一次性整文件拉满。默认 10 分钟；「无限制」= 旧行为
 * （只受 MB 上限）。改完下一次播放生效。
 */
@Composable
private fun CacheDurationRow(prefs: PlaybackPrefs, showDivider: Boolean) {
    val p = DvTheme.palette
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickableNoRipple { menu = true }
                .padding(horizontal = 10.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconBox(DvGlyph.Clock)
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "缓存时长",
                    style = DvType.Caption,
                    fontSize = DvType.CardTitle.fontSize,
                    color = p.text,
                )
                Text(
                    "只预读这些分钟，小片不拉满",
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                PlaybackPrefs.cacheLabel(prefs.cacheMinutes),
                style = DvType.Caption,
                color = p.accentInk,
            )
        }
        DropdownMenu(
            expanded = menu,
            onDismissRequest = { menu = false },
            containerColor = p.surface,
        ) {
            // 「无限制」（0）排在最后：日常用分钟档，它只是逃生门。
            (PlaybackPrefs.CacheMinuteOptions + 0).forEach { minutes ->
                DropdownMenuItem(
                    text = {
                        Text(PlaybackPrefs.cacheLabel(minutes), fontSize = 13.sp, color = p.text)
                    },
                    trailingIcon = if (minutes == prefs.cacheMinutes) {
                        { DvGlyph(DvGlyph.Check, tint = p.accentInk, sizeDp = 14) }
                    } else {
                        null
                    },
                    onClick = {
                        prefs.chooseCacheMinutes(minutes)
                        menu = false
                    },
                )
            }
        }
    }
    if (showDivider) {
        Box(
            Modifier
                .padding(start = 41.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(p.divider),
        )
    }
}

/**
 * 播放缓冲（单文件缓存的 MB 硬上限）：点开选 256 MB ～ 4 GB。
 *
 * 预读预算 = min(本上限, 估算码率 × 「缓存时长」)，见 [CacheDurationRow]。
 * 高档码率片仍被这里兜住（原盘调大）；小体积片由分钟档约束，不再整文件拉满。
 * 改完下一次播放生效。
 */
@Composable
private fun BufferSizeRow(prefs: PlaybackPrefs, showDivider: Boolean) {
    val p = DvTheme.palette
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickableNoRipple { menu = true }
                .padding(horizontal = 10.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconBox(DvGlyph.Refresh)
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "播放缓冲",
                    style = DvType.Caption,
                    fontSize = DvType.CardTitle.fontSize,
                    color = p.text,
                )
                Text(
                    "单文件缓存上限，原盘调大",
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(
                PlaybackPrefs.label(prefs.bufferSizeMb),
                style = DvType.Caption,
                color = p.accentInk,
            )
        }
        DropdownMenu(
            expanded = menu,
            onDismissRequest = { menu = false },
            containerColor = p.surface,
        ) {
            PlaybackPrefs.BufferOptions.forEach { mb ->
                DropdownMenuItem(
                    text = { Text(PlaybackPrefs.label(mb), fontSize = 13.sp, color = p.text) },
                    trailingIcon = if (mb == prefs.bufferSizeMb) {
                        { DvGlyph(DvGlyph.Check, tint = p.accentInk, sizeDp = 14) }
                    } else {
                        null
                    },
                    onClick = {
                        prefs.chooseBuffer(mb)
                        menu = false
                    },
                )
            }
        }
    }
    if (showDivider) {
        Box(
            Modifier
                .padding(start = 41.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(p.divider),
        )
    }
}

/** 图标 + 标题，和 [SettingRow] 的排版对齐（外观组里没有右侧数值）。 */
@Composable
private fun SettingLabel(glyph: DvGlyph, text: String, modifier: Modifier = Modifier) {
    val p = DvTheme.palette
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        IconBox(glyph)
        Spacer(Modifier.width(9.dp))
        Text(
            text,
            style = DvType.Caption,
            fontSize = DvType.CardTitle.fontSize,
            color = p.text,
        )
    }
}

/** 跟随系统 / 深色 / 浅色：底槽里浮起选中块，不用 Material 的分段控件。 */
@Composable
private fun ThemeModePicker(current: AppearanceMode, onPick: (AppearanceMode) -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(DvSpace.ControlRadius))
            .background(p.surfaceAlt)
            .padding(2.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        AppearanceMode.entries.forEach { mode ->
            val on = mode == current
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(30.dp)
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (on) p.surface else Color.Transparent)
                    .border(
                        1.dp,
                        if (on) p.accent.copy(alpha = 0.34f) else Color.Transparent,
                        RoundedCornerShape(7.dp),
                    )
                    .clickableNoRipple { onPick(mode) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = mode.label,
                    style = DvType.Micro,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (on) p.text else p.muted,
                    maxLines = 1,
                )
            }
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
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .clickableNoRipple(onClick),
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
            style = DvType.Micro,
            color = p.muted,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickableNoRipple {
                    appearance.resetAccent()
                    rgb = AppearancePrefs.rgbOf(appearance.accentBase)
                }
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
        Text(label, style = DvType.Micro, color = p.muted, modifier = Modifier.width(10.dp))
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

@Composable
private fun GroupLabel(text: String) {
    Text(
        text,
        style = DvType.Micro,
        fontSize = DvType.Micro.fontSize,
        color = DvTheme.palette.faint,
        letterSpacing = 0.6.sp,
        modifier = Modifier.padding(top = 16.dp, bottom = 6.dp, start = 2.dp),
    )
}

@Composable
private fun CardBox(content: @Composable () -> Unit) {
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

@Composable
private fun SettingRow(
    glyph: DvGlyph,
    label: String,
    value: String?,
    showDivider: Boolean,
    trailing: (@Composable () -> Unit)? = null,
) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconBox(glyph)
        Spacer(Modifier.width(9.dp))
        Text(
            label,
            style = DvType.Caption,
            fontSize = DvType.CardTitle.fontSize,
            color = p.text,
            modifier = Modifier.weight(1f),
        )
        if (value != null) {
            Text(value, style = DvType.Caption, color = p.faint)
        }
        trailing?.invoke()
    }
    if (showDivider) {
        Box(
            Modifier
                .padding(start = 41.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(p.divider),
        )
    }
}

@Composable
private fun IconBox(glyph: DvGlyph) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .size(22.dp)
            .clip(RoundedCornerShape(6.5.dp))
            .background(p.accentSoft),
        contentAlignment = Alignment.Center,
    ) {
        DvGlyph(glyph, tint = p.accentInk, sizeDp = 12)
    }
}

@Composable
private fun SourceRow(
    kind: String,
    name: String,
    detail: String,
    ok: Boolean,
    failed: Boolean,
    connecting: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    showDivider: Boolean,
) {
    val p = DvTheme.palette
    val color = when {
        connecting -> p.faint
        ok -> p.success
        failed -> p.danger
        else -> p.faint
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickableNoRipple(onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SourceIcon(kind, 22.dp)
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = DvType.Caption,
                fontSize = DvType.CardTitle.fontSize,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                detail,
                style = DvType.Micro,
                color = p.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (failed) "删除" else "重连",
            style = DvType.Micro,
            color = if (failed) p.danger else p.muted,
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickableNoRipple(if (failed) onRemove else onClick)
                .padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
    if (showDivider) {
        Box(
            Modifier
                .padding(start = 41.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(p.divider),
        )
    }
}

@Composable
fun DvToggle(on: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .width(21.dp)
            .height(13.dp)
            .clip(RoundedCornerShape(99.dp))
            .background(if (on) p.accent else if (p.isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.13f))
            .clickableNoRipple { onChange(!on) },
    ) {
        Box(
            Modifier
                .align(if (on) Alignment.CenterEnd else Alignment.CenterStart)
                .padding(1.5.dp)
                .size(10.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(Color.White),
        )
    }
}
