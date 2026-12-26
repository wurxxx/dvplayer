package com.dvplayer.app.tv

import com.dvplayer.core.SubtitleTrack
import com.dvplayer.data.TrackLabels
import com.dvplayer.player.TrackInfo
import com.dvplayer.player.TrackKind
import com.dvplayer.ui.tv.TvTrack

/**
 * 服务端外挂字幕的面板行合成规则（纯逻辑，可单测）。
 *
 * 与手机端 `ExternalSubtitleRules`（app-phone）同口径：外挂字幕轨不在内核
 * track-list 里（sub-add 之后才会出现），字幕面板要靠播放源的流表
 * （`PlaySource.subtitleStreams`）合成出行来；内核报出 sub-add 进去的轨
 * （`external-filename` 就是直链）后由内核行承担，不再重复合成。
 *
 * TV 侧此前缺这套接线：字幕以「外挂文件」形态存在的片源（NAS 侧车 .srt /
 * .ass 等），字幕面板永远「当前片源没有可用轨道」、字幕也永不加载。本对象
 * 与 [TvPlaybackSession] 的合成行 / sub-add 接线补齐这块。
 */
internal object TvExternalSubtitles {

    /** 外挂字幕面板行 id 前缀；[TvPlaybackSession.selectTrack] 凭它区分 addSubtitle 与 sid 选轨。 */
    const val ID_PREFIX = "external:"

    /** subtitleStreams 第 [streamIndex] 条的外挂字幕面板行 id。 */
    fun trackId(streamIndex: Int): String = "$ID_PREFIX$streamIndex"

    /** 面板行 id 解析出的 subtitleStreams 下标；非外挂行返回 null。 */
    fun streamIndex(id: String): Int? =
        if (id.startsWith(ID_PREFIX)) id.removePrefix(ID_PREFIX).toIntOrNull() else null

    /**
     * 面板里点中的字幕行对应的服务端外挂直链：
     * - `external:<n>` 合成行 → subtitleStreams[n].url；
     * - 内核已报出的外挂轨（mpv `external-filename` / Media3 SubtitleConfiguration id）→ 直链。
     * 内嵌轨 / 关字幕 / 无效下标返回 null。
     */
    fun urlForSelection(
        id: String,
        tracks: List<TrackInfo>,
        streams: List<SubtitleTrack>,
    ): String? {
        val index = streamIndex(id)
        if (index != null) return streams.getOrNull(index)?.url?.takeIf { it.isNotBlank() }
        return tracks.firstOrNull { it.kind == TrackKind.SUB && it.id == id }
            ?.externalFilename?.takeIf { it.isNotBlank() }
    }

    /**
     * 可合成面板行的外挂字幕轨：`isExternal`、带直链、且内核还没报出来。
     * 返回（subtitleStreams 下标, 轨），下标用于生成行 id。
     *
     * @param reportedExternalUrls 内核 track-list 已报出的直链（sub-add 进去的
     *   轨的 `external-filename`），它们由内核行承担，不再合成。
     */
    fun eligible(
        streams: List<SubtitleTrack>,
        reportedExternalUrls: Set<String>,
    ): List<Pair<Int, SubtitleTrack>> =
        streams.mapIndexedNotNull { index, track ->
            val url = track.url
            if (!track.isExternal || url.isNullOrBlank() || url in reportedExternalUrls) {
                null
            } else {
                index to track
            }
        }
}

/**
 * 字幕面板行 = 内核行 + 服务端外挂合成行（统一编号，同手机端口径）。
 *
 * 内核行在前（id 是内核 track id，selected 由内核报）；外挂合成行在后
 * （id 是 `external:<下标>`，选中态凭 [pendingExternalSubtitleUrl]：刚选中、
 * 内核还没报出来的那一条）。[externalEligible] 由 [TvExternalSubtitles.eligible]
 * 算好传入（内核已报出的直链不在里面）。
 */
internal fun buildSubtitleRows(
    kernelSubs: List<TrackInfo>,
    externalEligible: List<Pair<Int, SubtitleTrack>>,
    pendingExternalSubtitleUrl: String?,
): List<TvTrack> {
    // 字幕标签：「语言 · 标题」，重名的补序号；内核行与外挂合成行一并参与编号。
    val labels = TrackLabels.subtitleLabels(
        kernelSubs.map { it.language to it.title } +
            externalEligible.map { (_, track) -> track.language to null },
    )
    return kernelSubs.mapIndexed { index, t ->
        TvTrack(
            id = t.id,
            title = labels.getOrNull(index).orEmpty().ifBlank { "字幕 ${t.id}" },
            selected = t.selected,
        )
    } + externalEligible.mapIndexed { offset, (streamIndex, track) ->
        TvTrack(
            id = TvExternalSubtitles.trackId(streamIndex),
            title = labels.getOrNull(kernelSubs.size + offset)
                ?: TrackLabels.subtitleLabel(track.language, null),
            selected = pendingExternalSubtitleUrl == track.url,
        )
    }
}