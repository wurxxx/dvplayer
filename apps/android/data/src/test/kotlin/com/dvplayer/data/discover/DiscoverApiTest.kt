package com.dvplayer.data.discover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverApiTest {

    @org.junit.After
    fun tearDown() {
        // 冷却是进程内共享状态，逐个用例清干净，避免相互污染。
        DiscoverApi.doubanCooldownClear()
    }

    @Test
    fun `normalize title drops bracket season and punctuation`() {
        assertEquals("可能的爱", DiscoverApi.normalizeTitle("可能的爱（2026）"))
        assertEquals("三界婚书二胎夫君是真神", DiscoverApi.normalizeTitle("三界婚书，二胎夫君是真神 第2季"))
        // 大小写 / 全角空格也归一，跨源去重才稳。
        assertEquals("spiderman", DiscoverApi.normalizeTitle("　Spider-Man　"))
    }

    @Test
    fun `match key separates movie and tv`() {
        assertEquals("可能的爱#movie", DiscoverApi.matchKey("可能的爱（2026）", DiscoverKind.Movie))
        assertEquals("可能的爱#tv", DiscoverApi.matchKey("可能的爱（2026）", DiscoverKind.Tv))
    }

    @Test
    fun `proxy accepts bare host port and socks5`() {
        assertNull(DiscoverApi.parseProxy("  "))
        val http = DiscoverApi.parseProxy("127.0.0.1:7897")!!
        assertEquals(java.net.Proxy.Type.HTTP, http.type())
        assertEquals(7897, (http.address() as java.net.InetSocketAddress).port)

        val socks = DiscoverApi.parseProxy("socks5://example.com:1080")!!
        assertEquals(java.net.Proxy.Type.SOCKS, socks.type())
        assertEquals("example.com", (socks.address() as java.net.InetSocketAddress).hostString)
    }

    @Test
    fun `douban poster is upgraded to large`() {
        assertTrue(
            DiscoverApi.upgradeDoubanImage(
                "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p1.jpg",
            ).contains("/view/photo/l/public/"),
        )
        assertTrue(
            DiscoverApi.upgradeDoubanImage(
                "https://img9.doubanio.com/view/photo/m_ratio_poster/public/p1.jpg",
            ).contains("/view/photo/l/public/"),
        )
    }

    @Test
    fun `http exception carries only the status code, never the body`() {
        // 风控页是 HTML：异常消息只留状态码，页头错误行才不会铺出原始碎片。
        assertEquals("HTTP 403", DiscoverHttpException(403).message)
        assertEquals(418, DiscoverHttpException(418).code)
    }

    @Test
    fun `douban errors map to friendly text without html`() {
        assertEquals("暂时限制访问，请稍后再试", DiscoverApi.doubanErrorText(DiscoverHttpException(403)))
        assertEquals("暂时限制访问，请稍后再试", DiscoverApi.doubanErrorText(DiscoverHttpException(418)))
        // 其它 HTTP 错误只报状态码，同样不带响应体。
        assertEquals("请求失败（HTTP 500）", DiscoverApi.doubanErrorText(DiscoverHttpException(500)))
        // 非 HTTP 错误（断网 / 解析失败）保留原消息，空消息有兜底。
        assertEquals("Failed to connect", DiscoverApi.doubanErrorText(java.io.IOException("Failed to connect")))
        assertEquals("请求失败", DiscoverApi.doubanErrorText(java.io.IOException("")))
        assertEquals("风控冷却中，稍后再试", DiscoverApi.doubanErrorText(DoubanInCooldownException()))
        // 风控页以 200 + HTML 返回时 JSON 解析失败：异常消息可能带输入碎片，只给一句固定文案。
        assertEquals(
            "返回格式不对",
            DiscoverApi.doubanErrorText(
                kotlinx.serialization.SerializationException("Unexpected JSON token at offset 0: Encountered '<' ..."),
            ),
        )
    }

    @Test
    fun `douban four route errors compact into one line`() {
        assertNull(DiscoverApi.doubanCompactError(emptyList()))
        // 四路同一风控：只说一次，不连排四行。
        val blocked = List(4) { DiscoverHttpException(403) as Throwable }
        assertEquals("豆瓣：暂时限制访问，请稍后再试", DiscoverApi.doubanCompactError(blocked))
        // 不同类错误分号枚举，仍是一行。
        val mixed = listOf(DiscoverHttpException(403), java.io.IOException("timeout"))
        assertEquals("豆瓣：暂时限制访问，请稍后再试；timeout", DiscoverApi.doubanCompactError(mixed))
    }

    @Test
    fun `douban cooldown blocks the route for 30 minutes and resets on success`() {
        val t0 = 1_700_000_000_000L
        assertFalse(DiscoverApi.doubanCoolingDown("movie:热门", t0))
        DiscoverApi.doubanCooldownBlock("movie:热门", t0)
        // 窗口内不再重试该路。
        assertTrue(DiscoverApi.doubanCoolingDown("movie:热门", t0 + 60_000))
        assertTrue(DiscoverApi.doubanCoolingDown("movie:热门", t0 + 30 * 60 * 1000L - 1))
        // 到期即放行；其它路不受影响。
        assertFalse(DiscoverApi.doubanCoolingDown("movie:热门", t0 + 30 * 60 * 1000L))
        assertFalse(DiscoverApi.doubanCoolingDown("tv:热门", t0 + 60_000))
        // 成功取回后清除该路冷却。
        DiscoverApi.doubanCooldownReset("movie:热门")
        assertFalse(DiscoverApi.doubanCoolingDown("movie:热门", t0 + 60_000))
    }
}
