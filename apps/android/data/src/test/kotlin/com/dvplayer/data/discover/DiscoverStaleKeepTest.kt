package com.dvplayer.data.discover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 豆瓣路失败时的兜底合并 [keepStaleDoubanItems]：上一份豆瓣条目放回失败栏目，
 * 与本轮列表按 id + 归一化标题去重，避免一次抓取失败把已缓存的豆瓣数据清空。
 */
class DiscoverStaleKeepTest {

    private fun item(id: String, title: String, kind: DiscoverKind = DiscoverKind.Movie) =
        DiscoverItem(id = id, title = title, kind = kind, source = "豆瓣")

    @Test
    fun `stale douban items are kept when the route failed`() {
        val fresh = listOf(item("tmdb:movie:1", "三体"))
        val stale = listOf(item("douban:movie:9", "流浪地球"), item("douban:movie:8", "第二十条"))
        val merged = keepStaleDoubanItems(fresh, stale, DiscoverKind.Movie)
        // TMDB 在前，旧豆瓣条目接在后面。
        assertEquals(
            listOf("tmdb:movie:1", "douban:movie:9", "douban:movie:8"),
            merged?.map { it.id },
        )
    }

    @Test
    fun `same douban id is not duplicated`() {
        // 另一路豆瓣成功时，同一条目已在本轮列表里；旧的不再放回一份。
        val fresh = listOf(item("douban:movie:9", "流浪地球"))
        val stale = listOf(item("douban:movie:9", "流浪地球"))
        val merged = keepStaleDoubanItems(fresh, stale, DiscoverKind.Movie)
        assertNull(merged)
    }

    @Test
    fun `stale item with same normalized title as tmdb is dropped`() {
        // 「流浪地球（2019）」与 TMDB 的「流浪地球」归一化后同题：只留 TMDB 一份。
        val fresh = listOf(item("tmdb:movie:123", "流浪地球"))
        val stale = listOf(item("douban:movie:9", "流浪地球（2019）"))
        val merged = keepStaleDoubanItems(fresh, stale, DiscoverKind.Movie)
        assertEquals(listOf("tmdb:movie:123"), merged?.map { it.id })
    }

    @Test
    fun `non douban stale items are ignored`() {
        val fresh = emptyList<DiscoverItem>()
        val stale = listOf(item("tmdb:movie:1", "三体"))
        assertNull(keepStaleDoubanItems(fresh, stale, DiscoverKind.Movie))
    }

    @Test
    fun `nothing to keep returns null`() {
        val fresh = listOf(item("tmdb:movie:1", "三体"))
        assertNull(keepStaleDoubanItems(fresh, emptyList(), DiscoverKind.Movie))
    }
}