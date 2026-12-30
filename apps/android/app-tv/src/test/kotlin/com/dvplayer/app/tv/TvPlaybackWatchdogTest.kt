package com.dvplayer.app.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 黑屏看门狗判定口径单测：noVideo 只在「无错误 + 片源有视频轨 + 真实出帧
 * 未建立」时成立，任一条件变化即翻转——画面后到（慢起播）必须能撤回。
 *
 * 回归钉：旧口径按「4K + 软解」猜不出画，真盒软解 4K 实际出画（只是不流畅），
 * 误报盖出解释层。新口径只认内核的真实出帧信号。
 */
class TvPlaybackWatchdogTest {

    @Test
    fun `判定点容忍 4K 网络冷启动首帧延迟不早于 15s`() {
        // RK3528 实测 4K P7 带续播 seek 冷起到首帧约 10.5–11s，8s 会误弹黑屏解释层。
        assertTrue(TvPlaybackWatchdog.CHECK_DELAY_MS >= 15_000L)
    }

    @Test
    fun `无错误且片源有视频且未出帧才判 noVideo`() {
        assertTrue(
            watchdogNoVideo(
                errorPresent = false,
                sourceHasVideo = true,
                videoOutputEstablished = false,
            ),
        )
    }

    @Test
    fun `出帧信号已建立不判`() {
        // 正常播放（含软解 4K 出画但慢）：信号建立了就不盖解释层。
        assertFalse(
            watchdogNoVideo(
                errorPresent = false,
                sourceHasVideo = true,
                videoOutputEstablished = true,
            ),
        )
    }

    @Test
    fun `纯音频片源不判`() {
        // mediaInfo 没有视频轨：「没画面」不是故障，不弹解释层。
        assertFalse(
            watchdogNoVideo(
                errorPresent = false,
                sourceHasVideo = false,
                videoOutputEstablished = false,
            ),
        )
    }

    @Test
    fun `探测失败片源信息未知时不判`() {
        // 同一口径：sourceHasVideo=false 覆盖「mediaInfo 为 null / 无视频轨」，
        // 未知片源不误报。
        assertFalse(
            watchdogNoVideo(
                errorPresent = false,
                sourceHasVideo = false,
                videoOutputEstablished = false,
            ),
        )
    }

    @Test
    fun `有错误时走错误层不叠解释层`() {
        assertFalse(
            watchdogNoVideo(
                errorPresent = true,
                sourceHasVideo = true,
                videoOutputEstablished = false,
            ),
        )
    }

    @Test
    fun `画面后到时 noVideo 撤回`() {
        // 慢起播流转：判定点未建立（置起）→ 画面后到（撤回）。观察循环每秒
        // 重评，纯函数口径保证「建立」即翻回 false。
        var noVideo = watchdogNoVideo(
            errorPresent = false,
            sourceHasVideo = true,
            videoOutputEstablished = false,
        )
        assertTrue(noVideo)
        noVideo = watchdogNoVideo(
            errorPresent = false,
            sourceHasVideo = true,
            videoOutputEstablished = true,
        )
        assertFalse("画面后出必须撤回解释层", noVideo)
    }

    @Test
    fun `硬解到软解的跳变触发运行期软解说明`() {
        // auto-safe / Media3 解码器回退把硬解切成软解：要通知播放页补说明。
        assertTrue(runtimeSoftFallbackDue(previous = true, observed = false, forcedSoft = false))
    }

    @Test
    fun `没回报过硬解或读不到都不触发`() {
        // 起播即软解（路由阶段已有说明）/ 解码器未起或视频链重建中（读不到）：
        // 不重复报、不闪报。
        assertFalse(runtimeSoftFallbackDue(previous = null, observed = false, forcedSoft = false))
        assertFalse(runtimeSoftFallbackDue(previous = true, observed = null, forcedSoft = false))
        assertFalse(runtimeSoftFallbackDue(previous = false, observed = false, forcedSoft = false))
    }

    @Test
    fun `己方主动切的软解不触发`() {
        // 软解兜底重建（会话级）与用户面板热切（引擎级 forceSoftDecode）各有
        // 自己的说明，运行期回退说明不重复报。
        assertFalse(runtimeSoftFallbackDue(previous = true, observed = false, forcedSoft = true))
    }

    @Test
    fun `软解回硬解与持续硬解不触发`() {
        // 热切回硬解 / 一直硬解：不是「落软解」事件。
        assertFalse(runtimeSoftFallbackDue(previous = false, observed = true, forcedSoft = false))
        assertFalse(runtimeSoftFallbackDue(previous = true, observed = true, forcedSoft = false))
    }
}