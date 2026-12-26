package com.dvplayer.data

import com.dvplayer.core.SubtitleInfo

/**
 * 音轨 / 字幕的显示文案与默认轨挑选。
 *
 * 移植自桌面版 `TrackPrefs.swift` 的同名逻辑，保证三端字幕菜单长得一样：
 * 语言名 + 轨标题（`中文 · 简体`、`英语 · SDH`），别把 `chi` 这种语言码
 * 直接怼给用户，也别把 4 条 PGS 字幕全显示成「中文」看不出区别。
 */
object TrackLabels {

    /** 中文相关的语言码前缀（`zh`、`chi`、`zho`、`chs`、`cht`、`cmn`、`yue`）。 */
    private val chinesePrefixes = listOf("zh", "chi", "zho", "chs", "cht", "cmn", "yue")

    /** 标题里出现这些词就算中文轨（服务器给的中文标题常常没有语言码）。 */
    private val chineseHints = listOf(
        "中文", "简体", "繁体", "簡體", "繁體", "简中", "繁中", "中字", "中英", "双语",
        // 「国语音轨」「粤语音轨」是华语片源的常见写法，标题里没写「中文」。
        "国语", "粤语", "國語", "粵語", "普通话", "普通話", "闽南语", "閩南語",
        "chinese", "mandarin", "cantonese", "chs", "cht",
    )

    /** 这些语言码表示「没识别出来」，不该显示给用户（飞牛会给 `zz-unknown`）。 */
    private val unknownLanguages = setOf(
        "und", "unknown", "unk", "undetermined", "mul", "zxx", "mis", "zz", "zz-unknown",
    )

    /**
     * 标题只是容器 / 编码标签时不算标题。
     *
     * 字幕侧是 `HDMV PGS_SUBTITLE` / `subrip`；音轨侧内核常直接把编码当标题
     * （`AC3`、`DTS`、`AAC`），这类标题要被服务器的「国语音轨」覆盖掉。
     */
    private val codecTokens = listOf(
        "hdmv", "pgs", "subtitle", "subtitles", "subrip", "vobsub", "dvd_subtitle",
        "dvdsub", "mov_text", "webvtt", "ttml", "dvb", "ssa", "ass", "srt", "text",
        // 音频编码
        "ac3", "eac3", "dts", "truehd", "atmos", "flac", "aac", "mp3", "opus",
        "lpcm", "pcm_s16le", "pcm_s24le", "vorbis", "alac", "wma",
    )

    private val languageNames = listOf(
        "zh" to "中文", "chi" to "中文", "zho" to "中文", "cmn" to "中文", "yue" to "中文",
        "chs" to "中文", "cht" to "中文",
        "zh-cn" to "中文", "zh-sg" to "中文", "zh-tw" to "中文", "zh-hk" to "中文",
        "zh-hans" to "中文", "zh-hant" to "中文",
        "en" to "英语", "eng" to "英语",
        "ja" to "日语", "jpn" to "日语",
        "ko" to "韩语", "kor" to "韩语",
        "fr" to "法语", "fre" to "法语", "fra" to "法语",
        "de" to "德语", "ger" to "德语", "deu" to "德语",
        "es" to "西班牙语", "spa" to "西班牙语",
        "it" to "意大利语", "ita" to "意大利语",
        "ru" to "俄语", "rus" to "俄语",
        "pt" to "葡萄牙语", "por" to "葡萄牙语",
        "ar" to "阿拉伯语", "ara" to "阿拉伯语",
        "hi" to "印地语", "hin" to "印地语",
        "th" to "泰语", "tha" to "泰语",
        "vi" to "越南语", "vie" to "越南语",
        "id" to "印尼语", "ind" to "印尼语",
        "ms" to "马来语", "msa" to "马来语", "may" to "马来语",
        "tr" to "土耳其语", "tur" to "土耳其语",
        "pl" to "波兰语", "pol" to "波兰语",
        "nl" to "荷兰语", "dut" to "荷兰语", "nld" to "荷兰语",
        "sv" to "瑞典语", "swe" to "瑞典语",
        "da" to "丹麦语", "dan" to "丹麦语",
        "no" to "挪威语", "nor" to "挪威语", "nb" to "挪威语", "nn" to "挪威语",
        "fi" to "芬兰语", "fin" to "芬兰语",
        "cs" to "捷克语", "cze" to "捷克语", "ces" to "捷克语",
        "el" to "希腊语", "gre" to "希腊语", "ell" to "希腊语",
        "he" to "希伯来语", "heb" to "希伯来语",
        "hu" to "匈牙利语", "hun" to "匈牙利语",
        "uk" to "乌克兰语", "ukr" to "乌克兰语",
        "ro" to "罗马尼亚语", "rum" to "罗马尼亚语", "ron" to "罗马尼亚语",
        "fa" to "波斯语", "per" to "波斯语", "fas" to "波斯语",
    )

    private val languageHints = listOf(
        "chinese" to "中文", "mandarin" to "中文", "cantonese" to "中文",
        "english" to "英语", "japanese" to "日语", "korean" to "韩语",
        "french" to "法语", "german" to "德语", "spanish" to "西班牙语",
        "italian" to "意大利语", "russian" to "俄语", "portuguese" to "葡萄牙语",
        "arabic" to "阿拉伯语", "hindi" to "印地语", "thai" to "泰语",
        "vietnamese" to "越南语", "indonesian" to "印尼语", "malay" to "马来语",
        "turkish" to "土耳其语", "polish" to "波兰语", "dutch" to "荷兰语",
        "swedish" to "瑞典语", "danish" to "丹麦语", "norwegian" to "挪威语",
        "finnish" to "芬兰语", "czech" to "捷克语", "greek" to "希腊语",
        "hebrew" to "希伯来语", "hungarian" to "匈牙利语", "ukrainian" to "乌克兰语",
        "romanian" to "罗马尼亚语", "persian" to "波斯语",
    )

    private fun hasCjk(text: String): Boolean =
        text.any { it.code in 0x4E00..0x9FFF }

    /**
     * 语言码是不是「没识别出来」。
     *
     * 核心只把 `und` / `unknown` 归成未知，飞牛却会给 `zz-unknown`（`zz` 是
     * ISO 639 的保留码），这种码直接显示给用户没有意义。
     */
    private fun isUnknownLanguage(key: String): Boolean =
        key in unknownLanguages || key.startsWith("zz")

    /** 语言码 → 中文名（`chi` → 中文、`en` → 英语）。认不出就原样返回。 */
    fun languageName(language: String?): String? {
        val raw = language?.trim().orEmpty()
        if (raw.isEmpty()) return null

        val key = raw.lowercase().replace("_", "-")
        if (isUnknownLanguage(key)) return null

        // 服务器已经给了中文名（`中文` / `简体中文`）就直接用。
        if (hasCjk(raw)) return raw

        languageNames.firstOrNull { it.first == key }?.let { return it.second }

        // `zh-CN` / `en-US`：主标签能认出来就用主标签。
        val primary = key.substringBefore("-")
        if (primary != key) {
            languageNames.firstOrNull { it.first == primary }?.let { return it.second }
        }

        // 英文写法的名字（VLC 或部分服务器会给 `Chinese` / `English`）。
        languageHints.firstOrNull { key.contains(it.first) }?.let { return it.second }

        return raw
    }

    /** 语言 / 标题看起来是中文轨（`zh`、`chi`、`简中`、`中英` 这些都算）。 */
    fun isChinese(language: String?, title: String?): Boolean {
        val lang = language?.trim()?.lowercase().orEmpty()
        if (lang == "中文") return true
        if (lang.isNotEmpty() && chinesePrefixes.any { lang.startsWith(it) }) return true

        val text = title?.lowercase().orEmpty()
        if (text.isEmpty()) return false
        return chineseHints.any { text.contains(it) }
    }

    /** 简体字幕：`Simplified Chinese` / `简` / `chs` / `zh-CN` 都算（标题里也认 CHS 标记）。 */
    fun isSimplified(language: String?, title: String?): Boolean {
        val text = title?.lowercase().orEmpty()
        val lang = language?.trim()?.lowercase().orEmpty()
        return text.contains("simplified") || text.contains("简") || text.contains("簡") ||
            lang.contains("hans") ||
            lang in setOf("chs", "cn", "zh-cn", "zh-hans") ||
            "chs" in titleTokens(title)
    }

    /** 繁体字幕：`Traditional Chinese` / `繁` / `cht` / `zh-TW` 都算（标题里也认 CHT 标记）。 */
    fun isTraditional(language: String?, title: String?): Boolean {
        val text = title?.lowercase().orEmpty()
        val lang = language?.trim()?.lowercase().orEmpty()
        return text.contains("traditional") || text.contains("繁") ||
            lang.contains("hant") ||
            lang in setOf("cht", "zh-tw", "zh-hk", "zh-hant") ||
            "cht" in titleTokens(title)
    }

    /** 标题里的英文单词片段（`CHS&ENG` → `[chs, eng]`），用于识别 `chs` / `cht` 等标记。 */
    private fun titleTokens(title: String?): List<String> =
        title?.lowercase()?.split(Regex("[^a-z0-9]+"))?.filter { it.isNotEmpty() }.orEmpty()

    /** 标题是否明示中英双语（`CHS&ENG` / `简英` / `双语`）：默认字幕优先挑纯中文轨。 */
    fun isBilingual(title: String?): Boolean {
        val text = title?.lowercase().orEmpty()
        return "eng" in titleTokens(title) || text.contains("英") || text.contains("双语") ||
            text.contains("雙語") || text.contains("bilingual")
    }

    /**
     * 内核给的占位标题：`字幕 1` / `音轨 2` / `视频 3`。
     *
     * mpv 在没有 `title` 标签时会用 `kindLabel` 拼一个 `字幕 <id>` 当标题，
     * 那不是真标题——当成没有标题，让 [subtitleLabel] 自己按语言拼。
     */
    private fun isPlaceholderLabel(title: String?): Boolean {
        val text = title?.trim().orEmpty()
        if (text.isEmpty()) return false
        val prefix = listOf("字幕", "音轨", "视频").firstOrNull { text.startsWith(it) }
            ?: return false
        return text.removePrefix(prefix).trim().all { it.isDigit() }
    }

    /** 标题只是编码标签（`HDMV PGS_SUBTITLE`、`subrip`）或纯序号（`1`）时算没有标题。 */
    fun isCodecLabel(title: String?): Boolean {
        var text = title?.trim()?.lowercase().orEmpty()
        if (text.isEmpty()) return true
        for (token in codecTokens) text = text.replace(token, " ")
        return text.none { it.isLetter() }
    }

    /** 去掉没意义的标题；null = 这条轨没有标题。 */
    fun cleanTitle(title: String?): String? {
        val text = title?.trim().orEmpty()
        if (text.isEmpty() || isCodecLabel(text) || isPlaceholderLabel(text)) return null
        return text
    }

    /**
     * 字幕菜单 / 按钮的文案：`语言 · 标题`，缺哪个跳哪个。
     *
     * 两个都没有时用序号兜底（`字幕 3`）；`ordinal` 为 0（按钮、媒体信息卡
     * 这类单条展示）时只写「字幕」。
     *
     * 奥德赛那 4 条 PGS 全是 `chi`、标题都是 `HDMV PGS_SUBTITLE`，光看语言
     * 全叫「中文」分不出哪条是哪条，这里补上序号。
     */
    fun subtitleLabel(language: String?, title: String?, ordinal: Int = 0): String {
        var lang = languageName(language)
        var text = cleanTitle(title)

        // 简繁信息从标题里提出来，显示成「中文 · 简体」；双语轨保留英文标记。
        if (isSimplified(language, title)) {
            lang = "中文"
            text = if (isBilingual(title)) "简体 + 英语" else "简体"
        } else if (isTraditional(language, title)) {
            lang = "中文"
            text = if (isBilingual(title)) "繁体 + 英语" else "繁体"
        } else if (lang == null && isChinese(language, title)) {
            lang = "中文"
        }

        // 标题里重复了语言名（`中文` / `English`）就别再拼一遍。
        if (text != null && lang != null) {
            if (text == lang || (!text.contains(" ") && languageName(text) == lang)) {
                text = null
            }
        }

        val parts = buildList {
            lang?.let { add(it) }
            text?.let { add(it) }
        }
        if (parts.isEmpty()) return if (ordinal > 0) "字幕 $ordinal" else "未命名"
        return parts.joinToString(" · ")
    }

    /**
     * 一批字幕：重名的追加序号（`中文 1`、`中文 2`）。
     *
     * 奥德赛 4 条 PGS 都叫「中文」时，靠这个区分。
     */
    fun subtitleLabels(tracks: List<Pair<String?, String?>>): List<String> {
        val labels = tracks.mapIndexed { index, (language, title) ->
            subtitleLabel(language, title, ordinal = index + 1)
        }.toMutableList()

        val counts = labels.groupingBy { it }.eachCount()
        val seen = mutableMapOf<String, Int>()
        for (index in labels.indices) {
            val label = labels[index]
            if ((counts[label] ?: 0) > 1) {
                val n = (seen[label] ?: 0) + 1
                seen[label] = n
                labels[index] = "$label $n"
            }
        }
        return labels
    }

    /**
     * 音轨菜单里的名字：`标题 · 语言` 取能看懂的，别把语言码露出来。
     *
     * 顺序照桌面版，但补两条真机上暴露的问题：
     * 1. 中文轨优先用标题（`国语音轨` / `粤语音轨` 比「中文」更能区分）；
     * 2. 未知语言码（飞牛的 `zz-unknown`）不能原样显示，退到标题 / 编码。
     */
    fun audioName(language: String?, title: String?, codec: String? = null): String {
        val text = title?.trim().orEmpty()
        if (isChinese(language, text)) {
            return if (hasCjk(text)) text else "中文"
        }

        // 语言码先归一化（`eng` → 英语、`zz-unknown` → null）。
        val lang = languageName(language)
        if (lang != null) return lang
        if (text.isNotEmpty()) return text

        val c = codec?.trim().orEmpty()
        return c.ifEmpty { "默认" }
    }

    /**
     * 一批音轨：同名轨追加序号（`国语音轨 1`、`国语音轨 2`）。
     *
     * 华语片常见两条都是「国语音轨」，或者两条都是「中文」（语言码相同、
     * 标题被服务器省了），不补序号在面板里就是两行一样的字。
     */
    fun audioLabels(tracks: List<Triple<String?, String?, String?>>): List<String> {
        val labels = tracks.map { (language, title, codec) ->
            audioName(language, title, codec)
        }.toMutableList()

        val counts = labels.groupingBy { it }.eachCount()
        val seen = mutableMapOf<String, Int>()
        for (index in labels.indices) {
            val label = labels[index]
            if ((counts[label] ?: 0) > 1) {
                val n = (seen[label] ?: 0) + 1
                seen[label] = n
                labels[index] = "$label $n"
            }
        }
        return labels
    }

    /**
     * 声道数 → 习惯叫法（`6` → `5.1`、`2` → `2.0`、`8` → `7.1`）。
     *
     * 音轨选项第二行说明用：播放页的两条映射路径
     * （[com.dvplayer.ui.phone.player.PlayerUiModelFactory] 与播放会话的内核轨
     * 补全）共用这里，格式才不会一边 `5.1` 一边 `6ch`。null / 0 = 源没给。
     */
    fun channelsLabel(channels: Int?): String? = when (channels) {
        null, 0 -> null
        1 -> "1.0"
        2 -> "2.0"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${channels}ch"
    }

    /**
     * 音轨第二行说明里的编码来源：**服务器轨道表的 codec 优先，
     * 服务器表缺失时才退回内核轨的 codec**。
     *
     * 对齐桌面端：服务器表的音轨显示（详情页音轨卡 / 选轨菜单、播放器「媒体信息」
     * 面板，mac 与 Windows 同口径）一律用服务器 codec（规整名如 `DTS-HD MA`）；
     * 内核的 ffmpeg 名（`dts`）只出现在桌面端内核轨菜单，而桌面端没有「起播前」
     * 阶段。Android 播放页只有一份轨道列表：起播前工厂路径只有服务器表 / 探测流，
     * 起播后内核轨路径两边都有——若内核名优先，同一条音轨的 detail 会在起播前后
     * 翻掉（`DTS-HD MA` → `dts`）。统一服务器表优先，两条路径才一致。
     */
    fun audioCodec(serverCodec: String?, kernelCodec: String?): String? =
        serverCodec?.ifBlank { null } ?: kernelCodec?.ifBlank { null }

    /**
     * 音轨选项的第二行说明：编码 · profile · 声道 · 声道布局 · [外挂]。
     *
     * 播放页两条映射路径（[com.dvplayer.ui.phone.player.PlayerUiModelFactory] 工厂
     * 与播放会话的内核轨补全）共用这里，编码来源 / 格式才不会一边一个样。编码来源
     * 优先级见 [audioCodec]（服务器表优先、内核兜底）。
     *
     * [external] 外挂标记：工厂路径不传（不渲染音轨外挂标记——桌面端服务器表选轨
     * 菜单同样不显示），内核轨路径按轨 / 表如实传。字段缺哪个跳哪个；一个都没有就
     * 返回空串，面板据此不画第二行（不留空行，也不写「未提供」占位）。轨名里已经
     * 有语言 / 标题，detail 不再重复语言（与桌面端口径一致）。
     */
    fun audioDetail(
        serverCodec: String?,
        kernelCodec: String? = null,
        profile: String? = null,
        channels: Int? = null,
        layout: String? = null,
        external: Boolean = false,
    ): String = listOfNotNull(
        audioCodec(serverCodec, kernelCodec),
        profile?.ifBlank { null },
        channelsLabel(channels),
        layout?.ifBlank { null },
        if (external) "外挂" else null,
    ).distinct().joinToString(" · ")

    /**
     * 默认字幕：手动选过听手动，否则简体 → 繁体 → 任意中文 → 服务器默认 → 关闭。
     *
     * 和桌面版 `TrackPrefs.resolveSubtitle` 一致。返回 -1 表示关闭。
     */
    fun resolveSubtitle(saved: Int, subtitles: List<SubtitleInfo>): Int {
        // 用户明确选过（含「关闭」）就听他的。
        if (saved != -1) return saved
        if (subtitles.isEmpty()) return -1

        var simplified = -1
        var traditional = -1
        var chinese = -1
        var byDefault = -1

        subtitles.forEachIndexed { index, item ->
            if (byDefault < 0 && item.isDefault) byDefault = index
            if (chinese < 0 && isChinese(item.language, item.title)) chinese = index
            if (simplified < 0 && isSimplified(item.language, item.title)) simplified = index
            if (traditional < 0 && isTraditional(item.language, item.title)) traditional = index
        }

        return when {
            simplified >= 0 -> simplified
            traditional >= 0 -> traditional
            chinese >= 0 -> chinese
            byDefault >= 0 -> byDefault
            else -> -1
        }
    }
}
