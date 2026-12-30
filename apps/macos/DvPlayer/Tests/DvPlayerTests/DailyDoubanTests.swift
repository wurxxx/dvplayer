import XCTest
@testable import DvPlayer

/// 每日推荐的豆瓣路径：失败文案（不拼 HTML 碎片）、四路合并、风控冷却、
/// 旧数据兜底筛选——与 Android 端 DiscoverApi / DiscoverStore 同口径。
final class DailyDoubanTests: XCTestCase {

    override func tearDown() {
        // 冷却是进程内共享状态，逐个用例清干净，避免相互污染。
        DoubanCooldown.clear()
        super.tearDown()
    }

    // MARK: 失败文案

    func testHttpErrorsMapToFriendlyTextWithoutBody() {
        // 风控（403 / 418）：友好文案，不带响应体。
        XCTAssertEqual(doubanErrorText(DailyError.http(code: 403)), "暂时限制访问，请稍后再试")
        XCTAssertEqual(doubanErrorText(DailyError.http(code: 418)), "暂时限制访问，请稍后再试")
        // 其它 HTTP 错误只报状态码。
        XCTAssertEqual(doubanErrorText(DailyError.http(code: 500)), "请求失败（HTTP 500）")
        // http case 自带的描述也没有 body。
        XCTAssertEqual(DailyError.http(code: 403).errorDescription, "HTTP 403")
    }

    func testNonHttpErrorsKeepTheirMessage() {
        let timeout = NSError(
            domain: NSURLErrorDomain, code: NSURLErrorTimedOut,
            userInfo: [NSLocalizedDescriptionKey: "连接超时"])
        XCTAssertEqual(doubanErrorText(timeout), "连接超时")
        // 空消息有兜底。
        struct SilentError: LocalizedError {
            var errorDescription: String? { "" }
        }
        XCTAssertEqual(doubanErrorText(SilentError()), "请求失败")
    }

    // MARK: 四路合并

    func testCompactDoubanErrorMergesSameKindIntoOneLine() {
        XCTAssertNil(compactDoubanError([]))
        // 四路同一风控：只说一次，不连排四行。
        let blocked = Array(repeating: "暂时限制访问，请稍后再试", count: 4)
        XCTAssertEqual(compactDoubanError(blocked), "豆瓣：暂时限制访问，请稍后再试")
        // 不同类错误分号枚举，仍是一行。
        XCTAssertEqual(
            compactDoubanError(["暂时限制访问，请稍后再试", "连接超时"]),
            "豆瓣：暂时限制访问，请稍后再试；连接超时")
    }

    // MARK: 风控冷却

    func testCooldownBlocksRouteForThirtyMinutesAndResets() {
        let t0 = Date(timeIntervalSince1970: 1_700_000_000)
        XCTAssertFalse(DoubanCooldown.coolingDown("电影", now: t0))
        DoubanCooldown.block("电影", now: t0)
        // 窗口内不再重试该路。
        XCTAssertTrue(DoubanCooldown.coolingDown("电影", now: t0.addingTimeInterval(60)))
        XCTAssertTrue(DoubanCooldown.coolingDown("电影", now: t0.addingTimeInterval(30 * 60 - 1)))
        // 到期即放行；其它路不受影响。
        XCTAssertFalse(DoubanCooldown.coolingDown("电影", now: t0.addingTimeInterval(30 * 60)))
        XCTAssertFalse(DoubanCooldown.coolingDown("剧集", now: t0.addingTimeInterval(60)))
        // 成功取回后清除该路冷却。
        DoubanCooldown.reset("电影")
        XCTAssertFalse(DoubanCooldown.coolingDown("电影", now: t0.addingTimeInterval(60)))
    }

    // MARK: 旧数据兜底

    func testStaleDoubanItemsFilteredByIdAndSection() {
        let items = [
            self.item("douban:movie:9", sections: ["hotMovie", "anime"]),
            self.item("douban:tv:3", sections: ["hotTv"]),
            self.item("tmdb:movie:1", sections: ["hotMovie"]),
        ]
        // 只留 douban: 前缀且属于失败栏目的条目。
        XCTAssertEqual(staleDoubanItems(items, section: .hotMovie).map(\.id), ["douban:movie:9"])
        XCTAssertEqual(staleDoubanItems(items, section: .anime).map(\.id), ["douban:movie:9"])
        XCTAssertEqual(staleDoubanItems(items, section: .bangumi).map(\.id), [])
    }

    private func item(_ id: String, sections: [String]) -> DailyItem {
        DailyItem(
            id: id, title: "片", year: nil, kind: "movie", sections: sections,
            rating: nil, poster: nil, backdrop: nil, overview: nil, tmdbId: nil,
            trend: id.hasPrefix("douban:") ? "豆瓣" : "TMDB", link: nil,
            matchedItemId: nil, matchedTitle: nil, subscribed: nil)
    }
}