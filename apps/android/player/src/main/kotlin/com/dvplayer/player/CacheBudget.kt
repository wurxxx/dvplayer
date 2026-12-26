package com.dvplayer.player

/**
 * 播放预读的字节预算：「缓存时长」（分钟）× 估算码率，
 * 再被「播放缓冲」MB 硬上限取小。
 *
 * 背景：旧版直接按「播放缓冲」设置（默认 512MB）给 mpv `demuxer-max-bytes` /
 * Media3 `targetBufferBytes`，几百兆的小片会被一次性整文件拉进缓存。现在预读
 * 受「分钟数」约束：**预算 = min(MB 硬上限, 估算码率 × 缓存分钟数)**；
 * 「无限制」档（分钟数 ≤ 0）退化为旧行为（仅 MB 上限）。
 *
 * 纯函数、不依赖 Android / 内核 / core 模型，mpv 与 Media3 两个引擎共用同一份，
 * 单测见 [CacheBudgetTest]。
 */
object CacheBudget {

    /**
     * 元数据拿不到码率时的临时默认码率（bit/s）。
     *
     * 取保守值：默认 10 分钟档下初始预算约 150MB，低于 512MB 硬上限。宁可起播
     * 时预算偏小、等 mpv 报出 file-size / duration 后再按真实码率上调（见
     * MpvPlayer 的运行时精化），也不要一上来就按上限拉满再缩——mpv 调小
     * `demuxer-max-bytes` 只是停止新预读，已缓存的包要等播放消费掉才释放。
     */
    const val DEFAULT_BIT_RATE_BPS = 2_000_000L

    private const val MB = 1024L * 1024L

    /**
     * 元数据码率估算，按优先级：
     *
     * 1. 服务器报的流码率（`MediaInfo.video.bitRate`，bit/s）：飞牛 / Emby /
     *    Jellyfin 的媒体信息里有，直接采信；
     * 2. 文件大小 ÷ 时长：`MediaInfo.sizeBytes`（本地源 stat、服务器元数据都有）
     *    除以已知时长（播放地址 / 详情页）；
     * 3. 都没有 → null，[budgetBytes] 走 [DEFAULT_BIT_RATE_BPS]。
     */
    fun estimateBitRateBps(
        videoBitRateBps: Long?,
        fileSizeBytes: Long?,
        durationMs: Long,
    ): Long? {
        if (videoBitRateBps != null && videoBitRateBps > 0) return videoBitRateBps
        if (fileSizeBytes != null && fileSizeBytes > 0 && durationMs > 0) {
            return fileSizeBytes * 8 * 1000 / durationMs
        }
        return null
    }

    /**
     * 预算 = min(MB 硬上限, 估算码率 × 缓存分钟数)。
     *
     * - [capMb]：设置里的「播放缓冲」，沿用旧的 128–8192 取值域；
     * - [cacheMinutes] ≤ 0 是「无限制」档：只受 MB 上限约束（旧行为）；
     * - [estimatedBitRateBps] 为 null（元数据拿不到）时按 [DEFAULT_BIT_RATE_BPS]。
     *
     * 档位合法性由设置层（PlaybackPrefs）保证，这里不再校验分钟数。
     */
    fun budgetBytes(capMb: Int, cacheMinutes: Int, estimatedBitRateBps: Long?): Long {
        val capBytes = capMb.coerceIn(128, 8192) * MB
        if (cacheMinutes <= 0) return capBytes
        val bps = (estimatedBitRateBps ?: DEFAULT_BIT_RATE_BPS).coerceAtLeast(1)
        val windowBytes = bps * cacheMinutes * 60 / 8
        return minOf(capBytes, windowBytes)
    }

    /**
     * 回看缓存（mpv `demuxer-max-back-bytes`）：保持现有 `max(64MB, 预算/2)`
     * 的比例语义，按预算折算。
     *
     * 64MB 下限只在预算 < 128MB 时起作用。回看缓存只在你向回拖进度条时才填充，
     * 向前预读严格受预算约束，所以保留下限不破坏原有的回拖体验，也不违背
     * 「预读受分钟数约束」的意图。
     */
    fun backBytes(budgetBytes: Long): Long = maxOf(64 * MB, budgetBytes / 2)

    /**
     * Media3 `DefaultLoadControl.targetBufferBytes` 的安全上限：不超过 Java 堆的
     * 1/4。Media3 的 `DefaultAllocator` 按 64KB 块分配采样数据，峰值分配量接近
     * `targetBufferBytes`；直接传 512MB 在 256MB 堆的 TV 盒子上会把堆撑爆
     * （实测 P7 双轨播约 35s 后 `OutOfMemoryError`，`MockAllocator` 报
     * `max allowed footprint 268435456`）。
     *
     * 只看应用可用堆上限（`Runtime.getRuntime().maxMemory()`），不依赖平台；
     * 请求值或堆上限异常时保守封顶到 Int 范围 / 至少 1 字节。
     */
    fun media3TargetBufferBytes(requestedBytes: Long, maxHeapBytes: Long): Long {
        val requested = requestedBytes.coerceIn(1L, Int.MAX_VALUE.toLong())
        if (maxHeapBytes <= 0L) return requested
        val heapCap = (maxHeapBytes / MEDIA3_HEAP_DIVISOR).coerceAtLeast(1L)
        return minOf(requested, heapCap)
    }

    private const val MEDIA3_HEAP_DIVISOR = 4L
}
