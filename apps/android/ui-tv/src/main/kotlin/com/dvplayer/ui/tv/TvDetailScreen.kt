package com.dvplayer.ui.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.dvplayer.core.MediaDetail
import com.dvplayer.design.DvTheme
import com.dvplayer.data.runCatchingNoCancellation

/**
 * TV 详情页：整屏剧照铺底 + 左海报右文字 + 播放按钮。
 *
 * 路由约定（docs/M2-ANDROID.md §10）：首页只有「继续观看」行直接进播放，
 * 其余媒体（最近添加卡片、Hero 轮播）都先落这里。取数照手机侧同一条
 * [com.dvplayer.data.DvRepository.detail] 管线；播放按钮把 playItemId
 * （剧集里是续播的那一集）交给播放页，续播点由播放页自己取。
 */
@Composable
fun TvDetailScreen(itemId: String, onPlay: (String) -> Unit) {
    val repo = LocalDvRepo.current
    val palette = DvTheme.palette
    var detail by remember(itemId) { mutableStateOf<MediaDetail?>(null) }
    var loading by remember(itemId) { mutableStateOf(true) }
    var failed by remember(itemId) { mutableStateOf(false) }
    LaunchedEffect(itemId) {
        loading = true
        failed = false
        runCatchingNoCancellation { repo.detail(itemId) }
            .onSuccess {
                detail = it
                loading = false
            }
            .onFailure {
                failed = true
                loading = false
            }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(palette.background),
    ) {
        val d = detail
        when {
            d == null && loading -> {
                CenterHint("正在连接媒体源…", palette.muted)
            }
            d == null -> {
                CenterHint("详情加载失败", palette.muted, hint = "按 BACK 返回")
            }
            else -> {
                TvImage(
                    path = d.backdropPath ?: d.posterPath,
                    modifier = Modifier.fillMaxSize(),
                    shape = RectangleShape,
                    widthPx = 1280,
                )
                // 底部压暗：亮剧照上白字也读得清（同首页 Hero 的渐变思路）。
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f)),
                            ),
                        ),
                )
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 44.dp, vertical = 30.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row {
                        // 左海报：竖版完整露出（桌面端横幅同款约定，不裁切）。
                        TvImage(
                            path = d.posterPath ?: d.backdropPath,
                            modifier = Modifier
                                .width(168.dp)
                                .height(252.dp),
                            shape = RoundedCornerShape(12.dp),
                            widthPx = 480,
                        )
                        Spacer(Modifier.width(30.dp))
                        DetailInfo(Modifier.weight(1f), d, onPlay = onPlay)
                    }
                }
            }
        }
    }
}

@Composable
private fun CenterHint(text: String, color: Color, hint: String? = null) {
    val palette = DvTheme.palette
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text, color = color, fontSize = 14.sp)
        if (hint != null) {
            Spacer(Modifier.height(6.dp))
            Text(hint, color = palette.faint, fontSize = 12.sp)
        }
    }
}

@Composable
private fun DetailInfo(modifier: Modifier, d: MediaDetail, onPlay: (String) -> Unit) {
    val palette = DvTheme.palette
    val playFocus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    // 数据一到焦点就落播放按钮：TV 上少按一次键，BACK 仍是唯一退路。
    LaunchedEffect(d.id) { playFocus.requestFocus() }
    Column(modifier) {
        Text(
            kindLabel(d.kind),
            color = palette.accent,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            d.title,
            color = Color.White,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // 比较前 trim：服务端 originalTitle 常带尾空格，不 trim 会摆一行重复标题。
        val original = d.originalTitle?.takeIf { it.isNotBlank() && it.trim() != d.title.trim() }
        if (original != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                original,
                color = Color.White.copy(alpha = 0.75f),
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val meta = detailMeta(d)
        if (meta.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                meta,
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 13.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        val overview = d.overview?.takeIf { it.isNotBlank() }
        if (overview != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                overview,
                color = Color.White.copy(alpha = 0.85f),
                fontSize = 13.5.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.height(22.dp))
        // 播放按钮走顶栏同款玻璃胶囊语言；焦点态 2dp 主色环 + 提亮填充。
        Box(
            Modifier
                .focusRequester(playFocus)
                .onFocusChanged { focused = it.isFocused }
                .clickable(interactionSource = interactionSource, indication = null) {
                    android.util.Log.i("DvTvPlayback", "detail onPlay=${d.playItemId ?: d.id}")
                    onPlay(d.playItemId ?: d.id)
                }
                .background(if (focused) palette.glassPill else palette.glass, shape)
                .tvFocusRing(focused, shape)
                .padding(horizontal = 30.dp, vertical = 11.dp),
        ) {
            Text("播放", color = palette.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** 元信息一行：评分 · 年份 · 时长 · 分辨率 · HDR · 季集 · 状态，缺哪项跳哪项。 */
private fun detailMeta(d: MediaDetail): String = listOfNotNull(
    d.rating?.takeIf { it > 0 }?.let { "★ ${"%.1f".format(it)}" },
    d.releaseDate?.take(4)?.takeIf { it.isNotBlank() },
    d.runtimeSeconds?.takeIf { it > 0 }?.let(::runtimeLabel),
    d.resolution?.takeIf { it.isNotBlank() },
    d.colorRange?.takeIf { it.isNotBlank() },
    d.seasonCount?.takeIf { it > 0 }?.let { "$it 季" },
    d.episodeCount?.takeIf { it > 0 }?.let { "$it 集" },
    d.status?.takeIf { it.isNotBlank() },
).joinToString(" · ")

private fun runtimeLabel(seconds: Long): String = when {
    seconds < 3600 -> "${seconds / 60} 分钟"
    else -> buildString {
        append(seconds / 3600).append(" 小时")
        val minutes = (seconds % 3600) / 60
        if (minutes > 0) append(" ").append(minutes).append(" 分")
    }
}

/** kind 是核心保留字符串（Models.kt），新类型不炸：兜底原样展示。 */
private fun kindLabel(kind: String): String = when (kind) {
    "movie" -> "电影"
    "series", "season", "episode" -> "剧集"
    "video" -> "视频"
    else -> kind
}
