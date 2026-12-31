package com.dvplayer.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 与 `core/media`（Rust）一一对应的模型。
 *
 * 命名规则和桌面端一致：Rust 侧 `#[serde(rename_all = "camelCase")]`，
 * 所以 Kotlin 属性名就是 JSON 键名，不需要 `@SerialName`。
 * 加字段时两边要同时改——这些结构是 C ABI 的实际契约。
 */

/** 统一响应外壳。 */
@Serializable
data class CoreEnvelope<T>(
    val ok: Boolean,
    val data: T? = null,
    val error: String? = null,
    val code: Long? = null,
    /** 自定义源等结构化错误的机器可读码（HTTP_CONFIRM_REQUIRED / CONFIRM_REQUIRED 等）。 */
    val errorCode: String? = null,
    /** 核心建议是否可重试；旧核心缺字段时为 null。 */
    val retryable: Boolean? = null,
)

/** `dv_source_create` / `dv_hub_add` 的入参。 */
@Serializable
data class SourceConfig(
    val id: String,
    val name: String,
    /** `fnos` / `emby` / `jellyfin` / `local`。 */
    val kind: String,
    val base: String,
    /**
     * 本地源的多个目录（含 [base] 那一项，与核心 `SourceConfig.paths` 同义）。
     *
     * 单目录时留空、只写 [base]；用户加了第二个目录才填全部。原生核心
     * 见到非空列表就用它当 roots，条目合并成一个媒体库。
     */
    val paths: List<String> = emptyList(),
    val username: String = "",
    val password: String = "",
    /** 本地源的进度 / 缓存放这里。 */
    val dataDir: String = "",
    val proxy: String = "",
    /**
     * https 源是否接受自签名证书（默认接受，与 mpv 的 `tls-verify=no` 一致）。
     *
     * 关掉后播放会话会打开 mpv 的证书校验，并用 APK 内置的 Mozilla CA 包；
     * 自签名的 NAS 会连不上。只在播放侧生效，核心（Rust）不认识这个字段，
     * 按 serde 的默认规则忽略。
     */
    val allowSelfSigned: Boolean = true,
    /**
     * 网络源的备用线路；[base] 是当前正在使用的那条。
     *
     * 连不上时核心按 `base` → `lines` 逐条重试（见核心的
     * `SourceConfig::line_candidates`），用上哪条就把哪条写回 `base`。
     * 只有 fnos / emby / jellyfin 这类 HTTP 源参与多线路，本地目录、
     * SMB / NFS / WebDAV 永远只用 [base]。
     */
    val lines: List<String> = emptyList(),
    /**
     * 线路的自定义显示名，键是配置里原样的 URL。缺省 = 用核心的默认名
     * （单线路「主线路」，多线路「线路 N」）。
     */
    val lineNames: Map<String, String> = emptyMap(),
    /**
     * 当前线路是否用户手动选定的。
     *
     * 为 true 时自动换线（数据层 DvRepository 的 adoptActiveLines）
     * 不再把 [base] 写回成回退线路：这条连不上时建连仍按候选顺序往下试、
     * 用回退线路连上，但 [base] 留在用户的选择上——重开线路对话框回显的
     * 仍是已选线路。用户再次切线或编辑源时重置。
     *
     * 纯应用侧标记：共享核心不认识这个字段，按 serde 默认规则忽略
     * （与 [credential] 同一做法）。
     */
    val linePinned: Boolean = false,
    /** STRM / 网盘库是否允许联网刮削（TMDB）。默认关。 */
    val onlineScrape: Boolean = false,
    /**
     * 网盘凭据的不透明 JSON。只由 [com.dvplayer.core.config.SourceStore] 从
     * Keystore 加密存储注入；落普通配置前会被剥离，不会明文写 SharedPreferences。
     */
    val credential: String = "",
    /** 登录后拿到的账号显示名；卡片副标题用，非机密。 */
    val account: String = "",
    /** 网盘根目录 id，默认 0。界面暂不暴露。 */
    val rootId: String = "",
) {
    /** 所有线路：当前地址在前，其余按保存顺序，去空去重。 */
    val allLines: List<String>
        get() {
            val out = mutableListOf<String>()
            fun add(line: String?) {
                val text = line?.trim().orEmpty()
                if (text.isNotEmpty() && text !in out) out += text
            }
            add(base)
            lines.forEach { add(it) }
            return out
        }

    /** 换一条当前线路：选中的放进 [base]，其余按原顺序留作备用。 */
    fun withActiveLine(line: String): SourceConfig {
        val active = line.trim()
        val rest = allLines.filter { it != active }
        return copy(base = active, lines = rest)
    }
}

/** 一条线路。字段与核心 `lines::LineInfo` 一致。 */
@Serializable
data class LineInfo(
    val url: String,
    /** 显示名：自定义别名，或核心给的默认名（主线路 / 线路 N）。 */
    val name: String = "",
    /** `local` / `remote` / `relay`。 */
    val kind: String,
    /** 本地 / 远程 / 中继。 */
    val kindLabel: String,
    val scheme: String,
    val host: String,
    val port: Int,
    /** `host:port`，IPv6 带方括号。 */
    val address: String,
    val current: Boolean,
)

@Serializable
data class LineInfoList(val lines: List<LineInfo>)

/** 测速后的线路。 */
@Serializable
data class ProbedLine(
    val url: String,
    /** 与 [LineInfo.name] 相同。 */
    val name: String = "",
    val kind: String,
    val kindLabel: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val address: String,
    val current: Boolean,
    val reachable: Boolean,
    val latencyMs: Long? = null,
    /** `good` / `slow` / `unreachable`，阈值由核心统一给出。 */
    val latencyTone: String = "",
)

@Serializable
data class LineProbeReport(
    val lines: List<ProbedLine>,
    /** 延迟最低且可达的线路；全不可达时没有。 */
    val best: String? = null,
)

/** 库统计（服务器卡片上的「电影:N 剧集:N」）。拿不到的字段缺省。 */
@Serializable
data class SourceCounts(
    val movies: Long? = null,
    val series: Long? = null,
) {
    val isEmpty: Boolean get() = movies == null && series == null

    /**
     * 卡片文案：「电影:5234  剧集:859」。直接十进制整数，不加千分位，
     * 也不跟系统区域走；两项都没有返回 null。
     */
    val displayText: String?
        get() {
            val parts = buildList {
                movies?.let { add("电影:$it") }
                series?.let { add("剧集:$it") }
            }
            return if (parts.isEmpty()) null else parts.joinToString("  ")
        }
}

/** 已连接的源。 */
@Serializable
data class SourceInfo(
    val id: String,
    val name: String,
    val kind: String,
)

/** 并行建连的单个结果。 */
@Serializable
data class SourceConnection(
    val id: String,
    val name: String,
    val kind: String,
    val ok: Boolean,
    /** 网盘离线但本机已绑定索引：可浏览索引，不能刷新 / 播放。 */
    val offlineIndex: Boolean = false,
    val error: String? = null,
    /** 建连（含登录）耗时。 */
    val ms: Long = 0,
    /** 网络往返延迟；本地目录与探测失败时没有。 */
    val latencyMs: Long? = null,
    /** 这次实际连上的线路（多线路源自动换过之后就是新线路）。 */
    val base: String? = null,
)

@Serializable
data class MediaLibrary(
    val id: String,
    val title: String,
    val sourceId: String,
    val posterPath: String? = null,
    val category: String = "",
    val itemCount: Int? = null,
)

/**
 * 媒体库列表 + 各源读取失败原因。[libraries] 是成功源返回的库（整表口径会跳过
 * 失败源）；[errors] 是失败源 id 与原因——登录成功（显示已连接）但库列表请求
 * 被服务端拒绝的源靠它解释「已连接却没内容」，不再静默落成空态。
 */
@Serializable
data class LibrariesDetailed(
    val libraries: List<MediaLibrary> = emptyList(),
    val errors: List<SourceFailure> = emptyList(),
)

/** 自定义源 v2 首页；栏目和条目 ID 都由核心编码。 */
@Serializable
data class HomeFeed(
    val sections: List<HomeSection> = emptyList(),
)

@Serializable
data class HomeSection(
    val id: String,
    val title: String,
    val kind: String = "",
    val moreId: String? = null,
    val items: List<MediaItem> = emptyList(),
    /**
     * 「更多」入口的目标类型："list" 进网格、"item" 进详情。
     * 缺省（旧核心）走按 moreId 解析库引用的旧分派。
     */
    val moreTarget: String? = null,
    val itemCount: Int? = null,
)

@Serializable
data class FilterOption(
    val value: String,
    val label: String = "",
)

/** 动态筛选定义；type 是协议字段名，dependsOn 只记录上游条件 key。 */
@Serializable
data class FilterDefinition(
    val key: String,
    val label: String = "",
    val type: String = "select",
    val options: List<FilterOption> = emptyList(),
    val dependsOn: String? = null,
)

/**
 * 统一媒体条目。
 *
 * `kind` 保留为字符串（`movie` / `series` / `season` / `episode` / `folder` / `video` /
 * `unknown`），这样服务端以后加新类型不会把反序列化炸掉。
 */
@Serializable
data class MediaItem(
    val id: String,
    val title: String,
    val kind: String,
    val sourceId: String,
    val tmdbId: String? = null,
    val imdbId: String? = null,
    val posterPath: String? = null,
    val parentId: String? = null,
    val parentTitle: String? = null,
    val year: Int? = null,
    val runtimeSeconds: Long? = null,
    /** 已看进度 0..1。 */
    val progress: Double = 0.0,
    val isFavorite: Boolean = false,
    /**
     * 已看：服务端源透传列表的 `is_watched`，本地库由进度推导。
     * 没看过 / 源不支持时核心省略该键，默认 null——UI 只认 `true`。
     */
    val isWatched: Boolean? = null,
    val overview: String? = null,
    val resolution: String? = null,
    /** 上次观看（unix 秒）。 */
    val lastPlayed: Long? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeCount: Int? = null,
    val localEpisodeCount: Int? = null,
    val seasonCount: Int? = null,
    val rating: Double? = null,
    val releaseDate: String? = null,
    val status: String? = null,
    val backdropPath: String? = null,
    val singleChildId: String? = null,
    /** 同一部片在各源的条目；只有聚合搜索会填。 */
    val sources: List<ItemSource> = emptyList(),
    val groupKey: String? = null,
) {
    val isPlayable: Boolean
        get() = kind == "movie" || kind == "episode" || kind == "video" || kind == "channel"
}

@Serializable
data class ItemSource(
    val itemId: String,
    val sourceId: String,
    val sourceName: String,
    val resolution: String? = null,
    val progress: Double = 0.0,
    /** 版本标签（网盘文件名等），缺省看 [resolution]。 */
    val label: String? = null,
    /** 该来源当前是否可用（离线源 / 凭据失效时为 false）。 */
    val available: Boolean = true,
)

@Serializable
data class SearchMeta(
    val indexedCount: Int? = null,
    val totalCount: Int? = null,
    val indexing: Boolean? = null,
    val degraded: Boolean? = null,
)

/** `hub_discover` 的范围搜索结果；`errors` 是部分源失败的提示，不阻断其它源。 */
@Serializable
data class DiscoveryResult(
    val items: List<MediaItem> = emptyList(),
    val total: Int = 0,
    val errors: List<String> = emptyList(),
    val more: Boolean = false,
    /** 聚合游标只在单个非网盘媒体库范围返回；旧核心缺省为 null。 */
    val nextCursor: String? = null,
    val meta: SearchMeta? = null,
)

/** 聚合搜索：去重后的条目 + 没响应的源。 */
@Serializable
data class SearchResult(
    val items: List<MediaItem> = emptyList(),
    val failed: List<SourceFailure> = emptyList(),
)

/** 搜索时超时 / 报错的源。 */
@Serializable
data class SourceFailure(
    val sourceId: String,
    val sourceName: String,
    val error: String,
)

@Serializable
data class Page<T>(
    val items: List<T> = emptyList(),
    /** 总数；自定义游标源可能为 0 / -1（未知），界面不能当成真实数量显示。 */
    val total: Long = 0,
    val page: Int = 1,
    val pageSize: Int = 0,
    /** 核心显式给出的「还有下一页」（游标源不依赖 total）；旧源省略为 null。 */
    val hasMore: Boolean? = null,
    /** 自定义源的不透明下一页游标；普通源为 null。 */
    val nextCursor: String? = null,
    val meta: SearchMeta? = null,
) {
    /** 有显式 hasMore 用它；否则按传统总分页口径计算。 */
    val more: Boolean
        get() = hasMore ?: (page.toLong() * pageSize.toLong() < total)
}

/** 列表筛选 / 排序；字段都是可选的。 */
@Serializable
data class ListQuery(
    val kinds: List<String> = emptyList(),
    val genre: String? = null,
    /** `name` / `added` / `release` / `rating`。 */
    val sort: String? = null,
    val descending: Boolean = false,
    /** 自定义源 v2 的动态筛选值；普通适配器忽略。 */
    val filters: Map<String, JsonElement> = emptyMap(),
    /** 自定义源 v2 的不透明分页游标。 */
    val cursor: String? = null,
)

@Serializable
data class PlayRecord(
    val itemId: String,
    val title: String,
    val sourceId: String,
    val seriesTitle: String? = null,
    val parentId: String? = null,
    /** 所属剧集 id：续播时按整部剧跨季拼选集。 */
    val seriesId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val posterPath: String? = null,
    /** 横版剧照：继续观看卡铺满用（与桌面同图源）。 */
    val backdropPath: String? = null,
    val positionSeconds: Long = 0,
    val durationSeconds: Long = 0,
    val lastPlayed: Long? = null,
) {
    val progress: Double
        get() = if (durationSeconds == 0L) 0.0
        else (positionSeconds.toDouble() / durationSeconds).coerceIn(0.0, 1.0)
}

/** 直播 / 回看节目单条目。时间是 Unix 毫秒；`playItemId` 为可播放条目的核心 ID。 */
@Serializable
data class LiveProgramme(
    val id: String,
    val title: String,
    val description: String? = null,
    val posterPath: String? = null,
    val startMs: Long = 0,
    val endMs: Long? = null,
    val canCatchup: Boolean = false,
    val isLive: Boolean = false,
    val playItemId: String? = null,
)

@Serializable
data class HttpHeader(val name: String, val value: String)

@Serializable
data class AudioTrack(
    val guid: String,
    val language: String? = null,
    val codec: String? = null,
    val profile: String? = null,
    val channels: Int = 0,
    val isDefault: Boolean = false,
)

@Serializable
data class SubtitleTrack(
    val guid: String,
    val language: String? = null,
    val codec: String? = null,
    val format: String? = null,
    val isExternal: Boolean = false,
    val isBitmap: Boolean = false,
    /** 外挂字幕的下载地址（服务端拼好）；请求头用 [PlaySource.headers]。 */
    val url: String? = null,
)

/** 实际交给播放器的地址：URL + 必须带上的头。 */
@Serializable
data class PlaySource(
    val itemId: String,
    val title: String = "",
    val url: String,
    val headers: List<HttpHeader> = emptyList(),
    val isDirect: Boolean = false,
    /** 原盘（ISO / 蓝光目录）：界面要走挂载或 libbluray。 */
    val disc: Boolean = false,
    val mediaGuid: String = "",
    val videoGuid: String? = null,
    val audioGuid: String? = null,
    val subtitleGuid: String? = null,
    val positionSeconds: Long = 0,
    val durationSeconds: Long = 0,
    val overview: String? = null,
    val posterPath: String? = null,
    val resolution: String? = null,
    /** HDR10 / HDR10+ / HLG / DV；空表示 SDR。 */
    val colorRange: String? = null,
    val dolbyVision: Boolean = false,
    /**
     * Dolby Vision 的 profile（5 / 7 / 8）；null = 源没给。
     *
     * 有值时播放端在 load 前就做 DV 决策（P5 软解、P7 / P8 的 SDR 呈现），
     * 不再等起播后的补判；null 时退回内核补判（见 MpvPlayer.checkDolbyVisionProfile）。
     */
    val dvProfile: Int? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val audioStreams: List<AudioTrack> = emptyList(),
    val subtitleStreams: List<SubtitleTrack> = emptyList(),
    val proxy: String = "",
    /** ClearKey CENC-DASH 的外挂音轨；交给 mpv `audio-files`。 */
    val audioUrl: String? = null,
    /** ClearKey CENC 的临时解密密钥（hex）；只用于本次播放。 */
    val decryptionKey: String? = null,
)

@Serializable
data class ImageSource(
    val url: String,
    val headers: List<HttpHeader> = emptyList(),
    val proxy: String = "",
    val objectId: String? = null,
)

@Serializable
data class MediaDetail(
    val id: String,
    val title: String,
    val kind: String,
    val originalTitle: String? = null,
    val overview: String? = null,
    val posterPath: String? = null,
    val backdropPath: String? = null,
    val logoPath: String? = null,
    val rating: Double? = null,
    val releaseDate: String? = null,
    val runtimeSeconds: Long? = null,
    val seasonCount: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val localSeasonCount: Int? = null,
    val episodeCount: Int? = null,
    val localEpisodeCount: Int? = null,
    val status: String? = null,
    val resolution: String? = null,
    val audioType: String? = null,
    val colorRange: String? = null,
    /** 「继续观看」该播哪个条目（剧集里是某一集）。 */
    val playItemId: String? = null,
    val singleChildId: String? = null,
    /** 上一级条目：季 → 整部剧，单集 → 季。详情页靠它上溯到多季。 */
    val parentId: String? = null,
    val isFavorite: Boolean? = null,
    val isWatched: Boolean? = null,
    val tmdbId: String? = null,
    val imdbId: String? = null,
    /** Per-item 风格标签：服务器给了就提取，源没有数据时为空。 */
    val genres: List<String> = emptyList(),
    val nextItemId: String? = null,
    /** 单集所属剧集 id / 剧名 / 季名（Emby/Jellyfin 详情自带）。 */
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonName: String? = null,
)

@Serializable
data class Genre(val id: String, val title: String)

@Serializable
data class Person(
    val id: String = "",
    val name: String,
    val role: String? = null,
    val job: String? = null,
    val imagePath: String? = null,
)

/** 播放页一次取全的两份可选数据：媒体信息 + 播放源。 */
@Serializable
data class MediaBundle(
    val info: MediaInfo? = null,
    val play: PlaySource? = null,
)

@Serializable
data class MediaInfo(
    val path: String? = null,
    /** 文件大小（字节）：服务器流信息或本地 stat；缓存预算的码率估算用。 */
    val sizeBytes: Long? = null,
    val video: VideoInfo? = null,
    val audios: List<AudioInfo> = emptyList(),
    val subtitles: List<SubtitleInfo> = emptyList(),
)

@Serializable
data class VideoInfo(
    val title: String? = null,
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Double? = null,
    val bitRate: Long? = null,
    val colorRange: String? = null,
    val profile: String? = null,
    val level: Double? = null,
    val aspectRatio: String? = null,
    val interlaced: Boolean? = null,
    val bitDepth: Int? = null,
    val pixelFormat: String? = null,
    val dolbyVision: Boolean = false,
)

@Serializable
data class AudioInfo(
    val title: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val profile: String? = null,
    val layout: String? = null,
    val bitRate: Long? = null,
    val channels: Int? = null,
    val sampleRate: Int? = null,
    val isDefault: Boolean = false,
    val isExternal: Boolean = false,
)

@Serializable
data class SubtitleInfo(
    val title: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val format: String? = null,
    val isDefault: Boolean = false,
    val isBitmap: Boolean = false,
    val isExternal: Boolean = false,
)

/** `dv_probe_dovi` 的结果：P7 的增强层是 FEL 还是 MEL。 */
@Serializable
data class DoviInfo(
    val profile: Int,
    /** `fel` / `mel`。 */
    val elType: String,
    /** RPU 里的原始标志：`false` = FEL。 */
    val disableResidual: Boolean,
)

/** 展示用分辨率：`high_code`→高清、`standard_code`→标清，其它含下划线的技术码隐藏。 */
fun readableResolution(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    return when {
        value.equals("high_code", ignoreCase = true) -> "高清"
        value.equals("standard_code", ignoreCase = true) -> "标清"
        value.contains('_') -> null
        else -> value
    }
}
