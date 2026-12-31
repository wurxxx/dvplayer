package com.dvplayer.player

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Matroska（MKV）索引探测：判断片源在 Media3 下能不能 seek。
 *
 * Media3（1.11.x）的 `MatroskaExtractor` 只有在 `SeekHead` 能指到 `Cues` 时才建
 * 可 seek 的 `SeekMap`（`maybePrepareSeekMap` 只认 `SeekHead` 设进来的
 * `cuesContentPosition`；不提供 `Id3Peeker` / `seekForCues` 时片尾 Cues 不会被
 * 发现）。缺 `Cues` 时给 `SeekMap.Unseekable`，`ProgressiveMediaPeriod.seekToUs`
 * 对不可 seek 的片源直接 `return 0` —— 每次快进 / 快退都静默回到片头（discontinuity
 * reason=2 → 0）。mpv 不依赖 Cues，按文件大小估算关键帧位置，所以这类片源交 mpv
 * 播没问题。
 *
 * [hasCues] 读文件头：EBML → Segment → 顶层元素里的 `SeekHead` 有没有 `Cues`
 * 条目（或顶层直接出现 `Cues`）。[isMatroska] 区分「确认非 Matroska」与「读不到
 * 头部 / 未知」：前者 false，后者 null，调用方保守按 mpv 优先。
 */
object MatroskaProbe {

    private const val TAG = "DvMatroska"

    private const val ID_EBML = 0x1A45DFA3
    private const val ID_SEGMENT = 0x18538067
    private const val ID_SEEK_HEAD = 0x114D9B74
    private const val ID_SEEK = 0x4DBB
    private const val ID_SEEK_ID = 0x53AB
    private const val ID_CLUSTER = 0x1F43B675
    private const val ID_CUES = 0x1C53BB6B
    private const val ID_TRACKS = 0x1654AE6B
    private const val ID_TRACK_ENTRY = 0xAE
    private const val ID_TRACK_TYPE = 0x83
    private const val ID_CODEC_ID = 0x86

    /** 顶层元素 ID 文本（探测结果里给路由用）。 */
    const val KIND_MATROSKA = "matroska"
    const val KIND_OTHER = "other"

    /**
     * 探测结果：[isMatroska] = true = 确认 Matroska（EBML）；false = 确认非
     * Matroska（MP4 / TS 等）；null = 读取失败 / 数据不足（未知，保守按 mpv 优先）。
     * [hasCues] = true / false / null（null = 头部不够 / 被截断 / 读不动，无法判断
     * Media3 能否 seek）。
     */
    data class Info(
        val isMatroska: Boolean?,
        val hasCues: Boolean?,
        /** Tracks 里是否有字幕轨（TrackType=17）；本地源没有媒体库轨道元数据时靠它路由。 */
        val hasSubtitleTracks: Boolean = false,
        /** Tracks 里主视频轨的归一编码名（如 `hevc` / `h264`）；读不到为 null。 */
        val videoCodec: String? = null,
    )

    /** 只读头部这么多字节：EBML / Segment / SeekHead / Info / Tracks 都在这里。 */
    private const val HEAD_BYTES = 256 * 1024

    /**
     * 探测结果：`true` = 有 Cues（Media3 可 seek）；`false` = 缺 Cues
     * （Media3 上快进会回片头）；`null` = 不是 Matroska 或读不到，不下结论。
     */
    fun probe(
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        allowSelfSigned: Boolean = true,
    ): Boolean? {
        val info = probeInfo(url, headers, allowSelfSigned)
        return if (info.isMatroska == true) info.hasCues else null
    }

    /**
     * 判断这段头部字节里有没有 Cues 索引。不是 EBML（不以 1A45DFA3 开头）或
     * 顶层不是 Segment 时返回 null。
     */
    internal fun hasCues(buf: ByteArray, len: Int): Boolean? = probeHeader(buf, len).hasCues

    /**
     * 读头部字节：是 EBML + Segment 开头 → `Info(true, hasCues)`；明确不是 EBML
     * （MP4 的 ftyp、MPEG-TS 的 0x47 同步字节等）→ `Info(false, null)`；头部太短 /
     * 读不出 → `Info(null, null)`（未知，调用方保守按 mpv 优先）。
     */
    internal fun probeHeader(buf: ByteArray, len: Int): Info {
        if (len < 4) return Info(null, null)
        val ebml = readId(buf, 0, len)
        if (ebml == null || ebml.first != ID_EBML) return Info(false, null)
        val afterEbml = skipElement(buf, 0, len) ?: return Info(true, null)
        val seg = readId(buf, afterEbml, len) ?: return Info(true, null)
        if (seg.first != ID_SEGMENT) return Info(true, null)
        val tracks = scanTracks(buf, len, seg)
        return Info(
            isMatroska = true,
            hasCues = scanCues(buf, len, seg),
            hasSubtitleTracks = tracks.hasSubtitleTracks,
            videoCodec = tracks.videoCodec,
        )
    }

    private data class TrackScan(
        val hasSubtitleTracks: Boolean = false,
        val videoCodec: String? = null,
    )

    /**
     * 扫 Segment 顶层元素找 Tracks（通常在第一个 Cluster 之前）。只读轨道类型与
     * 编码，用于本地源缺媒体库元数据时补 `hasSubtitles` / `videoCodec`。
     */
    private fun scanTracks(buf: ByteArray, len: Int, seg: Pair<Int, Int>): TrackScan {
        val segSize = readVint(buf, seg.second, len) ?: return TrackScan()
        var p = segSize.second
        var guard = 0
        while (p < len) {
            if (guard++ >= 64) return TrackScan()
            val id = readId(buf, p, len) ?: return TrackScan()
            val size = readVint(buf, id.second, len) ?: return TrackScan()
            val bodyStart = size.second
            if (id.first == ID_CLUSTER) return TrackScan()
            if (size.first < 0) return TrackScan()
            val bodyEndLong = bodyStart.toLong() + size.first
            if (bodyEndLong > len || bodyEndLong <= p) return TrackScan()
            if (id.first == ID_TRACKS) {
                return parseTracks(buf, bodyStart, bodyEndLong.toInt())
            }
            p = bodyEndLong.toInt()
        }
        return TrackScan()
    }

    private fun parseTracks(buf: ByteArray, start: Int, end: Int): TrackScan {
        var hasSubtitles = false
        var videoCodec: String? = null
        var i = start
        var guard = 0
        while (i < end && guard++ < 64) {
            val id = readId(buf, i, end) ?: break
            val size = readVint(buf, id.second, end) ?: break
            val bodyStart = size.second
            if (size.first < 0) break
            val bodyEndLong = bodyStart.toLong() + size.first
            if (bodyEndLong > end || bodyEndLong <= i) break
            if (id.first == ID_TRACK_ENTRY) {
                val entry = parseTrackEntry(buf, bodyStart, bodyEndLong.toInt())
                if (entry.first) hasSubtitles = true
                if (videoCodec == null) videoCodec = entry.second
            }
            i = bodyEndLong.toInt()
        }
        return TrackScan(hasSubtitles, videoCodec)
    }

    /** @return (是否字幕轨, 视频轨归一编码名或 null) */
    private fun parseTrackEntry(buf: ByteArray, start: Int, end: Int): Pair<Boolean, String?> {
        var trackType: Long? = null
        var codecId: String? = null
        var i = start
        var guard = 0
        while (i < end && guard++ < 64) {
            val id = readId(buf, i, end) ?: break
            val size = readVint(buf, id.second, end) ?: break
            val bodyStart = size.second
            if (size.first < 0) break
            val bodyEndLong = bodyStart.toLong() + size.first
            if (bodyEndLong > end || bodyEndLong <= i) break
            val bodyEnd = bodyEndLong.toInt()
            when (id.first) {
                ID_TRACK_TYPE -> if (bodyEnd > bodyStart) {
                    var v = 0L
                    for (k in bodyStart until bodyEnd) v = (v shl 8) or (buf[k].toLong() and 0xFF)
                    trackType = v
                }
                ID_CODEC_ID -> codecId = String(buf, bodyStart, bodyEnd - bodyStart, Charsets.US_ASCII).trim()
            }
            i = bodyEnd
        }
        return when (trackType) {
            1L -> false to mapVideoCodec(codecId)
            17L -> true to null
            else -> false to null
        }
    }

    private fun mapVideoCodec(codecId: String?): String? {
        val c = codecId?.trim()?.uppercase().orEmpty()
        if (c.isEmpty()) return null
        return when {
            c.startsWith("V_MPEGH/ISO/HEVC") || c.contains("HEVC") || c.contains("H265") -> "hevc"
            c.startsWith("V_MPEG4/ISO/AVC") || c.contains("H264") || c.contains("AVC") -> "h264"
            c == "V_VP8" -> "vp8"
            c == "V_VP9" -> "vp9"
            c == "V_AV1" -> "av1"
            c.startsWith("V_MPEG2") -> "mpeg2"
            c.startsWith("V_MPEG4/ISO") || c.startsWith("V_MPEG4/") -> "mpeg4"
            else -> null
        }
    }

    /**
     * 从 Segment 的 body 起点开始扫顶层元素，看 Media3 能不能建可 seek 的
     * SeekMap。Media3 的 MatroskaExtractor 只认 SeekHead 里指向 Cues 的条目
     * （`cuesContentPosition`，见 1.11.x `maybePrepareSeekMap`）：
     * - 顶层出现 Cues，或 SeekHead 有 Cues 条目 → true；
     * - SeekHead 完整且没有任何 Cues 条目 → false（Media3 会建 SeekMap.Unseekable）；
     * - 扫到首个 Cluster 还没见 SeekHead（SeekHead 只可能在前面的 Level 1 元素里）
     *   → false；
     * - 头部截断 / 元素长度读不动，还没到能下结论的位置 → null（未知，不能误判成
     *   「缺索引」）。
     */
    private fun scanCues(buf: ByteArray, len: Int, seg: Pair<Int, Int>): Boolean? {
        val segSize = readVint(buf, seg.second, len) ?: return null
        val start = segSize.second
        var p = start
        var guard = 0
        while (p < len) {
            if (guard++ >= 64) return null
            val id = readId(buf, p, len) ?: return null
            val size = readVint(buf, id.second, len) ?: return null
            val bodyStart = size.second
            if (id.first == ID_CUES) return true
            if (id.first == ID_CLUSTER) return false
            if (id.first == ID_SEEK_HEAD) {
                if (size.first < 0) {
                    return if (seekHeadHasCues(buf, bodyStart, len)) true else null
                }
                val bodyEndLong = bodyStart.toLong() + size.first
                if (bodyEndLong > len) return null
                return seekHeadHasCues(buf, bodyStart, bodyEndLong.toInt())
            }
            if (size.first < 0) return null
            val bodyEndLong = bodyStart.toLong() + size.first
            if (bodyEndLong > len) return null
            if (bodyEndLong <= p) return null
            p = bodyEndLong.toInt()
        }
        return null
    }

    /**
     * 探测片源容器（MKV / 其它）与 Cues 索引。返回 [Info]；读不到 / 网络失败时
     * `Info(null, null)`（路由按未知保守处理）。[probe] 是兼容旧口径的布尔版。
     */
    fun probeInfo(
        url: String,
        headers: List<Pair<String, String>> = emptyList(),
        allowSelfSigned: Boolean = true,
    ): Info {
        return try {
            if (!url.contains("://")) {
                val f = File(url).takeIf { it.isFile } ?: return Info(null, null)
                RandomAccessFile(f, "r").use { raf ->
                    val n = minOf(raf.length(), HEAD_BYTES.toLong()).toInt()
                    val buf = ByteArray(n)
                    raf.readFully(buf)
                    probeHeader(buf, n)
                }
            } else {
                val conn = openConn(url, headers, allowSelfSigned)
                try {
                    conn.setRequestProperty("Range", "bytes=0-${HEAD_BYTES - 1}")
                    val code = conn.responseCode
                    if (code != 206 && code != 200) {
                        Log.w(TAG, "探测失败：HTTP $code $url")
                        return Info(null, null)
                    }
                    val buf = ByteArray(HEAD_BYTES)
                    var done = 0
                    conn.inputStream.use { input ->
                        while (done < HEAD_BYTES) {
                            val r = input.read(buf, done, HEAD_BYTES - done)
                            if (r <= 0) break
                            done += r
                        }
                    }
                    probeHeader(buf, done)
                } finally {
                    conn.disconnect()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "探测失败：$url", t)
            Info(null, null)
        }
    }

    /** 在 SeekHead 的内容里找 `SeekID == ID_CUES` 的条目。 */
    private fun seekHeadHasCues(buf: ByteArray, start: Int, end: Int): Boolean {
        var i = start
        while (i < end) {
            val id = readId(buf, i, end) ?: return false
            val size = readVint(buf, id.second, end) ?: return false
            val bodyStart = size.second
            val bodyEnd = minOf(end.toLong(), bodyStart.toLong() + size.first).toInt()
            if (id.first == ID_SEEK && seekEntryHasCues(buf, bodyStart, bodyEnd)) return true
            if (bodyEnd <= i) return false
            i = bodyEnd
        }
        return false
    }

    private fun seekEntryHasCues(buf: ByteArray, start: Int, end: Int): Boolean {
        var i = start
        while (i < end) {
            val id = readId(buf, i, end) ?: return false
            val size = readVint(buf, id.second, end) ?: return false
            val bodyStart = size.second
            val bodyEnd = minOf(end.toLong(), bodyStart.toLong() + size.first).toInt()
            if (id.first == ID_SEEK_ID && bodyEnd - bodyStart >= 4) {
                val v = ((buf[bodyStart].toInt() and 0xFF) shl 24) or
                    ((buf[bodyStart + 1].toInt() and 0xFF) shl 16) or
                    ((buf[bodyStart + 2].toInt() and 0xFF) shl 8) or
                    (buf[bodyStart + 3].toInt() and 0xFF)
                if (v == ID_CUES) return true
            }
            if (bodyEnd <= i) return false
            i = bodyEnd
        }
        return false
    }

    /** 跳过 EBML 头元素（ID + size vint + body）。 */
    private fun skipElement(buf: ByteArray, at: Int, len: Int): Int? {
        val id = readId(buf, at, len) ?: return null
        val size = readVint(buf, id.second, len) ?: return null
        val next = size.second.toLong() + size.first
        return if (size.first < 0 || next > len) null else next.toInt()
    }

    /**
     * 读 EBML 元素 ID（1~4 字节），返回 (id, nextOffset)。
     * ID 的 vint 高位是标记位，不参与数值合并（直接按原字节拼成整数）。
     */
    private fun readId(buf: ByteArray, at: Int, len: Int): Pair<Int, Int>? {
        if (at >= len) return null
        val b = buf[at].toInt() and 0xFF
        if (b == 0) return null
        var n = 1
        var mask = 0x80
        while ((b and mask) == 0) {
            mask = mask shr 1
            n++
        }
        if (n > 4 || at + n > len) return null
        var v = 0
        for (k in 0 until n) v = (v shl 8) or (buf[at + k].toInt() and 0xFF)
        return v to (at + n)
    }

    /**
     * 读 EBML size vint，返回 (值, nextOffset)。全 1 表示未知长度（返回 -1）。
     */
    private fun readVint(buf: ByteArray, at: Int, len: Int): Pair<Long, Int>? {
        if (at >= len) return null
        val b = buf[at].toInt() and 0xFF
        if (b == 0) return null
        var n = 1
        var mask = 0x80
        while ((b and mask) == 0) {
            mask = mask shr 1
            n++
        }
        if (n > 8 || at + n > len) return null
        var v = (b and ((1 shl (8 - n)) - 1)).toLong()
        for (k in 1 until n) v = (v shl 8) or (buf[at + k].toLong() and 0xFF)
        val allOnes = v == (1L shl (7 * n)) - 1
        return (if (allOnes) -1L else v) to (at + n)
    }

    private fun openConn(
        url: String,
        headers: List<Pair<String, String>>,
        allowSelfSigned: Boolean,
        timeoutMs: Int = 5_000,
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (name, value) -> setRequestProperty(name, value) }
            if (allowSelfSigned && this is HttpsURLConnection) {
                sslSocketFactory = trustAllSslSocketFactory
                hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
        }

    private val trustAllManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val trustAllSslSocketFactory: javax.net.ssl.SSLSocketFactory by lazy {
        SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
        }.socketFactory
    }
}
