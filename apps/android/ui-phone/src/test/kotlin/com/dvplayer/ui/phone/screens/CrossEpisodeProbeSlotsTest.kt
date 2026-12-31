package com.dvplayer.ui.phone.screens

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
import java.util.concurrent.atomic.AtomicInteger

/**
 * [CrossEpisodeProbeSlots] 的并发契约：跨源同集探测最多 2 路，取消持槽者时
 * 槽位必须归还。探测本身可晚到，但不能把核心 queries 槽位占满、拖住详情主请求。
 */
class CrossEpisodeProbeSlotsTest {

    @Test
    fun `caps concurrent probes at two`() = runBlocking {
        val slots = CrossEpisodeProbeSlots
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
        withTimeout(5_000) { while (active.get() < 2) delay(10) }
        assertEquals(2, active.get())
        release.complete(Unit)
        jobs.joinAll()
        assertEquals(2, peak.get())
        assertEquals(0, active.get())
    }

    @Test
    fun `cancelled holder releases its slot`() = runBlocking {
        val slots = CrossEpisodeProbeSlots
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
