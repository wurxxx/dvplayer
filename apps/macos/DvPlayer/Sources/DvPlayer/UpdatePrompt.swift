import AppKit
import SwiftUI

private struct NotesHeightKey: PreferenceKey {
    static let defaultValue: CGFloat = 0
    static func reduce(value: inout CGFloat, nextValue: () -> CGFloat) {
        value = max(value, nextValue())
    }
}

/// 启动时检测到新版本后盖在整窗上的更新卡片。
///
/// 三个出口：立即更新（应用内下载并替换）、自己下载（打开 Release 页）、
/// 稍后（这次不更新，侧栏仍保留提示）。
struct UpdatePromptView: View {
    let update: AvailableUpdate
    let onDismiss: () -> Void

    @EnvironmentObject private var state: AppState
    @ObservedObject private var installer = UpdateInstaller.shared
    @State private var notesHeight: CGFloat = 0

    private var busy: Bool {
        installer.phase == .downloading || installer.phase == .installing
    }

    private var hasAsset: Bool {
        update.assetURL != nil
    }

    private var notes: [UpdateNoteLine] {
        UpdateNotes.parse(update.notes)
    }

    /// Release 正文：分组标题 + 圆点条目；内容短时按实测高度收紧，
    /// 超过 240pt 才切成卡内滚动。
    private var notesCard: some View {
        let height = notesHeight > 0 ? min(notesHeight, 240) : nil
        return Group {
            if notesHeight > 240 {
                ScrollView(.vertical, showsIndicators: true) {
                    notesContent
                        .transparentScrollBackground()
                        .background(notesHeightReader)
                }
                .frame(height: 240)
            } else {
                notesContent
                    .background(notesHeightReader)
            }
        }
        .frame(height: height, alignment: .top)
        .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: Theme.radiusPoster))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusPoster)
                .stroke(Theme.hairline, lineWidth: 1)
        )
        .onPreferenceChange(NotesHeightKey.self) { measured in
            if abs(measured - notesHeight) > 0.5 {
                notesHeight = measured
            }
        }
    }

    private var notesHeightReader: some View {
        GeometryReader { geo in
            Color.clear.preference(key: NotesHeightKey.self, value: geo.size.height)
        }
    }

    private var notesContent: some View {
        VStack(alignment: .leading, spacing: 6) {
            ForEach(notes.indices, id: \.self) { index in
                noteRow(notes[index], index: index)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 11)
        .frame(maxWidth: .infinity, alignment: .leading)
        .fixedSize(horizontal: false, vertical: true)
    }

    @ViewBuilder
    private func noteRow(_ line: UpdateNoteLine, index: Int) -> some View {
        if line.heading {
            Text(line.text)
                .font(.system(size: Tokens.micro, weight: .semibold))
                .foregroundStyle(Theme.accentInk)
                .padding(.top, index == 0 ? 0 : 3)
                .fixedSize(horizontal: false, vertical: true)
        } else {
            HStack(alignment: .firstTextBaseline, spacing: 7) {
                Text("·")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                Text(line.text)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
                    .lineSpacing(2)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    var body: some View {
        ZStack {
            Color.black.opacity(0.45)
                .ignoresSafeArea()
                .onTapGesture {
                    if !busy { onDismiss() }
                }

            VStack(alignment: .leading, spacing: 0) {
                HStack(spacing: 12) {
                    RoundedRectangle(cornerRadius: Theme.radiusControl)
                        .fill(Theme.accent.opacity(0.15))
                        .frame(width: 34, height: 34)
                        .overlay(
                            Image(systemName: "arrow.down.circle")
                                .font(.system(size: 18, weight: .semibold))
                                .foregroundStyle(Theme.accent)
                        )

                    Text("发现新版本 v\(update.version)")
                        .font(.system(size: 17, weight: .semibold))
                        .foregroundStyle(Theme.text)
                }

                Text("当前版本 v\(state.appVersion)。可以直接在应用内下载更新，完成后会自动重启；也可以打开 Release 页面自己下载。")
                    .font(.system(size: 13.5))
                    .foregroundStyle(Theme.muted)
                    .lineSpacing(4)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.top, 14)

                if !notes.isEmpty {
                    notesCard
                        .padding(.top, 14)
                }

                if !hasAsset {
                    Text("这个版本没有可直接安装的本机安装包，请点「自己下载」。")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.top, 8)
                }

                status
                    .padding(.top, 12)

                HStack(spacing: 8) {
                    Spacer()

                    Button("稍后", action: onDismiss)
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(busy)
                        .keyboardShortcut(.cancelAction)

                    Button("自己下载") {
                        NSWorkspace.shared.open(update.url)
                    }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(busy)

                    if hasAsset {
                        Button(primaryTitle) {
                            Task { @MainActor in
                                if case .failed = installer.phase {
                                    installer.reset()
                                }
                                await installer.install(update,
                                                        proxy: state.settings.githubProxy)
                            }
                        }
                        .buttonStyle(PrimaryButtonStyle())
                        .disabled(busy)
                    }
                }
                .padding(.top, 22)
            }
            .padding(24)
            .frame(width: 500, alignment: .leading)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusCard).stroke(Theme.line, lineWidth: 1)
            )
            .shadow(color: .black.opacity(0.55), radius: 26, x: 0, y: 10)
        }
        .transition(.opacity)
    }

    @ViewBuilder
    private var status: some View {
        switch installer.phase {
        case .idle:
            EmptyView()
        case .downloading:
            VStack(alignment: .leading, spacing: 7) {
                if let fraction = installer.fraction {
                    ProgressView(value: fraction)
                        .tint(Theme.accent)
                } else {
                    // 服务端没给 Content-Length：退回不定量，只报已下载字节。
                    ProgressView().controlSize(.small)
                }
                Text("正在下载 v\(update.version) · \(installer.downloadDetail)")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.muted)
                    .fixedSize(horizontal: false, vertical: true)
            }
        case .installing:
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text("正在安装，完成后会自动重启…")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.muted)
            }
        case .done:
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text("更新完成，正在重启…")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.success)
            }
        case .failed(let message):
            Text(message)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.danger)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    private var primaryTitle: String {
        if case .failed = installer.phase { return "重试" }
        return "立即更新"
    }
}
