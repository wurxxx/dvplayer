package com.dvplayer.ui.phone.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaItem
import com.dvplayer.data.DvRepository
import com.dvplayer.data.SourceLiveGuide
import com.dvplayer.data.friendlyError
import com.dvplayer.data.liveBadgeColorIndex
import com.dvplayer.data.liveBadgeLabel
import com.dvplayer.data.liveDisplayTitle
import com.dvplayer.data.liveDurationMinutes
import com.dvplayer.data.liveElapsedMinutes
import com.dvplayer.data.liveNowProgrammes
import com.dvplayer.data.liveProgress
import com.dvplayer.data.liveRemainingMinutes
import com.dvplayer.data.liveResolutionBadge
import com.dvplayer.data.liveUsefulPoster
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.PickerSheet
import com.dvplayer.ui.phone.ui.ProgressLine
import com.dvplayer.ui.phone.ui.RoundIconButton
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val LiveBadgePalette = listOf(
    Color(0xFF2D7BE4),
    Color(0xFFF26B38),
    Color(0xFFD43C4C),
    Color(0xFFA653D6),
    Color(0xFF1FA096),
    Color(0xFFCC8223),
    Color(0xFF5174E8),
    Color(0xFF1297A5),
)

@Composable
fun SourceLiveScreen(
    repo: DvRepository,
    sourceId: String,
    libraryId: String,
    title: String,
    onBack: () -> Unit,
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit,
    onPlayItem: (itemId: String, title: String?) -> Unit,
) {
    val libraries = remember(repo.libraries, sourceId) { repo.libraryOf(sourceId).filter { it.category == "live" } }
    var chosen by remember(sourceId, libraryId) { mutableStateOf(libraryId) }
    var picking by remember(sourceId, libraryId) { mutableStateOf(false) }
    val active = libraries.firstOrNull { it.id == chosen } ?: libraries.firstOrNull { it.id == libraryId }
    val activeId = active?.id ?: libraryId
    key(sourceId, activeId) {
        val guide = remember { SourceLiveGuide(repo, activeId) }
        LaunchedEffect(guide) { guide.load() }
        LaunchedEffect(guide.channel?.id, guide.refreshing) { guide.loadProgrammes() }
        LiveContent(
            repo, guide, active?.title?.ifBlank { title } ?: title,
            if (libraries.size > 1) ({ picking = true }) else null,
            onBack, onPlayLive, onPlayItem,
        )
    }
    if (picking && libraries.size > 1) {
        PickerSheet(
            title = "直播库",
            options = libraries.map { it.title },
            selected = libraries.indexOfFirst { it.id == activeId },
            onPick = { chosen = libraries[it].id; picking = false },
            onDismiss = { picking = false },
        )
    }
}

@Composable
private fun LiveContent(
    repo: DvRepository,
    guide: SourceLiveGuide,
    libraryTitle: String,
    onPickLibrary: (() -> Unit)?,
    onBack: () -> Unit,
    onPlayLive: (String, String, String, String) -> Unit,
    onPlayItem: (String, String?) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var playingId by remember { mutableStateOf<String?>(null) }
    var playError by remember { mutableStateOf<String?>(null) }
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val clock = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }

    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000)
            nowMs = System.currentTimeMillis()
        }
    }

    // 频道当前节目副标题：有限并发预取，切换分组/离开页面自动取消。
    LaunchedEffect(guide.group) {
        guide.prefetchChannelMeta(guide.group?.channels.orEmpty())
    }

    fun playChannel(channel: MediaItem) {
        if (playingId != null) return
        playingId = channel.id
        playError = null
        scope.launch {
            val result = runCatchingNoCancellation { repo.playSource(channel.id) }
            playingId = null
            result.onSuccess { play ->
                val headers = JSONArray().apply {
                    play.headers.forEach { header ->
                        put(JSONObject().put("name", header.name).put("value", header.value))
                    }
                }.toString()
                onPlayLive(
                    play.url,
                    play.title.ifBlank { channel.title },
                    headers,
                    play.proxy,
                )
            }.onFailure { err ->
                playError = "播放失败：${friendlyError(err.message)}"
            }
        }
    }

    val channel = guide.channel
    val liveNow = remember(guide.programmes, nowMs) { liveNowProgrammes(guide.programmes, nowMs) }
    val config = LocalConfiguration.current
    val portrait = config.screenHeightDp > config.screenWidthDp
    val compact = config.screenHeightDp < 500
    val bottom = if (compact) 12.dp else 120.dp
    var showAll by remember(channel?.id, guide.refreshing) { mutableStateOf(false) }
    val catchup = remember(guide.programmes, nowMs, channel?.id, portrait) {
        if (portrait) emptyList() else guide.programmes.asReversed().filter { it.catchupTarget(nowMs, channel?.id) != null }
    }
    var showCatchup by remember(channel?.id, guide.refreshing) { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(horizontal = DvPageInset).padding(top = 8.dp, bottom = bottom)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 44.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RoundIconButton(DvGlyph.Back, onBack)
            Text("直播", style = DvType.CardTitle, color = p.text, fontWeight = FontWeight.SemiBold)
            Row(
                Modifier.weight(1f).clip(RoundedCornerShape(DvRadius.Control))
                    .then(if (onPickLibrary != null) Modifier.background(p.surface).clickableNoRipple(onPickLibrary) else Modifier)
                    .padding(horizontal = 8.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    libraryTitle, style = DvType.Caption, color = p.text, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (onPickLibrary != null) DvGlyph(DvGlyph.ChevronDown, tint = p.muted, sizeDp = 10)
            }
            if (channel != null) {
                DvPill(if (guide.refreshing) "刷新中…" else "刷新节目单", false, onClick = guide::refresh)
            }
        }
        if (guide.loading) Text("正在加载频道…", style = DvType.Caption, color = p.muted)
        guide.error?.let { Text("加载失败：$it", style = DvType.Caption, color = p.danger) }
        val group = guide.group
        if (group == null) {
            if (!guide.loading && guide.error == null) Text("这个库还没有直播频道", style = DvType.Caption, color = p.muted)
            return@Column
        }
        if (!portrait && guide.groups.size > 1) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(guide.groups, key = { it.title }) { item ->
                    DvPill(
                        text = item.title,
                        selected = item == group,
                        onClick = { if (group != item) guide.filter(item, guide.query) },
                    )
                }
            }
        }
        BasicTextField(
            value = guide.query,
            onValueChange = { guide.filter(group, it) },
            singleLine = true,
            textStyle = DvType.Caption.copy(color = p.text),
            cursorBrush = SolidColor(p.accent),
            modifier = Modifier.fillMaxWidth().background(p.surface, RoundedCornerShape(DvRadius.Control))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            decorationBox = { input ->
                Box {
                    if (guide.query.isEmpty()) Text("搜索频道或节目…", style = DvType.Caption, color = p.muted)
                    input()
                }
            },
        )
        if (portrait) {
            Row(
                Modifier.fillMaxSize().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.fillMaxWidth(0.34f)) {
                    var expanded by remember { mutableStateOf(false) }
                    val canSwitch = guide.groups.size > 1
                    Box {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .background(p.surface, RoundedCornerShape(DvRadius.Control))
                                .then(if (canSwitch) Modifier.clickableNoRipple { expanded = true } else Modifier)
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                group.title, modifier = Modifier.weight(1f), style = DvType.Caption,
                                color = p.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            if (canSwitch) DvGlyph(DvGlyph.ChevronDown, tint = p.muted, sizeDp = 10)
                        }
                        DropdownMenu(expanded, onDismissRequest = { expanded = false }, containerColor = p.surface) {
                            guide.groups.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.title, color = if (option == group) p.accentInk else p.text) },
                                    onClick = {
                                        expanded = false
                                        playError = null
                                        guide.filter(option, guide.query)
                                    },
                                )
                            }
                        }
                    }
                    key(group.title, guide.query) {
                        LazyColumn {
                            items(guide.channels, key = { it.id }) { item ->
                                LiveChannelRow(
                                    repo = repo, item = item, selected = item.id == channel?.id,
                                    subtitle = guide.subtitleFor(item.id)?.let { liveDisplayTitle(it) },
                                    vertical = true,
                                    onClick = {
                                        playError = null
                                        guide.select(item)
                                    },
                                )
                            }
                        }
                    }
                }
                if (channel == null) {
                    Text("没有匹配的频道", style = DvType.Caption, color = p.muted)
                } else {
                    key(channel.id) {
                        LazyColumn(
                            Modifier.weight(1f).clip(RoundedCornerShape(DvRadius.Poster)).background(p.surface),
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val current = liveNow.current
                                    Text(liveResolutionBadge(channel), style = DvType.Caption, color = p.success)
                                    Text(
                                        liveDisplayTitle(current?.title ?: channel.title),
                                        style = DvType.CardTitle, color = p.text, maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (current != null) {
                                        liveTimeRange(current, clock)?.let {
                                            Text(it, style = DvType.Caption, color = p.muted)
                                        }
                                        if (current.endMs?.let { it > current.startMs } == true) {
                                            ProgressLine(
                                                liveProgress(current, nowMs), Modifier.fillMaxWidth(),
                                                color = p.accent, track = p.divider, height = 3.dp,
                                            )
                                        }
                                    } else {
                                        Text(
                                            guide.programmeError ?: if (guide.programmeLoading) "正在读取节目单…" else "当前暂无节目",
                                            style = DvType.Caption, color = p.muted,
                                        )
                                    }
                                    LiveWatchButton(
                                        label = if (playingId == null) "立即观看" else "连接中…",
                                        enabled = playingId == null,
                                        onClick = { playChannel(channel) },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    )
                                    playError?.let { Text(it, style = DvType.Caption, color = p.danger) }
                                }
                            }
                            if (liveNow.upcoming.isNotEmpty()) {
                                item { Text("接下来", style = DvType.Caption, color = p.muted) }
                                itemsIndexed(liveNow.upcoming, key = { _, entry -> entry.id }) { index, entry ->
                                    LiveProgrammeRow(
                                        entry, clock, showDivider = index < liveNow.upcoming.lastIndex,
                                        onReplay = null, narrow = true,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            return@Column
        }
        if (channel == null) {
            Text(
                if (guide.query.isBlank()) "这个分组还没有频道" else "没有匹配的频道",
                style = DvType.Caption,
                color = p.muted,
                modifier = Modifier.padding(vertical = 12.dp),
            )
            return@Column
        }
        key(group.title, guide.query) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(guide.channels, key = { it.id }) { item ->
                    val selected = item.id == channel.id
                    val subtitleRaw = if (selected) {
                        liveNow.current?.title ?: guide.subtitleFor(item.id)
                    } else {
                        guide.subtitleFor(item.id)
                    }
                    LiveChannelRow(
                        repo = repo,
                        item = item,
                        selected = selected,
                        subtitle = liveDisplayTitle(subtitleRaw).takeIf { it.isNotBlank() },
                        onClick = {
                            playError = null
                            guide.select(item)
                        },
                    )
                }
            }
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(DvRadius.Poster)).background(p.surface),
        ) {
            val current = liveNow.current
            LiveHero(
                repo = repo,
                channel = channel,
                current = current,
                clock = clock,
                nowMs = nowMs,
                playing = playingId != null,
                programmeLoading = guide.programmeLoading,
                compact = compact,
                onWatch = { playChannel(channel) },
            )
            playError?.let {
                Text(
                    it, style = DvType.Caption, color = p.danger,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                )
            }
            val upcoming = liveNow.upcoming
            if (guide.programmeError == null && (upcoming.isNotEmpty() || catchup.isNotEmpty())) {
                val replay = catchup.isNotEmpty() && (showCatchup || upcoming.isEmpty())
                val displayed = when {
                    replay -> catchup
                    showAll -> upcoming
                    else -> upcoming.take(6)
                }
                Row(
                    Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (upcoming.isNotEmpty() && catchup.isNotEmpty()) {
                        DvPill(text = "接下来", selected = !replay, onClick = { showCatchup = false })
                        Spacer(Modifier.width(6.dp))
                        DvPill(text = "回看", selected = replay, onClick = { showCatchup = true })
                    } else {
                        Text(
                            if (replay) "回看" else "接下来",
                            style = DvType.Caption, color = p.muted, fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (!replay && upcoming.size > 6) {
                        Text(
                            if (showAll) "收起节目单" else "完整节目单 >",
                            style = DvType.Caption,
                            color = p.accentInk,
                            modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 4.dp)
                                .clickableNoRipple { showAll = !showAll },
                        )
                    }
                }
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                ) {
                    itemsIndexed(displayed, key = { _, entry -> entry.id }) { index, entry ->
                        val target = if (replay) entry.catchupTarget(nowMs, channel.id) else null
                        LiveProgrammeRow(
                            entry, clock, showDivider = index < displayed.lastIndex,
                            onReplay = target?.let { id -> { onPlayItem(id, entry.title) } },
                        )
                    }
                    item { Spacer(Modifier.height(8.dp)) }
                }
            }
        }
    }
}

@Composable
private fun LiveHero(
    repo: DvRepository,
    channel: MediaItem,
    current: LiveProgramme?,
    clock: SimpleDateFormat,
    nowMs: Long,
    playing: Boolean,
    programmeLoading: Boolean,
    compact: Boolean,
    onWatch: () -> Unit,
) {
    val p = DvTheme.palette
    val heroPath = liveUsefulPoster(current?.posterPath) ?: liveUsefulPoster(channel.posterPath)
    val bitmap = rememberLiveBitmap(heroPath, repo, 1280)
    val title = liveDisplayTitle(if (current != null) current.title else channel.title)
    val subtitle = when {
        current != null -> {
            val range = liveTimeRange(current, clock)
            val name = liveDisplayTitle(channel.title)
            if (range != null) "$name · $range" else name
        }
        programmeLoading -> "正在读取节目单…"
        else -> "当前暂无节目"
    }
    Box(
        Modifier.fillMaxWidth().height(if (compact) 168.dp else 190.dp),
    ) {
        Box(
            Modifier.matchParentSize()
                .background(Brush.verticalGradient(listOf(p.surfaceAlt, p.surface))),
        )
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                contentScale = ContentScale.Crop,
            )
        }
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to Color(0x220B0B0D),
                    0.45f to Color(0x990B0B0D),
                    1f to Color(0xE60B0B0D),
                ),
            ),
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Row(
                    Modifier.clip(RoundedCornerShape(DvRadius.Capsule))
                        .background(p.surface.copy(alpha = 0.92f))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).background(p.success, CircleShape))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        liveResolutionBadge(channel), style = DvType.Caption, color = p.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.weight(1f))
                LiveWatchButton(
                    label = if (playing) "连接中…" else "立即观看",
                    enabled = !playing,
                    onClick = onWatch,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                title, style = DvType.SectionTitle, color = Color.White,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle, style = DvType.Caption, color = Color.White.copy(alpha = 0.78f),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
            val endMs = current?.endMs
            if (current != null && endMs != null && endMs > current.startMs) {
                ProgressLine(
                    liveProgress(current, nowMs), Modifier.fillMaxWidth().padding(top = 10.dp),
                    color = p.accent, track = Color.White.copy(alpha = 0.24f), height = 3.dp,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        liveElapsedMinutes(current, nowMs)?.let { "已播 $it 分钟" }.orEmpty(),
                        style = DvType.Caption, color = Color.White.copy(alpha = 0.72f),
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        liveRemainingMinutes(current, nowMs)?.let { "剩余 $it 分钟" }.orEmpty(),
                        style = DvType.Caption, color = p.accentInk, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveWatchButton(label: String, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val p = DvTheme.palette
    Row(
        modifier.clip(RoundedCornerShape(DvRadius.Capsule))
            .background(if (enabled) p.accent else p.accent.copy(alpha = 0.55f))
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(DvGlyph.Play, tint = p.onAccent, sizeDp = 12)
        Spacer(Modifier.width(4.dp))
        Text(
            label, style = DvType.Caption, color = p.onAccent, fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun LiveChannelRow(
    repo: DvRepository,
    item: MediaItem,
    selected: Boolean,
    subtitle: String?,
    vertical: Boolean = false,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    Row(
        (if (vertical) Modifier.fillMaxWidth().heightIn(min = 48.dp) else Modifier.width(168.dp))
            .selectable(selected, onClick = onClick)
            .background(if (selected) p.surfaceAlt else Color.Transparent, RoundedCornerShape(DvRadius.Control))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) {
            Box(
                Modifier.width(3.dp).height(22.dp)
                    .clip(RoundedCornerShape(DvRadius.Capsule)).background(p.accent),
            )
            Spacer(Modifier.width(7.dp))
        }
        if (!vertical) {
            LiveChannelAvatar(repo, item)
            Spacer(Modifier.width(8.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                liveDisplayTitle(item.title),
                style = DvType.Caption,
                color = if (selected) p.text else p.subtle,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = if (vertical) 2 else 1, overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle, style = DvType.Micro, color = p.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun LiveChannelAvatar(repo: DvRepository, item: MediaItem) {
    val poster = liveUsefulPoster(item.posterPath)
    val bitmap = rememberLiveBitmap(poster, repo, 128)
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(34.dp).clip(RoundedCornerShape(DvRadius.Control)),
            contentScale = ContentScale.Crop,
        )
    } else {
        val p = DvTheme.palette
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(DvRadius.Control))
                .background(LiveBadgePalette[liveBadgeColorIndex(item.title) % LiveBadgePalette.size]),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                liveBadgeLabel(item.title),
                style = DvType.Micro,
                color = p.surface,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
    }
}

internal fun LiveProgramme.catchupTarget(nowMs: Long, channelId: String?): String? {
    val end = endMs ?: return null
    if (!canCatchup || isLive || end <= startMs || end > nowMs) return null
    return playItemId?.takeIf { it.isNotBlank() && it != channelId }
}

@Composable
private fun LiveProgrammeRow(
    entry: LiveProgramme,
    clock: SimpleDateFormat,
    showDivider: Boolean,
    onReplay: (() -> Unit)?,
    narrow: Boolean = false,
) {
    val p = DvTheme.palette
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth()
                .then(if (onReplay != null) Modifier.clickableNoRipple(onReplay) else Modifier)
                .padding(vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                clock.format(Date(entry.startMs)), style = DvType.Caption, color = p.muted,
                modifier = Modifier.width(48.dp),
            )
            Text(
                liveDisplayTitle(entry.title), style = DvType.Caption, color = p.text,
                maxLines = if (narrow) 2 else 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            if (!narrow) liveDurationMinutes(entry)?.let { minutes ->
                Text("$minutes 分钟", style = DvType.Caption, color = p.muted)
            }
            if (onReplay != null) {
                Spacer(Modifier.width(8.dp))
                DvGlyph(DvGlyph.Play, tint = p.accentInk, sizeDp = 12)
            }
        }
        if (showDivider) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(p.divider))
        }
    }
}

private fun liveTimeRange(programme: LiveProgramme, clock: SimpleDateFormat): String? {
    val start = programme.startMs.takeIf { it > 0 }?.let { clock.format(Date(it)) }
    val end = programme.endMs?.takeIf { it > programme.startMs }?.let { clock.format(Date(it)) }
    return when {
        start != null && end != null -> "$start – $end"
        start != null -> start
        end != null -> "至 $end"
        else -> null
    }
}

@Composable
private fun rememberLiveBitmap(path: String?, repo: DvRepository, widthPx: Int): Bitmap? {
    var bitmap by remember(path, widthPx) {
        mutableStateOf(path?.let { repo.cachedBitmap(it, widthPx) })
    }
    LaunchedEffect(path, widthPx, repo.catalogRevision) {
        bitmap = if (path == null) null else repo.bitmap(path, widthPx)
    }
    return bitmap
}
