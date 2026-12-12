package com.dvplayer.data

import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 剧集分批取全（item 260）：单季 >500 集不再截断，分批合并按条目 Id 去重。
 * 与 Windows `EpisodeMerge`、macOS `episodesWithoutSeen` / `PlayerEpisode.list`
 * 同口径：服务器分页不稳时同一份条目可能跨页重复返回，合并前按 Id 过滤。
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
    ): suspend (Int, Int) -> Page<MediaItem> {
        val realTotal = total ?: all.size.toLong()
        return { page, size ->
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
    fun `single season longer than one page is fetched completely`() = runBlocking {
        // 1200 集、每页 500：以前一次取 500 截断丢 700 集，现在三页取全。
        val all = (1..1200).map { item("e$it") }
        val result = fetchAllChildren(pageSize = 500, fetchPage = fakeServer(all))

        assertEquals(1200, result.size)
        assertEquals("e1", result.first().id)
        assertEquals("e1200", result.last().id)
    }

    @Test
    fun `cross page duplicates are dropped`() {
        // 分页不稳：第 2、3 页各重复带回上一页的尾条。
        val calls = mutableListOf<Int>()
        val result = runBlocking {
            fetchAllChildren(pageSize = 3, maxPages = 10) { page, size ->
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
    fun `repeats inside the same page are dropped`() = runBlocking {
        // 同一页内部就重复（服务器病态返回）：只保留首条。
        val result = fetchAllChildren(pageSize = 3) { page, size ->
            page(listOf(item("a"), item("a"), item("b")), 2, page, size)
        }

        assertEquals(listOf("a", "b"), result.map { it.id })
    }

    @Test
    fun `short page stops the loop`() = runBlocking {
        // 本页不足一页即取完，total 再大也不多翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3) { page, size ->
            calls += page
            page(listOf(item("a"), item("b")), 100, page, size)
        }

        assertEquals(listOf("a", "b"), result.map { it.id })
        assertEquals(listOf(1), calls)
    }

    @Test
    fun `empty page stops the loop`() = runBlocking {
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3) { page, size ->
            calls += page
            page(emptyList(), 0, page, size)
        }

        assertEquals(emptyList<String>(), result.map { it.id })
        assertEquals(listOf(1), calls)
    }

    @Test
    fun `page cap prevents runaway paging`() = runBlocking {
        // total 异常（0 = 未知）且每页都是满页：到翻页上限即停，不无限翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3, maxPages = 4) { page, size ->
            calls += page
            page((1..size).map { item("p${page}e$it") }, 0, page, size)
        }

        assertEquals(12, result.size)
        assertEquals(listOf(1, 2, 3, 4), calls)
    }

    @Test
    fun `total reached stops early even on a full page`() = runBlocking {
        // 唯一条数已达 total：本页是满页也不再翻。
        val calls = mutableListOf<Int>()
        val result = fetchAllChildren(pageSize = 3) { page, size ->
            calls += page
            page(listOf(item("a"), item("b"), item("c")), 3, page, size)
        }

        assertEquals(listOf("a", "b", "c"), result.map { it.id })
        assertEquals(listOf(1), calls)
    }
}
