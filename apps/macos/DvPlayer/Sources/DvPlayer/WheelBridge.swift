import AppKit
import SwiftUI

/// 横向行里的滚轮桥：鼠标停在横向行上滚「纵向」滚轮时，把事件交给页面的
/// 纵向滚动。
///
/// AppKit 的 `NSScrollView` 会把落在自己身上的滚轮事件吃掉——横向行不用
/// 纵向滚动，但事件也不会再传给外层页面，结果就是鼠标一停在海报行上，
/// 整页就滚不动了（Windows 那版就有这个毛病）。这里在事件到达横向行之前
/// 先拦下来，纵向的转给外层的页面滚动，横向的照旧。
struct RowWheelBridge: NSViewRepresentable {
    func makeNSView(context: Context) -> NSView {
        RowWheelView(frame: .zero)
    }

    func updateNSView(_ view: NSView, context: Context) {}
}

final class RowWheelView: NSView {
    private var monitor: Any?

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window == nil {
            removeMonitor()
        } else {
            installMonitor()
        }
    }

    deinit {
        removeMonitor()
    }

    private func installMonitor() {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: .scrollWheel) { [weak self] event in
            guard let self,
                  let window = self.window,
                  event.window === window else { return event }

            // 只处理指针确实在这一行上的事件。
            let point = self.convert(event.locationInWindow, from: nil)
            guard self.bounds.contains(point) else { return event }

            // 横向手势（触控板左右滑）留给横向行自己。
            guard abs(event.scrollingDeltaY) > abs(event.scrollingDeltaX) else { return event }

            // 找外层能纵向滚的那个（横向行自己的 document 不够高，会被跳过）。
            guard let page = self.verticalScrollAncestor else { return event }
            page.scrollWheel(with: event)
            return nil
        }
    }

    private func removeMonitor() {
        if let monitor {
            NSEvent.removeMonitor(monitor)
            self.monitor = nil
        }
    }

    private var verticalScrollAncestor: NSScrollView? {
        var node: NSView? = superview
        while let current = node {
            if let scroll = current as? NSScrollView,
               let document = scroll.documentView,
               document.bounds.height > scroll.contentView.bounds.height + 1 {
                return scroll
            }
            node = current.superview
        }
        return nil
    }
}

/// 横向行滚动视图定位器。
///
/// 行的背景视图（滚轮 / 偏移 / 跳段桥）由 SwiftUI 贴在行 NSScrollView 的同一
/// 帧上。旧找法上行到 PlatformGroupContainer 后取兄弟子树里第一个横向可滚视图：
/// 多行被物化进同一个容器时（首页 LazyVStack 常见），先命中的常是相邻行的滚动
/// 视图——点本行箭头滚的是上一行，偏移桥也挂到上一行的 KVO 上（箭头显隐与翻页
/// 锚点全错位）。改为从祖先子树收候选横向滚动视图，取帧与背景视图自身帧最吻合
/// 的那个；没有吻合的返回 nil，调用方按原逻辑重试或记日志。
enum RowScrollLocator {
    /// 背景视图与行滚动视图的帧容差（点）：布局舍入在亚点级，相邻行差着数百点。
    static let tolerance: CGFloat = 8

    static func resolve(for view: NSView) -> NSScrollView? {
        guard view.window != nil, view.bounds.width > 1, view.bounds.height > 1 else { return nil }
        let target = view.convert(view.bounds, to: nil)
        var node: NSView? = view.superview
        while let current = node {
            var candidates: [NSScrollView] = []
            collectHorizontalScrolls(in: current, into: &candidates)
            if !candidates.isEmpty {
                var best: NSScrollView?
                var bestDistance = CGFloat.greatestFiniteMagnitude
                for scroll in candidates {
                    let distance = frameDistance(scroll, target)
                    if distance < bestDistance {
                        bestDistance = distance
                        best = scroll
                    }
                }
                if let best, bestDistance <= tolerance { return best }
            }
            node = current.superview
        }
        return nil
    }

    private static func frameDistance(_ scroll: NSScrollView, _ target: NSRect) -> CGFloat {
        let frame = scroll.convert(scroll.bounds, to: nil)
        return max(abs(frame.minX - target.minX), abs(frame.minY - target.minY),
                   abs(frame.maxX - target.maxX), abs(frame.maxY - target.maxY))
    }

    private static func collectHorizontalScrolls(in view: NSView, into out: inout [NSScrollView]) {
        if let scroll = view as? NSScrollView,
           let document = scroll.documentView,
           document.bounds.width > scroll.contentView.bounds.width + 1 {
            out.append(scroll)
        }
        for child in view.subviews {
            collectHorizontalScrolls(in: child, into: &out)
        }
    }
}

/// 横向行「滚到第 N 项」：SwiftUI 的 `scrollTo` 在单元格刚插入时不可靠，
/// 这里直接找到行自己的 NSScrollView 设横向偏移（选集快捷段 / 1-30、31-60；
/// 横向行的箭头翻页也走这里——惰性行里未物化的项 `scrollTo(id)` 够不到）。
struct RowJumpBridge: NSViewRepresentable {
    var targetX: CGFloat
    var token: Int
    /// 箭头翻页要缓动；选集跳段照旧瞬时。
    var animated: Bool = false

    func makeNSView(context: Context) -> NSView {
        RowJumpView(frame: .zero)
    }

    func updateNSView(_ view: NSView, context: Context) {
        (view as? RowJumpView)?.apply(targetX: targetX, token: token, animated: animated)
    }
}

final class RowJumpView: NSView {
    private var lastToken = Int.min
    private var animTask: Task<Void, Never>?

    func apply(targetX: CGFloat, token: Int, animated: Bool) {
        guard token != lastToken else { return }
        lastToken = token
        guard token > 0 else { return }

        // 等这一轮布局落定，卡片进 HStack 后再算偏移。
        DispatchQueue.main.async { [weak self] in
            self?.scroll(to: targetX, animated: animated)
        }
    }

    private func scroll(to targetX: CGFloat, animated: Bool) {
        guard let scroll = rowScroll, let document = scroll.documentView else {
            NSLog("[RowJump] no row scroll targetX=%.0f", targetX)
            return
        }

        let maxX = max(0, document.bounds.width - scroll.contentView.bounds.width)
        let x = min(max(0, targetX), maxX)
        animTask?.cancel()
        guard animated, abs(x - scroll.contentView.bounds.origin.x) > 0.5 else {
            scroll.contentView.scroll(to: NSPoint(x: x, y: scroll.contentView.bounds.origin.y))
            scroll.reflectScrolledClipView(scroll.contentView)
            return
        }

        // 程序化滚动没有内置缓动：按 ~0.26s ease-out 插值偏移，
        // 和原来箭头 `withAnimation { scrollTo }` 的手感一致。
        let clip = scroll.contentView
        let startY = clip.bounds.origin.x
        let steps = 16
        let stepNs = UInt64(0.26 * 1_000_000_000 / Double(steps))
        animTask = Task { @MainActor in
            for step in 1...steps {
                if Task.isCancelled { return }
                let t = Double(step) / Double(steps)
                let eased = 1 - pow(1 - t, 3)
                clip.scroll(to: NSPoint(x: startY + (x - startY) * eased,
                                        y: clip.bounds.origin.y))
                scroll.reflectScrolledClipView(clip)
                if step < steps {
                    try? await Task.sleep(nanoseconds: stepNs)
                }
            }
        }
    }

    /// 本行自己的横向滚动视图：按帧吻合定位（见 `RowScrollLocator`）。
    private var rowScroll: NSScrollView? { RowScrollLocator.resolve(for: self) }
}

/// 横向行滚动偏移桥：把行当前的横向偏移报回 SwiftUI。
///
/// 触控板滚动不走箭头的 `move()`，`index` 不会动——不同步偏移的话，
/// 滚走了再点箭头会从起点翻回去。
struct RowOffsetBridge: NSViewRepresentable {
    var onScroll: (CGFloat, CGFloat) -> Void

    func makeNSView(context: Context) -> NSView {
        RowOffsetView(frame: .zero)
    }

    func updateNSView(_ view: NSView, context: Context) {
        (view as? RowOffsetView)?.onScroll = onScroll
    }
}

final class RowOffsetView: NSView {
    var onScroll: ((CGFloat, CGFloat) -> Void)?

    private var observation: NSKeyValueObservation?
    private var lastX: CGFloat = -1
    private var hasReported = false
    private var attachTries = 0

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        observation?.invalidate()
        observation = nil
        lastX = -1
        hasReported = false
        guard window != nil else { return }
        // 等这一轮布局落定，行自己的 NSScrollView 才在层级里。
        DispatchQueue.main.async { [weak self] in self?.attach() }
    }

    deinit {
        observation?.invalidate()
    }

    private func attach() {
        guard observation == nil, window != nil else { return }
        attachTries += 1
        guard let scroll = Self.rowScroll(for: self) else {
            // 还没就位：隔 0.1s 再找。同一帧里密集重试会在布局落定前
            // 就把次数烧完（20 次全在 2ms 内）。视图销毁了 weak self 会停。
            if attachTries < 50 {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { [weak self] in
                    self?.attach()
                }
            }
            return
        }
        observation = scroll.contentView.observe(\.bounds, options: [.new, .initial]) { [weak self] _, _ in
            self?.report(scroll)
        }
    }

    private func report(_ scroll: NSScrollView) {
        guard let document = scroll.documentView else { return }
        let x = scroll.contentView.bounds.origin.x
        let maxX = max(0, document.bounds.width - scroll.contentView.bounds.width)
        // 第一报无条件送出去（挂载时偏移 0，index 也要同步）；
        // 之后差不到 2 点不重报，省得空刷。
        guard !hasReported || abs(x - lastX) >= 2 else { return }
        hasReported = true
        lastX = x
        onScroll?(x, maxX)
    }

    /// 和 `RowJumpView` 同一套找法：按帧吻合定位本行的横向 NSScrollView
    /// （见 `RowScrollLocator`），不再靠容器类型名与兄弟顺序猜。
    private static func rowScroll(for view: NSView) -> NSScrollView? {
        RowScrollLocator.resolve(for: view)
    }
}
