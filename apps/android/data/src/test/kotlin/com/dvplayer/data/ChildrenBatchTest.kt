package com.dvplayer.data

import com.dvplayer.core.CoreException
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 剧集分批取全：单季 >500 集不再截断，分批合并按条目 Id 去重。
 * 与 Windows `EpisodeMerge`、macOS `episodesWithoutSeen` / `PlayerEpisode.list`
 * 同口径：服务器分页不稳时同一份条目可能跨页重复返回，合并前按 Id 过滤。
 *
 * 自定义源 v2 的游标分页：[Page.nextCursor] 原样传入下一页；游标重复
 * （服务端病态）停止并抛可诊断错误，不静默截断、不死循环。
 *
 * 用假的 fetchPage 模拟分页服务器，不经过 JNI。
 */
class ChildrenBatchTest {

    private fun item(id: String) = MediaItem(
        id = id,
        title = "标题$id",
        kind = "episode",
        sourceId = "src",
    )

    private fun page(items: List<MediaItem>, total: Long, page: Int, pageSize: Int) =
        Page(items = items, total = total, page = page, pageSize = pageSize)

    /** 按全量条目切片分页的假服务器；total 缺省为条目数。 */
    private fun fakeServer(
        all: List<MediaItem>,
        total: Long? = null,
    ): suspend (Int, Int, String?) -> Page<MediaItem> {
        val realTotal = total ?: all.size.toLong()
        return { page, size, _ ->
            val start = (page - 1) * size
            val items = if (start >= all.size) {
                emptyList()
            } else {
                all.subList(start, minOf(start + size, all.size)).toList()
            }
            page(items, realTotal, page, size)
        }
    }

    @Test
    fun singleSeasonLongerThanOnePageIsFetchedCompletely() = runBlocking {
        // 1200 集、每页 500：以前一次取 500 截断丢 700 集，现在三页取全。
        val all = (1..1200).map { item("e$it") }
        val result = fetchAllChildren(pageSize = 500, fetchPage = fakeServer(all))

        assertEquals(1200, result.size)
        assertEquals("e1", result.first().id)
        assertEquals("e1200", result.last().id)
    }

    @Test
    fun crossPageDuplicatesAreDropped() {
        // 分页不稳：第 2、3 页各重复带回上一页的尾条。
        val calls = mutableListOf<Int>()
        val result = runBlocking {
            fetchAllChildren(pageSize = 3, maxPages = 10) { page, size, _ ->
                calls += page
                when (page) {
                    1 -> page(listOf(item("a"), item("b"), item("c")), 7, 1, size)
                    2 -> page(listOf(item("c"), item("d"), item("e")), 7, 2, size)
                    3 -> page(listOf(item("e"), item("f"), item("g")), 7, 3, size)
                    else -> page(emptyList(), 7, page, size)
                }
            }
        }

        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g"), result.map { it.id })
        assertEquals(listOf(1, 2, 3), calls)
    }

    @Test
    fun repeatsInsideTheSamePageAreDropped() = runBlocking {
        // 同一页内部就重复（服务器病态返回）：只保留首条。
        val result = fetchAllChildren(pageSize = 3) { page, size, _ ->
            page(listOf(item("a"), item("a"), item("b")), 2, page, size)
        }

        assertEquals(listOf("a", "b"), result.map { it.id })
    }

    @Test
    fun shortPageStopsTheLoop() = runBlocking {
        // 本页不足一页即取完，total 再大也不多翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3) { page, size, _ ->
            calls += page
            page(listOf(item("a"), item("b")), 100, page, size)
        }

        assertEquals(listOf("a", "b"), result.map { it.id })
        assertEquals(listOf(1), calls)
    }

    @Test
    fun emptyPageStopsTheLoop() = runBlocking {
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3) { page, size, _ ->
            calls += page
            page(emptyList(), 0, page, size)
        }

        assertEquals(emptyList<String>(), result.map { it.id })
        assertEquals(listOf(1), calls)
    }

    @Test
    fun explicitHasMoreContinuesShortPagesAndStopsWhenFalse() = runBlocking {
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3, maxPages = 10) { page, size, _ ->
            calls += page
            when (page) {
                1 -> Page(items = listOf(item("a"), item("b")), total = -1, page = 1, pageSize = size, hasMore = true)
                2 -> Page(items = listOf(item("c")), total = 0, page = 2, pageSize = size, hasMore = false)
                else -> Page(items = emptyList(), total = 0, page = page, pageSize = size, hasMore = false)
            }
        }
        assertEquals(listOf("a", "b", "c"), result.map { it.id })
        assertEquals(listOf(1, 2), calls)
    }

    @Test
    fun pageCapPreventsRunawayPaging() = runBlocking {
        // total 异常（0 = 未知）且每页都是满页：到翻页上限即停，不无限翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3, maxPages = 4) { page, size, _ ->
            calls += page
            page((1..size).map { item("p${page}e$it") }, 0, page, size)
        }

        assertEquals(12, result.size)
        assertEquals(listOf(1, 2, 3, 4), calls)
    }

    @Test
    fun totalReachedStopsEarlyEvenOnAFullPage() = runBlocking {
        // 唯一条数已达 total：本页是满页也不再翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3) { page, size, _ ->
            calls += page
            page(listOf(item("a"), item("b"), item("c")), 3, page, size)
        }

        assertEquals(listOf("a", "b", "c"), result.map { it.id })
        assertEquals(listOf(1), calls)
    }

    @Test
    fun cursorIsPassedThroughToTheNextPage() = runBlocking {
        // 自定义源 v2 游标分页：每页的 nextCursor 必须原样传入下一页。
        val seenCursors = mutableListOf<String?>()
        val result = fetchAllChildren(pageSize = 2, maxPages = 10) { page, size, cursor ->
            seenCursors += cursor
            when (page) {
                1 -> Page(items = listOf(item("a"), item("b")), total = 0, page = 1, pageSize = size, hasMore = true, nextCursor = "cur-1")
                2 -> Page(items = listOf(item("c"), item("d")), total = 0, page = 2, pageSize = size, hasMore = true, nextCursor = "cur-2")
                else -> Page(items = listOf(item("e")), total = 0, page = 3, pageSize = size, hasMore = false, nextCursor = null)
            }
        }
        assertEquals(listOf("a", "b", "c", "d", "e"), result.map { it.id })
        assertEquals(listOf(null, "cur-1", "cur-2"), seenCursors)
    }

    @Test
    fun repeatedCursorStopsWithADiagnosableError() {
        // 服务端病态：下一页游标与本页相同 → 死循环。必须停止并报错，
        // 不能静默截断或无限翻页。
        val calls = mutableListOf<Int>()
        val error = assertThrows(CoreException::class.java) {
            runBlocking {
                fetchAllChildren(pageSize = 2, maxPages = 10) { page, size, _ ->
                    calls += page
                    Page(
                        items = listOf(item("p${page}a"), item("p${page}b")),
                        total = 0, page = page, pageSize = size,
                        hasMore = true, nextCursor = "stuck",
                    )
                }
            }
        }
        assertEquals(listOf(1, 2), calls)
        assertTrue(error.message!!.contains("游标重复"))
    }

    @Test
    fun cursorSourceContinuesOnShortPagesUntilCursorRunsOut() = runBlocking {
        // 游标源不按页大小判断是否取完：短页只要还有 nextCursor 就继续翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 5, maxPages = 10) { page, size, _ ->
            calls += page
            when (page) {
                1 -> Page(items = listOf(item("a")), total = 0, page = 1, pageSize = size, hasMore = true, nextCursor = "c1")
                2 -> Page(items = listOf(item("b")), total = 0, page = 2, pageSize = size, hasMore = true, nextCursor = "c2")
                else -> Page(items = listOf(item("c")), total = 0, page = 3, pageSize = size, hasMore = false, nextCursor = null)
            }
        }
        assertEquals(listOf("a", "b", "c"), result.map { it.id })
        assertEquals(listOf(1, 2, 3), calls)
    }
}
