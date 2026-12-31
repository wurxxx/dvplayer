import XCTest
import SwiftUI
import AppKit
@testable import DvPlayer

/// 按钮 hover 高亮的渲染守卫：悬停整颗按钮提亮（白色叠层），禁用态悬停也
/// 不亮——hover 反馈承诺可点，禁用按钮点不了，压暗禁用态已足够表意。
@MainActor
final class ButtonHoverHighlightTests: XCTestCase {
    func testHoverOpacityGatedByEnabled() {
        XCTAssertEqual(ButtonHoverHighlight.opacity(hovering: false, enabled: true), 0)
        XCTAssertEqual(ButtonHoverHighlight.opacity(hovering: true, enabled: false), 0)
        XCTAssertGreaterThan(ButtonHoverHighlight.opacity(hovering: true, enabled: true), 0)
    }

    private func render(hovering: Bool, enabled: Bool) -> NSBitmapImageRep? {
        let view = ZStack {
            RoundedRectangle(cornerRadius: 8)
                .fill(Theme.accent)
                .frame(width: 120, height: 40)
            ButtonHoverHighlight(hovering: hovering, enabled: enabled, cornerRadius: 8)
                .frame(width: 120, height: 40)
        }
        .padding(16)
        .background(Color.white)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 1
        guard let image = renderer.nsImage else { return nil }
        return NSBitmapImageRep(data: image.tiffRepresentation!)
    }

    /// 非白像素（按钮底色）的平均亮度。
    private func luminance(_ rep: NSBitmapImageRep) -> CGFloat {
        var total: CGFloat = 0
        var count: CGFloat = 0
        for y in 0..<rep.pixelsHigh {
            for x in 0..<rep.pixelsWide {
                guard let color = rep.colorAt(x: x, y: y) else { continue }
                let lum = 0.299 * color.redComponent
                    + 0.587 * color.greenComponent
                    + 0.114 * color.blueComponent
                if lum < 0.98 {
                    total += lum
                    count += 1
                }
            }
        }
        return count > 0 ? total / count : -1
    }

    func testHoveredRenderIsBrighterThanIdle() {
        guard let idle = render(hovering: false, enabled: true),
              let hovered = render(hovering: true, enabled: true) else {
            XCTFail("ImageRenderer 没渲出图")
            return
        }
        XCTAssertGreaterThan(luminance(hovered), luminance(idle),
                             "悬停态必须比静止态亮")
    }

    func testDisabledNeverHighlightsEvenWhenHovered() {
        guard let idle = render(hovering: false, enabled: true),
              let disabledHovered = render(hovering: true, enabled: false) else {
            XCTFail("ImageRenderer 没渲出图")
            return
        }
        XCTAssertEqual(luminance(disabledHovered), luminance(idle), accuracy: 0.01,
                       "禁用态悬停不得高亮")
    }
}