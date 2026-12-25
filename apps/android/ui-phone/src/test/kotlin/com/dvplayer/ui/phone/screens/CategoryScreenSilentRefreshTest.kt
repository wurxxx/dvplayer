package com.dvplayer.ui.phone.screens

import com.dvplayer.core.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 分类页静默刷新（只为跟「已看」角标重拉首屏）后旧尾页 / 分页状态的判据
 *（[mergeSilentRefreshedPage]）：
 * - offset 分页且首屏已变化 → 旧尾页整段丢弃（keptTail = false），调用方重置
 *   page / hasMore / nextCursor，防跳项、重项和过期的「加载更多」；
 * - 首屏没变 → 旧尾页保留，页码仍对齐；
 * - 游标分页 → 首屏变不变都保留旧尾页（游标只编码位置，续页照旧）；
 * - 新首屏告知没有下一页 → 旧尾页一律丢弃。
 */
class CategoryScreenSilentRefreshTest {

    private fun item(id: String) =
        MediaItem(id = id, title = id, kind = "movie", sourceId = "src-1")

    private fun ids(items: List<MediaItem>) = items.map { it.id }

    @Test
    fun `offset paging with changed first page drops tail for full replace`() {
        // 旧列表：首屏 i1..i3 + 尾页 i4..i6；新首屏内容已变。
        val previous = (1..6).map { item("i$it") }
        val firstPage = listOf(item("n1"), item("n2"), item("i1"))
        val merged = mergeSilentRefreshedPage(
            firstPage = firstPage,
            more = true,
            previousItems = previous,
            previousFirstPageCount = 3,
            previousNextCursor = null,
        )

        assertFalse(merged.keptTail)
        assertEquals(listOf("n1", "n2", "i1"), ids(merged.items))
        assertEquals(3, merged.firstPageCount)
    }

    @Test
    fun `offset paging with unchanged first page keeps the tail`() {
        val previous = (1..6).map { item("i$it") }
        val firstPage = listOf(item("i1"), item("i2"), item("i3"))
        val merged = mergeSilentRefreshedPage(
            firstPage = firstPage,
            more = true,
            previousItems = previous,
            previousFirstPageCount = 3,
            previousNextCursor = null,
        )

        assertTrue(merged.keptTail)
        assertEquals((1..6).map { "i$it" }, ids(merged.items))
        assertEquals(3, merged.firstPageCount)
    }

    @Test
    fun `cursor paging keeps the tail and its continuation`() {
        // 游标分页：首屏变化不影响续页，旧尾页照留（与旧口径一致）。
        val previous = (1..6).map { item("i$it") }
        val merged = mergeSilentRefreshedPage(
            firstPage = listOf(item("n1"), item("i1")),
            more = true,
            previousItems = previous,
            previousFirstPageCount = 3,
            previousNextCursor = "cursor-2",
        )

        assertTrue(merged.keptTail)
        // 新首屏优先，旧尾页（i4..i6）按 id 去重拼接。
        assertEquals(listOf("n1", "i1", "i4", "i5", "i6"), ids(merged.items))
    }

    @Test
    fun `kept tail never duplicates ids shared with the new first page`() {
        // 游标源新首屏盖住了原属尾页的 i4：合并后 i4 只出现一次。
        val previous = (1..6).map { item("i$it") }
        val merged = mergeSilentRefreshedPage(
            firstPage = listOf(item("i1"), item("i2"), item("i3"), item("i4")),
            more = true,
            previousItems = previous,
            previousFirstPageCount = 3,
            previousNextCursor = "cursor-2",
        )

        assertTrue(merged.keptTail)
        assertEquals((1..6).map { "i$it" }, ids(merged.items))
    }

    @Test
    fun `new first page without a next page drops the tail even when unchanged`() {
        // 源告知没有下一页：旧尾页可能已经不属于当前列表，整表换新首屏。
        val previous = (1..6).map { item("i$it") }
        val merged = mergeSilentRefreshedPage(
            firstPage = listOf(item("i1"), item("i2"), item("i3")),
            more = false,
            previousItems = previous,
            previousFirstPageCount = 3,
            previousNextCursor = "cursor-2",
        )

        assertFalse(merged.keptTail)
        assertEquals(listOf("i1", "i2", "i3"), ids(merged.items))
    }
}
