package com.dvplayer.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 播放相关的本地设置。
 *
 * - 「播放缓冲」：单文件缓存的 MB 硬上限。mpv 的 `demuxer-max-bytes`、
 *   Media3 的 `targetBufferBytes` 都以它为顶。
 * - 「缓存时长」：预读按分钟约束的档位（2 / 5 / 10 / 30 分钟、无限制）。
 *   实际预算 = min(MB 硬上限, 估算码率 × 分钟数)，见 [com.dvplayer.player.CacheBudget]。
 * - 「播完自动下一集」：播放页在内核报 `ended` 后自动切到选集里的下一集。
 * - 「预加载下一集」：本集快播完时提前解析下一集播放地址并预热连接，切集
 *   更顺（见 [NextEpisodePrefetch]），默认开（和桌面端一致）。
 * - 「HDR10+ 切 Media3」：关掉后路由即使探测到 ST2094-40 也留在 mpv。
 * - 「HDR 直出」：关掉后 HDR10 / HLG / DV 一律 SDR tone mapping（默认开：
 *   显示端支持对应 HDR 类型就直出，不支持自动降 SDR）。
 * - 「音频直通」：AC3 / EAC3 / DTS / DTS-HD / TrueHD 原样送功放（mpv
 *   `audio-spdif`；设备不支持时自动回落解码），默认开。
 *
 * 改动在下一次新建播放会话时生效（播放中进不了设置页，所以不用热切换），
 * 只有自动下一集 / 预加载下一集是播放页进入时读一次。
 */
class PlaybackPrefs(context: Context) {

    companion object {
        private const val FILE = "dv_playback"
        private const val KEY_BUFFER_MB = "buffer_size_mb"
        private const val KEY_CACHE_MINUTES = "cache_minutes"
        private const val KEY_AUTO_NEXT = "auto_next"
        private const val KEY_PREFETCH_NEXT_EPISODE = "prefetch_next_episode"
        private const val KEY_HDR10_PLUS_TO_MEDIA3 = "hdr10plus_to_media3"
        private const val KEY_HDR_PASSTHROUGH = "hdr_passthrough"
        private const val KEY_AUDIO_PASSTHROUGH = "audio_passthrough"
        private const val KEY_DECODE_PREFERENCE = "decode_preference"
        const val DEFAULT_BUFFER_MB = 512

        /**
         * 默认缓存 10 分钟：小体积片不再秒拉满缓存；高档码率片仍被
         * 「播放缓冲」MB 上限兜住，行为不回退。
         */
        const val DEFAULT_CACHE_MINUTES = 10

        /** 默认自动连播：一集播完自动切到下一集（最后一集 / 电影停住）。 */
        const val DEFAULT_AUTO_NEXT = true

        /** 默认预加载下一集（和桌面端一致）。 */
        const val DEFAULT_PREFETCH_NEXT_EPISODE = true

        /** 默认把 HDR10+ 交给 Media3（平台解码器才能送动态元数据）。 */
        const val DEFAULT_HDR10_PLUS_TO_MEDIA3 = true

        /** 默认允许 HDR 直出（显示端不支持时自动降 SDR）。 */
        const val DEFAULT_HDR_PASSTHROUGH = true

        /** 默认允许音频直通（设备 / 输出端不支持时自动回落解码）。 */
        const val DEFAULT_AUDIO_PASSTHROUGH = true

        /** 默认解码方式：自动（按设备能力：mpv 硬解 → Media3 → mpv 软解）。 */
        const val DEFAULT_DECODE_PREFERENCE = "AUTO"

        /** 解码方式合法值（与 `com.dvplayer.player.DecodePreference` 枚举名一致）。 */
        val DecodePreferences = listOf("AUTO", "MPV", "MEDIA3")

        /**
         * 旧解码方式值迁移：五档（AUTO / MPV_EMBED / MEDIA3 / MPV_GL / MPV_SOFT）
         * 已收敛为三档（AUTO / MPV / MEDIA3）。mpv 子档（embed / GL / 软解）一律
         * 归到 `MPV`——embed / GL / 软解在 mpv 内按设备能力自动切换，用户的「要
         * mpv」意图保留；`MEDIA3` 意图原样保留；其余非法值回默认 AUTO。
         */
        fun migrateDecodePreference(name: String?): String = when (name) {
            "MPV", "MEDIA3" -> name
            "MPV_EMBED", "MPV_GL", "MPV_SOFT" -> "MPV"
            else -> DEFAULT_DECODE_PREFERENCE
        }

        val BufferOptions = listOf(256, 512, 1024, 2048, 4096)

        /** 「缓存时长」档位（分钟）；「无限制」= 0，只受 MB 硬上限约束。 */
        val CacheMinuteOptions = listOf(2, 5, 10, 30)

        /** 「512 MB」/「2 GB」：设置页右侧的当前值。 */
        fun label(mb: Int): String =
            if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"

        /** 「10 分钟」/「无限制」：缓存时长行右侧的当前值。 */
        fun cacheLabel(minutes: Int): String =
            if (minutes <= 0) "无限制" else "$minutes 分钟"

        /** 落盘前的档位校验：非法值回默认档（无限制档 = 0 也合法）。 */
        fun normalizeCacheMinutes(minutes: Int): Int =
            if (minutes == 0 || minutes in CacheMinuteOptions) minutes else DEFAULT_CACHE_MINUTES
    }

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** MB；Compose 读得到，改完立即刷新设置页。 */
    var bufferSizeMb by mutableIntStateOf(
        sp.getInt(KEY_BUFFER_MB, DEFAULT_BUFFER_MB).coerceIn(128, 8192),
    )
        private set

    /** 缓存时长档位（分钟）；0 = 无限制。改动下一次播放会话生效。 */
    var cacheMinutes by mutableIntStateOf(
        normalizeCacheMinutes(sp.getInt(KEY_CACHE_MINUTES, DEFAULT_CACHE_MINUTES)),
    )
        private set

    var autoNext by mutableStateOf(sp.getBoolean(KEY_AUTO_NEXT, DEFAULT_AUTO_NEXT))
        private set

    /** 预加载下一集开关（见 [NextEpisodePrefetch]）。改动下一次播放会话生效。 */
    var prefetchNextEpisode by mutableStateOf(
        sp.getBoolean(KEY_PREFETCH_NEXT_EPISODE, DEFAULT_PREFETCH_NEXT_EPISODE),
    )
        private set

    var hdr10PlusToMedia3 by mutableStateOf(
        sp.getBoolean(KEY_HDR10_PLUS_TO_MEDIA3, DEFAULT_HDR10_PLUS_TO_MEDIA3),
    )
        private set

    /** HDR 直出总开关；关掉后一律 SDR tone mapping。改动下一次播放会话生效。 */
    var hdrPassthrough by mutableStateOf(
        sp.getBoolean(KEY_HDR_PASSTHROUGH, DEFAULT_HDR_PASSTHROUGH),
    )
        private set

    /** 音频直通开关（AC3 / EAC3 / DTS / DTS-HD / TrueHD）。改动下一次播放会话生效。 */
    var audioPassthrough by mutableStateOf(
        sp.getBoolean(KEY_AUDIO_PASSTHROUGH, DEFAULT_AUDIO_PASSTHROUGH),
    )
        private set

    /**
     * 解码方式（[com.dvplayer.player.DecodePreference] 枚举名：AUTO / MPV /
     * MEDIA3；旧五档值按 [migrateDecodePreference] 迁移）。改动下一次播放会话生效。
     */
    var decodePreference by mutableStateOf(
        migrateDecodePreference(sp.getString(KEY_DECODE_PREFERENCE, DEFAULT_DECODE_PREFERENCE)),
    )
        private set

    init {
        // 旧五档值读到即迁移写回：存储收敛到新枚举名，后续读取不再重复迁移。
        val stored = sp.getString(KEY_DECODE_PREFERENCE, null)
        val migrated = migrateDecodePreference(stored)
        if (stored != null && stored != migrated) {
            sp.edit().putString(KEY_DECODE_PREFERENCE, migrated).apply()
        }
    }

    fun chooseBuffer(mb: Int) {
        val value = mb.coerceIn(128, 8192)
        bufferSizeMb = value
        sp.edit().putInt(KEY_BUFFER_MB, value).apply()
    }

    fun chooseCacheMinutes(minutes: Int) {
        val value = normalizeCacheMinutes(minutes)
        cacheMinutes = value
        sp.edit().putInt(KEY_CACHE_MINUTES, value).apply()
    }

    fun chooseAutoNext(enabled: Boolean) {
        autoNext = enabled
        sp.edit().putBoolean(KEY_AUTO_NEXT, enabled).apply()
    }

    fun choosePrefetchNextEpisode(enabled: Boolean) {
        prefetchNextEpisode = enabled
        sp.edit().putBoolean(KEY_PREFETCH_NEXT_EPISODE, enabled).apply()
    }

    fun chooseHdr10PlusToMedia3(enabled: Boolean) {
        hdr10PlusToMedia3 = enabled
        sp.edit().putBoolean(KEY_HDR10_PLUS_TO_MEDIA3, enabled).apply()
    }

    fun chooseHdrPassthrough(enabled: Boolean) {
        hdrPassthrough = enabled
        sp.edit().putBoolean(KEY_HDR_PASSTHROUGH, enabled).apply()
    }

    fun chooseAudioPassthrough(enabled: Boolean) {
        audioPassthrough = enabled
        sp.edit().putBoolean(KEY_AUDIO_PASSTHROUGH, enabled).apply()
    }

    fun chooseDecodePreference(name: String) {
        // 旧五档值同样按迁移映射收敛（白名单外的非法值落回默认 AUTO）。
        val normalized = migrateDecodePreference(name)
        decodePreference = normalized
        sp.edit().putString(KEY_DECODE_PREFERENCE, normalized).apply()
    }
}
