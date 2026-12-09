package com.dvplayer.ui.phone.data

import com.dvplayer.core.MediaLibrary

/**
 * 一个媒体库在首页上的显示设置。
 *
 * [alias] 只改本机显示名，空 = 用服务器原名；[hidden] 只影响首页入口，
 * 不改服务器上的库，也不影响搜索 / 详情。
 */
data class HomeLibraryEntry(
    val id: String,
    val alias: String = "",
    val hidden: Boolean = false,
)

/** 解析后的库：显示名已经套过别名，[hidden] 表示是否从首页隐藏。 */
data class HomeLibraryItem(
    val library: MediaLibrary,
    val title: String,
    val hidden: Boolean,
)

/**
 * 首页媒体库的顺序 / 别名 / 可见性。
 *
 * 规则三端一致（macOS `HomeLibraries.swift`、Windows `HomeLibraryConfig.cs`）：
 * - 配置里有的按配置顺序；服务器新出现、配置里没有的追加到末尾并默认显示；
 * - 配置里已不存在的 id 忽略；
 * - 别名去首尾空白、最多 [MAX_ALIAS] 个字符，空 = 用 [fallbackTitle] 清洗过的原名；
 * - 别名是用户自己起的名字，不再走文件名清洗。
 */
object HomeLibraryConfig {
    const val MAX_ALIAS = 24

    fun normalize(
        libs: List<MediaLibrary>,
        entries: List<HomeLibraryEntry>,
    ): List<HomeLibraryEntry> {
        val known = libs.mapTo(HashSet()) { it.id }
        val seen = HashSet<String>()
        val result = ArrayList<HomeLibraryEntry>(libs.size)
        entries.forEach { entry ->
            if (entry.id.isBlank() || entry.id !in known || !seen.add(entry.id)) return@forEach
            result += entry.copy(alias = entry.alias.trim().take(MAX_ALIAS))
        }
        libs.forEach { lib ->
            if (seen.add(lib.id)) result += HomeLibraryEntry(lib.id)
        }
        return result
    }

    fun resolve(
        libs: List<MediaLibrary>,
        entries: List<HomeLibraryEntry>,
        fallbackTitle: (String) -> String,
    ): List<HomeLibraryItem> {
        val byId = libs.associateBy { it.id }
        return normalize(libs, entries).map { entry ->
            val lib = byId.getValue(entry.id)
            HomeLibraryItem(
                library = lib,
                title = entry.alias.ifBlank { fallbackTitle(lib.title) },
                hidden = entry.hidden,
            )
        }
    }
}
