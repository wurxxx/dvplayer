package com.dvplayer.ui.phone.screens

import android.content.Context
import com.dvplayer.core.CoreException
import com.dvplayer.core.HomeFeed
import com.dvplayer.core.HomeSection
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.data.DvRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 自定义源 v2 结构化首页的取数与 moreId 分派语义：
 * - 栏目直接按 [HomeSection] 渲染，不伪造成 [MediaLibrary]；
 * - customHome 成功空 feed 也是成功（customHomeLoaded = true），不回退成错误或库行；
 * - customHome 能力缺失 / 请求失败才回退旧库行；
 * - moreId 只按同源真实库引用分派，不靠当前展示列表成员关系猜类型；
 * - 显式 moreTarget（list / item）优先于旧分派，隐藏库仍然不给入口。
 *
 * 取数口用测试替身注入（核心 JNI 在 JVM 不可用，与 [SourceHomeCacheTest] 同一口径）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SourceHomeCustomFeedTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private class FakeRepo(context: Context) : DvRepository(context) {
        var homeFeed: HomeFeed? = null
        var homeError: Boolean = false
        var homeCalls = 0
        val itemRequests = mutableListOf<String>()

        override suspend fun customHome(sourceId: String): HomeFeed {
            homeCalls++
            if (homeError) throw CoreException("断网")
            return homeFeed ?: throw CoreException("unsupported_protocol: home")
        }

        override suspend fun items(
            libraryId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> {
            itemRequests += libraryId
            return Page(
                items = (1..pageSize).map { item("$libraryId-$it") },
                total = 100,
            )
        }

        override suspend fun records(): List<PlayRecord> = emptyList()
    }

    private fun section(id: String, title: String, moreId: String?, vararg itemIds: String) =
        HomeSection(
            id = id,
            title = title,
            moreId = moreId,
            items = itemIds.map(::item),
        )

    private fun customRepo(feed: HomeFeed?): FakeRepo {
        val repo = FakeRepo(context)
        repo.addSource(
            SourceConfig(id = "src-1", name = "custom", kind = "custom", base = "http://x"),
        )
        repo.homeFeed = feed
        return repo
    }

    // ---------------------------------------------------------------- 结构化首页取数

    @Test
    fun customHomeSectionsAreLoadedWithoutDisguisingAsLibraries() = runBlocking {
        val repo = customRepo(HomeFeed(sections = listOf(
            section("s1", "推荐", "lib-a", "i1", "i2"),
            section("s2", "最新", null, "i3"),
        )))
        val state = SourceHomeState()
        val fresh = loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))

        assertTrue(fresh)
        assertTrue(state.customHomeLoaded)
        assertEquals(2, state.customSections.size)
        // 栏目行按栏目 id 存取，不经过媒体库 items 请求。
        assertEquals(listOf("i1", "i2"), state.libRows["s1"]?.map { it.id })
        assertEquals(listOf("i3"), state.libRows["s2"]?.map { it.id })
        assertTrue(repo.itemRequests.isEmpty())
        assertEquals(1, repo.homeCalls)
    }

    @Test
    fun successfulEmptyFeedIsNotAnErrorAndDoesNotFallBackToLibraries() = runBlocking {
        // customHome 成功但 sections 为空：这是「没有内容」，不是能力缺失。
        val repo = customRepo(HomeFeed(sections = emptyList()))
        val state = SourceHomeState()
        val fresh = loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))

        assertTrue(fresh)
        assertTrue(state.customHomeLoaded)
        assertTrue(state.customSections.isEmpty())
        assertTrue(state.libRows.isEmpty())
        // 不回退成按库拉列表。
        assertTrue(repo.itemRequests.isEmpty())
    }

    @Test
    fun customHomeFailureFallsBackToLibraryRows() = runBlocking {
        // 能力缺失 / 请求失败：回退旧库行口径。
        val repo = customRepo(null)
        repo.homeError = true
        val state = SourceHomeState()
        val fresh = loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))

        assertTrue(fresh)
        assertFalse(state.customHomeLoaded)
        assertTrue(state.customSections.isEmpty())
        assertEquals(listOf("lib-a"), repo.itemRequests)
        assertTrue(state.libRows.containsKey("lib-a"))
    }

    @Test
    fun nonCustomSourceNeverCallsCustomHome() = runBlocking {
        val repo = FakeRepo(context)
        repo.addSource(
            SourceConfig(id = "src-1", name = "emby", kind = "emby", base = "http://x"),
        )
        val state = SourceHomeState()
        loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))

        assertFalse(state.customHomeLoaded)
        assertEquals(0, repo.homeCalls)
        assertEquals(listOf("lib-a"), repo.itemRequests)
    }

    @Test
    fun customHomeIsNotPersistedToLegacySnapshot() = runBlocking {
        val repo = customRepo(HomeFeed(sections = listOf(section("s1", "推荐", null, "i1"))))
        val state = SourceHomeState()
        loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))
        persistCachedHome(repo, state, "src-1")
        // 结构化首页不写旧快照：栏目 id 不是媒体库 id，下次启动会错配。
        assertNull(repo.homeStore.load("src-1"))
    }

    // ---------------------------------------------------------------- moreId 分派

    @Test
    fun moreIdToVisibleRealLibraryOpensCategory() {
        val all = listOf(lib("lib-a"), lib("lib-b"))
        val visible = listOf(lib("lib-a"))
        val target = resolveSectionMore("lib-a", all, visible)
        assertTrue(target is SectionMoreTarget.Category)
        assertEquals("lib-a", (target as SectionMoreTarget.Category).id)
    }

    @Test
    fun moreIdToHiddenRealLibraryGivesNoEntry() {
        // moreId 指向真实库但已被用户隐藏：不给入口，不能绕过隐藏。
        val all = listOf(lib("lib-a"), lib("lib-b"))
        val visible = listOf(lib("lib-a"))
        assertNull(resolveSectionMore("lib-b", all, visible))
    }

    @Test
    fun moreIdToNonLibraryOpensDetail() {
        // moreId 不指向任何同源真实库：按条目进详情，不猜类型。
        val all = listOf(lib("lib-a"))
        val visible = listOf(lib("lib-a"))
        val target = resolveSectionMore("item-42", all, visible)
        assertTrue(target is SectionMoreTarget.Detail)
        assertEquals("item-42", (target as SectionMoreTarget.Detail).id)
    }

    @Test
    fun emptyMoreIdGivesNoEntry() {
        val all = listOf(lib("lib-a"))
        assertNull(resolveSectionMore(null, all, all))
        assertNull(resolveSectionMore("", all, all))
        assertNull(resolveSectionMore("  ", all, all))
    }

    @Test
    fun moreIdDispatchDoesNotDependOnCurrentSectionListMembership() {
        // 回归：更目标的类型不按「是否出现在当前栏目列表」猜。
        // 栏目 id 和 moreId 指向的库 id 是两套命名空间，不能混淆。
        val all = listOf(lib("lib-a"))
        val visible = listOf(lib("lib-a"))
        // moreId 等于某个栏目的 id（但不是真实库 id）→ 仍按条目进详情。
        val target = resolveSectionMore("section-x", all, visible)
        assertTrue(target is SectionMoreTarget.Detail)
    }

    // ---------------------------------------------------------------- moreTarget 分派

    @Test
    fun explicitListTargetToUnenumeratedIdOpensCategoryWithSectionTitle() {
        // 显式 list：moreId 不是枚举出的真实库也进网格，标题用栏目名。
        val all = listOf(lib("lib-a"))
        val visible = listOf(lib("lib-a"))
        val target = resolveSectionMore("custom-list-1", all, visible, "list", "大家都在看")
        assertTrue(target is SectionMoreTarget.CategoryTitle)
        target as SectionMoreTarget.CategoryTitle
        assertEquals("custom-list-1", target.id)
        assertEquals("大家都在看", target.title)
    }

    @Test
    fun explicitListTargetCleansVirtualCategoryTitle() {
        val target = resolveSectionMore(
            "custom-list-1",
            emptyList(),
            emptyList(),
            "list",
            "大家都在看.2024.1080p.BluRay",
        )

        assertEquals("大家都在看", (target as SectionMoreTarget.CategoryTitle).title)
    }

    @Test
    fun explicitListTargetToVisibleRealLibraryStillOpensCategory() {
        val all = listOf(lib("lib-a"), lib("lib-b"))
        val visible = listOf(lib("lib-a"))
        val target = resolveSectionMore("lib-a", all, visible, "list", "推荐")
        assertTrue(target is SectionMoreTarget.Category)
        assertEquals("lib-a", (target as SectionMoreTarget.Category).id)
    }

    @Test
    fun explicitListTargetToHiddenRealLibraryGivesNoEntry() {
        // 显式 list 不能绕过隐藏库。
        val all = listOf(lib("lib-a"), lib("lib-b"))
        val visible = listOf(lib("lib-a"))
        assertNull(resolveSectionMore("lib-b", all, visible, "list", "推荐"))
    }

    @Test
    fun explicitItemTargetOpensDetail() {
        val all = listOf(lib("lib-a"))
        val visible = listOf(lib("lib-a"))
        val target = resolveSectionMore("item-42", all, visible, "item", "推荐")
        assertTrue(target is SectionMoreTarget.Detail)
        assertEquals("item-42", (target as SectionMoreTarget.Detail).id)
        // 显式 item 即使 moreId 撞上可见真实库也按条目走。
        assertTrue(resolveSectionMore("lib-a", all, visible, "item", "推荐") is SectionMoreTarget.Detail)
    }

    @Test
    fun explicitItemTargetToHiddenRealLibraryGivesNoEntry() {
        val all = listOf(lib("lib-a"), lib("lib-b"))
        val visible = listOf(lib("lib-a"))
        assertNull(resolveSectionMore("lib-b", all, visible, "item", "推荐"))
    }

    @Test
    fun missingOrUnknownMoreTargetKeepsLegacyDispatch() {
        val all = listOf(lib("lib-a"), lib("lib-b"))
        val visible = listOf(lib("lib-a"))
        // 缺省与旧签名完全一致。
        assertTrue(resolveSectionMore("lib-a", all, visible) is SectionMoreTarget.Category)
        assertNull(resolveSectionMore("lib-b", all, visible))
        assertTrue(resolveSectionMore("item-42", all, visible) is SectionMoreTarget.Detail)
        // 未知 moreTarget 值也按旧口径，不猜类型。
        assertTrue(resolveSectionMore("item-42", all, visible, "banner") is SectionMoreTarget.Detail)
        assertNull(resolveSectionMore("lib-b", all, visible, "banner"))
    }

    @Test
    fun homeSectionJsonDecodesMoreTargetAndLegacyJsonStillWorks() {
        val json = Json { ignoreUnknownKeys = true }
        val explicit = json.decodeFromString<HomeSection>(
            """{"id":"s1","title":"推荐","moreId":"src-1:x","moreTarget":"list","items":[]}""",
        )
        assertEquals("list", explicit.moreTarget)
        assertEquals("src-1:x", explicit.moreId)
        // 旧核心没有 moreTarget 字段：缺省 null，走旧分派。
        val legacy = json.decodeFromString<HomeSection>(
            """{"id":"s1","title":"推荐","moreId":"src-1:x","items":[]}""",
        )
        assertNull(legacy.moreTarget)
    }

    // ---------------------------------------------------------------- 刷新失败保留 / 素材隔离 / 重复 id 防御

    @Test
    fun failedRefreshAfterSuccessPreservesStructuredSections() = runBlocking {
        // 先成功取回结构化首页。
        val repo = customRepo(HomeFeed(sections = listOf(
            section("s1", "推荐", null, "i1", "i2"),
            section("s2", "最新", null, "i3"),
        )))
        val state = SourceHomeState()
        assertTrue(loadSourceHome(repo, state, "src-1", listOf(lib("lib-a"))))
        val sectionsBefore = state.customSections
        val rowsBefore = state.libRows

        // 下拉刷新时 customHome 失败：整段保留上次内容，不清空、不回退库行。
        repo.homeError = true
        val fresh = loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")), preserveOnFailure = true)

        assertFalse(fresh)
        assertTrue(state.customHomeLoaded)
        assertEquals(sectionsBefore, state.customSections)
        assertEquals(rowsBefore, state.libRows)
        // 没有回退成按库拉列表，customHome 确实重试过。
        assertTrue(repo.itemRequests.isEmpty())
        assertEquals(2, repo.homeCalls)
    }

    @Test
    fun customSectionArtDoesNotOverwriteLibraryArtMaps() = runBlocking {
        // 先走一次库行回退：libArts / libBackdrops 按真实库 id 填充。
        val repo = customRepo(null)
        repo.homeError = true
        val state = SourceHomeState()
        loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))
        val libArtsBefore = state.libArts
        val libBackdropsBefore = state.libBackdrops
        assertTrue(libArtsBefore.containsKey("lib-a"))

        // 结构化首页成功，栏目 id 故意撞真实库 id：库卡封面不能被栏目素材覆盖，
        // 栏目 id 也不该混进按库 id 取的素材 map。
        repo.homeError = false
        repo.homeFeed = HomeFeed(sections = listOf(
            section("lib-a", "推荐", null, "i1", "i2"),
            section("s2", "最新", null, "i3"),
        ))
        val fresh = loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")), preserveOnFailure = true)

        assertTrue(fresh)
        assertTrue(state.customHomeLoaded)
        assertEquals(libArtsBefore, state.libArts)
        assertEquals(libBackdropsBefore, state.libBackdrops)
        assertEquals(setOf("lib-a"), state.libArts.keys)
        // 栏目行本身不受影响，仍按栏目 id 取。
        assertEquals(listOf("i1", "i2"), state.libRows["lib-a"]?.map { it.id })
    }

    @Test
    fun customSectionMoreIdSeedsRealLibraryArtWithoutExtraRequests() = runBlocking {
        val feed = HomeFeed(sections = listOf(
            section("sec-hot", "热播栏目", "lib-hot", "i1", "i2"),
        ))
        val repo = customRepo(feed)
        val state = SourceHomeState()

        assertTrue(loadSourceHome(repo, state, "src-1", listOf(lib("lib-hot"), lib("lib-other"))))

        assertTrue(repo.itemRequests.isEmpty())
        assertTrue(state.libArts["lib-hot"]?.isNotEmpty() == true)
        assertFalse(state.libArts.containsKey("sec-hot"))
        assertFalse(state.libArts.containsKey("lib-other"))
    }

    @Test
    fun duplicateSectionAndItemIdsAreDeduplicated() = runBlocking {
        // 旧核心 / 畸形 feed 可能给重复 id：不兜底会撞 Compose key 直接崩。
        val repo = customRepo(HomeFeed(sections = listOf(
            section("s1", "推荐", null, "i1", "i1", "i2"),
            section("s1", "重复栏目", null, "i9"),
            section("s2", "最新", null, "i2", "i2"),
        )))
        val state = SourceHomeState()
        val fresh = loadSourceHome(repo, state, "src-1", listOf(lib("lib-a")))

        assertTrue(fresh)
        // 栏目按 id 去重，留首个。
        assertEquals(listOf("s1", "s2"), state.customSections.map { it.id })
        assertEquals("推荐", state.customSections[0].title)
        // 行内条目按 id 去重，行 map 与栏目列表口径一致。
        assertEquals(listOf("i1", "i2"), state.libRows["s1"]?.map { it.id })
        assertEquals(listOf("i2"), state.libRows["s2"]?.map { it.id })
    }
}

// 文件级私有构造器：测试方法与嵌套的 FakeRepo 共用。
private fun item(id: String) = MediaItem(
    id = id, title = id, kind = "movie", sourceId = "src-1",
    posterPath = "$id.jpg",
)

private fun lib(id: String) = MediaLibrary(id = id, title = id, sourceId = "src-1")
