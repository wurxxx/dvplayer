package com.dvplayer.data.discover

import android.content.Context
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.DvRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * DiscoverStore.refresh 的豆瓣失败兜底（端到端，注入假数据源，零真实外网）：
 * - 豆瓣路失败时不用空结果覆盖，上一份豆瓣数据放回该栏目，页头追加「可能过期」标注；
 * - 抓取成功后整栏覆盖，旧豆瓣数据退场。
 * repo 未连核心（ready=false），matchAll 直接短路，断言聚焦 feed 与缓存落盘路径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DiscoverStoreStaleTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun doubanItem(id: String, title: String) = DiscoverItem(
        id = "douban:movie:$id",
        title = title,
        kind = DiscoverKind.Movie,
        source = "豆瓣",
    )

    private fun feedOf(
        hotMovie: List<DiscoverItem>,
        doubanFailed: Set<DiscoverSection>,
        error: String?,
    ) = FeedResult(
        sections = mapOf(
            DiscoverSection.HotMovie to hotMovie,
            DiscoverSection.HotTv to emptyList(),
            DiscoverSection.Anime to emptyList(),
            DiscoverSection.Bangumi to emptyList(),
            DiscoverSection.Upcoming to emptyList(),
        ),
        error = error,
        doubanFailed = doubanFailed,
    )

    @Test
    fun `douban failure keeps previous items and notes stale data`() = runBlocking {
        val repo = DvRepository(context)
        var round = 0
        val store = DiscoverStore(context, repo) {
            round++
            if (round == 1) {
                feedOf(listOf(doubanItem("9", "流浪地球")), emptySet(), null)
            } else {
                // 豆瓣被风控：四路都失败，本轮没有新数据。
                feedOf(emptyList(), DiscoverSection.entries.toSet(), "豆瓣：暂时限制访问，请稍后再试")
            }
        }
        val prefs = DiscoverPrefs(context)

        store.refresh(prefs, force = true)
        assertEquals(listOf("douban:movie:9"), store.feed.items["HotMovie"]?.map { it.id })

        store.refresh(prefs, force = true)
        // 豆瓣数据不清空：旧条目仍在栏目里；页头既有失败原因，也有沿用旧数据的标注。
        assertEquals(listOf("douban:movie:9"), store.feed.items["HotMovie"]?.map { it.id })
        val error = store.feed.tmdbError.orEmpty()
        assertTrue(error.contains("豆瓣：暂时限制访问，请稍后再试"))
        assertTrue(error.contains("豆瓣沿用上次数据，可能过期"))
    }

    @Test
    fun `successful refresh replaces kept stale items`() = runBlocking {
        val repo = DvRepository(context)
        var round = 0
        val store = DiscoverStore(context, repo) {
            round++
            when (round) {
                1 -> feedOf(listOf(doubanItem("9", "旧片")), emptySet(), null)
                2 -> feedOf(emptyList(), setOf(DiscoverSection.HotMovie), "豆瓣：暂时限制访问，请稍后再试")
                else -> feedOf(listOf(doubanItem("10", "新片")), emptySet(), null)
            }
        }
        val prefs = DiscoverPrefs(context)

        store.refresh(prefs, force = true)
        store.refresh(prefs, force = true)
        // 失败轮：旧数据保留。
        assertEquals(listOf("douban:movie:9"), store.feed.items["HotMovie"]?.map { it.id })

        store.refresh(prefs, force = true)
        // 恢复后整栏覆盖：旧豆瓣条目退场，错误行消失。
        assertEquals(listOf("douban:movie:10"), store.feed.items["HotMovie"]?.map { it.id })
        assertNull(store.feed.tmdbError)
    }
}