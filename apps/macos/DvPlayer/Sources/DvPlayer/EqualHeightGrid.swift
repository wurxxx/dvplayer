import SwiftUI

/// 等高网格（macOS 13+）：列数按可用宽度算，同一行卡片拉伸到行内最高。
///
/// `LazyVGrid` 只按行对齐，不会把较矮的卡片拉高，服务器卡 / 直播卡底部因此
/// 参差（线路胶囊比纯文本高、统计与错误行还会再加）。这里用自定义 Layout 量
/// 两遍：先按列宽取每张卡片的自然高度求行高，再用「列宽 × 行高」重新提议
/// 尺寸——卡片里的 `Spacer` 把底部操作行顶下去。
struct EqualHeightGrid<Item: Identifiable, Content: View>: View {
    private let items: [Item]
    private let minItemWidth: CGFloat
    private let spacing: CGFloat
    private let content: (Item) -> Content

    init(_ items: [Item],
         minItemWidth: CGFloat = 300,
         spacing: CGFloat = 16,
         @ViewBuilder content: @escaping (Item) -> Content) {
        self.items = items
        self.minItemWidth = minItemWidth
        self.spacing = spacing
        self.content = content
    }

    var body: some View {
        EqualHeightLayout(minItemWidth: minItemWidth, spacing: spacing) {
            ForEach(items) { item in
                content(item)
            }
        }
    }
}

private struct EqualHeightLayout: Layout {
    let minItemWidth: CGFloat
    let spacing: CGFloat

    /// 列数与列宽：和 `GridItem(.adaptive(minimum:))` 同一套算术，最少一列。
    private func metrics(width: CGFloat) -> (columns: Int, itemWidth: CGFloat) {
        let minWidth = max(120, minItemWidth)
        let columns = max(1, Int(((width + spacing) / (minWidth + spacing)).rounded(.down)))
        let itemWidth = max(0, (width - spacing * CGFloat(columns - 1)) / CGFloat(columns))
        return (columns, itemWidth)
    }

    private func rowHeights(subviews: Subviews, columns: Int, itemWidth: CGFloat) -> [CGFloat] {
        stride(from: 0, to: subviews.count, by: columns).map { start in
            subviews[start..<min(start + columns, subviews.count)]
                .map { $0.sizeThatFits(ProposedViewSize(width: itemWidth, height: nil)).height }
                .max() ?? 0
        }
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? subviews
            .map { $0.sizeThatFits(.unspecified).width }
            .reduce(0, +)
        guard !subviews.isEmpty else { return CGSize(width: width, height: 0) }
        let (columns, itemWidth) = metrics(width: width)
        let heights = rowHeights(subviews: subviews, columns: columns, itemWidth: itemWidth)
        return CGSize(width: width,
                      height: heights.reduce(0, +)
                          + spacing * CGFloat(max(0, heights.count - 1)))
    }

    func placeSubviews(in bounds: CGRect,
                       proposal: ProposedViewSize,
                       subviews: Subviews,
                       cache: inout ()) {
        guard !subviews.isEmpty else { return }
        let (columns, itemWidth) = metrics(width: bounds.width)
        let heights = rowHeights(subviews: subviews, columns: columns, itemWidth: itemWidth)
        var y = bounds.minY
        for (row, height) in heights.enumerated() {
            for column in 0..<columns {
                let index = row * columns + column
                guard index < subviews.count else { break }
                subviews[index].place(
                    at: CGPoint(x: bounds.minX + CGFloat(column) * (itemWidth + spacing), y: y),
                    proposal: ProposedViewSize(width: itemWidth, height: height)
                )
            }
            y += height + spacing
        }
    }
}
