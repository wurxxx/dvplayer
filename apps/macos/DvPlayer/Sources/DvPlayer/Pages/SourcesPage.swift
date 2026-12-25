import AppKit
import SwiftUI
import DvCore

/// 「服务器」页：已配置的源 + 添加 / 编辑表单。布局和 Windows 的 SourcesPage 一致。
struct SourcesPage: View {
    @EnvironmentObject private var state: AppState

    // 添加 / 编辑服务器表单的状态与视图都在 `ServerFormSheet`，
    // 由 ShellView 窗口根整窗盖（state.serverForm）。
    /// 115 / 夸克账号资料（头像 / VIP / 容量 / 刷新 / 离线兜底）；不存 Cookie。
    @State private var profiles: [String: CatalogProfile] = [:]
    @State private var refreshingProfileId: String?
    /// 每个源当前线路的显示名（来自核心 `LineInfo.name`）。
    @State private var lineNames: [String: String] = [:]
    /// 每个源上次拿到的库统计；没有就整行不显示。
    @State private var sourceCounts: [String: SourceCounts] = [:]
    /// 云盘目录浏览器（卡片入口打开）；表单里的网盘登录不经过它。
    @State private var cloudBrowser: CloudBrowserRequest?

    /// 拖动时鼠标下的目标源，用来画落点高亮。
    @State private var dropTargetId: String?
    /// 正在拖的源。经过别的卡片时就让它让位（不是松手才换）。
    @State private var draggingId: String?
    /// 鼠标停在哪个源上：底色变亮 + 手型光标，提示整张卡片都能点进去。
    @State private var hoveredId: String?
    /// 正在展开线路选择器的源 id（同一时刻只开一个 popover）。
    @State private var linePickerId: String?
    /// 打开前先取好的线路；popover 首帧就按最终行数定高，避免 NSPopover
    /// 先按「加载中」的短内容定尺寸、之后不再扩展导致内容被裁。
    @State private var linePickerLines: [LineInfo] = []

    /// 自定义源的非敏感摘要（格式 / 版本 / TVBox 摘要），卡片副标题用。
    /// 弹层请求本身在 `state.customSheet`（ShellView 整窗盖弹层，见其 overlay）。
    @State private var customManifests: [String: CustomManifest] = [:]

    private var isEditing: Bool { state.serverForm != nil }

    /// 线路选择器的唯一入口：先把线路取回来，再呈现 popover。
    ///
    /// 不能先弹出再异步加载：NSPopover 会按「加载中」那一帧的短内容定高，
    /// 列表到达后窗口高度不一定会跟着长，结果就是内容被裁、无法滚动。
    private func openLinePicker(_ config: SourceConfig) {
        Task {
            let lines = await state.inspectLines(config)
            linePickerLines = lines
            linePickerId = config.id
        }
    }

    /// 截图巡检：`DVPLAYER_SHOT_LINES=1` 时由 App 发通知，自动开第一个多线路源的
    /// 线路选择器（和点卡片胶囊走同一个 popover）。
    private func openLinePickerForScreenshot() {
        guard linePickerId == nil,
              let config = state.settings.sources.first(where: { $0.allLines.count > 1 })
        else { return }
        openLinePicker(config)
    }

    /// 源卡片分组的标题：媒体服务器 / 本地与网络存储。
    private static func groupTitle(for kind: String) -> String {
        (Self.httpKinds.contains(kind) || kind == "custom")
            ? "媒体服务器" : "本地与网络存储"
    }

    private var groupedSources: [SourceGroup] {
        let servers = state.settings.sources.filter { Self.groupTitle(for: $0.kind) == "媒体服务器" }
        let storage = state.settings.sources.filter { Self.groupTitle(for: $0.kind) != "媒体服务器" }
        var groups: [SourceGroup] = []
        if !servers.isEmpty { groups.append(SourceGroup(title: "媒体服务器", sources: servers)) }
        if !storage.isEmpty { groups.append(SourceGroup(title: "本地与网络存储", sources: storage)) }
        return groups
    }

    /// 卡片数据（别名 / 统计）的加载键：源或连接状态一变就重新读。
    private var cardDataKey: String {
        let sources = state.settings.sources
            .map { "\($0.id)|\($0.kind)|\($0.base)|\($0.lines?.joined(separator: ",") ?? "")" }
            .joined(separator: ";")
        let ok = state.connections.filter(\.ok).map(\.id).sorted().joined(separator: ",")
        return sources + "#" + ok + "#\(state.connecting)#\(state.pendingConnections.count)"
    }

    /// 卡片上的一行地址：多目录时显示数量 + 第一个路径；多线路时显示线路数。
    private func addressSummary(_ config: SourceConfig) -> String {
        let paths = config.paths?.filter { !$0.isEmpty } ?? []
        if config.isFolderKind, paths.count > 1 {
            return "\(paths.count) 个文件夹 · \(paths.first ?? "")"
        }
        if config.kind == "p115" || config.kind == "quark" {
            let account = config.account?.trimmingCharacters(in: .whitespaces) ?? ""
            return account.isEmpty ? "网盘 · 未登录" : "网盘 · \(account)"
        }
        if config.kind == "custom" {
            return "自定义源"
        }
        if config.allLines.count > 1 {
            return "\(config.base) · \(config.allLines.count) 条线路"
        }
        return config.base
    }

    var body: some View {
        PageScroll {
            VStack(alignment: .leading, spacing: 18) {
                header

                if state.settings.sources.isEmpty && !isEditing {
                    emptyState
                } else {
                    // 卡片宽度跟着列宽走：窗口越宽列越多（每列最少 300），
                    // 不写死 320 / 2 列。拖到另一张上仍然直接换位（不是松手才换）。
                    VStack(alignment: .leading, spacing: 14) {
                        ForEach(groupedSources) { group in
                            Text(group.title)
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundStyle(Theme.faint)
                                .padding(.leading, 2)
                            EqualHeightGrid(group.sources, minItemWidth: 300, spacing: 16) { config in
                                // 拖到同组另一个源上就占它的位置；跨组拖动没有意义
                                // （组是按类型分的），直接忽略。
                                let isTarget = dropTargetId == config.id
                                sourceCard(config)
                                    .scaleEffect(isTarget ? 1.015 : 1)
                                    .animation(.easeOut(duration: 0.12), value: isTarget)
                                    .overlay {
                                        RoundedRectangle(cornerRadius: Theme.radiusCard)
                                            .stroke(Theme.accent, lineWidth: isTarget ? 1.5 : 0)
                                    }
                                    .onDrag {
                                        draggingId = config.id
                                        return NSItemProvider(object: config.id as NSString)
                                    }
                                    .onDrop(
                                        of: [.text],
                                        delegate: SourceDropDelegate(
                                            targetId: config.id,
                                            draggingId: $draggingId,
                                            dropTargetId: $dropTargetId,
                                            move: { id, target in
                                                guard let from = state.settings.sources.first(where: { $0.id == id }),
                                                      let to = state.settings.sources.first(where: { $0.id == target }),
                                                      Self.groupTitle(for: from.kind) == Self.groupTitle(for: to.kind)
                                                else { return }
                                                state.moveSource(id, to: target)
                                            }
                                        )
                                    )
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                }

                if let error = state.coreError {
                    Text(error)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.danger)
                }

                Spacer(minLength: 20)
            }
            .padding(.leading, state.contentLeading)
            .padding(.trailing, 32)
            .padding(.top, 18)
            .padding(.bottom, 32)
            // 内容铺满窗口宽度：卡片按可用宽度自动分列，不再收在 900 里。
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // 截图巡检：直接把确认卡片弹出来看样式。
        .task {
            // 截图巡检：`DVPLAYER_ADD=1` 启动就展开添加表单，`DVPLAYER_ADD_KIND=local` 切到本地文件夹。
            let env = ProcessInfo.processInfo.environment
            if env["DVPLAYER_ADD"] == "1" {
                openAddForm(kind: env["DVPLAYER_ADD_KIND"] ?? "fnos",
                            advancedExpanded: env["DVPLAYER_ADD_ADVANCED"] == "1",
                            folderRows: Int(env["DVPLAYER_ADD_ROWS"] ?? "") ?? 0)
            }

            if env["DVPLAYER_CONFIRM"] == "1" {
                state.askConfirm(
                    title: "删除服务器",
                    message: "删除服务器「飞牛影视」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
                    confirmTitle: "删除"
                ) {}
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: .dvOpenLinePicker)) { _ in
            openLinePickerForScreenshot()
        }
        .task(id: cardDataKey) {
            await loadCardData()
        }
        // 弹框选了服务器类型：页面切过来后直接把对应表单展开。
        .task(id: state.addRequest?.id) {
            guard let request = state.addRequest, request.kind != "iptv" else { return }
            state.addRequest = nil
            openAddForm(kind: request.kind)
        }
        .sheet(item: $cloudBrowser) { request in
            CloudFolderBrowser(
                node: request.node, title: request.node.name,
                onBack: { cloudBrowser = nil },
                onOpenLibrary: { id, title in
                    state.openCatalogLibrary(id: id, title: title, sourceId: request.node.source)
                    cloudBrowser = nil
                },
                onOpenDetail: { id in
                    cloudBrowser = nil
                    state.openDetail(id)
                }
            )
            .environmentObject(state)
            .frame(minWidth: 960, minHeight: 640)
        }
    }

    /// 卡片副标题（当前线路别名）和库统计：先读缓存立即显示，再在后台刷新。
    /// 统计接口拿不到就保持空，不画 0 占位。
    ///
    /// `.task(id: cardDataKey)` 换 key 只取消旧 task，不会打断它已挂起的 await；
    /// 旧 task 恢复后如果继续写，会把新 task 刚写的数据用旧快照盖掉，还可能对
    /// 已删除的源发统计请求。所以每个 await 之后、写入之前都查一次取消。
    @MainActor
    private func loadCardData() async {
        let configs = state.settings.sources
        let live = Set(configs.map(\.id))
        lineNames = lineNames.filter { live.contains($0.key) }
        sourceCounts = sourceCounts.filter { live.contains($0.key) }
        profiles = profiles.filter { live.contains($0.key) }

        // 自定义源摘要：卡片副标题显示格式 / 版本，不显示 cs-xxx 资产引用。
        if configs.contains(where: { $0.kind == "custom" }) {
            var map: [String: CustomManifest] = [:]
            if let assets = try? await CustomSourceClient.listAssets(dataDir: AppSettings.directory.path) {
                for asset in assets { map[asset.assetId] = asset }
            }
            for config in configs where config.kind == "custom" {
                let dir = (config.dataDir?.isEmpty == false)
                    ? config.dataDir! : AppSettings.directory.path
                if let info = try? await CustomSourceClient.instanceInfo(
                    dataDir: dir, instanceId: config.id, assetId: config.base) {
                    map[config.base] = info.mergedManifest
                } else if let stored = CustomLocalStore.loadManifest(dataDir: dir,
                                                                     assetId: config.base) {
                    map[config.base] = stored
                }
            }
            if Task.isCancelled { return }
            customManifests = map
        }

        for config in configs {
            if Self.httpKinds.contains(config.kind) {
                let lines = await state.inspectLines(config)
                if Task.isCancelled { return }
                if let current = lines.first(where: { $0.current }) {
                    lineNames[config.id] = current.name
                }
            }
            let cached = await state.cachedSourceCounts(config)
            if Task.isCancelled { return }
            if let cached {
                sourceCounts[config.id] = cached
            }
        }

        // 账号资料：只对已登录（Keychain 有凭据）的 115 / 夸克发；失败给兜底
        // 文案，卡片照常可用，不把网络错误当致命错误。
        for config in configs where config.kind == "p115" || config.kind == "quark" {
            if Task.isCancelled { return }
            guard let credential = CloudCredentialStore.load(sourceId: config.id),
                  !credential.isEmpty else { continue }
            do {
                let loaded = try await MacCatalogClient.profile(
                    state: state, sourceId: config.id, kind: config.kind, refresh: false)
                if Task.isCancelled { return }
                profiles[config.id] = loaded
            } catch {
                if Task.isCancelled { return }
                profiles[config.id] = Self.fallbackProfile(config)
            }
        }

        // 一轮建连还没结束就别统计：每连上一个源都会触发这里，等全部落定再拉，
        // 避免同一次启动对服务器打十几轮请求。
        guard !state.connecting, state.pendingConnections.isEmpty else { return }
        // 源列表一变（增删 / 改地址）cardDataKey 就变、本 task 被取消：
        // 别再对可能已删除的源发起统计请求，结果也不该回写。
        guard !Task.isCancelled else { return }
        await withTaskGroup(of: (String, SourceCounts?).self) { group in
            for config in configs
            where Self.httpKinds.contains(config.kind)
                && state.connections.first(where: { $0.id == config.id })?.ok == true {
                group.addTask {
                    let counts = await state.refreshSourceCounts(config)
                    return (config.id, counts)
                }
            }
            for await (id, counts) in group {
                if Task.isCancelled { break }
                if let counts {
                    sourceCounts[id] = counts
                }
            }
        }
    }

    private var header: some View {
        HStack(alignment: .center) {
            PageTitle(text: "服务器")

            Spacer()

            if state.connecting {
                ProgressView()
                    .controlSize(.small)
                    .padding(.trailing, 4)
                Caption(text: "正在连接…")
            }

            // 和 Windows 一样：工具条右侧一个「重新连接全部」，再是「添加服务器」。
            Button {
                Task { await state.connectAll() }
            } label: {
                Image(systemName: "arrow.clockwise")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surfaceHover,
                                in: RoundedRectangle(cornerRadius: 9))
            }
            .buttonStyle(.plain)
            .disabled(state.connecting)
            .help("重新连接全部")

            if !isEditing {
                // 服务器页只加网盘 / NAS 与媒体服务器；直播去直播页加。
                Button("添加") { state.openAddPicker([.storage, .media]) }
                    .buttonStyle(PrimaryButtonStyle())
            }
        }
    }

    private var emptyState: some View {
        VStack(spacing: 10) {
            Image(systemName: "server.rack")
                .font(.system(size: 28))
                .foregroundStyle(Theme.line)
            Text("还没有服务器")
                .font(.system(size: 14))
                .foregroundStyle(Theme.muted)
            Text("支持飞牛影视、Emby、Jellyfin、Plex、115 / 夸克网盘、SMB / NFS / WebDAV 与自定义源")
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
            Button("添加") { state.openAddPicker([.storage, .media]) }
                .buttonStyle(PrimaryButtonStyle())
                .padding(.top, 6)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 56)
        .background(Theme.surface.opacity(0.5),
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
    }

    private func sourceCard(_ config: SourceConfig) -> some View {
        let connection = state.connections.first { $0.id == config.id }
        let connected = connection?.ok == true
        let counts = sourceCounts[config.id]
        let cloud = config.kind == "p115" || config.kind == "quark"
        let profile = cloud ? profiles[config.id] : nil

        return VStack(alignment: .leading, spacing: 0) {
            // 左上类型图标（网盘有头像时显示账号头像）、右上在线点。
            HStack(alignment: .top) {
                if cloud {
                    CatalogProfileAvatar(profile: profile, kind: config.kind, size: 42)
                } else {
                    SourceIcon(kind: config.kind, size: 42,
                               iconPng: config.kind == "custom" ? customManifests[config.base]?.iconPng : nil)
                }
                Spacer(minLength: 8)
                Circle()
                    .fill(connected ? Theme.success
                          : (connection?.offlineIndex == true ? Theme.accent : Theme.faint))
                    .frame(width: 6, height: 6)
                    .padding(.top, 6)
                    .help(connected ? "在线"
                          : (connection?.offlineIndex == true ? "网盘离线，仅可浏览本机索引" : "未连接"))
            }

            Text(config.name)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
                .lineLimit(1)
                .padding(.top, 12)

            // 线路胶囊比纯文本高：统一最小高度，同一行卡片不受线路条数影响。
            cardSubtitle(config)
                .frame(minHeight: 26, alignment: .leading)
                .padding(.top, 5)

            if cloud {
                profileDetails(config, profile: profile)
                    .padding(.top, 4)
            }

            if let text = counts?.displayText {
                // 统计不占位：拿到后才出现；缓存在下一次打开时先顶上。
                Text(text)
                    .font(.system(size: 12.5))
                    .monospacedDigit()
                    .foregroundStyle(Theme.muted)
                    .padding(.top, 7)
            }

            if !connected, let hint = connectionHint(config, connection) {
                Text(hint)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .lineLimit(2)
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.top, 6)
            }

            // 行高由等高网格拉伸：多出来的空间留在这里，编辑 / 删除始终贴底。
            Spacer(minLength: 0)

            HStack(spacing: 2) {
                Spacer(minLength: 0)
                if cloud {
                    Button {
                        cloudBrowser = CloudBrowserRequest(node: CatalogNode.root(for: config))
                    } label: {
                        Image(systemName: "folder")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 26, height: 26)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                    .buttonStyle(.plain)
                    .help("浏览网盘文件 / 管理媒体库")
                }
                if config.kind == "strm" {
                    Button {
                        scrape(config)
                    } label: {
                        Image(systemName: "sparkles")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 26, height: 26)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                    .buttonStyle(.plain)
                    .help("刮削并缓存：只读已扫描的文件名与同目录 NFO/海报")
                }
                if config.kind == "custom" {
                    Button {
                        beginEdit(config)
                    } label: {
                        Image(systemName: "slider.horizontal.3")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 26, height: 26)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                    .buttonStyle(.plain)
                    .help("管理自定义源（设置 / 刷新 / 替换 / 删除）")
                } else {
                    Button {
                        beginEdit(config)
                    } label: {
                        Image(systemName: "pencil")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 26, height: 26)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                    .buttonStyle(.plain)
                    .help("编辑这个源")
                }

                Button {
                    // 删除会重连整库，误触代价不小，先弹确认卡片。
                    let custom = config.kind == "custom"
                    state.askConfirm(
                        title: custom ? "删除自定义源" : "删除服务器",
                        message: custom
                            ? "删除「\(config.name)」？\n将清除本机私有文件、实例设置、观看记录与收藏；已导入 IPTV 的直播订阅会保留。"
                            : "删除服务器「\(config.name)」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
                        confirmTitle: "删除"
                    ) {
                        Task { await state.removeSource(config.id) }
                    }
                } label: {
                    Image(systemName: "trash")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.danger)
                        .frame(width: 26, height: 26)
                        .background(Theme.surfaceHover,
                                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                }
                .buttonStyle(.plain)
                .help("删除这个源")
            }
            .opacity(hoveredId == config.id ? 1 : 0)
            .animation(.easeOut(duration: 0.12), value: hoveredId)
        }
        .padding(16)
        .frame(maxWidth: .infinity, minHeight: 150, alignment: .leading)
        .background(hoveredId == config.id ? Theme.surfaceHover : Theme.surface,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Theme.hairline, lineWidth: 1)
        )
        // 整张卡片都能点：进这个源的媒体首页。编辑 / 删除是 Button，
        // 子视图自己吃掉点击，不会连带打开。
        .contentShape(RoundedRectangle(cornerRadius: Theme.radiusCard))
        .onTapGesture {
            state.openSource(config.id)
        }
        .onHover { inside in
            if inside {
                hoveredId = config.id
                NSCursor.pointingHand.push()
            } else {
                if hoveredId == config.id { hoveredId = nil }
                NSCursor.pop()
            }
        }
        .animation(.easeOut(duration: 0.12), value: hoveredId)
        .help("打开「\(config.name)」")
    }

    /// 网盘资料区：会员 / 容量 / 告警与刷新；任何一项失败都不影响卡片本身。
    @ViewBuilder
    private func profileDetails(_ config: SourceConfig, profile: CatalogProfile?) -> some View {
        let refreshing = refreshingProfileId == config.id
        VStack(alignment: .leading, spacing: 5) {
            HStack(spacing: 6) {
                if let membership = profile?.membershipText, !membership.isEmpty {
                    Text(membership)
                        .font(.system(size: 10.5, weight: .medium))
                        .foregroundStyle(Theme.accentInk)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 1.5)
                        .background(Theme.accentSoft,
                                    in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                        .lineLimit(1)
                } else if profile == nil {
                    Text("账号资料待读取")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
                Spacer(minLength: 0)
                Button {
                    Task { await refreshProfile(config) }
                } label: {
                    if refreshing {
                        ProgressView().controlSize(.mini)
                            .frame(width: 22, height: 22)
                    } else {
                        Image(systemName: "arrow.clockwise")
                            .font(.system(size: 11, weight: .medium))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 22, height: 22)
                            .contentShape(Rectangle())
                    }
                }
                .buttonStyle(.plain)
                .disabled(refreshing)
                .help("刷新账号资料（头像 / 会员 / 容量）")
            }
            if let capacity = profile?.capacityText {
                HStack(spacing: 8) {
                    Text(capacity)
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                    Spacer(minLength: 4)
                    Text("\(Int((profile?.capacityFraction ?? 0) * 100))%")
                        .font(.system(size: 11))
                        .foregroundStyle(Theme.faint)
                }
                ProgressBar(value: profile?.capacityFraction ?? 0, height: 4,
                            tint: Theme.accent, track: Theme.line)
            }
            if let warning = profile?.warningText {
                Text(warning)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .lineLimit(2)
            }
        }
    }

    private static func fallbackProfile(_ config: SourceConfig) -> CatalogProfile {
        CatalogProfile(name: config.account, warning: "账号资料暂时无法刷新")
    }

    @MainActor
    private func refreshProfile(_ config: SourceConfig) async {
        guard refreshingProfileId != config.id else { return }
        refreshingProfileId = config.id
        defer { refreshingProfileId = nil }
        do {
            let loaded = try await MacCatalogClient.profile(
                state: state, sourceId: config.id, kind: config.kind, refresh: true)
            profiles[config.id] = loaded
        } catch {
            profiles[config.id] = Self.fallbackProfile(config)
        }
    }

    /// 只有走 HTTP 的服务器有线路；挂载类源的 `base` 是路径，不能切。
    static let httpKinds: Set<String> = ["fnos", "feiniu", "emby", "jellyfin", "plex"]

    /// 卡片副标题：HTTP 源显示当前线路别名；本地 / 挂载源仍显示目录或地址。
    /// 自定义源卡片副标题：格式 / 版本；不显示 cs-xxx 本机资产引用。
    private func customSubtitle(_ manifest: CustomManifest?) -> String {
        guard let manifest else { return "自定义源" }
        let raw = manifest.version.trimmingCharacters(in: .whitespacesAndNewlines)
        if !raw.isEmpty {
            return raw.hasPrefix("v") ? raw : "v\(raw)"
        }
        return "自定义源"
    }

    @ViewBuilder
    private func cardSubtitle(_ config: SourceConfig) -> some View {
        let lineName = lineNames[config.id] ?? ServerFormSheet.shortAddress(config.base)
        if config.kind == "custom" {
            let text = customSubtitle(customManifests[config.base])
            Text(text)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.muted)
                .lineLimit(1)
                .help(text)
        } else if config.kind == "p115" || config.kind == "quark" {
            let account = profiles[config.id]?.accountText ?? ""
            Text(account.isEmpty ? addressSummary(config) : account)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.muted)
                .lineLimit(1)
                .help(account)
        } else if Self.httpKinds.contains(config.kind) {
            if config.allLines.count > 1 {
                lineChip(config, name: lineName)
            } else {
                Text(lineName)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.muted)
                    .lineLimit(1)
                    .help(config.base)
            }
        } else {
            Text(addressSummary(config))
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.muted)
                .lineLimit(1)
                .help(config.base)
        }
    }

    /// 卡片底部只在不健康时给一句原因：正在连接 / 失败。
    private func connectionHint(_ config: SourceConfig, _ connection: SourceConnection?) -> String? {
        if state.pendingConnections.contains(config.id) { return "正在连接…" }
        guard let connection else { return nil }
        if connection.ok { return nil }
        return connection.error ?? "连接失败"
    }

    /// 当前线路胶囊：点开线路选择器。副标题统一用别名，地址放在 tooltip。
    private func lineChip(_ config: SourceConfig, name: String) -> some View {
        Button {
            openLinePicker(config)
        } label: {
            HStack(spacing: 5) {
                Image(systemName: "network")
                    .font(.system(size: 10, weight: .semibold))
                Text(name)
                    .font(.system(size: 12.5, weight: .medium))
                    .lineLimit(1)
                Text("· \(config.allLines.count) 条")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                Image(systemName: "chevron.down")
                    .font(.system(size: 8, weight: .semibold))
                    .foregroundStyle(Theme.faint)
            }
            .foregroundStyle(Theme.muted)
            .padding(.horizontal, 9)
            .padding(.vertical, 5)
            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusBadge)
                    .stroke(Theme.hairline, lineWidth: 1)
            )
        }
        .buttonStyle(.plain)
        .help("当前线路：\(config.base)")
        .popover(
            isPresented: Binding(
                get: { linePickerId == config.id },
                set: {
                    if !$0 {
                        linePickerId = nil
                        linePickerLines = []
                    }
                }
            ),
            arrowEdge: .bottom
        ) {
            LinePicker(config: config, initialLines: linePickerLines)
                .environmentObject(state)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// `https://host:port` → `host:port`；卡片上省掉重复的协议。




    /// 手动刮削：核心重新登录扫描这个 STRM 库，只读文件名 / NFO / 海报。
    private func scrape(_ config: SourceConfig) {
        guard let json = SyncBridge.object(config) as? [String: Any] else {
            state.showToast("这个源无法序列化")
            return
        }
        state.showToast("正在刮削「\(config.name)」…")
        let settings = state.settings
        Task.detached(priority: .userInitiated) {
            var offset = 0
            var total = 0
            var scraped = 0
            var skipped = 0
            while true {
                let result = SyncBridge.scrapeSource([
                    "config": json,
                    "online": config.onlineScrape ?? false,
                    "tmdbApiKey": settings.tmdbApiKey ?? "",
                    "language": "zh-CN",
                    "proxy": settings.tmdbProxy ?? "",
                    "offset": offset,
                    "limit": 200,
                ])
                guard result["ok"] as? Bool == true else {
                    await MainActor.run {
                        state.showToast(result["error"] as? String ?? "刮削失败")
                    }
                    return
                }
                let data = result["data"] as? [String: Any] ?? [:]
                total = data["total"] as? Int ?? total
                scraped += data["scraped"] as? Int ?? 0
                skipped += data["skipped"] as? Int ?? 0
                let next = data["nextOffset"] as? Int ?? total
                if data["done"] as? Bool ?? true {
                    let text = "已刮削 \(scraped) 条" +
                        (skipped > 0 ? "，跳过 \(skipped) 条" : "")
                    await MainActor.run { state.showToast(text) }
                    return
                }
                // 文案先在闭包外拼好：@Sendable 闭包不能捕获可变的局部变量。
                let progress = "刮削中 \(next)/\(total)…"
                await MainActor.run { state.showToast(progress) }
                if next <= offset {
                    await MainActor.run { state.showToast("刮削失败：批次进度没有前进") }
                    return
                }
                offset = next
            }
        }
    }

    /// 类型由「添加」弹框选定；表单里不再放类型切换，编辑也沿用原类型。
    /// 表单本身在 `ServerFormSheet`，由 ShellView 窗口根整窗盖。
    private func openAddForm(kind requested: String,
                             advancedExpanded: Bool = false,
                             folderRows: Int = 0) {
        let selected = SourceKindCatalog.normalize(requested)
        // 自定义源走专用导入弹层，不进入服务器地址 / 账号密码 / 测速表单。
        if selected == "custom" {
            state.customSheet = CustomSheetRequest(config: nil)
            return
        }
        state.serverForm = ServerFormRequest(config: nil, kind: selected,
                                             advancedExpanded: advancedExpanded,
                                             folderRows: folderRows)
    }

    private func beginEdit(_ config: SourceConfig) {
        // 已有自定义源走专用管理弹层，不改用普通服务器编辑表单。
        if config.kind == "custom" {
            state.customSheet = CustomSheetRequest(config: config)
            return
        }
        state.serverForm = ServerFormRequest(config: config, kind: config.kind)
    }

}


/// 源卡片按类型分组：媒体服务器在前，本地与网络存储在後。
private struct SourceGroup: Identifiable {
    let title: String
    let sources: [SourceConfig]
    var id: String { title }
}

/// 自定义源弹层请求：`config == nil` 为新增导入，否则管理已有来源。
/// 状态在 `AppState.customSheet`，弹层由 ShellView 整窗盖（见其 overlay）。
struct CustomSheetRequest: Identifiable {
    let id = UUID()
    let config: SourceConfig?
}


/// 拖动经过某个源时就让它让位，带动画；松手后高亮消失。
struct SourceDropDelegate: DropDelegate {
    let targetId: String
    @Binding var draggingId: String?
    @Binding var dropTargetId: String?
    let move: (String, String) -> Void

    func dropEntered(info: DropInfo) {
        guard let dragging = draggingId, dragging != targetId else { return }
        dropTargetId = targetId
        move(dragging, targetId)
    }

    func dropExited(info: DropInfo) {
        if dropTargetId == targetId {
            dropTargetId = nil
        }
    }

    func dropUpdated(info: DropInfo) -> DropProposal? {
        DropProposal(operation: .move)
    }

    func performDrop(info: DropInfo) -> Bool {
        draggingId = nil
        dropTargetId = nil
        return true
    }
}


extension Notification.Name {
    /// 截图巡检用：App 截完主窗口后让服务器页打开线路选择器。
    static let dvOpenLinePicker = Notification.Name("dv.openLinePicker")
}
