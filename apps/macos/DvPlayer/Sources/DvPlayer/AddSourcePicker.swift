import SwiftUI
import DvCore

/// 统一「添加」弹框：按「网盘与 NAS / 媒体服务器 / 直播」分组的图标网格。
///
/// 点一个类型就进入它自己的表单；这里不承载任何字段。注册表在
/// `DvCore/SourceKindCatalog.swift`，桌面端保持同一份 id、顺序和文案
/// （Android 暂缺 SMB / NFS / WebDAV）。
struct AddSourcePicker: View {
    /// 入口允许的分组；服务器页传 `[.storage, .media]`，不显示「直播」。
    let groups: [SourceKindGroup]
    let onPick: (String) -> Void
    let onCancel: () -> Void

    init(groups: [SourceKindGroup] = SourceKindGroup.allCases,
         onPick: @escaping (String) -> Void,
         onCancel: @escaping () -> Void) {
        self.groups = groups
        self.onPick = onPick
        self.onCancel = onCancel
    }

    @State private var hovered: String?
    /// 选中类型时卡片先翻走，再由父视图翻出表单。
    @State private var flipping = false
    /// 选中类型后延迟 180ms 的 onPick 回调。取消 / 收起时撤销它，
    /// 免得在翻转动画窗口里点了取消，延迟回调落地还是把表单弹出来。
    @State private var pendingPick: DispatchWorkItem?

    private let columns = Array(
        repeating: GridItem(.flexible(), spacing: 10, alignment: .top),
        count: 4
    )

    var body: some View {
        GeometryReader { geo in
            ZStack {
                // 压暗整窗；卡片外面的点击等于取消。
                Color.black.opacity(0.45)
                    .ignoresSafeArea()
                    .onTapGesture { cancelAndDismiss() }

                VStack(alignment: .leading, spacing: 0) {
                    Text("添加")
                        .font(.system(size: 19, weight: .semibold))
                        .foregroundStyle(Theme.text)
                    Text("选择要添加的类型")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                        .padding(.top, 4)

                ForEach(SourceKindCatalog.groups(for: groups)) { group in
                    let entries = SourceKindCatalog.entries(in: group)
                    if !entries.isEmpty {
                        Text(group.title)
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(Theme.faint)
                            .padding(.leading, 2)
                            .padding(.top, 18)
                            .padding(.bottom, 8)

                            LazyVGrid(columns: columns, spacing: 10) {
                                ForEach(entries) { entry in
                                    tile(entry)
                                }
                            }
                        }
                    }

                    HStack {
                        Spacer()
                        Button("取消") { cancelAndDismiss() }
                            .buttonStyle(SecondaryButtonStyle())
                            .keyboardShortcut(.cancelAction)
                    }
                    .padding(.top, 22)
                }
                .padding(24)
                .frame(width: min(560, geo.size.width - 48), alignment: .leading)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16))
                .overlay(
                    RoundedRectangle(cornerRadius: 16).stroke(Theme.line, lineWidth: 1)
                )
                // 投影调到与线路选择器同级（0.35）：原 0.55 纯黑太重（item 274）。
                .shadow(color: .black.opacity(0.35), radius: 26, x: 0, y: 10)
                .rotation3DEffect(.degrees(flipping ? -90 : 0),
                                  axis: (x: 0, y: 1, z: 0), perspective: 0.35)
            }
        }
        .transition(.opacity)
        // 兜底：视图被父视图移除（没走取消按钮）时，也撤销还没落地的 onPick。
        .onDisappear { pendingPick?.cancel() }
    }

    /// 取消入口（蒙层 / 取消按钮 / Esc）：先撤销还没落地的 onPick 回调，再通知父视图收起。
    /// 不这样，选中类型后在 180ms 翻转窗口里取消，延迟回调落地仍会把表单弹出来。
    private func cancelAndDismiss() {
        pendingPick?.cancel()
        pendingPick = nil
        onCancel()
    }

    private func tile(_ entry: SourceKindEntry) -> some View {
        Button {
            guard !flipping else { return }
            withAnimation(.easeIn(duration: 0.18)) { flipping = true }
            // 可撤销的延迟回调：取消 / 收起时 cancelAndDismiss 会撤掉它，
            // 不再像原来那样无论是否取消都照样落地 onPick。
            let work = DispatchWorkItem { onPick(entry.id) }
            pendingPick = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.18, execute: work)
        } label: {
            VStack(spacing: 9) {
                icon(entry)
                    .frame(width: 44, height: 44)
                Text(entry.label)
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity)
            .frame(height: 92)
            .background(hovered == entry.id ? Theme.surfaceHover : Theme.surface,
                        in: RoundedRectangle(cornerRadius: 12))
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(hovered == entry.id ? Theme.line : Theme.hairline,
                            lineWidth: 1)
            )
        }
        .buttonStyle(.plain)
        .onHover { inside in
            hovered = inside ? entry.id : (hovered == entry.id ? nil : hovered)
        }
        .help("添加 \(entry.label)")
    }

    @ViewBuilder
    private func icon(_ entry: SourceKindEntry) -> some View {
        if entry.id == "iptv" {
            // 直播页固定琥珀，和添加订阅的表单是同一套颜色。
            RoundedRectangle(cornerRadius: 11)
                .fill(IptvColors.accent.opacity(0.14))
                .overlay(
                    Image(systemName: "dot.radiowaves.left.and.right")
                        .font(.system(size: 21, weight: .semibold))
                        .foregroundStyle(IptvColors.accent)
                )
        } else {
            SourceIcon(kind: entry.id, size: 40)
        }
    }
}
