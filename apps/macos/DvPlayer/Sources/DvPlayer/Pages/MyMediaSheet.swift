import SwiftUI
import DvCore

/// 「我的媒体」库卡清单右上角「管理」打开的管理面板。
///
/// 浏览态点行进库；编辑态用上下箭头排序、点名称改名、眼睛控制是否出现在首页。
/// 桌面用箭头按钮而不是拖拽：鼠标下逐个点更准，也不必为 WPF / SwiftUI 各写一套
/// 拖放；手机端才是长按拖动。改动即时保存，没有「保存 / 取消」。
struct MyMediaSheet: View {
    @EnvironmentObject private var state: AppState
    let scope: String
    let isAll: Bool
    /// 点某一行：先关面板，再由首页打开库网格。
    let onOpen: (MediaLibrary, String) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var editing = false
    @State private var showHidden = false
    @State private var renameTarget: ResolvedHomeLibrary?
    @State private var aliasDraft = ""
    @State private var confirmReset = false

    private var rawLibraries: [MediaLibrary] {
        isAll ? state.libraries : state.libraries(of: scope)
    }

    private var resolved: [ResolvedHomeLibrary] {
        HomeLibraries.resolveGrouped(rawLibraries, config: state.settings.homeLibraries)
    }

    private var visible: [ResolvedHomeLibrary] { resolved.filter { !$0.hidden } }
    private var hidden: [ResolvedHomeLibrary] { resolved.filter(\.hidden) }

    var body: some View {
        ZStack {
            VStack(spacing: 0) {
                header
                Rectangle().fill(Theme.line).frame(height: 1)
                content
            }
            .frame(width: 560, height: 600)
            .background(Theme.surface)

            if let renameTarget {
                renameOverlay(renameTarget)
            }
        }
        .alert("恢复默认？", isPresented: $confirmReset) {
            Button("恢复默认", role: .destructive, action: resetAll)
            Button("取消", role: .cancel) {}
        } message: {
            Text("顺序和显示名会回到服务器原名，隐藏的媒体库也会重新显示。")
        }
    }

    private var header: some View {
        HStack(spacing: 10) {
            Text("管理我的媒体")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)

            Spacer()

            if !resolved.isEmpty {
                Button(editing ? "完成" : "编辑") {
                    editing.toggle()
                    if !editing { showHidden = false }
                }
                .buttonStyle(.plain)
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(Theme.accent)
            }

            Button(action: { dismiss() }) {
                Image(systemName: "xmark")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 26, height: 26)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .help("关闭")
        }
        .padding(.horizontal, 20)
        .padding(.vertical, 14)
    }

    @ViewBuilder
    private var content: some View {
        if resolved.isEmpty {
            VStack {
                Spacer()
                Text("这个源还没有媒体库")
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.faint)
                Spacer()
            }
            .frame(maxWidth: .infinity)
        } else {
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 6) {
                    ForEach(visible) { item in
                        row(item)
                    }

                    if !hidden.isEmpty {
                        hiddenSection
                    }

                    if editing {
                        Button(action: { confirmReset = true }) {
                            Text("恢复默认顺序与名称")
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.muted)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 16)
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 12)
            }
        }
    }

    @ViewBuilder
    private var hiddenSection: some View {
        if editing {
            hiddenHeader(expanded: true, clickable: false)
            ForEach(hidden) { item in
                row(item, hiddenRow: true)
            }
        } else {
            Button(action: { showHidden.toggle() }) {
                hiddenHeader(expanded: showHidden, clickable: true)
            }
            .buttonStyle(.plain)
            if showHidden {
                ForEach(hidden) { item in
                    row(item, hiddenRow: true)
                }
            }
        }
    }

    private func hiddenHeader(expanded: Bool, clickable: Bool) -> some View {
        HStack(spacing: 8) {
            Text("已隐藏")
                .font(.system(size: 13, weight: .medium))
                .foregroundStyle(Theme.muted)
            Spacer()
            Text("\(hidden.count) 个")
                .font(.system(size: 11.5))
                .foregroundStyle(Theme.faint)
            if clickable {
                Image(systemName: expanded ? "chevron.down" : "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.faint)
            }
        }
        .padding(.horizontal, 12)
        .padding(.top, 12)
        .padding(.bottom, 4)
        .contentShape(Rectangle())
    }

    private func row(_ item: ResolvedHomeLibrary, hiddenRow: Bool = false) -> some View {
        HStack(spacing: 10) {
            if editing, !hiddenRow {
                VStack(spacing: 0) {
                    moveButton(item, by: -1, systemName: "chevron.up")
                    moveButton(item, by: 1, systemName: "chevron.down")
                }
                .frame(width: 22)
            }

            thumb(item)

            VStack(alignment: .leading, spacing: 2) {
                Text(item.title)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(hiddenRow ? Theme.muted : Theme.text)
                    .lineLimit(1)
                Text(subtitle(item, hiddenRow: hiddenRow))
                    .font(.system(size: 11))
                    .foregroundStyle(Theme.faint)
                    .lineLimit(1)
            }

            Spacer(minLength: 8)

            if editing {
                Button(action: { toggleHidden(item) }) {
                    Image(systemName: item.hidden ? "eye.slash" : "eye")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(item.hidden ? Theme.faint : Theme.accent)
                        .frame(width: 30, height: 30)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help(item.hidden ? "在首页显示" : "从首页隐藏")
            } else {
                Image(systemName: "chevron.right")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.faint)
                    .padding(.trailing, 4)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 7)
        .background(
            (hiddenRow ? Theme.surface.opacity(0.6) : Theme.surface),
            in: RoundedRectangle(cornerRadius: 10)
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(Theme.line.opacity(hiddenRow ? 0.6 : 1), lineWidth: 1)
        )
        .contentShape(Rectangle())
        .onTapGesture {
            guard editing else {
                onOpen(item.library, item.title)
                dismiss()
                return
            }
            if !hiddenRow {
                startRename(item)
            }
        }
    }

    private func moveButton(_ item: ResolvedHomeLibrary, by offset: Int, systemName: String) -> some View {
        Button(action: { move(item, by: offset) }) {
            Image(systemName: systemName)
                .font(.system(size: 9, weight: .bold))
                .foregroundStyle(Theme.faint)
                .frame(width: 20, height: 14)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .disabled(!canMove(item, by: offset))
        .opacity(canMove(item, by: offset) ? 1 : 0.3)
        .help(offset < 0 ? "上移" : "下移")
    }

    private func thumb(_ item: ResolvedHomeLibrary) -> some View {
        Group {
            if let poster = item.library.posterPath, !poster.isEmpty {
                PosterImage(path: poster, title: item.title)
            } else {
                Palette.gradient(for: item.library.id)
            }
        }
        .frame(width: 56, height: 28)
        .clipShape(RoundedRectangle(cornerRadius: 5))
    }

    private func subtitle(_ item: ResolvedHomeLibrary, hiddenRow: Bool) -> String {
        var parts: [String] = []
        if hiddenRow { parts.append("已隐藏") }
        if isAll { parts.append(sourceName(item.library.sourceId)) }
        return parts.isEmpty ? "在首页显示" : parts.joined(separator: " · ")
    }

    private func sourceName(_ sourceId: String) -> String {
        state.settings.sources.first { $0.id == sourceId }?.name ?? sourceId
    }

    // MARK: - 操作

    private func visibleInSource(_ item: ResolvedHomeLibrary) -> [ResolvedHomeLibrary] {
        visible.filter { $0.library.sourceId == item.library.sourceId }
    }

    private func canMove(_ item: ResolvedHomeLibrary, by offset: Int) -> Bool {
        let peers = visibleInSource(item)
        guard let from = peers.firstIndex(where: { $0.id == item.id }) else { return false }
        return peers.indices.contains(from + offset)
    }

    private func move(_ item: ResolvedHomeLibrary, by offset: Int) {
        let peers = visibleInSource(item)
        guard let from = peers.firstIndex(where: { $0.id == item.id }),
              peers.indices.contains(from + offset) else { return }
        let target = peers[from + offset]
        update(item) { entries in
            guard let f = entries.firstIndex(where: { $0.id == item.id }),
                  let t = entries.firstIndex(where: { $0.id == target.id }) else { return }
            let entry = entries.remove(at: f)
            entries.insert(entry, at: min(t, entries.count))
        }
    }

    private func toggleHidden(_ item: ResolvedHomeLibrary) {
        update(item) { entries in
            guard let index = entries.firstIndex(where: { $0.id == item.id }) else { return }
            entries[index].hidden.toggle()
        }
    }

    private func startRename(_ item: ResolvedHomeLibrary) {
        aliasDraft = state.settings.homeLibraries[item.library.sourceId]?
            .first(where: { $0.id == item.id })?.alias ?? ""
        renameTarget = item
    }

    private func commitAlias(_ item: ResolvedHomeLibrary, alias: String) {
        let trimmed = String(alias
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .prefix(HomeLibraries.maxAlias))
        update(item) { entries in
            guard let index = entries.firstIndex(where: { $0.id == item.id }) else { return }
            entries[index].alias = trimmed
        }
        renameTarget = nil
    }

    private func update(_ item: ResolvedHomeLibrary,
                        _ body: (inout [HomeLibraryEntry]) -> Void) {
        let sourceId = item.library.sourceId
        let libs = rawLibraries.filter { $0.sourceId == sourceId }
        state.updateHomeLibraries(sourceId: sourceId, libs: libs, body)
    }

    private func resetAll() {
        for sourceId in Set(rawLibraries.map(\.sourceId)) {
            state.resetHomeLibraries(sourceId: sourceId)
        }
        editing = false
        showHidden = false
    }

    // MARK: - 重命名卡片

    private func renameOverlay(_ item: ResolvedHomeLibrary) -> some View {
        ZStack {
            Color.black.opacity(0.38)
                .ignoresSafeArea()
                .onTapGesture { renameTarget = nil }

            VStack(alignment: .leading, spacing: 12) {
                Text("重命名媒体库")
                    .font(.system(size: 15, weight: .semibold))
                    .foregroundStyle(Theme.text)

                InputField(placeholder: MediaText.clean(item.library.title), text: $aliasDraft)

                Text("只改这台设备上的显示名，不影响服务器。")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)

                HStack(spacing: 8) {
                    Button("恢复原名") { commitAlias(item, alias: "") }
                        .buttonStyle(.plain)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.muted)

                    Spacer()

                    Button("取消") { renameTarget = nil }
                        .buttonStyle(SecondaryButtonStyle())
                    Button("保存") { commitAlias(item, alias: aliasDraft) }
                        .buttonStyle(PrimaryButtonStyle())
                }
                .padding(.top, 4)
            }
            .padding(20)
            .frame(width: 380)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: 14))
            .overlay(
                RoundedRectangle(cornerRadius: 14).stroke(Theme.line, lineWidth: 1)
            )
            .shadow(color: .black.opacity(0.5), radius: 24, x: 0, y: 8)
        }
    }
}
