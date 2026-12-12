package com.dvplayer.ui.phone.player

import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaInfo
import com.dvplayer.core.PlaySource
import com.dvplayer.data.PlayerTitles
import com.dvplayer.data.TrackLabels

/**
 * 把共享核心的 [MediaDetail] / [PlaySource] / [MediaInfo] 映射成播放页的展示模型。
 *
 * 播放页本身不碰核心类型：所有「空字符串 / 缺字段」的处理集中在这里，
 * 界面只处理已经规整过的字符串。各家源（本地、飞牛、Emby、Jellyfin）字段
 * 完整度差别很大，映射时缺什么就如实写「未提供」，不要编。
 */
object PlayerUiModelFactory {

    fun from(
        detail: MediaDetail?,
        play: PlaySource,
        info: MediaInfo?,
        /** 源显示名（「客厅 Emby」）；拿不到就用 sourceId。 */
        sourceName: String,
        sourceKind: String,
        /** 顶栏副标题，如「第 1 季」；由调用方按条目拼。 */
        subtitle: String? = null,
        engine: String = "mpv",
        /** 菜单 / 媒体信息里对内核的补充，如「DV 整形」。 */
        engineNote: String? = null,
        episodes: List<PlayerEpisode> = emptyList(),
        hasNext: Boolean = false,
        /**
         * 剧名（剧集才有）：顶栏标题用它和当前集号拼「剧名 + 第 N 集」。
         * 电影 / 单集为 null。多季时调用方应传整部剧名（rootSeriesTitle）。
         */
        seriesTitle: String? = null,
        /** 当前集号（选集列表没标记当前集时的兜底来源）。 */
        currentEpisodeNumber: Int? = null,
    ): PlayerUiModel {
        val video = info?.video
        val overview = play.overview?.ifBlank { null } ?: detail?.overview?.ifBlank { null }
        val durationMs = (play.durationSeconds.coerceAtLeast(0) * 1000)
            .takeIf { it > 0 }
            ?: (detail?.runtimeSeconds ?: 0) * 1000
        val positionMs = play.positionSeconds.coerceAtLeast(0) * 1000

        return PlayerUiModel(
            title = displayTitle(play, detail, seriesTitle, episodes, currentEpisodeNumber),
            subtitle = subtitle,
            overview = overview,
            chips = chips(engine, play, video),
            positionMs = positionMs.coerceAtMost(durationMs.coerceAtLeast(positionMs)),
            durationMs = durationMs,
            bufferedMs = 0,
            paused = false,
            speed = 1f,
            videoAspect = aspect(video),
            hasNext = hasNext,
            episodes = episodes,
            video = VideoSheet(
                codec = listOfNotNull(video?.codec, video?.profile).joinToString(" ")
                    .ifBlank { "未提供" },
                resolution = resolution(video) ?: "未提供",
                colorRange = colorRange(play, video) ?: "未提供",
                frameRate = frameRate(video?.frameRate) ?: "未提供",
                bitRate = bitRate(video?.bitRate) ?: "未提供",
                bitDepth = video?.bitDepth?.let { "$it bit" } ?: "未提供",
                engine = engineNote?.let { "$engine（$it）" } ?: engine,
                warning = if (colorRange(play, video) == null) {
                    "源未提供「色彩范围」，动态范围以设备实际输出为准"
                } else {
                    null
                },
            ),
            audios = audioTracks(play, info),
            subtitles = subtitleTracks(play, info),
            source = SourceSheet(
                name = sourceName,
                kind = sourceKind,
                direct = play.isDirect,
                headers = play.headers.size,
                resumeAtMs = positionMs.takeIf { it > 5_000 },
            ),
        )
    }

    // —— 标题 ——

    /**
     * 顶栏 / 通知栏标题。对齐桌面端（Windows `PlayWindow.DisplayTitle` /
     * macOS `PlayerSession.displayTitle`，约定见 `docs/UI-DESIGN.md`）：
     *
     * 1. 剧集且有剧名：拼「剧名 + 第 N 集」。桌面端只要有剧名就拼，这里照做——
     *    单集自己的「（未命名）」占位标题因此不会顶上来；
     * 2. 真标题按 `play.title → detail.title`，经 [PlayerTitles] 过滤
     *    「（未命名）」「(未命名)」「未知」这类刮削占位；
     * 3. 最终兜底「正在播放」（桌面端同一文案）。
     */
    private fun displayTitle(
        play: PlaySource,
        detail: MediaDetail?,
        seriesTitle: String?,
        episodes: List<PlayerEpisode>,
        currentEpisodeNumber: Int?,
    ): String {
        val series = PlayerTitles.realTitle(seriesTitle)
        // 集标签：选集里当前那条的「第 N 集」；列表没标记时退回集号拼。
        val episodeLabel = episodes.firstOrNull { it.current }?.title?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: currentEpisodeNumber?.let { "第 $it 集" }
        if (series != null && episodeLabel != null) {
            // 与桌面端同款两空格分隔（「漫长的季节  第 3 集」）。
            return "$series  $episodeLabel"
        }
        PlayerTitles.realTitle(play.title)?.let { return it }
        PlayerTitles.realTitle(detail?.title)?.let { return it }
        episodeLabel?.let { return it }
        return "正在播放"
    }

    // —— 规格行 ——

    private fun chips(engine: String, play: PlaySource, video: com.dvplayer.core.VideoInfo?): List<PlayerChip> =
        buildList {
            add(PlayerChip(engine, accent = true))
            colorRange(play, video)?.let { add(PlayerChip(shortColorRange(it))) }
            shortResolution(video)?.let { add(PlayerChip(it)) }
            frameRate(video?.frameRate)?.let { add(PlayerChip(it)) }
            bitRate(video?.bitRate)?.let { add(PlayerChip(it)) }
        }

    /** 动态范围优先取详细探测结果，其次播放源自带的标记。 */
    private fun colorRange(play: PlaySource, video: com.dvplayer.core.VideoInfo?): String? {
        val raw = video?.colorRange?.ifBlank { null }
            ?: play.colorRange?.ifBlank { null }
        if (raw != null) return raw
        return if (play.dolbyVision || video?.dolbyVision == true) "Dolby Vision" else null
    }

    private fun shortColorRange(raw: String): String = when {
        raw.contains("dolby", ignoreCase = true) -> "DV"
        raw.contains("hdr10+", ignoreCase = true) -> "HDR10+"
        raw.contains("hdr10", ignoreCase = true) -> "HDR10"
        raw.contains("hlg", ignoreCase = true) -> "HLG"
        raw.contains("sdr", ignoreCase = true) -> "SDR"
        else -> raw
    }

    private fun shortResolution(video: com.dvplayer.core.VideoInfo?): String? {
        val w = video?.width ?: return null
        val h = video?.height ?: return null
        return when {
            w >= 3600 -> "4K"
            w >= 2400 -> "2K"
            w >= 1800 -> "1080p"
            w >= 1200 -> "720p"
            else -> "${w}×${h}"
        }
    }

    private fun resolution(video: com.dvplayer.core.VideoInfo?): String? {
        val w = video?.width
        val h = video?.height
        return if (w != null && h != null) "$w × $h" else null
    }

    private fun frameRate(fps: Double?): String? {
        if (fps == null || fps <= 0) return null
        val text = "%.2f".format(fps).trimEnd('0').trimEnd('.')
        return "$text fps"
    }

    private fun bitRate(rate: Long?): String? {
        if (rate == null || rate <= 0) return null
        return "%.1f Mbps".format(rate / 1_000_000.0)
    }

    private fun aspect(video: com.dvplayer.core.VideoInfo?): Float {
        val w = video?.width ?: return 16f / 9f
        val h = video?.height ?: return 16f / 9f
        return if (w > 0 && h > 0) w.toFloat() / h.toFloat() else 16f / 9f
    }

    // —— 音轨 / 字幕 ——

    private fun audioTracks(play: PlaySource, info: MediaInfo?): List<PlayerTrack> {
        val detailed = info?.audios.orEmpty()
        if (detailed.isNotEmpty()) {
            val defaultIndex = detailed.indexOfFirst { it.isDefault }
                .let { if (it >= 0) it else 0 }
            // 同名轨补序号：一部片常见两条都是「国语音轨」，光看名字分不出哪条。
            val labels = TrackLabels.audioLabels(
                detailed.map { Triple(it.language, it.title, it.codec) },
            )
            return detailed.mapIndexed { index, track ->
                PlayerTrack(
                    title = labels[index],
                    // 工厂路径跑在内核轨到达之前，没有内核来源：编码 / profile /
                    // 声道 / 布局都取服务器表（item 251 口径与内核轨路径一致，
                    // 见 TrackLabels.audioDetail）。
                    detail = TrackLabels.audioDetail(
                        serverCodec = track.codec,
                        profile = track.profile,
                        channels = track.channels,
                        layout = track.layout,
                    ),
                    selected = index == defaultIndex,
                )
            }
        }

        val streams = play.audioStreams
        if (streams.isEmpty()) return emptyList()
        val chosen = play.audioGuid
        val labels = TrackLabels.audioLabels(
            streams.map { Triple(it.language, null, it.codec) },
        )
        return streams.mapIndexed { index, track ->
            PlayerTrack(
                title = labels[index],
                // 没有服务器表（本地源等）：编码 / profile / 声道取播放源的探测流。
                // 起播后内核轨路径在同样没有服务器表时会退内核 codec（item 251），
                // 两边都是「服务器侧来源优先、没有才退」的同一口径。
                detail = TrackLabels.audioDetail(
                    serverCodec = track.codec,
                    profile = track.profile,
                    channels = track.channels,
                ),
                selected = when {
                    chosen != null -> track.guid == chosen
                    else -> track.isDefault || index == 0
                },
            )
        }
    }

    private fun subtitleTracks(play: PlaySource, info: MediaInfo?): List<PlayerTrack> {
        val detailed = info?.subtitles.orEmpty()
        val tracks = if (detailed.isNotEmpty()) {
            val defaultIndex = detailed.indexOfFirst { it.isDefault }
            // 同名轨补序号（`中文 1` / `中文 2`）：奥德赛 9 条字幕里 4 条都是
            // `chi` + `HDMV PGS_SUBTITLE`，不补序号在面板里就是 4 行一样的「中文」。
            val labels = TrackLabels.subtitleLabels(
                detailed.map { it.language to it.title },
            )
            detailed.mapIndexed { index, track ->
                PlayerTrack(
                    title = labels[index],
                    detail = subtitleDetail(track.format, track.codec, track.isBitmap, track.isExternal),
                    selected = index == defaultIndex,
                )
            }
        } else {
            val streams = play.subtitleStreams
            val chosen = play.subtitleGuid
            val labels = TrackLabels.subtitleLabels(
                streams.map { it.language to null },
            )
            streams.mapIndexed { index, track ->
                PlayerTrack(
                    title = labels[index],
                    detail = subtitleDetail(track.format, track.codec, track.isBitmap, track.isExternal),
                    selected = chosen != null && track.guid == chosen,
                )
            }
        }

        // 字幕面板第一项永远是「关闭」；没有选中轨时它就是选中项。
        val hasSelected = tracks.any { it.selected }
        return listOf(
            PlayerTrack("关闭字幕", "不显示", selected = !hasSelected),
        ) + tracks
    }

    /**
     * 字幕选项的第二行说明（item 224）：格式 / 编码 · 图形 · 外挂。
     *
     * 与 [com.dvplayer.data.TrackLabels.audioDetail] 同一约定：没有字段就返回空串，
     * 面板不画第二行。语言已在轨名里（`中文 · 简体`），这里不再重复。
     * 编码来源服务器表优先（与音轨 item 251 口径一致）：format / codec 先取服务器
     * 表的规整值，本地源没有服务器表才退内核的 ffmpeg 名。
     */
    private fun subtitleDetail(format: String?, codec: String?, bitmap: Boolean, external: Boolean): String =
        buildList {
            (format?.ifBlank { null } ?: codec?.ifBlank { null })?.let { add(it) }
            if (bitmap) add("图形")
            if (external) add("外挂")
        }.joinToString(" · ")

}
