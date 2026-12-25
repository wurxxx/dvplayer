package com.dvplayer.core

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

/** 自定义源错误码分类（优先结构化 errorCode，旧文案兜底）与设置默认值。 */
class CustomSourceErrorsTest {

    @Test
    fun `structured error codes classify without parsing localized text`() {
        assertEquals(
            CustomErrorKind.HttpConfirmRequired,
            CustomSourceErrors.classify(CoreException("本地化文案无关", null, "HTTP_CONFIRM_REQUIRED")),
        )
        assertEquals(
            CustomErrorKind.ConfirmRequired,
            CustomSourceErrors.classify(CoreException("任意", null, "CONFIRM_REQUIRED")),
        )
        assertEquals(
            CustomErrorKind.InteractionRequired,
            CustomSourceErrors.classify(CoreException("任意", null, "INTERACTION_REQUIRED")),
        )
        assertEquals(
            CustomErrorKind.Unsupported,
            CustomSourceErrors.classify(CoreException("任意", null, "UNSUPPORTED")),
        )
        assertEquals(
            CustomErrorKind.NoSupportedSite,
            CustomSourceErrors.classify(CoreException("任意", null, "NO_SUPPORTED_SITE")),
        )
        assertEquals(
            CustomErrorKind.InvalidSettings,
            CustomSourceErrors.classify(CoreException("任意", null, "INVALID_SETTINGS")),
        )
    }

    @Test
    fun `legacy key and lock errors are no longer special client prompts`() {
        // 加密源由核心内置密钥自动解封：客户端不再识别 / 提示导入密钥与锁定。
        assertEquals(
            CustomErrorKind.Other,
            CustomSourceErrors.classify(CoreException("任意", null, "KEY_REQUIRED")),
        )
        assertEquals(
            CustomErrorKind.Other,
            CustomSourceErrors.classifyMessage("导入密钥不正确或文件已被篡改"),
        )
        assertEquals(
            CustomErrorKind.Other,
            CustomSourceErrors.classifyMessage("LOCKED: 加密来源已锁定，请输入导入密钥解锁"),
        )
        assertEquals(
            "无法打开该来源文件，请确认文件完整。",
            CustomSourceErrors.message(CoreException("LOCKED: 加密来源已锁定", null, "LOCKED")),
        )
    }

    @Test
    fun `legacy message fallback recognizes http and confirm prompts`() {
        assertEquals(
            CustomErrorKind.HttpConfirmRequired,
            CustomSourceErrors.classifyMessage("该地址使用明文 HTTP，需确认允许后重试"),
        )
        assertEquals(
            CustomErrorKind.ConfirmRequired,
            CustomSourceErrors.classifyMessage("站点地址改变，需要重新确认授权域名：https://a.example"),
        )
        assertEquals(
            CustomErrorKind.NoSupportedSite,
            CustomSourceErrors.classifyMessage("没有可用的站点"),
        )
    }

    @Test
    fun `v2 metadata and cursor decode while legacy fields keep defaults`() {
        val manifest = CoreJson.format.decodeFromString<CustomManifest>(
            """{"format":"dvplayer","schema":2,"revision":1,"features":["home","play"],"containerVersion":3,"permissions":{"domains":["api.example.com"],"mediaDomains":["cdn.example.com"],"imageDomains":["img.example.com"],"optionalCapabilities":["storage"],"requiredUnsupported":[]}}""",
        )
        assertEquals(2, manifest.schema)
        assertEquals(1, manifest.revision)
        assertEquals(listOf("home", "play"), manifest.features)
        assertEquals(3, manifest.containerVersion)
        assertEquals(listOf("cdn.example.com"), manifest.permissions.mediaDomains)
        assertEquals(listOf("img.example.com"), manifest.permissions.imageDomains)
        assertEquals(listOf("storage"), manifest.permissions.optionalCapabilities)

        val page = CoreJson.format.decodeFromString(
            Page.serializer(JsonElement.serializer()),
            """{"items":[],"total":-1,"page":1,"pageSize":30,"hasMore":true,"nextCursor":"next"}""",
        )
        assertEquals("next", page.nextCursor)
        val legacy = CoreJson.format.decodeFromString(
            Page.serializer(JsonElement.serializer()),
            """{"items":[],"total":10,"page":1,"pageSize":30}""",
        )
        assertEquals(null, legacy.nextCursor)
        assertEquals(null, legacy.meta)
    }

    @Test
    fun `index coverage remains separate from matches and home preview size`() {
        val json = CoreJson.format
        val feed = json.decodeFromString<HomeFeed>(
            """{"sections":[{"id":"a","title":"合集","itemCount":42},{"id":"b","title":"推荐"}]}""",
        )
        assertEquals(listOf(42, null), feed.sections.map { it.itemCount })
        val result = json.decodeFromString<DiscoveryResult>(
            """{"total":1,"items":[{"id":"s:1","sourceId":"s","title":"第一季","kind":"series","groupKey":"g"}],"meta":{"indexedCount":12,"totalCount":42,"indexing":true}}""",
        )
        assertEquals(1, result.total)
        assertEquals("g", result.items.single().groupKey)
        assertEquals(SearchMeta(12, 42, indexing = true), result.meta)
        val detail = json.decodeFromString<MediaDetail>(
            """{"id":"s:end","title":"末集","kind":"episode","nextItemId":"s:next"}""",
        )
        assertEquals("s:next", detail.nextItemId)
    }

    @Test
    fun `initial settings fill typed defaults without null`() {
        val fields = listOf(
            CustomSettingsField(key = "site", label = "站点", type = "url", default = JsonPrimitive("https://a.example")),
            CustomSettingsField(key = "timeout", label = "超时", type = "number", default = JsonPrimitive(10)),
            CustomSettingsField(key = "enabled", label = "启用", type = "bool", default = JsonNull),
            CustomSettingsField(
                key = "quality",
                label = "清晰度",
                type = "select",
                default = JsonNull,
                options = listOf(CustomSettingsOption(label = "高清", value = JsonPrimitive("hd"))),
            ),
        )
        val values = CustomSourceApi.initialSettings(fields)
        assertEquals(JsonPrimitive("https://a.example"), values["site"])
        assertEquals(JsonPrimitive(10), values["timeout"])
        assertEquals(JsonPrimitive(false), values["enabled"])
        assertEquals(JsonPrimitive("hd"), values["quality"])
    }
}
