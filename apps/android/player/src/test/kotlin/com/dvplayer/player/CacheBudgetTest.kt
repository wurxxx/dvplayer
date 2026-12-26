package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 缓存预算纯函数单测：取小逻辑、无限制档、默认码率、
 * 码率估算各分支、回看缓存折算。
 */
class CacheBudgetTest {

    private val mb = 1024L * 1024L

    // —— budgetBytes：无限制档 ——

    @Test
    fun `unlimited minutes means cap only`() {
        // 「无限制」档（0）与负数都退化为旧行为：只受 MB 硬上限约束。
        assertEquals(512 * mb, CacheBudget.budgetBytes(512, 0, 20_000_000L))
        assertEquals(512 * mb, CacheBudget.budgetBytes(512, -1, null))
    }

    // —— budgetBytes：取小逻辑 ——

    @Test
    fun `window below cap wins`() {
        // 2 Mbps × 10 分钟 = 2_000_000 × 600 / 8 = 150 MB（十进制）< 512 MiB 上限 → 取时间窗。
        val budget = CacheBudget.budgetBytes(512, 10, 2_000_000L)
        assertEquals(150_000_000L, budget)
    }

    @Test
    fun `window above cap is clamped`() {
        // 20 Mbps × 10 分钟 = 1.5 GB > 512 MB 上限 → 预算 512 MB（行为不回退）。
        val budget = CacheBudget.budgetBytes(512, 10, 20_000_000L)
        assertEquals(512 * mb, budget)
    }

    @Test
    fun `cap keeps legacy 128-8192 domain`() {
        // 越界的 MB 设置沿用旧的 coerceIn(128, 8192) 语义。
        assertEquals(128 * mb, CacheBudget.budgetBytes(64, 0, null))
        assertEquals(8192 * mb, CacheBudget.budgetBytes(99999, 0, null))
    }

    @Test
    fun `small file with known size and duration is not pulled whole`() {
        // 典型场景：300 MB / 2 小时的小片，码率 ≈ 0.35 Mbps，
        // 10 分钟预算 ≈ 25 MB，远小于整文件——不再一次性拉满。
        val size = 300L * mb
        val bps = CacheBudget.estimateBitRateBps(null, size, 2 * 3600 * 1000L)
        val budget = CacheBudget.budgetBytes(512, 10, bps)
        assert(budget in 24 * mb..28 * mb) { "预算 $budget 不在 24–28MB 量级" }
        assert(budget < size / 10) { "预算不应接近整文件" }
    }

    @Test
    fun `exact window arithmetic`() {
        // 8 Mbps × 5 分钟 = 8_000_000 × 300 / 8 = 300_000_000 字节。
        assertEquals(300_000_000L, CacheBudget.budgetBytes(512, 5, 8_000_000L))
    }

    // —— budgetBytes：默认码率分支 ——

    @Test
    fun `missing bitrate falls back to conservative default`() {
        // 元数据拿不到码率：按临时默认 2 Mbps 算，10 分钟 = 150 MB（十进制）。
        val budget = CacheBudget.budgetBytes(512, 10, null)
        assertEquals(150_000_000L, budget)
        // 默认码率必须低于常见硬上限，保证「先小后精化上调」而不是「先拉满再缩」。
        assert(CacheBudget.DEFAULT_BIT_RATE_BPS * 600 / 8 < 512 * mb)
    }

    // —— estimateBitRateBps ——

    @Test
    fun `server bit rate wins over size over duration`() {
        val size = 300L * mb
        assertEquals(
            5_000_000L,
            CacheBudget.estimateBitRateBps(5_000_000L, size, 7200 * 1000L),
        )
    }

    @Test
    fun `size over duration when server bit rate missing`() {
        // 300 MB / 7200 s = 300×2^20×8/7200 ≈ 349525 bps。
        val expected = 300L * mb * 8 * 1000 / (7200 * 1000L)
        assertEquals(
            expected,
            CacheBudget.estimateBitRateBps(null, 300L * mb, 7200 * 1000L),
        )
    }

    @Test
    fun `non-positive server bit rate falls through`() {
        val expected = 300L * mb * 8 * 1000 / (7200 * 1000L)
        assertEquals(expected, CacheBudget.estimateBitRateBps(0L, 300L * mb, 7200 * 1000L))
        assertEquals(expected, CacheBudget.estimateBitRateBps(-5L, 300L * mb, 7200 * 1000L))
    }

    @Test
    fun `missing duration or size yields null`() {
        // 时长未知（本地源首播常见）：有大小也算不出码率。
        assertNull(CacheBudget.estimateBitRateBps(null, 300L * mb, 0L))
        assertNull(CacheBudget.estimateBitRateBps(null, null, 7200 * 1000L))
        assertNull(CacheBudget.estimateBitRateBps(null, 0L, 7200 * 1000L))
        assertNull(CacheBudget.estimateBitRateBps(null, -1L, 7200 * 1000L))
        assertNull(CacheBudget.estimateBitRateBps(null, null, 0L))
    }

    // —— backBytes：回看缓存折算 ——

    @Test
    fun `back bytes keep half-of-budget with 64MB floor`() {
        assertEquals(256 * mb, CacheBudget.backBytes(512 * mb))
        assertEquals(64 * mb, CacheBudget.backBytes(25 * mb))     // 下限兜底
        assertEquals(64 * mb, CacheBudget.backBytes(128 * mb))    // 恰在下限上
        assertEquals(65 * mb, CacheBudget.backBytes(130 * mb))    // 预算过半后才超下限
    }

    // —— media3TargetBufferBytes：Java 堆安全上限 ——

    @Test
    fun `media3 target buffer is capped at quarter of max heap`() {
        // RK3528 TV 盒 Java 堆 256MB：请求 512MB 封顶到 64MB，避免 DefaultAllocator OOM。
        assertEquals(64 * mb, CacheBudget.media3TargetBufferBytes(512 * mb, 256 * mb))
        // 请求本身低于堆上限时保持请求值。
        assertEquals(32 * mb, CacheBudget.media3TargetBufferBytes(32 * mb, 256 * mb))
        // 大堆设备仍按请求值走（512MB 请求 < 512MB 堆的 1/4? 此时 1/4=128MB 封顶）。
        assertEquals(128 * mb, CacheBudget.media3TargetBufferBytes(512 * mb, 512 * mb))
    }

    @Test
    fun `media3 target buffer clamps extreme values safely`() {
        // 非法堆读数不做堆封顶，只夹到 [1, Int.MAX_VALUE]。
        assertEquals(Int.MAX_VALUE.toLong(), CacheBudget.media3TargetBufferBytes(Long.MAX_VALUE, 0))
        assertEquals(1L, CacheBudget.media3TargetBufferBytes(0, 256 * mb))
        assertEquals(1L, CacheBudget.media3TargetBufferBytes(-1, 256 * mb))
        // 极小堆至少给 1 字节。
        assertEquals(1L, CacheBudget.media3TargetBufferBytes(512 * mb, 1))
    }
}
