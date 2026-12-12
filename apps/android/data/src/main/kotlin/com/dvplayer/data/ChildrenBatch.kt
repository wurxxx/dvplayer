package com.dvplayer.data

import com.dvplayer.core.MediaHub
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page

/**
 * 剧集分批取全（分批合并按条目 Id 去重，item 260）。
 *
 * 单季可能超过一页：以前一次取 500 条，超出的截断丢集（没有补页机制）。
 * 这里循环翻页取全，合并时按条目 Id 去重——与三端详情页 / 播放窗的分批合并
 * 同口径（Windows `EpisodeMerge`、macOS `episodesWithoutSeen`）：服务器分页
 * 不稳时同一份条目可能跨页重复返回，不过滤会计数虚高、集列表重复。
 */

/** 翻页上限：服务端 total 异常时防无限翻页（与 Windows 播放窗 ChildrenMaxPages 同口径）。 */
const val ChildrenBatchMaxPages = 30

/**
 * 分批取全的公共实现：[fetchPage] 逐页取，直到取完或达翻页上限；
 * 按条目 Id 去重合并（同一页内部的重复也滤掉，保留首条）。
 *
 * 终止条件（与桌面端播放窗同口径）：本页不足 [pageSize] 条即取完；
 * 或 total > 0 且累计唯一条数已达 total。
 */
suspend fun fetchAllChildren(
    pageSize: Int = 500,
    maxPages: Int = ChildrenBatchMaxPages,
    fetchPage: suspend (page: Int, pageSize: Int) -> Page<MediaItem>,
): List<MediaItem> {
    val all = mutableListOf<MediaItem>()
    val seen = mutableSetOf<String>()

    for (page in 1..maxPages) {
        val result = fetchPage(page, pageSize)
        if (result.items.isEmpty()) break
        for (item in result.items) {
            if (seen.add(item.id)) all.add(item)
        }
        if (result.items.size < pageSize || (result.total > 0 && all.size >= result.total)) break
    }

    return all
}

/** DvRepository 版：手机详情页 / TV 播放页的选集（children 内部自带 IO 调度）。 */
suspend fun DvRepository.childrenAll(parentId: String, pageSize: Int = 500): List<MediaItem> =
    fetchAllChildren(pageSize) { page, size -> children(parentId, page, size, null) }

/** MediaHub 版：手机播放页直接持有 hub（阻塞 JNI，调用方保证在后台线程）。 */
suspend fun MediaHub.childrenAll(parentId: String, pageSize: Int = 500): List<MediaItem> =
    fetchAllChildren(pageSize) { page, size -> children(parentId, page, size, null) }
