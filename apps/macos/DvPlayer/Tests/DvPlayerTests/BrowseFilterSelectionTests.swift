import XCTest
@testable import DvCore
@testable import DvPlayer

final class BrowseFilterSelectionTests: XCTestCase {
    private func definition(_ key: String, options: [String], dependsOn: String? = nil) -> FilterDefinition {
        FilterDefinition(key: key, label: key, type: "multi",
                         options: options.map { FilterOption(value: $0, label: $0) },
                         dependsOn: dependsOn)
    }

    func testRefreshDropsUnknownKeysAndValuesNoLongerOffered() {
        let definitions = [
            definition("genre", options: ["drama"]),
            definition("single", options: ["new"]),
            definition("empty", options: ["new"]),
            definition("tag", options: []),
        ]
        let current: [String: CustomJSONValue] = [
            "genre": .array([.string("drama"), .string("comedy")]),
            "single": .string("old"),
            "empty": .array([.string("old")]),
            "tag": .string("x"),
            "year": .string("2024"),
        ]

        XCTAssertEqual(
            BrowseView.retainValidFilterSelection(current, definitions: definitions),
            ["genre": .array([.string("drama")])]
        )
    }

    func testRefreshClearsDownstreamChainWhenUpstreamValueDisappears() {
        let definitions = [
            definition("genre", options: ["comedy"]),
            definition("year", options: ["2024"], dependsOn: "genre"),
            definition("tag", options: ["x"], dependsOn: "year"),
        ]
        let current: [String: CustomJSONValue] = [
            "genre": .string("drama"),
            "year": .string("2024"),
            "tag": .array([.string("x")]),
        ]

        XCTAssertEqual(
            BrowseView.retainValidFilterSelection(current, definitions: definitions),
            [:]
        )
    }

    func testRefreshKeepsValidSelectionsAndIsIdempotent() {
        let definitions = [
            definition("genre", options: ["drama", "comedy"]),
            definition("year", options: ["2024"], dependsOn: "genre"),
        ]
        let current: [String: CustomJSONValue] = [
            "genre": .array([.string("drama"), .string("comedy")]),
            "year": .string("2024"),
        ]

        let once = BrowseView.retainValidFilterSelection(current, definitions: definitions)
        XCTAssertEqual(once, current)
        XCTAssertEqual(BrowseView.retainValidFilterSelection(once, definitions: definitions), once)
        XCTAssertEqual(BrowseView.retainValidFilterSelection([:], definitions: definitions), [:])
    }

    func testMissingFilterCapabilityIsNotAPersistentError() {
        XCTAssertNil(BrowseView.customFilterErrorMessage(
            ApiError("媒体源 src 没有筛选能力")
        ))
        XCTAssertEqual(
            BrowseView.customFilterErrorMessage(ApiError("网络读取失败")),
            "网络读取失败"
        )
    }
}
