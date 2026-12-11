package com.dvplayer.data

import androidx.compose.ui.graphics.Color
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.SourceConnection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 卡片左侧状态点的四档。 */
enum class SourceState { Connected, Connecting, Failed, Idle }

/**
 * 连接结果 + 「正在连」合成一档状态。
 *
 * `busy` 由调用方算：全局首连时 `conn == null` 的那些、以及单独重连中的那个。
 */
fun sourceState(conn: SourceConnection?, busy: Boolean): SourceState = when {
    busy -> SourceState.Connecting
    conn?.ok == true -> SourceState.Connected
    conn != null -> SourceState.Failed
    else -> SourceState.Idle
}

/** 和桌面 `MediaText.sourceKindLabel` 同一套中文名。 */
fun sourceKindLabel(kind: String): String = when (kind.lowercase()) {
    "fnos", "feiniu" -> "飞牛影视"
    "emby" -> "Emby"
    "jellyfin" -> "Jellyfin"
    "plex" -> "Plex"
    "local", "directory" -> "本地文件夹"
    "p115" -> "115 网盘"
    "quark" -> "夸克网盘"
    "strm" -> "STRM 文件夹"
    "smb", "cifs" -> "SMB"
    "nfs" -> "NFS"
    "webdav" -> "WebDAV"
    else -> kind
}

/**
 * 卡片左上角那团源色，取的是图标的主色（飞牛蓝 / Emby 绿 / Jellyfin 紫 …），
 * 这样卡片和图标是一套颜色，不会出现「绿图标压在蓝卡上」。
 */
fun sourceBrandColor(kind: String, fallback: Color): Color = when (kind.lowercase()) {
    "fnos", "feiniu" -> Color(0xFF2E6BFF)
    "emby" -> Color(0xFF52B54B)
    "jellyfin" -> Color(0xFF9A63D2)
    "plex" -> Color(0xFFE5A00D)
    "local", "directory" -> Color(0xFF46586E)
    "p115" -> Color(0xFF1F6FEB)
    "quark" -> Color(0xFF4F7CFF)
    "strm" -> Color(0xFF7A5AF8)
    "smb", "cifs" -> Color(0xFF2A6CB8)
    "nfs" -> Color(0xFFC05020)
    "webdav" -> Color(0xFF0F7A96)
    else -> fallback
}

/**
 * 卡片副行里能区分源的那一段。
 *
 * 本地源的 base 是一长串应用私有路径，整段显示既挤又没有信息量；类型名已经说了
 * 「本地文件夹」，这里就不必再重复一遍，返回空串让调用方只显示类型。
 */
fun sourceShortAddress(kind: String, base: String): String {
    if (kind.equals("local", true) || kind.equals("directory", true) ||
        kind.equals("strm", true)) return ""
    if (kind.equals("p115", true) || kind.equals("quark", true)) return ""
    val trimmed = base.trim()
    val host = trimmed.substringAfter("://", trimmed).trimEnd('/')
    return host.substringBefore('/').ifBlank { trimmed }
}

/**
 * 「飞牛影视 · 192.168.0.15」；地址段为空时只留类型名。
 *
 * 本地源有多个目录时，地址段换成「N 个文件夹」——只看首目录会让人以为
 * 另一条路径丢了。手机上一行放不下完整路径，拼上去只会截成「2 个文件…」，
 * 反而像文件数；要看具体路径去编辑抽屉（那里一条一行）。
 */
fun sourceSubtitle(kind: String, base: String, paths: List<String> = emptyList()): String {
    val label = sourceKindLabel(kind)
    val dirs = paths.filter { it.isNotBlank() }
    if (dirs.size > 1) return "$label · ${dirs.size} 个文件夹"
    val addr = sourceShortAddress(kind, base)
    return if (addr.isBlank() || addr == label) label else "$label · $addr"
}


data class SourceMetric(val label: String, val count: Long?)

data class SourceMetrics(val shown: List<SourceMetric>, val more: Int)

fun sourceMetrics(
    libraries: List<MediaLibrary>,
    counts: Map<String, Long>,
    max: Int,
): SourceMetrics {
    if (libraries.isEmpty()) return SourceMetrics(emptyList(), 0)
    // 条目多的库排前面，拿不到计数的沉底，但仍显示（会是「—」）。
    val sorted = libraries.sortedByDescending { counts[it.id] ?: -1L }
    return SourceMetrics(
        shown = sorted.take(max).map { SourceMetric(it.title, counts[it.id]) },
        more = (sorted.size - max).coerceAtLeast(0),
    )
}

/** 「刚刚 / 12 分钟前 / 3 小时前 / 2 天前 / 2025-11-02」。 */
fun relativeTime(at: Long, now: Long = System.currentTimeMillis()): String {
    if (at <= 0) return ""
    val delta = (now - at).coerceAtLeast(0)
    return when {
        delta < 60_000 -> "刚刚"
        delta < 3_600_000 -> "${delta / 60_000} 分钟前"
        delta < 86_400_000 -> "${delta / 3_600_000} 小时前"
        delta < 30L * 86_400_000 -> "${delta / 86_400_000} 天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(at))
    }
}


/**
 * 把适配器抛上来的英文 HTTP 错误收成一句人话。
 *
 * 原始错误里有 URL 和状态码，对排查有用，但一行放不下也不会有人读；
 * 设置页里点「重连」失败时会再往 logcat 打一次原文。
 */
fun friendlyError(raw: String?): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return "连接失败"
    return when {
        text.contains("401") || text.contains("403") -> "用户名或密码不对"
        text.contains("网络需要网页认证") -> "网络需要网页认证，先用浏览器登录一次"
        // 准入系统对没登录过的设备不是重定向就是直接 RST，两种都给同一句自救提示。
        text.contains("reset by peer", true) ||
            text.contains("Connection reset", true) -> "连接被网络拦截，先在浏览器登录网络"
        text.contains("timed out", true) ||
            text.contains("timeout", true) ||
            text.contains("error sending request", true) -> "连不上服务器，检查地址和网络"
        text.contains("connection refused", true) -> "服务器拒绝了连接"
        text.contains("No such host", true) || text.contains("dns", true) -> "域名解析失败"
        else -> text
    }
}
