package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.core.MediaItem
import com.dvplayer.data.HomeCard
import com.dvplayer.design.DvColors
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvTheme

/**
 * 竖版海报卡（收藏 / 搜索结果）：2:3 图 + 单行标题，焦点环 2dp 主色。
 * 宽度由调用方的 modifier 控制（网格里给 fillMaxWidth）；路由落点由
 * 调用方决定（手机侧同卡也是 onClick 给外部路由）。
 * [focusRequester] 给「收键盘后落第一张卡」这类初始焦点用。
 */
@Composable
fun TvPosterCard(
    item: MediaItem,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: androidx.compose.ui.focus.FocusRequester? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(10.dp)
    Column(modifier.tvFocusScale(focused)) {
        Box(
            Modifier
                .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .onFocusChanged { focused = it.isFocused }
                .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
                .tvFocusRing(focused, shape),
        ) {
            TvImage(
                path = item.posterPath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = 224,
            )
            SourceBadge(item.sourceId, Modifier.align(Alignment.TopStart).padding(5.dp))
        }
        Spacer(Modifier.height(6.dp))
        Text(
            item.title,
            color = palette.subtle,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 一行横滑卡片（首页 / 发现共用）：标题行 + 卡片行。
 * 卡片 OK 的落点由调用方路由（首页续播行进播放、其余落详情）。
 *
 * 跨行焦点导航由调用方注入（[cardFocusRequesters] + [onVerticalNav]）：
 * UP/DOWN 显式落上 / 下一行的同列卡，行内左右键交给默认焦点搜索、行端停住。
 */
@Composable
fun TvCardRow(
    title: String,
    badgeSourceId: String? = null,
    cards: List<HomeCard>,
    emptyText: String,
    onOpenItem: (HomeCard) -> Unit,
    /** 与 [cards] 对齐的逐卡焦点请求器（跨行导航用）。 */
    cardFocusRequesters: List<FocusRequester> = emptyList(),
    /** 本行 LazyRow 的列表状态（跨行导航先滚到目标列再取焦点）。 */
    listState: LazyListState? = null,
    /** UP/DOWN 跨行回调：(卡下标, 是否向下)，返回是否已接管；null = 不做显式跨行。 */
    onVerticalNav: ((Int, Boolean) -> Boolean)? = null,
    /** 卡拿到焦点时回报卡片、下标与请求器：首页记住最后焦点，返回时按它还原。 */
    onCardFocused: ((HomeCard, Int, FocusRequester?) -> Unit)? = null,
) {
    val rowState = listState ?: rememberLazyListState()
    val palette = DvTheme.palette
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (badgeSourceId != null) {
                Spacer(Modifier.width(8.dp))
                SourceBadge(badgeSourceId)
            }
        }
        if (cards.isEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(text = emptyText, color = palette.faint, fontSize = 13.sp)
        } else {
            // 标题到卡片的观感间距保持 10dp：LazyRow 的 contentPadding 纵向 8dp
            // 占去 8dp，这里收窄到 2dp 补齐。
            Spacer(Modifier.height(2.dp))
            // contentPadding 给焦点放大留溢出位：LazyRow 会裁掉视口外的绘制，
            // 边缘卡聚焦放大（统一 1.06 档）后探出视口，焦点环和圆角会被切
            // （同详情页演职人员行口径）。每侧增量实数核算：续播卡宽 160dp、
            // 海报卡宽 96dp，横向每侧 4.8dp / 2.9dp；纵向最高卡（含副标题
            // ≈167dp）每侧 5.0dp；8dp 溢出位全覆盖。行间距观感由调用方收窄
            // 行间隔距保持（见 TvHome）。
            LazyRow(
                state = rowState,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                itemsIndexed(cards, key = { _, card -> card.itemId }) { index, card ->
                    TvRowCard(
                        card,
                        onOpenItem = { onOpenItem(card) },
                        focusRequester = cardFocusRequesters.getOrNull(index),
                        cardIndex = index,
                        cardCount = cards.size,
                        onVerticalNav = onVerticalNav,
                        onFocused = {
                            onCardFocused?.invoke(card, index, cardFocusRequesters.getOrNull(index))
                        },
                    )
                }
            }
        }
    }
}

/**
 * 聚合卡：竖版海报 + 源徽标 + 标题；续播卡（[HomeCard.remainingSeconds] > 0）
 * 换成 16:9 宽卡并带进度条 / 剩余时间角标（从 TvHome 移来，首页 / 发现共用）。
 */
@Composable
fun TvRowCard(
    card: HomeCard,
    onOpenItem: (HomeCard) -> Unit,
    /** 跨行导航用焦点请求器（调用方持有）。 */
    focusRequester: FocusRequester? = null,
    /** 本卡在行内的下标（行端左右键停住用）。 */
    cardIndex: Int = 0,
    /** 行内卡片总数。 */
    cardCount: Int = 1,
    /** UP/DOWN 跨行回调：(卡下标, 是否向下)，返回是否已接管；null = 行跨交给默认焦点搜索。 */
    onVerticalNav: ((Int, Boolean) -> Boolean)? = null,
    /** 卡拿到焦点时回调：首页记住最后焦点，返回时按它还原。 */
    onFocused: (() -> Unit)? = null,
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val resume = card.remainingSeconds > 0
    // 已看口径同库列表 / 详情页选集卡：isWatched 为 true 或进度 ≥ 0.995。
    val watched = card.isWatched == true || card.progress >= EpisodeWatchedThreshold
    val width = if (resume) 160.dp else 96.dp
    val height = if (resume) 90.dp else 144.dp
    val shape = RoundedCornerShape(if (resume) 10.dp else 12.dp)
    Column(
        Modifier
            // 定宽：标题再长也在卡宽内省略，不把整行撑开。
            .width(width)
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused?.invoke()
            }
            .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.action != android.view.KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                when (key.keyCode) {
                    // UP/DOWN 显式跨行：落上 / 下一行的同列卡。LazyRow 嵌套下
                    // 几何焦点搜索对行跨解析不可靠（状态依赖地在行内横向误落），
                    // 行跨不交给它；无相邻行（回调返回 false）或调用方没注入回调
                    // 时放行进默认搜索（UP 回轮播、行末 DOWN 停住）。
                    android.view.KeyEvent.KEYCODE_DPAD_UP ->
                        onVerticalNav?.invoke(cardIndex, false) ?: false
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN ->
                        onVerticalNav?.invoke(cardIndex, true) ?: false
                    // 行端左右键停住原地：不让几何搜索绕到行另一端或误跳邻卡；
                    // 行中放行进默认搜索正常横移。
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> cardIndex == 0
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> cardIndex >= cardCount - 1
                    else -> false
                }
            }
            // 焦点态放大 + 动画（放大为主、环保留）：只改绘制不占布局。
            .tvFocusScale(focused)
            // OK 的落点由调用方路由（续播行 → 播放页，其余 → 详情页）。
            .clickable(interactionSource = interactionSource, indication = null) {
                onOpenItem(card)
            },
    ) {
        Box(Modifier.size(width, height).tvFocusRing(focused, shape)) {
            TvImage(
                path = card.posterPath,
                modifier = Modifier.fillMaxSize(),
                shape = shape,
                widthPx = if (resume) 320 else 192,
            )
            SourceBadge(card.sourceId, Modifier.align(Alignment.TopStart).padding(6.dp))
            if (watched) {
                // 「已看」角标：绿勾 + 「已看」，与库列表 / 详情页选集卡同形态
                // （深色半透明底 + 固定亮绿，两主题下都够亮）。
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    DvGlyph(DvGlyph.Check, tint = DvColors.Success, sizeDp = 10)
                    Text(
                        "已看",
                        color = DvColors.Success,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            // 进度条收进 thumbnail 内部底边：圆头细条、左右各内缩 8dp、
            // 底边离下沿 4dp，轨道与填充都按圆角裁切。原先贴底边整幅绘制
            // 且不裁切：方角端头探出图片圆角压在边框上，聚焦时又与 2dp
            // 焦点环重叠；收进后焦点 / 非焦点两态都不碰边框。
            if (resume && card.progress > 0.0) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 8.dp, end = 8.dp, bottom = 4.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(percent = 50))
                        .background(Color.Black.copy(alpha = 0.5f)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(card.progress.coerceIn(0.0, 1.0).toFloat())
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(palette.accent),
                    )
                }
            }
            // 剩余时间角标：压在进度条上方右下角，续播卡专属；进度条内缩后
            // 上移 2dp（bottom 7→9），与条顶留 2dp 间距。
            if (resume && card.remainingSeconds > 0) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 6.dp, bottom = 9.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        remainingLabel(card.remainingSeconds),
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            card.title,
            color = palette.subtle,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (resume && !card.subtitle.isNullOrBlank()) {
            Text(
                card.subtitle.orEmpty(),
                color = palette.faint,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 剩余时间的短写法：不到 1 小时按分钟报，超过按「小时+分」。 */
fun remainingLabel(seconds: Long): String = when {
    seconds < 60 -> "剩 1 分钟"
    seconds < 3600 -> "剩 ${seconds / 60} 分钟"
    else -> "剩 ${seconds / 3600} 小时 ${seconds % 3600 / 60} 分"
}
