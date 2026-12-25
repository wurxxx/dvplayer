package com.dvplayer.ui.phone.screens

import com.dvplayer.core.LiveProgramme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveCatchupTest {
    private val entry = LiveProgramme(
        id = "schedule", title = "节目", startMs = 100, endMs = 200,
        canCatchup = true, playItemId = "source:replay",
    )

    @Test
    fun `play unit becomes available at end not before`() {
        assertNull(entry.catchupTarget(99, "channel"))
        assertNull(entry.catchupTarget(199, "channel"))
        assertEquals("source:replay", entry.catchupTarget(200, "channel"))
        assertNull(entry.copy(isLive = true).catchupTarget(201, "channel"))
        assertNull(entry.copy(endMs = null).catchupTarget(201, "channel"))
        assertNull(entry.copy(endMs = 90).catchupTarget(201, "channel"))
    }

    @Test
    fun `replay requires permission and its own playable id`() {
        assertNull(entry.copy(canCatchup = false).catchupTarget(201, "channel"))
        for (id in listOf(null, " ", "channel")) {
            assertNull(entry.copy(playItemId = id).catchupTarget(201, "channel"))
        }
    }
}
