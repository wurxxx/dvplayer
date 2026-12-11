package com.dvplayer.ui.phone.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.discover.DiscoverItem
import com.dvplayer.data.discover.DiscoverKind
import com.dvplayer.data.discover.DiscoverSection
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.ui.phone.ui.DiscoverImage
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.EmptyHint
import com.dvplayer.ui.phone.ui.PrimaryButton
import com.dvplayer.ui.phone.ui.RoundIconButton
import com.dvplayer.ui.phone.ui.SoftButton
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.dvplayer.data.runCatchingNoCancellation

/** 发现：豆瓣 / TMDB 热门，按栏目分栏；命中媒体源进资源详情，没命中进外部资料页。 */
@Composable
fun DiscoverScreen(
    prefs: DiscoverPrefs,
    store: DiscoverStore,
    /** 命中媒体源时走媒体库那条路由，详情页和从媒体库点进去完全一致。 */
    onOpenDetail: (String) -> Unit,
    /** 外部资料页打开时让宿主收掉顶部 inset，大图铺满到状态栏。 */
    onDetailOpenChange: (Boolean) -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 转动只在拉取中显示：热门榜单一天内常常没变化，给个明确的「在干活」反馈。
    val spin by rememberInfiniteTransition(label = "discover-refresh").animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing), RepeatMode.Restart),
        label = "spin",
    )
    var detailItem by remember { mutableStateOf<DiscoverItem?>(null) }
    var searchingId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        scope.launch { store.refresh(prefs, force = false) }
    }

    BackHandler(enabled = detailItem != null) { detailItem = null }

    // 资料页盖住整页时顶栏 inset 要撤掉，和媒体库详情页一样把大图铺到顶。
    LaunchedEffect(detailItem != null) { onDetailOpenChange(detailItem != null) }
    DisposableEffect(Unit) { onDispose { onDetailOpenChange(false) } }

    fun open(item: DiscoverItem) {
        if (searchingId != null) return
        searchingId = item.id
        scope.launch {
            val resolved = runCatchingNoCancellation { store.matchNow(item) }.getOrNull() ?: item
            searchingId = null
            val hit = resolved.matchedItemId
            if (hit != null) {
                onOpenDetail(hit)
            } else {
                detailItem = resolved
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.padding(horizontal = DvSpace.Gutter)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "发现",
                            style = DvType.PageTitle,
                            color = p.text,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        val updated = store.feed.fetchedAt.takeIf { it > 0 }?.let {
                            SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(it))
                        }
                        Text(
                            if (updated != null) "豆瓣 / TMDB 热门 · 更新于 $updated"
                            else "豆瓣 / TMDB 热门 · 点卡片查看媒体源或资料",
                            style = DvType.Micro,
                            color = p.faint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    RoundIconButton(
                        glyph = DvGlyph.Refresh,
                        onClick = {
                            scope.launch {
                                store.refresh(prefs, force = true)
                                val count = store.feed.items.values.sumOf { it.size }
                                Toast.makeText(context, "已刷新，共 $count 条", Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.graphicsLayer { rotationZ = if (store.loading) spin else 0f },
                    )
                }

                Row(
                    modifier = Modifier
                        .padding(top = 14.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DiscoverSection.entries.forEach { s ->
                        DvPill(
                            text = s.label,
                            selected = s == store.section,
                            badge = store.feed.items[s.name]?.size ?: 0,
                            onClick = { store.section = s },
                        )
                    }
                }
            }

            val error = store.feed.tmdbError
            if (!error.isNullOrBlank()) {
                Text(
                    text = error,
                    style = DvType.Micro,
                    color = p.faint,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = DvSpace.Gutter, vertical = 8.dp),
                )
            }

            Spacer(Modifier.height(10.dp))

            val items = store.feed.items[store.section.name].orEmpty()
            when {
                store.loading && items.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Text(
                            "正在加载热门…",
                            style = DvType.Caption,
                            color = p.muted,
                            modifier = Modifier.padding(top = 32.dp),
                        )
                    }
                }
                items.isEmpty() -> {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        EmptyHint(
                            glyph = DvGlyph.Star,
                            title = "暂时没有内容",
                            message = when {
                                !prefs.tmdbConfigured &&
                                    (store.section == DiscoverSection.Bangumi || store.section == DiscoverSection.Upcoming) ->
                                    "这一栏来自 TMDB，去设置 → 发现 填 API Key 后再刷新。"
                                !prefs.tmdbConfigured ->
                                    "豆瓣热门会自动显示；要看 TMDB 的动漫 / 即将上映，去设置里填 API Key。"
                                else -> "点右上角刷新再试一次。"
                            },
                        )
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(com.dvplayer.design.LocalDvWindow.current.gridColumns()),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = DvSpace.Gutter,
                            end = DvSpace.Gutter,
                            bottom = TabReserve,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(items, key = { it.id }) { item ->
                            DiscoverCard(
                                item = item,
                                prefs = prefs,
                                searching = searchingId == item.id,
                                onClick = { open(item) },
                            )
                        }
                        item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(maxLineSpan) }) {
                            Spacer(Modifier.height(10.dp))
                        }
                    }
                }
            }
        }

        val current = detailItem
        if (current != null) {
            DiscoverDetailScreen(
                item = current,
                prefs = prefs,
                store = store,
                onBack = { detailItem = null },
                onOpenResource = { id ->
                    detailItem = null
                    onOpenDetail(id)
                },
            )
        }
    }
}

@Composable
private fun DiscoverCard(
    item: DiscoverItem,
    prefs: DiscoverPrefs,
    searching: Boolean,
    onClick: () -> Unit,
) {
    val p = DvTheme.palette
    val matched = item.matchedItemId != null
    Column(modifier = Modifier.fillMaxWidth().clickableNoRipple(onClick)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(DvSpace.CardRadius)),
        ) {
            DiscoverImage(item = item, prefs = prefs, modifier = Modifier.fillMaxSize())

            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(item.source, style = DvType.Micro, color = Color.White)
            }

            item.rating?.let { rating ->
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color.Black.copy(alpha = 0.6f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text("★ $rating", style = DvType.Micro, color = Color.White)
                }
            }

            if (matched) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(5.dp))
                        .background(Color.Black.copy(alpha = 0.62f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text("在库", style = DvType.Micro, color = Color(0xFF7BE0A0))
                }
            }

            if (searching) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color.Black.copy(alpha = 0.6f))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text("查找媒体源…", style = DvType.Micro, color = Color.White)
                }
            }
        }

        Text(
            item.title,
            style = DvType.Caption,
            color = p.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 5.dp),
        )
        Text(
            listOfNotNull(item.year, if (item.subscribed) "已订阅" else null).joinToString(" · "),
            style = DvType.Micro,
            color = p.faint,
            maxLines = 1,
        )
    }
}

/** 未命中媒体源的条目：豆瓣 / TMDB 资料页，只有订阅，没有播放。 */
@Composable
private fun DiscoverDetailScreen(
    item: DiscoverItem,
    prefs: DiscoverPrefs,
    store: DiscoverStore,
    onBack: () -> Unit,
    onOpenResource: (String) -> Unit,
) {
    val p = DvTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detail by remember(item.id) { mutableStateOf(item) }
    var loadError by remember(item.id) { mutableStateOf<String?>(null) }
    var subscribing by remember { mutableStateOf(false) }

    LaunchedEffect(item.id) {
        scope.launch {
            val (full, err) = store.detail(item, prefs)
            detail = full
            loadError = err
        }
    }

    fun openLink(url: String?) {
        if (url.isNullOrBlank()) return
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure { Toast.makeText(context, "打不开链接", Toast.LENGTH_SHORT).show() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(p.background),
    ) {
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().height(230.dp)) {
                    DiscoverImage(
                        item = detail,
                        prefs = prefs,
                        modifier = Modifier.fillMaxSize(),
                        preferBackdrop = true,
                    )
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(
                                androidx.compose.ui.graphics.Brush.verticalGradient(
                                    0f to Color.Transparent,
                                    0.6f to Color.Transparent,
                                    1f to p.background,
                                ),
                            ),
                    )
                    RoundIconButton(
                        glyph = DvGlyph.Back,
                        onClick = onBack,
                        modifier = Modifier.padding(12.dp),
                        onImage = true,
                    )
                }
            }

            item {
                Column(modifier = Modifier.padding(horizontal = DvSpace.Gutter)) {
                    Text(
                        detail.source + " · " + if (detail.kind == DiscoverKind.Tv) "剧集" else "电影",
                        style = DvType.Micro,
                        color = p.accentInk,
                    )
                    Text(
                        detail.title,
                        style = DvType.PageTitle,
                        color = p.text,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    detail.originalTitle?.takeIf { it.isNotBlank() && it != detail.title }?.let {
                        Text(it, style = DvType.Caption, color = p.muted, modifier = Modifier.padding(top = 2.dp))
                    }
                    val meta = listOfNotNull(
                        detail.year,
                        detail.countries.take(2).joinToString(" / ").ifBlank { null },
                        detail.runtime,
                        detail.episodes,
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(meta, style = DvType.Caption, color = p.muted, modifier = Modifier.padding(top = 6.dp))
                    }
                    if (detail.genres.isNotEmpty()) {
                        Text(
                            detail.genres.take(4).joinToString(" / "),
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    detail.rating?.let { rating ->
                        val votes = detail.voteCount?.let { "（${it} 人）" }.orEmpty()
                        Text(
                            "★ $rating$votes",
                            style = DvType.Body,
                            color = p.accentInk,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }

                    if (!loadError.isNullOrBlank()) {
                        Text(
                            "资料没取全：$loadError",
                            style = DvType.Micro,
                            color = p.faint,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }

                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryButton(
                            text = if (detail.subscribed) "已订阅" else "添加订阅",
                            glyph = if (detail.subscribed) DvGlyph.Check else DvGlyph.Plus,
                            onClick = {
                                if (detail.subscribed || subscribing) return@PrimaryButton
                                subscribing = true
                                scope.launch {
                                    val error = store.subscribe(detail, prefs)
                                    subscribing = false
                                    if (error != null) {
                                        Toast.makeText(context, error, Toast.LENGTH_LONG).show()
                                    } else {
                                        detail = detail.copy(subscribed = true)
                                        Toast.makeText(context, "已推送到 MoviePilot", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                        )
                        detail.matchedItemId?.let { id ->
                            SoftButton(
                                text = "打开媒体详情",
                                glyph = DvGlyph.ChevronRight,
                                onClick = { onOpenResource(id) },
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val sourceLink = detail.link
                        if (!sourceLink.isNullOrBlank()) {
                            SoftButton(text = detail.source, glyph = DvGlyph.Link, onClick = { openLink(sourceLink) })
                        }
                        detail.imdbId?.let { id ->
                            SoftButton(
                                text = "IMDb",
                                glyph = DvGlyph.Link,
                                onClick = { openLink("https://www.imdb.com/title/$id/") },
                            )
                        }
                    }

                    detail.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                        Section("简介") { Text(overview, style = DvType.Caption, color = p.text) }
                    }
                    if (detail.director.isNotEmpty()) {
                        Section("导演") {
                            Text(detail.director.joinToString(" / "), style = DvType.Caption, color = p.text)
                        }
                    }
                    if (detail.actors.isNotEmpty()) {
                        Section("主演") {
                            Text(detail.actors.joinToString(" / "), style = DvType.Caption, color = p.text)
                        }
                    }
                    if (!prefs.pilotConfigured) {
                        Section("订阅说明") {
                            Text(
                                "要订阅到 MoviePilot，去设置 → 发现 里填地址和 API Token。",
                                style = DvType.Micro,
                                color = p.faint,
                            )
                        }
                    }
                    Spacer(Modifier.height(TabReserve))
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val p = DvTheme.palette
    Column(modifier = Modifier.padding(top = 18.dp)) {
        Text(title, style = DvType.SectionTitle, color = p.text)
        Spacer(Modifier.height(6.dp))
        content()
    }
}
