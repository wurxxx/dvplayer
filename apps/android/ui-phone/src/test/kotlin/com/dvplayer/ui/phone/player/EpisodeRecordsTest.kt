package com.dvplayer.ui.phone.player

import com.dvplayer.core.PlayRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 选集面板的播放记录映射：itemId 匹配、已看完 / 进度条阈值。
 *
 * 只测纯逻辑（和 [SkipMarkerTest] 一样不需要设备）；面板长什么样由
 * 真机截图验证。阈值口径：已看完 ≥ 0.98（观看页继续观看卡），
 * 进度条 0.01 < 进度 < 0.98（详情页选集卡「没开始不画、看完不画满格」）。
 */
class EpisodeRecordsTest {

    private fun record(
        itemId: String,
        positionSeconds: Long = 0,
        durationSeconds: Long = 0,
        parentId: String? = null,
        seriesId: String? = null,
    ) = PlayRecord(
        itemId = itemId,
        title = "某剧 - 第 1 集",
        sourceId = "src",
        positionSeconds = positionSeconds,
        durationSeconds = durationSeconds,
        parentId = parentId,
        seriesId = seriesId,
    )

    private fun episode(id: String?, current: Boolean = false) = PlayerEpisode(
        id = id,
        title = "第 1 集",
        duration = "46 分钟",
        current = current,
    )

    @Test
    fun `按 itemId 精确匹配，秒换算成毫秒`() {
        val episodes = listOf(episode("src:e-1"), episode("src:e-2", current = true))
        val records = listOf(record("src:e-2", positionSeconds = 600, durationSeconds = 2400))

        val mapped = withEpisodeRecords(episodes, records)

        assertNull(mapped[0].record)
        val current = mapped[1].record
        assertEquals(600_000L, current?.positionMs)
        assertEquals(2_400_000L, current?.durationMs)
        assertEquals(0.25f, current!!.fraction, 0.0001f)
    }

    @Test
    fun `记录 id 对不上任何集时不挂记录`() {
        val episodes = listOf(episode("src:e-1"))
        // 别的集的、别的源的、以及挂在父级（季 / 剧）上的记录都不该落到单集上。
        val records = listOf(
            record("src:e-9"),
            record("other:e-1"),
            record("src:series-1", parentId = "src:season-1", seriesId = "src:series-1"),
        )

        val mapped = withEpisodeRecords(episodes, records)

        assertNull(mapped[0].record)
    }

    @Test
    fun `同一 itemId 多条记录取第一条（最近播放）`() {
        // records 已按 lastPlayed 倒序：第一条最新。
        val records = listOf(
            record("src:e-1", positionSeconds = 900, durationSeconds = 2400),
            record("src:e-1", positionSeconds = 100, durationSeconds = 2400),
        )

        val mapped = withEpisodeRecords(listOf(episode("src:e-1")), records)

        assertEquals(900_000L, mapped[0].record?.positionMs)
    }

    @Test
    fun `没有记录时原样返回`() {
        val episodes = listOf(episode("src:e-1"), episode("src:e-2"))
        assertSame(episodes, withEpisodeRecords(episodes, emptyList()))
        // 没有集时也不炸。
        assertTrue(withEpisodeRecords(emptyList(), listOf(record("src:e-1"))).isEmpty())
    }

    @Test
    fun `预览数据（没有 id）不受影响`() {
        val episodes = listOf(episode(null))
        val mapped = withEpisodeRecords(episodes, listOf(record("src:e-1")))
        assertNull(mapped[0].record)
    }

    @Test
    fun `已看完阈值与观看页一致`() {
        val almost = PlayerEpisodeRecord(positionMs = 979, durationMs = 1000)
        assertFalse(almost.finished)
        assertTrue(almost.showsBar)
        val at = PlayerEpisodeRecord(positionMs = 980, durationMs = 1000)
        assertTrue(at.finished)
        // 看完了不再画条：满格条会让人以为没看完（详情页选集卡同一规则）。
        assertFalse(at.showsBar)
    }

    @Test
    fun `不到百分之一不画进度条`() {
        assertFalse(PlayerEpisodeRecord(positionMs = 5, durationMs = 1000).showsBar)
        assertFalse(PlayerEpisodeRecord(positionMs = 10, durationMs = 1000).showsBar)
        assertTrue(PlayerEpisodeRecord(positionMs = 20, durationMs = 1000).showsBar)
    }

    @Test
    fun `时长未知不算进度也不画条`() {
        val unknown = PlayerEpisodeRecord(positionMs = 120_000, durationMs = 0)
        assertEquals(0f, unknown.fraction, 0.0001f)
        assertFalse(unknown.finished)
        assertFalse(unknown.showsBar)
    }

    @Test
    fun `负数位置按零处理`() {
        val rec = record("src:e-1", positionSeconds = -5, durationSeconds = 100)
        val mapped = withEpisodeRecords(listOf(episode("src:e-1")), listOf(rec))
        assertEquals(0L, mapped[0].record?.positionMs)
        assertFalse(mapped[0].record!!.finished)
    }

    @Test
    fun `挂记录不丢已看标记`() {
        // 「已看」角标读 PlayerEpisode.watched（口径 b，调用方用 isItemWatched
        // 算好）；withEpisodeRecords 走 copy，挂记录时不能丢。
        val episodes = listOf(episode("src:e-1", current = true).copy(watched = true))
        val mapped = withEpisodeRecords(episodes, listOf(record("src:e-1", positionSeconds = 600)))
        assertTrue(mapped.single().watched)
        // 没传就是没看。
        assertFalse(episode("src:e-2").watched)
    }
}