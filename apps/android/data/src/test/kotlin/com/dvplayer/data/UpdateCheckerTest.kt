package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 更新检查的纯解析部分：挑版本、挑 ABI、比版本号。
 *
 * 联网那部分没法在单测里跑（GitHub 匿名接口限流 60 次/小时），所以逻辑都
 * 拆成了 `parseLatest` / `pickApk` / `isNewer` 这些纯函数，样本直接抄 API 的
 * 响应结构。发版产物按 ABI 拆包（`DVPlayer-Phone-0.1.2-arm64.apk`），所以
 * 「设备能不能装」也要在这里覆盖。
 */
class UpdateCheckerTest {

    private val arm64 = listOf("arm64-v8a", "armeabi-v7a")
    private val emulator = listOf("x86_64", "x86")

    @Test
    fun `版本号去掉前缀与后缀`() {
        assertEquals("0.1.5", UpdateChecker.normalize("v0.1.5"))
        assertEquals("0.1.5", UpdateChecker.normalize("V0.1.5"))
        assertEquals("0.1.5", UpdateChecker.normalize(" 0.1.5 "))
        assertEquals("0.1.5", UpdateChecker.normalize("0.1.5-beta"))
        assertEquals("0.1.5", UpdateChecker.normalize("0.1.5+build.7"))
        assertEquals("", UpdateChecker.normalize(""))
    }

    @Test
    fun `按数字段比较版本`() {
        // 0.1.10 必须大于 0.1.9，字符串比较会判反。
        assertTrue(UpdateChecker.isNewer("0.1.10", "0.1.9"))
        assertTrue(UpdateChecker.isNewer("0.2.0", "0.1.99"))
        assertTrue(UpdateChecker.isNewer("1.0", "0.9.9"))
        assertFalse(UpdateChecker.isNewer("0.1.9", "0.1.10"))
        assertFalse(UpdateChecker.isNewer("0.1.1", "0.1.1"))
        // 缺的段当 0：0.1 与 0.1.0 相同。
        assertEquals(0, UpdateChecker.compareVersions("0.1", "0.1.0"))
        assertFalse(UpdateChecker.isNewer("0.1.0", "0.1"))
    }

    @Test
    fun `只认手机版标签且取最大版本`() {
        val raw = """
            [
              ${release("v0.1.11", apk = "DvPlayer-0.1.11-macos-arm64.dmg")},
              ${release("android-tv-v9.9.9", apk = "DVPlayer-TV-9.9.9-arm64.apk")},
              ${release("android-phone-v0.1.9", apk = "DVPlayer-Phone-0.1.9.apk")},
              ${release("android-phone-v0.1.10", apk = "DVPlayer-Phone-0.1.10-arm64.apk", size = 24_500_000)},
              ${release("android-phone-v0.2.0", apk = "DVPlayer-Phone-0.2.0-arm64.apk", draft = true)}
            ]
        """.trimIndent()

        val latest = UpdateChecker.parseLatest(raw, arm64)
        assertEquals("0.1.10", latest?.version)
        assertEquals(
            "https://github.com/wurxxx/dvplayer/releases/download/android-phone-v0.1.10/DVPlayer-Phone-0.1.10-arm64.apk",
            latest?.apkUrl,
        )
        assertEquals(24_500_000L, latest?.sizeBytes)
    }

    @Test
    fun `预发布标签也参与比较`() {
        // 历史 Android Release 曾带 prerelease 标记，解析时不能因此忽略。
        val raw = """
            [
              ${release("android-phone-v0.1.1", apk = "DVPlayer-Phone-0.1.1-arm64.apk", prerelease = true)},
              ${release("android-phone-v0.1.0", apk = "DVPlayer-Phone-0.1.0-arm64.apk", prerelease = true)}
            ]
        """.trimIndent()

        assertEquals("0.1.1", UpdateChecker.parseLatest(raw, arm64)?.version)
    }

    @Test
    fun `按设备 ABI 挑资产`() {
        // 一台机器只有一个 Release，里面按 ABI 拆了多个包：选自己能装的，不看列表顺序。
        val raw = """
            [
              ${releaseWithAssets(
                  "android-phone-v0.1.2",
                  listOf(
                      "DVPlayer-Phone-0.1.2-x86_64.apk",
                      "DVPlayer-Phone-0.1.2-arm64.apk",
                  ),
              )}
            ]
        """.trimIndent()

        val phone = UpdateChecker.parseLatest(raw, arm64)
        assertEquals("arm64-v8a", phone?.abi)
        assertEquals("DVPlayer-Phone-0.1.2-arm64.apk", phone?.apkName)
        assertEquals(UpdateChecker.Target.Phone, phone?.target)

        // 模拟器（16KB 页）只有 x86_64 的包能跑。
        val simulator = UpdateChecker.parseLatest(raw, emulator)
        assertEquals("x86_64", simulator?.abi)
        assertEquals("DVPlayer-Phone-0.1.2-x86_64.apk", simulator?.apkName)
    }

    @Test
    fun `ABI 全名与 arm64 简写都认`() {
        val raw = """
            [
              ${release("android-phone-v0.1.2", apk = "DVPlayer-Phone-0.1.2-arm64-v8a.apk")}
            ]
        """.trimIndent()

        val r = UpdateChecker.parseLatest(raw, arm64)
        assertEquals("arm64-v8a", r?.abi)
    }

    @Test
    fun `有专用包时不用通用包`() {
        val raw = """
            [
              ${releaseWithAssets(
                  "android-phone-v0.1.2",
                  listOf("DVPlayer-Phone-0.1.2.apk", "DVPlayer-Phone-0.1.2-arm64.apk"),
              )}
            ]
        """.trimIndent()

        assertEquals("DVPlayer-Phone-0.1.2-arm64.apk", UpdateChecker.parseLatest(raw, arm64)?.apkName)
        // 设备支持 armeabi-v7a 但 Release 没有，就退到通用包。
        assertEquals("DVPlayer-Phone-0.1.2.apk", UpdateChecker.parseLatest(raw, listOf("armeabi-v7a"))?.apkName)
    }

    @Test
    fun `旧 Release 的通用包仍可用`() {
        // 0.1.1 是拆包前发的，只有一个不带 ABI 的包。
        val raw = """[ ${release("android-phone-v0.1.1", apk = "DVPlayer-Phone-0.1.1.apk")} ]"""

        val r = UpdateChecker.parseLatest(raw, arm64)
        assertEquals("0.1.1", r?.version)
        assertNull(r?.abi)
    }

    @Test
    fun `装不上的包不算可更新`() {
        // 0.1.3 只出了 x86_64（手机装不了），要退回 0.1.2 的 arm64。
        val raw = """
            [
              ${releaseWithAssets("android-phone-v0.1.3", listOf("DVPlayer-Phone-0.1.3-x86_64.apk"))},
              ${releaseWithAssets("android-phone-v0.1.2", listOf("DVPlayer-Phone-0.1.2-arm64.apk"))}
            ]
        """.trimIndent()

        assertEquals("0.1.2", UpdateChecker.parseLatest(raw, arm64)?.version)

        val onlyForeign = """[ ${releaseWithAssets("android-phone-v0.1.3", listOf("DVPlayer-Phone-0.1.3-x86_64.apk"))} ]"""
        assertNull(UpdateChecker.parseLatest(onlyForeign, arm64))
    }

    @Test
    fun `手机端不会拿到 TV 的包`() {
        // 理论上一版只出一端，这里防的是「误附了另一端的资产」。
        val raw = """
            [
              ${release("android-phone-v0.1.4", apk = "DVPlayer-TV-0.1.4-arm64.apk")}
            ]
        """.trimIndent()

        assertNull(UpdateChecker.parseLatest(raw, arm64))
    }

    @Test
    fun `TV 端只挑 TV 的包`() {
        val raw = """
            [
              ${releaseWithAssets(
                  "android-tv-v0.1.4",
                  listOf("DVPlayer-Phone-0.1.4-arm64.apk", "DVPlayer-TV-0.1.4-arm64.apk"),
              )}
            ]
        """.trimIndent()

        assertEquals(
            "DVPlayer-TV-0.1.4-arm64.apk",
            UpdateChecker.parseLatest(raw, arm64, UpdateChecker.Target.Tv)?.apkName,
        )
        // 手机端看同一份响应，应该完全挑不到东西。
        assertNull(UpdateChecker.parseLatest(raw, arm64, UpdateChecker.Target.Phone))
    }

    @Test
    fun `没有 APK 资产的不算可更新`() {
        val raw = """
            [
              ${release("android-phone-v0.3.0", apk = null)},
              ${release("android-phone-v0.1.1", apk = "DVPlayer-Phone-0.1.1-arm64.apk")}
            ]
        """.trimIndent()

        // 0.3.0 置顶但没传包，得退回到能下载的 0.1.1。
        assertEquals("0.1.1", UpdateChecker.parseLatest(raw, arm64)?.version)

        val noApk = """[ ${release("android-phone-v0.3.0", apk = null)} ]"""
        assertNull(UpdateChecker.parseLatest(noApk, arm64))
    }

    @Test
    fun `没有手机版 Release 返回 null`() {
        val raw = """
            [
              ${release("v0.1.11", apk = "DvPlayer-0.1.11-win-x64-setup.exe")},
              ${release("android-tv-v0.1.0", apk = "DVPlayer-TV-0.1.0-arm64.apk")}
            ]
        """.trimIndent()

        assertNull(UpdateChecker.parseLatest(raw, arm64))
    }

    @Test
    fun `坏响应不崩溃`() {
        assertNull(UpdateChecker.parseLatest(""))
        assertNull(UpdateChecker.parseLatest("not json"))
        assertNull(UpdateChecker.parseLatest("""{"message":"Not Found"}"""))
        assertNull(UpdateChecker.parseLatest("[]"))
    }

    @Test
    fun `release 页面地址缺省时用发布页`() {
        val raw = """[ ${release("android-phone-v0.1.2", apk = "DVPlayer-Phone-0.1.2-arm64.apk", htmlUrl = "")} ]"""
        assertEquals(UpdateChecker.RELEASES_URL, UpdateChecker.parseLatest(raw, arm64)?.pageUrl)
    }

    // ------------------------------------------------------------ 样本

    /** 一条 GitHub Release 的 JSON（只留解析用到的字段）。 */
    private fun release(
        tag: String,
        apk: String?,
        size: Long = 20_000_000,
        draft: Boolean = false,
        prerelease: Boolean = false,
        htmlUrl: String = "https://github.com/wurxxx/dvplayer/releases/tag/$tag",
    ): String = releaseWithAssets(
        tag = tag,
        assets = listOfNotNull(apk ?: "notes.txt"),
        size = size,
        draft = draft,
        prerelease = prerelease,
        htmlUrl = htmlUrl,
    )

    /** 同一个 Release 里多个资产（拆 ABI 后的样子）。 */
    private fun releaseWithAssets(
        tag: String,
        assets: List<String>,
        size: Long = 20_000_000,
        draft: Boolean = false,
        prerelease: Boolean = true,
        htmlUrl: String = "https://github.com/wurxxx/dvplayer/releases/tag/$tag",
    ): String {
        val items = assets.joinToString(",\n") { name ->
            """
                {
                  "name": "$name",
                  "size": $size,
                  "browser_download_url": "https://github.com/wurxxx/dvplayer/releases/download/$tag/$name"
                }
            """.trimIndent()
        }
        return """
            {
              "tag_name": "$tag",
              "body": "## 更新内容\n\n- 修点东西",
              "draft": $draft,
              "prerelease": $prerelease,
              "html_url": "$htmlUrl",
              "assets": [ $items ]
            }
        """.trimIndent()
    }
}
