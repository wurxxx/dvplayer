package com.dvplayer.data

import android.content.Context
import org.json.JSONObject

/**
 * 音轨 / 字幕偏好：按媒体条目存（和桌面版 TrackPrefsStore 同口径），
 * 详情页选一次，播放页起播时按身份套上。
 *
 * 存的不光有下标，还有选的时候的语言 / 标题（[Identity]）：各集轨道布局
 * 可能不同，套用时下标越界或语言 / 标题对不上就按语言 / 标题重找
 * （对应桌面版 matchedAudioTrack / matchedSubtitleTrack），避免把「这一条
 * 的下标」粘到「布局不同的另一条」上。
 *
 * 下标语义：-1 表示没选过（交给播放器自己决定），字幕另有 -2
 * （[SUBTITLE_OFF]）表示用户明确关掉。
 */
object TrackPrefs {
    private const val FILE = "dv_tracks"
    private const val KEY_MAP = "items_json"

    /** 字幕「关闭」：-1 是没选过（播放器默认），-2 才是用户明确关掉。 */
    const val SUBTITLE_OFF = -2

    /** 轨道身份：存的下标 + 存的时候的语言 / 标题（没有记录为 null 语言）。 */
    data class Identity(val index: Int, val language: String?, val title: String?)

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun readMap(context: Context): JSONObject =
        runCatching { JSONObject(prefs(context).getString(KEY_MAP, "{}")) }
            .getOrDefault(JSONObject())

    private fun writeMap(context: Context, map: JSONObject) {
        prefs(context).edit().putString(KEY_MAP, map.toString()).apply()
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).ifEmpty { null } else null

    private fun readIdentity(context: Context, itemId: String, field: String): Identity? {
        val entry = readMap(context).optJSONObject(itemId) ?: return null
        if (!entry.has("${field}Index")) return null
        return Identity(
            index = entry.optInt("${field}Index", -1),
            language = entry.optStringOrNull("${field}Language"),
            title = entry.optStringOrNull("${field}Title"),
        )
    }

    private fun saveIdentity(
        context: Context,
        itemId: String,
        field: String,
        index: Int,
        language: String?,
        title: String?,
    ) {
        val map = readMap(context)
        val entry = map.optJSONObject(itemId) ?: JSONObject()
        entry.put("${field}Index", index)
        if (language == null) entry.put("${field}Language", JSONObject.NULL)
        else entry.put("${field}Language", language)
        if (title == null) entry.put("${field}Title", JSONObject.NULL)
        else entry.put("${field}Title", title)
        map.put(itemId, entry)
        writeMap(context, map)
    }

    /** 这条目存过的音轨身份；null = 没选过。 */
    fun audioIdentity(context: Context, itemId: String): Identity? =
        readIdentity(context, itemId, "audio")

    /** 这条目存过的字幕身份（index 可能是 [SUBTITLE_OFF]）；null = 没选过。 */
    fun subtitleIdentity(context: Context, itemId: String): Identity? =
        readIdentity(context, itemId, "sub")

    fun setAudioIndex(context: Context, itemId: String, index: Int, language: String?, title: String?) {
        saveIdentity(context, itemId, "audio", index, language, title)
    }

    fun setSubtitleIndex(context: Context, itemId: String, index: Int, language: String?, title: String?) {
        saveIdentity(context, itemId, "sub", index, language, title)
    }
}
