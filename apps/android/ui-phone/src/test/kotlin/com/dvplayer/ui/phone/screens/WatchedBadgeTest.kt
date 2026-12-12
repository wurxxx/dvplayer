package com.dvplayer.ui.phone.screens

import com.dvplayer.core.MediaItem
import com.dvplayer.ui.phone.ui.isItemWatched
import com.dvplayer.ui.phone.ui.showsEpisodeProgress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「已看」角标与选集卡进度条的纯逻辑（item 283）。
 *
 * 口径 b（Owner 12-11 拍板，macOS / Windows 详情页同一条）：
 * `isWatched == true || progress >= 0.995` 出角标；进度条只在
 * `0.01 < progress < 0.995` 画——看完的不画满格条、改由角标表达。
 * 函数在 ui/Components.kt，详情页选集卡与库列表海报卡共用。
 */
class WatchedBadgeTest {

    private fun episode(isWatched: Boolean? = null, progress: Double = 0.0) = MediaItem(
        id = "e1",
        title = "第 1 集",
        kind = "episode",
        sourceId = "s1",
        isWatched = isWatched,
        progress = progress,
    )

    // —— isItemWatched：角标 ——

    @Test
    fun `isWatched 标 true 出角标`() {
        assertTrue(isItemWatched(episode(isWatched = true)))
        // 服务器只标了已看、没有进度的（飞牛 watched 无 ts/duration）也出角标。
        assertTrue(isItemWatched(episode(isWatched = true, progress = 0.0)))
    }

    @Test
    fun `进度达阈出角标`() {
        assertTrue(isItemWatched(episode(progress = 0.995)))
        assertTrue(isItemWatched(episode(progress = 1.0)))
    }

    @Test
    fun `没标记也没达阈不出角标`() {
        assertFalse(isItemWatched(episode()))
        assertFalse(isItemWatched(episode(isWatched = false, progress = 0.5)))
        assertFalse(isItemWatched(episode(progress = 0.994)))
    }

    // —— showsEpisodeProgress：进度条 ——

    @Test
    fun `看到一半的集画条不出角标`() {
        val ep = episode(progress = 0.5)
        assertTrue(showsEpisodeProgress(ep.progress))
        assertFalse(isItemWatched(ep))
        assertTrue(showsEpisodeProgress(0.02))
        assertTrue(showsEpisodeProgress(0.994))
    }

    @Test
    fun `看完的集不画条`() {
        // ≥99.5%：角标接管，不画满格条（macOS / Windows 同口径）。
        assertFalse(showsEpisodeProgress(0.995))
        assertFalse(showsEpisodeProgress(1.0))
    }

    @Test
    fun `没看的集也不画条`() {
        assertFalse(showsEpisodeProgress(0.0))
        // ≤1% 算没开始（含边界）。
        assertFalse(showsEpisodeProgress(0.01))
    }
}
