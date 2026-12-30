package com.dvplayer.ui.tv

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TV 屏幕测试的网络与缓存夹具。
 *
 * 测试环境一律断外网：走系统代理的路径（如设置页的更新检查）按
 * [blockNetworkFast]（秒败）接管。注意 DiscoverApi 的请求显式走
 * Proxy.NO_PROXY 直连、代理属性拦不住——发现页的应对见 TvDiscoverUiTest
 * 类注释（绕开对外部请求结果的依赖）。
 *
 * 代理属性一经设置便不还原：更新检查走 HttpURLConnection 真实网络，
 * 负载下迟发的检查可能错过还原窗口、漏到真实网络——检查在飞时持有
 * UpdateChecker 的 monitor，会饿住后续用例的检查，成功结果还会污染
 * JVM 级缓存。持久断网消除这个窗口。Robolectric 的 android-all jar
 * 下载发生在测试执行之前，不受影响。
 */

private fun setProxy(host: String, port: Int) {
    System.setProperty("http.proxyHost", host)
    System.setProperty("http.proxyPort", port.toString())
    System.setProperty("https.proxyHost", host)
    System.setProperty("https.proxyPort", port.toString())
}

/** 全部 HTTP(S) 指向本机死端口：外部请求立刻失败（快速断网）。 */
fun blockNetworkFast() = setProxy("127.0.0.1", 1)

/** 发现页当天缓存（DiscoverStore 构造时读；日期是今天且非空即不重抓）。 */
fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())

/**
 * 写 discover_daily.json。条目 JSON 由调用方拼（[DiscoverFeed] 的字段都有
 * 默认值，最简形态即可被 ignoreUnknownKeys 的解码吃下），例如：
 * `{"HotMovie":[{"id":"douban:movie:1","title":"某片","kind":"Movie","source":"douban"}]}`
 */
fun seedDiscoverCache(
    context: Context,
    itemsJson: String,
    fetchedAt: Long = 0L,
    tmdbError: String? = null,
    date: String = today(),
) {
    val file = File(context.applicationContext.filesDir, "discover_daily.json")
    file.writeText(
        buildString {
            append("{\"date\":\"").append(date)
            append("\",\"fetchedAt\":").append(fetchedAt)
            append(",\"items\":").append(itemsJson)
            if (tmdbError != null) {
                append(",\"tmdbError\":\"").append(tmdbError).append("\"")
            }
            append("}")
        },
    )
}

/** 清掉发现页缓存与全部 TV 相关 SharedPreferences（用例间互不污染）。 */
fun clearTvTestState(context: Context) {
    File(context.applicationContext.filesDir, "discover_daily.json").delete()
    // dv_search_scope：搜索范围选择的落盘处，不清会跨用例带上前一个用例选的范围。
    listOf("dv_sources", "dv_search", "dv_search_scope", "dv_tv_source", "dv_discover", "dv_tv_keyboard", "dv_tv_home", "dv_private_sources").forEach { name ->
        context.applicationContext
            .getSharedPreferences(name, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }
}
