package com.dvplayer.data

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 「缓存时长」设置的持久化读写。
 *
 * SharedPreferences 行为交给 Robolectric 的真实现；断言分两层：
 * 实例间读写（新建 [PlaybackPrefs] 应读回上次的选择）与非法值兜底。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackPrefsTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clearPrefs() {
        context.getSharedPreferences("dv_playback", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `defaults are 512MB and 10 minutes`() {
        val prefs = PlaybackPrefs(context)
        assertEquals(PlaybackPrefs.DEFAULT_BUFFER_MB, prefs.bufferSizeMb)
        assertEquals(10, prefs.cacheMinutes)
        assertEquals(PlaybackPrefs.DEFAULT_CACHE_MINUTES, prefs.cacheMinutes)
        // TV 新增开关默认打开：HDR 直出 / 音频直通。
        assertEquals(PlaybackPrefs.DEFAULT_HDR_PASSTHROUGH, prefs.hdrPassthrough)
        assertEquals(PlaybackPrefs.DEFAULT_AUDIO_PASSTHROUGH, prefs.audioPassthrough)
        assertEquals(true, prefs.hdrPassthrough)
        assertEquals(true, prefs.audioPassthrough)
        // 预加载下一集默认开（和桌面端一致）。
        assertEquals(PlaybackPrefs.DEFAULT_PREFETCH_NEXT_EPISODE, prefs.prefetchNextEpisode)
        assertEquals(true, prefs.prefetchNextEpisode)
    }

    @Test
    fun `prefetch next episode toggle round-trips`() {
        PlaybackPrefs(context).choosePrefetchNextEpisode(false)
        val reloaded = PlaybackPrefs(context)
        assertEquals(false, reloaded.prefetchNextEpisode)
        reloaded.choosePrefetchNextEpisode(true)
        val again = PlaybackPrefs(context)
        assertEquals(true, again.prefetchNextEpisode)
    }

    @Test
    fun `hdr and audio passthrough toggles round-trip`() {
        PlaybackPrefs(context).chooseHdrPassthrough(false)
        PlaybackPrefs(context).chooseAudioPassthrough(false)
        val reloaded = PlaybackPrefs(context)
        assertEquals(false, reloaded.hdrPassthrough)
        assertEquals(false, reloaded.audioPassthrough)
        reloaded.chooseHdrPassthrough(true)
        reloaded.chooseAudioPassthrough(true)
        val again = PlaybackPrefs(context)
        assertEquals(true, again.hdrPassthrough)
        assertEquals(true, again.audioPassthrough)
    }

    @Test
    fun `choice survives a new instance`() {
        PlaybackPrefs(context).chooseCacheMinutes(30)
        assertEquals(30, PlaybackPrefs(context).cacheMinutes)
    }

    @Test
    fun `unlimited tier round-trips`() {
        PlaybackPrefs(context).chooseCacheMinutes(0)
        val reloaded = PlaybackPrefs(context)
        assertEquals(0, reloaded.cacheMinutes)
        assertEquals("无限制", PlaybackPrefs.cacheLabel(reloaded.cacheMinutes))
    }

    @Test
    fun `corrupt stored value falls back to default`() {
        // 旧版本 / 手改存储留下的非法档位：读回默认 10 分钟，不崩也不生效怪值。
        context.getSharedPreferences("dv_playback", Context.MODE_PRIVATE)
            .edit().putInt("cache_minutes", 7).commit()
        assertEquals(PlaybackPrefs.DEFAULT_CACHE_MINUTES, PlaybackPrefs(context).cacheMinutes)
    }

    @Test
    fun `normalize and label are pure`() {
        assertEquals(2, PlaybackPrefs.normalizeCacheMinutes(2))
        assertEquals(0, PlaybackPrefs.normalizeCacheMinutes(0))
        assertEquals(PlaybackPrefs.DEFAULT_CACHE_MINUTES, PlaybackPrefs.normalizeCacheMinutes(-1))
        assertEquals(PlaybackPrefs.DEFAULT_CACHE_MINUTES, PlaybackPrefs.normalizeCacheMinutes(99))
        assertEquals("2 分钟", PlaybackPrefs.cacheLabel(2))
        assertEquals("无限制", PlaybackPrefs.cacheLabel(0))
        assertEquals("无限制", PlaybackPrefs.cacheLabel(-3))
    }

    @Test
    fun `decode preference defaults to auto and round-trips`() {
        assertEquals("AUTO", PlaybackPrefs(context).decodePreference)
        PlaybackPrefs(context).chooseDecodePreference("MPV")
        assertEquals("MPV", PlaybackPrefs(context).decodePreference)
        PlaybackPrefs(context).chooseDecodePreference("MEDIA3")
        assertEquals("MEDIA3", PlaybackPrefs(context).decodePreference)
        // 白名单外的值落回默认档。
        PlaybackPrefs(context).chooseDecodePreference("bogus")
        assertEquals("AUTO", PlaybackPrefs(context).decodePreference)
    }

    @Test
    fun `legacy five-tier decode preferences migrate to three tiers`() {
        val sp = context.getSharedPreferences("dv_playback", Context.MODE_PRIVATE)
        // 旧 mpv 子档（embed / GL / 软解）都归到 MPV：硬解 / 软解按设备能力自动切换。
        for (legacy in listOf("MPV_EMBED", "MPV_GL", "MPV_SOFT")) {
            sp.edit().putString("decode_preference", legacy).commit()
            assertEquals("MPV", PlaybackPrefs(context).decodePreference)
            // 读到即迁移写回：存储收敛到新枚举名。
            assertEquals("MPV", sp.getString("decode_preference", null))
        }
        // Media3 与 AUTO 意图原样保留。
        sp.edit().putString("decode_preference", "MEDIA3").commit()
        assertEquals("MEDIA3", PlaybackPrefs(context).decodePreference)
        assertEquals("MEDIA3", sp.getString("decode_preference", null))
        sp.edit().putString("decode_preference", "AUTO").commit()
        assertEquals("AUTO", PlaybackPrefs(context).decodePreference)
        // 非法值回默认 AUTO。
        sp.edit().putString("decode_preference", "bogus").commit()
        assertEquals("AUTO", PlaybackPrefs(context).decodePreference)
        assertEquals("AUTO", sp.getString("decode_preference", null))
    }

    @Test
    fun `migrate decode preference is pure`() {
        assertEquals("MPV", PlaybackPrefs.migrateDecodePreference("MPV_EMBED"))
        assertEquals("MPV", PlaybackPrefs.migrateDecodePreference("MPV_GL"))
        assertEquals("MPV", PlaybackPrefs.migrateDecodePreference("MPV_SOFT"))
        assertEquals("MPV", PlaybackPrefs.migrateDecodePreference("MPV"))
        assertEquals("MEDIA3", PlaybackPrefs.migrateDecodePreference("MEDIA3"))
        assertEquals("AUTO", PlaybackPrefs.migrateDecodePreference("AUTO"))
        assertEquals("AUTO", PlaybackPrefs.migrateDecodePreference(null))
        assertEquals("AUTO", PlaybackPrefs.migrateDecodePreference("bogus"))
    }
}
