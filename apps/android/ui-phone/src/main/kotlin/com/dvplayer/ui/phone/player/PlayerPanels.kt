package com.dvplayer.ui.phone.player

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dvplayer.design.DvColors
import com.dvplayer.design.DvGlassSurface
import com.dvplayer.design.DvOnImage
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.core.SubtitleStyle
import com.dvplayer.design.dvSafeTopPadding
import com.dvplayer.ui.phone.danmaku.DanmakuAss
import com.dvplayer.ui.phone.ui.imeBringIntoView
import com.kyant.backdrop.Backdrop

enum class PlayerPanel { None, Audio, Subtitle, Episodes, Chapters, Ratio, Info, Markers, Danmaku, SubtitleStyle }

private val divider = DvColors.PanelDivider
private val text = DvColors.Text
private val subtle = DvColors.Subtle
private val muted = DvColors.Muted

// 播放页的弹出层都压在视频上，所以底色是「深色雾」而不是实心色：玻璃取景
// 把底下的画面模糊后透上来，雾负责压暗到能看清白字。
// 雾底走 OnImagePanelBg 令牌档（DvOnImage.Panel，#141419 @96%）：比旧值
// （95% / 97% 两档私有 hex）统一收成一档，肉眼无差，来源只剩一处。
// 小面板（齿轮 / 比例 / 音轨列表）也要压得住画面：之前只压到 65%，
// 菜单文字和视频里的高光、人物脸部叠在一起（用户反馈「太透」）。现在留
// 5% 透光，只够看出底下是画面，不再影响读字。
private val solidFog = Color(0xF21C1C20)

/**
 * 播放页弹出层的底：和 [DvGlassSurface] 同一块玻璃，只是把播放页固定的几档
 * 颜色（深雾 / 浅边）收进来，调用处只传形状。
 */
@Composable
private fun PlayerGlass(
    backdrop: Backdrop?,
    shape: Shape,
    modifier: Modifier = Modifier,
    /** 不透明面板（跳过片头片尾这类要「清楚、不糊」的设置页）。 */
    solid: Boolean = false,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
) {
    DvGlassSurface(
        backdrop = backdrop,
        shape = shape,
        modifier = modifier,
        fog = if (solid) solidFog else DvOnImage.Panel,
        edge = Color.White.copy(alpha = 0.22f),
        fallback = DvOnImage.Panel,
        content = content,
    )
}

/**
 * 音轨 / 字幕 / 选集面板。
 *
 * 横屏：右侧一枚竖向面板，宽 ≤ 38% 屏宽、高 ≤ 76% 屏高，视频主体在左边照常
 * 可见；竖屏：底部 sheet，高 ≤ 2/3 屏高。两种都不加全屏遮罩——遮罩会把整幅
 * 画面压黑，横屏时尤其明显（用户实测「把播放窗口遮挡完」）。列表太长时面板
 * 内部滚动，面板本身永远不铺满。
 *
 * 竖屏 sheet 从 46% 加到 2/3：选集从横排卡片条改成竖排列表后要装得下
 * 足够多的集（用户反馈「选集列表太小了，选集都不方便」）；
 * 音轨 / 字幕列表本来就短，面板跟着内容收，不受影响。
 */
@Composable
fun PlayerBottomSheet(
    panel: PlayerPanel,
    model: PlayerUiModel,
    /** 录了视频 + 控制层的取景层；null 时退回半透明底色。 */
    backdrop: Backdrop?,
    wide: Boolean = false,
    onDismiss: () -> Unit,
    onPickAudio: (Int) -> Unit,
    onPickSubtitle: (Int) -> Unit,
    onPickEpisode: (Int) -> Unit,
    /** 章节快照：章节面板的内容（行高亮按 [positionMs] 算）。 */
    chapters: List<PlayerChapter> = emptyList(),
    /** 当前播放位置（毫秒）。 */
    positionMs: Long = 0,
    onPickChapter: (Int) -> Unit = {},
    /** 字幕外观：字幕面板右上角「样式」进入，改完立即生效。 */
    subtitleStyle: SubtitleStyle = SubtitleStyle(),
    onSubtitleStyleChange: ((SubtitleStyle) -> Unit)? = null,
    onResetSubtitleStyle: (() -> Unit)? = null,
    onOpenSubtitleStyle: (() -> Unit)? = null,
) {
    if (panel == PlayerPanel.None || panel == PlayerPanel.Info || panel == PlayerPanel.Ratio) return

    // 点面板外的画面收起。这是一层透明层，不压暗。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
    ) {
        // 面板里有输入框（弹幕手动搜索等）：键盘弹出时整层让出输入法高度，
        // 底部锚定的面板抬到键盘上沿；键盘没弹时是空操作。
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentAlignment = if (wide) Alignment.CenterEnd else Alignment.BottomCenter,
        ) {
            val shape = if (wide) RoundedCornerShape(DvRadius.Panel) else RoundedCornerShape(topStart = DvRadius.Panel, topEnd = DvRadius.Panel)
            val hostHeight = maxHeight
            // 面板本体的高度上限：横屏右侧竖面板 76%，竖屏底部 sheet 2/3。
            val panelMax = if (wide) hostHeight * 0.76f else hostHeight * 0.66f
            // 标题栏 + 底部留白：列表可用的高度要扣掉这两块，否则最后一行会被
            // 面板下边缘切掉半截（看着像「列表没滚动」）。
            val header = 46.dp
            val footer = 12.dp
            val listMax = panelMax - header - footer
            val outer = if (wide) {
                Modifier
                    .padding(end = 12.dp)
                    .widthIn(max = maxWidth * 0.38f)
                    .heightIn(max = panelMax)
            } else {
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = panelMax)
            }
            PlayerGlass(
                backdrop = backdrop,
                shape = shape,
                modifier = outer
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            ) {
                Column(
                    modifier = if (wide) {
                        Modifier.fillMaxWidth()
                    } else {
                        Modifier.fillMaxWidth().navigationBarsPadding()
                    },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = when (panel) {
                                PlayerPanel.Audio -> "音轨"
                                PlayerPanel.Subtitle -> "字幕"
                                PlayerPanel.SubtitleStyle -> "字幕样式"
                                PlayerPanel.Chapters -> "章节"
                                else -> "选集"
                            },
                            color = text,
                            fontSize = DvType.Body.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (panel == PlayerPanel.Episodes) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "共 ${model.episodes.size} 集",
                                color = muted,
                                fontSize = DvType.Micro.fontSize,
                            )
                        }
                        if (panel == PlayerPanel.Chapters) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "共 ${chapters.size} 章",
                                color = muted,
                                fontSize = DvType.Micro.fontSize,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (panel == PlayerPanel.Subtitle && onOpenSubtitleStyle != null) {
                            Text(
                                text = "样式",
                                color = DvTheme.palette.accentInk,
                                fontSize = DvType.Caption.fontSize,
                                modifier = Modifier
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = onOpenSubtitleStyle,
                                    )
                                    .padding(end = 14.dp),
                            )
                        }
                        Text(
                            text = "关闭",
                            color = muted,
                            fontSize = DvType.Caption.fontSize,
                            modifier = Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onDismiss,
                            ),
                        )
                    }

                    when (panel) {
                        PlayerPanel.Audio -> TrackList(model.audios, onPickAudio, listMax)
                        PlayerPanel.Subtitle -> TrackList(model.subtitles, onPickSubtitle, listMax)
                        PlayerPanel.SubtitleStyle -> SubtitleStyleEditor(
                            style = subtitleStyle,
                            onStyleChange = { onSubtitleStyleChange?.invoke(it) },
                            onReset = onResetSubtitleStyle,
                            modifier = Modifier
                                .heightIn(max = listMax)
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 16.dp),
                        )
                        PlayerPanel.Episodes -> if (model.episodes.isEmpty()) {
                            Text(
                                text = "这部片没有分集",
                                color = muted,
                                fontSize = DvType.Caption.fontSize,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        } else {
                            // 竖排列表：一行一集 + 播放记录（见 [EpisodeRecordList]）。
                            EpisodeRecordList(
                                episodes = model.episodes,
                                onPickEpisode = onPickEpisode,
                                maxHeight = listMax,
                            )
                        }
                        PlayerPanel.Chapters -> if (chapters.isEmpty()) {
                            Text(
                                text = "这部片没有章节",
                                color = muted,
                                fontSize = DvType.Caption.fontSize,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        } else {
                            // 竖排列表：一行一章（起点时间 + 标题），正在播的高亮。
                            ChapterRecordList(
                                chapters = chapters,
                                positionMs = positionMs,
                                onPickChapter = onPickChapter,
                                maxHeight = listMax,
                            )
                        }
                        else -> Unit
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
    }
}

/**
 * 章节面板的竖排列表：一行一章（起点时间 + 标题），正在播的章强调色框高亮。
 *
 * 和选集列表（[EpisodeRecordList]）同一套版式约定：章数少时面板跟着内容收，
 * 章数多才走 LazyColumn；打开时滚到正在播的章（前面留一章）。
 */
@Composable
fun ChapterRecordList(
    chapters: List<PlayerChapter>,
    positionMs: Long,
    onPickChapter: (Int) -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Dp,
) {
    val currentIndex = ChapterRules.currentIndex(chapters, positionMs)
    // 当前章上面留一行：打开面板就能看到前一章和它。
    val firstVisible = ((currentIndex ?: 0) - 1).coerceAtLeast(0)
    val listModifier = modifier
        .fillMaxWidth()
        .heightIn(max = maxHeight)
    if (chapters.size <= EAGER_ROW_LIMIT) {
        Column(
            modifier = listModifier.verticalScroll(rememberScrollState()),
        ) {
            chapters.forEachIndexed { index, chapter ->
                ChapterRecordRow(
                    chapter = chapter,
                    current = index == currentIndex,
                    onClick = { onPickChapter(index) },
                )
            }
        }
    } else {
        val state = rememberLazyListState(initialFirstVisibleItemIndex = firstVisible)
        LazyColumn(
            state = state,
            modifier = listModifier,
        ) {
            itemsIndexed(chapters) { index, chapter ->
                ChapterRecordRow(
                    chapter = chapter,
                    current = index == currentIndex,
                    onClick = { onPickChapter(index) },
                )
            }
        }
    }
}

/** 章节列表的一行：起点时间（定宽）+ 章节标题；正在播的章强调色框高亮。 */
@Composable
private fun ChapterRecordRow(
    chapter: PlayerChapter,
    current: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            // 正在播的章：主色淡底衬 + 主色时间，不画描边框（纯文字行上边框太硬）。
            .background(
                if (current) DvTheme.palette.accent.copy(alpha = 0.14f) else Color.Transparent,
            )
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = formatTime(chapter.startMs),
            color = if (current) DvTheme.palette.accentInk else muted,
            fontSize = DvType.Micro.fontSize,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.width(46.dp),
        )
        Text(
            text = ChapterRules.displayTitle(chapter),
            color = if (current) Color.White else text,
            fontSize = DvType.Caption.fontSize,
            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 画面比例：锚在齿轮菜单旁的小面板。
 *
 * 只占右上角一小块，选完立刻收起。
 */
@Composable
fun PlayerRatioMenu(
    current: PlayerAspect,
    onPick: (PlayerAspect) -> Unit,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
) {
    PlayerGlass(
        backdrop = backdrop,
        shape = RoundedCornerShape(DvRadius.Poster),
        modifier = modifier.width(172.dp),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            PlayerAspect.entries.forEach { aspect ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onPick(aspect) },
                        )
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(aspect.label, color = text, fontSize = DvType.Caption.fontSize)
                        Text(aspect.hint, color = muted, fontSize = DvType.Micro.fontSize, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (aspect == current) {
                        // 面板勾 6.5dp 按 computed.json 线宽口径反解：旧线宽
                        // 1.05dp（0.075×盒）→ s=0.5 → (inkH+2)×s=6.5dp；统一旧三处
                        // 盒直绘 5.81/6.64/5.81 的不一致。盒不变。
                        DvIcon(DvIcon.Check, tint = DvTheme.palette.accentInk, sizeDp = 14, visualDp = 6.5f)
                    }
                }
            }
        }
    }
}

/**
 * 弹幕面板：本集开关 / 源 / 搜索 / 导入 / 显示设置 / 关键词。
 *
 * 顶部的开关只控制这一次播放，不写设置页总开关；显示设置与设置页共用同一份
 * [DanmakuSettings]，播放中只重排、不重新联网（换源 / 换简繁除外）。搜索是
 * 手动的，结果按「片名 × 集」列出，点一条就把那一集的弹幕换上来。
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun PlayerDanmakuMenu(
    settings: com.dvplayer.core.DanmakuSettings,
    itemEnabled: Boolean,
    available: Boolean,
    status: String?,
    searching: Boolean,
    searchResults: List<com.dvplayer.ui.phone.danmaku.DanmakuSearchResult>,
    searchError: String?,
    /** 播放页自带的匹配信息，搜索框默认填它。 */
    searchTitle: String?,
    searchEpisode: Int?,
    onToggle: (Boolean) -> Unit,
    onChange: (com.dvplayer.core.DanmakuSettings) -> Unit,
    onSearch: (String, Int?, Int?) -> Unit,
    onPickResult: (com.dvplayer.ui.phone.danmaku.DanmakuSearchResult) -> Unit,
    onImport: () -> Unit,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
) {
    var sourceOpen by remember { mutableStateOf(false) }
    var showDisplay by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var title by remember { mutableStateOf(searchTitle.orEmpty()) }
    var episode by remember { mutableStateOf(searchEpisode?.toString().orEmpty()) }
    var year by remember { mutableStateOf("") }
    var keyword by remember { mutableStateOf("") }
    val sourceName = settings.sources.firstOrNull { it.url == settings.activeSourceUrl }?.name
        ?: "弹弹play"

    PlayerGlass(
        backdrop = backdrop,
        shape = RoundedCornerShape(DvRadius.Poster),
        modifier = modifier.width(300.dp),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = 480.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("弹幕", color = text, fontSize = DvType.Body.fontSize, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = if (!available) "当前模式不支持弹幕" else "$sourceName · 按「剧名 + 集号」匹配",
                        color = muted,
                        fontSize = DvType.Micro.fontSize,
                    )
                }
                Switch(
                    checked = itemEnabled && available,
                    onCheckedChange = onToggle,
                    enabled = available,
                )
            }
            if (status != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = status,
                    color = muted,
                    fontSize = DvType.Micro.fontSize,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!available) return@Column

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelAction("导入") { onImport() }
            }

            SectionDivider()
            Row(
                modifier = Modifier.fillMaxWidth().clickableNoRipple { sourceOpen = true },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("弹幕源", color = text, fontSize = DvType.Caption.fontSize)
                Spacer(Modifier.weight(1f))
                Text(sourceName, color = muted, fontSize = DvType.Micro.fontSize)
                Spacer(Modifier.width(5.dp))
                Text("›", color = faintText, style = DvType.Caption)
                Box {
                    androidx.compose.material3.DropdownMenu(
                        expanded = sourceOpen,
                        onDismissRequest = { sourceOpen = false },
                    ) {
                        settings.sources.forEach { source ->
                            androidx.compose.material3.DropdownMenuItem(
                                text = {
                                    Text(
                                        source.name,
                                        fontSize = DvType.Caption.fontSize,
                                        color = if (source.url == settings.activeSourceUrl) {
                                            DvTheme.palette.accentInk
                                        } else {
                                            DvTheme.palette.text
                                        },
                                    )
                                },
                                onClick = {
                                    sourceOpen = false
                                    onChange(settings.copy(sourceUrl = source.url))
                                },
                            )
                        }
                    }
                }
            }
            Text(
                "自定义源在设置页「弹幕」里添加。",
                color = faintText,
                style = DvType.Micro,
            )

            SectionDivider()
            Row(
                modifier = Modifier.fillMaxWidth().clickableNoRipple { showSearch = !showSearch },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("手动搜索", color = text, fontSize = DvType.Caption.fontSize)
                Spacer(Modifier.weight(1f))
                Text(if (showSearch) "收起" else "展开", color = faintText, fontSize = DvType.Micro.fontSize)
            }
            if (showSearch) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PanelField(
                        value = title,
                        placeholder = "片名",
                        onValueChange = { title = it.take(80) },
                        modifier = Modifier.weight(1f),
                    )
                    PanelField(
                        value = episode,
                        placeholder = "集",
                        onValueChange = { episode = it.filter(Char::isDigit).take(5) },
                        modifier = Modifier.width(44.dp),
                    )
                    PanelField(
                        value = year,
                        placeholder = "年",
                        onValueChange = { year = it.filter(Char::isDigit).take(4) },
                        modifier = Modifier.width(48.dp),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (searching) "搜索中…" else "在弹弹play 里搜片名",
                        color = faintText,
                        fontSize = DvType.Micro.fontSize,
                        modifier = Modifier.weight(1f),
                    )
                    PanelAction(if (searching) "…" else "搜索") {
                        if (!searching && title.isNotBlank()) {
                            onSearch(
                                title.trim(),
                                episode.toIntOrNull()?.takeIf { it > 0 },
                                year.toIntOrNull()?.takeIf { it in 1900..2100 },
                            )
                        }
                    }
                }
                searchError?.let {
                    Text(it, color = muted, fontSize = DvType.Micro.fontSize)
                }
                if (searchResults.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 132.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(top = 4.dp),
                    ) {
                        searchResults.forEach { result ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickableNoRipple {
                                        showSearch = false
                                        onPickResult(result)
                                    }
                                    .padding(vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        result.animeTitle +
                                            (result.year?.let { " · $it" } ?: ""),
                                        color = text,
                                        fontSize = DvType.Caption.fontSize,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (result.episodeTitle.isNotBlank()) {
                                        Text(
                                            result.episodeTitle,
                                            color = muted,
                                            fontSize = DvType.Micro.fontSize,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SectionDivider()
            Row(
                modifier = Modifier.fillMaxWidth().clickableNoRipple { showDisplay = !showDisplay },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("显示设置", color = text, fontSize = DvType.Caption.fontSize)
                Spacer(Modifier.weight(1f))
                Text(if (showDisplay) "收起" else "展开", color = faintText, fontSize = DvType.Micro.fontSize)
            }
            if (showDisplay) {
                Spacer(Modifier.height(6.dp))
                DanmakuSettingsEditor(
                    settings = settings,
                    onChange = onChange,
                    onResetAll = { onChange(settings.resetDisplay()) },
                )

                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("过滤关键词", color = text, fontSize = DvType.Caption.fontSize)
                    Spacer(Modifier.weight(1f))
                    Text("${settings.blockKeywords.size} 个", color = faintText, fontSize = DvType.Micro.fontSize)
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PanelField(
                        value = keyword,
                        placeholder = "要屏蔽的词",
                        onValueChange = { keyword = it.take(30) },
                        modifier = Modifier.weight(1f),
                    )
                    PanelAction("添加") {
                        if (keyword.isNotBlank()) {
                            onChange(settings.addingKeyword(keyword))
                            keyword = ""
                        }
                    }
                }
                if (settings.blockKeywords.isNotEmpty()) {
                    androidx.compose.foundation.layout.FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        settings.blockKeywords.forEach { word ->
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(DvRadius.Badge))
                                    .background(Color.White.copy(alpha = 0.06f))
                                    .clickableNoRipple {
                                        onChange(
                                            settings.copy(
                                                blockKeywords = settings.blockKeywords - word,
                                            ),
                                        )
                                    }
                                    .padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(word, color = muted, fontSize = DvType.Micro.fontSize)
                                Spacer(Modifier.width(4.dp))
                                Text("×", color = faintText, fontSize = DvType.Micro.fontSize)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 面板里的小按钮：浅底胶囊，和滑杆 / 预设同一套观感。 */
@Composable
private fun PanelAction(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = DvTheme.palette.accentInk,
        fontSize = DvType.Micro.fontSize,
        modifier = Modifier
            .clip(RoundedCornerShape(DvRadius.Badge))
            .background(Color.White.copy(alpha = 0.07f))
            .clickableNoRipple(onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    )
}

@Composable
private fun PanelField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(DvRadius.Badge))
            .background(Color.White.copy(alpha = 0.05f))
            .border(0.5.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(DvRadius.Badge))
            .padding(horizontal = 7.dp, vertical = 5.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(placeholder, color = muted, fontSize = DvType.Micro.fontSize)
        }
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(
                color = text,
                fontSize = DvType.Micro.fontSize,
            ),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(DvTheme.palette.accentInk),
            modifier = Modifier.fillMaxWidth().imeBringIntoView(),
        )
    }
}

@Composable
private fun SectionDivider() {
    Spacer(Modifier.height(9.dp))
    Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0x1FFFFFFF)))
    Spacer(Modifier.height(9.dp))
}

private val faintText = Color(0x8AFFFFFF)

/** 列表区：高度跟着条数走，超过 [maxHeight] 才在内部滚动。 */
@Composable
private fun TrackList(tracks: List<PlayerTrack>, onPick: (Int) -> Unit, maxHeight: Dp) {
    // 用 Column 而不是 LazyColumn：后者会把剩余高度全部占掉，单条音轨也撑成满屏。
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .verticalScroll(rememberScrollState()),
    ) {
        tracks.forEachIndexed { index, track ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { onPick(index) },
                    )
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(track.title, color = text, fontSize = DvType.CardTitle.fontSize)
                    // 第二行说明：有详情字段才画，没有就不占位。
                    if (track.detail.isNotBlank()) {
                        Text(track.detail, color = muted, fontSize = DvType.Micro.fontSize)
                    }
                }
                if (track.selected) {
                    // 面板勾 6.5dp 按 computed.json 线宽口径反解（旧线宽 1.05dp →
                    // s=0.5 → (inkH+2)×s），统一旧三处盒直绘 5.81/6.64/5.81 的不一致。盒不变。
                    DvIcon(DvIcon.Check, tint = DvTheme.palette.accentInk, sizeDp = 16, visualDp = 6.5f)
                }
            }
        }
    }
}

/** 齿轮菜单：内核 / 媒体信息 / 比例 / 选集 / 片头片尾 / 定时关闭。 */
@Composable
fun PlayerSettingsMenu(
    model: PlayerUiModel,
    onDismiss: () -> Unit,
    onToggleEngine: () -> Unit,
    onInfo: () -> Unit,
    onEpisodes: () -> Unit,
    onRatio: () -> Unit,
    onSleep: () -> Unit,
    backdrop: Backdrop?,
    modifier: Modifier = Modifier,
    /** 弹幕入口；为 null 时不显示（演示 / 预览）。 */
    onDanmaku: (() -> Unit)? = null,
    /** 弹幕当前是否开着。 */
    danmakuEnabled: Boolean = false,
    /** 当前是否可用（预览可关）。 */
    danmakuAvailable: Boolean = true,
    /** 当前画面比例，显示在菜单里。 */
    ratioLabel: String = "适应",
    /** 定时关闭剩余秒数；0 表示关。 */
    sleepLeftSeconds: Int = 0,
    /** 本剧片头 / 片尾标记；有标记时菜单里显示时间，方便确认。 */
    marker: SkipMarker = SkipMarker(),
    onMarkers: (() -> Unit)? = null,
) {
    PlayerGlass(
        backdrop = backdrop,
        shape = RoundedCornerShape(DvRadius.Poster),
        modifier = modifier.width(184.dp),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) {
            MenuRow(
                label = "播放内核",
                value = model.chips.firstOrNull { it.accent }?.text ?: "mpv",
                onClick = onToggleEngine,
            )
            HorizontalDivider()
            MenuRow("媒体信息", null, onInfo)
            MenuRow("画面比例", ratioLabel, onRatio)
            if (onDanmaku != null) {
                MenuRow(
                    "弹幕",
                    when {
                        !danmakuAvailable -> "不可用"
                        danmakuEnabled -> "开"
                        else -> "关"
                    },
                    onDanmaku,
                )
            }
            // 电影没有分集，不摆这一项（和底部的选集按钮一致）。
            if (model.episodes.isNotEmpty()) {
                MenuRow("选集", "${model.episodes.size} 集", onEpisodes)
            }
            if (onMarkers != null) {
                MenuRow(
                    "片头片尾",
                    when {
                        marker.introEndMs != null && marker.outroStartMs != null -> "已标记"
                        marker.introEndMs != null -> "仅片头"
                        marker.outroStartMs != null -> "仅片尾"
                        else -> null
                    },
                    onMarkers,
                )
            }
            MenuRow(
                "定时关闭",
                when {
                    sleepLeftSeconds <= 0 -> "关"
                    sleepLeftSeconds >= 60 -> "${(sleepLeftSeconds + 59) / 60} 分钟"
                    else -> "${sleepLeftSeconds} 秒"
                },
                onSleep,
            )
        }
    }
}

@Composable
private fun MenuRow(label: String, value: String?, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = text, fontSize = DvType.Caption.fontSize)
        Spacer(Modifier.weight(1f))
        if (value != null) {
            Text(value, color = muted, fontSize = DvType.Micro.fontSize, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun HorizontalDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .height(1.dp)
            .background(Color(0x1FFFFFFF)),
    )
}

/**
 * 媒体信息：横屏从右侧滑出的抽屉，竖屏是底部抽屉。
 *
 * 里面也有音轨 / 字幕可选，所以不是整页。横屏宽度按屏宽收（≤ 38%），高度吃满
 * 可视区；内容超出就内部滚动，抽屉本身不铺满画面。
 * 控制层（顶栏 / 进度条）在抽屉打开时由 PlayerScreen 收起来，免得再叠一层重影。
 */
@Composable
fun PlayerInfoPanel(
    model: PlayerUiModel,
    onDismiss: () -> Unit,
    onPickAudio: (Int) -> Unit,
    onPickSubtitle: (Int) -> Unit,
    backdrop: Backdrop?,
    wide: Boolean = false,
) {
    BoxWithConstraints {
        val drawerWidth = if (wide) minOf(maxWidth * 0.38f, 400.dp) else maxWidth
        val drawerMax = if (wide) maxHeight else maxHeight * 0.76f
        PlayerGlass(
            backdrop = backdrop,
            shape = if (wide) {
                RoundedCornerShape(topStart = DvRadius.Panel, bottomStart = DvRadius.Panel)
            } else {
                RoundedCornerShape(topStart = DvRadius.Panel, topEnd = DvRadius.Panel)
            },
            modifier = Modifier
                .width(drawerWidth)
                // 横屏贴满高度，像个从右侧拉出来的抽屉；竖屏是底部 sheet，按内容收。
                .then(if (wide) Modifier.fillMaxHeight() else Modifier.heightIn(max = drawerMax))
                // 抽屉本身是不透点击的：点它的空白处不能穿透到外面的关闭层。
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "媒体信息",
                        color = text,
                        fontSize = DvType.Body.fontSize,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "关闭",
                        color = muted,
                        fontSize = DvType.Caption.fontSize,
                        modifier = Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss,
                        ),
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = drawerMax - 46.dp - 12.dp)
                        .verticalScroll(rememberScrollState())
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(horizontal = 18.dp),
                ) {
                    // 一眼能看到的三个关键值，省得在「视频」里逐行找。
                    val summary = listOf(
                        model.video.resolution,
                        model.video.codec,
                        model.video.colorRange,
                    ).filter { it.isNotBlank() }.joinToString(" · ")
                    if (summary.isNotEmpty()) {
                        Text(
                            text = summary,
                            color = subtle,
                            fontSize = DvType.Caption.fontSize,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    InfoSection("视频") {
                        InfoRow("编码", model.video.codec)
                        InfoRow("分辨率", model.video.resolution)
                        InfoRow("动态范围", model.video.colorRange)
                        InfoRow("帧率", model.video.frameRate)
                        InfoRow("码率", model.video.bitRate)
                        InfoRow("位深", model.video.bitDepth)
                        InfoRow("内核", model.video.engine)
                    }

                    InfoSection("音轨") {
                        if (model.audios.isEmpty()) {
                            InfoEmpty("源未提供音轨信息")
                        } else {
                            model.audios.forEachIndexed { index, track ->
                                PickRow(track, onClick = { onPickAudio(index) })
                            }
                        }
                    }

                    InfoSection("字幕") {
                        if (model.subtitles.isEmpty()) {
                            InfoEmpty("源未提供字幕")
                        } else {
                            model.subtitles.forEachIndexed { index, track ->
                                PickRow(track, onClick = { onPickSubtitle(index) })
                            }
                        }
                    }

                    InfoSection("源") {
                        InfoRow("名称", "${model.source.name}（${model.source.kind}）")
                        InfoRow("直连", if (model.source.direct) "是" else "否（走服务器转码）")
                        InfoRow(
                            "请求头",
                            if (model.source.headers == 0) "无" else "${model.source.headers} 条",
                        )
                        model.source.resumeAtMs?.let { InfoRow("续播点", formatTime(it)) }
                    }

                    model.video.warning?.let { warning ->
                        Text(
                            text = warning,
                            color = DvTheme.palette.accentInk,
                            fontSize = DvType.Micro.fontSize,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp)
                                .background(
                                    DvTheme.palette.accent.copy(alpha = 0.10f),
                                    RoundedCornerShape(DvRadius.Control),
                                )
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }

                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

/** 分组：一行小标题 + 一条分隔线，比整块深色底更像系统信息页。 */
@Composable
private fun InfoSection(
    title: String,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = title,
            color = muted,
            fontSize = DvType.Micro.fontSize,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(divider.copy(alpha = 0.55f)),
        )
    }
    Spacer(Modifier.height(4.dp))
    Column(content = content)
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            text = label,
            color = muted,
            fontSize = DvType.Caption.fontSize,
            modifier = Modifier.width(80.dp),
        )
        Text(
            text = value,
            color = text,
            fontSize = DvType.Caption.fontSize,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun InfoEmpty(text: String) {
    Text(
        text = text,
        color = muted,
        fontSize = DvType.Caption.fontSize,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    )
}

@Composable
private fun PickRow(track: PlayerTrack, onClick: () -> Unit) {
    val accent = DvTheme.palette.accent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(if (track.selected) accent.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            )
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                color = if (track.selected) DvTheme.palette.accentInk else text,
                fontSize = DvType.Caption.fontSize,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (track.detail.isNotBlank()) {
                Text(
                    text = track.detail,
                    color = muted,
                    fontSize = DvType.Micro.fontSize,
                )
            }
        }
        if (track.selected) {
            // 面板勾 6.5dp 按 computed.json 线宽口径反解（旧线宽 1.05dp →
            // s=0.5 → (inkH+2)×s），统一旧三处盒直绘 5.81/6.64/5.81 的不一致。盒不变。
            DvIcon(DvIcon.Check, tint = DvTheme.palette.accentInk, sizeDp = 14, visualDp = 6.5f)
        }
    }
}

/**
 * 片头片尾：不透明设置面板（参考主流播放器：实心深灰、开关 + 分段、区间文字）。
 *
 * 时间是「当前播放位置」，所以这一屏要在暂停或刚播到位置时打开。设完立刻生效：
 * 片头是下次起播落在片头里才跳（本集不跳，免得刚标记就跳走）。
 */
@Composable
fun PlayerMarkersPanel(
    marker: SkipMarker,
    positionMs: Long,
    durationMs: Long,
    onDismiss: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onToggleAutoOutro: (Boolean) -> Unit,
    onMarkIntro: (Long) -> Unit,
    onClearIntro: () -> Unit,
    onMarkOutro: (Long) -> Unit,
    onClearOutro: () -> Unit,
    onClearAll: () -> Unit,
    backdrop: Backdrop?,
    wide: Boolean = false,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            ),
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = if (wide) Alignment.CenterEnd else Alignment.BottomCenter,
        ) {
            val shape = if (wide) {
                RoundedCornerShape(DvRadius.Panel)
            } else {
                RoundedCornerShape(topStart = DvRadius.Panel, topEnd = DvRadius.Panel)
            }
            val panelMax = if (wide) maxHeight * 0.9f else maxHeight * 0.66f
            val outer = if (wide) {
                Modifier
                    .padding(end = 16.dp)
                    .widthIn(max = maxWidth * 0.34f)
                    .heightIn(max = panelMax)
            } else {
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = panelMax)
            }
            PlayerGlass(
                backdrop = backdrop,
                shape = shape,
                modifier = outer
                    .border(1.dp, Color.White.copy(alpha = 0.08f), shape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                solid = true,
            ) {
                Column(
                    modifier = if (wide) {
                        Modifier.fillMaxWidth()
                    } else {
                        Modifier.fillMaxWidth().navigationBarsPadding()
                    },
                ) {
                    // 标题 + 总开关（关掉后标记保留，但片头片尾都不再处理）。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "跳过片头/片尾",
                            color = text,
                            fontSize = DvType.Body.fontSize,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.weight(1f))
                        MarkerSwitch(marker.enabled, onToggle)
                    }
                    // 片尾处理方式：按钮 / 自动。片头始终自动跳（桌面端规则）。
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "片尾",
                            color = muted,
                            fontSize = DvType.Caption.fontSize,
                        )
                        Spacer(Modifier.width(10.dp))
                        MarkerSegments(
                            auto = marker.autoOutro,
                            onToggle = onToggleAutoOutro,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = panelMax - 96.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Spacer(Modifier.height(10.dp))
                        PanelDivider()
                        MarkerSection(
                            title = "片头",
                            range = marker.introEndMs?.let { "00:00 - ${formatTime(it)}" },
                            action = "把当前位置设为片头结束",
                            onSet = { onMarkIntro(positionMs) },
                            onClear = onClearIntro.takeIf { marker.introEndMs != null },
                        )
                        PanelDivider()
                        MarkerSection(
                            title = "片尾",
                            range = marker.outroStartMs?.let {
                                val end = if (durationMs > 0) formatTime(durationMs) else "--:--"
                                "${formatTime(it)} - $end"
                            },
                            action = "把当前位置设为片尾开始",
                            onSet = { onMarkOutro(positionMs) },
                            onClear = onClearOutro.takeIf { marker.outroStartMs != null },
                        )
                        if (!marker.isEmpty) {
                            PanelDivider()
                            Text(
                                text = "清除本剧全部标记",
                                color = DvTheme.palette.danger,
                                fontSize = DvType.Caption.fontSize,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickableNoRipple(onClearAll)
                                    .padding(horizontal = 18.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 面板里的一条细分隔线。 */
@Composable
private fun PanelDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp)
            .height(1.dp)
            .background(divider),
    )
}

/** 开关：轨道 + 白色圆钮，和设置页的 [DvToggle] 同一套观感，尺寸按面板放大。 */
@Composable
private fun MarkerSwitch(on: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Box(
        modifier = Modifier
            .width(44.dp)
            .height(26.dp)
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(if (on) p.accent else Color.White.copy(alpha = 0.16f))
            .clickableNoRipple { onChange(!on) },
    ) {
        Box(
            Modifier
                .align(if (on) Alignment.CenterEnd else Alignment.CenterStart)
                .padding(3.dp)
                .size(20.dp)
                .clip(RoundedCornerShape(DvRadius.Capsule))
                .background(Color.White),
        )
    }
}

/** 分段选择：跳过按钮 / 自动跳过。和参考播放器一样，选中项是浅色胶囊。 */
@Composable
private fun MarkerSegments(
    auto: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(Color.White.copy(alpha = 0.07f))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SegmentButton("跳过按钮", selected = !auto, modifier = Modifier.weight(1f)) { onToggle(false) }
        SegmentButton("自动跳过", selected = auto, modifier = Modifier.weight(1f)) { onToggle(true) }
    }
}

@Composable
private fun SegmentButton(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(DvRadius.Capsule))
            .background(if (selected) Color.White.copy(alpha = 0.16f) else Color.Transparent)
            .clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) text else muted,
            fontSize = DvType.Caption.fontSize,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
        )
    }
}

/**
 * 一段标记：标题 + 区间 + 整行「设为…」按钮；已标记时标题行右侧多一个「清除」。
 */
@Composable
private fun MarkerSection(
    title: String,
    range: String?,
    action: String,
    onSet: () -> Unit,
    onClear: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                color = text,
                fontSize = DvType.Body.fontSize,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.weight(1f))
            // 「设为…」是次要动作，收成标题行里的小胶囊，放在「清除」左边。
            Text(
                text = action,
                color = DvTheme.palette.accentInk,
                fontSize = DvType.Caption.fontSize,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .clip(RoundedCornerShape(DvRadius.Capsule))
                    .background(Color.White.copy(alpha = 0.08f))
                    .clickableNoRipple(onSet)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            )
            if (onClear != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = "清除",
                    color = muted,
                    fontSize = DvType.Caption.fontSize,
                    modifier = Modifier
                        .clip(RoundedCornerShape(DvRadius.Badge))
                        .clickableNoRipple(onClear)
                        .padding(horizontal = 6.dp, vertical = 3.dp),
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = range ?: "未标记",
            color = if (range != null) subtle else muted,
            fontSize = DvType.Caption.fontSize,
        )
    }
}

/** 加载 / 错误覆盖层（静态版先给结构，接内核后由状态驱动）。 */
@Composable
fun PlayerLoadingOverlay(text: String) {
    PlayerBufferingOverlay(visible = true, text = text, dim = true)
}
