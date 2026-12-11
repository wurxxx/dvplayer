package com.dvplayer.ui.phone.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * WebDAV 选择性同步的本机设置。
 *
 * 口令只在本机使用，不上传；清单本身也不同步。字段与桌面端
 * `AppSettings.sync*` 同名同语义。
 */
class SyncPrefs(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var remoteUrl by mutableStateOf(sp.getString(KEY_URL, "").orEmpty())
        private set
    var username by mutableStateOf(sp.getString(KEY_USER, "").orEmpty())
        private set
    var password by mutableStateOf(sp.getString(KEY_PASSWORD, "").orEmpty())
        private set
    var passphrase by mutableStateOf(sp.getString(KEY_PASSPHRASE, "").orEmpty())
        private set
    var categories by mutableStateOf(
        sp.getStringSet(KEY_CATEGORIES, null)?.toSet() ?: SyncCatalog.defaults.toSet(),
    )
        private set
    var includeCredentials by mutableStateOf(sp.getBoolean(KEY_CREDENTIALS, true))
        private set

    fun update(
        remoteUrl: String = this.remoteUrl,
        username: String = this.username,
        password: String = this.password,
        passphrase: String = this.passphrase,
        categories: Set<String> = this.categories,
        includeCredentials: Boolean = this.includeCredentials,
    ) {
        this.remoteUrl = remoteUrl.trim()
        this.username = username
        this.password = password
        this.passphrase = passphrase
        this.categories = categories
        this.includeCredentials = includeCredentials
        sp.edit()
            .putString(KEY_URL, remoteUrl.trim())
            .putString(KEY_USER, username)
            .putString(KEY_PASSWORD, password)
            .putString(KEY_PASSPHRASE, passphrase)
            .putStringSet(KEY_CATEGORIES, categories)
            .putBoolean(KEY_CREDENTIALS, includeCredentials)
            .apply()
    }

    private companion object {
        const val FILE = "dv_sync"
        const val KEY_URL = "remote_url"
        const val KEY_USER = "username"
        const val KEY_PASSWORD = "password"
        const val KEY_PASSPHRASE = "passphrase"
        const val KEY_CATEGORIES = "categories"
        const val KEY_CREDENTIALS = "include_credentials"
    }
}

/** 同步清单。三端 id、顺序、默认值一致；`sections` 是核心分区名。 */
object SyncCatalog {
    data class Category(
        val id: String,
        val title: String,
        val detail: String,
        val risky: Boolean,
        val sections: List<String>,
        val enabledByDefault: Boolean,
    )

    val categories: List<Category> = listOf(
        Category("servers", "服务器配置", "Emby / 飞牛 / Plex 等地址、用户名与线路",
            false, listOf("sources"), true),
        Category("libraries", "媒体库与显示偏好", "首页库顺序、别名、封面风格",
            false, listOf("libraries"), true),
        Category("player", "播放、字幕与弹幕", "缓冲、自动下一集、字幕样式、弹幕设置",
            false, listOf("playback", "subtitles", "danmaku"), true),
        Category("history", "观看记录 / 进度", "本机本地、STRM、网盘源的进度文件",
            false, listOf("history"), true),
        Category("scrapes", "刮削数据（NFO / 海报）", "手动刮削的元数据与本地缓存，可能较大",
            false, listOf("scrapes"), true),
        Category("strm", "STRM 库定义", "STRM 文件夹路径与联网刮削开关",
            false, listOf("strmLibraries"), true),
        Category("cloudAuth", "网盘登录态", "115 / 夸克 Cookie，默认不同步，风险最高",
            true, listOf("cloudAuth"), false),
    )

    val defaults: List<String> = categories.filter { it.enabledByDefault }.map { it.id }

    fun sections(id: String): List<String> =
        categories.firstOrNull { it.id == id }?.sections.orEmpty()

    fun enabledSections(selected: Set<String>): List<String> =
        selected.flatMap { sections(it) }.distinct().sorted()
}
