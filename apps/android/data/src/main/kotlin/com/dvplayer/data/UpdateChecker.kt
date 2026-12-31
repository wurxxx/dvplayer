package com.dvplayer.data

import android.util.Log
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 版本更新检查：问 GitHub Releases，找 Android 手机端（`android-phone-v*`）最新一版。
 *
 * 桌面端查 `/releases/latest` 就够了，手机端不行：Android 的 Release 用独立标签 +
 * `make_latest: false`（不抢桌面端的 latest），所以这里
 * 列一批 Release 自己按 tag 挑。
 *
 * 同一版会按 ABI 拆成多个 APK（`DVPlayer-Phone-0.1.2-arm64.apk`、
 * `-x86_64.apk` …），所以还要按设备支持的 ABI 挑能装的那个；老 Release 的
 * universal 包（不带 ABI 后缀）仍然兜底。资产名里的 `Phone` / `TV` 用来区分
 * 端，手机端不会拿到 TV 的包，反之亦然。
 *
 * 结果在进程内缓存 10 分钟（未登录的 GitHub API 每小时只有 60 次），
 * 「检查更新」按钮走 force 绕过缓存。
 */
object UpdateChecker {

    const val REPO = "wurxxx/dvplayer"

    /** 项目主页 / 发布页，设置页「关于」里点得开。 */
    const val REPO_URL = "https://github.com/$REPO"
    const val RELEASES_URL = "$REPO_URL/releases"

    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=50"
    private const val CACHE_TTL_MS = 10 * 60 * 1000L

    /**
     * 哪一端：tag 前缀、资产名里的端标记、本地文件名里的端标记。
     *
     * 手机 / TV 是两条独立的版本线，Release 里也「绝不出两端混装」，所以挑资产
     * 时除了 tag 还要认资产名，避免哪天误附了另一端的包被装上。
     */
    enum class Target(val tagPrefix: String, val assetToken: String, val fileLabel: String) {
        Phone("android-phone-v", "phone", "Phone"),
        Tv("android-tv-v", "tv", "TV"),
    }

    /** 一个可安装的版本。 */
    data class Release(
        /** 只有版本号（`0.1.2`），不带 tag 前缀。 */
        val version: String,
        /** Release 正文（markdown），UI 只取前几行展示。 */
        val notes: String,
        /** APK 资产地址；GitHub 会 302 到 objects.githubusercontent.com。 */
        val apkUrl: String,
        /** 资产名（本地缓存就用它，同版本多 ABI 不会撞名）。 */
        val apkName: String = "",
        /** 文件大小，用于校验下载完整性；未知时为 0。 */
        val sizeBytes: Long = 0,
        /** Release 页面，下载失败时可以引导用户手动去下。 */
        val pageUrl: String = "",
        /** 挑中的包给哪个 ABI（`arm64-v8a` / `x86_64` …）；通用包为 null。 */
        val abi: String? = null,
        /** 这个包属于哪一端。 */
        val target: Target = Target.Phone,
    )

    sealed interface Result {
        /** 已经是最新（或当前版本更高）。 */
        data class UpToDate(val current: String) : Result

        /** 有新版可装。 */
        data class Available(val current: String, val release: Release) : Result

        /** 仓库里还没有 Android 手机版的 Release。 */
        data object NoRelease : Result

        data class Failed(val message: String) : Result
    }

    private var cachedAt = 0L
    private var cachedVersion = ""
    private var cachedAbis: List<String>? = null
    private var cachedTarget: Target? = null
    private var cachedProxy = ""
    private var cachedResult: Result? = null

    /**
     * 检查更新。会阻塞网络，必须放在工作线程。
     *
     * [currentVersion] 是当前安装包的 `versionName`（`0.1.1`），
     * [abis] 是设备的 `Build.SUPPORTED_ABIS`（首选架构在前），
     * [proxy] 是「下载加速」代理前缀（空 = 直连，见 [UpdateProxy]）。
     */
    @Synchronized
    fun check(
        currentVersion: String,
        abis: List<String>,
        target: Target = Target.Phone,
        force: Boolean = false,
        proxy: String? = null,
    ): Result {
        val current = normalize(currentVersion)
        val proxyKey = UpdateProxy.normalized(proxy)
        val now = System.currentTimeMillis()
        val hit = cachedResult
        if (!force && hit != null &&
            cachedVersion == current &&
            cachedAbis == abis &&
            cachedTarget == target &&
            cachedProxy == proxyKey &&
            now - cachedAt < CACHE_TTL_MS
        ) {
            return hit
        }

        val result = try {
            fetch(current, abis, target, proxy)
        } catch (err: IOException) {
            Result.Failed("网络不可用：${err.message ?: "连接失败"}")
        } catch (err: Exception) {
            Result.Failed("检查失败：${err.message ?: err.toString()}")
        }

        // 只缓存确定的结果；断网 / 限流下次还能立刻重试。
        if (result is Result.UpToDate || result is Result.Available || result is Result.NoRelease) {
            cachedAt = now
            cachedVersion = current
            cachedAbis = abis
            cachedTarget = target
            cachedProxy = proxyKey
            cachedResult = result
        }
        return result
    }

    /**
     * 清空进程内结果缓存。
     *
     * 缓存是 JVM 级单例状态：同一进程里任何一次成功检查都会在 TTL 内被后续
     * 同参数检查命中。测试套件（Robolectric 同配置类共享类加载器）里某个用例
     * 的检查结果可能经缓存影响别的用例，需要「状态只由本用例夹具决定」的用例
     * 应先清空再跑。
     */
    @Synchronized
    fun clearResultCache() {
        cachedAt = 0L
        cachedVersion = ""
        cachedAbis = null
        cachedTarget = null
        cachedProxy = ""
        cachedResult = null
    }

    /**
     * 与桌面端同一套语义：先直连，失败（网络异常或 GitHub 返回非 200）
     * 再走代理重试。国内网络下 api.github.com 经常先超时，代理是兜底路径。
     */
    private fun fetch(currentVersion: String, abis: List<String>, target: Target, proxy: String?): Result {
        val proxied = UpdateProxy.apply(API, proxy)
        val direct = try {
            fetchOnce(API, currentVersion, abis, target)
        } catch (err: IOException) {
            // 直连网络异常：有可用的代理就交给代理，没有就照旧上抛报「网络不可用」。
            if (proxied == API) throw err
            return fetchOnce(proxied, currentVersion, abis, target)
        }
        if (direct is Result.Failed && proxied != API) {
            // 直连返回非 200（限流等）：也让代理试一次，同桌面端。
            return fetchOnce(proxied, currentVersion, abis, target)
        }
        return direct
    }

    private fun fetchOnce(url: String, currentVersion: String, abis: List<String>, target: Target): Result {
        // 直连还是走代理，日志里一眼能看出来（同桌面端 [Update] 日志）。
        Log.d("DvUpdate", "检查更新：$url")
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "DVPlayer-Android/$currentVersion")
        }
        try {
            val code = conn.responseCode
            if (code == 403 || code == 429) {
                return Result.Failed("GitHub 访问太频繁，稍后再试")
            }
            if (code != HttpURLConnection.HTTP_OK) {
                return Result.Failed("GitHub 返回 HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val latest = parseLatest(body, abis, target) ?: return Result.NoRelease
            return if (isNewer(latest.version, currentVersion)) {
                Result.Available(currentVersion, latest)
            } else {
                Result.UpToDate(currentVersion)
            }
        } finally {
            conn.disconnect()
        }
    }

    // ---------------------------------------------------------------- 解析

    @Serializable
    internal data class GhAsset(
        val name: String = "",
        val size: Long = 0,
        @SerialName("browser_download_url") val url: String = "",
    )

    @Serializable
    internal data class GhRelease(
        @SerialName("tag_name") val tagName: String = "",
        val body: String = "",
        val draft: Boolean = false,
        @SerialName("html_url") val htmlUrl: String = "",
        val assets: List<GhAsset> = emptyList(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /**
     * 从 Releases 列表里挑出最新一版「这台设备能装」的包；没有就返回 null。
     *
     * 只认对应的 tag 前缀（手机 `android-phone-v*` / TV `android-tv-v*`，
     * 桌面端 `v*` 不参与），跳过草稿，版本号按数字段比大小；某版的资产里没有
     * 匹配的端或 ABI 时，这一版直接跳过，退到更旧但装得上的版本。
     */
    internal fun parseLatest(
        raw: String,
        abis: List<String> = emptyList(),
        target: Target = Target.Phone,
    ): Release? {
        val list = runCatching { json.decodeFromString<List<GhRelease>>(raw) }.getOrNull()
            ?: return null
        return list.asSequence()
            .filter { !it.draft }
            .filter { it.tagName.startsWith(target.tagPrefix, ignoreCase = true) }
            .mapNotNull { it.toRelease(target, abis) }
            .maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
    }

    private fun GhRelease.toRelease(target: Target, abis: List<String>): Release? {
        // startsWith 是忽略大小写的，取版本时按前缀长度截，别用区分大小写的 removePrefix。
        val version = normalize(tagName.substring(target.tagPrefix.length))
        if (version.isEmpty()) return null
        val apk = pickApk(assets, target, abis) ?: return null
        return Release(
            version = version,
            notes = body,
            apkUrl = apk.url,
            apkName = apk.name,
            sizeBytes = apk.size.coerceAtLeast(0),
            pageUrl = htmlUrl.ifBlank { RELEASES_URL },
            abi = abiOfAsset(apk.name),
            target = target,
        )
    }

    /**
     * 从一个 Release 的资产里挑这台设备能装的 APK。
     *
     * 顺序：先按设备支持的 ABI（`Build.SUPPORTED_ABIS` 的顺序，首选架构优先），
     * 再退到不带 ABI 后缀的通用包（老 Release 才有）。拆包后不再出 universal，
     * 所以两种都没有就返回 null——装不上的包不能算「可更新」。
     */
    internal fun pickApk(assets: List<GhAsset>, target: Target, abis: List<String>): GhAsset? {
        val apks = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) &&
                it.url.isNotBlank() &&
                targetOfAsset(it.name) == target
        }
        if (apks.isEmpty()) return null
        for (abi in abis) {
            apks.firstOrNull { abiOfAsset(it.name) == abi }?.let { return it }
        }
        return apks.firstOrNull { abiOfAsset(it.name) == null }
    }

    /**
     * 资产名里的端：`DVPlayer-Phone-0.1.2-arm64.apk` → Phone，
     * `DVPlayer-TV-0.1.2-arm64.apk` → TV；认不出来返回 null。
     */
    internal fun targetOfAsset(name: String): Target? {
        val lower = name.lowercase()
        return when {
            lower.contains(Target.Phone.assetToken) -> Target.Phone
            lower.contains(Target.Tv.assetToken) -> Target.Tv
            else -> null
        }
    }

    /**
     * 资产名里的 ABI，归一成 Android 的 ABI 名；没有 ABI 标记 = 通用包，返回 null。
     *
     * CI 的产物名用 AGP split 目录里的短名（`arm64`），配置里又写全名
     * （`arm64-v8a`），两种都认。`x86_64` 必须在 `x86` 前面判。
     */
    internal fun abiOfAsset(name: String): String? {
        val lower = name.lowercase()
        return when {
            lower.contains("arm64-v8a") || lower.contains("arm64") -> "arm64-v8a"
            lower.contains("armeabi-v7a") -> "armeabi-v7a"
            lower.contains("x86_64") -> "x86_64"
            lower.contains("x86") -> "x86"
            else -> null
        }
    }

    // ---------------------------------------------------------------- 版本号

    /** `v0.1.5` / `0.1.5-beta` / `0.1.5+abc` → `0.1.5`。 */
    internal fun normalize(raw: String): String {
        var value = raw.trim()
        if (value.startsWith("v") || value.startsWith("V")) value = value.drop(1)
        val cut = value.indexOfFirst { it == '-' || it == '+' }
        if (cut >= 0) value = value.substring(0, cut)
        return value.trim()
    }

    /** 按数字段比较（`0.1.10 > 0.1.9`）；缺的段当 0。 */
    internal fun isNewer(candidate: String, current: String): Boolean =
        compareVersions(candidate, current) > 0

    internal fun compareVersions(left: String, right: String): Int {
        val a = normalize(left).split('.').map { it.toIntOrNull() ?: 0 }
        val b = normalize(right).split('.').map { it.toIntOrNull() ?: 0 }
        for (index in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(index) { 0 }
            val y = b.getOrElse(index) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
