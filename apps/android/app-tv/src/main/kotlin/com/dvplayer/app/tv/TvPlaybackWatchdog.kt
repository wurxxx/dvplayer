package com.dvplayer.app.tv

/**
 * 黑屏看门狗的判定口径（常量 + 纯函数，单测钉住）。
 *
 * noVideo 表示「视频真的没出」，以内核的真实出帧信号为准，不按片源规格或
 * 解码方式猜：
 * - Media3：onVideoSize 回调响过 = 解码器出过帧；
 * - mpv：`vo-configured`（视频输出已创建并配置成功）且输出尺寸已知
 *   （video-out-params，即 MpvPlayer.videoSize()）。
 *
 * 旧口径按「4K + 落到软解」猜「不出画」：真盒实测软解 4K 可以出画（只是
 * 不流畅），猜错会盖出与事实不符的解释层。
 */
internal object TvPlaybackWatchdog {

    /** 起播后的判定点：到点仍没有真实出帧就判 noVideo。 */
    // 15s 而非 8s：RK3528 上 4K P7 网络流冷启动（打开 HTTP 流 + 大位置续播 seek
    // 缓冲 + MediaCodec 配置）实测到首帧约 10.5–11s，8s 会短暂弹出「黑屏解释层」
    // 再在首帧到达后撤回，造成「不支持 DV」的误报。15s 仍在慢起播容忍内。
    const val CHECK_DELAY_MS = 15_000L

    /** noVideo 置起后的观察间隔：画面后到（慢起播）时撤回解释层。 */
    const val POLL_INTERVAL_MS = 1_000L

    /** 继续观察的上限：到点仍没出帧就保持解释层、停止轮询。 */
    const val FOLLOW_LIMIT_MS = 30_000L

    /**
     * 起播 stall 兜底观察窗口：起播后到这个点检查轮询心跳是否停摆（活锁特征）。
     * 12s 给慢源（加代理的 NAS 打开流可能数秒）留容忍；只触发一次性软解重建，
     * 误判代价低。
     */
    const val STALL_WINDOW_MS = 12_000L

    /**
     * 轮询心跳停摆阈值：轮询 200ms 一圈，5s 没刷心跳就是线程挂死（活锁特征），
     * 不是「慢」——慢源轮询照走。
     */
    const val POLL_STALE_MS = 5_000L
}

/**
 * 起播 stall 判据（纯函数，单测钉住）：零 libmpv 属性依赖——硬解活锁时属性读
 * 会跟着引擎锁永挂，黑屏看门狗的出帧信号在那种状态下取不到，只能看 Kotlin 侧。
 * 五条同时成立才触发：会话没关、没有错误（错误走错误层）、内核轮询心跳停摆
 * （[com.dvplayer.player.mpv.MpvPlayer.pollHeartbeatStalled]，活锁特征；不用
 * 「时长没拿到」——本地源 demux 快，冻结前时长可能已读到，有竞态）、片源应有
 * 视频轨（未知片源不误报）、页面在前台（进后台播放已暂停，心跳 / 无进展特征
 * 会误报，判定顺延到回前台，见 [pauseForBackgroundDue]）。[pollStalled] 等输入由调用方算：sourceHasVideo 对
 * 本地源（mediaInfo 不回轨道）按是视频处理，见 TvPlaybackSession。
 */
internal fun stallFallbackDue(
    closed: Boolean,
    errorPresent: Boolean,
    pollStalled: Boolean,
    sourceHasVideo: Boolean,
    foreground: Boolean = true,
): Boolean =
    !closed && !errorPresent && pollStalled && sourceHasVideo && foreground

/**
 * 一次性门：首次命中返回 true 并锁定，之后恒 false——软解重建后若仍不出帧，
 * 不再二次重建（黑屏解释层兜底）。
 */
internal class StallFallbackGate {
    private var consumed = false

    fun tryConsume(due: Boolean): Boolean {
        if (!due || consumed) return false
        consumed = true
        return true
    }
}

/**
 * 运行期硬解失败落软解的判据（单测钉住）：只在「硬解 → 软解」跳变时通知播放页
 * 补说明——此前回报过硬解（previous=true）、现在回报软解（observed=false），且
 * 不是己方主动切的软解（forcedSoft：软解兜底重建会话 / 用户面板热切，两者各有
 * 自己的说明，不重复报）。previous 为 null（没回报过硬解，如起播即软解）不触发：
 * 那种情况路由阶段已有说明。observed 为 null（读不到）同样不触发。
 */
internal fun runtimeSoftFallbackDue(
    previous: Boolean?,
    observed: Boolean?,
    forcedSoft: Boolean,
): Boolean = previous == true && observed == false && !forcedSoft

/**
 * 黑屏看门狗判定（单测钉住）。三条同时成立才算 noVideo：
 *
 * 1. 没有播放错误——错误走错误层（有重试入口），不叠黑屏解释层；
 * 2. 片源应有视频轨——mediaInfo 没有视频轨是纯音频，「没画面」不是故障；
 *    探测失败（[sourceHasVideo] 为 false）同样不判，未知片源不误报；
 * 3. 内核的真实出帧信号还没建立。
 *
 * 判定不是起播判定点的一次性结果：观察窗口内每秒重评，画面后到即把
 * noVideo 撤回——noVideo 始终表示「视频真的没出（现在）」，不表示「永远不会出」。
 */
internal fun watchdogNoVideo(
    errorPresent: Boolean,
    sourceHasVideo: Boolean,
    videoOutputEstablished: Boolean,
): Boolean = !errorPresent && sourceHasVideo && !videoOutputEstablished