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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.DvSpace
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.DvRepository
import com.dvplayer.ui.phone.data.HomeLibraryConfig
import com.dvplayer.ui.phone.data.HomeLibraryItem
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.ui.phone.data.truncateToGraphemes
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
    repo: DvRepository,
    prefs: HomeLibraryPrefs,
    sourceId: String,
    onBack: () -> Unit,
    onOpenCategory: (String, String) -> Unit,
) {
    val p = DvTheme.palette
    val allLibs = remember(repo.libraries, sourceId) {
        repo.libraryOf(sourceId).filterNot { it.category == "hidden" }
    }
    val resolved = remember(allLibs, prefs.revision) {
        prefs.resolve(sourceId, allLibs, ::cleanTitle)
    }
    val visible = remember(resolved) { resolved.filterNot { it.hidden } }
    val hidden = remember(resolved) { resolved.filter { it.hidden } }

    // 清单 / 编辑态按源寄存在组合外面：进分类页会把本页移出组合，`remember`
    // 的东西全丢；返回时直接复用缓存，滚动位置与「已隐藏」展开态都保住
    //（CategoryState 同一套约定，见 [MyMediaState]）。
    val state = rememberMyMediaState(sourceId)
    var renameId by remember { mutableStateOf<String?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    var dragId by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableStateOf(0f) }
    val stepPx = with(LocalDensity.current) { (RowHeight + RowGap).toPx() }

    LazyColumn(
        // 滚动状态寄存在组合外（state.listState）：进分类页返回不回到顶部。
        state = state.listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = TabReserve),
    ) {
        item {
            ScreenHeader(
                title = "管理我的媒体",
                onBack = onBack,
                subtitle = if (state.editing) "拖动 ≡ 排序 · 点名称改名" else null,
            ) {
                if (resolved.isNotEmpty()) {
                    Text(
                        if (state.editing) "完成" else "编辑",
                        style = DvType.Caption,
                        color = p.accent,
                        modifier = Modifier
                            .clip(RoundedCornerShape(DvRadius.Capsule))
                            .clickableNoRipple {
                                state.editing = !state.editing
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
                        editing = state.editing,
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
                                if (state.editing) {
                                    Modifier
                                } else {
                                    Modifier.clickableNoRipple { state.showHidden = !state.showHidden }
                                },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("已隐藏", style = DvType.CardTitle, color = p.muted)
                        Spacer(Modifier.weight(1f))
                        Text("${hidden.size} 个", style = DvType.Micro, color = p.faint)
                        if (!state.editing) {
                            DvGlyph(
                                glyph = if (state.showHidden) DvGlyph.ChevronDown else DvGlyph.ChevronRight,
                                tint = p.faint,
                                sizeDp = 12,
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }
                if (state.editing || state.showHidden) {
                    items(hidden, key = { "hidden-${it.library.id}" }) { item ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = DvSpace.Gutter)
                                .padding(bottom = RowGap)
                                .then(if (state.editing) Modifier else Modifier),
                        ) {
                            LibraryRow(
                                item = item,
                                editing = state.editing,
                                dragging = false,
                                dimmed = !state.editing,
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

            if (state.editing) {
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
                        "当前源的顺序、显示名都会回到服务器原名，隐藏的媒体库也会重新显示。其他源不受影响。",
                        style = DvType.Caption,
                        color = p.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    resetConfirm = false
                    state.editing = false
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
    editing: Boolean,
    dragging: Boolean,
    dimmed: Boolean = false,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onToggleHidden: () -> Unit,
    dragHandle: @Composable () -> Modifier,
) {
    val p = DvTheme.palette
    val shape = RoundedCornerShape(DvRadius.Poster)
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
                                .clip(RoundedCornerShape(DvRadius.Capsule))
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
            val count = item.library.itemCount
            if (dimmed || (count != null && count >= 0)) {
                Text(
                    if (dimmed) "已隐藏" else "$count 个",
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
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
            .clip(RoundedCornerShape(DvRadius.Badge))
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
                // 字素簇取首字符：emoji 标题取 `take(1)` 会切出半个代理对。
                item.title.truncateToGraphemes(1),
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
                    // 按字素簇截断：`take` 数 UTF-16 码元，会在代理对中间下刀。
                    onValueChange = { text = it.truncateToGraphemes(HomeLibraryConfig.MAX_ALIAS) },
                    singleLine = true,
                    label = { Text("显示名称", style = DvType.Micro, color = p.faint) },
                    placeholder = { Text(original, style = DvType.Caption, color = p.faint) },
                    textStyle = DvType.Caption.copy(color = p.text),
                    shape = RoundedCornerShape(DvRadius.Control),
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

/**
 * 「管理我的媒体」页的界面状态：按源寄存在组合外面。
 *
 * 进分类页会把本页移出组合，`remember` 的东西全丢；照 [CategoryState] 的约定
 * 寄存到这里，返回时滚动位置、「已隐藏」展开态、编辑态都保住。库清单与条目数
 * 本来就在仓库层（[DvRepository.libraryOf] / [DvRepository.counts]），不重复寄存。
 *
 * 开 `internal` 供单测直接构造。
 */
internal class MyMediaState {
    /** 清单滚动状态：跟列表一起寄存，返回不回到顶部。 */
    val listState = LazyListState()
    /** 编辑态（拖动排序 / 改名 / 显隐）。 */
    var editing by mutableStateOf(false)
    /** 「已隐藏」分组是否展开。 */
    var showHidden by mutableStateOf(false)
}

/**
 * 清单页状态缓存：最多留 8 个源（最近使用的优先），淘汰的源下次进入回默认态。
 * 只在主线程组合里读写，无需加锁。
 */
private val myMediaStates = object : LinkedHashMap<String, MyMediaState>(8, 0.75f, true) {
    override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, MyMediaState>,
    ): Boolean = size > MAX_CACHED_MY_MEDIA_STATES
}

private const val MAX_CACHED_MY_MEDIA_STATES = 8

@Composable
private fun rememberMyMediaState(sourceId: String): MyMediaState =
    remember(sourceId) {
        myMediaStates.getOrPut(sourceId) { MyMediaState() }
    }
