package com.dvplayer.player.media3

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 确认自带 FFmpeg 音频渲染器进入了 `player-media3` 编译产物（设备无 AC3/EAC3/
 * DTS/TrueHD 解码器时 Media3 靠它软解成 PCM）。APK 是否带 `libffmpegJNI.so` 由
 * 构建脚本拷贝 `player-media3-ffmpeg/src/main/jniLibs` 负责（见 docs/M2-ANDROID.md）。
 */
class Media3FfmpegAudioRendererTest {

    @Test
    fun `FFmpeg 音频渲染器类可加载`() {
        val clazz = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer")
        assertTrue(clazz.name.endsWith("FfmpegAudioRenderer"))
    }
}
