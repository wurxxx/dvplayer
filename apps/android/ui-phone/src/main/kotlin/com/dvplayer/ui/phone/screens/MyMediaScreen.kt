package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.DvSpace
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.data.HomeLibraryConfig
import com.dvplayer.ui.phone.data.HomeLibraryItem
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.data.PhoneRepository
import com.dvplayer.ui.phone.ui.DialogFullscreen
import com.dvplayer.ui.phone.ui.RemoteImage
import com.dvplayer.ui.phone.ui.ScreenHeader
import com.dvplayer.ui.phone.ui.cleanTitle
import kotlin.math.roundToInt

private val RowHeight = 68.dp
private val RowGap = 8.dp

/**
 * 「我的媒体」库卡清单右上角「管理」打开的排序 / 改名 / 隐藏页。
 *
 * 浏览态点行进库；编辑态拖动 `≡` 排序、点名称改名、行尾眼睛控制是否出现在首页。
 * 改动即时保存，没有「保存 / 取消」。全部隐藏的库留在底部「已隐藏」组里，
 * 避免隐藏之后连入口都找不到。
 */
@Composable
fun MyMediaScreen(
    repo: PhoneRepository,
    prefs: HomeLibraryPrefs,
    sourceId: String,
    onBack: () -> Unit,
    onOpenCategory: (String, String) -> Unit,
) {
    val p = DvTheme.palette
    val allLibs = repo.libraryOf(sourceId)
    val resolved = remember(allLibs, prefs.revision) {
        prefs.resolve(sourceId, allLibs, ::cleanTitle)
    }
    val visible = remember(resolved) { resolved.filterNot { it.hidden } }
    val hidden = remember(resolved) { resolved.filter { it.hidden } }

    var editing by remember { mutableStateOf(false) }
    var showHidden by remember { mutableStateOf(false) }
    var renameId by remember { mutableStateOf<String?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    var dragId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }
    val stepPx = with(LocalDensity.current) { (RowHeight + RowGap).toPx() }

    // 条目数不进首屏，进这一页时补一次；拿不到的库显示 —。
    LaunchedEffect(allLibs) {
        if (allLibs.any { repo.counts[it.id] == null }) {
            repo.refreshCounts(sourceId)
        }
    }

    fun countOf(item: HomeLibraryItem): String =
        repo.counts[item.library.id]?.let { "$it 个" } ?: "—"

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = TabReserve),
    ) {
        item {
            ScreenHeader(
                title = "管理我的媒体",
                onBack = onBack,
                subtitle = if (editing) "拖动 ≡ 排序 · 点名称改名" else null,
            ) {
                if (resolved.isNotEmpty()) {
                    Text(
                        if (editing) "完成" else "编辑",
                        style = DvType.Caption,
                        color = p.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(99.dp))
                            .clickableNoRipple {
                                editing = !editing
                                dragId = null
                                dragOffset = 0f
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }
        }

        if (resolved.isEmpty()) {
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 72.dp, bottom = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("这个源还没有媒体库", style = DvType.Caption, color = p.faint)
                }
            }
        } else {
            itemsIndexed(visible, key = { _, item -> item.library.id }) { index, item ->
                val dragging = dragId == item.library.id
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = DvSpace.Gutter)
                        .padding(bottom = RowGap)
                        .zIndex(if (dragging) 1f else 0f)
                        .offset {
                            IntOffset(0, if (dragging) dragOffset.roundToInt() else 0)
                        },
                ) {
                    LibraryRow(
                        item = item,
                        countText = countOf(item),
                        editing = editing,
                        dragging = dragging,
                        onOpen = { onOpenCategory(item.library.id, item.title) },
                        onRename = { renameId = item.library.id },
                        onToggleHidden = {
                            prefs.setHidden(sourceId, allLibs, item.library.id, true)
                        },
                        dragHandle = {
                            Modifier.pointerInput(item.library.id, visible) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        dragId = item.library.id
                                        dragOffset = 0f
                                    },
                                    onDrag = { change, amount ->
                                        change.consume()
                                        dragOffset += amount.y
                                    },
                                    onDragEnd = {
                                        val from = visible.indexOfFirst {
                                            it.library.id == item.library.id
                                        }
                                        if (from >= 0) {
                                            val delta = (dragOffset / stepPx).roundToInt()
                                            val to = (from + delta).coerceIn(0, visible.lastIndex)
                                            if (to != from) {
                                                prefs.move(
                                                    sourceId,
                                                    allLibs,
                                                    visible[from].library.id,
                                                    visible[to].library.id,
                                                )
                                            }
                                        }
                                        dragId = null
                                        dragOffset = 0f
                                    },
                                    onDragCancel = {
                                        dragId = null
                                        dragOffset = 0f
                                    },
                                )
                            }
                        },
                    )
                }
            }

            if (hidden.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = DvSpace.Gutter)
                            .padding(top = 14.dp, bottom = 8.dp)
                            .then(
                                if (editing) {
                                    Modifier
                                } else {
                                    Modifier.clickableNoRipple { showHidden = !showHidden }
                                },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("已隐藏", style = DvType.CardTitle, color = p.muted)
                        Spacer(Modifier.weight(1f))
                        Text("${hidden.size} 个", style = DvType.Micro, color = p.faint)
                        if (!editing) {
                            DvGlyph(
                                glyph = if (showHidden) DvGlyph.ChevronDown else DvGlyph.ChevronRight,
                                tint = p.faint,
                                sizeDp = 12,
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }
                if (editing || showHidden) {
                    items(hidden, key = { "hidden-${it.library.id}" }) { item ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = DvSpace.Gutter)
                                .padding(bottom = RowGap)
                                .then(if (editing) Modifier else Modifier),
                        ) {
                            LibraryRow(
                                item = item,
                                countText = countOf(item),
                                editing = editing,
                                dragging = false,
                                dimmed = !editing,
                                onOpen = { onOpenCategory(item.library.id, item.title) },
                                onRename = { renameId = item.library.id },
                                onToggleHidden = {
                                    prefs.setHidden(sourceId, allLibs, item.library.id, false)
                                },
                                dragHandle = { Modifier },
                            )
                        }
                    }
                }
            }

            if (editing) {
                item {
                    Text(
                        "恢复默认顺序与名称",
                        style = DvType.Caption,
                        color = p.muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickableNoRipple { resetConfirm = true }
                            .padding(vertical = 20.dp),
                    )
                }
            }
        }
    }

    renameId?.let { id ->
        val item = resolved.firstOrNull { it.library.id == id } ?: return@let
        val alias = prefs.entries(sourceId).firstOrNull { it.id == id }?.alias.orEmpty()
        RenameLibraryDialog(
            initial = alias,
            original = cleanTitle(item.library.title),
            onDismiss = { renameId = null },
            onConfirm = { name ->
                prefs.rename(sourceId, allLibs, id, name)
                renameId = null
            },
            onRestore = {
                prefs.rename(sourceId, allLibs, id, "")
                renameId = null
            },
        )
    }

    if (resetConfirm) {
        AlertDialog(
            onDismissRequest = { resetConfirm = false },
            containerColor = p.surface,
            title = { Text("恢复默认？", style = DvType.SectionTitle, color = p.text) },
            text = {
                Column {
                    DialogFullscreen()
                    Text(
                        "顺序、显示名都会回到服务器原名，隐藏的媒体库也会重新显示。",
                        style = DvType.Caption,
                        color = p.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    resetConfirm = false
                    editing = false
                    prefs.reset(sourceId)
                }) { Text("恢复默认", color = p.accent) }
            },
            dismissButton = {
                TextButton(onClick = { resetConfirm = false }) {
                    Text("取消", color = p.muted)
                }
            },
        )
    }
}

/**
 * 一行库：浏览态整行可点；编辑态左侧拖柄、名称可点改名、右侧眼睛切换隐藏。
 */
@Composable
private fun LibraryRow(
    item: HomeLibraryItem,
    countText: String,
    editing: Boolean,
    dragging: Boolean,
    dimmed: Boolean = false,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onToggleHidden: () -> Unit,
    dragHandle: @Composable () -> Modifier,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(shape)
            .background(if (dragging) p.surfaceAlt else p.surface)
            .border(
                1.dp,
                if (dragging) p.accent.copy(alpha = 0.45f) else p.divider,
                shape,
            )
            .then(
                if (editing) Modifier else Modifier.clickableNoRipple(onOpen),
            )
            .padding(start = if (editing) 4.dp else 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (editing) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .then(dragHandle()),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    repeat(3) {
                        Box(
                            Modifier
                                .width(13.dp)
                                .height(1.5.dp)
                                .clip(RoundedCornerShape(1.dp))
                                .background(p.faint),
                        )
                    }
                }
            }
        }

        LibraryThumb(item, dimmed)
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 11.dp)
                .then(
                    if (editing) {
                        Modifier.clickableNoRipple(onRename)
                    } else {
                        Modifier
                    },
                ),
        ) {
            Text(
                item.title,
                style = DvType.Body,
                fontWeight = FontWeight.SemiBold,
                color = if (dimmed) p.muted else p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (dimmed) "已隐藏" else countText,
                style = DvType.Micro,
                color = p.faint,
                modifier = Modifier.padding(top = 2.dp),
            )
        }

        if (editing) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickableNoRipple(onToggleHidden),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(
                    glyph = if (item.hidden) DvGlyph.EyeOff else DvGlyph.Eye,
                    tint = if (item.hidden) p.faint else p.accent,
                    sizeDp = 18,
                )
            }
        } else {
            DvGlyph(
                glyph = DvGlyph.ChevronRight,
                tint = p.faint,
                sizeDp = 13,
                modifier = Modifier.padding(end = 6.dp),
            )
        }
    }
}

@Composable
private fun LibraryThumb(item: HomeLibraryItem, dimmed: Boolean) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .width(64.dp)
            .height(32.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(p.surfaceAlt),
        contentAlignment = Alignment.Center,
    ) {
        val poster = item.library.posterPath
        if (!poster.isNullOrBlank()) {
            RemoteImage(poster, Modifier.fillMaxSize())
        } else {
            Box(
                Modifier.fillMaxSize().background(
                    Brush.linearGradient(
                        listOf(p.accent.copy(alpha = 0.22f), p.surfaceAlt),
                    ),
                ),
            )
            Text(
                item.title.take(1),
                style = DvType.Caption,
                color = p.text.copy(alpha = if (dimmed) 0.5f else 0.9f),
            )
        }
    }
}

/**
 * 重命名：只改本机显示名，留空 / 恢复原名就回到服务器名字。
 */
@Composable
private fun RenameLibraryDialog(
    initial: String,
    original: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onRestore: () -> Unit,
) {
    val p = DvTheme.palette
    var text by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = p.surface,
        title = { Text("重命名媒体库", style = DvType.SectionTitle, color = p.text) },
        text = {
            Column {
                DialogFullscreen()
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(HomeLibraryConfig.MAX_ALIAS) },
                    singleLine = true,
                    label = { Text("显示名称", style = DvType.Micro, color = p.faint) },
                    placeholder = { Text(original, style = DvType.Caption, color = p.faint) },
                    textStyle = DvType.Caption.copy(color = p.text),
                    shape = RoundedCornerShape(9.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "只改这台设备上的显示名，不影响服务器。",
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) { Text("保存", color = p.accent) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onRestore) { Text("恢复原名", color = p.muted) }
                TextButton(onClick = onDismiss) { Text("取消", color = p.muted) }
            }
        },
    )
}
