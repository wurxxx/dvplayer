import SwiftUI
import AppKit

// 色板与字号照 docs/UI-DESIGN.md（和 Windows 的 AppTheme.xaml 同一套）。
//
// 深浅两套值都由 AppKit 的动态颜色提供：切 `NSApp.appearance` 之后，
// AppKit 在下一次绘制时按当前外观重新解析，SwiftUI 不用把颜色搬进 state。
// 播放窗固定深色（PlayerWindow 自己设 darkAqua），所以那边的颜色不跟主题走。
enum Theme {
    // MARK: - 色板

    /// 深浅两套值。`darkAlpha` / `lightAlpha` 用来表达「白 18% / 黑 8%」这类叠层。
    private static func dyn(_ dark: UInt32, _ light: UInt32,
                            darkAlpha: Double = 1, lightAlpha: Double = 1) -> Color {
        Color(nsColor: NSColor(name: nil) { appearance in
            let isDark = appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
            return isDark ? NSColor(hex: dark, alpha: darkAlpha)
                          : NSColor(hex: light, alpha: lightAlpha)
        })
    }

    /// 主题色是动态的：每次解析都读当前预设，换颜色后重绘就生效。
    private static func accentColor(_ make: @escaping (NSColor, Bool) -> NSColor) -> Color {
        Color(nsColor: NSColor(name: nil) { appearance in
            let light = appearance.bestMatch(from: [.darkAqua, .aqua]) == .aqua
            return make(AccentSettings.effectiveFill, light)
        })
    }

    /// 换主题色后让已经画出来的内容重新解析动态色。
    static func refreshWindows() {
        for window in NSApp.windows {
            if let content = window.contentView { markDirty(content) }
        }
    }

    private static func markDirty(_ view: NSView) {
        view.needsDisplay = true
        for sub in view.subviews { markDirty(sub) }
    }

    static let bg = dyn(0x0B0B0D, 0xF2F1EC)
    static let sidebar = dyn(0x17171D, 0xFBFBFD)
    static let surface = dyn(0x15151A, 0xFCFBF7)
    static let surfaceHover = dyn(0x1F1F26, 0xEFEEE7)
    static let line = dyn(0x3B3B49, 0xD7DBE2)
    static let text = dyn(0xF5F5F8, 0x171A20)
    static let muted = dyn(0xBDBDCB, 0x4B5361)
    static let faint = dyn(0x9696A4, 0x667080)
    /// 强调色**填充**（按钮、进度条、开关）：用户在设置里选，默认琥珀。
    static let accent = accentColor { fill, _ in fill }
    /// 强调色当**文字 / 图标 / 描边**：浅色下压暗，深色下提亮。
    static let accentInk = accentColor { fill, light in AccentPalette.ink(fill, light: light) }
    /// 强调色**填充上的文字**（按钮 / 徽章）：深字 / 白字取对比度更高的那个。
    static let onAccent = accentColor { fill, _ in AccentPalette.onFill(fill) }
    /// v3 主按钮：深色外观白底黑字、浅色外观黑底白字（克制风，品牌黄只留进度/选中）。
    static let inkButton = dyn(0xFFFFFF, 0x171A20)
    static let inkButtonFg = dyn(0x171A20, 0xFAFAFC)
    static let danger = dyn(0xFF6B6B, 0xC8261B)
    static let success = dyn(0x4ADE80, 0x15803D)
    /// 压在图上用的绿（「在库」角标）：底是半透明黑，浅色的深绿读不清，
    /// 两套都用亮绿，和 Windows 的 `SuccessOnImageBrush` 一致。
    static let successOnImage = dyn(0x4ADE80, 0x4ADE80)

    /// 强调色的浅底块（选中段、当前季），文字配 `accentInk`。
    static let accentSoft = accentColor { fill, light in AccentPalette.soft(fill, light: light) }

    // 叠层：深色下是白 alpha，浅色下换成黑 alpha。
    static let chip = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.18, lightAlpha: 0.08)
    static let hairline = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.08, lightAlpha: 0.09)
    /// 悬停底：比选中弱一档。选中块一律用 `accentSoft` + `accentInk`。
    static let navHover = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.04, lightAlpha: 0.055)
    /// 开关关闭态的轨道（和 Windows 的 SwitchTrackBrush 一致）。
    /// 旋钮一律白色，开启态用 accent 填充，见 DvSwitchStyle。
    static let switchTrack = dyn(0x3A3A46, 0xCDD2DA)
    /// 浮在图片上的分段条 / 胶囊底。
    static let glassPanel = dyn(0x000000, 0xFFFFFF, darkAlpha: 0.45, lightAlpha: 0.82)
    /// 轮播圆点。
    static let dotActive = dyn(0xFFFFFF, 0x171A20, darkAlpha: 0.90, lightAlpha: 0.85)
    static let dotIdle = dyn(0xFFFFFF, 0x171A20, darkAlpha: 0.35, lightAlpha: 0.35)
    /// 侧栏遮罩：深色压暗，浅色提亮（毛玻璃取到的画面偏亮时白字要能读）。
    static let sidebarVeil = dyn(0x121118, 0xFFFFFF, darkAlpha: 0.22, lightAlpha: 0.45)
    /// 滚动条滑块三档（静止 / 悬停 / 拖动）。
    static let scrollThumb = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.22, lightAlpha: 0.24)
    static let scrollThumbHover = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.34, lightAlpha: 0.36)
    static let scrollThumbDrag = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.46, lightAlpha: 0.48)
    /// 顶栏 / 侧栏上的图标默认色（比 faint 再低一档）。
    static let iconIdle = dyn(0x4A4A52, 0xB3B8C2)

    // MARK: - v2 令牌（2026-11-30 UI 重设计，见 docs/UI-DESIGN.md v2）

    /// 「悬浮功能层」（图标导航栏、钉住展开面板、源切换弹层）压在同源镜像
    /// 副本上的色调。深色 58% / 浅色 78%，对应 Windows `GlassBrush`。
    /// 透出内容靠背景延展层（等价 macOS 26 的镜像模糊）；
    /// 系统关闭透明效果时回退 `sidebar` 实色。
    static let glass = dyn(0x17171D, 0xFBFBFD, darkAlpha: 0.58, lightAlpha: 0.86)
    /// 玻璃层的 1px 发丝亮边（深色白 10% / 浅色黑 7%）。
    static let glassStroke = dyn(0xFFFFFF, 0x000000, darkAlpha: 0.10, lightAlpha: 0.07)

    /// 跟随主题的浮层菜单底（源切换弹层）：弹层浮在首页 Hero 上、
    /// 不压在播放器画面上，必须跟浅 / 深主题走（2026-12-11 Owner 真机反馈：
    /// 浅色模式下弹层还是写死深色面板，菜单文字几乎不可读）。
    /// 深色值沿用旧 `onImagePanelBg` 原值，深色观感不变；浅色值近白
    /// 半透明面，配 `Theme.text` 深字读得清。
    static let menuPanel = dyn(0x141419, 0xFCFBF7, darkAlpha: 0.96, lightAlpha: 0.96)

    /// 压在海报 / 大图 / 播放器上的文字、角标、遮罩、轨道：双外观同值，
    /// 不跟主题走（规范 §1「压在图上的东西固定白色」）。对应 Windows `OnImage*Brush`。
    static let onImageText = Color(hex: 0xFFFFFF, alpha: 0.95)
    static let onImageSecondary = Color(hex: 0xFFFFFF, alpha: 0.80)
    static let onImageFaint = Color(hex: 0xFFFFFF, alpha: 0.62)
    static let onImageBadgeBg = Color(hex: 0x000000, alpha: 0.66)
    static let onImagePillBg = Color(hex: 0x000000, alpha: 0.40)
    /// 播放器右侧面板底（原先三处硬编码 0x141419@0.96 收进这里）。
    static let onImagePanelBg = Color(hex: 0x141419, alpha: 0.96)
    static let onImageHover = Color(hex: 0xFFFFFF, alpha: 0.14)
    static let onImageStroke = Color(hex: 0xFFFFFF, alpha: 0.18)
    /// 进度条三层：未观看轨道 / 已缓冲（65% 是两端统一值）。
    static let onImageTrack = Color(hex: 0xFFFFFF, alpha: 0.24)
    static let onImageBuffer = Color(hex: 0xFFFFFF, alpha: 0.65)

    // 圆角四档（清缴目标：代码里不再出现 7 / 8 / 4 / 2 / 1.5）。
    /// 大卡片：设置面板、服务器卡、聚焦横幅。v2 从 12 提到 14。
    static let radiusCard: CGFloat = 14
    /// 海报 / 封面缩略图。v2 从 10 提到 12。
    static let radiusPoster: CGFloat = 12
    /// 按钮 / 输入框 / 下拉 / 分段。
    static let radiusControl: CGFloat = 9
    /// 小角标（时长、在库、4K）。v2 从 5 提到 6。
    static let radiusBadge: CGFloat = 6

    // 结构与间距（v3：默认收起的导航 + ☰ 胶囊）。
    /// 展开面板宽度（v3：216 → 224，8pt 网格）。
    static let railExpandedWidth: CGFloat = 224
    /// 顶栏 / 详情返回钮在收起态给导航胶囊让出的左边距。
    /// （2026-12-11 Owner 定稿：详情态胶囊不挪位，返回钮让到它右边
    /// 同一行；正文 / 标题不让，见 `AppState.immersiveLeading`。）
    static let pillReservedLeading: CGFloat = 144
    /// 导航展开 / 收起的 spring（1.28 轻微过冲，推挤有弹性）。
    static let navSpring: Animation = .timingCurve(0.34, 1.28, 0.5, 1, duration: 0.42)
    /// 页面左右边距（v2：32 → 40，8pt 网格）。
    static let pageMargin: CGFloat = 40
    /// 区块之间距离（v2：24 → 32）。
    static let sectionGap: CGFloat = 32
    /// 顶栏高度（源胶囊 + 全局搜索所在的一行）。
    static let topBarHeight: CGFloat = 52
    // 正文左内边距不再是常量：展开 / 收起两种状态不一样，
    // 走 `AppState.contentLeading`（展开 = 224 + pageMargin，收起 = pageMargin）。
}

extension NSColor {
    convenience init(hex: UInt32, alpha: Double = 1) {
        self.init(srgbRed: Double((hex >> 16) & 0xFF) / 255,
                  green: Double((hex >> 8) & 0xFF) / 255,
                  blue: Double(hex & 0xFF) / 255,
                  alpha: alpha)
    }
}

extension Color {
    init(hex: UInt32, alpha: Double = 1) {
        self.init(.sRGB,
                  red: Double((hex >> 16) & 0xFF) / 255,
                  green: Double((hex >> 8) & 0xFF) / 255,
                  blue: Double(hex & 0xFF) / 255,
                  opacity: alpha)
    }
}

// MARK: - 文字

struct PageTitle: View {
    let text: String
    var size: CGFloat = 27

    var body: some View {
        Text(text)
            .font(.system(size: size, weight: .semibold))
            .foregroundStyle(Theme.text)
            .lineLimit(1)
            .truncationMode(.tail)
    }
}

struct SectionTitle: View {
    let text: String
    var trailing: String?
    /// 有动作时 trailing 变成可点区域，并在数量后面补一个 ›（和 Windows 的「数量 ›」一致）。
    var onTrailingTap: (() -> Void)? = nil

    var body: some View {
        HStack(alignment: .bottom) {
            Text(text)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Spacer(minLength: 8)
            if let trailing, !trailing.isEmpty {
                // 数量和标题只差一档：以前这里 11.5pt，比 16pt 的标题小了整整
                // 两级，看着像漏了样式（用户反馈「右侧字体太小」）。
                // 可点 / 不可点两条分支也用同一套字号，不再一个 13 一个 11.5。
                if let onTrailingTap {
                    Button(action: onTrailingTap) {
                        HStack(spacing: 4) {
                            Text(trailing)
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.muted)
                            Text("›")
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.faint)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .help("查看全部")
                } else {
                    Text(trailing)
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.muted)
                }
            }
        }
    }
}

struct Caption: View {
    let text: String
    var size: CGFloat = 12.5

    var body: some View {
        Text(text)
            .font(.system(size: size))
            .foregroundStyle(Theme.faint)
    }
}

/// 一行小标签（分辨率、编码、动态范围）。
struct Chip: View {
    let text: String
    var tint: Color = Theme.chip
    /// 前景色：铺在沉浸大图上时要传亮色，默认是普通页面上的灰。
    var ink: Color = Theme.muted

    var body: some View {
        Text(text)
            .font(.system(size: 12.5))
            .foregroundStyle(ink)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(tint, in: RoundedRectangle(cornerRadius: 5))
    }
}

// MARK: - 容器

struct SurfaceCard<Content: View>: View {
    var padding: CGFloat = 18
    @ViewBuilder var content: Content

    var body: some View {
        content
            .padding(padding)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
    }
}

/// 主按钮（琥珀底黑字）。
struct PrimaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13.5, weight: .semibold))
            .foregroundStyle(Theme.onAccent)
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .background(Theme.accent.opacity(configuration.isPressed ? 0.8 : 1),
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
    }
}

/// 次级按钮（描边）。
struct SecondaryButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13.5))
            .foregroundStyle(Theme.text)
            .padding(.horizontal, 14)
            .padding(.vertical, 7)
            // 半透明：详情页背后是模糊大图，实底按钮会变成一块黑胶布。
            // 深色页面上半透明看着和不透明几乎一样，不影响其它页面。
            .background(Theme.surface.opacity(configuration.isPressed ? 0.7 : 0.55),
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(Theme.hairline, lineWidth: 1)
            )
    }
}

/// 危险操作（删除 / 清空）：红色实底，和 Windows 的 DangerButton 一致。
struct DangerButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13.5, weight: .semibold))
            .foregroundStyle(Color.white)
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .background(Color(hex: 0xC42B1C).opacity(configuration.isPressed ? 0.82 : 1),
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
    }
}

// MARK: - 输入

struct FieldLabel: View {
    let text: String

    var body: some View {
        Text(text)
            .font(.system(size: 12.5))
            .foregroundStyle(Theme.faint)
    }
}

struct InputField: View {
    let placeholder: String
    @Binding var text: String
    var secure: Bool = false
    /// 紧凑档：整框固定 34px 高（与右键菜单项 / Plex 下拉 / 顶部搜索框同档）。
    /// 只在添加 / 编辑服务器表单里打开；缺省 false 保持原有尺寸（上下内边距 8），
    /// 不影响设置页等其它调用点。字号 13.5、圆角 9 两档一致（item 274）。
    var compact: Bool = false

    var body: some View {
        Group {
            if secure {
                SecureField(placeholder, text: $text)
            } else {
                TextField(placeholder, text: $text)
            }
        }
        .textFieldStyle(.plain)
        .font(.system(size: 13.5))
        .foregroundStyle(Theme.text)
        .padding(.horizontal, 11)
        .padding(.vertical, compact ? 6 : 8)
        .frame(height: compact ? 34 : nil)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusControl)
                .stroke(Theme.line, lineWidth: 1)
        )
    }
}

/// 顶部搜索框（圆角深底 + 放大镜）。
///
/// 用 `NSSearchField` 而不是 SwiftUI 的 `TextField`：它整块（含放大镜）
/// 都能点进去输入，而 `TextField` 只认自己那一小块，点图标 / 内边距没反应。
/// 背景、圆角、描边还是 SwiftUI 画，视觉和别的控件一致。
struct SearchField: View {
    let placeholder: String
    @Binding var text: String
    var width: CGFloat? = nil

    var body: some View {
        SearchFieldControl(placeholder: placeholder, text: $text)
            .frame(width: width, height: 34)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(Theme.line, lineWidth: 1)
            )
    }
}

private struct SearchFieldControl: NSViewRepresentable {
    let placeholder: String
    @Binding var text: String

    /// 占位文字的样式。占位由 `SearchFieldCell` 自己居中绘制，不交给 cell。
    static func placeholderAttributed(for text: String) -> NSAttributedString {
        NSAttributedString(
            string: text,
            attributes: [
                .foregroundColor: NSColor(Theme.faint),
                .font: NSFont.systemFont(ofSize: 13.5),
            ]
        )
    }

    func makeNSView(context: Context) -> NSSearchField {
        let field = SearchTextField()
        // 换成自定义 cell：让光标和占位文字用同一块矩形。
        // 必须在设 font / placeholder 之前换，否则这些属性会留在旧 cell 上。
        let cell = SearchFieldCell()
        field.cell = cell
        // 换 cell 会把 NSControl 转发给 cell 的状态一起换掉：新 cell 的
        // isEditable / isSelectable 默认是 false，不显式打开的话输入框
        // 就变成只读、点不进去。
        field.isEditable = true
        field.isSelectable = true
        field.font = .systemFont(ofSize: 13.5)
        field.textColor = NSColor(Theme.text)
        // 占位文字**不设** field.placeholderAttributedString：NSSearchFieldCell
        // 会把它画在贴顶的位置，且设 nil 也拦不住（回退到内部 placeholderString）。
        // 交给 cell 自己保存、自己居中画。
        cell.myPlaceholder = Self.placeholderAttributed(for: placeholder)
        field.isBordered = false
        field.drawsBackground = false
        field.focusRingType = .none
        field.delegate = context.coordinator
        field.stringValue = text
        return field
    }

    func updateNSView(_ field: NSSearchField, context: Context) {
        context.coordinator.parent = self
        if field.stringValue != text { field.stringValue = text }
    }

    /// 让输入框撑满外层给的 34pt，而不是缩到 intrinsic 的 16pt。
    /// 否则视觉上是 34pt 的框，实际可点的只有中间一条 16pt，
    /// 点上下边缘没反应，看起来就是「点不进去」。
    func sizeThatFits(_ proposal: ProposedViewSize,
                      nsView: NSSearchField,
                      context: Context) -> CGSize? {
        CGSize(width: proposal.width ?? nsView.intrinsicContentSize.width,
               height: proposal.height ?? 34)
    }

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    final class Coordinator: NSObject, NSSearchFieldDelegate {
        var parent: SearchFieldControl

        init(_ parent: SearchFieldControl) { self.parent = parent }

        func controlTextDidChange(_ note: Notification) {
            guard let field = note.object as? NSSearchField else { return }
            parent.text = field.stringValue
        }
    }
}

/// 窗口不在前台时，第一次点击就直接进输入框（否则那一下只会激活窗口）。
private final class SearchTextField: NSSearchField {
    override func acceptsFirstMouse(for event: NSEvent?) -> Bool { true }
}

/// 让**光标**和占位文字落在同一块矩形里。
///
/// `NSSearchFieldCell` 在无边框时把占位文字画在 `searchTextRect`（已经给
/// 放大镜留出位置），但开始编辑时用的是整个 bounds，于是光标贴在左边框、
/// 文字却向右缩进约 26pt。
///
/// 覆盖公开的 `select(withFrame:in:editor:delegate:start:length:)`：它正是
/// AppKit 用来放置 field editor 的入口，把 frame 换成 `searchTextRect`
/// 光标就和占位文字对齐了。不用私有 selector——那个覆盖了根本不被调用。
private final class SearchFieldCell: NSSearchFieldCell {
    /// 自己保存一份占位文字，供 `drawInterior` 居中绘制。
    ///
    /// 不直接用 cell 的 `placeholderAttributedString`：`NSSearchFieldCell` 画它
    /// 时是贴顶的（实测文字中心 70，框中心 75），而且把属性设成 nil 也拦不住——
    /// 它会回退到内部的 `placeholderString` 再画一份。所以位置完全由这里接管。
    var myPlaceholder: NSAttributedString?

    /// 编辑中不画占位；未编辑时按墨迹范围垂直居中画。
    override func drawInterior(withFrame cellFrame: NSRect, in controlView: NSView) {
        // super 会画一份贴顶的占位：光把 placeholderAttributedString 设 nil
        // 拦不住，它会回退到 placeholderString 再画一份（实测多出的灰色文字
        // 中心比正确位置高 9pt）。两个一起清掉，位置交给下面自己算。
        let savedAttr = placeholderAttributedString
        let savedString = placeholderString
        placeholderAttributedString = nil
        placeholderString = ""

        super.drawInterior(withFrame: cellFrame, in: controlView)

        placeholderAttributedString = savedAttr
        placeholderString = savedString

        // 进入编辑态就不画占位。
        //
        // 注意：**这比原生 NSSearchField 更激进**。原生在「聚焦但内容为空」时
        // 仍显示占位（实测过），只在真正有内容/组字时隐藏。这里选择聚焦即隐藏，
        // 因为按内容判断会在输入法上翻车：
        //   - 系统拼音组字时 stringValue 已经是「是」，天然不重叠；
        //   - 但第三方输入法（搜狗 / 微信）组字时 stringValue 仍为空串，
        //     只看 stringValue 就会把占位画出来，压在候选字上。
        // 逐个探测输入法的 marked text / editor.string 又漏得没完。聚焦即隐藏
        // 不依赖任何输入法状态，代价是「点进去还没打字时看不到提示文字」。
        guard let field = controlView as? NSTextField,
              field.currentEditor() == nil else { return }

        guard let placeholder = myPlaceholder,
              field.stringValue.isEmpty else { return }

        let text = searchTextRect(forBounds: cellFrame)
        // 墨迹范围：boundingRect 返回的高度和 origin.y 都是相对基线盒的，
        // 直接用它的 height 居中，不要减 origin.y（那会把偏移抵消掉）。
        let ink = placeholder.boundingRect(
            with: NSSize(width: text.width, height: .greatestFiniteMagnitude),
            options: [.usesLineFragmentOrigin])
        let y = text.origin.y + (text.height - ink.height) / 2
        placeholder.draw(at: NSPoint(x: text.origin.x, y: y))
    }

    override func select(withFrame rect: NSRect, in view: NSView,
                         editor textObj: NSText, delegate: Any?,
                         start selStart: Int, length selLength: Int) {
        let text = searchTextRect(forBounds: rect)

        // 高度必须用**文字行高**并垂直居中，不能用整个 rect.height：
        // field editor 从 frame 顶部开始排文字，给它 34pt 高就会把光标顶到
        // 框的上边缘（实测光标 y 59..72，框是 57..93）。
        let font = self.font ?? NSFont.systemFont(ofSize: 13.5)
        let lineHeight = ceil(font.ascender - font.descender + font.leading)
        let frame = NSRect(x: text.origin.x,
                           y: rect.origin.y + (rect.height - lineHeight) / 2,
                           // 宽度必须止于 searchTextRect 的右边界，不能用
                           // rect.maxX：清除按钮在 398..420，编辑区伸到 424
                           // 就会盖住它，点 x 变成点进编辑器，按钮收不到事件。
                           width: max(0, text.width),
                           height: lineHeight)
        super.select(withFrame: frame, in: view, editor: textObj,
                     delegate: delegate, start: selStart, length: selLength)
    }
}
