import XCTest

@testable import DvPlayer
import DvCore

/// 自定义源首页栏目「更多」的分派规则（LibrariesPage.customMoreAction）。
///
/// 钉住 v2 协议的分派语义：显式 moreTarget 优先、虚拟列表直接开网格、
/// 真实隐藏库始终不可用、旧核心（无 moreTarget）回退 legacy 行为。
final class CustomHomeDispatchTests: XCTestCase {

    private func section(moreId: String?, moreTarget: String?,
                         title: String = "热门", sourceId: String = "src") -> CustomHomeSection {
        CustomHomeSection(id: "src:s:1", sourceId: sourceId, title: title,
                          moreId: moreId, moreTarget: moreTarget, items: [])
    }

    private func library(_ id: String, title: String = "电影", sourceId: String = "src") -> MediaLibrary {
        // memberwise init 是 internal 的，测试模块里走 JSON 解码构造。
        let json = """
        {"id":"\(id)","title":"\(title)","sourceId":"\(sourceId)","category":"movie"}
        """
        return try! JSONDecoder().decode(MediaLibrary.self, from: Data(json.utf8))
    }

    private func resolved(_ id: String, title: String = "电影", hidden: Bool = false) -> ResolvedHomeLibrary {
        ResolvedHomeLibrary(library: library(id, title: title), title: title, hidden: hidden)
    }

    func testHomeCountHidesUnknownButKeepsZeroAndMoreAction() throws {
        let feed = try JSONDecoder().decode(HomeFeed.self, from: Data("""
        {"sections":[{"id":"a","title":"A","kind":"list","items":[],"itemCount":0},
                     {"id":"b","title":"B","kind":"list","items":[],"itemCount":-1}]}
        """.utf8))
        XCTAssertEqual(homeCountText(feed.sections[0].itemCount, hasMoreAction: true), "0")
        XCTAssertNil(homeCountText(feed.sections[1].itemCount, hasMoreAction: false))
        XCTAssertEqual(homeCountText(library("legacy").itemCount, hasMoreAction: true), "查看全部")
        XCTAssertEqual(homeCountText(100, hasMoreAction: false), "100")
    }

    func testSearchCoverageWithNoHitsAndUnknownTotals() throws {
        let discovery = try JSONDecoder().decode(Discovery.self, from: Data("""
        {"items":[],"errors":[],"total":0,"more":false,
         "meta":{"indexedCount":4,"totalCount":20,"indexing":true}}
        """.utf8))
        XCTAssertEqual(discovery.meta?.coverageText, "已索引 4 / 20 · 正在更新索引")
        let page = try JSONDecoder().decode(Paged<MediaItem>.self, from: Data("""
        {"items":[],"total":-1,"page":1,"pageSize":20,
         "meta":{"indexedCount":4,"totalCount":-1,"degraded":true}}
        """.utf8))
        XCTAssertEqual(page.meta?.coverageText, "已索引 4 · 搜索结果可能不完整")
    }

    func testContinuationPrefersCurrentSeasonThenUsesEncodedNextItem() throws {
        let detail = try JSONDecoder().decode(MediaDetail.self, from: Data("""
        {"id":"show","kind":"series","title":"A","nextItemId":"src:i:encoded"}
        """.utf8))
        let first = PlayerEpisode(id: "a", badge: "1", meta: "", posterPath: nil, title: "A")
        var last = PlayerEpisode(id: "b", badge: "2", meta: "", posterPath: nil, title: "B")
        last.nextItemId = detail.nextItemId
        let list = [first, last]
        XCTAssertEqual(PlayerEpisode.continuation(after: "a", in: list, detailNext: detail.nextItemId),
                       .episode("b"))
        XCTAssertEqual(PlayerEpisode.continuation(after: "b", in: list), .followingItem("src:i:encoded"))
        XCTAssertEqual(PlayerEpisode.continuation(after: "b", in: [], detailNext: detail.nextItemId),
                       .followingItem("src:i:encoded"))
        XCTAssertNil(PlayerEpisode.continuation(after: "a", in: [first]))
        XCTAssertNil(PlayerEpisode.continuation(after: "a", in: [first], detailNext: "a"))
    }

    func testExplicitListOpensGridForVirtualList() {
        // 没有枚举成 MediaLibrary 的虚拟列表：按不透明 ID 开网格，携带源 id。
        let action = LibrariesPage.customMoreAction(
            for: section(moreId: "src:l:hot", moreTarget: "list"),
            realLibrary: nil, isRealLibrary: false)
        XCTAssertEqual(action,
                       .openGrid(id: "src:l:hot", title: "热门", isLibrary: true, sourceId: "src"))
    }

    func testExplicitItemOpensDetail() {
        let action = LibrariesPage.customMoreAction(
            for: section(moreId: "src:i:abc", moreTarget: "item"),
            realLibrary: nil, isRealLibrary: false)
        XCTAssertEqual(action, .openDetail(id: "src:i:abc"))
    }

    func testMissingMoreTargetFallsBackToLegacyDetail() {
        // 旧核心没有 moreTarget：不命中真实库时按条目进详情（legacy）。
        let action = LibrariesPage.customMoreAction(
            for: section(moreId: "src:i:abc", moreTarget: nil),
            realLibrary: nil, isRealLibrary: false)
        XCTAssertEqual(action, .openDetail(id: "src:i:abc"))
    }

    func testMissingMoreTargetWithRealLibraryOpensGrid() {
        // legacy：命中同源真实可见库进库网格，标题用解析标题（别名生效）。
        let action = LibrariesPage.customMoreAction(
            for: section(moreId: "src:l:lib1", moreTarget: nil),
            realLibrary: resolved("src:l:lib1", title: "我的电影"), isRealLibrary: true)
        XCTAssertEqual(action,
                       .openGrid(id: "src:l:lib1", title: "我的电影", isLibrary: true, sourceId: "src"))
    }

    func testExplicitItemOverridesRealLibraryGrid() {
        let action = LibrariesPage.customMoreAction(
            for: section(moreId: "src:l:lib1", moreTarget: "item"),
            realLibrary: resolved("src:l:lib1"), isRealLibrary: true)
        XCTAssertEqual(action, .openDetail(id: "src:l:lib1"))
    }

    func testHiddenRealLibraryStaysUnavailable() {
        // 隐藏库不能因 feed（甚至显式 moreTarget="list"）重新显示。
        XCTAssertNil(LibrariesPage.customMoreAction(
            for: section(moreId: "src:l:lib1", moreTarget: "list"),
            realLibrary: resolved("src:l:lib1", hidden: true), isRealLibrary: true))
        XCTAssertNil(LibrariesPage.customMoreAction(
            for: section(moreId: "src:l:lib1", moreTarget: nil),
            realLibrary: resolved("src:l:lib1", hidden: true), isRealLibrary: true))
    }

    func testRealLibraryOutsideHomeCategoriesIsUnavailable() {
        // 命中真实库但不在首页可见列表（非首页分类）：不显示按钮。
        XCTAssertNil(LibrariesPage.customMoreAction(
            for: section(moreId: "src:l:lib1", moreTarget: "list"),
            realLibrary: nil, isRealLibrary: true))
    }

    func testEmptyMoreIdShowsNoButton() {
        XCTAssertNil(LibrariesPage.customMoreAction(
            for: section(moreId: nil, moreTarget: "list"),
            realLibrary: nil, isRealLibrary: false))
        XCTAssertNil(LibrariesPage.customMoreAction(
            for: section(moreId: "", moreTarget: "list"),
            realLibrary: nil, isRealLibrary: false))
    }
}
