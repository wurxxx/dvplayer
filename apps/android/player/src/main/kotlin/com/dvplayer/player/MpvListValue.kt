package com.dvplayer.player

/**
 * mpv 列表选项（`http-header-fields`）的单项转义：`\` 和 `,` 都要逃。
 *
 * mpv 按 `,` 切列表、`\` 转义（options/m_option.c 的 get_nextsep），
 * 不逃的后果不是「少一个头」而是把一项拆成半行非法头：自定义源的
 * User-Agent 里带 `(KHTML, like Gecko)`，切开后剩下
 * `like Gecko) Chrome/131.0.0.0 Safari/537.36` 没有冒号，被原样拼进
 * 请求头，CDN 直接回 400 Bad Request（Android 真机实测）。
 *
 * 桌面端一直这么转义（Windows `MpvProcess.EscapeListValue`、macOS
 * `MpvEngine.escapeListValue`），手机端漏了。
 */
fun mpvListValue(value: String): String =
    value.replace("\\", "\\\\").replace(",", "\\,")
