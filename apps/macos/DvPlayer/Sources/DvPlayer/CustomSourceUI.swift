import SwiftUI
import DvCore

// MARK: - 弹层骨架

/// 自定义源导入 / 管理共用的居中弹层：压暗遮罩 + 深色卡片 + 可滚动正文 + 固定底栏。
/// 画法对齐 `AddSourcePicker` / `SourcesPage.formOverlay` / `ConfirmDialogView`。
struct CustomSheetContainer<Content: View, Footer: View>: View {
    let title: String
    let subtitle: String
    let onClose: () -> Void
    let canClose: Bool
    let maxWidth: CGFloat
    let maxHeight: CGFloat
    let content: Content
    let footer: Footer

    init(title: String,
         subtitle: String = "",
         maxWidth: CGFloat = 680,
         maxHeight: CGFloat = 780,
         canClose: Bool = true,
         onClose: @escaping () -> Void,
         @ViewBuilder content: () -> Content,
         @ViewBuilder footer: () -> Footer) {
        self.title = title
        self.subtitle = subtitle
        self.maxWidth = maxWidth
        self.maxHeight = maxHeight
        self.canClose = canClose
        self.onClose = onClose
        self.content = content()
        self.footer = footer()
    }

    var body: some View {
        GeometryReader { geo in
            ZStack {
                Color.black.opacity(0.45)
                    .ignoresSafeArea()
                    .contentShape(Rectangle())
                    .onTapGesture {
                        if canClose { onClose() }
                    }

                VStack(alignment: .leading, spacing: 0) {
                    HStack(alignment: .top, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(title)
                                .font(.system(size: 19, weight: .semibold))
                                .foregroundStyle(Theme.text)
                            if !subtitle.isEmpty {
                                Text(subtitle)
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.faint)
                                    .fixedSize(horizontal: false, vertical: true)
                            }
                        }
                        Spacer(minLength: 8)
                        if canClose {
                            Button(action: onClose) {
                                Image(systemName: "xmark")
                                    .font(.system(size: 11, weight: .semibold))
                                    .foregroundStyle(Theme.muted)
                                    .frame(width: 26, height: 26)
                                    .background(Theme.surfaceHover,
                                                in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                                    .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                            .help("关闭")
                        }
                    }
                    .padding(.horizontal, 20)
                    .padding(.top, 18)
                    .padding(.bottom, 14)

                    Rectangle()
                        .fill(Theme.hairline)
                        .frame(height: 1)

                    ScrollView {
                        content
                            .padding(20)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .scrollIndicators(.automatic)

                    Rectangle()
                        .fill(Theme.hairline)
                        .frame(height: 1)

                    footer
                        .padding(.horizontal, 20)
                        .padding(.vertical, 14)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                .frame(width: min(maxWidth, max(320, geo.size.width - 48)),
                       height: min(maxHeight, max(280, geo.size.height - 48)),
                       alignment: .topLeading)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
                .overlay(
                    RoundedRectangle(cornerRadius: Theme.radiusCard)
                        .stroke(Theme.line, lineWidth: 1)
                )
                // 不挂投影：靠遮罩分层、发丝描边立轮廓；外阴影会在
                // 浅色遮罩上给卡片投出一圈暗晕，看着像多裹了一层壳。
            }
        }
        .transition(.opacity)
    }
}

// MARK: - 通用小部件

struct CustomSectionHeader: View {
    let title: String
    var detail: String = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.system(size: Tokens.section, weight: .semibold))
                .foregroundStyle(Theme.text)
            if !detail.isEmpty {
                Text(detail)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

struct CustomNotice: View {
    enum Tone {
        case info
        case warning
        case danger
        case success
    }

    let text: String
    var tone: Tone = .info
    var actionTitle: String? = nil
    var action: (() -> Void)? = nil
    var secondaryTitle: String? = nil
    var secondaryAction: (() -> Void)? = nil

    private var tint: Color {
        switch tone {
        case .info: return Theme.accentInk
        case .warning: return Theme.accentInk
        case .danger: return Theme.danger
        case .success: return Theme.success
        }
    }

    private var icon: String {
        switch tone {
        case .info: return "info.circle"
        case .warning: return "exclamationmark.triangle"
        case .danger: return "xmark.octagon"
        case .success: return "checkmark.circle"
        }
    }

    var body: some View {
        HStack(alignment: .top, spacing: 9) {
            Image(systemName: icon)
                .font(.system(size: 13, weight: .semibold))
                .foregroundStyle(tint)
                .padding(.top, 1)
            VStack(alignment: .leading, spacing: 8) {
                Text(text)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(tone == .danger ? Theme.danger : Theme.text)
                    .lineSpacing(2)
                    .fixedSize(horizontal: false, vertical: true)
                if actionTitle != nil || secondaryTitle != nil {
                    HStack(spacing: 8) {
                        if let actionTitle, let action {
                            Button(actionTitle, action: action)
                                .buttonStyle(PrimaryButtonStyle())
                        }
                        if let secondaryTitle, let secondaryAction {
                            Button(secondaryTitle, action: secondaryAction)
                                .buttonStyle(SecondaryButtonStyle())
                        }
                    }
                }
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .background((tone == .danger ? Theme.danger : tint).opacity(0.10),
                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusControl)
                .stroke((tone == .danger ? Theme.danger : tint).opacity(0.35), lineWidth: 1)
        )
    }
}

/// 来源元数据 / 权限摘要：预览和管理页共用，只显示非敏感字段。
struct CustomManifestSummary: View {
    let manifest: CustomManifest
    var showIdentity: Bool = true

    private static func row(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top, spacing: 10) {
            Text(label)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.faint)
                .frame(width: 76, alignment: .leading)
            Text(value)
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.text)
                .fixedSize(horizontal: false, vertical: true)
                .textSelection(.enabled)
            Spacer(minLength: 0)
        }
    }

    private static func domainList(_ domains: [String]) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(domains, id: \.self) { domain in
                HStack(alignment: .top, spacing: 6) {
                    Image(systemName: "globe")
                        .font(.system(size: 10.5))
                        .foregroundStyle(Theme.faint)
                        .padding(.top, 2)
                    Text(domain)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.text)
                        .textSelection(.enabled)
                }
            }
        }
    }

    private static func capabilityList(_ caps: [String]) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            ForEach(Array(Set(caps)).sorted(), id: \.self) { cap in
                let label = CustomCapabilityLabel.label(cap)
                Text(label == cap ? cap : "\(label)（\(cap)）")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.text)
            }
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if showIdentity {
                if !manifest.displayName.isEmpty {
                    Self.row("声明名称", manifest.displayName)
                }
                let typeLine = manifest.formatLabel
                    + (manifest.api.isEmpty ? "" : " · 协议 \(manifest.api)")
                Self.row("类型", typeLine)
                if !manifest.author.isEmpty {
                    Self.row("作者", manifest.author)
                }
                if !manifest.version.isEmpty {
                    Self.row("版本", manifest.version)
                }
                if !manifest.definitionId.isEmpty {
                    Self.row("定义 ID", manifest.definitionId)
                }
                if !manifest.fingerprint.isEmpty {
                    Self.row("文件指纹", manifest.fingerprint)
                }
                Self.row("信任状态", manifest.trustLabel
                         + (manifest.signaturePresent ? " · 携带签名" : ""))
            }

            if !manifest.permissions.domains.isEmpty {
                FieldLabel(text: "需要访问的域名")
                Self.domainList(manifest.permissions.domains)
            }

            if !manifest.permissions.mediaDomains.isEmpty {
                FieldLabel(text: "媒体域名")
                Self.domainList(manifest.permissions.mediaDomains)
            }

            if !manifest.permissions.imageDomains.isEmpty {
                FieldLabel(text: "图片域名")
                Self.domainList(manifest.permissions.imageDomains)
            }

            if !manifest.requires.isEmpty || !manifest.permissions.capabilities.isEmpty {
                let caps = manifest.requires.isEmpty
                    ? manifest.permissions.capabilities
                    : manifest.requires
                FieldLabel(text: "声明能力")
                Self.capabilityList(caps)
            }

            if !manifest.permissions.optionalCapabilities.isEmpty {
                FieldLabel(text: "可选能力")
                Self.capabilityList(manifest.permissions.optionalCapabilities)
            }

            if !manifest.permissions.unsupported.isEmpty {
                FieldLabel(text: "不支持的能力 / 原因")
                VStack(alignment: .leading, spacing: 4) {
                    ForEach(Array(Set(manifest.permissions.unsupported)).sorted(), id: \.self) { reason in
                        HStack(alignment: .top, spacing: 6) {
                            Image(systemName: "exclamationmark.triangle")
                                .font(.system(size: 10.5))
                                .foregroundStyle(Theme.danger)
                                .padding(.top, 2)
                            Text(reason)
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.danger)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                }
            }

            if manifest.permissions.http {
                CustomNotice(
                    text: "该来源声明使用明文 HTTP。默认禁止；必须在此单独确认后才会发送明文请求（可能暴露查询参数 / 令牌）。",
                    tone: .warning)
            }

            if let previous = manifest.previousFingerprint, !previous.isEmpty,
               previous != manifest.fingerprint {
                Self.row("上一版本", previous)
            }
        }
    }
}

// MARK: - 动态设置字段

struct CustomSettingsFields: View {
    let fields: [CustomSettingsField]
    @Binding var values: [String: CustomJSONValue]

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            ForEach(fields) { field in
                CustomSettingsFieldRow(field: field, value: binding(for: field))
            }
        }
    }

    private func binding(for field: CustomSettingsField) -> Binding<CustomJSONValue> {
        Binding(get: { values[field.key] ?? field.defaultValue },
                set: { values[field.key] = $0 })
    }
}

private struct CustomSettingsFieldRow: View {
    let field: CustomSettingsField
    @Binding var value: CustomJSONValue
    @State private var numberText = ""

    private var title: String {
        field.label.isEmpty ? field.key : field.label
    }

    private var numberHint: String? {
        guard field.kind.lowercased() == "number" else { return nil }
        switch (field.min, field.max) {
        case let (min?, max?):
            return "范围 \(CustomSettingsValidation.formatNumber(min))–\(CustomSettingsValidation.formatNumber(max))"
        case let (min?, nil):
            return "不小于 \(CustomSettingsValidation.formatNumber(min))"
        case let (nil, max?):
            return "不大于 \(CustomSettingsValidation.formatNumber(max))"
        default:
            return nil
        }
    }

    private var selectedOption: CustomJSONValue {
        if field.options.contains(where: { $0.value == value }) { return value }
        if field.options.contains(where: { $0.value == field.defaultValue }) {
            return field.defaultValue
        }
        return field.options.first?.value ?? value
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 5) {
            switch field.kind.lowercased() {
            case "bool":
                Toggle(isOn: Binding(
                    get: { value.boolValue ?? field.defaultValue.boolValue ?? false },
                    set: { value = .bool($0) }
                )) {
                    HStack(spacing: 4) {
                        Text(title)
                            .font(.system(size: Tokens.card))
                            .foregroundStyle(Theme.text)
                        if field.required {
                            Text("*").foregroundStyle(Theme.danger)
                        }
                    }
                }
                .toggleStyle(DvSwitchStyle())
            case "select":
                HStack(spacing: 4) {
                    FieldLabel(text: title)
                    if field.required {
                        Text("*")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.danger)
                    }
                }
                ThemedMenu(
                    options: field.options.map { option in
                        ThemedMenuOption(value: option.value,
                                         label: option.label.isEmpty
                                             ? option.value.displayText : option.label)
                    },
                    selection: Binding(get: { selectedOption },
                                       set: { value = $0 }))
            case "number":
                HStack(spacing: 4) {
                    FieldLabel(text: title)
                    if field.required {
                        Text("*")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.danger)
                    }
                }
                InputField(placeholder: "数字", text: Binding(
                    get: { numberText },
                    set: { next in
                        numberText = next
                        let trimmed = next.trimmingCharacters(in: .whitespacesAndNewlines)
                        if let parsed = Double(trimmed), parsed.isFinite {
                            value = .number(parsed)
                        } else {
                            // 保留非法输入为字符串，让校验提示「需要数字」而不是偷偷改值。
                            value = .string(next)
                        }
                    }
                ))
                .onAppear {
                    if numberText.isEmpty { numberText = value.displayText }
                }
                .onChange(of: value) { next in
                    if let n = next.numberValue, Double(numberText) != n {
                        numberText = next.displayText
                    }
                }
            case "url":
                HStack(spacing: 4) {
                    FieldLabel(text: title)
                    if field.required {
                        Text("*")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.danger)
                    }
                }
                InputField(placeholder: "https://example.com/", text: Binding(
                    get: { value.stringValue ?? "" },
                    set: { value = .string($0) }
                ))
            default:
                HStack(spacing: 4) {
                    FieldLabel(text: title)
                    if field.required {
                        Text("*")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.danger)
                    }
                }
                InputField(placeholder: title, text: Binding(
                    get: { value.stringValue ?? "" },
                    set: { value = .string($0) }
                ))
            }

            if let hint = numberHint {
                Text(hint)
                    .font(.system(size: Tokens.micro))
                    .foregroundStyle(Theme.faint)
            }
            if !field.help.isEmpty {
                Text(field.help)
                    .font(.system(size: Tokens.micro))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }
}

// MARK: - 直播导入结果

struct CustomLiveImportSummary: View {
    let liveImport: CustomLiveImport
    var liveResult: CustomLiveResult? = nil

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            if let liveResult, liveResult.ok, let count = liveResult.channelCount {
                Text("\(liveResult.name.isEmpty ? "直播清单" : liveResult.name)：\(count) 个频道"
                     + (liveResult.groups.isEmpty ? "" : " · \(liveResult.groups.count) 个分组"))
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.text)
            }
            if !liveImport.added.isEmpty {
                FieldLabel(text: "已导入 IPTV（\(liveImport.added.count)）")
                ForEach(Array(liveImport.added.enumerated()), id: \.offset) { _, item in
                    Text("· \(item.name ?? "直播订阅")" + ((item.urlHost ?? "").isEmpty ? "" : "（\(item.urlHost ?? "")）"))
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.text)
                }
            }
            if !liveImport.skipped.isEmpty {
                FieldLabel(text: "已存在，跳过（\(liveImport.skipped.count)）")
                ForEach(Array(liveImport.skipped.enumerated()), id: \.offset) { _, item in
                    Text("· \(item.name ?? "直播订阅")：" + (item.reason ?? "已存在"))
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                }
            }
            if !liveImport.errors.isEmpty {
                FieldLabel(text: "导入失败（\(liveImport.errors.count)）")
                ForEach(Array(liveImport.errors.enumerated()), id: \.offset) { _, item in
                    Text("· \(item.name ?? "直播订阅")：" + (item.error ?? "未知错误"))
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.danger)
                }
            }
        }
    }
}

// MARK: - 表单小工具

/// 自定义源操作里统一把错误落到可读分类；业务逻辑在 DvCore。
enum CustomSourceUIError {
    static func display(_ error: Error) -> CustomSourceError {
        if let custom = error as? CustomSourceError { return custom }
        return CustomSourceError(kind: .other, message: error.localizedDescription)
    }
}

/// 文件读取前的尺寸限制（与核心一致：5 MiB 输入上限 + 包装开销）。
enum CustomSourceFileGuard {
    static let fallbackMaxBytes = 5 * 1024 * 1024 + 1024

    static func read(_ url: URL, maxBytes: Int) -> Result<(String, Data), CustomSourceError> {
        let name = url.lastPathComponent
        if let values = try? url.resourceValues(forKeys: [.fileSizeKey]),
           let size = values.fileSize, size > maxBytes {
            return .failure(CustomSourceError(
                kind: .other,
                message: "文件超过 \(maxBytes) 字节上限（\(ByteCountFormatter.string(fromByteCount: Int64(size), countStyle: .file))）"))
        }
        do {
            let data = try Data(contentsOf: url)
            guard !data.isEmpty else {
                return .failure(CustomSourceError(kind: .other, message: "文件内容为空"))
            }
            guard data.count <= maxBytes else {
                return .failure(CustomSourceError(
                    kind: .other,
                    message: "文件超过 \(maxBytes) 字节上限"))
            }
            return .success((name, data))
        } catch {
            return .failure(CustomSourceError(kind: .other,
                                              message: "读取文件失败：\(error.localizedDescription)"))
        }
    }
}
