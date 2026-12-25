import XCTest
@testable import DvCore
@testable import DvPlayer

/// 详情页背景派生（DetailPage.backgroundPath(detail:seasons:seasonId:)）。
///
/// 口径：选中的季有自己的横版图（backdrop）才换季图；没有就保持剧级现状
/// （剧 backdrop ?? 海报兜底）——与主流客户端一致，季从无横版图的源（如
/// fnOS）天然保持剧级背景。网络首载、缓存命中重进、显式切季、初始季跟随
/// 都走这一条派生，单一口径（与 Windows `DetailBackground.Resolve` 对齐）。
final class DetailBackgroundTests: XCTestCase {

    /// 背景派生用例用的最小季条目：只关心 id / backdrop / poster。
    private func season(_ id: String, backdrop: String?,
                        poster: String? = nil) -> MediaItem {
        MediaItem(id: id, title: "季", kind: "season", sourceId: "src",
                  posterPath: poster, parentId: nil, parentTitle: nil,
                  year: nil, runtimeSeconds: nil, progress: 0,
                  isFavorite: false, isWatched: nil, overview: nil,
                  resolution: nil, lastPlayed: nil, seasonNumber: 1,
                  episodeNumber: nil, episodeCount: nil,
                  localEpisodeCount: nil, seasonCount: nil, rating: nil,
                  releaseDate: nil, status: nil, backdropPath: backdrop,
                  singleChildId: nil)
    }

    /// 背景派生用例用的最小详情：只关心海报 / 横版图两个字段。
    private func detail(backdrop: String?, poster: String?) -> MediaDetail {
        MediaDetail(nextItemId: nil, id: "series", title: "详情", kind: "series",
                    originalTitle: nil, overview: nil, posterPath: poster,
                    backdropPath: backdrop, logoPath: nil, rating: nil,
                    releaseDate: nil, runtimeSeconds: nil, seasonCount: nil,
                    localSeasonCount: nil, episodeCount: nil,
                    localEpisodeCount: nil, status: nil, resolution: nil,
                    audioType: nil, colorRange: nil, playItemId: nil,
                    singleChildId: nil, parentId: nil, isFavorite: nil,
                    isWatched: nil, tmdbId: nil, imdbId: nil, genres: nil)
    }

    func testSeasonBackdropWinsOverSeriesBackdrop() {
        let d = detail(backdrop: "series-backdrop", poster: "series-poster")
        let seasons = [season("s1", backdrop: nil),
                       season("s2", backdrop: "season2-backdrop")]

        // 选中的季有自己的横版图：换季图。
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "s2"),
                       "season2-backdrop")
        // 季没有横版图：保持剧级 backdrop，不落季海报。
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "s1"),
                       "series-backdrop")
    }

    func testSeasonBackdropWorksWithoutSeriesImages() {
        // 剧级没有任何图、选中的季有：照样换季图。
        let d = detail(backdrop: nil, poster: nil)
        let seasons = [season("s1", backdrop: "season1-backdrop")]
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "s1"),
                       "season1-backdrop")
    }

    func testPosterFallbackWhenNoBackdropAnywhere() {
        let d = detail(backdrop: nil, poster: "series-poster")
        let seasons = [season("s1", backdrop: "  ")]

        // 季 backdrop 空白不算有；全无横版图时落海报兜底（原口径）。
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "s1"),
                       "series-poster")
        // 什么图都没有：不铺背景。
        XCTAssertNil(DetailPage.backgroundPath(detail: nil, seasons: seasons,
                                               seasonId: nil))
    }

    func testUnknownOrMissingSeasonIdFallsBackToSeriesLevel() {
        let d = detail(backdrop: "series-backdrop", poster: nil)
        let seasons = [season("s1", backdrop: "season1-backdrop")]

        // 选中季 id 不在季列表里（缓存季 id 过期等）：落剧级。
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "missing"),
                       "series-backdrop")
        // 没选季（电影 / 未刮削目录 / 首帧季列表未到）：剧级现状。
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: nil),
                       "series-backdrop")
        // 季列表为空：剧级现状。
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: [],
                                                 seasonId: "s1"),
                       "series-backdrop")
    }

    func testEmptyStringsAreNotImages() {
        let d = detail(backdrop: "", poster: "")
        let seasons = [season("s1", backdrop: "")]
        // 空串不算图：全无图时不铺背景。
        XCTAssertNil(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                               seasonId: "s1"))
        // 剧级 backdrop 空串、海报有：落海报。
        let d2 = detail(backdrop: "", poster: "series-poster")
        XCTAssertEqual(DetailPage.backgroundPath(detail: d2, seasons: seasons,
                                                 seasonId: "s1"),
                       "series-poster")
    }

    func testSeasonWithoutBackdropKeepsSeriesLevelEvenWithSeasonPoster() {
        // fnOS 形态：季只有竖版海报、从无横版图——切季背景保持剧级不动，
        // 不会拿季海报去换背景。
        let d = detail(backdrop: "series-backdrop", poster: "series-poster")
        let seasons = [season("s1", backdrop: nil, poster: "season1-poster"),
                       season("s2", backdrop: nil, poster: "season2-poster")]
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "s1"),
                       "series-backdrop")
        XCTAssertEqual(DetailPage.backgroundPath(detail: d, seasons: seasons,
                                                 seasonId: "s2"),
                       "series-backdrop")
    }

    func testSeasonBackdropWithoutDetailStillResolves() {
        // 与 Windows Resolve 同口径：detail 为 nil 时季图仍可派生
        //（详情页实际不会这样，钉住语义一致性）。
        let seasons = [season("s1", backdrop: "season1-backdrop")]
        XCTAssertEqual(DetailPage.backgroundPath(detail: nil, seasons: seasons,
                                                 seasonId: "s1"),
                       "season1-backdrop")
    }
}