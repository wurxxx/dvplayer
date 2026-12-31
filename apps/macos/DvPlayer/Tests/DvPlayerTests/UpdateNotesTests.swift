import XCTest
@testable import DvPlayer

/// 更新弹层里的说明排版：Release 正文是 markdown，弹层只做轻量解析
/// （分组标题 / 列表项 / 去掉重复的「更新内容」标题），与 Android 同口径。
final class UpdateNotesTests: XCTestCase {
    func testStripsMarkdownAndKeepsHeadings() {
        let raw = """
            ## 更新内容

            ### 播放

            - 播放页弹出层玻璃化
            - 音轨 / 字幕按轨道表补语言

            ### 界面

            - 修 SDR 整体偏亮

            ---

            感谢使用
            """
        let lines = UpdateNotes.parse(raw)
        XCTAssertEqual(lines.map(\.text), [
            "播放",
            "播放页弹出层玻璃化",
            "音轨 / 字幕按轨道表补语言",
            "界面",
            "修 SDR 整体偏亮",
            "感谢使用",
        ])
        XCTAssertEqual(lines.map(\.heading),
                       [true, false, false, true, false, false])
    }

    func testIndentedSoftLineJoinsPreviousItem() {
        let raw = """
            - 播放：mpv 内核硬解，HDR / Dolby Vision 按设备能力路由；手势调进度与音量，
              双击暂停，长按 2 倍速；音轨 / 字幕 / 选集 / 定时关闭面板
            - 观看记录与续播：进度回写服务器
            """
        let lines = UpdateNotes.parse(raw)
        XCTAssertEqual(lines.count, 2)
        XCTAssertEqual(lines[0].text,
                       "播放：mpv 内核硬解，HDR / Dolby Vision 按设备能力路由；手势调进度与音量，双击暂停，长按 2 倍速；音轨 / 字幕 / 选集 / 定时关闭面板")
        XCTAssertEqual(lines[1].text, "观看记录与续播：进度回写服务器")
    }

    func testSoftLineJoinOnlyAddsSpaceBetweenAsciiWords() {
        let raw = """
            - 显示给用
              户
            - uses the
              player
            """
        let lines = UpdateNotes.parse(raw)
        XCTAssertEqual(lines[0].text, "显示给用户")
        XCTAssertEqual(lines[1].text, "uses the player")
    }

    func testDoesNotSwallowFirstLineWithoutTitle() {
        let lines = UpdateNotes.parse("- 只修了一个问题")
        XCTAssertEqual(lines.count, 1)
        XCTAssertEqual(lines[0].text, "只修了一个问题")
        XCTAssertFalse(lines[0].heading)
    }

    func testLimitsLineCount() {
        let raw = (1...60).map { "- 第 \($0) 行" }.joined(separator: "\n")
        XCTAssertEqual(UpdateNotes.parse(raw).count, 40)
        XCTAssertEqual(UpdateNotes.parse(raw, maxLines: 8).count, 8)
    }

    func testEmptyBodyProducesNoLines() {
        XCTAssertTrue(UpdateNotes.parse("").isEmpty)
        XCTAssertTrue(UpdateNotes.parse("\n\n---\n\n").isEmpty)
        XCTAssertTrue(UpdateNotes.parse(nil).isEmpty)
    }
}
