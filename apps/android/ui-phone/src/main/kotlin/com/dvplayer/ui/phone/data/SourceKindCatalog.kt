package com.dvplayer.ui.phone.data

/** 「添加」弹框里的类型分组；顺序就是界面上的顺序。 */
enum class SourceKindGroup(val title: String) {
    Storage("网盘与 NAS"),
    Media("媒体服务器"),
    Live("直播"),
}

/** 可添加的一种源。`id` 与核心适配器 / SourceConfig.kind 一致。 */
data class SourceKindEntry(
    val id: String,
    val label: String,
    val group: SourceKindGroup,
)

/**
 * 统一「添加」弹框的类型注册表（和 macOS `SourceKindCatalog`、Windows
 * `SourceKindCatalog` 同一份 id、顺序、分组与文案）。
 *
 * SMB / NFS / WebDAV 在桌面走系统挂载，Android 还没有这条流程，所以缺省这三种。
 * 115 / 夸克网盘三端都走扫码或 Cookie 登录。
 */
object SourceKindCatalog {
    val entries: List<SourceKindEntry> = listOf(
        SourceKindEntry(id = "local", label = "本地文件夹", group = SourceKindGroup.Storage),
        SourceKindEntry(id = "p115", label = "115 网盘", group = SourceKindGroup.Storage),
        SourceKindEntry(id = "quark", label = "夸克网盘", group = SourceKindGroup.Storage),
        SourceKindEntry(id = "strm", label = "STRM 文件夹", group = SourceKindGroup.Storage),
        SourceKindEntry(id = "fnos", label = "飞牛影视", group = SourceKindGroup.Media),
        SourceKindEntry(id = "emby", label = "Emby", group = SourceKindGroup.Media),
        SourceKindEntry(id = "jellyfin", label = "Jellyfin", group = SourceKindGroup.Media),
        SourceKindEntry(id = "plex", label = "Plex", group = SourceKindGroup.Media),
        SourceKindEntry(id = "iptv", label = "IPTV", group = SourceKindGroup.Live),
    )

    fun entries(group: SourceKindGroup): List<SourceKindEntry> =
        entries.filter { it.group == group }

    /** 有内容的组，按固定顺序。 */
    val groups: List<Pair<SourceKindGroup, List<SourceKindEntry>>> =
        SourceKindGroup.entries.mapNotNull { group ->
            entries(group).takeIf { it.isNotEmpty() }?.let { group to it }
        }

    /**
     * 某个入口允许出现的分组：只保留传入的组、去掉空组，顺序仍按枚举。
     *
     * 注册表本身不动（[entries] 仍是唯一真源），过滤只作用在弹框展示上：
     * 服务器页不显示「直播」，直播页不经过弹框。
     */
    fun groupsFor(allowed: Set<SourceKindGroup>): List<Pair<SourceKindGroup, List<SourceKindEntry>>> =
        groups.filter { it.first in allowed }

    fun entry(kind: String): SourceKindEntry? {
        val normalized = if (kind.equals("feiniu", true)) "fnos" else kind.lowercase()
        return entries.firstOrNull { it.id == normalized }
    }

    /** 内部别名归一到注册表 id（`feiniu` → `fnos`）；未知类型兜底到飞牛影视。 */
    fun normalize(kind: String): String = entry(kind)?.id ?: "fnos"
}
