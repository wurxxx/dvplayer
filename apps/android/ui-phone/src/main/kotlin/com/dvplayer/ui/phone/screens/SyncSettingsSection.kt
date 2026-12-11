package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.dvplayer.core.DanmakuSettingsCodec
import com.dvplayer.core.Native
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SubtitleStyleCodec
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.ui.phone.data.HomeLibraryEntry
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.data.LibraryCollageOptions
import com.dvplayer.data.LibraryCollageStyle
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.data.SyncCatalog
import com.dvplayer.ui.phone.data.SyncPrefs
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

private val syncJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/** 设置页「WebDAV 同步」：远端、口令、同步项清单。 */
@Composable
fun SyncSettingsSection(
    repo: DvRepository,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
) {
    val context = LocalContext.current
    val p = DvTheme.palette
    val prefs = remember { SyncPrefs(context) }
    val homePrefs = remember { HomeLibraryPrefs(context) }
    val scope = rememberCoroutineScope()

    var remoteUrl by remember { mutableStateOf(prefs.remoteUrl) }
    var username by remember { mutableStateOf(prefs.username) }
    var password by remember { mutableStateOf(prefs.password) }
    var passphrase by remember { mutableStateOf(prefs.passphrase) }
    var categories by remember { mutableStateOf(prefs.categories) }
    var includeCredentials by remember { mutableStateOf(prefs.includeCredentials) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusError by remember { mutableStateOf(false) }
    var scrapeBytes by remember { mutableStateOf(0L) }
    var scrapeItems by remember { mutableStateOf(0) }

    fun refreshStats() {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                Native.scrapeSync("""{"op":"stats","dataDir":"${context.filesDir.absolutePath}"}""")
            }
            runCatching {
                val data = syncJson.parseToJsonElement(result).jsonObject["data"]?.jsonObject
                scrapeItems = data?.get("items")?.jsonPrimitive?.intOrNull ?: 0
                scrapeBytes = (data?.get("posterBytes")?.jsonPrimitive?.longValueOrNull() ?: 0L) +
                    (data?.get("nfoBytes")?.jsonPrimitive?.longValueOrNull() ?: 0L)
            }
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) { refreshStats() }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("WebDAV 同步", style = DvType.Body, color = p.text)
        Text(
            "配置加密后同步到 WebDAV。口令只在本机使用；清单和状态不同步。",
            style = DvType.Micro,
            color = p.faint,
        )
        OutlinedTextField(
            value = remoteUrl,
            onValueChange = { remoteUrl = it },
            label = { Text("WebDAV 地址") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = username,
            onValueChange = { username = it },
            label = { Text("用户名") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text("密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = passphrase,
            onValueChange = { passphrase = it },
            label = { Text("同步口令（至少 8 位）") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            modifier = Modifier.fillMaxWidth(),
        )

        Text("同步哪些数据", style = DvType.Body, color = p.text)
        SyncCatalog.categories.forEach { category ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(category.title, style = DvType.Micro, color = p.text)
                    Text(
                        category.detail,
                        style = DvType.Micro,
                        color = if (category.risky) p.accentInk else p.faint,
                    )
                }
                DvToggle(categories.contains(category.id)) { on ->
                    categories = if (on) categories + category.id else categories - category.id
                }
            }
        }
        if (categories.contains("servers")) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "包含服务器登录凭据（加密上传）",
                    style = DvType.Micro,
                    color = p.text,
                    modifier = Modifier.weight(1f),
                )
                DvToggle(includeCredentials) { includeCredentials = it }
            }
        }
        if (categories.contains("scrapes")) {
            Text(
                "刮削缓存：$scrapeItems 条 · ${formatBytes(scrapeBytes)}",
                style = DvType.Micro,
                color = p.faint,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(
                enabled = !busy && remoteUrl.isNotBlank() &&
                    passphrase.length >= 8 && categories.isNotEmpty(),
                onClick = {
                    prefs.update(
                        remoteUrl = remoteUrl,
                        username = username,
                        password = password,
                        passphrase = passphrase,
                        categories = categories,
                        includeCredentials = includeCredentials,
                    )
                    busy = true
                    status = null
                    scope.launch {
                        val device = buildJsonObject {
                            put("name", android.os.Build.MODEL)
                            put("platform", "Android")
                            put("appVersion", context.packageManager
                                .getPackageInfo(context.packageName, 0).versionName ?: "")
                        }
                        val sections = buildSections(
                            context = context,
                            repo = repo,
                            playback = playback,
                            subtitleStyle = subtitleStyle,
                            danmaku = danmaku,
                            homePrefs = homePrefs,
                            selected = categories,
                            includeCredentials = includeCredentials,
                        )
                        val payload = buildJsonObject {
                            put("dataDir", context.filesDir.absolutePath)
                            putJsonObject("remote") {
                                put("baseUrl", remoteUrl)
                                put("username", username)
                                put("password", password)
                                put("allowHttp", true)
                                put("allowSelfSigned", false)
                            }
                            put("passphrase", passphrase)
                            put("mode", "auto")
                            put("firstSync", "merge")
                            putJsonObject("sections") {
                                sections.forEach { (key, value) -> put(key, value) }
                            }
                            putJsonObject("supportedKeys") {
                                putJsonArray("sources") {
                                    listOf("name", "kind", "base", "username", "password",
                                        "lines", "lineNames").forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("strmLibraries") {
                                    listOf("name", "kind", "base", "paths", "onlineScrape")
                                        .forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("libraries") {
                                    add(JsonPrimitive("home")); add(JsonPrimitive("collage"))
                                }
                                putJsonArray("playback") {
                                    listOf("bufferSizeMb", "autoNext", "hdr10PlusToMedia3")
                                        .forEach { add(JsonPrimitive(it)) }
                                }
                            }
                            putJsonObject("clocks") {}
                            putJsonArray("degraded") {}
                            put("allowRollback", false)
                            putJsonArray("enabledSections") {
                                SyncCatalog.enabledSections(categories)
                                    .forEach { add(JsonPrimitive(it)) }
                            }
                            put("device", device)
                        }
                        val result = withContext(Dispatchers.IO) {
                            Native.syncCall("sync", payload.toString())
                        }
                        busy = false
                        val parsed = runCatching { syncJson.parseToJsonElement(result).jsonObject }
                            .getOrNull()
                        if (parsed?.get("ok")?.jsonPrimitive?.booleanOrNull != true) {
                            statusError = true
                            status = parsed?.get("error")?.jsonPrimitive?.content ?: "同步失败"
                            return@launch
                        }
                        val data = parsed["data"]?.jsonObject
                        val changed = applySections(
                            context = context,
                            repo = repo,
                            playback = playback,
                            subtitleStyle = subtitleStyle,
                            danmaku = danmaku,
                            homePrefs = homePrefs,
                            packageData = data,
                            selected = categories,
                        )
                        // 应用成功不等于基线推进：核心要 commit 才会把 pending 包
                        // 写成 last 并更新 sections，否则冲突检测永远是首次合并。
                        val packageId = data?.get("packageId")?.jsonPrimitive?.content
                        if (data?.get("pending")?.jsonPrimitive?.booleanOrNull == true &&
                            !packageId.isNullOrEmpty()
                        ) {
                            val commitPayload = buildJsonObject {
                                put("dataDir", context.filesDir.absolutePath)
                                put("packageId", packageId)
                            }
                            val commitResult = withContext(Dispatchers.IO) {
                                Native.syncCall("commit", commitPayload.toString())
                            }
                            val commitOk = runCatching {
                                syncJson.parseToJsonElement(commitResult).jsonObject["ok"]
                                    ?.jsonPrimitive?.booleanOrNull == true
                            }.getOrDefault(false)
                            if (!commitOk) {
                                statusError = true
                                status = "已应用，基线提交失败"
                                return@launch
                            }
                        }
                        if (changed) repo.connect()
                        refreshStats()
                        statusError = false
                        status = data?.get("status")?.jsonPrimitive?.content ?: "done"
                    }
                },
            ) { Text(if (busy) "同步中…" else "立即同步") }
        }
        status?.let {
            Text(it, style = DvType.Micro, color = if (statusError) p.accentInk else p.faint)
        }
    }
}

private fun buildSections(
    context: android.content.Context,
    repo: DvRepository,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    homePrefs: HomeLibraryPrefs,
    selected: Set<String>,
    includeCredentials: Boolean,
): Map<String, JsonElement> {
    val sections = mutableMapOf<String, JsonElement>()
    val dataDir = context.filesDir.absolutePath
    if (selected.contains("servers")) {
        val items = repo.configs
            .filter { it.kind !in setOf("local", "strm", "p115", "quark") }
            .map {
                buildJsonObject {
                    put("id", it.id)
                    put("data", sourceJson(it, includeCredentials))
                }
            }
        sections["sources"] = buildJsonObject {
            put("kind", "list"); put("items", JsonArray(items))
        }
    }
    if (selected.contains("strm")) {
        val items = repo.configs.filter { it.kind == "strm" }.map {
            buildJsonObject { put("id", it.id); put("data", sourceJson(it, includeCredentials)) }
        }
        sections["strmLibraries"] = buildJsonObject {
            put("kind", "list"); put("items", JsonArray(items))
        }
    }
    if (selected.contains("libraries")) {
        // 只导出本机源会把「对方源的条目」变成删除；把上次应用后留下的
        // 非本机源也一起导出，两端源集合不同也不会互相删或报冲突。
        val localIds = repo.configs.map { it.id }
        val extraIds = (homePrefs.allIds() + repo.libraryCollagePrefs.ids)
            .filter { it !in localIds }
            .sorted()
        val items = (localIds + extraIds).map { id ->
            val home = homePrefs.entries(id).map { entry ->
                buildJsonObject {
                    put("id", entry.id); put("alias", entry.alias); put("hidden", entry.hidden)
                }
            }
            val collage = repo.libraryCollagePrefs[id]
            buildJsonObject {
                put("id", id)
                putJsonObject("data") {
                    put("home", JsonArray(home))
                    putJsonObject("collage") {
                        put("enabled", collage.enabled)
                        put("style", collage.style.storedValue)
                    }
                }
            }
        }
        sections["libraries"] = buildJsonObject {
            put("kind", "map"); put("items", JsonArray(items))
        }
    }
    if (selected.contains("player")) {
        sections["playback"] = buildJsonObject {
            put("kind", "value")
            putJsonObject("data") {
                put("bufferSizeMb", playback.bufferSizeMb)
                put("autoNext", playback.autoNext)
                put("hdr10PlusToMedia3", playback.hdr10PlusToMedia3)
            }
        }
        sections["subtitles"] = buildJsonObject {
            put("kind", "value")
            putJsonObject("data") {
                put("style", anyJson(SubtitleStyleCodec.encode(subtitleStyle.style)))
            }
        }
        sections["danmaku"] = buildJsonObject {
            put("kind", "value")
            putJsonObject("data") {
                put("settings", anyJson(DanmakuSettingsCodec.encode(danmaku.settings)))
            }
        }
    }
    if (selected.contains("history")) {
        val result = Native.progressSync("""{"op":"export","dataDir":"$dataDir"}""")
        resultData(result)?.let { sections["history"] = it }
    }
    if (selected.contains("scrapes")) {
        val result = Native.scrapeSync("""{"op":"export","dataDir":"$dataDir"}""")
        resultData(result)?.let { sections["scrapes"] = it }
    }
    if (selected.contains("cloudAuth")) {
        sections["cloudAuth"] = buildJsonObject {
            put("kind", "map"); put("items", buildJsonArray {})
        }
    }
    return sections
}

private fun applySections(
    context: android.content.Context,
    repo: DvRepository,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    homePrefs: HomeLibraryPrefs,
    packageData: JsonObject?,
    selected: Set<String>,
): Boolean {
    val sections = packageData?.get("package")?.jsonObject?.get("sections")?.jsonObject
        ?: return false
    var changed = false
    val dataDir = context.filesDir.absolutePath
    if (selected.contains("servers")) {
        sections["sources"]?.let { section ->
            val remote = decodeSources(section, repo.configs)
            var kept = repo.configs.filter { it.kind in setOf("local", "strm", "p115", "quark") }
            remote.forEach { source ->
                val old = repo.configs.firstOrNull { it.id == source.id }
                val next = source.copy(dataDir = old?.dataDir ?: source.dataDir,
                    proxy = old?.proxy ?: source.proxy)
                kept = kept.filterNot { it.id == next.id } + next
            }
            repo.replaceSources(kept)
            changed = true
        }
    }
    if (selected.contains("strm")) {
        sections["strmLibraries"]?.let { section ->
            val remote = decodeSources(section, repo.configs)
            var kept = repo.configs.filterNot { it.kind == "strm" }
            remote.forEach { source ->
                val old = repo.configs.firstOrNull { it.id == source.id }
                val next = source.copy(kind = "strm", dataDir = old?.dataDir ?: source.dataDir)
                kept = kept.filterNot { it.id == next.id } + next
            }
            repo.replaceSources(kept)
            changed = true
        }
    }
    if (selected.contains("libraries")) {
        sections["libraries"]?.jsonObject?.get("items")?.jsonArray?.forEach { item ->
            val id = item.jsonObject["id"]?.jsonPrimitive?.content ?: return@forEach
            val data = item.jsonObject["data"]?.jsonObject ?: return@forEach
            val home = data["home"]?.jsonArray?.mapNotNull { entry ->
                val obj = entry.jsonObject
                val entryId = obj["id"]?.jsonPrimitive?.content ?: return@mapNotNull null
                HomeLibraryEntry(
                    id = entryId,
                    alias = obj["alias"]?.jsonPrimitive?.content.orEmpty(),
                    hidden = obj["hidden"]?.jsonPrimitive?.booleanOrNull ?: false,
                )
            }
            if (home != null) homePrefs.replace(id, home)
            data["collage"]?.jsonObject?.let { collage ->
                repo.libraryCollagePrefs.save(
                    id,
                    LibraryCollageOptions(
                        enabled = collage["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                        style = LibraryCollageStyle.fromStored(
                            collage["style"]?.jsonPrimitive?.content,
                        ),
                    ),
                )
            }
        }
    }
    if (selected.contains("player")) {
        sections["playback"]?.jsonObject?.get("data")?.jsonObject?.let { data ->
            data["bufferSizeMb"]?.jsonPrimitive?.intOrNull?.let { playback.chooseBuffer(it) }
            data["autoNext"]?.jsonPrimitive?.booleanOrNull?.let { playback.chooseAutoNext(it) }
            data["hdr10PlusToMedia3"]?.jsonPrimitive?.booleanOrNull?.let {
                playback.chooseHdr10PlusToMedia3(it)
            }
        }
        sections["subtitles"]?.jsonObject?.get("data")?.jsonObject?.get("style")?.jsonObject?.let {
            subtitleStyle.update(SubtitleStyleCodec.decode(it.toAnyMap()))
        }
        sections["danmaku"]?.jsonObject?.get("data")?.jsonObject?.get("settings")?.jsonObject
            ?.let { danmaku.update(DanmakuSettingsCodec.decode(it.toAnyMap())) }
    }
    if (selected.contains("history")) {
        sections["history"]?.let {
            Native.progressSync("""{"op":"apply","dataDir":"$dataDir","section":${it}}""")
        }
    }
    if (selected.contains("scrapes")) {
        sections["scrapes"]?.let {
            Native.scrapeSync("""{"op":"apply","dataDir":"$dataDir","section":${it}}""")
        }
    }
    return changed
}

private fun decodeSources(section: JsonElement, local: List<SourceConfig>): List<SourceConfig> =
    section.jsonObject["items"]?.jsonArray?.mapNotNull { item ->
        if (item.jsonObject["deleted"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
        val data = item.jsonObject["data"]?.jsonObject ?: return@mapNotNull null
        // 关闭「包含服务器登录凭据」时包内没有 password 字段；按同 id 保留
        // 本机密码，避免把源应用成无密码（或解码异常）状态。
        val withPassword = if ("password" !in data) {
            val id = data["id"]?.jsonPrimitive?.content
            JsonObject(
                data + ("password" to JsonPrimitive(
                    local.firstOrNull { it.id == id }?.password ?: "",
                )),
            )
        } else {
            data
        }
        runCatching {
            syncJson.decodeFromJsonElement(SourceConfig.serializer(), withPassword)
        }.getOrNull()
    }.orEmpty()

private fun sourceJson(source: SourceConfig, includeCredentials: Boolean): JsonObject {
    val base = syncJson.encodeToJsonElement(SourceConfig.serializer(), source).jsonObject
    return JsonObject(
        base.filterKeys {
            it !in setOf("dataDir", "proxy", "allowSelfSigned") &&
                (includeCredentials || it != "password")
        },
    )
}

private fun resultData(result: String): JsonElement? =
    runCatching { syncJson.parseToJsonElement(result).jsonObject["data"] }.getOrNull()

private fun anyJson(value: Map<String, Any?>): JsonObject =
    JsonObject(value.mapValues { (_, item) -> primitive(item) })

private fun primitive(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    is String -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}

private fun JsonObject.toAnyMap(): Map<String, Any?> = entries.associate { (key, value) ->
    key to when (value) {
        is JsonPrimitive -> value.booleanOrNull ?: value.doubleOrNull ?: value.content
        else -> null
    }
}

private fun JsonPrimitive.longValueOrNull(): Long? = content.toLongOrNull()

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}
