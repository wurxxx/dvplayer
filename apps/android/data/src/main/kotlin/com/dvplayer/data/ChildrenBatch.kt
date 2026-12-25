package com.dvplayer.data

import com.dvplayer.core.CoreException
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaHub
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page

/**
 * 剧集分批取全（分批合并按条目 Id 去重）。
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
 * 自定义源 v2 的分页游标不透明：每页返回的 [Page.nextCursor] 原样传入下一页
 * （[fetchPage] 的 [cursor] 参数），普通数字分页源 nextCursor 为 null，
 * 翻页口径不变。游标重复说明服务端分页病态——继续翻只会死循环或重复拉同一页，
 * 停止并抛出可诊断错误，而不是静默截断。
 *
 * 终止条件（与桌面端播放窗同口径）：本页不足 [pageSize] 条即取完；
 * 或 total > 0 且累计唯一条数已达 total。有 nextCursor 的游标源不按页大小
 * 判断是否取完（短页也可能还有下一页），以游标 / hasMore 为准。
 */
suspend fun fetchAllChildren(
    pageSize: Int = 500,
    maxPages: Int = ChildrenBatchMaxPages,
    fetchPage: suspend (page: Int, pageSize: Int, cursor: String?) -> Page<MediaItem>,
): List<MediaItem> {
    val all = mutableListOf<MediaItem>()
    val seen = mutableSetOf<String>()
    val seenCursors = mutableSetOf<String>()
    var cursor: String? = null

    for (page in 1..maxPages) {
        val result = fetchPage(page, pageSize, cursor)
        if (result.items.isEmpty()) break
        for (item in result.items) {
            if (seen.add(item.id)) all.add(item)
        }
        val nextCursor = result.nextCursor
        if (nextCursor != null && !seenCursors.add(nextCursor)) {
            throw CoreException("分页游标重复（'$nextCursor'），停止翻页避免死循环")
        }
        cursor = nextCursor
        // 显式 hasMore=false 立即停；=true 时即使短页（游标源）也继续翻。
        // 旧源省略 hasMore：保留「短页即取完」与「total 为 0 = 未知仍按满页翻」口径。
        if (result.hasMore == false) break
        if (result.total > 0 && all.size >= result.total) break
        // 有游标的源按游标翻（短页不算取完）；没有游标的旧源才按页大小判断。
        if (nextCursor == null && result.hasMore == null && result.items.size < pageSize) break
    }

    return all
}

/** DvRepository 版：手机详情页 / TV 播放页的选集（children 内部自带 IO 调度）。 */
suspend fun DvRepository.childrenAll(parentId: String, pageSize: Int = 500): List<MediaItem> =
    fetchAllChildren(pageSize) { page, size, cursor ->
        children(parentId, page, size, if (cursor != null) ListQuery(cursor = cursor) else null)
    }

/** MediaHub 版：手机播放页直接持有 hub（阻塞 JNI，调用方保证在后台线程）。 */
suspend fun MediaHub.childrenAll(parentId: String, pageSize: Int = 500): List<MediaItem> =
    fetchAllChildren(pageSize) { page, size, cursor ->
        children(parentId, page, size, if (cursor != null) ListQuery(cursor = cursor) else null)
    }
