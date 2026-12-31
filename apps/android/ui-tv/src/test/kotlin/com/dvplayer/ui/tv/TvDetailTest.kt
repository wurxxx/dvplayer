package com.dvplayer.ui.tv

import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情页新增区块的纯逻辑口径：标记已看钮文字、演职人员卡角色文字。
 * 两条都与手机侧详情页同口径（动作行「标记已看 / 已观看」两态、
 * 角色缺省 role 再 job），钉住防两端漂移。
 */
class TvDetailTest {

    @Test
    fun `标记已看钮两态文字与手机侧同口径`() {
        assertEquals("标记已看", detailWatchedLabel(watched = false))
        assertEquals("已观看", detailWatchedLabel(watched = true))
    }

    @Test
    fun `角色文字优先 role 缺省取 job`() {
        val both = Person(id = "p1", name = "甲", role = "饰 男主", job = "Actor")
        assertEquals("饰 男主", personRoleLabel(both))
        val onlyJob = Person(id = "p2", name = "乙", job = "导演")
        assertEquals("导演", personRoleLabel(onlyJob))
    }

    @Test
    fun `角色与职位都缺或为空时不显示角色行`() {
        assertNull(personRoleLabel(Person(id = "p3", name = "丙")))
        assertNull(personRoleLabel(Person(id = "p4", name = "丁", role = "  ", job = "")))
    }

    @Test
    fun `源进度文字与手机侧同口径`() {
        assertEquals("未看", sourceProgressLabel(0.0))
        assertEquals("未看", sourceProgressLabel(0.01))
        assertEquals("看过 42%", sourceProgressLabel(0.42))
        assertEquals("看过 100%", sourceProgressLabel(1.0))
    }

    // ------------------------------------------------------------ 详情元信息

    @Test
    fun `detailMeta 全字段用中点连接`() {
        val d = MediaDetail(
            id = "m1",
            title = "电影",
            kind = "movie",
            rating = 8.5,
            releaseDate = "2024-05-01",
            runtimeSeconds = 7200,
            resolution = "4K",
            colorRange = "HDR",
            status = "已上映",
        )
        // 评分走独立胶囊，meta 行只留年份 / 时长 / 技术信息等。
        assertEquals("2024 · 2 小时 · 4K · HDR · 已上映", detailMeta(d))
    }

    @Test
    fun `detailMeta 缺哪项跳哪项`() {
        // 全空：空串，不摆空连接点。
        assertEquals("", detailMeta(MediaDetail(id = "m2", title = "电影", kind = "movie")))
        // 评分 0、空日期、0 时长、空白分辨率 / 色彩范围、0 季集、空白状态都跳（评分不在 meta 里）。
        val d = MediaDetail(
            id = "m3",
            title = "电影",
            kind = "movie",
            rating = 0.0,
            releaseDate = "",
            runtimeSeconds = 0,
            resolution = "  ",
            colorRange = "",
            seasonCount = 0,
            episodeCount = 0,
            status = " ",
        )
        assertEquals("", detailMeta(d))
    }

    @Test
    fun `detailMeta 年份只取前四位`() {
        val d = MediaDetail(
            id = "m4",
            title = "剧集",
            kind = "series",
            releaseDate = "2024-05-01",
            runtimeSeconds = 5400,
            seasonCount = 2,
            episodeCount = 24,
        )
        assertEquals("2024 · 1 小时 30 分 · 2 季 · 24 集", detailMeta(d))
    }

    @Test
    fun `runtimeLabel 一小时进位`() {
        assertEquals("0 分钟", runtimeLabel(0))
        assertEquals("0 分钟", runtimeLabel(59))
        assertEquals("1 分钟", runtimeLabel(60))
        assertEquals("59 分钟", runtimeLabel(3599))
        // 整小时不带「0 分」。
        assertEquals("1 小时", runtimeLabel(3600))
        assertEquals("1 小时 1 分", runtimeLabel(3660))
        assertEquals("2 小时", runtimeLabel(7200))
    }

    @Test
    fun `kindLabel 映射中文且未知类型原样兜底`() {
        assertEquals("电影", kindLabel("movie"))
        assertEquals("剧集", kindLabel("series"))
        assertEquals("剧集", kindLabel("season"))
        assertEquals("剧集", kindLabel("episode"))
        assertEquals("视频", kindLabel("video"))
        // 核心新增类型不炸：原样展示。
        assertEquals("music", kindLabel("music"))
    }

    // ------------------------------------------------------------ 剧集列表

    private fun ep(
        id: String,
        number: Int? = null,
        title: String = "集$id",
        progress: Double = 0.0,
        isWatched: Boolean? = null,
    ) = MediaItem(
        id = id,
        title = title,
        kind = "episode",
        sourceId = "s1",
        episodeNumber = number,
        progress = progress,
        isWatched = isWatched,
    )

    @Test
    fun `续播集先认入口再认最近记录最后退看到一半`() {
        val eps = listOf(
            ep("e1", 1, progress = 0.0),
            ep("e2", 2, progress = 1.0),
            ep("e3", 3, progress = 0.4),
        )
        // 入口就是某一集：0% 也认。
        assertEquals("e1", pickResumeEpisode(eps, emptyList(), "e1")?.id)
        // 记录里已看完（≥99.5%）的不算续播：退第一条看到一半的。
        val finished = PlayRecord(
            itemId = "e2", title = "", sourceId = "s1",
            positionSeconds = 100, durationSeconds = 100,
        )
        assertEquals("e3", pickResumeEpisode(eps, listOf(finished), "zzz")?.id)
        // 没记录也退看到一半的那集。
        assertEquals("e3", pickResumeEpisode(eps, emptyList(), "zzz")?.id)
    }

    @Test
    fun `选中集保留已选再退续播再退首集最后兜底`() {
        val eps = listOf(ep("e1", 1), ep("e2", 2))
        assertEquals("e2", resolveSelectedEpisode(eps, "e2", "f", "e2"))
        // 切季后旧选中集不在当前列表里：自然失效。
        assertEquals("e2", resolveSelectedEpisode(eps, "e2", "f", "e9"))
        assertEquals("e2", resolveSelectedEpisode(eps, "e2", "f", null))
        assertEquals("e1", resolveSelectedEpisode(eps, null, "f", null))
        assertEquals("f", resolveSelectedEpisode(emptyList(), null, "f", null))
    }

    @Test
    fun `seriesTarget 单集与季上溯到整部剧`() {
        val series = MediaDetail(id = "s1", title = "剧", kind = "series")
        val season = MediaDetail(id = "se1", title = "S1", kind = "season", parentId = "s1")
        val episode = MediaDetail(id = "e1", title = "E1", kind = "episode", parentId = "se1")
        assertEquals("s1" to "se1", seriesTarget(episode, season, "e1"))
        assertEquals("s1" to "se1", seriesTarget(season, series, "se1"))
        // 剧本身 / 电影不上溯。
        assertNull(seriesTarget(series, series, "s1"))
        assertNull(seriesTarget(MediaDetail(id = "m1", title = "电影", kind = "movie"), series, "m1"))
        // 父级详情取不到 / 自身引用不算上溯。
        assertNull(seriesTarget(episode.copy(parentId = null), season, "e1"))
        assertNull(seriesTarget(episode.copy(parentId = "e1"), season, "e1"))
    }

    @Test
    fun `已看与进度条阈值同手机侧口径`() {
        assertTrue(isEpisodeWatched(ep("e1", 1, isWatched = true)))
        assertTrue(isEpisodeWatched(ep("e2", 2, progress = 0.995)))
        assertFalse(isEpisodeWatched(ep("e3", 3, progress = 0.9)))
        assertFalse(isEpisodeWatched(ep("e4", 4)))
        assertFalse(showsEpisodeProgress(0.0))
        assertFalse(showsEpisodeProgress(0.01))
        assertFalse(showsEpisodeProgress(0.995))
        assertTrue(showsEpisodeProgress(0.5))
    }

    @Test
    fun `集标签与季胶囊标签缺省退让`() {
        val numbered = ep("e1", 3, title = "决斗")
        assertEquals("第 3 集", episodeLabel(numbered, 0))
        assertEquals("决斗", episodeName(numbered, 0))
        // 标题就是集号串：不重复摆第二行。
        assertNull(episodeName(ep("e2", 1, title = "第 1 集"), 0))
        // 没集号：主标签退标题，第二行不占位。
        val noNumber = ep("e3", null, title = "某个名字")
        assertEquals("某个名字", episodeLabel(noNumber, 4))
        assertNull(episodeName(noNumber, 4))
        // 季胶囊：有季号补零，没季号退标题 / 序号。
        assertEquals(
            "S02",
            seasonTabLabel(
                MediaItem(id = "s2", title = "", kind = "season", sourceId = "s1", seasonNumber = 2),
                1,
            ),
        )
        assertEquals(
            "特别篇",
            seasonTabLabel(
                MediaItem(id = "sx", title = "特别篇", kind = "season", sourceId = "s1"),
                0,
            ),
        )
        assertEquals(
            "第 1 季",
            seasonTabLabel(
                MediaItem(id = "sy", title = "  ", kind = "season", sourceId = "s1"),
                0,
            ),
        )
    }

    @Test
    fun `播放按钮副文案给集号与续播时间`() {
        val seasons = listOf(
            MediaItem(id = "sea-1", title = "S1", kind = "season", sourceId = "s1", seasonNumber = 1),
        )
        val ep = ep("e2", 2)
        val rec = PlayRecord(
            itemId = "e2", title = "", sourceId = "s1",
            positionSeconds = 75, durationSeconds = 1200,
        )
        // 有季有集有记录：S1 E2 · 01:15。
        assertEquals(
            "S1 E2 · 01:15",
            detailPlayMeta(ep, seasons, "sea-1", listOf(rec), "e2"),
        )
        // 单季无季行：E2 · 01:15。
        assertEquals("E2 · 01:15", detailPlayMeta(ep, emptyList(), null, listOf(rec), "e2"))
        // 电影 / 无集号：只给续播时间；记录门槛 5 秒，不足不显示。
        assertEquals("01:15", detailPlayMeta(null, emptyList(), null, listOf(rec), "e2"))
        // 剧集没进度（不足门槛）仍给集号，与手机 PlayPill 同口径。
        val short = rec.copy(positionSeconds = 4)
        assertEquals("S1 E2", detailPlayMeta(ep, seasons, "sea-1", listOf(short), "e2"))
        assertNull(detailPlayMeta(null, emptyList(), null, listOf(short), "e2"))
        assertNull(detailPlayMeta(null, emptyList(), null, emptyList(), "m1"))
    }
}
