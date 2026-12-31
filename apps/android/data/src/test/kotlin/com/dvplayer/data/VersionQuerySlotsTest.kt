package com.dvplayer.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * [DvRepository.versionQuerySlots] 的并发契约：详情页后台版本发现最多 2 路，
 * 且取消等待者 / 持槽者时槽位必须归还。否则旧扫描会把核心 queries 闸门占满，
 * 详情主请求排队，重演「点进详情一片黑、等很久」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VersionQuerySlotsTest {

    private fun repo(): DvRepository = DvRepository(RuntimeEnvironment.getApplication())

    @Test
    fun `caps concurrent version queries at two`() = runBlocking {
        val slots = repo().versionQuerySlots
        val release = CompletableDeferred<Unit>()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val jobs = (1..3).map {
            launch(Dispatchers.Default) {
                slots.withPermit {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    release.await()
                    active.decrementAndGet()
                }
            }
        }
        // 前两路拿槽阻塞在 release，第三路应在闸门外等待。
        withTimeout(5_000) { while (active.get() < 2) delay(10) }
        assertEquals(2, active.get())
        release.complete(Unit)
        jobs.joinAll()
        assertEquals(2, peak.get())
        assertEquals(0, active.get())
    }

    @Test
    fun `cancelled holder releases its slot`() = runBlocking {
        val slots = repo().versionQuerySlots
        val holding = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            slots.withPermit {
                holding.complete(Unit)
                hold.await()
            }
        }
        holding.await()
        holder.cancelAndJoin()
        // 持槽者被取消后必须归还槽位；否则下面两路只能串行，峰值只有 1。
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val jobs = (1..2).map {
            launch(Dispatchers.Default) {
                slots.withPermit {
                    val now = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, now) }
                    delay(50)
                    active.decrementAndGet()
                }
            }
        }
        jobs.joinAll()
        assertEquals(2, peak.get())
    }
}
