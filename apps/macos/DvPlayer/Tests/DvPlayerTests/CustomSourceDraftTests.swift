import XCTest
@testable import DvCore
@testable import DvPlayer

/// 自定义源管理页统一保存的草稿合并：基准必须是设置里的最新配置，
/// 名称与代理一次写入——保存一个字段不能把另一个字段（或别处保存的改动）
/// 用弹层打开时的旧快照冲回去。
final class CustomSourceDraftTests: XCTestCase {
    private func source(name: String, proxy: String? = nil) -> SourceConfig {
        SourceConfig(id: "cs-1", name: name, kind: "custom", base: "asset-1", proxy: proxy)
    }

    func testMergedWritesBothFieldsOntoLatest() {
        let latest = source(name: "旧名字", proxy: "http://127.0.0.1:7890")
        let merged = CustomSourceDraft.merged(latest, name: "  新名字  ",
                                              proxy: " http://127.0.0.1:8888 ")
        XCTAssertEqual(merged.name, "新名字")
        XCTAssertEqual(merged.proxy, "http://127.0.0.1:8888")
        // 其余字段保持最新配置的值。
        XCTAssertEqual(merged.id, "cs-1")
        XCTAssertEqual(merged.kind, "custom")
        XCTAssertEqual(merged.base, "asset-1")
    }

    func testMergedKeepsLatestValueOfUntouchedField() {
        // 回归守卫：旧实现每个字段单独拿弹层旧快照构造，保存代理会把名称
        // 冲回旧值（保存名称反之）。基准是最新配置时，未改动的字段不丢。
        let latest = source(name: "别处改过的名字", proxy: "http://127.0.0.1:7890")
        let merged = CustomSourceDraft.merged(latest, name: "别处改过的名字",
                                              proxy: "http://127.0.0.1:8888")
        XCTAssertEqual(merged.name, "别处改过的名字")
        XCTAssertEqual(merged.proxy, "http://127.0.0.1:8888")

        let both = CustomSourceDraft.merged(latest, name: "新名字", proxy: "")
        XCTAssertEqual(both.name, "新名字")
        XCTAssertEqual(both.proxy, "")
    }

    func testHasChangesIgnoresWhitespaceAndTreatsNilProxyAsEmpty() {
        let latest = source(name: "名字")
        XCTAssertFalse(CustomSourceDraft.hasChanges(latest, name: " 名字 ", proxy: "   "))
        XCTAssertTrue(CustomSourceDraft.hasChanges(latest, name: "名字",
                                                   proxy: "http://127.0.0.1:7890"))
        XCTAssertTrue(CustomSourceDraft.hasChanges(latest, name: "别的名字", proxy: ""))

        let withProxy = source(name: "名字", proxy: "http://127.0.0.1:7890")
        XCTAssertFalse(CustomSourceDraft.hasChanges(withProxy, name: "名字",
                                                    proxy: " http://127.0.0.1:7890 "))
        XCTAssertTrue(CustomSourceDraft.hasChanges(withProxy, name: "名字", proxy: ""))
    }

    func testCanSaveRequiresIdleNonBlankNameAndDiff() {
        let latest = source(name: "名字")
        // 忙时一律不启用（保存进行中 / 其它操作占用）。
        XCTAssertFalse(CustomSourceDraft.canSave(busy: true, latest: latest,
                                                 name: "新名字", proxy: ""))
        // 名称去空白后为空：即便代理有差异也不启用（名称是唯一必填项）。
        XCTAssertFalse(CustomSourceDraft.canSave(busy: false, latest: latest,
                                                 name: "   ", proxy: "http://127.0.0.1:7890"))
        // 与最新配置无差异（含首尾空白差异、nil / 空代理等价）：不启用。
        XCTAssertFalse(CustomSourceDraft.canSave(busy: false, latest: latest,
                                                 name: " 名字 ", proxy: "  "))
        // 名称或代理有差异：启用。
        XCTAssertTrue(CustomSourceDraft.canSave(busy: false, latest: latest,
                                                name: "新名字", proxy: ""))
        XCTAssertTrue(CustomSourceDraft.canSave(busy: false, latest: latest,
                                                name: "名字", proxy: "http://127.0.0.1:7890"))
    }

    func testCanSaveUsesSameBaselineAsSaveGate() {
        // 回归守卫：按钮启停（canSave）与保存落笔前的复核（hasChanges）必须
        // 同一基准、同一口径——启用态点下去一定写得进去，杜绝「看着可点、
        // 点了没反应」；没启用时也不该有可保存的差异。
        let latest = source(name: "别处改过的名字", proxy: "http://127.0.0.1:7890")
        let samples: [(String, String)] = [
            ("别处改过的名字", "http://127.0.0.1:7890"),
            (" 别处改过的名字 ", " http://127.0.0.1:7890 "),
            ("新名字", ""),
            ("别处改过的名字", ""),
            ("   ", "http://127.0.0.1:8888"),
        ]
        for (name, proxy) in samples {
            let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
            let expected = !trimmedName.isEmpty
                && CustomSourceDraft.hasChanges(latest, name: name, proxy: proxy)
            XCTAssertEqual(CustomSourceDraft.canSave(busy: false, latest: latest,
                                                     name: name, proxy: proxy),
                           expected,
                           "canSave 与 hasChanges 口径不一致：\(name) / \(proxy)")
        }
    }
}
