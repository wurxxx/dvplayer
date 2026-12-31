package com.dvplayer.ui.tv

import android.content.Context
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dvplayer.core.CatalogLibrary
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.data.DvRepository
import com.dvplayer.data.libraryFallbackArts
import com.dvplayer.data.runCatchingNoCancellation
import com.dvplayer.design.DvGlyph
import com.dvplayer.design.DvRadius
import com.dvplayer.design.DvTheme
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.text.BreakIterator

// ------------------------------------------------------------------ 本机显示偏好

/** 别名 / 库名的字素簇上限（与手机侧 HomeLibraryConfig.MAX_ALIAS 同口径）。 */
private const val TvLibraryAliasMax = 24

/** 网盘库（catalog 管线，Long id）的统一偏好键：加前缀与服务器库（字符串 id）区分。 */
internal fun tvCatalogLibraryKey(id: Long): String = "catalog:$id"

/** 服务器库（hub 管线，[MediaLibrary.id] 本身是字符串）的统一偏好键。 */
internal fun tvHubLibraryKey(id: String): String = "hub:$id"

/** 单个库在首页上的本机显示配置：[alias] 空 = 用服务器原名；[hidden] 只影响首页封面卡行。 */
data class TvLibraryHomeEntry(
    /** 统一键（[tvCatalogLibraryKey] / [tvHubLibraryKey]），两条管线共用一份配置。 */
    val id: String,
    val alias: String = "",
    val hidden: Boolean = false,
)

/** 解析后的库卡条目：显示名已套别名，[hidden] 表示是否从首页封面卡行隐藏。 */
data class TvLibraryHomeItem(
    val lib: CatalogLibrary,
    /** 显示名（别名优先，空 = 服务器原名）。 */
    val title: String,
    /** 当前本机别名（空 = 未改过名）；改名弹层的初始草稿用。 */
    val alias: String,
    val hidden: Boolean,
)

/**
 * 媒体库行 · 服务器库条目（hub 管线：飞牛 / Emby / Plex 等媒体服务器源的
 * [com.dvplayer.core.MediaLibrary]，如飞牛 `GET /mediadb/list` 的返回）。
 *
 * 与网盘自建库（[TvLibraryHomeItem]，catalog 管线）并列：内容页走 hub 条目
 * 管线（[TvHubLibrary]），不是 catalog 宫格页。本机显示偏好
 * （[TvHomeLibraryPrefs]：顺序 / 别名 / 隐藏）两条管线同口径覆盖，
 * [title] 已套别名、[hidden] 表示是否从首页封面卡行隐藏。
 */
data class TvHubLibraryItem(
    val lib: MediaLibrary,
    /** 显示名（别名优先，空 = 服务器原名）。 */
    val title: String,
    /** 当前本机别名（空 = 未改过名）；改名弹层的初始草稿用。 */
    val alias: String,
    val hidden: Boolean,
)

/**
 * 首页封面卡行与管理弹层共用的合并库条目：两条管线各一种，按偏好条目
 * 顺序排成一份列表（[TvHomeLibraryPrefs.resolveMerged]）。卡面渲染与内容页
 * 路由按管线分流（服务器库走 [TvHubLibrary]、网盘库走 [TvCloudLibrary]）。
 */
sealed interface TvHomeLibraryCard {
    /** 统一偏好键（[tvCatalogLibraryKey] / [tvHubLibraryKey]）。 */
    val key: String

    /** 显示名（别名优先，空 = 服务器原名）。 */
    val title: String

    /** 当前本机别名（空 = 未改过名）；改名弹层的初始草稿用。 */
    val alias: String

    val hidden: Boolean

    /** 管理弹层副标题行：网盘库「N 个视频 · 模式」；服务器库无扫描统计，空串不渲染。 */
    val meta: String

    /** 网盘自建库（catalog 管线）。 */
    data class Catalog(val item: TvLibraryHomeItem) : TvHomeLibraryCard {
        override val key: String get() = tvCatalogLibraryKey(item.lib.id)
        override val title: String get() = item.title
        override val alias: String get() = item.alias
        override val hidden: Boolean get() = item.hidden
        override val meta: String
            get() = "${item.lib.count} 个视频 · ${libraryModeLabel(item.lib.mode)}"
    }

    /** 服务器库（hub 管线）。 */
    data class Hub(val item: TvHubLibraryItem) : TvHomeLibraryCard {
        override val key: String get() = tvHubLibraryKey(item.lib.id)
        override val title: String get() = item.title
        override val alias: String get() = item.alias
        override val hidden: Boolean get() = item.hidden
        override val meta: String get() = ""
    }
}

/**
 * TV 首页媒体库显示偏好（顺序 / 别名 / 可见性），与手机侧 HomeLibraryPrefs 同口径：
 * 按统一库键存本机 JSON，只改本机显示、不动服务器；两条管线共用一份配置——
 * 网盘库（catalog，键 [tvCatalogLibraryKey]）与服务器库（hub，键 [tvHubLibraryKey]）
 * 排进同一份顺序列表，新出现的库追加到末尾并默认显示，已不存在的键忽略。
 *
 * [revision] 是 Compose 状态：写完 +1，首页封面卡行与管理弹层据此重渲染。
 */
class TvHomeLibraryPrefs(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var revision by mutableIntStateOf(0)
        private set

    fun entries(): List<TvLibraryHomeEntry> = decode(entriesRaw())

    /** 服务器库列表（catalog 管线）套上本机配置：配置顺序 + 别名显示名 + 隐藏标记。 */
    fun resolve(libs: List<CatalogLibrary>): List<TvLibraryHomeItem> {
        val byKey = libs.associateBy { tvCatalogLibraryKey(it.id) }
        return normalize(byKey.keys.toList(), entries()).mapNotNull { entry ->
            val lib = byKey[entry.id] ?: return@mapNotNull null
            TvLibraryHomeItem(
                lib = lib,
                title = entry.alias.ifBlank { lib.name },
                alias = entry.alias,
                hidden = entry.hidden,
            )
        }
    }

    /**
     * 两条管线合并解析（首页封面卡行与管理弹层共用）：网盘库 + 服务器库
     * 按偏好条目顺序排成一份列表，别名 / 隐藏同口径套上。无配置时的基础序
     * 与封面卡行既有观感一致：服务器库在前、网盘库在后。
     */
    fun resolveMerged(
        catalog: List<CatalogLibrary>,
        hub: List<MediaLibrary>,
    ): List<TvHomeLibraryCard> {
        val catalogByKey = catalog.associateBy { tvCatalogLibraryKey(it.id) }
        val hubByKey = hub.associateBy { tvHubLibraryKey(it.id) }
        val keys = hubByKey.keys.toList() + catalogByKey.keys.toList()
        return normalize(keys, entries()).mapNotNull { entry ->
            val alias = entry.alias.trim().truncateToGraphemes(TvLibraryAliasMax)
            hubByKey[entry.id]?.let {
                TvHomeLibraryCard.Hub(
                    TvHubLibraryItem(it, alias.ifBlank { it.title }, alias, entry.hidden),
                )
            } ?: catalogByKey[entry.id]?.let {
                TvHomeLibraryCard.Catalog(
                    TvLibraryHomeItem(it, alias.ifBlank { it.name }, alias, entry.hidden),
                )
            }
        }
    }

    /** 把 [fromKey] 挪到 [toKey] 的位置（排序）；[keys] 是当前全部库键（合并序）。 */
    fun move(keys: List<String>, fromKey: String, toKey: String) {
        update(keys) { list ->
            val from = list.indexOfFirst { it.id == fromKey }
            val to = list.indexOfFirst { it.id == toKey }
            if (from < 0 || to < 0 || from == to) null
            else {
                val item = list.removeAt(from)
                list.add(to.coerceIn(0, list.size), item)
                list.toList()
            }
        }
    }

    fun setHidden(keys: List<String>, key: String, hidden: Boolean) {
        update(keys) { list ->
            val index = list.indexOfFirst { it.id == key }
            if (index < 0 || list[index].hidden == hidden) null
            else {
                list[index] = list[index].copy(hidden = hidden)
                list.toList()
            }
        }
    }

    /** 空字符串 = 恢复服务器原名。 */
    fun rename(keys: List<String>, key: String, alias: String) {
        update(keys) { list ->
            val trimmed = alias.trim().truncateToGraphemes(TvLibraryAliasMax)
            val index = list.indexOfFirst { it.id == key }
            if (index < 0 || list[index].alias == trimmed) null
            else {
                list[index] = list[index].copy(alias = trimmed)
                list.toList()
            }
        }
    }

    /** 恢复默认顺序与原名，全部重新显示。 */
    fun reset() {
        if (prefs.contains(KEY)) {
            prefs.edit().remove(KEY).apply()
            revision += 1
        }
    }

    private fun entriesRaw(): String? = prefs.getString(KEY, null)

    private fun update(
        keys: List<String>,
        block: (MutableList<TvLibraryHomeEntry>) -> List<TvLibraryHomeEntry>?,
    ) {
        // 先把新出现的库补进来再改：只存配置里那几条的话，
        // 第一次排序会把没动过的库全挤到后面（手机侧同口径）。
        val draft = normalize(keys, entries()).toMutableList()
        val edited = block(draft) ?: return
        val normalized = normalize(keys, edited)
        prefs.edit().putString(KEY, encode(normalized)).apply()
        revision += 1
    }

    private companion object {
        const val FILE = "dv_tv_home"
        const val KEY = "libraries"
    }
}

private val tvLibraryPrefsJson = Json { ignoreUnknownKeys = true }

@Serializable
private data class TvLibraryEntryJson(
    val id: String,
    val alias: String = "",
    val hidden: Boolean = false,
)

private fun encode(entries: List<TvLibraryHomeEntry>): String =
    tvLibraryPrefsJson.encodeToString(
        ListSerializer(TvLibraryEntryJson.serializer()),
        entries.map { TvLibraryEntryJson(it.id, it.alias, it.hidden) },
    )

private fun decode(raw: String?): List<TvLibraryHomeEntry> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val array = tvLibraryPrefsJson.parseToJsonElement(raw).jsonArray
        array.mapNotNull(::decodeEntry)
    }.getOrDefault(emptyList())
}

/**
 * 单条解码：id 收字符串统一键；历史版本的纯数字 id 是 catalog 库
 * （那时偏好只覆盖网盘库），按 [tvCatalogLibraryKey] 迁移。单条坏了
 * 返回 null，调用方只丢那一条、不连坐整份。
 */
private fun decodeEntry(element: JsonElement): TvLibraryHomeEntry? =
    runCatching {
        val json = element.jsonObject
        val idPrimitive = json["id"]?.jsonPrimitive ?: return null
        val id = if (idPrimitive.isString) {
            idPrimitive.content.trim()
        } else {
            tvCatalogLibraryKey(idPrimitive.content.toLong())
        }
        if (id.isBlank()) return null
        TvLibraryHomeEntry(
            id = id,
            alias = json["alias"]?.jsonPrimitive?.content.orEmpty(),
            hidden = json["hidden"]?.jsonPrimitive?.boolean ?: false,
        )
    }.getOrNull()

/**
 * 配置套库键列表：配置里有的按配置顺序（已不存在的键忽略、重复的取首条），
 * 新出现、配置里没有的键追加到末尾并默认显示（手机侧 HomeLibraryConfig.normalize 同口径）。
 */
private fun normalize(
    keys: List<String>,
    entries: List<TvLibraryHomeEntry>,
): List<TvLibraryHomeEntry> {
    val known = keys.toHashSet()
    val seen = HashSet<String>()
    val result = ArrayList<TvLibraryHomeEntry>(keys.size)
    entries.forEach { entry ->
        if (entry.id !in known || !seen.add(entry.id)) return@forEach
        result += entry.copy(alias = entry.alias.trim().truncateToGraphemes(TvLibraryAliasMax))
    }
    keys.forEach { key ->
        if (seen.add(key)) result += TvLibraryHomeEntry(key)
    }
    return result
}

/**
 * 按字素簇（grapheme cluster）截断：emoji、组合音标这类多码位字符不会被从中间
 * 切断（手机侧 / macOS / Windows 同口径；`String.take` 数 UTF-16 码元会在代理对中间下刀）。
 */
internal fun String.truncateToGraphemes(max: Int): String {
    if (isEmpty()) return this
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(this)
    var boundary = iterator.next()
    // BreakIterator 的首个边界依 JDK 实现可能是 0（起点）：0 不算一个字形，跳过再数。
    if (boundary == 0) boundary = iterator.next()
    var count = 0
    var end = length
    while (boundary != BreakIterator.DONE) {
        if (!splitsRegionalIndicatorPair(boundary)) {
            count++
            if (count == max) {
                end = boundary
                break
            }
        }
        boundary = iterator.next()
    }
    return if (count < max) this else substring(0, end)
}

/** [boundary] 是否落在两个区域指示符之间（会把一面旗切成半个）。 */
private fun String.splitsRegionalIndicatorPair(boundary: Int): Boolean {
    if (boundary < 2 || boundary + 2 > length) return false
    if (!isRegionalIndicator(boundary - 2) || !isRegionalIndicator(boundary)) return false
    var q = boundary
    while (q >= 2 && isRegionalIndicator(q - 2)) q -= 2
    return ((boundary - q) / 2) % 2 == 1
}

private fun String.isRegionalIndicator(index: Int): Boolean {
    if (index < 0 || index + 1 >= length) return false
    val high = this[index]
    val low = this[index + 1]
    return Character.isHighSurrogate(high) && Character.isLowSurrogate(low) &&
        Character.toCodePoint(high, low) in 0x1F1E6..0x1F1FF
}

// ------------------------------------------------------------------ 首页封面卡行

/** 封面卡定宽：2:1 拼贴封面 + 下方 meta，TV 10 英尺口径（比手机侧 300dp 略收，一屏多摆几张）。 */
private val TvLibraryCoverWidth = 260.dp

/**
 * 首页「媒体库」封面卡行（行区首行）：标题行 + 管理钮 + 2:1 拼贴封面卡行。
 *
 * 原「媒体库入口单行条」按新 IA 换成这一行：封面卡 OK 直达该库的内容页
 * （路由在宿主 TvRoot），管理钮开排序 / 改名 / 隐藏弹层（[TvLibraryManagerDialog]，
 * 管理入口留首页）。数据是两条管线的合并（Windows LibrariesPage 同款接法），
 * 由 [TvHomeLibraryPrefs.resolveMerged] 排成一份列表（[cards]）：
 * - 服务器库（hub 管线 [com.dvplayer.data.DvRepository.libraryOf]：
 *   飞牛 / Emby / Plex 等源的库，如飞牛 `GET /mediadb/list`）内容页走
 *   [TvHubLibrary]；
 * - 网盘自建库（与网盘工作台同一条
 *   [com.dvplayer.data.CloudCatalogRepository.home] 管线）内容页走
 *   [TvCloudLibrary]。
 * 本机显示偏好（顺序 / 别名 / 隐藏）两条管线同口径：无配置时服务器库在
 * 前、网盘库在后（既有观感），管理弹层改动后按配置序渲染。封面走数据层
 * LibraryCollage 合成器，回退链拼贴 → 海报 → 渐变 + Folder 图标
 * （手机 SourceHomeScreen 库卡同款口径）。空态只在两条管线都真空时显示。
 *
 * 焦点纪律：封面卡与管理钮都可聚焦；跨行 UP/DOWN 交给默认焦点搜索
 * （与原入口单行条一致，不像 feed 行那样显式接管键）。例外一处兜底：
 * 管理钮在标题行右端、与封面卡常无水平重叠，默认搜索在单卡 / 左端卡时
 * 够不到它——封面卡 UP 显式送焦管理钮、管理钮 DOWN 送回第一张卡，
 * 保证管理入口恒可达。LazyRow contentPadding 给焦点放大留溢出位，
 * 边缘卡焦点环不被视口裁切。
 */
@Composable
fun TvLibraryHomeRow(
    /** 合并库条目（偏好解析后的两条管线合并序）：卡面渲染与路由按管线分流。 */
    cards: List<TvHomeLibraryCard>,
    loading: Boolean,
    error: String?,
    onOpenLibrary: (TvLibraryHomeItem) -> Unit,
    onManage: () -> Unit,
    /** 服务器库卡 OK：进该库内容页（[TvHubLibrary]，路由在宿主 TvRoot）。 */
    onOpenHubLibrary: (TvHubLibraryItem) -> Unit = {},
    /** 库卡 / 管理钮拿到焦点时回报其请求器：首页记住最后焦点，返回时按它还原。 */
    onCardFocused: ((FocusRequester) -> Unit)? = null,
) {
    val palette = DvTheme.palette
    val repo = LocalDvRepo.current
    val visible = cards.filterNot { it.hidden }
    val hiddenCount = cards.size - visible.size
    // 拼贴封面缓存：行组合期间持有，重拉 / 进出宫格页不重复合成。
    // 两条管线分开存：网盘库按 Long id、服务器库按字符串 id。
    val covers = remember { mutableStateMapOf<Long, Bitmap?>() }
    val hubCovers = remember { mutableStateMapOf<String, Bitmap?>() }
    // 封面卡 UP / 管理钮 DOWN 的显式落点（见 doc 的焦点兜底说明）。
    val manageFocus = remember { FocusRequester() }
    val cardFocus = remember { HashMap<String, FocusRequester>() }
    // 管理钮 DOWN 的第一张卡（与卡行顺序一致）。
    val firstCardFocus: () -> FocusRequester? = {
        visible.firstOrNull()?.let { cardFocus[it.key] }
    }

    Column(Modifier.fillMaxWidth()) {
        // 标题行：「媒体库」+ 可见库数 + 管理钮（管理入口恒在首页封面卡区）。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("媒体库", color = palette.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            if (visible.isNotEmpty()) {
                Spacer(Modifier.width(8.dp))
                Text("${visible.size} 个库", color = palette.faint, fontSize = 12.sp)
            }
            Spacer(Modifier.weight(1f))
            TvHomeLibraryManageButton(
                onClick = onManage,
                focusRequester = manageFocus,
                onDescend = { runCatching { firstCardFocus()?.requestFocus() } },
                onFocused = { onCardFocused?.invoke(manageFocus) },
            )
        }
        Spacer(Modifier.height(2.dp))
        // 空态 / 失败 / 全隐藏判定都看「整行是否真空」：服务器库在就不算空
        // （接口真返回空才显示空态引导，网盘管线空不代表整行空）。
        val rowEmpty = visible.isEmpty()
        when {
            error != null && rowEmpty -> Text(
                "媒体库读取失败",
                color = palette.faint,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            rowEmpty && hiddenCount > 0 ->
                TvLibraryHiddenHint(hiddenCount, onManage)
            rowEmpty -> Column(Modifier.padding(vertical = 8.dp)) {
                // 空态引导口径沿用原媒体库列表页（不留空白行区）。
                Text("还没有媒体库。", color = palette.text, fontSize = 14.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "可在设置页的网盘工作台浏览网盘文件，并新建媒体库。",
                    color = palette.faint,
                    fontSize = 12.sp,
                )
            }
            else -> LazyRow(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
            ) {
                // 合并序渲染（偏好条目序；无配置时服务器库在前、网盘库在后）。
                items(visible, key = { it.key }) { card ->
                    when (card) {
                        is TvHomeLibraryCard.Hub -> {
                            val item = card.item
                            val fr = cardFocus.getOrPut(card.key) { FocusRequester() }
                            TvHubLibraryCoverCard(
                                repo = repo,
                                item = item,
                                cover = hubCovers[item.lib.id],
                                onCover = { hubCovers[item.lib.id] = it },
                                focusRequester = fr,
                                onAscend = { runCatching { manageFocus.requestFocus() } },
                                onClick = { onOpenHubLibrary(item) },
                                onFocused = { onCardFocused?.invoke(fr) },
                            )
                        }
                        is TvHomeLibraryCard.Catalog -> {
                            val item = card.item
                            val fr = cardFocus.getOrPut(card.key) { FocusRequester() }
                            TvLibraryCoverCard(
                                repo = repo,
                                item = item,
                                cover = covers[item.lib.id],
                                onCover = { covers[item.lib.id] = it },
                                focusRequester = fr,
                                onAscend = { runCatching { manageFocus.requestFocus() } },
                                onClick = { onOpenLibrary(item) },
                                onFocused = { onCardFocused?.invoke(fr) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 封面卡行标题行的「管理」钮：Sort 图标 + 玻璃胶囊 + 焦点环 2dp 主色
 * （首页按钮全局口径）。DOWN 键显式落第一张封面卡（与封面卡 UP 成对，
 * 见 [TvLibraryHomeRow] 的焦点兜底说明）。
 */
@Composable
private fun TvHomeLibraryManageButton(
    onClick: () -> Unit,
    focusRequester: FocusRequester,
    onDescend: () -> Unit,
    onFocused: () -> Unit = {},
) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(999.dp)
    Row(
        Modifier
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.action == android.view.KeyEvent.ACTION_DOWN &&
                    key.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN
                ) {
                    onDescend()
                    true
                } else {
                    false
                }
            }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .background(if (focused) palette.glassPill else palette.glass, shape)
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(DvGlyph.Sort, tint = if (focused) palette.text else palette.muted, sizeDp = 13)
        Spacer(Modifier.width(6.dp))
        Text("管理", color = if (focused) palette.text else palette.muted, fontSize = 13.sp)
    }
}

/** 全部被隐藏时的占位卡：「N 个媒体库不在首页显示」，点开管理（手机 AllLibrariesHidden 同口径）。 */
@Composable
private fun TvLibraryHiddenHint(hidden: Int, onManage: () -> Unit) {
    val palette = DvTheme.palette
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .tvFocusScale(focused)
            .onFocusChanged { focused = it.isFocused }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onManage)
            .background(palette.glass, shape)
            .border(1.dp, Color.White.copy(alpha = 0.06f), shape)
            .tvFocusRing(focused, shape)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DvGlyph(DvGlyph.Folder, tint = palette.muted, sizeDp = 16)
        Spacer(Modifier.width(10.dp))
        Text("$hidden 个媒体库不在首页显示", color = palette.muted, fontSize = 14.sp)
        Spacer(Modifier.weight(1f))
        Text("去管理", color = palette.accentInk, fontSize = 13.sp)
    }
}


/**
 * 媒体库拼贴封面卡：整卡可聚焦可点击，2:1 拼贴封面 + 下方 meta 行。
 *
 * 封面三档回退链（桌面端 LibraryCard / 手机 SourceHomeScreen 库卡同款）：
 * 1. 拼贴封面——数据层 [com.dvplayer.data.LibraryCollage] 按库内海报合成
 *    （库名 / 别名烙进封面）；
 * 2. 三格回退——[libraryFallbackArts] 海报不足用 backdrop 补位；
 * 3. 渐变色块 + 文件夹图标——两档都没有素材时。
 * 拼贴生成后封面自带库名，下方标题隐藏但保留高度（卡片高度不跳）；
 * 「N 个视频 · 模式」meta 行恒在。焦点环画在封面上（2dp 主色）+ 聚焦放大走
 * tvFocusScale 惯例；标题并入可点击节点的合并语义（DPAD OK 与指针点击同一落点）。
 */
@Composable
private fun TvLibraryCoverCard(
    repo: DvRepository,
    item: TvLibraryHomeItem,
    cover: Bitmap?,
    onCover: (Bitmap?) -> Unit,
    focusRequester: FocusRequester,
    onAscend: () -> Unit,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
) {
    val palette = DvTheme.palette
    val lib = item.lib
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DvRadius.Poster)

    // 拼贴素材：海报优先（artworks.poster → posters），backdrop 只作补位；
    // 与手机侧网盘首页库卡同一取数口径。
    val sourceId = lib.roots.firstOrNull()?.source.orEmpty()
    val posters = remember(lib.artworks, lib.posters) {
        lib.artworks.mapNotNull { it.poster?.takeIf(String::isNotBlank) }.distinct()
            .ifEmpty { lib.posters.filter(String::isNotBlank).distinct() }
    }
    val backdrops = remember(lib.artworks) {
        lib.artworks.mapNotNull { it.backdrop?.takeIf(String::isNotBlank) }.distinct()
    }
    val fallbackArts = remember(posters, backdrops) {
        libraryFallbackArts(posters, backdrops)
    }
    // 拼贴封面合成：素材路径直接进仓库位图缓存；源被删（素材路径解析不到）
    // 或拼贴开关关掉时 key 为空，自然落回退链。别名进合成链路（手机侧同口径）：
    // 烙进封面的库名与显示名一致。结果写回行级缓存，重拉时不重复合成。
    LaunchedEffect(repo.catalogRevision, lib.id, sourceId, posters, backdrops, item.title) {
        if (sourceId.isBlank()) {
            onCover(null)
            return@LaunchedEffect
        }
        val media = MediaLibrary(
            id = "catalog:${lib.id}",
            title = lib.name,
            sourceId = sourceId,
            category = "cloud",
        )
        val key = repo.libraryCoverKey(
            library = media,
            posters = posters,
            backdrops = backdrops,
            displayTitle = item.title,
            allowOffline = true,
        )
        onCover(key?.let { repo.libraryCover(it) })
    }

    Column(
        Modifier
            .width(TvLibraryCoverWidth)
            .focusRequester(focusRequester)
            // UP 显式落管理钮（默认焦点搜索在卡与钮无水平重叠时够不到，
            // 见 [TvLibraryHomeRow] 的焦点兜底说明）。
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.action == android.view.KeyEvent.ACTION_DOWN &&
                    key.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                ) {
                    onAscend()
                    true
                } else {
                    false
                }
            }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            // 统一 1.06 档（核算见 [tvFocusScale] doc）：封面卡 260dp 居中放大
            // 每侧溢出 7.8dp，落在 LazyRow 8dp contentPadding 内，焦点环不被
            // 视口裁切。
            .tvFocusScale(focused),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f)
                .clip(shape)
                .tvFocusRing(focused, shape),
        ) {
            val bmp = cover
            when {
                bmp != null -> Image(
                    bmp.asImageBitmap(),
                    null,
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                fallbackArts.isNotEmpty() -> Row(Modifier.fillMaxSize()) {
                    fallbackArts.forEach { art ->
                        TvImage(
                            path = art,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            shape = RoundedCornerShape(0.dp),
                            widthPx = 240,
                        )
                    }
                }
                else -> Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    palette.accent.copy(alpha = 0.20f),
                                    palette.surfaceAlt,
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    DvGlyph(DvGlyph.Folder, tint = palette.faint, sizeDp = 30)
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            item.title,
            color = if (focused) palette.text else palette.subtle,
            fontSize = 15.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // 拼贴封面已把库名烙进图里：生成后隐藏文字标题、保留高度
            // （桌面端 LibraryCard 同口径，卡片高度不随封面到达跳变）。
            modifier = Modifier.alpha(if (cover == null) 1f else 0f),
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "${lib.count} 个视频 · ${libraryModeLabel(lib.mode)}",
            color = palette.faint,
            fontSize = 12.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 封面素材取数页大小：与桌面端同取 12（手机侧 SourceHomeScreen 同口径）。 */
private const val TvHubLibraryCoverArtsPageSize = 12

/** 拼贴 / 回退素材口径同手机侧 posterArtsOf / backdropArtsOf：去空、去重、至多 24 张。 */
private fun List<MediaItem>.artPosters(): List<String> =
    mapNotNull { it.posterPath?.takeIf(String::isNotBlank) }.distinct().take(24)

private fun List<MediaItem>.artBackdrops(): List<String> =
    mapNotNull { it.backdropPath?.takeIf(String::isNotBlank) }.distinct().take(24)

/**
 * 媒体库行 · 服务器库封面卡（hub 管线的库：飞牛 / Emby / Plex 等）：2:1 拼贴
 * 封面 + 下方标题，版式与焦点纪律同网盘库卡 [TvLibraryCoverCard]。
 *
 * 封面回退链同手机侧源首页库卡（SourceHomeScreen.LibraryCard）：拼贴
 * （[DvRepository.libraryCoverKey]，素材取库首页 12 条条目的海报 / 背景，
 * pageSize 与桌面端同取 12）→ 库自带单张海报 [MediaLibrary.posterPath] →
 * 三格补位（海报先、背景补）→ 渐变色块 + 文件夹图标。服务器库没有
 * 「N 个视频 · 模式」meta（那是网盘库的扫描统计），不渲染 meta 行；本机
 * 显示偏好（顺序 / 别名 / 隐藏）与网盘库同口径（[TvHubLibraryItem.title]
 * 已套别名）。拼贴依赖源连接（allowOffline = false），源未连上时
 * key 为空、自然落回退链。
 */
@Composable
private fun TvHubLibraryCoverCard(
    repo: DvRepository,
    item: TvHubLibraryItem,
    cover: Bitmap?,
    onCover: (Bitmap?) -> Unit,
    focusRequester: FocusRequester,
    onAscend: () -> Unit,
    onClick: () -> Unit,
    onFocused: () -> Unit = {},
) {
    val palette = DvTheme.palette
    val lib = item.lib
    var focused by remember { mutableStateOf(false) }
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(DvRadius.Poster)

    // 拼贴 / 回退素材，与手机侧源首页库卡同口径：取库首页 12 条条目
    // （pageSize 与桌面端同取 12）的海报 / 背景；库自带海报只作拼贴缺席时
    // 的单图回退（见渲染链）。取数失败（源未连 / 离线）素材为空、落回退链。
    var arts by remember(lib.id) { mutableStateOf(emptyList<String>() to emptyList<String>()) }
    val fallbackArts = remember(arts) { libraryFallbackArts(arts.first, arts.second) }
    // 拼贴封面合成：结果写回行级缓存，重拉时不重复合成。revision 由
    // libraryCoverKey 内部按源内容修订号带入（源保存 / 删除 / 切线会失效）。
    // item.title（别名）进 key：改名后重新合成、封面库名跟显示名一致。
    LaunchedEffect(repo.catalogRevision, lib.id, item.title) {
        val page = runCatchingNoCancellation {
            repo.items(
                lib.id,
                page = 1,
                pageSize = TvHubLibraryCoverArtsPageSize,
                query = ListQuery(sort = "added", descending = true),
            )
        }.getOrNull()
        val nextArts = page?.let { p ->
            p.items.artPosters() to p.items.artBackdrops()
        } ?: (emptyList<String>() to emptyList<String>())
        arts = nextArts
        val key = repo.libraryCoverKey(
            library = lib,
            posters = nextArts.first,
            backdrops = nextArts.second,
            displayTitle = item.title,
            allowOffline = false,
        )
        onCover(key?.let { repo.libraryCover(it) })
    }

    Column(
        Modifier
            .width(TvLibraryCoverWidth)
            .focusRequester(focusRequester)
            // UP 显式落管理钮（同网盘库卡的焦点兜底，见 [TvLibraryHomeRow]）。
            .onPreviewKeyEvent { event ->
                val key = event.nativeKeyEvent
                if (key.action == android.view.KeyEvent.ACTION_DOWN &&
                    key.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP
                ) {
                    onAscend()
                    true
                } else {
                    false
                }
            }
            .onFocusChanged {
                focused = it.isFocused
                if (it.isFocused) onFocused()
            }
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            // 放大倍率与网盘库卡一致（见 [TvLibraryCoverCard] 的裁切核算）。
            .tvFocusScale(focused),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f)
                .clip(shape)
                .tvFocusRing(focused, shape),
        ) {
            val bmp = cover
            when {
                bmp != null -> Image(
                    bmp.asImageBitmap(),
                    null,
                    Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
                // 库自带单张海报（手机侧 LibraryCard 的 RemoteImage 同位）：
                // 拼贴没生成 / 没启用但库有海报时先用它。
                !lib.posterPath.isNullOrBlank() -> TvImage(
                    path = lib.posterPath,
                    modifier = Modifier.fillMaxSize(),
                    shape = shape,
                    widthPx = 320,
                )
                fallbackArts.isNotEmpty() -> Row(Modifier.fillMaxSize()) {
                    fallbackArts.forEach { art ->
                        TvImage(
                            path = art,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                            shape = RoundedCornerShape(0.dp),
                            widthPx = 240,
                        )
                    }
                }
                else -> Box(
                    Modifier
                        .fillMaxSize()
                        .background(
                            Brush.linearGradient(
                                listOf(
                                    palette.accent.copy(alpha = 0.20f),
                                    palette.surfaceAlt,
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    DvGlyph(DvGlyph.Folder, tint = palette.faint, sizeDp = 30)
                }
            }
        }
        Spacer(Modifier.height(7.dp))
        Text(
            item.title,
            color = if (focused) palette.text else palette.subtle,
            fontSize = 15.sp,
            fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            // 拼贴封面已把库名烙进图里：生成后隐藏文字标题、保留高度
            // （网盘库卡同口径，卡片高度不随封面到达跳变）。
            modifier = Modifier.alpha(if (cover == null) 1f else 0f),
        )
    }
}

// ------------------------------------------------------------------ 管理弹层

/**
 * 媒体库管理弹层（首页封面卡行「管理」打开）：排序 / 改名 / 隐藏。
 *
 * 管理语义与手机侧「我的媒体」管理页一致，TV 遥控器形态：排序用上移 / 下移钮
 * （遥控器没有拖拽），改名走 [TvInputDialog]（屏幕键盘，中文层可拼音候选），
 * 隐藏一键切换、改动即时保存（没有「保存 / 取消」）。被隐藏的库留在底部
 * 「已隐藏」组里，避免隐藏之后连入口都找不到。列表是两条管线的合并
 * （[TvHomeLibraryCard]：服务器库 + 网盘库，偏好序），首页所见即弹层所管。
 * 全部改动只写本机显示偏好（[TvHomeLibraryPrefs]），不动服务器。
 */
@Composable
fun TvLibraryManagerDialog(
    cards: List<TvHomeLibraryCard>,
    onMove: (String, String) -> Unit,
    onRename: (String, String) -> Unit,
    onHide: (String, Boolean) -> Unit,
    onReset: () -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(enabled = true) { onClose() }
    var renameTarget by remember { mutableStateOf<TvHomeLibraryCard?>(null) }
    var resetConfirm by remember { mutableStateOf(false) }
    val visible = cards.filterNot { it.hidden }
    val hidden = cards.filter { it.hidden }
    // 初始焦点：首个可见行的「改名」（全隐藏落首个隐藏行，空列表落「关闭」）。
    val firstActionFocus = remember { FocusRequester() }
    val closeFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching {
            if (cards.isNotEmpty()) firstActionFocus.requestFocus() else closeFocus.requestFocus()
        }
    }

    val renaming = renameTarget
    if (renaming != null) {
        TvInputDialog(
            title = "重命名「${renaming.title}」",
            initial = renaming.alias,
            chinese = true,
            onConfirm = { name ->
                onRename(renaming.key, name)
                renameTarget = null
            },
            onDismiss = { renameTarget = null },
        )
        return
    }
    if (resetConfirm) {
        TvConfirmDialog(
            title = "恢复默认？",
            message = "媒体库的顺序、显示名都会回到服务器原名，隐藏的媒体库也会重新显示。",
            confirmText = "恢复默认",
            onConfirm = {
                onReset()
                resetConfirm = false
            },
            onDismiss = { resetConfirm = false },
        )
        return
    }

    DialogShell {
        Column(
            Modifier
                .widthIn(max = 680.dp)
                .heightIn(max = 520.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text(
                "管理媒体库",
                color = DvTheme.palette.text,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "排序 / 改名 / 隐藏只改本机首页显示，不影响服务器。",
                color = DvTheme.palette.faint,
                fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            if (cards.isEmpty()) {
                Text("还没有媒体库。", color = DvTheme.palette.faint, fontSize = 13.sp)
            } else {
                visible.forEachIndexed { index, card ->
                    TvLibraryManagerRow(
                        card = card,
                        initialFocus = index == 0,
                        initialFocusRequester = firstActionFocus,
                        onMoveUp = if (index > 0) {
                            { onMove(card.key, visible[index - 1].key) }
                        } else {
                            null
                        },
                        onMoveDown = if (index < visible.size - 1) {
                            { onMove(card.key, visible[index + 1].key) }
                        } else {
                            null
                        },
                        onRename = { renameTarget = card },
                        onHideToggle = { onHide(card.key, true) },
                    )
                    Spacer(Modifier.height(6.dp))
                }
                if (hidden.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "已隐藏（${hidden.size}）",
                        color = DvTheme.palette.muted,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(6.dp))
                    hidden.forEach { card ->
                        TvLibraryManagerRow(
                            card = card,
                            initialFocus = visible.isEmpty(),
                            initialFocusRequester = firstActionFocus,
                            onMoveUp = null,
                            onMoveDown = null,
                            onRename = { renameTarget = card },
                            onHideToggle = { onHide(card.key, false) },
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvDialogButton(
                    "恢复默认",
                    enabled = cards.isNotEmpty(),
                    onClick = { resetConfirm = true },
                )
                Spacer(Modifier.weight(1f))
                TvDialogButton("关闭", focusRequester = closeFocus, onClick = onClose)
            }
        }
    }
}

/**
 * 管理弹层单库行：名称 + meta，上移 / 下移 / 改名 / 隐藏（显示）按钮。
 * [onMoveUp] / [onMoveDown] 为 null 时不渲染排序钮（已隐藏组不参与排序）。
 * meta 空串（服务器库无扫描统计）不渲染副标题行。
 */
@Composable
private fun TvLibraryManagerRow(
    card: TvHomeLibraryCard,
    initialFocus: Boolean,
    initialFocusRequester: FocusRequester,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onRename: () -> Unit,
    onHideToggle: () -> Unit,
) {
    val palette = DvTheme.palette
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                card.title,
                color = palette.text,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (card.meta.isNotEmpty()) {
                Text(
                    card.meta,
                    color = palette.faint,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onMoveUp != null) {
            TvDialogButton("上移", onClick = onMoveUp)
        }
        if (onMoveDown != null) {
            TvDialogButton("下移", onClick = onMoveDown)
        }
        TvDialogButton(
            "改名",
            focusRequester = if (initialFocus) initialFocusRequester else null,
            onClick = onRename,
        )
        TvDialogButton(if (card.hidden) "显示" else "隐藏", onClick = onHideToggle)
    }
}
