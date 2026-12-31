package com.dvplayer.core

import android.content.Context

/**
 * 全端统一的客户端 User-Agent：`DVPlayer/<安装包版本>`。
 *
 * 与共享核心的 authenticated_http_client、海报下载同口径（核心版本号也是
 * 启动时注入的安装包 versionName）；版本从安装包现读，取不到退回 `DVPlayer`。
 * 播放器（Media3 / mpv）没有源自带 UA 时默认发这个，不再落到 ExoPlayer /
 * Dalvik / mpv 的默认身份。
 */
object DvUserAgent {
    const val Name: String = "User-Agent"
    const val Fallback: String = "DVPlayer"

    /** 拼出 `DVPlayer/<version>`；空版本退回 [Fallback]。 */
    fun format(version: String): String {
        val trimmed = version.trim()
        return if (trimmed.isEmpty()) Fallback else "DVPlayer/$trimmed"
    }

    /** 当前安装包的统一 UA。 */
    fun of(context: Context): String = format(DvClientInfo.installedVersion(context))

    /**
     * 给播放请求头补统一 UA：源自带的 `User-Agent`（含显式空值，部分网盘源要求
     * 不带 UA 或指定 UA）优先，没有才补 [userAgent]。
     */
    fun withDefault(headers: List<HttpHeader>, userAgent: String): List<HttpHeader> =
        if (headers.any { it.name.equals(Name, ignoreCase = true) }) headers
        else headers + HttpHeader(Name, userAgent)
}
