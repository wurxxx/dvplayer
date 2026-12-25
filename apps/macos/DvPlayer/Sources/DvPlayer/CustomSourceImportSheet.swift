import SwiftUI
import AppKit
import UniformTypeIdentifiers
import DvCore

/// 添加自定义源：本地文件或在线地址 → 防抖自动预览 → 名称与确认。
///
/// 导入弹窗只保留输入、可编辑名称和确认；设置项 / TVBox / 直播清单说明
/// 都在管理页处理。已有来源的管理走 `CustomSourceManageSheet`。
struct CustomSourceImportSheet: View {
    @EnvironmentObject private var state: AppState
    let onClose: () -> Void

    private static let enableUrlImport = false

    private enum InputMode: String, CaseIterable, Identifiable {
        case file
        case url

        var id: String { rawValue }
        var title: String {
            switch self {
            case .file: return "本地文件"
            case .url: return "在线地址"
            }
        }
    }

    private struct Completion: Identifiable {
        let id = UUID()
        let title: String
        let message: String
    }

    @State private var inputMode: InputMode = .file
    @State private var fileName = ""
    @State private var fileData: Data?
    @State private var urlText = ""
    @State private var allowHttpInput = false
    @State private var preview: CustomPreview?
    @State private var displayName = ""

    @State private var previewing = false
    @State private var confirming = false
    @State private var currentRequestId: String?
    @State private var cancelledRequestIds: Set<String> = []
    @State private var previewVersion = 0
    @State private var previewTask: Task<Void, Never>?
    @State private var statusMessage: String?
    @State private var httpConfirmAvailable = false

    @State private var dragTargeted = false
    @State private var maxInputBytes = CustomSourceFileGuard.fallbackMaxBytes
    @State private var completion: Completion?

    private var busy: Bool { previewing || confirming }

    private var hasInput: Bool {
        switch inputMode {
        case .file: return fileData != nil && !fileName.isEmpty
        case .url: return !urlText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
    }

    private var canConfirm: Bool {
        guard let preview, !busy else { return false }
        return preview.canConfirm && !(preview.stagingId ?? "").isEmpty
    }

    var body: some View {
        CustomSheetContainer(
            title: completion == nil ? "添加自定义源" : (completion?.title ?? "完成"),
            maxWidth: 520,
            maxHeight: 420,
            canClose: !busy,
            onClose: close
        ) {
            if let completion {
                completionView(completion)
            } else {
                formContent
            }
        } footer: {
            footer
        }
        .task {
            if let diagnostics = try? await CustomSourceClient.diagnostics() {
                maxInputBytes = diagnostics.maxInputBytes
            }
        }
        .onChange(of: inputMode) { _ in
            modeChanged()
        }
        .onChange(of: urlText) { _ in
            urlChanged()
        }
        .onDisappear {
            cancelPendingPreview()
        }
    }

    @ViewBuilder
    private var formContent: some View {
        VStack(alignment: .leading, spacing: 14) {
            // 系统分段控件的选中色是系统蓝，和主题色对不上；换成主题
            // 令牌自绘分段：选中块 accentSoft 底 + accentInk 字（Theme
            // 约定「选中块一律用 accentSoft + accentInk」），轨道用
            // 中性 chip 叠层，深浅色外观都跟着主题走。
            if Self.enableUrlImport {
                HStack(spacing: 2) {
                    ForEach(InputMode.allCases) { mode in
                        Button {
                            inputMode = mode
                        } label: {
                            Text(mode.title)
                                .font(.system(size: Tokens.control,
                                              weight: inputMode == mode ? .semibold : .regular))
                                .foregroundStyle(inputMode == mode ? Theme.accentInk : Theme.muted)
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 6)
                                .background(
                                    RoundedRectangle(cornerRadius: Theme.radiusControl - 2)
                                        .fill(inputMode == mode ? Theme.accentSoft : .clear)
                                )
                                .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .disabled(busy)
                        .accessibilityAddTraits(inputMode == mode ? .isSelected : [])
                    }
                }
                .padding(2)
                .background(Theme.chip, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                .opacity(busy ? 0.5 : 1)
            }

            if inputMode == .file {
                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "源文件")
                    HStack(spacing: 8) {
                        fileField
                        Button("选择文件") { chooseFile() }
                            .buttonStyle(SecondaryButtonStyle())
                            .disabled(busy)
                    }
                }
                .padding(8)
                .background(dragTargeted ? Theme.accentSoft.opacity(0.6) : .clear,
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                .overlay(
                    RoundedRectangle(cornerRadius: Theme.radiusControl)
                        .stroke(dragTargeted ? Theme.accent : .clear,
                                style: StrokeStyle(lineWidth: 1, dash: [5, 4]))
                )
            } else {
                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "在线地址")
                    InputField(placeholder: "https://example.com/config.json",
                               text: $urlText)
                        .disabled(busy)
                }
            }

            if preview != nil {
                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "显示名称")
                    InputField(placeholder: "留空使用来源名称", text: $displayName)
                        .disabled(busy)
                }
            }

            statusView
        }
        .onDrop(of: [.fileURL], isTargeted: $dragTargeted) { providers in
            handleDrop(providers)
        }
    }

    private var fileField: some View {
        Text(fileName.isEmpty ? "未选择文件" : fileName)
            .font(.system(size: Tokens.control))
            .foregroundStyle(fileName.isEmpty ? Theme.faint : Theme.text)
            .lineLimit(1)
            .truncationMode(.middle)
            .padding(.horizontal, 11)
            .frame(maxWidth: .infinity, minHeight: Tokens.inputHeight,
                   maxHeight: Tokens.inputHeight, alignment: .leading)
            .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(Theme.line, lineWidth: 1)
            )
    }

    @ViewBuilder
    private var statusView: some View {
        if busy {
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text(confirming ? "正在添加…" : "正在读取…")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.muted)
            }
        } else if let statusMessage {
            HStack(alignment: .center, spacing: 8) {
                Text(statusMessage)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
                    .fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                if httpConfirmAvailable {
                    Button("允许明文 HTTP") {
                        allowHttp()
                    }
                    .buttonStyle(SecondaryButtonStyle())
                }
            }
        }
    }

    private var footer: some View {
        HStack(spacing: 10) {
            Spacer()
            if completion != nil {
                Button("完成", action: onClose)
                    .buttonStyle(PrimaryButtonStyle())
            } else {
                Button("取消", action: close)
                    .buttonStyle(SecondaryButtonStyle())
                if preview != nil {
                    Button(confirming ? "添加中…" : "确认") { startConfirm() }
                        .buttonStyle(PrimaryButtonStyle())
                        .disabled(!canConfirm)
                }
            }
        }
    }

    private func completionView(_ completion: Completion) -> some View {
        Text(completion.message)
            .font(.system(size: Tokens.card))
            .foregroundStyle(Theme.text)
            .fixedSize(horizontal: false, vertical: true)
    }

    // MARK: - 状态与防抖自动预览

    private func setStatus(_ message: String?, httpConfirm: Bool = false) {
        statusMessage = message
        httpConfirmAvailable = httpConfirm
    }

    private func cancelPendingPreview() {
        previewVersion &+= 1
        previewTask?.cancel()
        previewTask = nil
        if let id = currentRequestId {
            currentRequestId = nil
            cancelledRequestIds.insert(id)
            Task { _ = await CustomSourceClient.cancel(requestId: id) }
        }
        previewing = false
        preview = nil
        displayName = ""
        httpConfirmAvailable = false
    }

    private func schedulePreview() {
        cancelPendingPreview()
        guard !confirming, hasInput else { return }
        let version = previewVersion
        previewTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard !Task.isCancelled, version == previewVersion else { return }
            await runPreview(version: version)
        }
    }

    private func modeChanged() {
        cancelPendingPreview()
        allowHttpInput = false
        guard hasInput else { return }
        setStatus(nil)
        schedulePreview()
    }

    private func urlChanged() {
        guard inputMode == .url else { return }
        allowHttpInput = false
        if urlText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            cancelPendingPreview()
            setStatus(nil)
            return
        }
        setStatus(nil)
        schedulePreview()
    }

    private func allowHttp() {
        allowHttpInput = true
        httpConfirmAvailable = false
        setStatus(nil)
        schedulePreview()
    }

    private func close() {
        previewTask?.cancel()
        cancelPendingPreview()
        onClose()
    }

    // MARK: - 文件选择 / 拖入

    private func chooseFile() {
        let panel = NSOpenPanel()
        panel.title = "选择自定义源文件"
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        if let last = state.settings.lastCustomSourceFolder,
           !last.isEmpty,
           FileManager.default.fileExists(atPath: last) {
            panel.directoryURL = URL(fileURLWithPath: last, isDirectory: true)
        }
        guard panel.runModal() == .OK, let url = panel.url else { return }
        let folder = url.deletingLastPathComponent().path
        if !folder.isEmpty, state.settings.lastCustomSourceFolder != folder {
            state.settings.lastCustomSourceFolder = folder
            state.settings.save()
        }
        loadFile(url)
    }

    private func loadFile(_ url: URL) {
        cancelPendingPreview()
        allowHttpInput = false
        switch CustomSourceFileGuard.read(url, maxBytes: maxInputBytes) {
        case .success(let picked):
            fileName = picked.0
            fileData = picked.1
            inputMode = .file
            setStatus(nil)
            schedulePreview()
        case .failure(let error):
            fileName = ""
            fileData = nil
            inputMode = .file
            setStatus(error.message)
        }
    }

    private func handleDrop(_ providers: [NSItemProvider]) -> Bool {
        let type = UTType.fileURL.identifier
        guard let provider = providers.first(where: { $0.hasItemConformingToTypeIdentifier(type) })
            ?? providers.first else { return false }
        provider.loadItem(forTypeIdentifier: type, options: nil) { item, _ in
            var url: URL?
            if let data = item as? Data {
                url = URL(dataRepresentation: data, relativeTo: nil)
            } else if let value = item as? URL {
                url = value
            }
            guard let url else { return }
            DispatchQueue.main.async {
                loadFile(url)
            }
        }
        return true
    }

    // MARK: - 预览

    @MainActor
    private func runPreview(version: Int) async {
        guard !confirming, !previewing, version == previewVersion else { return }
        let mode = inputMode
        let trimmedUrl = urlText.trimmingCharacters(in: .whitespacesAndNewlines)
        var filePayload: Data?
        if mode == .file {
            guard let data = fileData, !fileName.isEmpty else { return }
            filePayload = data
        } else {
            guard !trimmedUrl.isEmpty else { return }
            guard let url = URL(string: trimmedUrl),
                  let scheme = url.scheme?.lowercased(),
                  scheme == "http" || scheme == "https",
                  let host = url.host, !host.isEmpty else {
                setStatus("请输入有效的订阅地址。")
                return
            }
            if scheme == "http", !allowHttpInput {
                setStatus("该地址使用明文 HTTP", httpConfirm: true)
                return
            }
        }
        guard version == previewVersion else { return }

        let requestId = UUID().uuidString
        currentRequestId = requestId
        previewing = true
        setStatus(nil)
        defer {
            if currentRequestId == requestId {
                currentRequestId = nil
                previewing = false
            }
        }
        do {
            let initial: CustomPreview
            if mode == .file, let filePayload {
                initial = try await CustomSourceClient.preview(
                    source: "file",
                    name: fileName,
                    contentBase64: filePayload.base64EncodedString(),
                    allowHttp: allowHttpInput,
                    requestId: requestId)
            } else {
                initial = try await CustomSourceClient.preview(
                    source: "url",
                    url: trimmedUrl,
                    allowHttp: allowHttpInput,
                    requestId: requestId)
            }
            guard version == previewVersion, !Task.isCancelled,
                  !cancelledRequestIds.contains(requestId) else { return }
            var result = initial
            var warehouseTries = 0
            while result.requiresWarehouseSelection,
                  let stage = result.stagingId, warehouseTries < 8 {
                result = try await CustomSourceClient.selectWarehouse(
                    stagingId: stage,
                    index: 0,
                    allowHttp: allowHttpInput,
                    requestId: requestId)
                warehouseTries += 1
                guard version == previewVersion, !Task.isCancelled,
                      !cancelledRequestIds.contains(requestId) else { return }
            }
            guard version == previewVersion, !Task.isCancelled,
                  !cancelledRequestIds.contains(requestId) else { return }
            currentRequestId = nil
            previewing = false
            applyPreview(result)
        } catch {
            guard version == previewVersion, !Task.isCancelled,
                  !cancelledRequestIds.contains(requestId) else { return }
            currentRequestId = nil
            previewing = false
            setStatus(Self.failureMessage(for: error), httpConfirm: Self.isHttpConfirm(error))
        }
    }

    private func applyPreview(_ result: CustomPreview) {
        if result.locked {
            setStatus("无法打开该文件。")
            return
        }
        if result.manifest.format.lowercased() == "playlist",
           result.playlist?.localFileOnly != false {
            setStatus("本地直播清单请在直播页添加。")
            return
        }
        guard result.canConfirm else {
            setStatus("当前内容不支持直接导入。")
            return
        }
        if result.manifest.permissions.http, !allowHttpInput {
            setStatus("该来源使用明文 HTTP", httpConfirm: true)
            return
        }
        preview = result
        displayName = result.manifest.displayName
        httpConfirmAvailable = false
        setStatus(nil)
    }

    private static func isHttpConfirm(_ error: Error) -> Bool {
        CustomSourceUIError.display(error).kind == .httpConfirmRequired
    }

    /// 失败只给一句短提示；详细原因留在核心日志里。
    private static func failureMessage(for error: Error, importing: Bool = false) -> String {
        let custom = CustomSourceUIError.display(error)
        switch custom.kind {
        case .httpConfirmRequired:
            return "该来源使用明文 HTTP"
        case .interactionRequired, .hostConfirmRequired:
            return "该来源需要原站验证。"
        case .unsupported, .noSupportedSite:
            return importing ? "导入失败。" : "不支持该文件或无法识别。"
        case .other:
            if importing { return "导入失败。" }
            return custom.message.contains("无法打开") ? "无法读取该文件。" : "不支持该文件或无法识别。"
        }
    }

    // MARK: - 确认

    private func startConfirm() {
        guard let preview, !busy else { return }
        guard let stage = preview.stagingId, !stage.isEmpty else {
            setStatus("当前内容不支持直接导入。")
            return
        }
        guard preview.canConfirm else {
            setStatus("当前内容不支持直接导入。")
            return
        }
        confirming = true
        setStatus(nil)
        let fields = preview.manifest.settingsFields
        // 设置项 UI 已从导入弹窗隐藏：确认时使用声明的默认值，后续可在管理页调整。
        let settings = CustomSettingsValidation.initialValues(fields: fields)
        let format = preview.manifest.format.lowercased()
        let sites: [String]? = format == "tvbox"
            ? preview.tvbox?.sites.filter(\.isSupported).map(\.key) ?? []
            : nil
        let lives: [Int]? = format == "tvbox"
            ? preview.tvbox?.lives.filter(\.isImportable).map(\.index) ?? []
            : nil
        let typed = displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        let manifestName = preview.manifest.displayName.trimmingCharacters(in: .whitespacesAndNewlines)
        let name = typed.isEmpty ? (manifestName.isEmpty ? "自定义源" : manifestName) : typed
        let allowConfirmed = preview.manifest.permissions.http && allowHttpInput
        Task { @MainActor in
            defer { confirming = false }
            do {
                let result = try await CustomSourceClient.confirm(
                    stagingId: stage,
                    name: name,
                    settings: settings,
                    allowHttpConfirmed: allowConfirmed,
                    selectedSites: sites,
                    selectedLives: lives)
                if let liveImport = result.liveImport, result.sourceConfig == nil {
                    completion = Completion(
                        title: "已添加直播订阅",
                        message: Self.liveSummaryMessage(liveImport, liveResult: result.liveResult))
                    return
                }
                guard let ref = result.sourceConfig else {
                    setStatus("导入失败。")
                    return
                }
                let config = ref.makeConfig()
                let saved = await state.saveSource(config)
                guard saved else {
                    setStatus("保存来源配置失败")
                    return
                }
                if let liveImport = result.liveImport,
                   !(liveImport.added.isEmpty && liveImport.skipped.isEmpty && liveImport.errors.isEmpty) {
                    completion = Completion(
                        title: "已添加「\(config.name)」",
                        message: Self.liveSummaryMessage(liveImport, liveResult: result.liveResult))
                } else {
                    state.showToast("已添加「\(config.name)」")
                    onClose()
                }
            } catch {
                setStatus(Self.failureMessage(for: error, importing: true),
                          httpConfirm: Self.isHttpConfirm(error))
            }
        }
    }

    private static func liveSummaryMessage(_ liveImport: CustomLiveImport,
                                           liveResult: CustomLiveResult?) -> String {
        var parts: [String] = []
        if let count = liveResult?.channelCount, liveResult?.ok == true {
            parts.append("清单验证通过：\(count) 个频道")
        }
        if !liveImport.added.isEmpty {
            parts.append("已导入 \(liveImport.added.count) 个直播订阅")
        }
        if !liveImport.skipped.isEmpty {
            parts.append("跳过 \(liveImport.skipped.count) 个已有订阅")
        }
        if !liveImport.errors.isEmpty {
            parts.append("\(liveImport.errors.count) 个订阅导入失败")
        }
        return parts.isEmpty ? "已处理直播清单" : parts.joined(separator: "；")
    }
}
