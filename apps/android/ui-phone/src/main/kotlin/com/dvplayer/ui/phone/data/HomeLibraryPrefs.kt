package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.dvplayer.core.MediaLibrary
import org.json.JSONArray
import org.json.JSONObject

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

    fun entries(sourceId: String): List<HomeLibraryEntry> =
        decode(prefs.getString(KEY_HOME + sourceId, null))

    fun resolve(
        sourceId: String,
        libs: List<MediaLibrary>,
        fallbackTitle: (String) -> String,
    ): List<HomeLibraryItem> =
        HomeLibraryConfig.resolve(libs, entries(sourceId), fallbackTitle)

    /** 把 [fromId] 挪到 [toId] 的位置（拖动排序）。 */
    fun move(sourceId: String, libs: List<MediaLibrary>, fromId: String, toId: String) {
        update(sourceId, libs) { list ->
            val from = list.indexOfFirst { it.id == fromId }
            val to = list.indexOfFirst { it.id == toId }
            if (from < 0 || to < 0 || from == to) return@update false
            val item = list.removeAt(from)
            list.add(to.coerceIn(0, list.size), item)
            true
        }
    }

    fun setHidden(
        sourceId: String,
        libs: List<MediaLibrary>,
        libraryId: String,
        hidden: Boolean,
    ) {
        update(sourceId, libs) { list ->
            val index = list.indexOfFirst { it.id == libraryId }
            if (index < 0 || list[index].hidden == hidden) return@update false
            list[index] = list[index].copy(hidden = hidden)
            true
        }
    }

    /** 空字符串 = 恢复服务器原名。 */
    fun rename(
        sourceId: String,
        libs: List<MediaLibrary>,
        libraryId: String,
        alias: String,
    ) {
        val trimmed = alias.trim().take(HomeLibraryConfig.MAX_ALIAS)
        update(sourceId, libs) { list ->
            val index = list.indexOfFirst { it.id == libraryId }
            if (index < 0 || list[index].alias == trimmed) return@update false
            list[index] = list[index].copy(alias = trimmed)
            true
        }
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
        block: (MutableList<HomeLibraryEntry>) -> Boolean,
    ) {
        // 先把服务器新出现的库补进来再改：只存配置里那几条的话，
        // 第一次拖动会把没动过的库全挤到后面。
        val draft = HomeLibraryConfig.normalize(libs, entries(sourceId)).toMutableList()
        if (!block(draft)) return
        val normalized = HomeLibraryConfig.normalize(libs, draft)
        prefs.edit().putString(KEY_HOME + sourceId, encode(normalized)).apply()
        revision += 1
    }

    private fun encode(entries: List<HomeLibraryEntry>): String {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("alias", entry.alias)
                    .put("hidden", entry.hidden),
            )
        }
        return array.toString()
    }

    private fun decode(raw: String?): List<HomeLibraryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").trim()
                if (id.isEmpty()) {
                    null
                } else {
                    HomeLibraryEntry(
                        id = id,
                        alias = item.optString("alias"),
                        hidden = item.optBoolean("hidden"),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private companion object {
        const val FILE = "dv_home"
        const val KEY_HOME = "home_library."
    }
}
