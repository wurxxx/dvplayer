package com.dvplayer.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put

/**
 * 自定义源（本地文件 / 在线订阅地址）的 Kotlin 门面。
 *
 * 核心入口是 `Native.customCall(op, payload, key)`；加密源由核心内置密钥
 * 自动解封，客户端不要求也不保存导入密钥（`key` 固定传 null）。所有操作都是
 * 阻塞调用，界面必须在工作线程执行。
 *
 * 响应字段与 `core/media/src/custom/api.rs`、`format.rs`（preview_json /
 * public_manifest）的 camelCase 契约一致；未知字段忽略。
 */
@Serializable
data class CustomPermissions(
    val domains: List<String> = emptyList(),
    val mediaDomains: List<String> = emptyList(),
    val imageDomains: List<String> = emptyList(),
    val capabilities: List<String> = emptyList(),
    val optionalCapabilities: List<String> = emptyList(),
    val unsupported: List<String> = emptyList(),
    val requiredUnsupported: List<String> = emptyList(),
    val http: Boolean = false,
)

@Serializable
data class CustomSettingsOption(
    val label: String = "",
    val value: JsonElement = JsonPrimitive(""),
    val home: Boolean = false,
)

@Serializable
data class CustomSettingsField(
    val key: String = "",
    val label: String = "",
    @SerialName("type") val type: String = "text",
    val required: Boolean = false,
    val default: JsonElement = JsonPrimitive(""),
    val help: String = "",
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val options: List<CustomSettingsOption> = emptyList(),
)

@Serializable
data class CustomTvBoxSite(
    val index: Int = 0,
    val key: String = "",
    val name: String = "",
    @SerialName("type") val siteType: Int = 0,
    val api: String = "",
    val extKind: String = "",
    val status: String = "",
    val reason: String = "",
    val searchable: Boolean = false,
    val quickSearch: Boolean = false,
    val filterable: Boolean = false,
    val http: Boolean = false,
) {
    val supported: Boolean get() = status == "supported"
}

@Serializable
data class CustomTvBoxLive(
    val index: Int = 0,
    val name: String = "",
    @SerialName("type") val liveType: Int = 0,
    val status: String = "",
    val reason: String = "",
    val http: Boolean = false,
    val urlHost: String = "",
    val hasUa: Boolean = false,
) {
    val selectable: Boolean get() = status == "validate"
}

@Serializable
data class CustomWarehouse(
    val index: Int = 0,
    val name: String = "",
    val host: String = "",
)

@Serializable
data class CustomTvBoxCounts(
    val sites: Int = 0,
    val supportedSites: Int = 0,
    val unsupportedSites: Int = 0,
    val lives: Int = 0,
    val parses: Int = 0,
)

@Serializable
data class CustomTvBoxSummary(
    val warehouses: List<CustomWarehouse> = emptyList(),
    val sites: List<CustomTvBoxSite> = emptyList(),
    val lives: List<CustomTvBoxLive> = emptyList(),
    val counts: CustomTvBoxCounts = CustomTvBoxCounts(),
    val spiderPresent: Boolean = false,
    val spiderDeclaredMd5: Boolean = false,
)

@Serializable
data class CustomPlaylistSummary(
    val channelCount: Int = 0,
    val groups: List<String> = emptyList(),
    val tvgUrls: Int = 0,
    val localFileOnly: Boolean = false,
)

@Serializable
data class CustomDuplicateAsset(
    val assetId: String = "",
    val displayName: String = "",
)

/** 非敏感元数据摘要（public_manifest），不含订阅原址、脚本正文或密钥。 */
@Serializable
data class CustomManifest(
    val assetId: String = "",
    val format: String = "",
    val displayName: String = "",
    val version: String = "",
    val author: String = "",
    val definitionId: String = "",
    val api: String = "",
    val schema: Int = 1,
    val revision: Int = 1,
    val features: List<String> = emptyList(),
    val containerVersion: Int = 0,
    val requires: List<String> = emptyList(),
    val allowHttpDeclared: Boolean = false,
    val permissions: CustomPermissions = CustomPermissions(),
    val fingerprint: String = "",
    val encrypted: Boolean = false,
    val signaturePresent: Boolean = false,
    val trust: String = "",
    val settingsFields: List<CustomSettingsField> = emptyList(),
    val allowedHosts: List<String> = emptyList(),
    val fetchedAtMs: Long = 0,
    val etag: String? = null,
    val lastModified: String? = null,
    val iconPng: String? = null,
)

/** `preview` / `selectWarehouse` 的返回。 */
@Serializable
data class CustomPreview(
    val assetId: String = "",
    val format: String = "",
    val displayName: String = "",
    val version: String = "",
    val author: String = "",
    val definitionId: String = "",
    val api: String = "",
    val schema: Int = 1,
    val revision: Int = 1,
    val features: List<String> = emptyList(),
    val containerVersion: Int = 0,
    val requires: List<String> = emptyList(),
    val allowHttpDeclared: Boolean = false,
    val permissions: CustomPermissions = CustomPermissions(),
    val fingerprint: String = "",
    val encrypted: Boolean = false,
    val signaturePresent: Boolean = false,
    val trust: String = "",
    val settingsFields: List<CustomSettingsField> = emptyList(),
    val allowedHosts: List<String> = emptyList(),
    val fetchedAtMs: Long = 0,
    val etag: String? = null,
    val lastModified: String? = null,
    // 预览专属
    val stagingId: String = "",
    val inputName: String = "",
    val needsKey: Boolean = false,
    val responseType: String = "",
    val canConfirm: Boolean = false,
    val locked: Boolean = false,
    val size: Long = 0,
    val duplicateAssets: List<CustomDuplicateAsset> = emptyList(),
    val tvbox: CustomTvBoxSummary? = null,
    val playlist: CustomPlaylistSummary? = null,
    val requiresWarehouseSelection: Boolean = false,
    val warehouseParent: List<String> = emptyList(),
)

@Serializable
data class CustomProbeSiteResult(
    val key: String = "",
    val name: String = "",
    val ok: Boolean = false,
    val error: String? = null,
)

@Serializable
data class CustomProbeLiveResult(
    val index: Int = 0,
    val name: String = "",
    val ok: Boolean = false,
    val channelCount: Int? = null,
    val groups: List<String> = emptyList(),
    val error: String? = null,
)

@Serializable
data class CustomProbeScriptResult(
    val ok: Boolean = false,
    val channelCount: Int? = null,
    val error: String? = null,
)

@Serializable
data class CustomProbeResult(
    val ok: Boolean = true,
    val sites: List<CustomProbeSiteResult> = emptyList(),
    val lives: List<CustomProbeLiveResult> = emptyList(),
    val script: CustomProbeScriptResult? = null,
)

@Serializable
data class CustomConfirmResults(
    val sites: List<CustomProbeSiteResult> = emptyList(),
    val lives: List<CustomProbeLiveResult> = emptyList(),
)

@Serializable
data class CustomLiveImportItem(
    val id: String? = null,
    val name: String = "",
    val urlHost: String = "",
)

@Serializable
data class CustomLiveImportSkip(
    val name: String = "",
    val urlHost: String = "",
    val reason: String = "",
)

@Serializable
data class CustomLiveImportError(
    val name: String = "",
    val error: String = "",
)

@Serializable
data class CustomLiveImport(
    val added: List<CustomLiveImportItem> = emptyList(),
    val skipped: List<CustomLiveImportSkip> = emptyList(),
    val errors: List<CustomLiveImportError> = emptyList(),
)

@Serializable
data class CustomConfirmResult(
    val assetId: String = "",
    val sourceConfig: SourceConfig? = null,
    val manifest: CustomManifest? = null,
    val results: CustomConfirmResults? = null,
    val liveImport: CustomLiveImport? = null,
    val liveResult: CustomProbeLiveResult? = null,
    val enabledSites: List<String> = emptyList(),
    val enabledLives: List<Int> = emptyList(),
)

@Serializable
data class CustomInstanceInfo(
    val assetId: String = "",
    val instanceId: String = "",
    val manifest: CustomManifest? = null,
    /** 当前合并后的设置值（含默认值）。 */
    val settings: Map<String, JsonElement> = emptyMap(),
    val allowHttpConfirmed: Boolean = false,
    val enabledSites: List<String> = emptyList(),
    val enabledLives: List<Int> = emptyList(),
    val defaultSite: String? = null,
    val hiddenSites: List<String> = emptyList(),
    val tvbox: CustomTvBoxSummary? = null,
)

@Serializable
data class CustomUpdateSettingsResult(
    val manifest: CustomManifest? = null,
)

@Serializable
data class CustomRefreshResult(
    val upToDate: Boolean = false,
    val updated: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val changes: List<String> = emptyList(),
    val removedSites: List<String> = emptyList(),
    val newFingerprint: String? = null,
    val newPermissions: CustomPermissions? = null,
    val responseType: String? = null,
    val manifest: CustomManifest? = null,
)

@Serializable
data class CustomUpdateAssetResult(
    val updated: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val changes: List<String> = emptyList(),
    val newFingerprint: String? = null,
    val manifest: CustomManifest? = null,
)

@Serializable
data class CustomRemoveResult(
    val removed: Boolean = false,
    val assetRemoved: Boolean = false,
)

@Serializable
data class CustomAssetList(
    val assets: List<CustomManifest> = emptyList(),
)

@Serializable
data class CustomAllowHostResult(
    val host: String = "",
    val manifest: CustomManifest? = null,
)

/** 自定义源错误的机器分类。优先用 `errorCode`，旧的 / 无 errorCode 的错误
 *  再按核心稳定文案兜底，不靠猜未知文本。 */
enum class CustomErrorKind {
    HttpConfirmRequired,
    ConfirmRequired,
    InteractionRequired,
    Unsupported,
    NoSupportedSite,
    InvalidSettings,
    InvalidArgument,
    NotFound,
    Other,
}

object CustomSourceErrors {
    fun fromCode(code: String?): CustomErrorKind? = when (code?.trim()?.uppercase()) {
        "HTTP_CONFIRM_REQUIRED" -> CustomErrorKind.HttpConfirmRequired
        "CONFIRM_REQUIRED" -> CustomErrorKind.ConfirmRequired
        "INTERACTION_REQUIRED" -> CustomErrorKind.InteractionRequired
        "UNSUPPORTED", "UNSUPPORTED_PROTOCOL", "UNSUPPORTED_CONTAINER" -> CustomErrorKind.Unsupported
        "NO_SUPPORTED_SITE" -> CustomErrorKind.NoSupportedSite
        "INVALID_SETTINGS" -> CustomErrorKind.InvalidSettings
        "INVALID_ARGUMENT" -> CustomErrorKind.InvalidArgument
        "NOT_FOUND" -> CustomErrorKind.NotFound
        else -> null
    }

    fun classify(error: Throwable?): CustomErrorKind =
        fromCode((error as? CoreException)?.errorCode) ?: classifyMessage(error?.message)

    fun classifyMessage(message: String?): CustomErrorKind {
        val text = message.orEmpty()
        return when {
            text.contains("明文 HTTP") -> CustomErrorKind.HttpConfirmRequired
            text.contains("重新确认授权域名") || text.contains("CONFIRM_REQUIRED") ->
                CustomErrorKind.ConfirmRequired
            text.contains("需要外部") || text.contains("不支持") -> CustomErrorKind.Unsupported
            text.contains("没有可用") || text.contains("NO_SUPPORTED_SITE") ->
                CustomErrorKind.NoSupportedSite
            text.contains("设置项") -> CustomErrorKind.InvalidSettings
            text.contains("缺少") || text.contains("参数") -> CustomErrorKind.InvalidArgument
            text.contains("不存在") -> CustomErrorKind.NotFound
            else -> CustomErrorKind.Other
        }
    }

    fun isHttpConfirm(error: Throwable?): Boolean =
        classify(error) == CustomErrorKind.HttpConfirmRequired

    fun isConfirmHosts(error: Throwable?): Boolean =
        classify(error) == CustomErrorKind.ConfirmRequired

    /** 给界面的人话；不包含脚本或请求体，也不再提示输入导入密钥。 */
    fun message(error: Throwable?): String {
        val raw = error?.message?.trim().orEmpty()
        val legacyKeyError = raw.startsWith("LOCKED:") ||
            raw.contains("导入密钥") ||
            raw.contains("密钥不正确") ||
            raw.contains("解密失败") ||
            raw.contains("已锁定")
        return when {
            raw.isEmpty() -> "操作失败，请稍后重试"
            legacyKeyError -> "无法打开该来源文件，请确认文件完整。"
            classify(error) == CustomErrorKind.InteractionRequired ->
                "需要与来源站点交互（例如验证码 / 登录），请完成原站验证后重试"
            else -> raw
        }
    }
}

/** 自定义源的核心调用封装。 */
object CustomSourceApi {

    private val json = CoreJson.format

    private inline fun <reified T> decode(element: JsonElement): T =
        json.decodeFromJsonElement(element)

    private fun customCall(op: String, payload: String): JsonElement =
        DvCore.customCall(op, payload, null)

    private fun settingsJson(settings: Map<String, JsonElement>): JsonObject =
        JsonObject(settings)

    /**
     * 识别本地内容或在线订阅并生成暂存预览。
     *
     * `source` 为 `"file"` 时传 `name` + `contentBase64`；为 `"url"` 时传 `url`。
     * 加密源由核心内置密钥自动解封，不需要客户端传密钥。
     */
    fun preview(
        dataDir: String,
        source: String,
        name: String = "",
        contentBase64: String = "",
        url: String = "",
        allowHttp: Boolean = false,
        userAgent: String = "",
        proxy: String = "",
        requestId: String? = null,
    ): CustomPreview {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("source", source)
            if (source == "url") {
                put("url", url.trim())
            } else {
                put("name", name)
                put("contentBase64", contentBase64)
            }
            put("allowHttp", allowHttp)
            if (userAgent.trim().isNotEmpty()) put("userAgent", userAgent.trim())
            if (proxy.trim().isNotEmpty()) put("proxy", proxy.trim())
            if (!requestId.isNullOrEmpty()) put("requestId", requestId)
        }
        return decode(
            customCall("preview", payload.toString()),
        )
    }

    fun selectWarehouse(
        dataDir: String,
        stagingId: String,
        index: Int,
        allowHttp: Boolean = false,
        requestId: String? = null,
    ): CustomPreview {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("stagingId", stagingId)
            put("index", index)
            put("allowHttp", allowHttp)
            if (!requestId.isNullOrEmpty()) put("requestId", requestId)
        }
        return decode(
            customCall("selectWarehouse", payload.toString()),
        )
    }

    fun probe(
        dataDir: String,
        stagingId: String,
        selectedSites: List<String> = emptyList(),
        selectedLives: List<Int> = emptyList(),
        allowHttpConfirmed: Boolean = false,
        proxy: String = "",
    ): CustomProbeResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("stagingId", stagingId)
            put("selectedSites", buildJsonArray { selectedSites.forEach { add(JsonPrimitive(it)) } })
            put("selectedLives", buildJsonArray { selectedLives.forEach { add(JsonPrimitive(it)) } })
            put("allowHttpConfirmed", allowHttpConfirmed)
            if (proxy.trim().isNotEmpty()) put("proxy", proxy.trim())
        }
        return decode(
            customCall("probe", payload.toString()),
        )
    }

    fun confirm(
        dataDir: String,
        stagingId: String,
        name: String = "",
        settings: Map<String, JsonElement> = emptyMap(),
        allowHttpConfirmed: Boolean = false,
        selectedSites: List<String> = emptyList(),
        selectedLives: List<Int> = emptyList(),
        proxy: String = "",
        sourceId: String? = null,
    ): CustomConfirmResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("stagingId", stagingId)
            if (name.trim().isNotEmpty()) put("name", name.trim())
            put("settings", settingsJson(settings))
            put("allowHttpConfirmed", allowHttpConfirmed)
            put("selectedSites", buildJsonArray { selectedSites.forEach { add(JsonPrimitive(it)) } })
            put("selectedLives", buildJsonArray { selectedLives.forEach { add(JsonPrimitive(it)) } })
            if (proxy.trim().isNotEmpty()) put("proxy", proxy.trim())
            if (!sourceId.isNullOrBlank()) put("sourceId", sourceId.trim())
        }
        return decode(
            customCall("confirm", payload.toString()),
        )
    }

    fun instanceInfo(
        dataDir: String,
        instanceId: String,
        assetId: String? = null,
    ): CustomInstanceInfo {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("instanceId", instanceId)
            if (!assetId.isNullOrBlank()) put("assetId", assetId)
        }
        return decode(customCall("instanceInfo", payload.toString()))
    }

    fun updateSettings(
        dataDir: String,
        assetId: String,
        instanceId: String,
        settings: Map<String, JsonElement>,
        confirmHosts: Boolean = false,
        allowHttpConfirmed: Boolean? = null,
        enabledSites: List<String>? = null,
        defaultSite: String? = null,
        hiddenSites: List<String>? = null,
    ): CustomUpdateSettingsResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("assetId", assetId)
            put("instanceId", instanceId)
            put("settings", settingsJson(settings))
            if (confirmHosts) put("confirmHosts", true)
            if (allowHttpConfirmed != null) put("allowHttpConfirmed", allowHttpConfirmed)
            if (enabledSites != null) {
                put("enabledSites", buildJsonArray { enabledSites.forEach { add(JsonPrimitive(it)) } })
            }
            if (defaultSite != null) put("defaultSite", defaultSite)
            if (hiddenSites != null) {
                put("hiddenSites", buildJsonArray { hiddenSites.forEach { add(JsonPrimitive(it)) } })
            }
        }
        return decode(customCall("updateSettings", payload.toString()))
    }

    fun refresh(
        dataDir: String,
        assetId: String,
        allowHttp: Boolean = false,
        userAgent: String = "",
        confirmChanges: Boolean = false,
        confirmRemovedSites: Boolean = false,
        requestId: String? = null,
    ): CustomRefreshResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("assetId", assetId)
            put("allowHttp", allowHttp)
            if (userAgent.trim().isNotEmpty()) put("userAgent", userAgent.trim())
            put("confirmChanges", confirmChanges)
            put("confirmRemovedSites", confirmRemovedSites)
            if (!requestId.isNullOrEmpty()) put("requestId", requestId)
        }
        return decode(
            customCall("refresh", payload.toString()),
        )
    }

    fun updateAsset(
        dataDir: String,
        assetId: String,
        stagingId: String,
        confirmChanges: Boolean = false,
    ): CustomUpdateAssetResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("assetId", assetId)
            put("stagingId", stagingId)
            put("confirmChanges", confirmChanges)
        }
        return decode(
            customCall("updateAsset", payload.toString()),
        )
    }

    fun removeInstance(
        dataDir: String,
        instanceId: String,
        assetId: String? = null,
    ): CustomRemoveResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("instanceId", instanceId)
            if (!assetId.isNullOrBlank()) put("assetId", assetId)
        }
        return decode(customCall("removeInstance", payload.toString()))
    }

    fun allowHost(dataDir: String, assetId: String, host: String): CustomAllowHostResult {
        val payload = buildJsonObject {
            put("dataDir", dataDir)
            put("assetId", assetId)
            put("host", host)
        }
        return decode(customCall("allowHost", payload.toString()))
    }

    fun listAssets(dataDir: String): List<CustomManifest> {
        val payload = buildJsonObject { put("dataDir", dataDir) }
        return decode<CustomAssetList>(
            customCall("listAssets", payload.toString()),
        ).assets
    }

    fun cancel(requestId: String) {
        val payload = buildJsonObject { put("requestId", requestId) }
        runCatching { customCall("cancel", payload.toString()) }
    }

    /** 设置项的初始值：按字段类型补空 / 默认，不把 null 提交给核心。 */
    fun initialSettings(fields: List<CustomSettingsField>): Map<String, JsonElement> =
        fields.associate { field ->
            field.key to when (field.type) {
                "bool" -> if (field.default is JsonPrimitive &&
                    field.default !is JsonNull &&
                    !field.default.isString
                ) {
                    field.default
                } else {
                    JsonPrimitive(false)
                }
                "number" -> if (field.default is JsonNull) JsonPrimitive("") else field.default
                "select" -> if (field.default is JsonNull) {
                    field.options.firstOrNull()?.value ?: JsonNull
                } else {
                    field.default
                }
                else -> if (field.default is JsonNull) JsonPrimitive("") else field.default
            }
        }
}
