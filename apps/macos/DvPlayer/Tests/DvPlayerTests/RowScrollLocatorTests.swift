import XCTest
import AppKit

@testable import DvPlayer

/// RowScrollLocator 按帧吻合定位行滚动视图。
///
/// 旧找法上行到容器后按兄弟顺序取第一个横向可滚视图：首页多行被物化进同一个
/// 容器时，先命中的常是相邻行——点本行箭头滚的是上一行（Bug：横排行滚动按钮
/// 行错位）。这里钉住新行为：每个背景视图只认帧与自己吻合的那一行，兄弟顺序
/// 与物化先后不影响结果；没有吻合的行返回 nil，交给调用方重试。
final class RowScrollLocatorTests: XCTestCase {

    /// 造一行：横向 NSScrollView（doc 比 clip 宽）+ 与之同帧的背景视图，
    /// 都挂在同一容器下（模拟多行物化进同一 SwiftUI 容器的生产形态）。
    @MainActor
    private func makeRow(in container: NSView, y: CGFloat) -> (scroll: NSScrollView, background: NSView) {
        let scroll = NSScrollView(frame: NSRect(x: 0, y: y, width: 400, height: 100))
        scroll.hasHorizontalScroller = false
        scroll.hasVerticalScroller = false
        scroll.documentView = NSView(frame: NSRect(x: 0, y: 0, width: 900, height: 100))
        container.addSubview(scroll)
        // 背景视图与行滚动视图同帧（生产里 SwiftUI 就贴在同一帧上）。
        let background = NSView(frame: NSRect(x: 0, y: y, width: 400, height: 100))
        container.addSubview(background)
        return (scroll, background)
    }

    @MainActor
    func testEachBackgroundResolvesItsOwnRow() async throws {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 400),
                              styleMask: [.borderless, .resizable], backing: .buffered, defer: true)
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 400, height: 400))
        window.contentView = container

        // 故意打乱挂载顺序：最底层行的背景先挂，让「兄弟顺序第一个」永远不是本行。
        let bottom = makeRow(in: container, y: 40)
        let middle = makeRow(in: container, y: 160)
        let top = makeRow(in: container, y: 280)

        window.makeKeyAndOrderFront(nil)
        window.layoutIfNeeded()
        container.layoutSubtreeIfNeeded()

        XCTAssertEqual(RowScrollLocator.resolve(for: top.background), top.scroll,
                       "最上行的背景应认最上行的滚动视图")
        XCTAssertEqual(RowScrollLocator.resolve(for: middle.background), middle.scroll,
                       "中间行的背景应认中间行的滚动视图")
        XCTAssertEqual(RowScrollLocator.resolve(for: bottom.background), bottom.scroll,
                       "最底行的背景应认最底行的滚动视图")
    }

    @MainActor
    func testNonMatchingFrameResolvesNil() async throws {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 400),
                              styleMask: [.borderless, .resizable], backing: .buffered, defer: true)
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 400, height: 400))
        window.contentView = container
        _ = makeRow(in: container, y: 40)

        // 与任何行都不吻合的视图（贴着窗口顶部、行在底部）：找不到就返回 nil，
        // 调用方按原逻辑重试——不能错拿相邻行。
        let stray = NSView(frame: NSRect(x: 0, y: 300, width: 400, height: 100))
        container.addSubview(stray)

        window.makeKeyAndOrderFront(nil)
        window.layoutIfNeeded()
        container.layoutSubtreeIfNeeded()

        XCTAssertNil(RowScrollLocator.resolve(for: stray),
                     "没有帧吻合的行时应返回 nil，不错拿相邻行")
    }
}