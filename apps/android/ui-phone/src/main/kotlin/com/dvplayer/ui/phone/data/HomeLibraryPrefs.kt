package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.MediaLibrary
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray

/**
 * 首页库配置的纯逻辑：列表改写 + JSON 编解码。
 *
 * 从 [HomeLibraryPrefs] 里拆出来是为了能在 JVM 单测里跑（prefs 本体要吃
 * Context / SharedPreferences）。语义和原来一致：
 * - 改写函数返回 null = 没有变化（调用方不写盘、不 bump revision）；
 * - decode 对损坏数据兜底成空列表（等于「没配置过」，normalize 会补全默认）。
 */
internal object HomeLibraryStore {

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class EntryJson(
        val id: String,
        val alias: String = "",
        val hidden: Boolean = false,
    )

    fun encode(entries: List<HomeLibraryEntry>): String =
        json.encodeToString(
            ListSerializer(EntryJson.serializer()),
            entries.map { EntryJson(it.id, it.alias, it.hidden) },
        )

    fun decode(raw: String?): List<HomeLibraryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = json.parseToJsonElement(raw).jsonArray
            array.mapNotNull { element ->
                // 单条坏了只丢那一条，不把整份配置连坐。
                runCatching { json.decodeFromJsonElement(EntryJson.serializer(), element) }
                    .getOrNull()
                    ?.takeIf { it.id.isNotBlank() }
                    ?.let { HomeLibraryEntry(id = it.id.trim(), alias = it.alias, hidden = it.hidden) }
            }
        }.getOrDefault(emptyList())
    }

    /** 把 [fromId] 挪到 [toId] 的位置（拖动排序）；没变化返回 null。 */
    fun move(
        list: MutableList<HomeLibraryEntry>,
        fromId: String,
        toId: String,
    ): List<HomeLibraryEntry>? {
        val from = list.indexOfFirst { it.id == fromId }
        val to = list.indexOfFirst { it.id == toId }
        if (from < 0 || to < 0 || from == to) return null
        val item = list.removeAt(from)
        list.add(to.coerceIn(0, list.size), item)
        return list.toList()
    }

    fun setHidden(
        list: MutableList<HomeLibraryEntry>,
        libraryId: String,
        hidden: Boolean,
    ): List<HomeLibraryEntry>? {
        val index = list.indexOfFirst { it.id == libraryId }
        if (index < 0 || list[index].hidden == hidden) return null
        list[index] = list[index].copy(hidden = hidden)
        return list.toList()
    }

    /** 空字符串 = 恢复服务器原名；没变化返回 null。 */
    fun rename(
        list: MutableList<HomeLibraryEntry>,
        libraryId: String,
        alias: String,
    ): List<HomeLibraryEntry>? {
        val trimmed = alias.trim().truncateToGraphemes(HomeLibraryConfig.MAX_ALIAS)
        val index = list.indexOfFirst { it.id == libraryId }
        if (index < 0 || list[index].alias == trimmed) return null
        list[index] = list[index].copy(alias = trimmed)
        return list.toList()
    }
}

/**
 * 首页媒体库的顺序 / 别名 / 可见性。
 *
 * 按源各存一份 JSON（`dv_home`），不碰共享核心里那份源配置：这是纯界面偏好，
 * 桌面端的 settings.json 里对应 `homeLibraries`。
 *
 * [revision] 是 Compose 状态：写完 +1，首页和「我的媒体」页据此重排。
 */
class HomeLibraryPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var revision by mutableIntStateOf(0)
        private set

    /** 同步应用时整段替换。 */
    fun replace(sourceId: String, entries: List<HomeLibraryEntry>) {
        prefs.edit().putString(KEY_HOME + sourceId, HomeLibraryStore.encode(entries)).apply()
        revision += 1
    }

    fun entries(sourceId: String): List<HomeLibraryEntry> =
        HomeLibraryStore.decode(prefs.getString(KEY_HOME + sourceId, null))

    /** 所有存过的源 id，含本机已经没有的远端源（同步导出用）。 */
    fun allIds(): Set<String> =
        prefs.all.keys
            .filter { it.startsWith(KEY_HOME) }
            .map { it.removePrefix(KEY_HOME) }
            .toSet()

    fun resolve(
        sourceId: String,
        libs: List<MediaLibrary>,
        fallbackTitle: (String) -> String,
    ): List<HomeLibraryItem> =
        HomeLibraryConfig.resolve(libs, entries(sourceId), fallbackTitle)

    /** 把 [fromId] 挪到 [toId] 的位置（拖动排序）。 */
    fun move(sourceId: String, libs: List<MediaLibrary>, fromId: String, toId: String) {
        update(sourceId, libs) { list -> HomeLibraryStore.move(list, fromId, toId) }
    }

    fun setHidden(
        sourceId: String,
        libs: List<MediaLibrary>,
        libraryId: String,
        hidden: Boolean,
    ) {
        update(sourceId, libs) { list -> HomeLibraryStore.setHidden(list, libraryId, hidden) }
    }

    /** 空字符串 = 恢复服务器原名。 */
    fun rename(
        sourceId: String,
        libs: List<MediaLibrary>,
        libraryId: String,
        alias: String,
    ) {
        update(sourceId, libs) { list -> HomeLibraryStore.rename(list, libraryId, alias) }
    }

    /** 恢复默认顺序、原名，全部重新显示。 */
    fun reset(sourceId: String) {
        if (prefs.contains(KEY_HOME + sourceId)) {
            prefs.edit().remove(KEY_HOME + sourceId).apply()
            revision += 1
        }
    }

    /** 删源时一起清掉，免得以后重建同 id 的源还带着旧配置。 */
    fun forget(sourceId: String) = reset(sourceId)

    private fun update(
        sourceId: String,
        libs: List<MediaLibrary>,
        block: (MutableList<HomeLibraryEntry>) -> List<HomeLibraryEntry>?,
    ) {
        // 先把服务器新出现的库补进来再改：只存配置里那几条的话，
        // 第一次拖动会把没动过的库全挤到后面。
        val draft = HomeLibraryConfig.normalize(libs, entries(sourceId)).toMutableList()
        val edited = block(draft) ?: return
        val normalized = HomeLibraryConfig.normalize(libs, edited)
        prefs.edit().putString(KEY_HOME + sourceId, HomeLibraryStore.encode(normalized)).apply()
        revision += 1
    }

    private companion object {
        const val FILE = "dv_home"
        const val KEY_HOME = "home_library."
    }
}
