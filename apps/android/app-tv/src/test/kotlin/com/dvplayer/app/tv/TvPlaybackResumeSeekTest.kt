package com.dvplayer.app.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解码热切 / 重试续播 seek 判定单测：reload 过渡期旧实例仍会上报旧位置，
 * 不能把第一帧带时长的 State 就当成新实例起播去消费 pending（seek 会被旧文件 /
 * 未完成的 loadfile 吞掉，导致热切后从 0 重播）。等位置回到续播点之前再 seek。
 */
class TvPlaybackResumeSeekTest {

    @Test
    fun `旧实例还在上报旧位置时不消费 pending`() {
        // 28:xx 切解码：旧实例继续报 1,745,000ms 上下，必须等新实例回到起点。
        assertNull(resumeSeekTarget(pendingMs = 1_745_000, positionMs = 1_745_200, durationMs = 5_316_000))
        assertNull(resumeSeekTarget(pendingMs = 1_745_000, positionMs = 1_744_000, durationMs = 5_316_000))
    }

    @Test
    fun `新实例从起点起播后返回续播点`() {
        assertEquals(1_745_000L, resumeSeekTarget(pendingMs = 1_745_000, positionMs = 0, durationMs = 5_316_000))
        assertEquals(1_745_000L, resumeSeekTarget(pendingMs = 1_745_000, positionMs = 2_602, durationMs = 5_316_000))
    }

    @Test
    fun `时长未就绪不消费`() {
        assertNull(resumeSeekTarget(pendingMs = 1_745_000, positionMs = 0, durationMs = 0))
    }

    @Test
    fun `没有 pending 不 seek，片头附近短续播点直接返回目标`() {
        assertNull(resumeSeekTarget(pendingMs = 0, positionMs = 0, durationMs = 5_316_000))
        assertEquals(1_000L, resumeSeekTarget(pendingMs = 1_000, positionMs = 0, durationMs = 5_316_000))
    }

    @Test
    fun `距片尾 5s 内按从头播处理`() {
        assertEquals(0L, resumeSeekTarget(pendingMs = 5_313_000, positionMs = 0, durationMs = 5_316_000))
    }

    @Test
    fun `盘内菜单显示时不消费续播`() {
        // HDMV 盘起播默认进菜单：菜单段没时间轴语义，seek 不落地；
        // pending 保留，菜单收起后下一帧事件再消费。
        assertNull(
            resumeLanding(
                pendingMs = 1_745_000,
                positionMs = 0,
                durationMs = 5_316_000,
                menuBlocked = true,
            ),
        )
    }

    @Test
    fun `菜单收起后续播照常落地`() {
        assertEquals(
            1_745_000L,
            resumeLanding(
                pendingMs = 1_745_000,
                positionMs = 0,
                durationMs = 5_316_000,
                menuBlocked = false,
            ),
        )
    }

    // ---- embed 首帧兜底重挂：只认 attach 后真的发生过 detach ----

    @Test
    fun `embed 慢起播未 detach 不重挂 Surface`() {
        // P7 双轨 EL 软解 / 慢源：attach 后 2.5s 还没 vo-configured 属正常慢起播，
        // 没有 detach 就不能重挂同一 Surface（否则渲染线程同步重设 VO 卡死事件线程）。
        assertFalse(
            embedSurfaceReattachDue(
                embed = true,
                hasSurface = true,
                voConfigured = false,
                detachedSinceAttach = false,
                sinceAttachMs = 10_000,
            ),
        )
    }

    @Test
    fun `embed attach 后被 detach 且仍未出画才重挂`() {
        assertTrue(
            embedSurfaceReattachDue(
                embed = true,
                hasSurface = true,
                voConfigured = false,
                detachedSinceAttach = true,
                sinceAttachMs = 1_500,
            ),
        )
        // 未到 1.5s 宽限 / 已出画 / 非 embed / 无 Surface 都不重挂。
        assertFalse(
            embedSurfaceReattachDue(true, true, false, true, 1_499),
        )
        assertFalse(
            embedSurfaceReattachDue(true, true, true, true, 5_000),
        )
        assertFalse(
            embedSurfaceReattachDue(false, true, false, true, 5_000),
        )
        assertFalse(
            embedSurfaceReattachDue(true, false, false, true, 5_000),
        )
    }
}
