import SwiftUI
import AppKit

/// 视差偏移广播的门控判定（纯函数）：新偏移要不要广播给观察者。
///
/// 首页 hero 视差里，`offset >= cutoff`（cutoff = 横幅高度 + 内容块顶部间距）后
/// 横幅已被不透明内容块完全盖住，偏移再变也不产生任何视觉变化；若继续广播，
/// 视差子树每帧被标脏重估，白白拖慢滚动（暖缓存压测里 AG 重估占 busy 84%+）。
/// 这里把「已盖住」区间的广播跳掉；已发布值或新值任一落回 cutoff 内（横幅重新
/// 可见）就恢复广播，偏移继续跟踪——边界两侧渲染值连续，不会出现跳变。
///
/// `cutoff <= 0` 表示不门控（总是广播），未启用视差的页面保持原行为。
enum ParallaxOffsetGate {
    static func shouldPublish(newOffset: CGFloat, publishedOffset: CGFloat, cutoff: CGFloat) -> Bool {
        guard cutoff > 0 else { return true }
        return publishedOffset < cutoff || newOffset < cutoff
    }
}

/// 页面滚动的度量：内容高度 / 滚动偏移由 SwiftUI 侧量出来，右侧自绘的条读它。
///
/// 不用 `NSScrollView.documentView`：SwiftUI 的 `ScrollView` 里那个 view 的高度
/// 并不是内容真实高度（实测 1224×38，而网格实际有一千多高），系统滚动条
/// 因此也从不出现——这也是「滚动条一直看不见」的真正原因。
@MainActor
final class ScrollMetrics: ObservableObject {
    @Published private(set) var offset: CGFloat = 0
    @Published private(set) var contentHeight: CGFloat = 0
    @Published private(set) var viewportHeight: CGFloat = 0

    /// 视差门控阈值（见 `ParallaxOffsetGate`）：offset >= cutoff 后横幅被不透明
    /// 内容完全盖住，偏移变化不再有视觉意义，就停发 offset，让视差子树退出每帧
    /// 图重估。由宿主页面随横幅高度同步维护；<= 0（默认）不门控。
    var parallaxCutoff: CGFloat = 0

    weak var scrollView: NSScrollView?

    var scrollable: Bool { contentHeight > viewportHeight + 1 }

    /// 0 = 顶部，1 = 底部。
    var fraction: CGFloat {
        let maxOffset = max(contentHeight - viewportHeight, 1)
        return min(max(offset / maxOffset, 0), 1)
    }

    func update(offset: CGFloat, content: CGFloat, viewport: CGFloat) {
        if ParallaxOffsetGate.shouldPublish(newOffset: offset,
                                            publishedOffset: self.offset,
                                            cutoff: parallaxCutoff),
           abs(offset - self.offset) > 0.5 {
            self.offset = offset
        }
        if abs(content - contentHeight) > 0.5 { contentHeight = content }
        if abs(viewport - viewportHeight) > 0.5 { viewportHeight = viewport }
    }

    /// 点 / 拖右侧滚动条：直接滚到对应比例。
    func scroll(toFraction value: CGFloat) {
        guard let scroll = scrollView else { return }
        let clip = scroll.contentView
        let maxOffset = max(contentHeight - viewportHeight, 0)
        let target = min(max(value, 0), 1) * maxOffset
        clip.scroll(to: NSPoint(x: clip.bounds.origin.x, y: target))
        scroll.reflectScrolledClipView(clip)
    }
}

/// 页面滚动样式：系统 `ScrollView` 的 `NSScrollView` 会自己画一层底色
/// （深色主题下也是一块浅色），滚动条按设计隐藏。
struct ScrollStyler: NSViewRepresentable {
    var metrics: ScrollMetrics? = nil
    /// 页面滚动隐藏系统滚动条（要显示时由右侧自绘一条）；弹窗小卡片保留系统滚动条。
    var hidesScrollers: Bool = true

    func makeNSView(context: Context) -> NSView {
        let probe = ScrollStyleProbe(frame: .zero)
        probe.metrics = metrics
        probe.hidesScrollers = hidesScrollers
        probe.scheduleConfigure()
        return probe
    }

    func updateNSView(_ view: NSView, context: Context) {
        guard let probe = view as? ScrollStyleProbe else { return }
        probe.metrics = metrics
        probe.hidesScrollers = hidesScrollers
        probe.scheduleConfigure()
    }
}

/// 探针：向上找到包住内容的 `NSScrollView` 改样式，并把它的引用交给 `metrics`
/// （拖滚动条时要直接改它的 `contentView` 位置）。
///
/// 只在 `makeNSView` 里改一次不可靠（那时 NSScrollView 还没套上来），
/// 但也不能在 `layout()` 里无条件改——写属性会再触发一次布局，
/// 变成死循环，页面就画不出来。所以：只在值真的不同时才写。
private final class ScrollStyleProbe: NSView {
    weak var metrics: ScrollMetrics?
    var hidesScrollers = true

    /// 只是背景探针，不参与命中测试：它被 `background` 拉到整页大小，
    /// 默认实现会返回自己，把底下所有 SwiftUI 控件（返回按钮、首页的
    /// 「数量 ›」、海报卡）的点击全部吃掉。
    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        scheduleConfigure()
    }

    /// 视图层级是异步搭起来的，隔两拍再压一次就稳了。
    func scheduleConfigure() {
        configure()
        DispatchQueue.main.async { [weak self] in self?.configure() }
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.2) { [weak self] in self?.configure() }
    }

    func configure() {
        var node: NSView? = superview
        while let current = node {
            if let scroll = current as? NSScrollView {
                if scroll.drawsBackground { scroll.drawsBackground = false }
                if hidesScrollers {
                    // 系统滚动条一律藏掉；要显示时由右侧自绘的那条画。
                    if scroll.hasVerticalScroller { scroll.hasVerticalScroller = false }
                    if scroll.hasHorizontalScroller { scroll.hasHorizontalScroller = false }
                    // 只把 hasVerticalScroller 设成 false 不够：传统（legacy）滚动样式下
                    // NSScrollView 仍然给滚动条留 17pt，document 比 clip 窄一截，
                    // 页面右边就空出一条缝。overlay 样式不占宽度，但改完要重新
                    // tile 一次几何才会按新样式重算。
                    if scroll.scrollerStyle != .overlay {
                        scroll.scrollerStyle = .overlay
                        scroll.tile()
                    }
                    if scroll.autohidesScrollers != true { scroll.autohidesScrollers = true }
                    if scroll.verticalScrollElasticity != .allowed {
                        scroll.verticalScrollElasticity = .allowed
                    }
                    if scroll.horizontalScrollElasticity != .none {
                        scroll.horizontalScrollElasticity = .none
                    }
                }
                metrics?.scrollView = scroll
                break
            }
            node = current.superview
        }
    }
}

extension View {
    /// 透明底 + 隐藏系统滚动条（`metrics` 有值时右侧自绘一条）。
    func pageScrollBackground(metrics: ScrollMetrics? = nil) -> some View {
        background(ScrollStyler(metrics: metrics))
    }

    /// 只把系统 `ScrollView` 的底色清透明，保留系统滚动条（弹窗内小卡片用）。
    func transparentScrollBackground() -> some View {
        background(ScrollStyler(hidesScrollers: false))
    }
}

/// SwiftUI 侧量出来的滚动信息：内容从视口顶滚走了多少、内容总高。
private struct PageScrollReport: Equatable {
    var offset: CGFloat = 0
    var content: CGFloat = 0
}

private struct PageScrollMetricsKey: PreferenceKey {
    static let defaultValue = PageScrollReport()
    static func reduce(value: inout PageScrollReport, nextValue: () -> PageScrollReport) {
        let next = nextValue()
        if next.content > 0 { value = next }
    }
}

/// 页面级滚动容器：原生 `ScrollView` + 透明底 + 自绘滚动条。
struct PageScroll<Content: View>: View {
    var showsScroller = false
    @ViewBuilder var content: Content

    // 用 @State 而不是 @StateObject：滚动只该让右侧那条重算，
    // 不能让整页（ScrollView + 内容）跟着每次偏移变化重建。
    @State private var metrics = ScrollMetrics()

    private let space = "dv-page-scroll"

    var body: some View {
        GeometryReader { outer in
            ScrollView {
                content
                    // SwiftUI 的 ScrollView 会按系统的「传统滚动条」样式给内容
                    // 预留 17pt，document 比 clip 窄一截，页面右边就空出一条缝。
                    // 显式把内容宽度定成容器宽度，这条缝才没有。
                    .frame(width: outer.size.width, alignment: .topLeading)
                    .background {
                        // 只有要画右侧自绘条时才量。以前不画条的页面（首页）也挂着
                        // 一整套「全内容 GeometryReader 度量 + PreferenceKey 写回」，
                        // 每帧一次全内容度量与偏好传播，是暖缓存压测里每帧管线的主
                        // 成本（实测摘除后单程速率约 2 倍）；首页的滚动偏移改由
                        // `ScrollOffsetDriver` 从 AppKit clip bounds 直喂。
                        if showsScroller {
                            GeometryReader { inner in
                                Color.clear.preference(
                                    key: PageScrollMetricsKey.self,
                                    value: PageScrollReport(
                                        offset: -inner.frame(in: .named(space)).minY,
                                        content: inner.size.height
                                    )
                                )
                            }
                        }
                    }
                    .pageScrollBackground(metrics: showsScroller ? metrics : nil)
            }
            .coordinateSpace(name: space)
            .onPreferenceChange(PageScrollMetricsKey.self) { report in
                // 自绘条只在 showsScroller 时更新；别用本地 @State 把整个 ScrollView
                // 的 body 拖进每帧重建。
                if showsScroller {
                    metrics.update(offset: report.offset,
                                   content: report.content,
                                   viewport: outer.size.height)
                }
            }
        }
        .overlay(alignment: .trailing) {
            if showsScroller {
                PageScroller(metrics: metrics)
                    .padding(.trailing, 3)
                    .padding(.vertical, 4)
            }
        }
    }
}

/// AppKit 直喂桥：滚动视图 clip bounds 变化时把偏移喂给 `ScrollMetrics`，
/// 替代「内层 GeometryReader 度量 + PreferenceKey 写回」链路（见 PageScroll 注释）。
///
/// 事件源用 `NSView.boundsDidChangeNotification`（clip bounds）：实测滚动内部路径
/// 不触发 bounds 的 KVO，但这个通知每次滚动都发；不滚动时没有回调，不做每帧轮询。
/// 视图要挂在滚动内容里面（祖先链才找得到 NSScrollView），首页挂在内容 VStack 上。
struct ScrollOffsetDriver: NSViewRepresentable {
    var scroll: ScrollMetrics

    func makeNSView(context: Context) -> NSView {
        let v = ScrollOffsetDriverView(frame: .zero)
        v.scroll = scroll
        return v
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        (nsView as? ScrollOffsetDriverView)?.scroll = scroll
    }
}

final class ScrollOffsetDriverView: NSView {
    weak var scroll: ScrollMetrics?
    private weak var observedClip: NSView?

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window == nil {
            detach()
            return
        }
        // 视图层级是异步搭起来的（同 RowOffsetView 的做法）：等布局落定
        // 再找滚动视图，找不到隔一拍重试。
        DispatchQueue.main.async { [weak self] in self?.attach() }
    }

    private func attach(tries: Int = 0) {
        guard window != nil else { return }
        guard let clip = enclosingScrollView()?.contentView else {
            if tries < 30 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    self?.attach(tries: tries + 1)
                }
            }
            return
        }
        if observedClip !== clip {
            detach()
            NotificationCenter.default.addObserver(
                self, selector: #selector(boundsDidChange(_:)),
                name: NSView.boundsDidChangeNotification, object: clip)
            observedClip = clip
        }
        // 首次挂上就同步一次：offset / 内容高 / 视口高不能等第一次滚动才有值。
        feed()
    }

    private func detach() {
        if let clip = observedClip {
            NotificationCenter.default.removeObserver(self, name: NSView.boundsDidChangeNotification, object: clip)
            observedClip = nil
        }
    }

    /// 向上找包着内容的滚动视图（桥挂在滚动内容里）。
    func enclosingScrollView() -> NSScrollView? {
        var node: NSView? = self
        while let cur = node {
            if let sv = cur as? NSScrollView { return sv }
            node = cur.superview
        }
        return nil
    }

    @objc private func boundsDidChange(_ note: Notification) {
        feed()
    }

    /// 把 clip bounds 换算成与旧 PreferenceKey 链路同口径的偏移喂给 metrics：
    /// 下滚 s 像素 → clip bounds.origin.y == s（flipped 文档坐标），与
    /// `-inner.frame(in: .named(space)).minY` 的旧值一致；内容高取 documentView 高。
    func feed() {
        guard let scroll, let scrollView = enclosingScrollView() else { return }
        let clip = scrollView.contentView
        scroll.update(offset: clip.bounds.origin.y,
                      content: scrollView.documentView?.bounds.height ?? 0,
                      viewport: clip.bounds.height)
    }

    deinit {
        if let clip = observedClip {
            NotificationCenter.default.removeObserver(self, name: NSView.boundsDidChangeNotification, object: clip)
        }
    }
}

/// 右侧细滚动条：圆角滑块，可点可拖。内容一屏放得下就不显示。
private struct PageScroller: View {
    @ObservedObject var metrics: ScrollMetrics
    @State private var hovering = false
    @State private var dragging = false

    var body: some View {
        if metrics.scrollable {
            GeometryReader { geo in
                let height = geo.size.height
                let ratio = metrics.viewportHeight / max(metrics.contentHeight, 1)
                let thumb = max(30, min(height, height * ratio))
                let travel = max(height - thumb, 1)
                let y = travel * metrics.fraction

                ZStack(alignment: .top) {
                    // 整条滚动槽都是命中区域：点空白处也直接跳过去。
                    // 以前手势挂在滑块上，`location.y` 只有 0..thumb，
                    // 点/拖滑块会被算成「顶部」，页面直接跳回开头。
                    Color.clear
                        .contentShape(Rectangle())
                        .gesture(
                            DragGesture(minimumDistance: 0)
                                .onChanged { value in
                                    dragging = true
                                    // 槽内坐标减去半个滑块：让滑块中心跟手。
                                    let fraction = (value.location.y - thumb / 2) / travel
                                    metrics.scroll(toFraction: fraction)
                                }
                                .onEnded { _ in dragging = false }
                        )

                    Capsule()
                        .fill(dragging ? Theme.scrollThumbDrag
                              : (hovering ? Theme.scrollThumbHover : Theme.scrollThumb))
                        .frame(width: 6, height: thumb)
                        .offset(y: y)
                        .frame(maxWidth: .infinity, alignment: .trailing)
                        .padding(.trailing, 1)
                        .allowsHitTesting(false)
                }
                .onHover { hovering = $0 }
            }
            .frame(width: 10)
            .animation(.easeOut(duration: 0.12), value: metrics.offset)
        }
    }
}
