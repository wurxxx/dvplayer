import XCTest
@testable import DvPlayer

/// 保存纳入替换的判据守卫：没选替换文件维持名称 / 代理语义；选了未校验
/// 先自动校验（校验与替换在同一次点击内串联完成）；已校验一步直接替换
/// （confirmChanges 恒 true，无确认门、无二次点击）。
final class CustomSourceSaveActionTests: XCTestCase {
    func testNoReplacementFileKeepsSourceFieldSave() {
        XCTAssertEqual(CustomSourceDraft.saveAction(hasReplacementFile: false,
                                                    staged: false),
                       .sourceFields)
        // 名称 / 代理语义与替换状态无关：没选文件时校验位不影响判据。
        XCTAssertEqual(CustomSourceDraft.saveAction(hasReplacementFile: false,
                                                    staged: true),
                       .sourceFields)
    }

    func testUnvalidatedFileValidatesBeforeReplacing() {
        // 未校验的第一击先校验；校验与替换在同一次点击内串联，不需要第二次。
        XCTAssertEqual(CustomSourceDraft.saveAction(hasReplacementFile: true,
                                                    staged: false),
                       .validateReplacement)
    }

    func testValidatedFileReplacesDirectlyWithoutConfirmGate() {
        // 已校验：一步直接替换，判据里不再有确认位——确认门已移除。
        XCTAssertEqual(CustomSourceDraft.saveAction(hasReplacementFile: true,
                                                    staged: true),
                       .applyReplacement)
    }
}