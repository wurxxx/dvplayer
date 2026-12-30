package com.dvplayer.ui.phone.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.activity.compose.BackHandler
import android.graphics.Bitmap
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as itemsList
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvOnImage
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToasts
import com.dvplayer.design.DvType
import com.dvplayer.design.LocalDvWindow
import com.dvplayer.design.TabReserve
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.discover.DiscoverApi
import com.dvplayer.data.discover.DiscoverImagePrefer
import com.dvplayer.data.discover.DiscoverItem
import com.dvplayer.data.discover.DiscoverKind
import com.dvplayer.data.discover.DiscoverSection
import com.dvplayer.data.discover.DiscoverTrailers
import com.dvplayer.data.discover.DiscoverTrailersLoadResult
import com.dvplayer.data.discover.DoubanTrailerRow
import com.dvplayer.data.discover.DiscoverStore
import com.dvplayer.ui.phone.ui.BitmapLoader
import com.dvplayer.ui.phone.ui.DiscoverImage
import com.dvplayer.ui.phone.ui.DvPill
import com.dvplayer.ui.phone.ui.EmptyHint
import com.dvplayer.ui.phone.ui.PosterFieldBackdrop
import com.dvplayer.ui.phone.ui.PrimaryButton
import com.dvplayer.ui.phone.ui.RoundIconButton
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
    /** 预告片直链播放：与 IPTV 直播同一套 live_url extras 约定。 */
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit,
) {
    val p = DvTheme.palette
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
                                DvToasts.show("已刷新，共 $count 条")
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
                onPlayLive = onPlayLive,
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
                .clip(RoundedCornerShape(DvRadius.Card)),
        ) {
            DiscoverImage(item = item, prefs = prefs, modifier = Modifier.fillMaxSize())

            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(DvRadius.Badge))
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
                        .clip(RoundedCornerShape(DvRadius.Badge))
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
                        .clip(RoundedCornerShape(DvRadius.Badge))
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
                        .clip(RoundedCornerShape(DvRadius.Capsule))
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

/**
 * 未命中媒体源的条目：豆瓣 / TMDB 资料页，只有订阅，没有播放。
 *
 * 背景与库详情页统一：同一套 PosterFieldBackdrop 预合成场
 * （清晰顶 + 融合带 + dominant wash + 暗底恒白字），取图注入 DiscoverApi；
 * 内容按现态——没有播放钮 / 资源栏，TMDB 徽标 / 订阅 / 外链保留。
 */
@Composable
private fun DiscoverDetailScreen(
    item: DiscoverItem,
    prefs: DiscoverPrefs,
    store: DiscoverStore,
    onBack: () -> Unit,
    onOpenResource: (String) -> Unit,
    onPlayLive: (url: String, title: String, headersJson: String, proxy: String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var detail by remember(item.id) { mutableStateOf(item) }
    var loadError by remember(item.id) { mutableStateOf<String?>(null) }
    var subscribing by remember { mutableStateOf(false) }
    // 预告片区数据：与详情并行加载，豆瓣没有 → TMDB 外链，两边都没有 → 不显示。
    var trailers by remember(item.id) { mutableStateOf<DiscoverTrailersLoadResult?>(null) }

    LaunchedEffect(item.id) {
        // 预告片只认中文标题 + 年份，列表条目里就有，不用等详情回来。
        val trailerTitle = item.title
        val trailerYear = item.year?.toIntOrNull()
        val trailerTmdbId = item.tmdbId
        val trailerKind = if (item.kind == DiscoverKind.Tv) "tv" else "movie"
        trailers = DiscoverTrailers.load(prefs, trailerTitle, trailerYear, trailerTmdbId, trailerKind)
    }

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
        }.onFailure { DvToasts.show("打不开链接") }
    }

    // 外部资料页与库详情页共用同一套背景机制（所有媒体详情统一
    // 背景样式」）：PosterFieldBackdrop 预合成「清晰顶 + 融合带 + dominant
    // color wash」+ 保色相 scrim，主题无关暗底恒白字。唯一差别是图从哪来——
    // 库详情走 core repo，这里注入 DiscoverApi（TMDB / 豆瓣，带代理取数）。
    // 清晰顶海报优先（同库详情手机口径：竖海报高度够覆盖融合带），缺海报退
    // backdrop；无图回暗纯色底。
    val heroKey = detail.poster?.takeIf { it.isNotBlank() } ?: detail.backdrop
    val hasHero = heroKey != null
    val window = LocalDvWindow.current
    val viewHeightPx = with(LocalDensity.current) { window.height.toPx().toInt() }
    // 文案起点同库详情手机：屏高 40%（融合带以上的清晰区里）。
    val panelTop = window.height * InfoTopFraction
    var contentHeight by remember(item.id) { mutableIntStateOf(0) }
    val loader: BitmapLoader = { _, width ->
        // poster → backdrop 显式兜底、与宽度无关：取色调用（64px）在
        // 「只有 backdrop 无 poster」的条目上也能拿到图，wash 不退化暗底。
        DiscoverApi.image(detail, width, prefs, DiscoverImagePrefer.Poster)
            ?: DiscoverApi.image(detail, width, prefs, DiscoverImagePrefer.Backdrop)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            // 与库详情手机同一底色值：有图时整层被 PosterFieldBackdrop 盖住，
            // 无图时露这层深纯色（不跟浅色主题回浅底——文字恒白）。
            .background(Color(0xFF141419)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = window.height)
                    // 量滚动内容高度：预合成背景位图按它出图（同库详情）。
                    .onSizeChanged { contentHeight = it.height },
            ) {
                if (hasHero) {
                    PosterFieldBackdrop(
                        heroKey,
                        Modifier.matchParentSize(),
                        contentHeight = contentHeight,
                        viewHeight = viewHeightPx,
                        loader = loader,
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = panelTop)
                        .padding(horizontal = DvSpace.Gutter),
                ) {
                    Text(
                        detail.source + " · " + if (detail.kind == DiscoverKind.Tv) "剧集" else "电影",
                        style = DvType.Micro,
                        // 徽标压在清晰海报亮区上（正文起点在屏高 40%，融合带
                        // 还没到），Tertiary 0.50 白读不住——升一档 Secondary。
                        color = DvOnImage.Secondary,
                        // 构图对齐库详情手机（CapyPlayer 同片图）：
                        // hero 文案整块居中、标题压清晰区下沿。
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        detail.title,
                        style = DvType.PageTitle,
                        color = DvOnImage.Primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        textAlign = TextAlign.Center,
                    )
                    detail.originalTitle?.takeIf { it.isNotBlank() && it != detail.title }?.let {
                        Text(
                            it,
                            style = DvType.Caption,
                            color = DvOnImage.Secondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 2.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                    val meta = listOfNotNull(
                        detail.year,
                        detail.countries.take(2).joinToString(" / ").ifBlank { null },
                        detail.runtime,
                        detail.episodes,
                    ).joinToString(" · ")
                    if (meta.isNotBlank()) {
                        Text(
                            meta,
                            style = DvType.Caption,
                            color = DvOnImage.Secondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                    if (detail.genres.isNotEmpty()) {
                        Text(
                            detail.genres.take(4).joinToString(" / "),
                            style = DvType.Micro,
                            color = DvOnImage.Tertiary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            textAlign = TextAlign.Center,
                        )
                    }
                    detail.rating?.let { rating ->
                        val votes = detail.voteCount?.let { "（${it} 人）" }.orEmpty()
                        Text(
                            "★ $rating$votes",
                            style = DvType.Body,
                            color = DvOnImage.Primary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            textAlign = TextAlign.Center,
                        )
                    }

                    if (!loadError.isNullOrBlank()) {
                        Text(
                            "资料没取全：$loadError",
                            style = DvType.Micro,
                            color = DvOnImage.Tertiary,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }

                    Spacer(Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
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
                                        DvToasts.show(error, DvToastDuration.LONG_MS)
                                    } else {
                                        detail = detail.copy(subscribed = true)
                                        DvToasts.show("已推送到 MoviePilot")
                                    }
                                }
                            },
                        )
                        detail.matchedItemId?.let { id ->
                            DiscoverGlassPill(
                                text = "打开媒体详情",
                                glyph = DvGlyph.ChevronRight,
                                onClick = { onOpenResource(id) },
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        val sourceLink = detail.link
                        if (!sourceLink.isNullOrBlank()) {
                            DiscoverGlassPill(text = detail.source, glyph = DvGlyph.Link, onClick = { openLink(sourceLink) })
                        }
                        detail.imdbId?.let { id ->
                            DiscoverGlassPill(
                                text = "IMDb",
                                glyph = DvGlyph.Link,
                                onClick = { openLink("https://www.imdb.com/title/$id/") },
                            )
                        }
                    }

                    // 预告片：豆瓣列表横滑卡（点击实时解析 mp4 直链起播）；
                    // 豆瓣没有时回退 YouTube 外链；两边都没有整块不显示。
                    trailers?.let { tr ->
                        if (tr.trailers.isNotEmpty()) {
                            Section("预告片") {
                                LazyRow(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    itemsList(tr.trailers) { row ->
                                        TrailerCard(
                                            row = row,
                                            onPlay = {
                                                scope.launch {
                                                    val url = DiscoverTrailers.resolveUrl(prefs, row.trailerId)
                                                    if (url.isNullOrBlank()) {
                                                        DvToasts.show("预告片链接解析失败，稍后再试")
                                                    } else {
                                                        // 豆瓣 CDN 按请求头分档：不带 Referer 会 418 或
                                                        // 只给 4MiB 截断流，带浏览器 UA + Referer 才给完整文件。
                                                        val headers = """
[{"name":"User-Agent","value":"Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"},{"name":"Referer","value":"https://m.douban.com/"}]
"""
                                                        onPlayLive(url, detail.title + " 预告片", headers, "")
                                                    }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        } else if (tr.youtube.isNotEmpty()) {
                            Section("预告片") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    tr.youtube.take(3).forEach { video ->
                                        DiscoverGlassPill(
                                            text = video.name.ifBlank { "在 YouTube 观看" },
                                            glyph = DvGlyph.Link,
                                            onClick = {
                                                openLink("https://www.youtube.com/watch?v=${video.key}")
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    detail.overview?.takeIf { it.isNotBlank() }?.let { overview ->
                        Section("简介") {
                            Text(
                                overview,
                                style = DvType.Caption,
                                color = DvOnImage.Secondary,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    if (detail.director.isNotEmpty()) {
                        Section("导演") {
                            Text(detail.director.joinToString(" / "), style = DvType.Caption, color = DvOnImage.Secondary)
                        }
                    }
                    if (detail.actors.isNotEmpty()) {
                        Section("主演") {
                            Text(detail.actors.joinToString(" / "), style = DvType.Caption, color = DvOnImage.Secondary)
                        }
                    }
                    if (!prefs.pilotConfigured) {
                        Section("订阅说明") {
                            Text(
                                "要订阅到 MoviePilot，去设置 → 发现 里填地址和 API Token。",
                                style = DvType.Micro,
                                color = DvOnImage.Tertiary,
                            )
                        }
                    }
                    Spacer(Modifier.height(TabReserve))
                }
            }
        }
        // 返回键固定在视口左上（内容滚走它不滚；场是暗的，onImage 白箭头读得住）。
        RoundIconButton(
            glyph = DvGlyph.Back,
            onClick = onBack,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp),
            onImage = true,
        )
    }
}

/**
 * 外部资料页的玻璃 pill（TMDB / IMDb / 打开媒体详情）：与库详情页链接 pill
 * 同一套半透玻璃底 + 细描边 + 恒白字（glassCardFill / glassCardStroke 共用，
 * 不另调一套值）。
 */
@Composable
private fun DiscoverGlassPill(text: String, glyph: DvGlyph, onClick: () -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(glassCardFill(p))
            .border(1.dp, glassCardStroke(p), RoundedCornerShape(DvRadius.Control))
            .clickableNoRipple(onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(glyph = glyph, tint = DvOnImage.Secondary, sizeDp = 13)
        Spacer(Modifier.width(4.dp))
        Text(text, style = DvType.Caption, color = DvOnImage.Primary)
    }
}

/**
 * 预告片封面卡：16:9 封面 + 一行小字时长。点击回调里做实时解析起播
 * （豆瓣 mp4 直链是签名临时链接，不能提前缓存）。
 */
@Composable
private fun TrailerCard(row: DoubanTrailerRow, onPlay: () -> Unit) {
    val p = DvTheme.palette
    val cover by produceState<Bitmap?>(initialValue = null, row.cover) {
        value = DiscoverApi.trailerCover(row.cover, 320)
    }
    Column(modifier = Modifier.width(196.dp).clickableNoRipple(onPlay)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(DvRadius.Poster))
                .background(glassCardFill(p)),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = cover
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            // 播放徽标：居中半透黑圆 + 白色三角。
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(percent = 50))
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                DvGlyph(glyph = DvGlyph.Play, tint = Color.White, sizeDp = 15)
            }
        }
        // 只放一行时长；区块标题已经是「预告片」，不再重复。
        if (row.duration.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = row.duration,
                style = DvType.Caption,
                color = DvOnImage.Secondary,
            )
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.padding(top = 18.dp)) {
        Text(title, style = DvType.SectionTitle, color = DvOnImage.Primary)
        Spacer(Modifier.height(6.dp))
        content()
    }
}
