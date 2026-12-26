package com.dvplayer.player.media3

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Media3 视频显示比例换算（PAR / 旋转），供 TV 壳层给 SurfaceView 定尺寸。 */
class Media3VideoAspectTest {

    @Test
    fun `宽银幕片源按显示宽高比返回`() {
        assertEquals(1920f / 804f, media3VideoAspect(1920, 804, 1f, 0)!!, 1e-4f)
    }

    @Test
    fun `非方形像素按 PAR 换算`() {
        assertEquals((720f * 4f / 3f) / 576f, media3VideoAspect(720, 576, 4f / 3f, 0)!!, 1e-4f)
    }

    @Test
    fun `旋转九十度交换宽高`() {
        assertEquals(804f / 1920f, media3VideoAspect(1920, 804, 1f, 90)!!, 1e-4f)
        assertEquals(804f / 1920f, media3VideoAspect(1920, 804, 1f, 270)!!, 1e-4f)
    }

    @Test
    fun `尺寸非法返回 null`() {
        assertNull(media3VideoAspect(0, 804, 1f, 0))
        assertNull(media3VideoAspect(1920, 0, 1f, 0))
        assertNull(media3VideoAspect(-1, 804, 1f, 0))
    }
}
