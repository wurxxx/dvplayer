package com.dvplayer.player.media3

import android.content.Context
import android.os.Handler
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import java.util.ArrayList

/**
 * 归一化前保留下来的 Dolby Vision 源信息，挂在 `Format.customData` 上。
 *
 * Media3 1.11 的 `MatroskaExtractor` 把带 `dvcC/dvvC` 的轨道标成
 * `video/dolby-vision` + `dvhe.07.06` 之类的 codec 字符串；一旦归一化为基础层
 * HEVC/AVC/AV1，MIME 和 codecs 都不再带 DV 标记，输出标签就靠这里还原。
 */
data class DolbyVisionSourceInfo(
    val profile: Int?,
    val codecString: String?,
    val sampleMimeType: String?,
)

/**
 * Dolby Vision 轨道的基础层归一化（纯函数，JVM 单测钉住）。
 *
 * 平台 MediaCodec 的 DV 解码器只覆盖部分 profile（手机 / 多数盒子只有
 * profile 5 / 8，甚至完全没有），而 Media3 1.11.1 在显示端不支持 DV 时只把
 * profile 8 的替代解码器映射到 `video/hevc`，profile 5（常量 32）与 profile 7
 * （常量 128）拿不到解码器，视频轨不会被选中，表现是一直 BUFFERING / 黑屏。
 *
 * 这里按 codec 字符串前缀把 DV 轨道还原成基础层编码格式：保留宽高、色彩信息、
 * 初始化数据，只替换 `sampleMimeType` 并清空 `codecs`，让普通硬解解码器接管
 * 基础层（P5 的 BL 是 IPTPQc2，显示端只看到普通 HEVC；P7 / P8 的 BL 是
 * HDR10 兼容层）。
 *
 * P5 归一化后的已知画质差异：P5（dvhe.05）的基础层使用 IPTPQc2 色彩空间且
 * 没有 HDR10 兼容层，归一化为普通 HEVC 后由显示端直接输出基础层，画质与色彩
 * 可能与原 DV 渲染有差异；P7 / P8 自带 HDR10 兼容层，归一化后观感与原 DV 接近。
 * 这是归一化「先能播」优先于「画质完全一致」的已知取舍。
 */
object DolbyVisionFormats {

    private val DV_PREFIXES = setOf("dvhe", "dvh1", "dvav", "dva1", "dav1")

    /**
     * 需要归一化时返回基础层 [Format]，否则返回 null（保持原格式）。
     *
     * @param displaySupportsDolbyVision 显示端是否声明支持 Dolby Vision
     *   （与 Media3 的 `doesDisplaySupportDolbyVision` 同口径：默认屏 HDR 类型
     *   是否包含 `HDR_TYPE_DOLBY_VISION`）。显示端支持时保留 P5 / P8 的 DV
     *   直出路径；P7 是双轨增强层，平台 DV 解码器普遍不支持，且 Media3 1.11
     *   的替代解码器映射没有 profile 7，仍然归一化到基础层。
     */
    fun normalizeForBaseLayer(
        format: Format,
        displaySupportsDolbyVision: Boolean,
    ): Format? {
        val baseMime = baseLayerMimeType(format) ?: return null
        val profile = dvProfile(format)
        if (displaySupportsDolbyVision && profile != 7) return null
        val source = sourceInfo(format)
            ?: DolbyVisionSourceInfo(
                profile = profile,
                codecString = format.codecs,
                sampleMimeType = format.sampleMimeType,
            )
        return format.buildUpon()
            .setSampleMimeType(baseMime)
            .setCodecs(null)
            .setCustomData(source)
            .build()
    }

    /** 从 codec 字符串前缀判断基础层编码；不是 DV 或前缀未知时返回 null。 */
    fun baseLayerMimeType(format: Format): String? {
        if (!isDolbyVision(format)) return null
        return when (codecPrefix(format)) {
            "dvhe", "dvh1" -> MimeTypes.VIDEO_H265
            "dvav", "dva1" -> MimeTypes.VIDEO_H264
            "dav1" -> MimeTypes.VIDEO_AV1
            else -> null
        }
    }

    /** 是否 Dolby Vision 轨道：MIME 为 `video/dolby-vision` 或 codecs 是 DV 前缀。 */
    fun isDolbyVision(format: Format): Boolean =
        format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
            codecPrefix(format) in DV_PREFIXES

    /** 取 DV profile：`dvhe.05.06` → 5、`dvh1.08.06` → 8、`dav1.10.06` → 10。 */
    fun dvProfile(format: Format): Int? {
        (format.customData as? DolbyVisionSourceInfo)?.let { return it.profile }
        return dvProfileOfCodecString(format.codecs)
    }

    fun dvProfileOfCodecString(codecs: String?): Int? {
        val parts = codecs?.trim()?.lowercase()?.split('.') ?: return null
        if (parts.size < 2 || parts[0] !in DV_PREFIXES) return null
        return parts[1].toIntOrNull()
    }

    /**
     * 取轨道的 Dolby Vision 源信息：归一化过的格式从 `customData` 取，
     * 原始 DV 格式从 MIME / codecs 现算，非 DV 返回 null。
     */
    fun sourceInfo(format: Format): DolbyVisionSourceInfo? {
        (format.customData as? DolbyVisionSourceInfo)?.let { return it }
        if (!isDolbyVision(format)) return null
        return DolbyVisionSourceInfo(
            profile = dvProfile(format),
            codecString = format.codecs,
            sampleMimeType = format.sampleMimeType,
        )
    }

    private fun codecPrefix(format: Format): String? =
        format.codecs?.trim()?.lowercase()?.substringBefore('.', "")?.ifEmpty { null }
}

/**
 * 带基础层归一化的视频渲染器：只改传给 `MediaCodecVideoRenderer` 的格式，
 * 其余选轨、解码器回退、Surface 输出全部沿用 Media3 原实现。
 */
@UnstableApi
internal class DolbyVisionBaseLayerVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val displaySupportsDolbyVision: () -> Boolean,
) : MediaCodecVideoRenderer(builder) {

    private fun normalize(format: Format): Format =
        DolbyVisionFormats.normalizeForBaseLayer(format, displaySupportsDolbyVision()) ?: format

    override fun supportsFormat(selector: MediaCodecSelector, format: Format): Int =
        super.supportsFormat(selector, normalize(format))

    override fun getDecoderInfos(
        selector: MediaCodecSelector,
        format: Format,
        secureDecoderRequired: Boolean,
    ): List<MediaCodecInfo> =
        super.getDecoderInfos(selector, normalize(format), secureDecoderRequired)

    override fun onInputFormatChanged(formatHolder: FormatHolder): DecoderReuseEvaluation? {
        val format = formatHolder.format
        if (format != null) {
            val normalized = DolbyVisionFormats.normalizeForBaseLayer(
                format,
                displaySupportsDolbyVision(),
            )
            if (normalized != null) {
                formatHolder.format = normalized
                Log.i(
                    TAG,
                    "DV 归一化为基础层: ${format.codecs ?: format.sampleMimeType} → " +
                        "${normalized.sampleMimeType}",
                )
            }
        }
        return super.onInputFormatChanged(formatHolder)
    }

    private companion object {
        const val TAG = "DvMedia3"
    }
}

/**
 * 把 `buildVideoRenderers` 放进 `out` 的默认 `MediaCodecVideoRenderer` 换成
 * [DolbyVisionBaseLayerVideoRenderer]，其余渲染器（音频扩展等）原样保留。
 */
@UnstableApi
internal fun replaceWithDolbyVisionRenderer(
    context: Context,
    mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    allowedJoiningTimeMs: Long,
    out: ArrayList<Renderer>,
    codecAdapterFactory: MediaCodecAdapter.Factory,
    displaySupportsDolbyVision: () -> Boolean,
) {
    val index = out.indexOfFirst { it is MediaCodecVideoRenderer }
    if (index < 0) return
    val builder = MediaCodecVideoRenderer.Builder(context)
        .setCodecAdapterFactory(codecAdapterFactory)
        .setMediaCodecSelector(mediaCodecSelector)
        .setAllowedJoiningTimeMs(allowedJoiningTimeMs)
        .setEnableDecoderFallback(enableDecoderFallback)
        .setEventHandler(eventHandler)
        .setEventListener(eventListener)
        .setMaxDroppedFramesToNotify(50)
    out[index] = DolbyVisionBaseLayerVideoRenderer(builder, displaySupportsDolbyVision)
}
