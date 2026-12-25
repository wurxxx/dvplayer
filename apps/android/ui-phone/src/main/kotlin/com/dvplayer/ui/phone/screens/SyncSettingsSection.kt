package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dvplayer.core.DanmakuSettingsCodec
import com.dvplayer.core.DvCore
import com.dvplayer.core.Native
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SubtitleStyleCodec
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.design.clickableNoRipple
import com.dvplayer.ui.phone.data.HomeLibraryEntry
import com.dvplayer.ui.phone.data.HomeLibraryPrefs
import com.dvplayer.data.LibraryCollageOptions
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.LibraryCollageStyle
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackPrefs
import com.dvplayer.ui.phone.data.SubtitleStylePrefs
import com.dvplayer.ui.phone.data.SyncCatalog
import com.dvplayer.ui.phone.data.SyncPrefs
import com.dvplayer.ui.phone.data.markAndroidFollowUp
import com.dvplayer.ui.phone.data.runAndroidMaintainIfDue
import com.dvplayer.ui.phone.data.runAndroidObjectFlush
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
    discover: DiscoverPrefs,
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
    var newPassphrase by remember { mutableStateOf("") }
    var categories by remember { mutableStateOf(prefs.categories) }
    var refreshMinutes by remember { mutableStateOf(prefs.refreshMinutes) }
    var allowHttp by remember { mutableStateOf(prefs.allowHttp) }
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

    Column(Modifier.fillMaxWidth()) {
        // —— 组 1：连接（地址 / 用户名 / 密码 / 口令）——
        GroupTitle("连接")
        Spacer(Modifier.height(8.dp))
        CardBox {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                Text(
                    "把本机数据同步到 WebDAV。口令只在本机使用；清单和状态不同步。",
                    style = DvType.Micro,
                    color = p.faint,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                SettingsField("WebDAV 地址", remoteUrl) { remoteUrl = it }
                SettingDivider()
                SettingsField("用户名", username) { username = it }
                SettingDivider()
                SettingsField("密码", password, isSecret = true) { password = it }
                SettingDivider()
                SettingsField("同步口令（至少 8 位）", passphrase, isSecret = true) { passphrase = it }
                if (newPassphrase.isNotEmpty()) {
                    SettingDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).clickable {
                            if (busy || passphrase.length < 8 || newPassphrase.length < 8) return@clickable
                            busy = true
                            status = null
                            scope.launch {
                                val payload = buildJsonObject {
                                    put("dataDir", context.filesDir.absolutePath)
                                    putJsonObject("remote") {
                                        put("baseUrl", remoteUrl)
                                        put("username", username)
                                        put("password", password)
                                        put("allowHttp", allowHttp)
                                        put("allowSelfSigned", false)
                                    }
                                    put("passphrase", passphrase)
                                    put("newPassphrase", newPassphrase)
                                }
                                val raw = withContext(Dispatchers.IO) {
                                    Native.syncCall("v2.passphrase.change", payload.toString())
                                }
                                busy = false
                                val parsed = runCatching {
                                    syncJson.parseToJsonElement(raw).jsonObject
                                }.getOrNull()
                                if (parsed?.get("ok")?.jsonPrimitive?.booleanOrNull == true) {
                                    passphrase = newPassphrase
                                    newPassphrase = ""
                                    val saved = prefs.update(
                                        remoteUrl = remoteUrl,
                                        username = username,
                                        password = password,
                                        passphrase = passphrase,
                                        categories = categories,
                                        allowHttp = allowHttp,
                                        refreshMinutes = refreshMinutes,
                                    )
                                    if (!saved) {
                                        statusError = true
                                        status = "同步口令已更新，但本机保存失败；请重新填写"
                                    } else {
                                        statusError = false
                                        status = "同步口令已更新；其它设备请填写新口令"
                                    }
                                } else {
                                    statusError = true
                                    status = "更新口令失败：" +
                                        (parsed?.get("error")?.jsonPrimitive?.content ?: "未知错误")
                                }
                            }
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("更新同步口令", style = DvType.Caption, color = p.accentInk)
                    }
                }
                SettingDivider()
                SettingsField("新口令（留空不改）", newPassphrase, isSecret = true) { newPassphrase = it }
                SettingDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("允许明文 HTTP 连接", style = DvType.Caption, fontSize = DvType.CardTitle.fontSize, color = p.text)
                        Text("不安全，仅建议局域网或自建环境", style = DvType.Micro, color = p.accentInk)
                    }
                    DvToggle(allowHttp) { on -> allowHttp = on }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // —— 组 2：同步哪些数据（清单开关）——
        GroupTitle("同步哪些数据")
        Spacer(Modifier.height(8.dp))
        CardBox {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 12.dp)) {
                SyncCatalog.categories.forEachIndexed { index, category ->
                    if (index > 0) SettingDivider()
                    Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        category.title,
                        style = DvType.Caption,
                        fontSize = DvType.CardTitle.fontSize,
                        color = p.text,
                    )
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
                SettingDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
                        .clickable {
                            refreshMinutes = when (refreshMinutes) {
                                0 -> 5
                                5 -> 2
                                2 -> 1
                                else -> 0
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "自动刷新",
                            style = DvType.Caption,
                            fontSize = DvType.CardTitle.fontSize,
                            color = p.text,
                        )
                        Text(
                            when (refreshMinutes) {
                                0 -> "仅打开应用时同步"
                                1 -> "前台每 1 分钟"
                                2 -> "前台每 2 分钟"
                                else -> "前台每 5 分钟"
                            },
                            style = DvType.Micro,
                            color = p.faint,
                        )
                    }
                    Text("切换", style = DvType.Micro, color = p.accentInk)
                }
                if (categories.contains("scrapes")) {
                    SettingDivider()
                    Text(
                        "刮削缓存：$scrapeItems 条 · ${formatBytes(scrapeBytes)}",
                        style = DvType.Micro,
                        color = p.faint,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        val syncEnabled = !busy && remoteUrl.isNotBlank() &&
            passphrase.length >= 8 && categories.isNotEmpty()
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SyncActionButton(
                enabled = syncEnabled,
                busy = busy,
                onClick = sync@{
                    if (!prefs.update(
                            remoteUrl = remoteUrl,
                            username = username,
                            password = password,
                            passphrase = passphrase,
                            categories = categories,
                            allowHttp = allowHttp,
                            refreshMinutes = refreshMinutes,
                        )
                    ) {
                        statusError = true
                        status = "保存同步设置失败：安全存储不可用"
                        return@sync
                    }
                    busy = true
                    status = null
                    scope.launch {
                        val device = buildJsonObject {
                            put("name", android.os.Build.MODEL)
                            put("platform", "Android")
                            put("appVersion", context.packageManager
                                .getPackageInfo(context.packageName, 0).versionName ?: "")
                        }
                        val sections = runCatching {
                            buildSections(
                                context = context,
                                repo = repo,
                                playback = playback,
                                subtitleStyle = subtitleStyle,
                                danmaku = danmaku,
                                homePrefs = homePrefs,
                                discover = discover,
                                selected = categories,
                            )
                        }.getOrElse {
                            busy = false
                            statusError = true
                            status = "读取本机同步数据失败：${it.message ?: "未知错误"}"
                            return@launch
                        }
                        val payload = buildJsonObject {
                            put("dataDir", context.filesDir.absolutePath)
                            putJsonObject("remote") {
                                put("baseUrl", remoteUrl)
                                put("username", username)
                                put("password", password)
                                put("allowHttp", allowHttp)
                                put("allowSelfSigned", false)
                            }
                            put("passphrase", passphrase)
                            put("mode", "manual")
                            put("manual", true)
                            put("firstSync", "merge")
                            putJsonObject("sections") {
                                sections.forEach { (key, value) -> put(key, value) }
                            }
                            putJsonObject("supportedKeys") {
                                putJsonArray("sources") {
                                    listOf("name", "kind", "base", "username", "password",
                                        "lines", "lineNames").forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("customSources") {
                                    listOf("name", "assetId", "manifest", "packageBase64", "state")
                                        .forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("strmLibraries") {
                                    listOf("name", "kind", "base", "paths", "onlineScrape")
                                        .forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("libraries") {
                                    add(JsonPrimitive("home")); add(JsonPrimitive("collage"))
                                }
                                putJsonArray("cloudAuth") {}
                                putJsonArray("preferences") { add(JsonPrimitive("scrapePreferences")) }
                                putJsonArray("services") {
                                    listOf("tmdbApiKey", "tmdbProxy", "moviePilotUrl", "moviePilotToken")
                                        .forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonArray("playback") {
                                    listOf("bufferSizeMb", "autoNext", "hdr10PlusToMedia3")
                                        .forEach { add(JsonPrimitive(it)) }
                                }
                            }
                            putJsonObject("clocks") {}
                            putJsonArray("degraded") {}
                            put("allowRollback", false)
                            if (!prefs.cloudAuthBaselineReset &&
                                SyncCatalog.enabledSections(categories).contains("cloudAuth")
                            ) {
                                putJsonArray("resetSections") { add(JsonPrimitive("cloudAuth")) }
                            }
                            putJsonArray("enabledSections") {
                                SyncCatalog.enabledSections(categories)
                                    .forEach { add(JsonPrimitive(it)) }
                            }
                            put("device", device)
                        }
                        val result = withContext(Dispatchers.IO) {
                            Native.syncCall("v2.sync", payload.toString())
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
                        val changed = runCatching {
                            applySections(
                                context = context,
                                repo = repo,
                                playback = playback,
                                subtitleStyle = subtitleStyle,
                                danmaku = danmaku,
                                homePrefs = homePrefs,
                                discover = discover,
                                packageData = data,
                                selected = categories,
                            )
                        }.getOrElse {
                            statusError = true
                            status = "应用远端数据失败，未推进同步基线"
                            return@launch
                        }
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
                                Native.syncCall("v2.commit", commitPayload.toString())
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
                        if (!prefs.cloudAuthBaselineReset &&
                            SyncCatalog.enabledSections(categories).contains("cloudAuth")
                        ) {
                            prefs.markCloudAuthBaselineReset()
                        }
                        if (data?.get("catalogChanged")?.jsonPrimitive?.booleanOrNull == true) {
                            repo.notifyCatalogChanged()
                        }
                        if (categories.contains("scrapes")) {
                            val uploaded = withContext(Dispatchers.IO) {
                                runAndroidObjectFlush(context, prefs)
                            }
                            if (uploaded > 0) markAndroidFollowUp(context)
                        }
                        withContext(Dispatchers.IO) { runAndroidMaintainIfDue(context, prefs) }
                        if (changed) repo.connect()
                        refreshStats()
                        statusError = false
                        status = "同步成功"
                    }
                },
            )
        }
        status?.let {
            Text(it, style = DvType.Micro, color = if (statusError) p.accentInk else p.faint)
        }
    }
}

/**
 * 同步卡底部动作：尺寸、圆角跟 [com.dvplayer.ui.phone.ui.SoftButton] 一套；
 * 条件没满足（地址 / 口令 / 同步项缺失或正在同步）时灰底灰字、不可点。
 */
@Composable
private fun SyncActionButton(enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(DvRadius.Control))
            .background(if (enabled) p.accentSoft else p.surfaceAlt)
            .then(if (enabled) Modifier.clickableNoRipple(onClick) else Modifier)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(
            glyph = DvGlyph.Refresh,
            tint = if (enabled) p.accentInk else p.muted,
            sizeDp = 13,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = if (busy) "同步中…" else "立即同步",
            style = DvType.Caption,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) p.accentInk else p.muted,
            maxLines = 1,
        )
    }
}

internal fun buildSections(
    context: android.content.Context,
    repo: DvRepository,
    playback: PlaybackPrefs,
        subtitleStyle: SubtitleStylePrefs,
        danmaku: DanmakuPrefs,
        homePrefs: HomeLibraryPrefs,
        discover: DiscoverPrefs,
        selected: Set<String>,
    ): Map<String, JsonElement> {
    val sections = mutableMapOf<String, JsonElement>()
    val dataDir = context.filesDir.absolutePath
    if (selected.contains("servers")) {
        // 普通 sources 分区不含自定义源；私有资产、订阅与实例状态走 customSources。
        val items = repo.configs
            .filter { it.kind !in setOf("local", "strm", "p115", "quark", "custom") }
            .map {
                buildJsonObject {
                    put("id", it.id)
                    put("data", sourceJson(it))
                }
            }
        sections["sources"] = buildJsonObject {
            put("kind", "list"); put("items", JsonArray(items))
        }
        sections["customSources"] = exportCustomSourcesSection(dataDir, repo.configs)
    }
    // 网盘登录态单独走 cloudAuth：与桌面端 v2 契约一致，普通 sources 永远不含
    // p115 / quark；凭据只从内存（安全存储读出）透传进这一节，不写普通配置。
    if (selected.contains("servers")) {
        sections["cloudAuth"] = cloudAuthSection(repo.configs)
    }
    if (selected.contains("servers")) {
        val items = repo.configs.filter { it.kind == "strm" }.map {
            buildJsonObject { put("id", it.id); put("data", sourceJson(it)) }
        }
        sections["strmLibraries"] = buildJsonObject {
            put("kind", "list"); put("items", JsonArray(items))
        }
    }
    if (selected.contains("servers")) {
        sections["services"] = buildJsonObject {
            put("kind", "value")
            putJsonObject("data") {
                put("tmdbApiKey", nullableJsonString(discover.tmdbApiKey))
                put("tmdbProxy", nullableJsonString(discover.tmdbProxy))
                put("moviePilotUrl", nullableJsonString(discover.moviePilotUrl))
                put("moviePilotToken", nullableJsonString(discover.moviePilotToken))
            }
        }
    }
    if (selected.contains("player")) {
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
        sections["preferences"] = buildJsonObject {
            put("kind", "value")
            putJsonObject("data") {
                put("scrapePreferences", repo.scrapePrefs.prefs)
            }
        }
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
            put("data", DanmakuSettingsCodec.encodeSync(danmaku.settings))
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
    return sections
}

internal fun applySections(
    context: android.content.Context,
    repo: DvRepository,
    playback: PlaybackPrefs,
    subtitleStyle: SubtitleStylePrefs,
    danmaku: DanmakuPrefs,
    homePrefs: HomeLibraryPrefs,
    discover: DiscoverPrefs,
    packageData: JsonObject?,
    selected: Set<String>,
): Boolean {
    val sections = packageData?.get("package")?.jsonObject?.get("sections")?.jsonObject
        ?: return false
    var changed = false
    val dataDir = context.filesDir.absolutePath
    // 普通 sources 跳过自定义源；自定义源由独立 customSources 分区应用，
    // 以免缺少内容包的远端 servers 配置覆盖本机实例。
    val specialKinds = setOf("local", "strm", "p115", "quark", "custom")
    fun replaceConfigsIfChanged(next: List<SourceConfig>) {
        if (next != repo.configs) {
            repo.replaceSources(next)
            changed = true
        }
    }
    if (selected.contains("servers")) {
        sections["sources"]?.let { section ->
            val remote = decodeSources(section, repo.configs)
                .filter { it.kind !in specialKinds }
            val byId = remote.associateBy { it.id }
            val existingIds = repo.configs.mapTo(mutableSetOf()) { it.id }
            fun update(local: SourceConfig, source: SourceConfig): SourceConfig = source.copy(
                dataDir = local.dataDir.takeIf { it.isNotBlank() }
                    ?: source.dataDir.takeIf { it.isNotBlank() }
                    ?: dataDir,
                proxy = local.proxy.ifEmpty { source.proxy },
            )
            val next = repo.configs.mapNotNull { local ->
                when {
                    local.kind in specialKinds -> local
                    else -> byId[local.id]?.let { source -> update(local, source) }
                }
            }.toMutableList()
            remote.filter { it.id !in existingIds }.forEach { source ->
                next += update(source, source)
            }
            replaceConfigsIfChanged(next)
        }
        sections["customSources"]?.let { section ->
            if (applyCustomSourcesSection(dataDir, repo, section)) changed = true
        }
    }
    if (selected.contains("servers")) {
        run {
            sections["cloudAuth"]?.let { section ->
                val update = resolveCloudAuth(repo.configs, section) { id -> repo.cloudCredential(id) }
                if (update != null) {
                    val byId = update.keptCloud.associateBy { it.id }
                    val existingIds = repo.configs
                        .filter { it.kind == "p115" || it.kind == "quark" }
                        .mapTo(mutableSetOf()) { it.id }
                    val next = repo.configs.mapNotNull { local ->
                        if (local.kind == "p115" || local.kind == "quark") {
                            byId[local.id]?.let { source ->
                                source.copy(
                                    dataDir = local.dataDir.takeIf { it.isNotBlank() }
                                        ?: source.dataDir.takeIf { it.isNotBlank() }
                                        ?: dataDir,
                                )
                            }
                        } else local
                    }.toMutableList()
                    update.keptCloud
                        .filter { it.id !in existingIds }
                        .forEach { source ->
                            next += source.copy(
                                dataDir = source.dataDir.takeIf { it.isNotBlank() } ?: dataDir,
                            )
                        }
                    if (next != repo.configs || update.removedIds.isNotEmpty()) {
                        update.removedIds.forEach { repo.removeCloudCredential(it) }
                        replaceConfigsIfChanged(next)
                    }
                }
            }
        }
        sections["strmLibraries"]?.let { section ->
            val remote = decodeSources(section, repo.configs)
                .filter { it.kind == "strm" }
                .map { it.copy(kind = "strm") }
            val byId = remote.associateBy { it.id }
            val existingIds = repo.configs
                .filter { it.kind == "strm" }
                .mapTo(mutableSetOf()) { it.id }
            fun update(local: SourceConfig, source: SourceConfig): SourceConfig = source.copy(
                kind = "strm",
                dataDir = local.dataDir.takeIf { it.isNotBlank() }
                    ?: source.dataDir.takeIf { it.isNotBlank() }
                    ?: dataDir,
            )
            val next = repo.configs.mapNotNull { local ->
                if (local.kind == "strm") byId[local.id]?.let { update(local, it) } else local
            }.toMutableList()
            remote.filter { it.id !in existingIds }.forEach { source ->
                next += update(source, source)
            }
            replaceConfigsIfChanged(next)
        }
        sections["services"]?.jsonObject?.get("data")?.jsonObject?.let { data ->
            val tmdbKey = jsonStringField(data, "tmdbApiKey")
            val tmdbProxy = jsonStringField(data, "tmdbProxy")
            if (tmdbKey != null || tmdbProxy != null) {
                if (!discover.saveTmdb(tmdbKey ?: discover.tmdbApiKey, tmdbProxy ?: discover.tmdbProxy)) {
                    throw IllegalStateException("保存 TMDB 设置失败：安全存储不可用")
                }
            }
            val pilotUrl = jsonStringField(data, "moviePilotUrl")
            val pilotToken = jsonStringField(data, "moviePilotToken")
            if (pilotUrl != null || pilotToken != null) {
                if (!discover.savePilot(
                        pilotUrl ?: discover.moviePilotUrl,
                        pilotToken ?: discover.moviePilotToken,
                    )
                ) {
                    throw IllegalStateException("保存 MoviePilot 设置失败：安全存储不可用")
                }
            }
        }
    }
    if (selected.contains("player")) {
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
                repo.saveLibraryCollage(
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
        sections["preferences"]?.jsonObject?.get("data")?.jsonObject?.get("scrapePreferences")
            ?.jsonObject?.let { incoming ->
                repo.scrapePrefs.update(incoming)
                changed = true
            }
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
        sections["danmaku"]?.jsonObject?.get("data")?.let {
            danmaku.update(DanmakuSettingsCodec.decodeSync(it, danmaku.settings))
        }
    }
    if (selected.contains("history")) {
        sections["history"]?.let {
            applyCoreResult(
                Native.progressSync("""{"op":"apply","dataDir":"$dataDir","section":${it}}"""),
                "应用观看记录失败",
            )
            repo.notifyWatchChanged()
        }
    }
    if (selected.contains("scrapes")) {
        sections["scrapes"]?.let {
            applyCoreResult(
                Native.scrapeSync("""{"op":"apply","dataDir":"$dataDir","section":${it}}"""),
                "应用刮削数据失败",
            )
            repo.notifyCatalogChanged()
        }
    }
    return changed
}

/** 导出 cloudAuth 节：p115 / quark 源配置 + 安全存储读出的凭据（仅非空时写入）。 */
internal fun cloudAuthSection(configs: List<SourceConfig>): JsonObject {
    val items = configs.filter { it.kind == "p115" || it.kind == "quark" }.map { source ->
        val node = sourceJson(source, includeCredential = true).toMutableMap()
        if (source.credential.isEmpty()) node.remove("credential")
        buildJsonObject {
            put("id", source.id)
            put("data", JsonObject(node))
        }
    }
    return buildJsonObject {
        put("kind", "map")
        put("items", JsonArray(items))
    }
}

internal data class CloudAuthUpdate(
    val keptCloud: List<SourceConfig>,
    val removedIds: List<String>,
)

/**
 * 纯逻辑：解析 cloudAuth 节并生成新的云盘源列表。
 *
 * - 仅处理 p115 / quark；
 * - dataDir / proxy 沿用本机相同 id，远程缺字段时不把本地配置冲掉；
 * - credential 非空则更新，空 / 缺失时保留本机安全存储里的旧凭据；
 * - 未出现在本节（非 deleted）里的旧云盘源进入 removedIds（同步删除）。
 * 节缺失 / items 缺失返回 null：不动本机云盘源（远程缺省时保留本地源）。
 */
internal fun resolveCloudAuth(
    local: List<SourceConfig>,
    section: JsonElement,
    credentialFor: (String) -> String?,
): CloudAuthUpdate? {
    val root = section as? JsonObject ?: return null
    val items = root["items"] as? JsonArray ?: return null
    val localCloud = local.filter { it.kind == "p115" || it.kind == "quark" }
    val present = mutableSetOf<String>()
    val kept = mutableListOf<SourceConfig>()
    for (item in items) {
        val obj = item as? JsonObject ?: return null
        if (obj["deleted"]?.jsonPrimitive?.booleanOrNull == true) continue
        val dataObj = obj["data"] as? JsonObject
        val id = (obj["id"] as? JsonPrimitive)?.content
            ?: (dataObj?.get("id") as? JsonPrimitive)?.content
            ?: return null
        if (id.isBlank()) return null
        val raw = dataObj ?: return null
        val credential = (raw["credential"] as? JsonPrimitive)?.content.orEmpty()
        val node = JsonObject(
            raw.filterKeys { it !in setOf("credential", "dataDir", "proxy") },
        )
        val decoded = runCatching {
            syncJson.decodeFromJsonElement(SourceConfig.serializer(), node)
        }.getOrNull() ?: return null
        if (decoded.kind != "p115" && decoded.kind != "quark") return null
        present.add(id)
        val old = localCloud.firstOrNull { it.id == id }
        val next = decoded.copy(
            id = id,
            dataDir = old?.dataDir ?: decoded.dataDir,
            proxy = old?.proxy ?: decoded.proxy,
            credential = credential.ifEmpty {
                old?.credential?.takeIf { it.isNotEmpty() }
                    ?: credentialFor(id).orEmpty()
            },
        )
        kept.removeAll { it.id == next.id }
        kept.add(next)
    }
    val removed = localCloud.filter { it.id !in present }.map { it.id }
    return CloudAuthUpdate(keptCloud = kept, removedIds = removed)
}

private fun decodeSources(
    section: JsonElement,
    local: List<SourceConfig>,
): List<SourceConfig> =
    section.jsonObject["items"]?.jsonArray?.mapNotNull { item ->
        if (item.jsonObject["deleted"]?.jsonPrimitive?.booleanOrNull == true) return@mapNotNull null
        val raw = item.jsonObject["data"]?.jsonObject ?: return@mapNotNull null
        // 远端缺 password 字段时按同 id 保留本机密码，避免把源应用成无密码状态。
        val withPassword = if ("password" !in raw) {
            val id = raw["id"]?.jsonPrimitive?.content
            val password = local.firstOrNull { it.id == id }?.password ?: ""
            JsonObject(
                raw - "password" + ("password" to JsonPrimitive(password)),
            )
        } else {
            raw
        }
        runCatching {
            syncJson.decodeFromJsonElement(SourceConfig.serializer(), withPassword)
        }.getOrNull()
    }.orEmpty()

internal fun exportCustomSourcesSection(dataDir: String, configs: List<SourceConfig>): JsonObject {
    val refs = buildJsonArray {
        configs.filter { it.kind == "custom" }.forEach { source ->
            add(buildJsonObject {
                put("id", source.id)
                put("name", source.name)
                put("base", source.base)
            })
        }
    }
    val payload = buildJsonObject {
        put("dataDir", dataDir)
        put("sources", refs)
    }
    val data = DvCore.customCall("exportCustomSources", payload.toString()).jsonObject
    if ((data["skipped"] as? JsonArray)?.isNotEmpty() == true) {
        throw IllegalStateException("部分自定义源内容包缺失或损坏，已暂停同步")
    }
    val items = data["items"]?.jsonArray ?: JsonArray(emptyList())
    return buildJsonObject {
        put("kind", "list")
        put("items", items)
    }
}

internal fun applyCustomSourcesSection(
    dataDir: String,
    repo: DvRepository,
    section: JsonElement,
): Boolean {
    val items = (section as? JsonObject)?.get("items")?.jsonArray ?: return false
    val localCustom = repo.configs.filter { it.kind == "custom" }
    val payload = buildJsonObject {
        put("dataDir", dataDir)
        putJsonArray("localIds") { localCustom.forEach { add(JsonPrimitive(it.id)) } }
        put("items", items)
        put("strict", true)
    }
    val data = DvCore.customCall("applyCustomSources", payload.toString()).jsonObject
    if ((data["skipped"] as? JsonArray)?.isNotEmpty() == true) {
        throw IllegalStateException("部分自定义源同步数据校验失败，已取消本次恢复")
    }
    val appliedRows = (data["sources"] as? JsonArray)
        ?.mapNotNull { it as? JsonObject }
        .orEmpty()
    val appliedById = LinkedHashMap<String, SourceConfig>()
    val appliedOrder = mutableListOf<String>()
    for (row in appliedRows) {
        val id = row["id"]?.jsonPrimitive?.content.orEmpty()
        val base = row["base"]?.jsonPrimitive?.content.orEmpty()
        if (id.isBlank() || base.isBlank()) continue
        val incomingName = row["name"]?.jsonPrimitive?.content?.trim().orEmpty()
        val old = repo.configs.firstOrNull { it.id == id && it.kind == "custom" }
        val fallbackName = old?.name ?: "自定义源"
        val next = (old ?: SourceConfig(
            id = id,
            name = incomingName.ifEmpty { fallbackName },
            kind = "custom",
            base = base,
            dataDir = dataDir,
        )).copy(
            name = incomingName.ifEmpty { fallbackName },
            kind = "custom",
            base = base,
            dataDir = old?.dataDir?.takeIf { it.isNotBlank() }
                ?: row["dataDir"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: dataDir,
        )
        appliedById[id] = next
        appliedOrder.add(id)
    }
    val skippedIds = (data["skipped"] as? JsonArray)
        ?.mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.content }
        .orEmpty()
        .toSet()
    val existingIds = localCustom.mapTo(mutableSetOf()) { it.id }
    val next = repo.configs.mapNotNull { local ->
        when {
            local.kind != "custom" -> local
            appliedById.containsKey(local.id) -> appliedById[local.id]
            local.id in skippedIds -> local
            else -> null
        }
    }.toMutableList()
    appliedOrder.filter { it !in existingIds }.forEach { id ->
        appliedById[id]?.let { next += it }
    }
    if (next == repo.configs) return false
    repo.replaceSources(next)
    return true
}

private fun sourceJson(source: SourceConfig, includeCredential: Boolean = false): JsonObject {
    val base = syncJson.encodeToJsonElement(SourceConfig.serializer(), source).jsonObject
    // credential 只属于本机安全存储：网盘只走 cloudAuth 单独一节，普通 sources 永不导出。
    val omit = buildSet {
        add("dataDir")
        add("proxy")
        add("allowSelfSigned")
        if (!includeCredential) add("credential")
    }
    return JsonObject(base.filterKeys { it !in omit })
}

private fun nullableJsonString(value: String): JsonElement =
    if (value.isBlank()) JsonNull else JsonPrimitive(value)

/** 字段存在且为 null/空串时返回 ""；字段不存在返回 null（保留本机旧值）。 */
private fun jsonStringField(data: JsonObject, key: String): String? {
    if (!data.containsKey(key)) return null
    val value = data[key]
    if (value == null || value is JsonNull) return ""
    return runCatching { value.jsonPrimitive.content }.getOrDefault("")
}

private fun applyCoreResult(result: String, fallback: String) {
    val root = runCatching { syncJson.parseToJsonElement(result).jsonObject }.getOrNull()
    if (root?.get("ok")?.jsonPrimitive?.booleanOrNull != true) {
        throw IllegalStateException(
            root?.get("error")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: fallback,
        )
    }
}

private fun resultData(result: String): JsonElement? {
    val root = runCatching { syncJson.parseToJsonElement(result).jsonObject }.getOrNull()
    if (root?.get("ok")?.jsonPrimitive?.booleanOrNull != true) {
        throw IllegalStateException(
            root?.get("error")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "核心同步导出失败",
        )
    }
    return root["data"]
}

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
