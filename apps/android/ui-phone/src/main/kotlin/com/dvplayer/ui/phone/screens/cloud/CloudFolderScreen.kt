package com.dvplayer.ui.phone.screens.cloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.dvplayer.core.Native
import com.dvplayer.core.MediaItem
import com.dvplayer.design.DvSpace
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.TabReserve
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import com.dvplayer.ui.phone.ui.PosterCard
import com.dvplayer.ui.phone.ui.ScreenHeader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import com.dvplayer.data.runCatchingNoCancellation

private data class FolderLevel(val id: String, val title: String)

/**
 * 网盘目录浏览：一层层进文件夹，视频点开走现有详情 / 播放。
 *
 * 目录和视频都用 [PosterCard]；文件夹没有海报时显示首字，和库内网格一致。
 * 不做后台全盘扫描，只在进入某一层时列这一层。
 */
@Composable
fun CloudFolderScreen(
    repo: DvRepository,
    parentId: String,
    title: String,
    onBack: () -> Unit,
    onOpenDetail: (String) -> Unit,
) {
    val p = DvTheme.palette
    var stack by remember(parentId) { mutableStateOf(listOf(FolderLevel(parentId, title))) }
    var items by remember { mutableStateOf<List<MediaItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var scraping by remember { mutableStateOf(false) }
    val current = stack.last()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // 手动刮削的联网参数和「发现」页共用同一份 TMDB Key / 代理设置。
    val discoverPrefs = remember { DiscoverPrefs(context) }

    BackHandler {
        if (stack.size > 1) stack = stack.dropLast(1) else onBack()
    }

    LaunchedEffect(current.id) {
        loading = true
        error = null
        items = emptyList()
        runCatchingNoCancellation { repo.children(current.id, pageSize = 500).items }
            .onSuccess { items = it }
            .onFailure { error = it.message }
        loading = false
    }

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
        item(span = { GridItemSpan(maxLineSpan) }) {
            ScreenHeader(
                title = current.title,
                subtitle = when {
                    loading -> "加载中…"
                    error != null -> null
                    else -> "${items.size} 项"
                },
                onBack = {
                    if (stack.size > 1) stack = stack.dropLast(1) else onBack()
                },
                actions = {
                    if (items.isNotEmpty()) {
                        TextButton(
                            enabled = !scraping,
                            onClick = {
                                scraping = true
                                scope.launch {
                                    val snapshot = items
                                    val sourceId = snapshot.first().sourceId
                                    val online = repo.configs
                                        .firstOrNull { it.id == sourceId }?.onlineScrape == true
                                    val prefix = "$sourceId:"
                                    val payload = buildJsonObject {
                                        put("dataDir", context.filesDir.absolutePath)
                                        put("sourceId", sourceId)
                                        put("online", online)
                                        put("tmdbApiKey", discoverPrefs.tmdbApiKey)
                                        put("proxy", discoverPrefs.tmdbProxy)
                                        putJsonArray("items") {
                                            snapshot.take(200).forEach { item ->
                                                add(buildJsonObject {
                                                    put("sourceId", sourceId)
                                                    put("itemId", item.id.removePrefix(prefix))
                                                    put("name", item.title)
                                                    put(
                                                        "kind",
                                                        if (item.kind.equals("Folder", true)) "tv"
                                                        else "movie",
                                                    )
                                                    val poster = item.posterPath
                                                    if (poster != null && poster.startsWith("http")) {
                                                        put("thumbUrl", poster.removePrefix(prefix))
                                                    }
                                                })
                                            }
                                        }
                                    }
                                    val result = withContext(Dispatchers.IO) {
                                        Native.scrapeRun(payload.toString())
                                    }
                                    scraping = false
                                    error = if (result.contains("\"ok\":false")) "刮削失败" else null
                                    items = runCatchingNoCancellation {
                                        repo.children(current.id, pageSize = 500).items
                                    }.getOrDefault(items)
                                }
                            },
                        ) {
                            Text(if (scraping) "刮削中…" else "刮削", style = DvType.Micro)
                        }
                    }
                },
            )
        }

        if (loading && items.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                    Text("加载中…", style = DvType.Caption, color = p.faint)
                }
            }
        }
        if (error != null && items.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                    Text("读取失败：$error", style = DvType.Caption, color = p.danger)
                }
            }
        }
        if (!loading && error == null && items.isEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(36.dp), contentAlignment = Alignment.Center) {
                    Text("这个目录里没有视频或子目录", style = DvType.Caption, color = p.faint)
                }
            }
        }

        itemsIndexed(items, key = { _, item -> item.id }) { _, item ->
            PosterCard(
                item = item,
                fillWidth = true,
                onClick = {
                    if (item.kind == "folder") {
                        stack = stack + FolderLevel(item.id, item.title)
                    } else {
                        onOpenDetail(item.id)
                    }
                },
            )
        }
    }
}
