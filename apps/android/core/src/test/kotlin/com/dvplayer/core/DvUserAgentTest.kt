package com.dvplayer.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** 统一播放器 UA（DVPlayer/<版本>）的口径与「源自带 UA 优先」规则。 */
class DvUserAgentTest {

    @Test
    fun `formats dvplayer with installed version`() {
        assertEquals("DVPlayer/1.2.3", DvUserAgent.format("1.2.3"))
        assertEquals("DVPlayer/1.2.3", DvUserAgent.format(" 1.2.3 "))
    }

    @Test
    fun `falls back to plain dvplayer when version is blank`() {
        assertEquals("DVPlayer", DvUserAgent.format(""))
        assertEquals("DVPlayer", DvUserAgent.format("   "))
    }

    @Test
    fun `adds default user agent when source headers have none`() {
        val headers = listOf(HttpHeader("Authorization", "Bearer t"))
        assertEquals(
            listOf(
                HttpHeader("Authorization", "Bearer t"),
                HttpHeader("User-Agent", "DVPlayer/1.2.3"),
            ),
            DvUserAgent.withDefault(headers, "DVPlayer/1.2.3"),
        )
    }

    @Test
    fun `keeps source user agent including explicit empty value`() {
        val custom = listOf(HttpHeader("user-agent", "Custom/1.0"))
        assertEquals(custom, DvUserAgent.withDefault(custom, "DVPlayer/1.2.3"))

        val empty = listOf(HttpHeader("User-Agent", ""))
        assertEquals(empty, DvUserAgent.withDefault(empty, "DVPlayer/1.2.3"))
    }
}
