package com.dvplayer.ui.phone.screens

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.IptvChannel
import com.dvplayer.core.IptvChannels
import com.dvplayer.core.IptvCore
import com.dvplayer.core.IptvEpg
import com.dvplayer.core.IptvList
import com.dvplayer.core.IptvProgramme
import com.dvplayer.core.IptvSubscription
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvPageInset
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/// 直播页的主色 / 选中态跟 App 主题色走（palette 的 accent / onAccent /
/// accentSoft），和设置页「选中态主题色填充」同一口径；不再固定琥珀。

/**
 * 直播（IPTV）页：订阅配置中心 + 频道浏览。
 *
 * 解析 / 订阅 / 请求头 / EPG / 刷新 / 播放计划都在 Rust core；这里只做展示与
 * 表单。字段、默认值与文案和 macOS / Windows 保持一致。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun IptvScreen(
    onPlay: (url: String, title: String, headersJson: String, proxy: String) -> Unit,
    onAdd: () -> Unit,
    /** 「添加」弹框选了直播：进入直播页后直接展开订阅表单。 */
    openAdd: Boolean = false,
    onOpenAddConsumed: () -> Unit = {},
) {
    val context = LocalContext.current
    val core = remember { IptvCore(context.filesDir.absolutePath) }
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()

    var list by remember { mutableStateOf<IptvList?>(null) }
    var channels by remember { mutableStateOf<IptvChannels?>(null) }
    var group by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var favoritesOnly by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<IptvSubscription?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var epg by remember { mutableStateOf<Map<String, List<IptvProgramme>>>(emptyMap()) }
    var latency by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var epgFor by remember { mutableStateOf("") }
    var globalEpgOpen by remember { mutableStateOf(false) }

    LaunchedEffect(openAdd) {
        if (openAdd) {
            editing = IptvSubscription()
            onOpenAddConsumed()
        }
    }

    val active = list?.let { view ->
        view.subscriptions.firstOrNull { it.id == view.activeId } ?: view.subscriptions.firstOrNull()
    }

    fun loadEpg(target: IptvSubscription, view: IptvChannels) {
        if (target.hidePreview) return
        val ids = view.channels.take(50).map { it.id }
        if (ids.isEmpty()) return
        scope.launch {
            try {
                val result: IptvEpg = withContext(Dispatchers.IO) { core.epg(target.id, ids, java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000) }
                if (result.channels.isNotEmpty()) epg = epg + result.channels
            } catch (_: Exception) {
            }
            if (target.hideLatency) return@launch
            try {
                val result = withContext(Dispatchers.IO) { core.probe(target.id, view.channels.take(24).map { it.id }) }
                if (result.isNotEmpty()) latency = latency + result
            } catch (_: Exception) {
            }
        }
    }

    suspend fun loadChannels(target: IptvSubscription) {
        try {
            val fresh = withContext(Dispatchers.IO) {
                core.channels(target.id, if (target.hideGroups) "" else group, query, favoritesOnly)
            }
            channels = fresh
            if (epgFor != target.id) {
                epgFor = target.id
                loadEpg(target, fresh)
            }
        } catch (err: Exception) {
            error = err.message ?: "频道加载失败"
        }
    }

    suspend fun reload() {
        try {
            val fresh = withContext(Dispatchers.IO) { core.list() }
            list = fresh
            error = null
            if (channels == null) {
                val target = fresh.subscriptions.firstOrNull { it.id == fresh.activeId }
                    ?: fresh.subscriptions.firstOrNull()
                if (target != null && target.channelCount > 0) loadChannels(target)
            }
        } catch (err: Exception) {
            error = err.message ?: "直播数据加载失败"
        }
    }


    LaunchedEffect(Unit) {
        reload()
        // 自动刷新到期的订阅：打开页面时后台补一次，不挡首屏。
        try {
            val due = withContext(Dispatchers.IO) { core.refreshDue() }
            if (due.isNotEmpty()) {
                channels = null
                reload()
            }
        } catch (_: Exception) {
        }
    }
    LaunchedEffect(list?.activeId, group, favoritesOnly) {
        val target = list?.subscriptions?.firstOrNull { it.id == list?.activeId }
            ?: list?.subscriptions?.firstOrNull()
        if (target != null && target.channelCount > 0) loadChannels(target)
    }
    LaunchedEffect(query) {
        delay(280)
        val target = list?.subscriptions?.firstOrNull { it.id == list?.activeId }
            ?: list?.subscriptions?.firstOrNull()
        if (target != null && target.channelCount > 0) loadChannels(target)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(bottom = 120.dp),
        contentPadding = PaddingValues(start = DvPageInset, end = DvPageInset, bottom = 20.dp),
    ) {
        item {
            Column(Modifier.padding(top = 10.dp, bottom = 6.dp)) {
                Text("直播", style = DvType.PageTitle, color = p.text)
                // 页头摘要走基线「摘要/值」档：Caption 抬到 13sp + muted。
                Text(
                    "订阅直播源，管理频道、节目单与请求头。",
                    style = DvType.Caption,
                    fontSize = 13.sp,
                    color = p.muted,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    OutlinedButton(
                        onClick = { globalEpgOpen = true },
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("默认节目单", style = DvType.Caption)
                    }
                    Button(
                        onClick = onAdd,
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.onAccent),
                    ) {
                        Text("添加", style = DvType.Caption, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        error?.let { message ->
            item {
                Text(
                    message,
                    style = DvType.Caption,
                    color = p.danger,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp)
                        .background(p.surface, RoundedCornerShape(10.dp))
                        .padding(12.dp),
                )
            }
        }

        if (list == null) {
            item {
                Box(Modifier.fillMaxWidth().padding(vertical = 60.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = p.accent, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                }
            }
        } else if (list?.subscriptions.isNullOrEmpty()) {
            item {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 18.dp)
                        .background(p.surface, RoundedCornerShape(14.dp))
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("还没有直播订阅", style = DvType.SectionTitle, color = p.text)
                    Text("支持 M3U / M3U8 与 TXT（分组用 ,#genre#）", style = DvType.Caption, color = p.faint)
                    // 空态不放「添加」按钮：页头右侧已有同一个入口，两处重复。
                }
            }
        } else {
            items(list!!.subscriptions, key = { it.id }) { sub ->
                SubscriptionCard(
                    sub = sub,
                    busy = busyId == sub.id,
                    onUse = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { core.activate(sub.id) }
                                group = ""
                                query = ""
                                favoritesOnly = false
                                epg = emptyMap()
                                latency = emptyMap()
                                epgFor = ""
                                channels = null
                                reload()
                            } catch (err: Exception) {
                                error = err.message
                            }
                        }
                    },
                    onRefresh = {
                        busyId = sub.id
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { core.refresh(sub.id) }
                                epg = emptyMap()
                                latency = emptyMap()
                                epgFor = ""
                                channels = null
                                reload()
                            } catch (err: Exception) {
                                error = "刷新失败：${err.message}"
                                channels = null
                                reload()
                            }
                            busyId = null
                        }
                    },
                    onEdit = { editing = sub },
                    onDelete = {
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { core.remove(sub.id) }
                                channels = null
                                reload()
                            } catch (err: Exception) {
                                error = err.message
                            }
                        }
                    },
                )
            }

            if (active != null && active.channelCount > 0) {
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 分组标题走基线档：Body + Medium（15sp）。
                        Text("频道", style = DvType.Body, fontWeight = FontWeight.Medium, color = p.text)
                        Text(
                            "全部 ${active.channelCount} 个",
                            style = DvType.Caption,
                            fontSize = 13.sp,
                            color = p.muted,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            leadingIcon = {
                                DvGlyph(DvGlyph.Search, tint = p.faint, sizeDp = 16)
                            },
                            placeholder = { Text("搜索频道", style = DvType.Caption, color = p.faint) },
                            textStyle = DvType.Caption.copy(color = p.text),
                            shape = RoundedCornerShape(9.dp),
                        )
                        // 触控区 48dp、视觉仍是小胶囊：外层 Box 吃点击与按压回弹。
                        val favInteraction = remember { MutableInteractionSource() }
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .pressScale(favInteraction, pressed = 0.97f)
                                .clip(RoundedCornerShape(9.dp))
                                .clickableNoRipple(favInteraction) { favoritesOnly = !favoritesOnly },
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (favoritesOnly) p.accent else p.surface)
                                    .border(1.dp, if (favoritesOnly) Color.Transparent else p.divider,
                                        RoundedCornerShape(9.dp))
                                    .padding(horizontal = 10.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                DvGlyph(
                                    if (favoritesOnly) DvGlyph.StarFilled else DvGlyph.StarOutline,
                                    tint = if (favoritesOnly) p.onAccent else p.muted,
                                    sizeDp = 14,
                                )
                                Text("收藏", style = DvType.Caption,
                                    color = if (favoritesOnly) p.onAccent else p.muted,
                                    modifier = Modifier.padding(start = 5.dp))
                            }
                        }
                    }
                }
                if (!active.hideGroups) {
                    item {
                        FlowRow(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            IptvChip("全部", selected = group.isEmpty()) { group = "" }
                            channels?.groups?.forEach { g ->
                                IptvChip("${g.name} ${g.count}", selected = group == g.name) { group = g.name }
                            }
                        }
                    }
                }
                val rows = channels?.channels.orEmpty()
                if (rows.isEmpty()) {
                    item {
                        Text(
                            if (query.isEmpty()) "这个分组没有频道。" else "没有匹配的频道。",
                            style = DvType.Caption,
                            color = p.faint,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        )
                    }
                } else {
                    items(rows, key = { it.id }) { channel ->
                        ChannelRowView(
                            channel = channel,
                            sub = active,
                            programme = epg[channel.id],
                            latencyMs = latency[channel.id],
                            onFavorite = {
                                scope.launch {
                                    try {
                                        withContext(Dispatchers.IO) {
                                            core.favorite(active.id, channel.id, !channel.favorite)
                                        }
                                        reload()
                                    } catch (err: Exception) {
                                        error = err.message
                                    }
                                }
                            },
                            onPlay = {
                                scope.launch {
                                    try {
                                        val plan = withContext(Dispatchers.IO) { core.play(active.id, channel.id) }
                                        val headers = JSONArray().apply {
                                            plan.headers.forEach { header ->
                                                put(JSONObject().put("name", header.name).put("value", header.value))
                                            }
                                        }.toString()
                                        onPlay(plan.url, plan.title, headers, plan.proxy)
                                    } catch (err: Exception) {
                                        error = "播放失败：${err.message}"
                                    }
                                }
                            },
                        )
                    }
                }
            } else if (active != null) {
                item {
                    Text(
                        if (active.lastStatus == "error") "订阅还没有频道：${active.lastError}"
                        else "还没有频道。点订阅卡片上的「刷新」拉取一次。",
                        style = DvType.Caption,
                        color = p.faint,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }
        }
    }

    editing?.let { draft ->
        IptvEditSheet(
            initial = draft,
            core = core,
            onDismiss = { editing = null },
            onSaved = { saved, refresh ->
                editing = null
                scope.launch {
                    if (refresh) {
                        try {
                            withContext(Dispatchers.IO) { core.refresh(saved.id) }
                        } catch (err: Exception) {
                            error = "刷新失败：${err.message}"
                        }
                    }
                    epg = emptyMap()
                    latency = emptyMap()
                    epgFor = ""
                    channels = null
                    reload()
                }
            },
        )
    }

    if (globalEpgOpen) {
        GlobalEpgSheet(
            initial = list?.globalEpgUrl.orEmpty(),
            onDismiss = { globalEpgOpen = false },
            onSave = { url ->
                globalEpgOpen = false
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { core.setGlobalEpg(url) }
                        reload()
                    } catch (err: Exception) {
                        error = err.message
                    }
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubscriptionCard(
    sub: IptvSubscription,
    busy: Boolean,
    onUse: () -> Unit,
    onRefresh: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val p = DvTheme.palette
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .background(p.surface, RoundedCornerShape(14.dp))
            .border(
                if (sub.active) 1.5.dp else 1.dp,
                if (sub.active) p.accent else p.divider,
                RoundedCornerShape(14.dp),
            )
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            // 和服务器卡片同一套：左上类型图标（电视 + 天线），名称与地址在右。
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(p.accentSoft),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(DvGlyph.Live, tint = p.accent, sizeDp = 18)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                // 卡片标题走基线「标题」档：Body + Medium（15sp）。
                Text(
                    sub.name.ifBlank { "直播订阅" },
                    style = DvType.Body,
                    fontWeight = FontWeight.Medium,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    sub.urlMasked,
                    style = DvType.Caption,
                    fontSize = 13.sp,
                    color = p.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
            if (sub.active) {
                // 「使用中」是状态：绿勾 + 小字。文字不用 success 绿——浅色下绿字
                // 对白底只有 ~3.2:1，不过 AA；颜色语义交给勾图标，文字走正文色。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DvGlyph(DvGlyph.CheckCircle, tint = p.success, sizeDp = 14)
                    Spacer(Modifier.width(4.dp))
                    Text(
                        "使用中",
                        style = DvType.Caption,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = p.text,
                    )
                }
            } else {
                TextButton(onClick = onUse, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("使用", style = DvType.Caption)
                }
            }
        }

        FlowRow(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (sub.autoRefresh) Tag(refreshLabel(sub.refreshMinutes))
            if (sub.epgUrl.isNotEmpty() || sub.tvgUrl.isNotEmpty()) Tag("EPG")
            Tag("${sub.channelCount} 个频道")
            Tag("${sub.groupCount} 个分组")
        }

        Text(
            buildString {
                append("最近刷新 ${timeLabel(sub.lastRefreshMs)}")
                if (sub.favoriteCount > 0) append(" · 收藏 ${sub.favoriteCount}")
            },
            style = DvType.Micro,
            color = p.faint,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (sub.lastStatus == "error" && sub.lastError.isNotEmpty()) {
            // 错误信息是内容不是角标：不低于正文下限 Caption（12.5）。
            Text(
                sub.lastError,
                style = DvType.Caption,
                color = p.danger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }

        HorizontalDivider(color = p.divider, modifier = Modifier.padding(vertical = 9.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(
                onClick = onRefresh,
                enabled = !busy,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DvGlyph(DvGlyph.Refresh, tint = p.muted, sizeDp = 14)
                    Text(if (busy) "刷新中…" else "刷新", style = DvType.Caption,
                        modifier = Modifier.padding(start = 5.dp))
                }
            }
            OutlinedButton(
                onClick = onEdit,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("编辑", style = DvType.Caption)
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDelete, modifier = Modifier.heightIn(min = 48.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    DvGlyph(DvGlyph.Trash, tint = p.danger, sizeDp = 14)
                    Text("删除", style = DvType.Caption, color = p.danger,
                        modifier = Modifier.padding(start = 5.dp))
                }
            }
        }
    }
}

@Composable
private fun IptvChip(text: String, selected: Boolean, onClick: () -> Unit) {
    val p = DvTheme.palette
    // 触控区 48dp、视觉仍是小胶囊：外层 Box 吃点击与按压回弹。
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .pressScale(interaction, pressed = 0.97f)
            .clip(RoundedCornerShape(99.dp))
            .clickableNoRipple(interaction, onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = DvType.Caption,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) p.onAccent else p.muted,
            modifier = Modifier
                .clip(RoundedCornerShape(99.dp))
                .background(if (selected) p.accent else p.surface)
                .border(1.dp, if (selected) Color.Transparent else p.divider, RoundedCornerShape(99.dp))
                .padding(horizontal = 11.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun Tag(text: String) {
    val p = DvTheme.palette
    Text(
        text,
        style = DvType.Micro,
        color = p.muted,
        modifier = Modifier
            .background(p.surfaceAlt, RoundedCornerShape(99.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

@Composable
private fun ChannelRowView(
    channel: IptvChannel,
    sub: IptvSubscription,
    programme: List<IptvProgramme>?,
    latencyMs: Long?,
    onFavorite: () -> Unit,
    onPlay: () -> Unit,
) {
    val p = DvTheme.palette
    val rowInteraction = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .pressScale(rowInteraction, pressed = 0.98f)
            .clickableNoRipple(rowInteraction, onPlay)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!sub.hideLogo) {
            Box(
                Modifier
                    .size(32.dp)
                    .background(p.surfaceAlt, RoundedCornerShape(7.dp)),
                contentAlignment = Alignment.Center,
            ) {
                RemoteLogo(channel.logo)
            }
            Spacer(Modifier.width(9.dp))
        }

        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!channel.number.isNullOrEmpty()) {
                    Text(
                        channel.number.orEmpty(),
                        style = DvType.Micro,
                        color = p.faint,
                        modifier = Modifier.width(22.dp),
                    )
                }
                // 频道行标题走基线「标题」档：Body + Medium（15sp）。
                Text(
                    channel.name,
                    style = DvType.Body,
                    fontWeight = FontWeight.Medium,
                    color = p.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!sub.hideGroups && channel.groups.isNotEmpty() && channel.groups.first() != "未分组") {
                    Text(
                        channel.groups.first(),
                        style = DvType.Micro,
                        color = p.faint,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .background(p.surfaceAlt, RoundedCornerShape(99.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            if (!sub.hidePreview) {
                previewLine(programme)?.let { line ->
                    // 节目摘要走基线「摘要/值」档：Caption 抬到 13sp + muted。
                    Text(
                        line,
                        style = DvType.Caption,
                        fontSize = 13.sp,
                        color = p.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }

        if (!sub.hideLatency && latencyMs != null) {
            // 延迟是值：同「摘要/值」档 13sp，颜色仍按语义分档。
            Text(
                "$latencyMs ms",
                style = DvType.Caption,
                fontSize = 13.sp,
                color = when {
                    latencyMs < 200 -> p.success
                    latencyMs >= 600 -> p.danger
                    else -> p.muted
                },
                modifier = Modifier.padding(horizontal = 6.dp),
            )
        }

        // 星形 / 播放图标视觉尺寸不变，触控区抬到 48dp。
        val starInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier
                .size(48.dp)
                .pressScale(starInteraction, pressed = 0.9f)
                .clip(RoundedCornerShape(8.dp))
                .clickableNoRipple(starInteraction, onFavorite),
            contentAlignment = Alignment.Center,
        ) {
            DvGlyph(
                if (channel.favorite) DvGlyph.StarFilled else DvGlyph.StarOutline,
                tint = if (channel.favorite) p.accent else p.faint,
                sizeDp = 16,
            )
        }
        val playInteraction = remember { MutableInteractionSource() }
        Box(
            Modifier
                .size(48.dp)
                .pressScale(playInteraction, pressed = 0.9f)
                .clip(RoundedCornerShape(8.dp))
                .clickableNoRipple(playInteraction, onPlay),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(p.surfaceAlt),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(DvGlyph.Play, tint = p.text, sizeDp = 14)
            }
        }
    }
    HorizontalDivider(color = p.divider, modifier = Modifier.padding(start = 42.dp))
}

@Composable
private fun RemoteLogo(url: String?) {
    if (url.isNullOrBlank()) {
        DvGlyph(DvGlyph.Live, tint = DvTheme.palette.faint, sizeDp = 16)
        return
    }
    val bitmap = rememberLogo(url)
    if (bitmap != null) {
        Image(
            bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(32.dp).clip(RoundedCornerShape(7.dp)),
            contentScale = ContentScale.Fit,
        )
    } else {
        DvGlyph(DvGlyph.Live, tint = DvTheme.palette.faint, sizeDp = 16)
    }
}

/// 台标缓存。列表在后台线程也可能触发加载（预取 / 重建），普通 HashMap
/// 并发读写会损坏，必须加锁；失败记 null，坏地址不反复重试。
private val logoCache: MutableMap<String, Bitmap?> =
    java.util.Collections.synchronizedMap(HashMap())

/// 在途去重：同一 URL 的并发加载共享一个下载。缓存要等下载完成才写入，
/// 不去重的话首屏每个频道都会对同一台标各发一次请求（和 macOS / Windows
/// 的台标缓存风暴同一个问题）。先登记者负责下载，其余等它的结果。
private val logoInFlight: MutableMap<String, kotlinx.coroutines.CompletableDeferred<Bitmap?>> =
    java.util.Collections.synchronizedMap(HashMap())

/// 台标字节上限：图标都是小图，超限一律当坏地址，别把带宽吃光。
private const val MAX_LOGO_BYTES = 2 * 1024 * 1024

/// 限长读流：超过 limit 直接返回 null（调用方当加载失败处理）。
private fun readBounded(input: java.io.InputStream, limit: Int): ByteArray? {
    val output = java.io.ByteArrayOutputStream(limit)
    val chunk = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        val read = input.read(chunk)
        if (read <= 0) break
        total += read
        if (total > limit) return null
        output.write(chunk, 0, read)
    }
    return output.toByteArray()
}

@Composable
private fun rememberLogo(url: String): Bitmap? {
    var bitmap by remember(url) { mutableStateOf(synchronized(logoCache) { logoCache[url] }) }
    LaunchedEffect(url) {
        if (synchronized(logoCache) { logoCache.containsKey(url) }) return@LaunchedEffect
        // 在途去重：先登记者负责下载，并发同 URL 等它的结果，不再各发一次请求。
        val registration = synchronized(logoInFlight) {
            logoInFlight[url]?.let { it to false } ?: run {
                val created = kotlinx.coroutines.CompletableDeferred<Bitmap?>()
                logoInFlight[url] = created
                created to true
            }
        }
        val (deferred, owner) = registration
        var loaded: Bitmap? = null
        if (owner) {
            try {
                loaded = withContext(Dispatchers.IO) {
                    try {
                        val connection = URL(url).openConnection() as java.net.HttpURLConnection
                        connection.connectTimeout = 8000
                        connection.readTimeout = 8000
                        connection.connect()
                        if (!connection.responseCode.toString().startsWith("2")) {
                            null
                        } else {
                            connection.inputStream.use { stream ->
                                readBounded(stream, MAX_LOGO_BYTES)
                                    ?.let { bytes -> BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                            }
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
                synchronized(logoCache) {
                    // 频道最多 5 万个，台标位图不能无限囤：超量整表清空重来。
                    if (logoCache.size > 512) logoCache.clear()
                    logoCache[url] = loaded
                }
            } finally {
                // 唤醒等待者：owner 协程中途被取消时 loaded 还是 null，等待者
                // 拿到空台标；缓存不写，后续组合会重试。
                deferred.complete(loaded)
                synchronized(logoInFlight) {
                    if (logoInFlight[url] === deferred) logoInFlight.remove(url)
                }
            }
        } else {
            loaded = deferred.await()
        }
        bitmap = loaded
    }
    return bitmap
}

private fun previewLine(items: List<IptvProgramme>?): String? {
    if (items.isNullOrEmpty()) return null
    val now = System.currentTimeMillis()
    val current = items.lastOrNull { item ->
        val end = item.endMs ?: (item.startMs + 3_600_000)
        item.startMs <= now && end > now
    }
    if (current != null) {
        val end = current.endMs?.let { clock(it) }
        return if (end != null) {
            "正在播：${current.title}  ${clock(current.startMs)}–$end"
        } else {
            "正在播：${current.title}"
        }
    }
    val next = items.firstOrNull { it.startMs > now } ?: return null
    return "下一档：${next.title}  ${clock(next.startMs)}"
}

private fun refreshLabel(minutes: Int): String = when {
    minutes % (24 * 60) == 0 -> "每 ${minutes / (24 * 60)} 天"
    minutes % 60 == 0 -> "每 ${minutes / 60} 小时"
    else -> "每 $minutes 分钟"
}

private fun timeLabel(ms: Long): String {
    if (ms <= 0) return "从未刷新"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
}

private fun clock(ms: Long): String {
    val date = Date(ms)
    val today = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(Date())
    val day = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(date)
    return SimpleDateFormat(if (day == today) "HH:mm" else "MM-dd HH:mm", Locale.getDefault()).format(date)
}

// ── 编辑表单 ────────────────────────────────────────────────────────────────

private val IptvIntervals = listOf(15, 30, 60, 180, 360, 720, 1440, 2880, 10080)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun IptvEditSheet(
    initial: IptvSubscription,
    core: IptvCore,
    onDismiss: () -> Unit,
    onSaved: (IptvSubscription, Boolean) -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(initial.url) }
    var name by remember { mutableStateOf(initial.name) }
    var epgUrl by remember { mutableStateOf(initial.epgUrl) }
    var userAgent by remember { mutableStateOf(initial.userAgent) }
    var referer by remember { mutableStateOf(initial.referer) }
    var headers by remember { mutableStateOf(initial.headers) }
    var proxy by remember { mutableStateOf(initial.proxy) }
    var headersForSource by remember { mutableStateOf(initial.headersForSource) }
    var autoRefresh by remember { mutableStateOf(initial.autoRefresh) }
    var refreshMinutes by remember { mutableStateOf(initial.refreshMinutes) }
    var hidePreview by remember { mutableStateOf(initial.hidePreview) }
    var hideLatency by remember { mutableStateOf(initial.hideLatency) }
    var hideLogo by remember { mutableStateOf(initial.hideLogo) }
    var hideGroups by remember { mutableStateOf(initial.hideGroups) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var intervalOpen by remember { mutableStateOf(false) }

    val save: (Boolean) -> Unit = save@{ refresh ->
        val address = url.trim()
        if (address.isEmpty()) {
            error = "请填写配置链接。"
            return@save
        }
        if (!address.startsWith("http://") && !address.startsWith("https://")) {
            error = "配置链接必须是 HTTP(S) 地址。"
            return@save
        }
        val draft = initial.copy(
            name = name.trim(),
            url = address,
            epgUrl = epgUrl.trim(),
            userAgent = userAgent.trim(),
            referer = referer.trim(),
            headers = headers,
            proxy = proxy.trim(),
            headersForSource = headersForSource,
            autoRefresh = autoRefresh,
            refreshMinutes = refreshMinutes,
            hidePreview = hidePreview,
            hideLatency = hideLatency,
            hideLogo = hideLogo,
            hideGroups = hideGroups,
        )
        saving = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { core.save(draft) }
                saving = false
                onSaved(saved, refresh)
            } catch (err: Exception) {
                saving = false
                error = err.message
            }
        }
    }

    // 底部弹出（和 AddSourceKindDialog / PickerSheet 同一套约定）：把手、点蒙层 /
    // 下拉收起；表单区超高内部滚动，说明与动作区固定在底部不被表单挤走。
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(p.divider),
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    if (initial.id.isEmpty()) "添加订阅" else "修改配置",
                    style = DvType.SectionTitle,
                    color = p.text,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("✕", style = DvType.SectionTitle, color = p.muted)
                }
            }
            HorizontalDivider(color = p.divider)

            BoxWithConstraints(Modifier.fillMaxWidth()) {
                Column(
                    Modifier
                        .heightIn(max = maxHeight * 0.62f)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GroupHeader("订阅信息")
                    IptvField("配置链接 · 必填", url, "https://example.com/live.m3u") { url = it }
                    Hint("支持 M3U / M3U8 / TXT。")
                    IptvField("配置名称", name, "留空使用「直播订阅」") { name = it }
                    IptvField("节目单地址", epgUrl, "支持 XML 和 DIYP 接口（可选）") { epgUrl = it }
                    Hint("优先级：此处 > 源文件 url-tvg > 全局默认。")

                    GroupHeader("更新与显示", top = 6)
                    IptvSwitch("自动刷新配置", autoRefresh) {
                        autoRefresh = it
                        if (!it) intervalOpen = false
                    }
                    if (autoRefresh) {
                        Box {
                            val intervalInteraction = remember { MutableInteractionSource() }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .pressScale(intervalInteraction, pressed = 0.98f)
                                    .clip(RoundedCornerShape(9.dp))
                                    .clickableNoRipple(intervalInteraction) { intervalOpen = true },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("刷新间隔", style = DvType.Body, fontWeight = FontWeight.Medium, color = p.text)
                                Spacer(Modifier.weight(1f))
                                Text(
                                    refreshLabel(refreshMinutes),
                                    style = DvType.Caption,
                                    fontSize = 13.sp,
                                    color = p.muted,
                                )
                            }
                            DropdownMenu(expanded = intervalOpen, onDismissRequest = { intervalOpen = false }) {
                                IptvIntervals.forEach { minutes ->
                                    DropdownMenuItem(
                                        text = { Text(refreshLabel(minutes), style = DvType.Body) },
                                        onClick = {
                                            refreshMinutes = minutes
                                            intervalOpen = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = p.divider)
                    IptvSwitch("关闭预览图", hidePreview) { hidePreview = it }
                    IptvSwitch("关闭延迟检测", hideLatency) { hideLatency = it }
                    IptvSwitch("关闭内置台标", hideLogo) { hideLogo = it }
                    IptvSwitch("不显示分组", hideGroups) { hideGroups = it }

                    GroupHeader("高级设置", top = 6)
                    IptvField("User-Agent", userAgent, "例如 qqlive") { userAgent = it }
                    IptvField("Referer", referer, "https://example.com") { referer = it }
                    IptvField("自定义 Header", headers, "Header-Name=HeaderValue，多个换行", singleLine = false) { headers = it }
                    IptvField("代理", proxy, "跟随全局（留空）") { proxy = it }
                    Hint("用于播放、延迟检测、节目单等请求；不影响配置获取与刷新。")
                    HorizontalDivider(color = p.divider)
                    IptvSwitch("将以上请求头用于添加配置", headersForSource) { headersForSource = it }

                    error?.let {
                        Text(it, style = DvType.Caption, color = p.danger, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }

            HorizontalDivider(color = p.divider)
            Column(Modifier.padding(top = 12.dp)) {
                // 说明独占一行：动作按钮拿整行宽，文案不折行（maxLines=1 兜底）。
                Text("仅保存将保留现有频道列表", style = DvType.Micro, color = p.faint)
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { save(false) },
                        enabled = !saving,
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("仅保存", style = DvType.Caption, maxLines = 1)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { save(true) },
                        enabled = !saving,
                        shape = RoundedCornerShape(9.dp),
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.onAccent),
                    ) { Text("保存并刷新", style = DvType.Caption, fontWeight = FontWeight.SemiBold, maxLines = 1) }
                }
            }
        }
    }
}

@Composable
private fun GroupHeader(text: String, top: Int = 0) {
    // 分组标题走基线档：Body + Medium（15sp），和设置页 GroupTitle 同口径。
    Text(
        text,
        style = DvType.Body,
        fontWeight = FontWeight.Medium,
        color = DvTheme.palette.text,
        modifier = Modifier.padding(top = top.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(text, style = DvType.Micro, color = DvTheme.palette.faint)
}

@Composable
private fun IptvField(
    label: String,
    value: String,
    placeholder: String,
    singleLine: Boolean = true,
    onChange: (String) -> Unit,
) {
    val p = DvTheme.palette
    Column {
        Text(label, style = DvType.Caption, color = p.faint, modifier = Modifier.padding(bottom = 4.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().heightIn(min = if (singleLine) 48.dp else 88.dp),
            singleLine = singleLine,
            placeholder = { Text(placeholder, style = DvType.Caption, color = p.faint) },
            textStyle = DvType.Caption.copy(color = p.text),
            shape = RoundedCornerShape(9.dp),
        )
    }
}

@Composable
private fun IptvSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Row(
        // 行高 48dp（和设置页开关行同口径）。
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = DvType.Body, fontWeight = FontWeight.Medium, color = p.text)
        Spacer(Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = p.accent,
                checkedThumbColor = Color.White,
                checkedBorderColor = Color.Transparent,
                uncheckedTrackColor = Color(0xFF3A3A46),
                uncheckedThumbColor = Color.White,
                uncheckedBorderColor = Color.Transparent,
            ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GlobalEpgSheet(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val p = DvTheme.palette
    var value by remember { mutableStateOf(initial) }
    // 和订阅表单同一套底部弹层约定；动作区整行宽，按钮文案不折行。
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = p.surface,
        contentColor = p.text,
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 10.dp, bottom = 4.dp)
                    .size(width = 36.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(p.divider),
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Text("默认节目单", style = DvType.SectionTitle, color = p.text, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("✕", style = DvType.SectionTitle, color = p.muted)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "订阅与源文件（url-tvg）都没填节目单地址时使用；支持 XMLTV 与 DIYP。",
                style = DvType.Caption,
                fontSize = 13.sp,
                color = p.muted,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                placeholder = { Text("https://example.com/epg.xml", style = DvType.Caption) },
                textStyle = DvType.Caption,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("取消", style = DvType.Caption, maxLines = 1)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { onSave(value.trim()) },
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.onAccent),
                ) {
                    Text("保存", style = DvType.Caption, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}
