package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.DanmakuConvert
import com.dvplayer.core.DanmakuSettings
import com.dvplayer.core.DanmakuSource
import com.dvplayer.design.DvTheme
import com.dvplayer.design.DvType
import com.dvplayer.ui.phone.danmaku.DanmakuPrefs
import com.dvplayer.ui.phone.danmaku.DanmakuService
import com.dvplayer.ui.phone.player.DanmakuSettingsEditor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页「弹幕」：拆成四张卡——启用弹幕 / 显示参数 / 加载行为 / 转换与来源，
 * 卡间 12dp；卡内行挂设置页新基线（12dp 内衬、行高 ≥48dp、标签 15sp medium、
 * 次级 13sp muted、分割线对齐文本、可点行按压反馈）。
 *
 * 和播放页的弹幕面板共用 [DanmakuSettingsEditor] 与同一份 [DanmakuPrefs]；
 * 这里改任何一项，正在播放的那一集也只重排、不重新联网（源 / 简繁除外）。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DanmakuSettingsSection(prefs: DanmakuPrefs) {
    val p = DvTheme.palette
    val settings = prefs.settings
    val scope = rememberCoroutineScope()
    var addingSource by remember { mutableStateOf(false) }
    var sourceName by remember { mutableStateOf("") }
    var sourceUrl by remember { mutableStateOf("") }
    var sourceError by remember { mutableStateOf<String?>(null) }
    var keyword by remember { mutableStateOf("") }
    /** 检测结果按地址存：Key 是地址，值是给用户看的文字。 */
    var checks by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var checking by remember { mutableStateOf<Set<String>>(emptySet()) }

    fun update(next: DanmakuSettings) = prefs.update(next)

    fun check(url: String) {
        if (url in checking) return
        checking = checking + url
        scope.launch {
            val result = withContext(Dispatchers.IO) { DanmakuService(url).ping(url) }
            val text = result.fold(
                onSuccess = { "连通（HTTP $it）" },
                onFailure = { it.message ?: "连接失败" },
            )
            checks = checks + (url to text)
            checking = checking - url
        }
    }

    Column(Modifier.fillMaxWidth()) {
        // ---- 卡 1：启用弹幕（标题 + 描述 + 开关）----
        CardBox {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 12.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "启用弹幕",
                        color = p.text,
                        style = DvType.Body,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "总开关；关闭后播放器不显示弹幕按钮，也不会加载弹幕",
                        color = p.muted,
                        fontSize = 13.sp,
                    )
                }
                DvToggle(settings.enabled) { update(settings.copy(enabled = it)) }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- 卡 2：显示参数（DanmakuSettingsEditor 整段）----
        CardBox {
            Column(Modifier.padding(vertical = 12.dp)) {
                GroupTitle("显示参数")
                Spacer(Modifier.height(8.dp))
                Column(Modifier.padding(horizontal = 12.dp)) {
                    DanmakuSettingsEditor(
                        settings = settings,
                        onChange = { update(it) },
                        // 按钮文案是「恢复显示默认」：只重置显示项，和播放器面板一致；
                        // 全量重置由「转换与来源」卡底部的「恢复默认」按钮（prefs.reset()）负责。
                        onResetAll = { update(settings.resetDisplay()) },
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- 卡 3：加载行为（开关组 + 搜索记录）----
        CardBox {
            Column(Modifier.padding(vertical = 12.dp)) {
                GroupTitle("加载行为")
                Spacer(Modifier.height(4.dp))
                SwitchLine("匹配时带年份", settings.matchYear) { update(settings.copy(matchYear = it)) }
                SettingDivider(indent = 12.dp)
                SwitchLine("短视频（< 10 分钟）不自动加载", settings.skipShortVideos) {
                    update(settings.copy(skipShortVideos = it))
                }
                SettingDivider(indent = 12.dp)
                SwitchLine("固定弹幕转浮动", settings.fixedToScroll) {
                    update(settings.copy(fixedToScroll = it))
                }
                SettingDivider(indent = 12.dp)
                SwitchLine("保存搜索记录", settings.saveHistory) {
                    update(settings.copy(saveHistory = it))
                }
                SettingDivider(indent = 12.dp)
                // 画中画只有 Android 显示弹幕：桌面端是独立小窗，没有这一项。
                SwitchLine("画中画里也显示弹幕", settings.pipDanmaku) {
                    update(settings.copy(pipDanmaku = it))
                }

                Spacer(Modifier.height(8.dp))
                Column(Modifier.padding(horizontal = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "搜索记录",
                            color = p.text,
                            style = DvType.Body,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.weight(1f))
                        if (settings.searchHistory.isNotEmpty()) {
                            Text(
                                "清除",
                                color = p.accentInk,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .settingsClickable { update(settings.copy(searchHistory = emptyList())) }
                                    .minimumInteractiveComponentSize()
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                    if (settings.searchHistory.isEmpty()) {
                        Text(
                            "还没有搜索记录；播放页「弹幕 → 搜索」里搜过的片会记在这里。",
                            color = p.muted,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    } else {
                        settings.searchHistory.forEach { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = entry.title + listOfNotNull(
                                        entry.year?.let { " · $it" },
                                        entry.episode?.let { "第 $it 集" },
                                    ).joinToString(""),
                                    color = p.muted,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    "×",
                                    color = p.muted,
                                    fontSize = DvType.Caption.fontSize,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .settingsClickable {
                                            update(
                                                settings.copy(
                                                    searchHistory = settings.searchHistory - entry,
                                                ),
                                            )
                                        }
                                        .minimumInteractiveComponentSize()
                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- 卡 4：转换与来源（简繁 + 自定义源 + 关键词 + 恢复默认）----
        CardBox {
            Column(Modifier.padding(vertical = 12.dp)) {
                GroupTitle("转换与来源")
                Spacer(Modifier.height(8.dp))
                Column(Modifier.padding(horizontal = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "简繁转换",
                            color = p.text,
                            style = DvType.Body,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.weight(1f))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DanmakuConvert.entries.forEach { convert ->
                                SettingsChip(
                                    label = convert.label,
                                    selected = settings.convert == convert,
                                    onClick = { update(settings.copy(convert = convert)) },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "自定义弹幕 API",
                                color = p.text,
                                style = DvType.Body,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                "填弹弹play 兼容地址；内置源始终保留。",
                                color = p.muted,
                                fontSize = 13.sp,
                            )
                        }
                        Text(
                            if (addingSource) "收起" else "添加",
                            color = p.accentInk,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .settingsClickable {
                                    addingSource = !addingSource
                                    sourceError = null
                                }
                                .minimumInteractiveComponentSize()
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                        )
                    }

                    if (addingSource) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            InlineField(
                                value = sourceName,
                                placeholder = "名称",
                                onValueChange = { sourceName = it.take(40) },
                                modifier = Modifier.width(78.dp),
                            )
                            InlineField(
                                value = sourceUrl,
                                placeholder = "https://…",
                                onValueChange = { sourceUrl = it.take(200) },
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "添加",
                                color = p.accentInk,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .settingsClickable {
                                        val source = DanmakuSource(sourceName, sourceUrl).normalized()
                                        when {
                                            source == null -> sourceError = "名称不能为空，地址要以 http(s):// 开头"
                                            // 判满提示：normalized() 会把超出的源静默截掉，
                                            // 先在这里挡住并说明（与另两端同一口径）。
                                            settings.customSources.size >= DanmakuSettings.MAX_SOURCES ->
                                                sourceError = "最多添加 ${DanmakuSettings.MAX_SOURCES} 个自定义源"
                                            settings.customSources.any { it.url == source.url } ->
                                                sourceError = "这个地址已经加过了"
                                            else -> {
                                                update(
                                                    settings.copy(
                                                        customSources = settings.customSources + source,
                                                    ),
                                                )
                                                sourceName = ""
                                                sourceUrl = ""
                                                addingSource = false
                                                sourceError = null
                                            }
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        sourceError?.let {
                            Text(it, color = p.muted, fontSize = 13.sp)
                        }
                    }

                    settings.customSources.forEach { source ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    source.name,
                                    color = if (source.enabled) p.text else p.muted,
                                    fontSize = DvType.Caption.fontSize,
                                )
                                Text(
                                    source.url,
                                    color = p.muted,
                                    fontSize = 13.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val status = checks[source.url]
                                if (status != null) {
                                    Text(status, color = p.muted, fontSize = 13.sp)
                                } else if (source.url in checking) {
                                    Text("检测中…", color = p.muted, fontSize = 13.sp)
                                }
                            }
                            Text(
                                if (source.url in checking) "…" else "检测",
                                color = p.accentInk,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .settingsClickable { check(source.url) }
                                    .minimumInteractiveComponentSize()
                                    .padding(horizontal = 7.dp, vertical = 3.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Box(Modifier.width(34.dp)) {
                                DvToggle(source.enabled) { on ->
                                    update(
                                        settings.copy(
                                            customSources = settings.customSources.map {
                                                if (it.url == source.url) it.copy(enabled = on) else it
                                            },
                                        ),
                                    )
                                }
                            }
                            Text(
                                "×",
                                color = p.muted,
                                fontSize = DvType.Caption.fontSize,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .settingsClickable {
                                        update(
                                            settings.copy(
                                                customSources = settings.customSources
                                                    .filterNot { it.url == source.url },
                                            ),
                                        )
                                    }
                                    .minimumInteractiveComponentSize()
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "关键词屏蔽",
                            color = p.text,
                            style = DvType.Body,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            "${settings.blockKeywords.size}/${DanmakuSettings.MAX_KEYWORDS}",
                            color = p.muted,
                            fontSize = 13.sp,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        InlineField(
                            value = keyword,
                            placeholder = "输入要屏蔽的词",
                            onValueChange = { keyword = it.take(DanmakuSettings.MAX_KEYWORD_LENGTH) },
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "添加",
                            color = p.accentInk,
                            fontSize = 13.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .settingsClickable {
                                    update(settings.addingKeyword(keyword))
                                    keyword = ""
                                }
                                .minimumInteractiveComponentSize()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    if (settings.blockKeywords.isNotEmpty()) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            settings.blockKeywords.forEach { word ->
                                // 保小胶囊视觉：触控扩在最外、底色/圆角/内衬放内层
                                // （SettingsChip 同构）——触控 ≥48dp、视觉 ~29-36dp。
                                Row(
                                    modifier = Modifier
                                        .settingsClickable {
                                            update(settings.copy(blockKeywords = settings.blockKeywords - word))
                                        }
                                        .minimumInteractiveComponentSize(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(p.surfaceAlt)
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(word, color = p.muted, fontSize = 13.sp)
                                        Spacer(Modifier.width(4.dp))
                                        Text("×", color = p.muted, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "恢复默认",
                            color = p.accentInk,
                            fontSize = DvType.Caption.fontSize,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .settingsClickable { prefs.reset() }
                                .minimumInteractiveComponentSize()
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

// 分组标题用共享的 [GroupTitle]（SettingsScreen.kt），三页统一。

@Composable
private fun SwitchLine(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val p = DvTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = p.text, style = DvType.Body, fontWeight = FontWeight.Medium)
        Spacer(Modifier.weight(1f))
        DvToggle(checked, onChange)
    }
}

@Composable
private fun InlineField(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val p = DvTheme.palette
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(p.surfaceAlt)
            .border(0.5.dp, p.divider, RoundedCornerShape(6.dp))
            // minimumInteractiveComponentSize 是布局扩展：视觉盒（底色/描边）随之
            // 扩到 ≥48dp、内容居中——与同步页输入框同高，评审定夺接受。
            .minimumInteractiveComponentSize()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(placeholder, color = p.muted, fontSize = 13.sp)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(
                color = p.text,
                fontSize = 13.sp,
            ),
            cursorBrush = SolidColor(p.accentInk),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}