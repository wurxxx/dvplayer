import XCTest
import SwiftUI
import AppKit
import Metal
@testable import DvPlayer

/// 按钮禁用态压暗的渲染守卫：`.disabled(true)` 拦点击不拦外观，自定义
/// ButtonStyle 必须自己把禁用态压暗，否则「看着可点、点了没反应」。
/// 压暗 = 降整体不透明度；白底上合成后禁用态像素亮度必须高于启用态
/// （向白色靠拢），且幅度接近 0.45 的压暗档。
@MainActor
final class ButtonDisabledDimmingTests: XCTestCase {
    /// `ImageRenderer` 走 Metal 后端编着色器。非 Apple GPU（Intel Mac、
    /// CI 的 macos-15-intel runner）拿不到 `MTLDevice.architecture`，
    /// MTLLoader 会 `assert("Target device architecture is nil")` 直接
    /// SIGABRT 打死整个 xctest 进程——不是断言失败，跳不过去，只能提前跳过。
    private func skipUnlessMetalRenderingUsable() throws {
        guard let device = MTLCreateSystemDefaultDevice() else {
            throw XCTSkip("当前环境没有 Metal 设备，跳过离屏渲染校验")
        }
        guard device.architecture != nil else {
            throw XCTSkip("Metal 设备不报 architecture（Intel GPU / 无 GPU 的 runner），ImageRenderer 会 abort，跳过离屏渲染校验")
        }
    }

    private func renderPrimary(disabled: Bool) -> NSBitmapImageRep? {
        let view = Button("保存") {}
            .buttonStyle(PrimaryButtonStyle())
            .frame(width: 120, height: 40)
            .disabled(disabled)
            .padding(16)
            .background(Color.white)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 1
        guard let image = renderer.nsImage,
              let rep = NSBitmapImageRep(data: image.tiffRepresentation!) else {
            return nil
        }
        return rep
    }

    /// 按钮底色区域的平均亮度（避开居中的文字）。
    private func backgroundLuminance(_ rep: NSBitmapImageRep) -> CGFloat {
        // 扫描所有非白像素（按钮底色），避开纯白背景与描边文字之外的区域。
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

    func testDisabledPrimaryButtonRendersDimmerThanEnabled() throws {
        try skipUnlessMetalRenderingUsable()
        guard let enabled = renderPrimary(disabled: false),
              let disabled = renderPrimary(disabled: true) else {
            XCTFail("ImageRenderer 没渲出图")
            return
        }
        let enabledLum = backgroundLuminance(enabled)
        let disabledLum = backgroundLuminance(disabled)
        XCTAssertGreaterThan(enabledLum, 0)
        XCTAssertGreaterThan(disabledLum, enabledLum,
                             "禁用态（白底合成后）必须向白色靠拢：enabled=\(enabledLum) disabled=\(disabledLum)")
        // 压暗幅度接近 0.45 档：0.45 * 启用亮度 + 0.55 * 白 ≈ 禁用亮度，
        // 差值不足说明环境值没传进样式、压暗没生效。
        XCTAssertGreaterThan(disabledLum - enabledLum, 0.1,
                             "禁用态压暗幅度不足，环境值可能没传进样式")
    }
}