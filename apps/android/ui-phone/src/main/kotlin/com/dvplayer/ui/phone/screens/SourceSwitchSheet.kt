package com.dvplayer.ui.phone.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.design.pressScale
import com.dvplayer.data.SourceState
import com.dvplayer.data.sourceBrandColor
import com.dvplayer.data.sourceState
import com.dvplayer.data.sourceSubtitle
import com.dvplayer.design.SourceIcon
import kotlinx.coroutines.launch

/**
 * 源首页左上角「源名 ▾」点开的切换面板：列出所有媒体源，点一个直接换到那个源的
 * 首页，不用先退回媒体库列表再点进去。
 *
 * 外观照 [AddSourceSheet]：同一套蒙层、把手、弹簧入场和下拉收起；每一行照
 * 媒体库列表里的源卡片（图标 + 状态点 + 名字 + 地址），只是去掉菜单按钮、
 * 当前源打勾。没连上的源点了会先重连（和列表里一样），连上再切。
 */
@Composable
fun SourceSwitchSheet(
    configs: List<SourceConfig>,
    connections: Map<String, SourceConnection>,
    currentId: String,
    busy: (String) -> Boolean,
    onPick: (SourceConfig, Boolean) -> Unit,
    /** 回媒体库列表（源首页顶部的返回键挪到了这里）。 */
    onBackToLibrary: () -> Unit,
    onAddSource: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = DvTheme.palette
    val scope = rememberCoroutineScope()
    // 0 = 完全收起，1 = 完全展开。拖动时直接改这个值，面板位置和蒙层透明度都跟着走。
    val progress = remember { Animatable(0f) }
    var sheetHeight by remember { mutableIntStateOf(0) }
    var closing by remember { mutableStateOf(false) }

    fun dismiss(pick: SourceConfig? = null) {
        if (closing) return
        closing = true
        scope.launch {
            progress.animateTo(0f, tween(230, easing = FastOutLinearInEasing))
            if (pick != null) onPick(pick, connections[pick.id]?.ok == true) else onDismiss()
        }
    }

    BackHandler { dismiss() }
    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMedium),
        )
    }

    Box(Modifier.fillMaxSize()) {
        // 蒙层：跟面板一起淡入淡出，点它收起。
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Color.Black.copy(alpha = (if (p.isDark) 0.60f else 0.34f) * progress.value),
                )
                .clickableNoRipple { dismiss() },
        )

        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            val hostWidth = maxWidth
            val maxSheetHeight = maxHeight * 0.78f
            val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
            val surfaceTop = if (p.isDark) Color(0xFF171C26) else Color.White

            Column(
                modifier = Modifier
                    .widthIn(max = if (hostWidth < 600.dp) hostWidth else 620.dp)
                    .fillMaxWidth()
                    .heightIn(max = maxSheetHeight)
                    .onSizeChanged { sheetHeight = it.height }
                    .graphicsLayer {
                        translationY = (1f - progress.value) * size.height
                    }
                    .clip(shape)
                    .drawBehind {
                        drawRect(Brush.verticalGradient(listOf(surfaceTop, p.surface)))
                        // 顶边 1dp 高光：中间亮、两头淡，和卡片、tab 胶囊一个语言。
                        drawRect(
                            brush = Brush.horizontalGradient(
                                listOf(
                                    Color.Transparent,
                                    Color.White.copy(alpha = if (p.isDark) 0.16f else 0.85f),
                                    Color.Transparent,
                                ),
                            ),
                            size = Size(size.width, 1.dp.toPx()),
                        )
                    }
                    .navigationBarsPadding(),
            ) {
                // 拖动把手：只有这一小块吃竖直拖动，里面的列表照常滚动。
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 9.dp, bottom = 7.dp)
                        .pointerInput(sheetHeight) {
                            if (sheetHeight <= 0) return@pointerInput
                            detectVerticalDragGestures(
                                onDragStart = { scope.launch { progress.stop() } },
                                onVerticalDrag = { change, drag ->
                                    change.consume()
                                    val next = (progress.value - drag / sheetHeight).coerceIn(0f, 1f)
                                    scope.launch { progress.snapTo(next) }
                                },
                                onDragEnd = {
                                    if (progress.value < 0.88f) dismiss() else {
                                        scope.launch {
                                            progress.animateTo(
                                                1f,
                                                spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMedium),
                                            )
                                        }
                                    }
                                },
                                onDragCancel = {
                                    scope.launch { progress.animateTo(1f, spring(stiffness = Spring.StiffnessMedium)) }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(width = 38.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(p.faint.copy(alpha = 0.45f)),
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 10.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("媒体库", style = DvType.SectionTitle, color = p.text)
                        Text(
                            "${configs.size} 个源 · 点一下切换",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        "关闭",
                        style = DvType.Micro,
                        color = p.muted,
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .clickableNoRipple { dismiss() }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }

                // repo.configs 是用户拖出来的扁平顺序（repository 不再统一排序，
                // 媒体库列表的自定义排序依赖它）；面板没有排序控件，
                // 照 #34 之前 repository 排序的口径按名称显示。
                val orderedConfigs = remember(configs) { configs.sortedBy { it.name } }

                LazyColumn(
                    modifier = Modifier
                        // fill = false：源少时面板跟着收，不留一大块空白。
                        .weight(1f, fill = false)
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 14.dp),
                ) {
                    // 「返回媒体库列表」：源首页顶部不再放返回键，入口挪到这里。
                    // 照一行的样子做，左侧是媒体库网格图标，右侧箭头。
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(
                                    if (p.isDark) Color.White.copy(alpha = 0.06f)
                                    else Color.Black.copy(alpha = 0.045f),
                                )
                                .clickableNoRipple {
                                    closing = true
                                    scope.launch {
                                        progress.animateTo(0f, tween(230, easing = FastOutLinearInEasing))
                                        onBackToLibrary()
                                    }
                                }
                                .padding(horizontal = 14.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(
                                        if (p.isDark) Color.White.copy(alpha = 0.10f)
                                        else Color.Black.copy(alpha = 0.06f),
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                DvGlyph(
                                    glyph = DvGlyph.Grid,
                                    tint = p.accentInk,
                                    sizeDp = 15,
                                )
                            }
                            Text(
                                "返回媒体库列表",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = p.text,
                                modifier = Modifier.padding(start = 12.dp),
                            )
                            Spacer(Modifier.weight(1f))
                            DvGlyph(
                                glyph = DvGlyph.ChevronRight,
                                tint = p.muted,
                                sizeDp = 13,
                            )
                        }
                    }

                    items(orderedConfigs, key = { it.id }) { config ->
                        val conn = connections[config.id]
                        val state = sourceState(conn, busy(config.id))
                        val current = config.id == currentId
                        SwitchRow(
                            config = config,
                            state = state,
                            current = current,
                            onClick = {
                                if (current) dismiss() else dismiss(pick = config)
                            },
                        )
                    }

                    if (configs.isEmpty()) {
                        item {
                            Text(
                                "还没有媒体源",
                                style = DvType.Caption,
                                color = p.muted,
                                modifier = Modifier.padding(vertical = 18.dp),
                            )
                        }
                    }

                    item {
                        Text(
                            "＋ 添加",
                            style = DvType.Micro,
                            color = p.accentInk,
                            modifier = Modifier
                                .clip(RoundedCornerShape(9.dp))
                                .clickableNoRipple {
                                    // 先收面板再开添加抽屉，两个全屏层别叠在一起。
                                    closing = true
                                    scope.launch {
                                        progress.animateTo(0f, tween(230, easing = FastOutLinearInEasing))
                                        onAddSource()
                                    }
                                }
                                .padding(vertical = 8.dp, horizontal = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

/** 面板里的一行：和媒体库列表的源卡片同一套底、图标、状态点；当前源右侧打勾。 */
@Composable
private fun SwitchRow(
    config: SourceConfig,
    state: SourceState,
    current: Boolean,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    val tint = sourceBrandColor(config.kind, p.accent)
    val shape = RoundedCornerShape(20.dp)
    val interaction = remember { MutableInteractionSource() }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sourceCardSurface(tint, shape)
            .pressScale(interaction, pressed = 0.98f)
            .clickableNoRipple(interaction, onClick)
            .padding(start = 12.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            SourceIcon(config.kind, 36.dp)
            StateDot(
                state = state,
                size = 10.dp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 2.dp, y = 2.dp),
                ring = if (p.isDark) Color(0xFF0B0F16) else Color.White,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                config.name,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = p.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    append(sourceSubtitle(config.kind, config.base, config.paths))
                    when (state) {
                        SourceState.Connected -> Unit
                        SourceState.Connecting -> append(" · 连接中…")
                        SourceState.Failed -> append(" · 连接失败，点一下重试")
                        SourceState.Idle -> append(" · 未连接")
                    }
                },
                fontSize = 10.sp,
                color = if (state == SourceState.Failed) p.danger else p.faint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        if (current) {
            DvGlyph(
                glyph = DvGlyph.Check,
                tint = p.accentInk,
                sizeDp = 16,
            )
        }
    }
}
