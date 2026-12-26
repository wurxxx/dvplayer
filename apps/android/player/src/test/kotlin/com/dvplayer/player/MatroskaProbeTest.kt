package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatroskaProbeTest {

    private val ebml = bytes(0x1A, 0x45, 0xDF, 0xA3, 0x84, 0x42, 0x86, 0x81, 0x01)

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArray(parts.sumOf { it.size })
        var p = 0
        for (part in parts) {
            part.copyInto(out, p)
            p += part.size
        }
        return out
    }

    /** SeekHead 带一条 Seek（SeekID = [id]）。SeekHead 长度用 1 字节 vint（< 127）。 */
    private fun seekHead(id: Int): ByteArray {
        val seekId = concat(
            bytes(0x53, 0xAB, 0x84),
            bytes((id shr 24) and 0xFF, (id shr 16) and 0xFF, (id shr 8) and 0xFF, id and 0xFF),
        )
        val seekPos = bytes(0x53, 0xAC, 0x81, 0x00)
        val seek = concat(bytes(0x4D, 0xBB, 0x80 or (seekId.size + seekPos.size)), seekId, seekPos)
        return concat(bytes(0x11, 0x4D, 0x9B, 0x74, 0x80 or seek.size), seek)
    }

    private fun segment(body: ByteArray): ByteArray {
        val n = body.size
        // 3 字节 size vint：首字节标记位是 bit5（0x20），形如 0b001_xxxxx。
        val size = bytes(0x20 or ((n shr 16) and 0x1F), (n shr 8) and 0xFF, n and 0xFF)
        return concat(ebml, bytes(0x18, 0x53, 0x80, 0x67), size, body)
    }

    private fun elem(id: Int, body: ByteArray): ByteArray {
        val idBytes = when {
            id > 0xFFFFFF -> bytes(
                (id shr 24) and 0xFF, (id shr 16) and 0xFF,
                (id shr 8) and 0xFF, id and 0xFF,
            )
            id > 0xFFFF -> bytes((id shr 16) and 0xFF, (id shr 8) and 0xFF, id and 0xFF)
            id > 0xFF -> bytes((id shr 8) and 0xFF, id and 0xFF)
            else -> bytes(id)
        }
        require(body.size < 127)
        return concat(idBytes, bytes(0x80 or body.size), body)
    }

    private fun uintElem(id: Int, value: Int) = elem(id, bytes(value))

    private fun asciiElem(id: Int, value: String) = elem(id, value.toByteArray(Charsets.US_ASCII))

    private fun trackEntry(type: Int, codecId: String) =
        elem(0xAE, concat(uintElem(0x83, type), asciiElem(0x86, codecId)))

    /** Segment size 用未知长度（全 1）：视作头部被截断、不能判断结尾。 */
    private fun openSegment(body: ByteArray): ByteArray =
        concat(ebml, bytes(0x18, 0x53, 0x80, 0x67, 0xFF), body)

    @Test
    fun `SeekHead 指向 Cues 时返回 true`() {
        val data = segment(concat(seekHead(0x1C53BB6B), bytes(0x1F, 0x43, 0xB6, 0x75, 0x80)))
        assertEquals(true, MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `SeekHead 只有自引用没有 Cues 时返回 false`() {
        val data = segment(concat(seekHead(0x114D9B74), bytes(0x1F, 0x43, 0xB6, 0x75, 0x80)))
        assertEquals(false, MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `顶层直接出现 Cues 时返回 true`() {
        val data = segment(bytes(0x1C, 0x53, 0xBB, 0x6B, 0x80))
        assertEquals(true, MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `非 EBML 文件返回 null（hasCues）并确认非 Matroska`() {
        val mp4 = bytes(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70)
        assertNull(MatroskaProbe.hasCues(mp4, mp4.size))
        assertEquals(false, MatroskaProbe.probeHeader(mp4, mp4.size).isMatroska)
        assertNull(MatroskaProbe.probeHeader(mp4, mp4.size).hasCues)
    }

    @Test
    fun `空数据返回 null`() {
        assertNull(MatroskaProbe.hasCues(ByteArray(0), 0))
    }

    @Test
    fun `Cluster 之后的顶层 Cues 不再扫描：首个 Cluster 未见 SeekHead 即缺索引`() {
        // Media3 只认 SeekHead 指向的 Cues；SeekHead 只出现在前面 Level 1 元素里，
        // 扫到 Cluster 还没见 SeekHead 就已是 Unseekable，无需把整段扫完。
        val cluster = bytes(0x1F, 0x43, 0xB6, 0x75, 0x81, 0x00)
        val cues = bytes(0x1C, 0x53, 0xBB, 0x6B, 0x80)
        val data = openSegment(concat(cluster, cues))
        assertEquals(false, MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `大文件头部超过 256KB 且 SeekHead 无 Cues 时判缺索引`() {
        // 模拟真实 MKV：Segment 用未知长度（8 字节全 1，声明长度远超
        // HEAD_BYTES），SeekHead 完整但不含 Cues；结论在读完 SeekHead 时已得出。
        val head = concat(seekHead(0x114D9B74), bytes(0x1F, 0x43, 0xB6, 0x75, 0x88))
        val big = ByteArray(300 * 1024)
        val data = concat(ebml, bytes(0x18, 0x53, 0x80, 0x67, 0xFF), head, big)
        assertEquals(false, MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `大文件头部超过 256KB 且无 SeekHead 时扫到 Cluster 判缺索引`() {
        val big = ByteArray(300 * 1024)
        val data = openSegment(concat(bytes(0x1F, 0x43, 0xB6, 0x75, 0x88), big))
        assertEquals(false, MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `SeekHead 完整但没有 Cues 条目时即使紧跟 Cluster 也判缺索引`() {
        val data = openSegment(concat(seekHead(0x114D9B74), bytes(0x1F, 0x43, 0xB6, 0x75, 0x80)))
        val info = MatroskaProbe.probeHeader(data, data.size)
        assertEquals(true, info.isMatroska)
        assertEquals(false, info.hasCues)
    }

    @Test
    fun `头部截断在 SeekHead 之前时 Cues 未知返回 null 而不是 false`() {
        // Tracks 元素体积超过头部缓冲：SeekHead 可能在其后，不能判缺索引。
        val big = ByteArray(300 * 1024)
        val data = openSegment(concat(bytes(0x16, 0x54, 0xAE, 0x86, 0x88), big))
        assertNull(MatroskaProbe.hasCues(data, data.size))
    }

    @Test
    fun `头部只有 EBML 时容器保守按 Matroska、索引按未知返回 null`() {
        val info = MatroskaProbe.probeHeader(ebml, ebml.size)
        assertEquals(true, info.isMatroska)
        assertNull(info.hasCues)
    }

    @Test
    fun `读不到文件时 probeInfo 返回未知`() {
        val info = MatroskaProbe.probeInfo("__dvplayer_no_such_file__.mkv")
        assertNull(info.isMatroska)
        assertNull(info.hasCues)
    }

    @Test
    fun `Tracks 解析视频编码与字幕轨`() {
        val tracks = elem(
            0x1654AE6B,
            concat(
                trackEntry(1, "V_MPEGH/ISO/HEVC"),
                trackEntry(2, "A_AAC"),
                trackEntry(17, "S_TEXT/UTF8"),
            ),
        )
        val data = segment(
            concat(seekHead(0x1C53BB6B), tracks, bytes(0x1F, 0x43, 0xB6, 0x75, 0x80)),
        )
        val info = MatroskaProbe.probeHeader(data, data.size)
        assertEquals(true, info.hasCues)
        assertEquals("hevc", info.videoCodec)
        assertTrue(info.hasSubtitleTracks)
    }

    @Test
    fun `Tracks 无字幕轨时 hasSubtitleTracks 为 false`() {
        val tracks = elem(
            0x1654AE6B,
            concat(
                trackEntry(1, "V_MPEG4/ISO/AVC"),
                trackEntry(2, "A_AAC"),
            ),
        )
        val data = segment(concat(seekHead(0x1C53BB6B), tracks))
        val info = MatroskaProbe.probeHeader(data, data.size)
        assertEquals("h264", info.videoCodec)
        assertFalse(info.hasSubtitleTracks)
    }

    @Test
    fun `本地文件走 probeInfo 能识别 MKV 与索引`() {
        val data = segment(concat(seekHead(0x1C53BB6B), bytes(0x1F, 0x43, 0xB6, 0x75, 0x80)))
        val f = java.io.File.createTempFile("dvprobe-", ".mkv")
        try {
            f.writeBytes(data)
            val info = MatroskaProbe.probeInfo(f.absolutePath)
            assertEquals(true, info.isMatroska)
            assertEquals(true, info.hasCues)
        } finally {
            f.delete()
        }
    }
}
