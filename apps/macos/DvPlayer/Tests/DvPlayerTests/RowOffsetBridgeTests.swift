import XCTest
import AppKit

@testable import DvPlayer

/// RowOffsetBridge 的报回链路：clip 横向偏移 → onScroll 报回 (x, maxX)。
///
/// 首页行改 LazyHStack 后，箭头翻页 / 端点显隐的 index 同步全靠这条报回。
/// 本测试钉住两件事：
///  1. 桥能在层级里认出行自己的横向 NSScrollView，并算对 maxX（doc 宽 - clip 宽）；
///  2. report() 读的是 clip 的**当前**偏移——把偏移推走再让桥重新挂载，
///     `.initial` 重报的就是推走之后的值（即「偏移同步」的读端）。
///
/// 说明：XCTest 环境里 clip bounds 的 KVO `.new` 异步通知不投递——连普通
/// NSView 的 bounds KVO 都不触发，属测试环境限制。KVO 挂载与报回逻辑是既有
/// 实现，真实滚动里的自动报回由它负责；这里用「重新挂载触发 `.initial`」
/// 等价验证 report() 读的是实时偏移。
final class RowOffsetBridgeTests: XCTestCase {

    @MainActor
    func testReportsCurrentHorizontalOffset() async throws {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 200, height: 100),
                              styleMask: [.borderless, .resizable], backing: .buffered, defer: true)
        // 生产形态：行滚动视图与背景视图是同一容器里的兄弟，背景与行同帧。
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 200, height: 100))
        window.contentView = container
        let scroll = NSScrollView(frame: NSRect(x: 0, y: 0, width: 200, height: 100))
        scroll.hasHorizontalScroller = false
        scroll.hasVerticalScroller = false
        scroll.autoresizingMask = [.width, .height]
        // documentView 比 clip 宽：才是「能横滚」的行。maxX 应为 1000 - 200 = 800。
        let doc = NSView(frame: NSRect(x: 0, y: 0, width: 1000, height: 100))
        scroll.documentView = doc
        container.addSubview(scroll)

        // 让 clip / document 的尺寸真正落定（离屏窗口不会自动布局）。
        window.makeKeyAndOrderFront(nil)
        window.layoutIfNeeded()
        scroll.layoutSubtreeIfNeeded()

        // 桥与行滚动视图同帧挂在一起（生产里它是行的背景视图），
        // rowScroll 经 RowScrollLocator 按帧吻合找行。
        let bridge = RowOffsetView(frame: NSRect(x: 0, y: 0, width: 200, height: 100))
        var reports: [(CGFloat, CGFloat)] = []
        bridge.onScroll = { x, mx in reports.append((x, mx)) }
        container.addSubview(bridge)

        // 首次挂载：attach 找到横滚，`.initial` 报一次当前偏移（此时为 0）。
        try? await Task.sleep(nanoseconds: 600_000_000)
        XCTAssertEqual(reports.last?.0, 0, "挂载首报应报当前偏移 0")
        XCTAssertEqual(reports.last?.1, 800, "maxX = doc 宽 1000 - clip 宽 200 = 800")

        // 把横向偏移推到 300（真实滚动会改 clip bounds；这里直接推，
        // 因为本环境 KVO `.new` 异步通知不投递，见类注释）。
        scroll.contentView.scroll(to: NSPoint(x: 300, y: 0))
        XCTAssertEqual(scroll.contentView.bounds.origin.x, 300, "clip 偏移应已推到 300")

        // 让桥重新挂载：移出再移回视图树，viewDidMoveToWindow 重新 attach，
        // `.initial` 重报——读到的应是推走之后的 300，证明报回的是实时偏移。
        bridge.removeFromSuperview()
        container.addSubview(bridge)
        try? await Task.sleep(nanoseconds: 600_000_000)

        XCTAssertEqual(reports.last?.0, 300, "重新挂载后应报回实时偏移 300")
        XCTAssertEqual(reports.last?.1, 800, "maxX 仍为 800")
    }
}