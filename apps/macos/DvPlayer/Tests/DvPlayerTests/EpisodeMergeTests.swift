import XCTest
// MediaItem 的 memberwise init 是 internal（public struct 不对外暴露），
// 测试里要用 @testable 才能构造。
@testable import DvCore
@testable import DvPlayer

/// 分批合并去重 + 播放窗重复集 Id 去重。
/// 与 Windows `EpisodeMerge`、Android `fetchAllChildren` 同口径：服务器分页不稳
/// （同集多版本排序键相同）时同一份条目可能跨页重复返回，合并前按条目 Id 过滤。
final class EpisodeMergeTests: XCTestCase {

    private func item(_ id: String, episode: Int? = nil) -> MediaItem {
        MediaItem(id: id, title: "标题\(id)", kind: "episode", sourceId: "src",
                  episodeNumber: episode)
    }

    // MARK: 详情页分批合并（DetailPage.episodesWithoutSeen）

    func testDetailMergeDropsCrossPageDuplicates() {
        let existing = [EpisodeRow(item: item("e1", episode: 1), number: 1),
                        EpisodeRow(item: item("e2", episode: 2), number: 2)]
        // 下一页重复带回 e2 / e3：e2 已见过要滤掉，e3 是新的。
        let fresh = DetailPage.episodesWithoutSeen([item("e2", episode: 2), item("e3", episode: 3)],
                                                   seenRows: existing)
        XCTAssertEqual(fresh.map(\.id), ["e3"])
    }

    func testDetailMergeDropsRepeatsInsideTheSameBatch() {
        // 同一批内部就重复（服务器病态返回）：只保留第一条。
        let fresh = DetailPage.episodesWithoutSeen([item("e1", episode: 1), item("e1", episode: 1)],
                                                   seenRows: [])
        XCTAssertEqual(fresh.map(\.id), ["e1"])
    }

    func testDetailMergeKeepsOrder() {
        let existing = [EpisodeRow(item: item("e1", episode: 1), number: 1)]
        let fresh = DetailPage.episodesWithoutSeen([item("e5", episode: 5), item("e2", episode: 2),
                                                    item("e1", episode: 1), item("e3", episode: 3)],
                                                   seenRows: existing)
        XCTAssertEqual(fresh.map(\.id), ["e5", "e2", "e3"])
    }

    // MARK: 分集补页止损

    func testEpisodeFillStopsWhenPageAddsNoNewIDs() {
        var fillGuard = EpisodeFillGuard()
        XCTAssertNil(fillGuard.recordPage(newIDs: 2))
        XCTAssertEqual(fillGuard.recordPage(newIDs: 0), .noProgress)
    }

    func testEpisodeFillAllowsNormalPagesAndCapsAtThirty() {
        var fillGuard = EpisodeFillGuard()
        XCTAssertTrue(fillGuard.canFetchPage)
        for page in 1...EpisodeFillGuard.maxPages {
            let stop = fillGuard.recordPage(newIDs: 1)
            if page < EpisodeFillGuard.maxPages {
                XCTAssertNil(stop)
                XCTAssertTrue(fillGuard.canFetchPage)
            } else {
                XCTAssertEqual(stop, .pageCap)
                XCTAssertFalse(fillGuard.canFetchPage)
            }
        }
        XCTAssertEqual(fillGuard.pages, 30)
    }

    // MARK: 播放窗选集（PlayerEpisode.list）

    func testPlayerListDropsDuplicateIds() {
        // 分页不稳把同一条目返回两次：只留一条，不再补成新集号。
        let list = PlayerEpisode.list(from: [item("e5", episode: 5), item("e5", episode: 5)],
                                      season: 1)
        XCTAssertEqual(list.count, 1)
        XCTAssertEqual(list.first?.id, "e5")
        XCTAssertEqual(list.first?.badge, "S01E05")
    }

    func testPlayerListDropsDuplicateIdWithoutEpisodeNumber() {
        // 无集号的重复条目不能走补号路径（以前会被补成新集号，同一集出现两次）。
        let list = PlayerEpisode.list(from: [item("a"), item("a"), item("b", episode: 1)],
                                      season: nil)
        XCTAssertEqual(list.count, 2)
        XCTAssertEqual(Set(list.map(\.id)), ["a", "b"])
    }

    func testPlayerListStillFillsMissingNumbers() {
        // 正常补号不受影响：无集号的条目用未被占用的最小号补。
        let list = PlayerEpisode.list(from: [item("e1", episode: 1), item("x"), item("e3", episode: 3)],
                                      season: 1)
        XCTAssertEqual(list.map(\.id), ["e1", "x", "e3"])
        XCTAssertEqual(list.map(\.badge), ["S01E01", "S01E02", "S01E03"])
    }
}
