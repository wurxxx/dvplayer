import SwiftUI
import AppKit
import UniformTypeIdentifiers
import DvCore

/// 管理已有自定义源：重命名、来源设置、站点 / 默认站点、刷新在线订阅、
/// 替换本地文件、删除。写入都走 `dv_custom_call` 的具名操作。
struct CustomSourceManageSheet: View {
    @EnvironmentObject private var state: AppState
    let config: SourceConfig
    let onClose: () -> Void

    @State private var manifest: CustomManifest?
    @State private var loading = true
    @State private var loadError: String?
    /// 在线订阅刷新是否可用；`instanceInfo` 的公共 manifest 不带订阅原址，
    /// 只从本机私有 manifest 读这个 bool（不读 / 不显示地址）。
    @State private var hasOnlineSubscription = false
    /// 订阅原址是否为明文 http://（导入时已确认，刷新沿用；只从私有 manifest 读 bool）。
    @State private var hasHttpSubscription = false

    @State private var currentName = ""

    /// 源级 HTTP 代理：存在本机源配置里（SourceConfig.proxy），不进实例状态。
    @State private var proxyInput = ""

    @State private var settingsValues: [String: CustomJSONValue] = [:]
    @State private var allowHttpConfirmed = false
    @State private var enabledSites: Set<String> = []
    @State private var hiddenSites: Set<String> = []
    @State private var defaultSite = ""
    @State private var showUnsupportedSites = true

    @State private var busyLabel: String?
    @State private var errorMessage: String?
    @State private var noticeMessage: String?
    /// 点击保存但无改动 / 名称为空时的即时提示（.info 通知条）。
    /// 不用全局 toast：弹层是盖在主窗上的子窗口，toast 画在主窗里会被盖住。
    @State private var hintMessage: String?
    @State private var hostConfirmMessage: String?
    @State private var pendingRefresh: CustomRefreshResult?

    @State private var replaceName = ""
    @State private var replaceData: Data?
    @State private var replacePreview: CustomPreview?
    @State private var replaceDragTargeted = false

    @State private var maxInputBytes = CustomSourceFileGuard.fallbackMaxBytes
    @State private var privacyOn = false
    @State private var privacyPassword = ""

    // MARK: 派生

    private var dataDir: String {
        let raw = config.dataDir?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return raw.isEmpty ? CustomSourceClient.dataDir : raw
    }

    private var assetId: String {
        let fromManifest = manifest?.assetId.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        if !fromManifest.isEmpty { return fromManifest }
        return config.base.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private var validationIssues: [String] {
        CustomSettingsValidation.issues(
            fields: manifest?.settingsFields ?? [],
            values: settingsValues)
    }

    private var supportedSites: [CustomStoredTvBoxSite] {
        manifest?.tvbox?.sites.filter { $0.status == "supported" } ?? []
    }

    private var unsupportedSites: [CustomStoredTvBoxSite] {
        manifest?.tvbox?.sites.filter { $0.status != "supported" } ?? []
    }

    private var tvboxLives: [CustomStoredTvBoxLive] {
        manifest?.tvbox?.lives ?? []
    }

    private var sheetSubtitle: String {
        let name = currentName.trimmingCharacters(in: .whitespacesAndNewlines)
        let format = manifest?.formatLabel ?? "自定义源"
        return name.isEmpty ? format : "\(name) · \(format)"
    }

    // MARK: 视图

    var body: some View {
        CustomSheetContainer(
            title: "管理自定义源",
            subtitle: sheetSubtitle,
            maxWidth: 700,
            maxHeight: 800,
            canClose: busyLabel == nil,
            onClose: close
        ) {
            if loading {
                HStack(spacing: 10) {
                    ProgressView().controlSize(.small)
                    Text("正在读取私有资产…")
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.vertical, 32)
            } else {
                content
            }
        } footer: {
            HStack(spacing: 10) {
                Spacer()
                if let busyLabel {
                    ProgressView().controlSize(.small)
                    Text(busyLabel)
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                } else {
                    // 源级字段（名称 / 代理）的唯一保存入口：一次写入全部，保存后重连生效。
                    // 常亮不置灰：禁用形态容易被读成「坏了 / 不可点」；无改动时点击
                    // 给轻提示说明原因。忙时本就不显示保存（footer 换进度指示）。
                    Button("保存") { saveAll() }
                        .buttonStyle(PrimaryButtonStyle())
                    Button("关闭", action: onClose)
                        .buttonStyle(SecondaryButtonStyle())
                }
            }
        }
        .task { await loadInitial() }
    }

    @ViewBuilder
    private var content: some View {
        VStack(alignment: .leading, spacing: 18) {
            if let loadError {
                CustomNotice(text: loadError, tone: .danger)
            }
            if let errorMessage {
                CustomNotice(text: errorMessage, tone: .danger)
            }
            if let hostConfirmMessage {
                CustomNotice(
                    text: hostConfirmMessage,
                    tone: .warning,
                    actionTitle: "确认新域名并保存",
                    action: { saveSettings(confirmHosts: true) },
                    secondaryTitle: "取消",
                    secondaryAction: { self.hostConfirmMessage = nil })
            }
            if let noticeMessage {
                CustomNotice(text: noticeMessage, tone: .success)
            }
            if let hintMessage {
                CustomNotice(text: hintMessage, tone: .info)
            }

            nameSection

            privacySection

            proxySection

            if let manifest {
                versionSection(manifest)
                if !manifest.settingsFields.isEmpty || manifest.permissions.http {
                    settingsSection(manifest)
                }
                if manifest.format.lowercased() == "tvbox", manifest.tvbox != nil {
                    tvboxSection(manifest)
                }
                replaceSection()
            }

            deleteSection
        }
    }

    private func versionSection(_ manifest: CustomManifest) -> some View {
        let raw = manifest.version.trimmingCharacters(in: .whitespacesAndNewlines)
        let versionText = raw.isEmpty ? "—" : (raw.hasPrefix("v") ? raw : "v\(raw)")
        return HStack(spacing: 12) {
            Text("版本")
                .font(.system(size: Tokens.caption))
                .foregroundStyle(Theme.muted)
            Text(versionText)
                .font(.system(size: Tokens.card, weight: .medium))
                .foregroundStyle(Theme.text)
            Spacer(minLength: 0)
        }
    }

    private var nameSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            CustomSectionHeader(
                title: "显示名称",
                detail: "只改本机服务器列表里的显示名；不改来源声明名称或私有资产。")
            InputField(placeholder: "名称", text: $currentName)
        }
    }

    private var privacySection: some View {
        VStack(alignment: .leading, spacing: 8) {
            CustomSectionHeader(
                title: "隐私服务器",
                detail: privacyOn ? "已设为隐私服务器，从常规列表隐藏" : "开启后从常规列表隐藏，需长按标题进入")
            Toggle("隐私服务器", isOn: Binding(
                get: { privacyOn },
                set: { newValue in
                    if newValue {
                        privacyOn = true
                    } else {
                        Task {
                            busyLabel = "正在取消隐藏…"
                            let ok = await state.unhidePrivateSource(config.id)
                            busyLabel = nil
                            if ok {
                                privacyOn = false
                                privacyPassword = ""
                                noticeMessage = "已取消隐藏"
                            } else {
                                errorMessage = "取消隐藏失败"
                            }
                        }
                    }
                }
            ))
            .font(.system(size: Tokens.card))
            .foregroundStyle(Theme.text)
            .toggleStyle(DvSwitchStyle())
            .disabled(busyLabel != nil)
            if privacyOn {
                VStack(alignment: .leading, spacing: 6) {
                    InputField(placeholder: "隐私访问密码（留空免密）", text: $privacyPassword)
                        .disabled(busyLabel != nil)
                    HStack(spacing: 8) {
                        Button("设置隐私密码") {
                            Task {
                                busyLabel = "正在设置…"
                                let ok = await state.setPrivatePassword(privacyPassword, for: config.id)
                                busyLabel = nil
                                if ok {
                                    noticeMessage = privacyPassword.isEmpty ? "隐私密码已清除" : "隐私密码已设置"
                                } else {
                                    errorMessage = "设置失败"
                                }
                            }
                        }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(busyLabel != nil || privacyPassword.isEmpty)
                        Button("清除隐私密码") {
                            Task {
                                busyLabel = "正在清除…"
                                let ok = await state.clearPrivatePassword(for: config.id)
                                busyLabel = nil
                                if ok {
                                    privacyPassword = ""
                                    noticeMessage = "隐私密码已清除，下次免密进入"
                                } else {
                                    errorMessage = "清除失败"
                                }
                            }
                        }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(busyLabel != nil)
                    }
                }
            }
        }
        .onAppear {
            privacyOn = state.isPrivateSource(config.id)
        }
    }

    private var proxySection: some View {
        VStack(alignment: .leading, spacing: 8) {
            CustomSectionHeader(
                title: "HTTP 代理（可选）",
                detail: "这个源的接口、海报和播放请求都会走这个代理；留空表示直连。")
            InputField(placeholder: "http://127.0.0.1:7890", text: $proxyInput)
        }
    }

    private func settingsSection(_ manifest: CustomManifest) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            CustomSectionHeader(
                title: "来源设置",
                detail: "保存在本机实例状态；站点地址改变会要求确认新的授权域名。")
            if !manifest.settingsFields.isEmpty {
                CustomSettingsFields(fields: manifest.settingsFields, values: $settingsValues)
            }
            if manifest.permissions.http {
                VStack(alignment: .leading, spacing: 5) {
                    Toggle("允许此来源使用明文 HTTP", isOn: $allowHttpConfirmed)
                        .font(.system(size: Tokens.card))
                        .foregroundStyle(Theme.text)
                        .toggleStyle(DvSwitchStyle())
                    Text("默认禁止；勾选并保存即确认允许此来源以明文 HTTP 请求。令牌与查询参数可能被链路中的第三方看到。")
                        .font(.system(size: Tokens.micro))
                        .foregroundStyle(Theme.faint)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            if !validationIssues.isEmpty {
                Text("请先修正设置：" + validationIssues.joined(separator: "；"))
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.danger)
                    .fixedSize(horizontal: false, vertical: true)
            }
            HStack(spacing: 8) {
                Button(busyLabel != nil ? "保存中…" : "保存设置") {
                    saveSettings(confirmHosts: false)
                }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(busyLabel != nil || !validationIssues.isEmpty)
            }
        }
    }

    private func tvboxSection(_ manifest: CustomManifest) -> some View {
        let supported = supportedSites
        let unsupported = unsupportedSites
        let enabledOptions = supported.filter { enabledSites.contains($0.key) }
        let defaultBinding = Binding<String>(
            get: {
                if enabledOptions.contains(where: { $0.key == defaultSite }) { return defaultSite }
                return enabledOptions.first?.key ?? ""
            },
            set: { defaultSite = $0 }
        )
        return VStack(alignment: .leading, spacing: 10) {
            CustomSectionHeader(
                title: "站点与默认站点",
                detail: "一个订阅为一个管理单元；点播站点受其下统一管理，不创建数十张服务器卡片。默认站点只从已启用站点中选。")
            if supported.isEmpty {
                CustomNotice(text: "该配置没有可用的点播站点。", tone: .info)
            } else {
                LazyVStack(alignment: .leading, spacing: 10) {
                    ForEach(supported) { site in
                        VStack(alignment: .leading, spacing: 4) {
                            HStack(spacing: 10) {
                                Toggle(isOn: Binding(
                                    get: { enabledSites.contains(site.key) },
                                    set: { on in
                                        if on {
                                            enabledSites.insert(site.key)
                                        } else {
                                            enabledSites.remove(site.key)
                                            if defaultSite == site.key { defaultSite = "" }
                                        }
                                    }
                                )) {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(site.name.isEmpty ? site.key : site.name)
                                            .font(.system(size: Tokens.card, weight: .medium))
                                            .foregroundStyle(Theme.text)
                                            .lineLimit(1)
                                        HStack(spacing: 5) {
                                            Text(site.key)
                                                .font(.system(size: Tokens.micro, design: .monospaced))
                                                .foregroundStyle(Theme.faint)
                                                .lineLimit(1)
                                            if site.searchable { manageBadge("可搜索") }
                                            if site.quickSearch { manageBadge("快速搜索") }
                                            if site.filterable { manageBadge("可筛选") }
                                            if site.http { manageBadge("明文 HTTP", danger: true) }
                                        }
                                    }
                                }
                                .toggleStyle(ThemedCheckbox())
                                Toggle("隐藏", isOn: Binding(
                                    get: { hiddenSites.contains(site.key) },
                                    set: { on in
                                        if on { hiddenSites.insert(site.key) }
                                        else { hiddenSites.remove(site.key) }
                                    }
                                ))
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.muted)
                                .toggleStyle(ThemedCheckbox())
                                .help("隐藏这个站点对应的首页媒体库入口；不影响搜索 / 详情。")
                            }
                            if hiddenSites.contains(site.key) {
                                Text("已隐藏：首页不显示媒体库入口，搜索与详情仍可用。")
                                    .font(.system(size: Tokens.micro))
                                    .foregroundStyle(Theme.faint)
                                    .padding(.leading, 22)
                            }
                        }
                    }
                }
                HStack(spacing: 9) {
                    FieldLabel(text: "默认站点")
                    ThemedMenu(
                        options: enabledOptions.map { site in
                            ThemedMenuOption(value: site.key,
                                             label: site.name.isEmpty ? site.key : site.name)
                        },
                        selection: defaultBinding,
                        disabled: enabledOptions.isEmpty)
                    if enabledOptions.isEmpty {
                        Text("启用至少一个站点后可选择")
                            .font(.system(size: Tokens.micro))
                            .foregroundStyle(Theme.faint)
                    }
                }
                Button(busyLabel != nil ? "保存中…" : "保存站点设置") {
                    saveSettings(confirmHosts: false, includeSites: true)
                }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(busyLabel != nil || enabledOptions.isEmpty || !validationIssues.isEmpty)
            }

            if !unsupported.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Button {
                        showUnsupportedSites.toggle()
                    } label: {
                        HStack(alignment: .top, spacing: 8) {
                            Image(systemName: showUnsupportedSites ? "chevron.down" : "chevron.right")
                                .font(.system(size: 11, weight: .semibold))
                                .foregroundStyle(Theme.muted)
                                .padding(.top, 3)
                            CustomSectionHeader(
                                title: "不支持的站点（\(unsupported.count)）",
                                detail: "这些站点需要外部运行环境或未通过校验，不会被启用，也不会被当作可播放来源。")
                            Spacer(minLength: 0)
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    if showUnsupportedSites {
                        LazyVStack(alignment: .leading, spacing: 6) {
                            ForEach(unsupported) { site in
                                VStack(alignment: .leading, spacing: 2) {
                                    HStack(spacing: 8) {
                                        Text(site.name.isEmpty ? site.key : site.name)
                                            .font(.system(size: Tokens.caption, weight: .medium))
                                            .foregroundStyle(Theme.text)
                                        Spacer(minLength: 0)
                                        Text("不可用")
                                            .font(.system(size: Tokens.micro, weight: .semibold))
                                            .foregroundStyle(Theme.danger)
                                    }
                                    if !site.reason.isEmpty {
                                        Text(site.reason)
                                            .font(.system(size: Tokens.micro))
                                            .foregroundStyle(Theme.faint)
                                            .fixedSize(horizontal: false, vertical: true)
                                    }
                                }
                            }
                        }
                        .padding(10)
                        .background(Theme.surface.opacity(0.6),
                                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                }
            }

            if !tvboxLives.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "直播入口（\(tvboxLives.count)）")
                    ForEach(tvboxLives) { live in
                        HStack(spacing: 8) {
                            Text(live.name.isEmpty ? "直播入口" : live.name)
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.text)
                                .lineLimit(1)
                            Spacer(minLength: 0)
                            Text(live.status == "validate"
                                 ? "可验证 / 已导入 IPTV"
                                 : (live.reason.isEmpty ? "不可用" : live.reason))
                                .font(.system(size: Tokens.micro))
                                .foregroundStyle(live.status == "validate" ? Theme.muted : Theme.danger)
                                .lineLimit(2)
                        }
                    }
                    Text("直播清单在导入或刷新时单独确认后交给 IPTV 管理；删除此来源不会删除独立添加的 IPTV 订阅。")
                        .font(.system(size: Tokens.micro))
                        .foregroundStyle(Theme.faint)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    private func manageBadge(_ text: String, danger: Bool = false) -> some View {
        Text(text)
            .font(.system(size: 10, weight: .medium))
            .foregroundStyle(danger ? Theme.danger : Theme.muted)
            .padding(.horizontal, 5)
            .padding(.vertical, 1)
            .background((danger ? Theme.danger : Theme.line).opacity(0.14),
                        in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
    }

    private func refreshSection(_ manifest: CustomManifest) -> some View {
        VStack(alignment: .leading, spacing: 9) {
            CustomSectionHeader(
                title: "在线订阅",
                detail: "刷新先在临时区验证再原子替换；内容 / 权限变化或已启用站点消失时需要确认，不会自动换源。")
            if hasOnlineSubscription {
                Button(busyLabel != nil ? "处理中…" : "刷新在线订阅") {
                    refreshSubscription(confirmChanges: false, confirmRemovedSites: false)
                }
                .buttonStyle(SecondaryButtonStyle())
                .disabled(busyLabel != nil)
            } else {
                Text("本地导入的来源没有在线订阅地址，不需要刷新；可直接替换文件。")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if let pending = pendingRefresh {
                VStack(alignment: .leading, spacing: 8) {
                    CustomNotice(
                        text: pending.removedSites.isEmpty
                            ? "在线订阅内容或权限发生变化，需要确认后才会替换。"
                            : "订阅更新会移除已启用但已消失的站点，不会自动换源；需要确认。",
                        tone: .warning)
                    if !pending.changes.isEmpty {
                        FieldLabel(text: "变化")
                        ForEach(Array(pending.changes.enumerated()), id: \.offset) { _, change in
                            Text("· \(change)")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.text)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    if !pending.removedSites.isEmpty {
                        FieldLabel(text: "将移除的站点")
                        ForEach(pending.removedSites, id: \.self) { key in
                            Text("· \(siteName(for: key) ?? key)")
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.danger)
                        }
                    }
                    if let fingerprint = pending.newFingerprint, !fingerprint.isEmpty {
                        Text("新指纹：\(fingerprint)")
                            .font(.system(size: Tokens.micro, design: .monospaced))
                            .foregroundStyle(Theme.faint)
                            .textSelection(.enabled)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    HStack(spacing: 8) {
                        Button(busyLabel != nil ? "更新中…" : "确认更新") {
                            refreshSubscription(confirmChanges: true,
                                                confirmRemovedSites: !pending.removedSites.isEmpty)
                        }
                        .buttonStyle(PrimaryButtonStyle())
                        .disabled(busyLabel != nil)
                        Button("取消") { pendingRefresh = nil }
                            .buttonStyle(SecondaryButtonStyle())
                            .disabled(busyLabel != nil)
                    }
                }
                .padding(12)
                .background(Theme.surfaceHover.opacity(0.6),
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            }
        }
    }

    private func siteName(for key: String) -> String? {
        if let site = supportedSites.first(where: { $0.key == key })
            ?? unsupportedSites.first(where: { $0.key == key }) {
            return site.name.isEmpty ? site.key : site.name
        }
        return nil
    }

    private func replaceSection() -> some View {
        VStack(alignment: .leading, spacing: 10) {
            CustomSectionHeader(
                title: "替换本地文件",
                detail: "用新的本地文件替换该来源内容：先预览校验，保存或点替换一步生效；失败或取消保留旧版本与进度。")
            HStack(spacing: 8) {
                Button("选择新文件…") { chooseReplaceFile() }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(busyLabel != nil)
                if !replaceName.isEmpty {
                    Text("\(replaceName)" + (replaceData.map {
                        "（" + ByteCountFormatter.string(fromByteCount: Int64($0.count), countStyle: .file) + "）"
                    } ?? ""))
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                    Button(busyLabel != nil ? "校验中…" : "校验新文件") {
                        previewReplacement()
                    }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(busyLabel != nil)
                }
            }
            if replaceDragTargeted {
                Text("松开以选择新文件")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.accentInk)
            }
            if let replacePreview {
                if replacePreview.stagingId != nil {
                    VStack(alignment: .leading, spacing: 8) {
                        CustomManifestSummary(manifest: replacePreview.manifest)
                        HStack(spacing: 8) {
                            Button(busyLabel != nil ? "处理中…" : "替换来源内容") {
                                replaceAsset()
                            }
                            .buttonStyle(PrimaryButtonStyle())
                            .disabled(busyLabel != nil)
                            Button("取消") {
                                clearReplacement()
                            }
                            .buttonStyle(SecondaryButtonStyle())
                            .disabled(busyLabel != nil)
                        }
                    }
                } else {
                    CustomNotice(text: "无法识别新文件", tone: .danger)
                }
            }
        }
        .onDrop(of: [.fileURL], isTargeted: $replaceDragTargeted) { providers in
            handleReplaceDrop(providers)
        }
    }

    private var deleteSection: some View {
        VStack(alignment: .leading, spacing: 9) {
            CustomSectionHeader(
                title: "删除来源",
                detail: "删除会清理本机私有文件、实例设置、观看记录与收藏；已导入 IPTV 的直播订阅会保留。")
            Button("删除自定义源") {
                confirmDelete()
            }
            .buttonStyle(DangerButtonStyle())
            .disabled(busyLabel != nil)
        }
    }

    // MARK: 加载 / 刷新状态

    private func loadInitial() async {
        loading = true
        loadError = nil
        currentName = config.name
        proxyInput = config.proxy ?? ""
        let dir = dataDir

        // 优先走核心 `instanceInfo`：拿到当前实例合并后的设置值、HTTP 确认与
        // TVBox 启用 / 默认 / 隐藏站点，不能用字段默认值覆盖已保存设置。
        if let info = try? await CustomSourceClient.instanceInfo(
            dataDir: dir, instanceId: config.id, assetId: config.base) {
            applyInfo(info)
        } else {
            // 旧核心 / 私有资产缺失时的只读兜底。
            let loadedState = CustomLocalStore.loadState(dataDir: dir, instanceId: config.id)
            applyInstanceState(loadedState)
            var loadedManifest = CustomLocalStore.loadManifest(dataDir: dir, assetId: config.base)
            if loadedManifest == nil {
                loadedManifest = (try? await CustomSourceClient.listAssets(dataDir: dir))?
                    .first(where: { $0.assetId == config.base })
            }
            if let loadedManifest {
                manifest = loadedManifest
                settingsValues = CustomSettingsValidation.initialValues(
                    fields: loadedManifest.settingsFields,
                    existing: loadedState.settings)
                hasOnlineSubscription = loadedManifest.hasOnlineSubscription
                hasHttpSubscription = loadedManifest.hasHttpSubscription
                if !loadedManifest.permissions.http { allowHttpConfirmed = false }
            } else {
                loadError = "未找到该自定义源的私有资产（可能已被删除、迁移，或数据目录不可读）。仍可删除来源配置。"
            }
        }
        if let diagnostics = try? await CustomSourceClient.diagnostics() {
            maxInputBytes = diagnostics.maxInputBytes
        }
        loading = false
    }

    private func applyInfo(_ info: CustomInstanceInfo) {
        let merged = info.mergedManifest
        manifest = merged
        settingsValues = CustomSettingsValidation.initialValues(
            fields: merged.settingsFields,
            existing: info.settings)
        allowHttpConfirmed = merged.permissions.http ? info.allowHttpConfirmed : false
        enabledSites = Set(info.enabledSites)
        hiddenSites = Set(info.hiddenSites)
        defaultSite = info.defaultSite ?? ""
        // `instanceInfo` 的公共 manifest 不带订阅原址；只读本机私有
        // manifest 的「是否有订阅地址」bool（不读取 / 不显示地址）。
        if info.manifest.hasOnlineSubscription {
            hasOnlineSubscription = true
        }
        let asset = info.assetId.isEmpty ? assetId : info.assetId
        if let local = CustomLocalStore.loadManifest(dataDir: dataDir, assetId: asset) {
            if !info.manifest.hasOnlineSubscription {
                hasOnlineSubscription = local.hasOnlineSubscription
            }
            hasHttpSubscription = local.hasHttpSubscription
        }
    }

    private func applyInstanceState(_ snapshot: CustomInstanceState) {
        allowHttpConfirmed = snapshot.allowHttpConfirmed
        enabledSites = Set(snapshot.enabledSites)
        hiddenSites = Set(snapshot.hiddenSites)
        defaultSite = snapshot.defaultSite ?? ""
    }

    /// 设置 / 刷新 / 替换成功后重读实例当前值和 manifest，避免界面显示旧值。
    /// 优先 `instanceInfo`；失败再退回只读文件兜底。
    private func reloadAfterChange(fallbackManifest: CustomManifest? = nil) async {
        let dir = dataDir
        if let info = try? await CustomSourceClient.instanceInfo(
            dataDir: dir, instanceId: config.id, assetId: config.base) {
            applyInfo(info)
            return
        }
        let snapshot = CustomLocalStore.loadState(dataDir: dir, instanceId: config.id)
        applyInstanceState(snapshot)
        let asset = fallbackManifest?.assetId.isEmpty == false
            ? (fallbackManifest?.assetId ?? assetId)
            : assetId
        if let stored = CustomLocalStore.loadManifest(dataDir: dir, assetId: asset) {
            manifest = stored
            settingsValues = CustomSettingsValidation.initialValues(
                fields: stored.settingsFields,
                existing: snapshot.settings)
            hasOnlineSubscription = stored.hasOnlineSubscription
            hasHttpSubscription = stored.hasHttpSubscription
            if !stored.permissions.http { allowHttpConfirmed = false }
        } else if let fallbackManifest {
            manifest = fallbackManifest
            settingsValues = CustomSettingsValidation.initialValues(
                fields: fallbackManifest.settingsFields,
                existing: snapshot.settings)
        }
    }

    private func handle(error: Error) {
        let custom = CustomSourceUIError.display(error)
        errorMessage = custom.message
    }

    // MARK: 操作

    private func close() {
        if busyLabel == nil { onClose() }
    }

    // MARK: 源级字段（名称 / 代理）统一保存

    /// 去首尾空白后的名称草稿。
    private var trimmedName: String {
        currentName.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 去首尾空白后的代理草稿。
    private var trimmedProxy: String {
        proxyInput.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    /// 点保存是否真会落笔：不在忙、名称去空白后非空，且草稿与设置里的
    /// 最新配置有差异。按钮常亮，此判据决定点击无改动时给什么提示；
    /// 与保存落笔前的 `hasChanges` 复核同一比较口径，不会启停各说各话。
    private var canSaveAll: Bool {
        CustomSourceDraft.canSave(busy: busyLabel != nil,
                                  latest: latestConfig,
                                  name: currentName,
                                  proxy: proxyInput)
    }

    /// 设置里的最新配置：弹层的 `config` 是打开时的快照，本会话保存过之后
    /// 就以设置里的为准，避免拿旧快照整体覆盖别的改动。
    private var latestConfig: SourceConfig {
        state.settings.sources.first(where: { $0.id == config.id }) ?? config
    }

    /// 统一保存：显示名称与 HTTP 代理一次写入本机源配置（与其他源类型编辑
    /// 弹层同形态：一个保存按钮保存全部源级字段），保存后整轮重连生效。
    /// 基准始终是设置里的最新配置，名称与代理不再各拿旧快照互相覆盖。
    private func saveAll() {
        guard busyLabel == nil else { return }
        // 保存纳入替换：选了替换文件时保存先处理替换分支，不再进名称 / 代理
        // 保存；一步完成替换，无确认门。
        guard replaceName.isEmpty else {
            saveReplacement()
            return
        }
        guard canSaveAll else {
            // 常亮：无改动时点击不能静默，当场给轻提示。
            hintMessage = trimmedName.isEmpty ? "名称不能为空" : "尚无改动，无需保存"
            return
        }
        let name = trimmedName
        let proxy = trimmedProxy
        busyLabel = "正在保存…"
        errorMessage = nil
        noticeMessage = nil
        hintMessage = nil
        Task { @MainActor in
            defer { busyLabel = nil }
            let latest = latestConfig
            guard CustomSourceDraft.hasChanges(latest, name: name, proxy: proxy) else {
                // 点击到落笔之间最新配置已与草稿一致（别处保存过同样的值）：
                // 无需再写，把输入同步到基准并给出反馈，不停在没反应上；
                // 保存已完成，关弹层回主界面。
                currentName = latest.name
                proxyInput = latest.proxy ?? ""
                noticeMessage = "已保存"
                onClose()
                return
            }
            let updated = CustomSourceDraft.merged(latest, name: name, proxy: proxy)
            let ok = await state.saveSource(updated)
            if ok {
                currentName = name
                proxyInput = proxy
                noticeMessage = "已保存"
                // 名称 / 代理保存成功即关弹层回主界面（正常表单交互预期）。
                onClose()
            } else {
                errorMessage = "保存失败，请检查本机存储权限后重试"
            }
        }
    }

    /// 保存纳入替换的替换分支：未校验先自动校验；校验出可用 staging 后一步
    /// 完成替换（confirmChanges 恒 true），无确认门。校验失败 / 无法识别时
    /// 停在校验体写好的错误提示上，不碰替换。
    private func saveReplacement() {
        guard busyLabel == nil else { return }
        let plan = CustomSourceDraft.saveAction(hasReplacementFile: !replaceName.isEmpty,
                                                staged: replacePreview?.stagingId != nil)
        errorMessage = nil
        noticeMessage = nil
        hintMessage = nil
        busyLabel = "正在处理替换…"
        Task { @MainActor in
            defer { busyLabel = nil }
            if case .validateReplacement = plan {
                busyLabel = "正在校验新文件…"
                await runPreviewReplacement()
            }
            // 校验失败 / 文件无法识别：停在这里，errorMessage 已由校验体写入。
            guard replacePreview?.stagingId != nil else { return }
            busyLabel = "正在替换来源内容…"
            await runReplaceAsset()
        }
    }

    private func saveSettings(confirmHosts: Bool, includeSites: Bool = false) {
        guard let manifest, busyLabel == nil else { return }
        let issues = validationIssues
        guard issues.isEmpty else {
            errorMessage = "请先修正设置：" + issues.joined(separator: "；")
            return
        }
        var enabledList: [String]? = nil
        var defaultOpt: String? = nil
        var hiddenList: [String]? = nil
        if includeSites {
            let keys = supportedSites.map(\.key)
            let chosen = keys.filter { enabledSites.contains($0) }
            guard !chosen.isEmpty else {
                errorMessage = "至少启用一个可用站点"
                return
            }
            let fallbackDefault = chosen.first ?? ""
            let wanted = chosen.contains(defaultSite) ? defaultSite : fallbackDefault
            enabledList = chosen
            defaultOpt = wanted.isEmpty ? nil : wanted
            hiddenList = keys.filter { hiddenSites.contains($0) }
        }
        errorMessage = nil
        noticeMessage = nil
        hostConfirmMessage = nil
        busyLabel = includeSites ? "正在保存站点设置…" : "正在保存设置…"
        let settings = settingsValues
        let allow: Bool? = manifest.permissions.http ? allowHttpConfirmed : nil
        let asset = assetId
        let dir = dataDir
        let instanceId = config.id
        let confirm = confirmHosts ? true : nil
        Task { @MainActor in
            defer { busyLabel = nil }
            do {
                let updated = try await CustomSourceClient.updateSettings(
                    dataDir: dir,
                    assetId: asset,
                    instanceId: instanceId,
                    settings: settings,
                    confirmHosts: confirm,
                    allowHttpConfirmed: allow,
                    enabledSites: enabledList,
                    defaultSite: defaultOpt,
                    hiddenSites: hiddenList)
                await reloadAfterChange(fallbackManifest: updated)
                await state.connectAll()
                hostConfirmMessage = nil
                noticeMessage = includeSites ? "站点设置已保存" : "设置已保存"
            } catch {
                let custom = CustomSourceUIError.display(error)
                if custom.kind == .hostConfirmRequired {
                    hostConfirmMessage = custom.message
                } else {
                    handle(error: error)
                }
            }
        }
    }

    private func refreshSubscription(confirmChanges: Bool, confirmRemovedSites: Bool) {
        guard busyLabel == nil else { return }
        errorMessage = nil
        noticeMessage = nil
        busyLabel = "正在检查在线订阅…"
        let dir = dataDir
        let asset = assetId
        // 内容 HTTP 需要用户当前确认；订阅原址本身是 http:// 时沿用导入时
        // 已做过的明确确认，不自动降级 https。
        let allowHttp = allowHttpConfirmed || hasHttpSubscription
        Task { @MainActor in
            defer { busyLabel = nil }
            do {
                let result = try await CustomSourceClient.refresh(
                    dataDir: dir,
                    assetId: asset,
                    allowHttp: allowHttp,
                    confirmChanges: confirmChanges,
                    confirmRemovedSites: confirmRemovedSites)
                if result.requiresConfirmation {
                    pendingRefresh = result
                } else if result.updated {
                    pendingRefresh = nil
                    await reloadAfterChange(fallbackManifest: result.manifest)
                    await state.connectAll()
                    noticeMessage = result.changes.isEmpty
                        ? "在线订阅已更新"
                        : "在线订阅已更新：" + result.changes.joined(separator: "；")
                } else if result.upToDate {
                    pendingRefresh = nil
                    await reloadAfterChange(fallbackManifest: result.manifest)
                    noticeMessage = "在线订阅已是最新"
                } else {
                    pendingRefresh = nil
                    noticeMessage = "在线订阅未变化"
                }
            } catch {
                handle(error: error)
            }
        }
    }

    private func chooseReplaceFile() {
        let panel = NSOpenPanel()
        panel.title = "选择用于替换的本地文件"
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
        loadReplaceFile(url)
    }

    private func loadReplaceFile(_ url: URL) {
        errorMessage = nil
        noticeMessage = nil
        replacePreview = nil
        switch CustomSourceFileGuard.read(url, maxBytes: maxInputBytes) {
        case .success(let picked):
            replaceName = picked.0
            replaceData = picked.1
            previewReplacement()
        case .failure(let error):
            replaceName = ""
            replaceData = nil
            errorMessage = error.message
        }
    }

    private func handleReplaceDrop(_ providers: [NSItemProvider]) -> Bool {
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
                loadReplaceFile(url)
            }
        }
        return true
    }

    private func clearReplacement() {
        replaceName = ""
        replaceData = nil
        replacePreview = nil
    }

    private func previewReplacement() {
        guard let data = replaceData, !replaceName.isEmpty, busyLabel == nil else { return }
        errorMessage = nil
        noticeMessage = nil
        busyLabel = "正在校验新文件…"
        Task { @MainActor in
            defer { busyLabel = nil }
            await runPreviewReplacement()
        }
    }

    /// 校验主体：跑核心 preview 并把结果写进状态；供校验按钮与保存
    /// （保存纳入替换）共用，busy 态由调用方管理。
    private func runPreviewReplacement() async {
        guard let data = replaceData, !replaceName.isEmpty else { return }
        let dir = dataDir
        let name = replaceName
        let allowConfirmed = allowHttpConfirmed
        do {
            let result = try await CustomSourceClient.preview(
                dataDir: dir,
                source: "file",
                name: name,
                contentBase64: data.base64EncodedString(),
                allowHttp: allowConfirmed)
            if result.locked {
                replacePreview = nil
                errorMessage = "无法打开该来源文件"
            } else {
                replacePreview = result
                if result.stagingId == nil {
                    errorMessage = "新文件无法识别为可导入的来源"
                }
            }
        } catch {
            replacePreview = nil
            handle(error: error)
        }
    }

    private func replaceAsset() {
        guard let preview = replacePreview, preview.stagingId != nil,
              busyLabel == nil, manifest != nil else { return }
        errorMessage = nil
        noticeMessage = nil
        busyLabel = "正在替换来源内容…"
        Task { @MainActor in
            defer { busyLabel = nil }
            await runReplaceAsset()
        }
    }

    /// 替换主体：跑核心 updateAsset 并处理成功 / 失败反馈；供替换按钮与
    /// 保存（保存纳入替换）共用，busy 态由调用方管理。confirmChanges
    /// 恒 true：一步完成替换，无确认门；失败时核心保留旧版本。
    /// 成功即关弹层回主界面：释放 busy、清替换槽同步完成，成功提示与
    /// 变更列表走全局 Toast（弹层关闭后仍可见）；刷新 / 收敛 / 重连链
    /// 放后台 Task 继续，不占住界面操作。
    private func runReplaceAsset() async {
        guard let preview = replacePreview, let stage = preview.stagingId,
              manifest != nil else { return }
        let dir = dataDir
        let asset = assetId
        do {
            let result = try await CustomSourceClient.updateAsset(
                dataDir: dir,
                assetId: asset,
                stagingId: stage,
                confirmChanges: true)
            if result.requiresConfirmation {
                // 防御：当前协议下变化门随 confirmChanges: true 跳过、本路径
                // 不再回报需确认（不可达）；若将来核心给本路径加其它确认项，
                // 停手保留旧版本、不自动替换。
                errorMessage = "新文件触发其它确认项，未执行替换，已保留旧版本"
                return
            }
            guard result.updated else {
                errorMessage = "核心未完成替换"
                return
            }
            // 成功即收线：busy 只覆盖替换动作本身；刷新 / 收敛 / 重连链放后台
            // 继续，弹层立刻可操作。重连耗时取决于最慢的源（挂载 / 登录 /
            // 库刷新，均无总超时），不能占住保存流程；重连结果走既有连接状态展示。
            clearReplacement()
            let doneText = result.changes.isEmpty
                ? "来源内容已替换"
                : "来源内容已替换：" + result.changes.joined(separator: "；")
            noticeMessage = doneText
            // 弹层关闭后本弹层内的 notice 看不见：成功提示与变更列表走全局
            // Toast（主窗底部，不随弹层消失）。
            state.showToast(doneText)
            onClose()
            Task { @MainActor in
                await reloadAfterChange(fallbackManifest: result.manifest)
                await reconcileTvBoxStateAfterReplace(assetId: asset)
                await state.connectAll()
            }
        } catch {
            handle(error: error)
        }
    }

    /// 替换文件后 TVBox 的站点列表可能变化：把实例里已启用 / 默认 / 隐藏
    /// 站点收敛到新配置里仍受支持的 key，避免重连时报「没有已启用的受支持站点」。
    private func reconcileTvBoxStateAfterReplace(assetId: String) async {
        guard let manifest, manifest.format.lowercased() == "tvbox",
              let tvbox = manifest.tvbox else { return }
        let supportedKeys = tvbox.sites.filter { $0.status == "supported" }.map(\.key)
        let currentEnabled = enabledSites
        var kept = supportedKeys.filter { currentEnabled.contains($0) }
        if kept.isEmpty { kept = Array(supportedKeys.prefix(1)) }
        let keptHidden = supportedKeys.filter { hiddenSites.contains($0) }
        let keptDefault = kept.contains(defaultSite) ? defaultSite : (kept.first ?? "")
        let changed = Set(kept) != currentEnabled
            || Set(keptHidden) != hiddenSites
            || keptDefault != defaultSite
        guard changed else { return }
        let issues = validationIssues
        guard issues.isEmpty else { return }
        let allow: Bool? = manifest.permissions.http ? allowHttpConfirmed : nil
        do {
            _ = try await CustomSourceClient.updateSettings(
                dataDir: dataDir,
                assetId: assetId,
                instanceId: config.id,
                settings: settingsValues,
                allowHttpConfirmed: allow,
                enabledSites: kept,
                defaultSite: keptDefault.isEmpty ? nil : keptDefault,
                hiddenSites: keptHidden)
            await reloadAfterChange()
        } catch {
            // 收敛失败不覆盖已成功的替换提示；用户可稍后在站点设置里手动修正。
        }
    }

    private func confirmDelete() {
        // 删除提示用设置里的最新名称：本会话改过名时不拿弹层旧快照。
        let displayName = latestConfig.name
        state.askConfirm(
            title: "删除自定义源",
            message: "删除「\(displayName)」？\n将从本机清除该来源的私有文件、实例设置、观看记录与收藏；已导入 IPTV 的直播订阅会保留。",
            confirmTitle: "删除"
        ) {
            Task { @MainActor in
                busyLabel = "正在删除…"
                defer { busyLabel = nil }
                await state.removeSource(config.id)
                onClose()
                state.showToast("已删除「\(displayName)」")
            }
        }
    }
}

/// 保存按钮的第一步动作（保存纳入替换）。
enum SaveAction: Equatable {
    /// 没有选替换文件：走名称 / 代理保存。
    case sourceFields
    /// 替换文件未校验：先自动校验，校验出可用 staging 再继续替换。
    case validateReplacement
    /// 替换文件已校验：一步执行替换（confirmChanges 恒 true，无确认门）。
    case applyReplacement
}

/// 自定义源管理页的保存草稿合并：显示名称与 HTTP 代理一次写进最新保存的源配置。
/// 基准永远是设置里的最新配置——表单字段不再各拿弹层打开时的旧快照整体覆盖，
/// 保存一个字段不会把另一个字段（或别处保存的改动）冲回去。
enum CustomSourceDraft {
    static func merged(_ latest: SourceConfig, name: String, proxy: String) -> SourceConfig {
        var updated = latest
        updated.name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        updated.proxy = proxy.trimmingCharacters(in: .whitespacesAndNewlines)
        return updated
    }

    /// 草稿与最新配置之间是否有差异（名称 / 代理忽略首尾空白；代理 nil 与空串等价）。
    static func hasChanges(_ latest: SourceConfig, name: String, proxy: String) -> Bool {
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedProxy = proxy.trimmingCharacters(in: .whitespacesAndNewlines)
        let savedProxy = (latest.proxy ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmedName != latest.name || trimmedProxy != savedProxy
    }

    /// 保存动作是否真会落笔：不在忙、名称去空白后非空，且草稿与最新配置
    /// 有差异。保存按钮常亮（禁用形态易被读成「坏了」），此判据决定点击
    /// 无改动时给什么提示；与 `hasChanges`（落笔前复核）同一比较口径。
    static func canSave(busy: Bool, latest: SourceConfig, name: String, proxy: String) -> Bool {
        !busy
            && !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            && hasChanges(latest, name: name, proxy: proxy)
    }

    /// 保存纳入替换的判据：没选替换文件维持名称 / 代理语义；选了但未校验
    /// 先自动校验；已校验一步直接替换（无确认门）。
    static func saveAction(hasReplacementFile: Bool,
                           staged: Bool) -> SaveAction {
        guard hasReplacementFile else { return .sourceFields }
        guard staged else { return .validateReplacement }
        return .applyReplacement
    }
}
