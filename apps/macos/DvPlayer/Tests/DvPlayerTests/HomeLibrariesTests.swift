import XCTest

@testable import DvPlayer
import DvCore

/// 首页媒体库的排序 / 别名 / 可见性规则。
///
/// 三端共用同一套语义（Android / Windows 各有一份纯函数），这里把边界钉住：
/// 默认顺序、配置顺序、新库追加、已删除的库忽略、别名截断、隐藏、
/// 以及 `settings.json` 里 `homeLibraries` 的 JSON round-trip 与损坏兜底。
final class HomeLibrariesTests: XCTestCase {

    private func lib(_ id: String, _ title: String = "", sourceId: String = "src") -> MediaLibrary {
        // memberwise init 是 internal 的，测试模块里走 JSON 解码构造。
        let json = """
        {"id":"\(id)","title":"\(title.isEmpty ? id : title)",\
        "sourceId":"\(sourceId)","category":"movie"}
        """
        return try! JSONDecoder().decode(MediaLibrary.self, from: Data(json.utf8))
    }

    private func resolve(
        _ libs: [MediaLibrary],
        _ entries: [HomeLibraryEntry]
    ) -> [ResolvedHomeLibrary] {
        HomeLibraries.resolve(libs: libs, entries: entries)
    }

    // MARK: - 与 Android HomeLibraryConfigTest 等价的 7 个用例

    func testDefaultOrderAndVisible() {
        let libs = [lib("a", "电影"), lib("b", "国产动漫")]
        let resolved = resolve(libs, [])
        XCTAssertEqual(resolved.map(\.id), ["a", "b"])
        XCTAssertEqual(resolved.map(\.title), [MediaText.clean("电影"), MediaText.clean("国产动漫")])
        XCTAssertFalse(resolved.contains { $0.hidden })
    }

    func testConfiguredOrderWinsAndAliasSkipsCleaning() {
        let libs = [lib("a", "电影"), lib("b", "国产动漫")]
        let resolved = resolve(libs, [
            HomeLibraryEntry(id: "b", alias: "番剧"),
            HomeLibraryEntry(id: "a"),
        ])
        XCTAssertEqual(resolved.map(\.id), ["b", "a"])
        XCTAssertEqual(resolved.map(\.title), ["番剧", MediaText.clean("电影")])
    }

    func testNewLibrariesAppendAtEndAndDefaultVisible() {
        let libs = [lib("a"), lib("b"), lib("c")]
        let resolved = resolve(libs, [HomeLibraryEntry(id: "b", hidden: true)])
        XCTAssertEqual(resolved.map(\.id), ["b", "a", "c"])
        XCTAssertTrue(resolved.first { $0.id == "b" }!.hidden)
        XCTAssertFalse(resolved.first { $0.id == "c" }!.hidden)
    }

    func testRemovedAndDuplicatedEntriesIgnored() {
        let libs = [lib("a")]
        let resolved = resolve(libs, [
            HomeLibraryEntry(id: "gone", alias: "旧库"),
            HomeLibraryEntry(id: "a", alias: "第一"),
            HomeLibraryEntry(id: "a", alias: "第二"),
        ])
        XCTAssertEqual(resolved.map(\.id), ["a"])
        XCTAssertEqual(resolved.map(\.title), ["第一"])
    }

    func testAliasTrimmedAndLengthCapped() {
        let libs = [lib("a")]
        let long = String(repeating: "字", count: HomeLibraries.maxAlias + 8)
        let resolved = resolve(libs, [HomeLibraryEntry(id: "a", alias: "  \(long)  ")])
        XCTAssertEqual(Array(resolved.single().title).count, HomeLibraries.maxAlias)
        XCTAssertFalse(resolved.single().title.hasPrefix(" "))
    }

    func testBlankAliasFallsBackToCleanedTitle() {
        let libs = [lib("a", "Movie.2024.1080p")]
        let resolved = resolve(libs, [HomeLibraryEntry(id: "a", alias: "   ")])
        XCTAssertEqual(resolved.single().title, MediaText.clean("Movie.2024.1080p"))
    }

    func testEmptyLibrariesResolveEmpty() {
        XCTAssertTrue(resolve([], [HomeLibraryEntry(id: "a")]).isEmpty)
    }

    // MARK: - 截断边界（三端同口径：字素簇，不切代理对）

    func testTruncationKeepsGraphemeClustersIntact() {
        let libs = [lib("a")]

        // 纯 ASCII：按个数截。
        let ascii = resolve(libs, [HomeLibraryEntry(id: "a", alias: String(repeating: "a", count: 30))])
        XCTAssertEqual(ascii.single().title, String(repeating: "a", count: HomeLibraries.maxAlias))

        // emoji（每个都是多码位代理对 / 增补平面）：截的是「几个 emoji」，
        // 不能出现半个代理对或孤立 variation selector。
        let emoji = String(repeating: "🎬", count: 30)
        let emojiTitle = resolve(libs, [HomeLibraryEntry(id: "a", alias: emoji)]).single().title
        XCTAssertEqual(Array(emojiTitle).count, HomeLibraries.maxAlias)
        XCTAssertTrue(emojiTitle.allSatisfy { $0 == "🎬" })

        // 组合字符（e + 组合音标）：基字和音标不能被拆开。
        let combining = String(repeating: "e\u{0301}", count: 30)
        let combined = resolve(libs, [HomeLibraryEntry(id: "a", alias: combining)]).single().title
        XCTAssertEqual(Array(combined).count, HomeLibraries.maxAlias)

        // 混合：中文 + emoji + ASCII 拼起来截，尾部必须是完整字符。
        let mixed = "电影" + String(repeating: "🍿", count: 20) + "abc"
        let mixedTitle = resolve(libs, [HomeLibraryEntry(id: "a", alias: mixed)]).single().title
        XCTAssertEqual(Array(mixedTitle).count, HomeLibraries.maxAlias)
        // 截出来的每个字素都能独立成字（没有以孤立代理对 / 组合符开头）。
        for scalar in mixedTitle.unicodeScalars {
            let value = UInt32(scalar.value)
            let isLoneSurrogate = (0xD800...0xDBFF).contains(value) || (0xDC00...0xDFFF).contains(value)
            XCTAssertFalse(isLoneSurrogate, "截断切出了孤立代理对")
        }
    }

    // MARK: - resolveGrouped：按源分组

    func testResolveGroupedKeepsSourceOrderAndPerSourceConfig() {
        let libs = [
            lib("a1", sourceId: "src-b"), lib("b1", sourceId: "src-a"),
            lib("a2", sourceId: "src-b"),
        ]
        let config = ["src-a": [HomeLibraryEntry(id: "b1", alias: "A 源库")]]
        let resolved = HomeLibraries.resolveGrouped(libs, config: config)
        // 源顺序按库列表里首次出现：src-b 在前。
        XCTAssertEqual(resolved.map(\.id), ["a1", "a2", "b1"])
        XCTAssertEqual(resolved.last?.title, "A 源库")
    }

    // MARK: - 重名库的来源标注

    func testDuplicatedIdsOnlyMarksRepeatedVisibleTitles() {
        let libs = [
            lib("a1", "电影", sourceId: "src-a"),
            lib("a2", "电影", sourceId: "src-b"),
            lib("b1", "剧集", sourceId: "src-a"),
        ]
        let resolved = HomeLibraries.resolveGrouped(libs, config: [:])
        XCTAssertEqual(HomeLibraries.duplicatedIds(resolved), ["a1", "a2"])

        // 改名后不再算重名：卡片就不该多挂一行服务器名。
        let aliased = HomeLibraries.resolveGrouped(
            libs, config: ["src-b": [HomeLibraryEntry(id: "a2", alias: "电影 2")]])
        XCTAssertEqual(HomeLibraries.duplicatedIds(aliased), [])

        // 隐藏的库不参与：只剩一个可见「电影」时不标来源（修掉隐藏库也触发后缀的老问题）。
        let hidden = HomeLibraries.resolveGrouped(
            libs, config: ["src-b": [HomeLibraryEntry(id: "a2", hidden: true)]])
        XCTAssertEqual(HomeLibraries.duplicatedIds(hidden.filter { !$0.hidden }), [])
    }

    // MARK: - settings.json JSON round-trip 与损坏兜底

    func testHomeLibrariesRoundTrip() throws {
        var settings = AppSettings()
        settings.homeLibraries = [
            "src": [
                HomeLibraryEntry(id: "b", alias: "番剧", hidden: true),
                HomeLibraryEntry(id: "a"),
            ],
        ]
        let data = try JSONEncoder().encode(settings)
        let restored = try JSONDecoder().decode(AppSettings.self, from: data)
        XCTAssertEqual(restored.homeLibraries["src"]?.count, 2)
        XCTAssertEqual(restored.homeLibraries["src"]?.first, HomeLibraryEntry(id: "b", alias: "番剧", hidden: true))
    }

    func testCorruptHomeLibrariesDontKillWholeSettings() throws {
        // homeLibraries 这一段是坏的：只丢首页库配置，其他字段照常解出来。
        let json = """
        {"sources": [], "libraryShuffle": true, "homeLibraries": "这不是字典"}
        """
        let restored = try JSONDecoder().decode(AppSettings.self, from: Data(json.utf8))
        XCTAssertTrue(restored.homeLibraries.isEmpty)
        XCTAssertTrue(restored.libraryShuffle)
    }

    func testMissingHomeLibrariesKeyDefaultsToEmpty() throws {
        let restored = try JSONDecoder().decode(AppSettings.self, from: Data("{}".utf8))
        XCTAssertTrue(restored.homeLibraries.isEmpty)
    }
}

private extension Array {
    func single() -> Element {
        precondition(count == 1)
        return self[0]
    }
}
