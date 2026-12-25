package com.dvplayer.data

import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaItem
import com.dvplayer.core.readableResolution
import kotlin.math.roundToLong

/** 节目单条目的展示状态：回看 / 直播中 / 未开始。 */
enum class LiveProgrammeState(val label: String) {
    Catchup("回看"),
    Live("直播中"),
    Upcoming("未开始"),
}

fun liveProgrammeState(
    programme: LiveProgramme,
    nowMs: Long = System.currentTimeMillis(),
): LiveProgrammeState {
    val end = programme.endMs
    val inWindow = programme.startMs <= nowMs && (end == null || nowMs < end)
    return when {
        programme.isLive || inWindow -> LiveProgrammeState.Live
        programme.canCatchup -> LiveProgrammeState.Catchup
        else -> LiveProgrammeState.Upcoming
    }
}

/** 直播页只展示当前与接下来的节目；过去与可回看条目不再进入列表。 */
data class LiveNowProgrammes(
    val current: LiveProgramme?,
    val upcoming: List<LiveProgramme>,
)

fun liveNowProgrammes(
    programmes: List<LiveProgramme>,
    nowMs: Long = System.currentTimeMillis(),
): LiveNowProgrammes {
    // 与 Windows `CurrentProgramme` 同口径：优先当前时间窗内的最后一条，其次 isLive 标记。
    val current = programmes.lastOrNull { entry ->
        entry.startMs <= nowMs && entry.endMs?.let { nowMs < it } == true
    } ?: programmes.firstOrNull { it.isLive }
    val upcoming = programmes
        .filter { entry -> entry.id != current?.id && entry.startMs > nowMs && !entry.isLive }
        .sortedBy { it.startMs }
    return LiveNowProgrammes(current, upcoming)
}

fun liveProgress(programme: LiveProgramme, nowMs: Long): Float {
    val end = programme.endMs ?: return 0f
    val span = end - programme.startMs
    if (span <= 0L) return 0f
    return ((nowMs - programme.startMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
}

/** 剩余分钟向上取整，避免最后一分钟内显示 0。 */
fun liveRemainingMinutes(programme: LiveProgramme, nowMs: Long): Long? {
    val end = programme.endMs ?: return null
    val remaining = (end - nowMs).coerceAtLeast(0L)
    return (remaining + 59_999L) / 60_000L
}

/** 已播分钟数（向下取整，与 Windows `NowElapsed` 一致）。 */
fun liveElapsedMinutes(programme: LiveProgramme, nowMs: Long): Long? {
    if (programme.startMs <= 0L) return null
    return (nowMs - programme.startMs).coerceAtLeast(0L) / 60_000L
}

/** 节目时长分钟（四舍五入，至少 1 分钟）。 */
fun liveDurationMinutes(programme: LiveProgramme): Long? {
    val end = programme.endMs ?: return null
    if (end <= programme.startMs) return null
    return ((end - programme.startMs) / 60_000.0).roundToLong().coerceAtLeast(1L)
}

/** 中文标题里的英文冒号统一为全角冒号（与 Windows `DisplayTitle` 同口径）。 */
fun liveDisplayTitle(raw: String?): String {
    val value = raw.orEmpty()
    return if (value.any { it in '\u3400'..'\u9fff' }) value.replace(':', '：') else value
}

/** 直播分辨率标签，复用共享展示规则。 */
fun liveResolutionLabel(raw: String?): String? = readableResolution(raw)

/** Hero 顶部的直播徽标文案：正在直播 / 正在直播 · 高清 / 正在直播 · 标清。 */
fun liveResolutionBadge(item: MediaItem): String =
    liveResolutionLabel(item.resolution)?.let { "正在直播 · $it" } ?: "正在直播"

/** 频道/节目海报可用性：统一隐藏公共占位频道图。 */
private const val LIVE_PLACEHOLDER_LOGO = "7kv0qw0c3af3x"

fun liveUsefulPoster(path: String?): String? {
    val value = path?.trim().orEmpty()
    if (value.isEmpty() || value.contains(LIVE_PLACEHOLDER_LOGO, ignoreCase = true)) return null
    return value
}

/** 频道无图时取名称前两个字符，避免截断代理对。 */
fun liveBadgeLabel(raw: String?): String {
    val value = raw.orEmpty().trim()
    if (value.isEmpty()) return "直播"
    val first = Character.offsetByCodePoints(value, 0, 1)
    val end = if (first == value.length) first else Character.offsetByCodePoints(value, first, 1)
    return value.substring(0, end).uppercase()
}

/** 徽标调色索引：同名频道稳定落在同一档（对齐 Windows `StableColor`）。 */
fun liveBadgeColorIndex(raw: String?): Int {
    var hash = 0
    raw.orEmpty().forEach { hash = ((hash * 31) + it.code) and 0x7fffffff }
    return hash % 8
}

/** 频道当前节目（用于搜索已加载节目与频道副标题）。 */
fun liveCurrentTitle(programmes: List<LiveProgramme>, nowMs: Long = System.currentTimeMillis()): String? =
    liveNowProgrammes(programmes, nowMs).current?.title

/** 直播频道分组：脚本给的 `parentTitle` 作为分组名，缺省归入「未分组」。 */
fun liveChannelGroupTitle(channel: MediaItem): String =
    channel.parentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "未分组"

data class LiveChannelGroup(
    val title: String,
    val channels: List<MediaItem>,
)

fun groupLiveChannels(channels: List<MediaItem>): List<LiveChannelGroup> {
    val grouped = LinkedHashMap<String, MutableList<MediaItem>>()
    channels.forEach { channel ->
        grouped.getOrPut(liveChannelGroupTitle(channel)) { mutableListOf() }.add(channel)
    }
    return grouped.map { (title, items) -> LiveChannelGroup(title, items) }
}
