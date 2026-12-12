import AppKit
import SwiftUI
import DvCore

/// 「服务器」页：已配置的源 + 添加 / 编辑表单。布局和 Windows 的 SourcesPage 一致。
struct SourcesPage: View {
    @EnvironmentObject private var state: AppState

    @State private var editing: SourceConfig?
    /// 表单以弹层呈现：新增时从类型弹框翻转过来，编辑时直接弹出。
    @State private var formOpen = false
    /// 翻转角度：90 = 刚翻起，0 = 正面。
    @State private var formFlip = 0.0
    @State private var kind = "fnos"
    /// 留空 = 用服务器自己的名字（Emby / Jellyfin 从 /System/Info/Public 读）。
    /// 不预填「飞牛影视」：切换类型时它会被当成用户取的名字存下来，
    /// 之后清空名称也拿不回真名。
    @State private var name = ""
    @State private var base = ""
    /// 本地文件夹可以加多个目录；非本地类型不用。
    @State private var folderPaths: [String] = [""]
    @State private var username = ""
    @State private var password = ""
    @State private var proxy = ""
    /// 网盘登录拿到的凭据：保存时进 Keychain，不写 settings.json。
    @State private var cloudCredential = ""
    @State private var cloudAccount = ""
    /// HTTP 服务器源的备用线路：当前地址连不上时按顺序自动试。
    @State private var spareLines: [LineDraft] = []
    /// 主线路的别名（空 = 用核心默认名「主线路」）。
    @State private var mainLineName = ""
    /// 每个源当前线路的显示名（来自核心 `LineInfo.name`）。
    @State private var lineNames: [String: String] = [:]
    /// 每个源上次拿到的库统计；没有就整行不显示。
    @State private var sourceCounts: [String: SourceCounts] = [:]
    @State private var collage = LibraryCollageOptions()
    /// STRM 库：是否允许手动刮削时联网请求 TMDB。
    @State private var onlineScrape = false
    /// 「高级选项」分组是否展开（item 274）：默认折叠；编辑已有源时若代理 / 备用线路 /
    /// 别名 / 联网刮削 / 海报墙已有值，beginEdit 会自动展开，不藏起已填的数据。
    @State private var advancedExpanded = false
    @State private var saving = false

    // —— Plex 网页登录 ——
    /// 进行中的登录会话；nil 表示没在登录。
    @State private var plexSession: String?
    /// 本轮登录拿到的服务器；选中后回填地址与令牌。
    @State private var plexServers: [PlexServer] = []
    @State private var plexSelectedServer: String = ""
    @State private var plexStatus: String?
    @State private var plexStatusIsError = false
    /// 轮询任务；关表单或重新登录时取消。
    @State private var plexTask: Task<Void, Never>?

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

    private var isEditing: Bool { editing != nil }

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

    /// 本地源去掉空行后的路径；其它类型不用。
    private var cleanedFolderPaths: [String] {
        folderPaths
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
    }

    private var currentAddressMissing: Bool {
        if needsPlexLogin || isCloud { return false }  // 地址由登录回填
        return isFolder ? cleanedFolderPaths.isEmpty : base.trimmingCharacters(in: .whitespaces).isEmpty
    }

    /// 备用线路：去空、去重，也不重复当前地址。
    private var cleanedSpareLines: [String] {
        let primary = base.trimmingCharacters(in: .whitespaces)
        var seen = Set<String>()
        return spareLines
            .map { $0.url.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && $0 != primary }
            .filter { seen.insert($0).inserted }
    }

    /// 写回配置的线路别名：只保留当前实际存在的线路，空别名不存。
    private var cleanedLineNames: [String: String]? {
        var names: [String: String] = [:]
        let primary = base.trimmingCharacters(in: .whitespaces)
        let primaryName = mainLineName.trimmingCharacters(in: .whitespaces)
        if !primary.isEmpty && !primaryName.isEmpty {
            names[primary] = primaryName
        }
        for line in spareLines {
            let url = line.url.trimmingCharacters(in: .whitespaces)
            let name = line.name.trimmingCharacters(in: .whitespaces)
            if !url.isEmpty && url != primary && !name.isEmpty {
                names[url] = name
            }
        }
        return names.isEmpty ? nil : names
    }

    /// 哪些类型支持线路别名：Plex 之外的 HTTP 服务器类型（Plex 的线路由登录带出、
    /// 表单里没有别名输入）。调用方传入锁定后的 config.kind，与 save() 里
    /// lines 行的写回同基准，避免表单状态与锁定类型不一致时误写。
    private func supportsLineNames(for kind: String) -> Bool {
        Self.httpKinds.contains(kind) && kind != "plex"
    }

    /// 源卡片分组的标题：媒体服务器 / 本地与网络存储。
    private static func groupTitle(for kind: String) -> String {
        Self.httpKinds.contains(kind) ? "媒体服务器" : "本地与网络存储"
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

    /// 表单里的源已经在设置里（编辑）；新增时 `editing` 也非空，但那是草稿。
    private var isExisting: Bool {
        guard let editing else { return false }
        return state.settings.sources.contains { $0.id == editing.id }
    }

    /// 本地文件夹源：地址是一个目录（或单个视频 / ISO），没有账号密码。
    private var isFolder: Bool { kind == "local" || kind == "strm" }

    /// Plex 登录后由核心回报服务器名称；Emby / Jellyfin 也是如此。
    /// 留空名称无需阻塞添加或编辑。
    private var usesServerName: Bool {
        kind == "plex" || kind == "emby" || kind == "jellyfin"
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
        if config.allLines.count > 1 {
            return "\(config.base) · \(config.allLines.count) 条线路"
        }
        return config.base
    }

    /// 需要「用户名 / 密码」的类型（飞牛影视也要，别只把文件协议算进来）。
    /// Plex 例外：它没有账号密码，走官方网页登录，表单换成登录面板。
    private var needsCredentials: Bool {
        ["fnos", "feiniu", "emby", "jellyfin", "smb", "cifs", "webdav"].contains(kind)
    }

    /// Plex 走官方网页授权，登录后由核心列服务器。
    private var needsPlexLogin: Bool { kind == "plex" }

    /// 115 / 夸克：扫码或粘贴 Cookie，地址与账号密码都不适用。
    private var isCloud: Bool { kind == "p115" || kind == "quark" }

    /// 走 HTTP 的服务器才有代理；本地目录、SMB / NFS / WebDAV 是系统挂载。
    private var needsProxy: Bool {
        ["fnos", "feiniu", "emby", "jellyfin", "plex", "p115", "quark"].contains(kind)
    }

    private static func typeNoun(_ kind: String) -> String {
        if kind == "local" { return "本地文件夹" }
        if kind == "strm" { return "STRM 文件夹" }
        if kind == "smb" || kind == "cifs" { return "SMB" }
        let label = MediaText.sourceKindLabel(kind)
        return label == kind ? "服务器" : label
    }

    /// 新增时 `editing` 也有值（拿着表单的临时配置），别把标题写成「编辑」。
    private var addressLabel: String {
        switch kind {
        case "local", "strm": return "文件夹 / ISO"
        case "smb", "cifs": return "SMB 地址"
        case "nfs": return "NFS 地址"
        case "webdav": return "WebDAV 地址"
        default: return "服务器地址"
        }
    }

    private var addressPlaceholder: String {
        switch kind {
        case "local", "strm": return "/Volumes/Media 或 /path/to/movie.iso"
        case "smb", "cifs": return "smb://192.168.1.10/影视"
        case "nfs": return "nfs://192.168.1.10:/volume1/media"
        case "webdav": return "https://192.168.1.10:5006/dav"
        case "plex": return "http://192.168.1.10:32400"
        default: return "http://192.168.1.10:8005"
        }
    }

    private var credentialsLabel: String {
        switch kind {
        case "emby", "jellyfin": return "用户名（可留空，只用 API Key）"
        case "plex": return "账号（可留空）"
        default: return "用户名"
        }
    }

    private var passwordLabel: String {
        kind == "plex" ? "X-Plex-Token" : "密码"
    }

    private var hint: String {
        switch kind {
        case "local":
            return "可以选多个目录：里面的每个视频是一个条目，剧按 Season / S01E01 分季分集；同目录的 .nfo 和海报会一起读。"
        case "strm":
            return "目录里的每个 .strm 是一个条目；同目录 .nfo 和海报会一起读，播放时才解析 .strm 里的地址。默认不联网。"
        case "smb", "cifs":
            return "写到共享名；系统会把它挂载成目录，播放器直接读本地路径，ISO 原盘也能播。"
        case "nfs":
            return "NFS 不需要密码；Windows 需要在「启用或关闭 Windows 功能」里装 NFS 客户端。"
        case "webdav":
            return "WebDAV 会挂载成一个目录；Windows 需要 WebClient 服务（默认关闭）。"
        case "emby":
            return "Emby 用账号密码登录；也可以只填 API Key（用户名留空，密码框填 Key）。"
        case "jellyfin":
            return "Jellyfin 用账号密码登录；也可以只填 API Key（用户名留空，密码框填 Key）。"
        case "plex":
            return "点「登录 Plex」在官方页面授权，登录后自动列出服务器、地址和线路。"
        case "p115":
            return "扫码或粘贴 Cookie 登录 115 网盘；按目录浏览，播放时才取直链，不在后台扫全盘。"
        case "quark":
            return "扫码或粘贴 Cookie 登录夸克网盘；按目录浏览，播放时才取直链。"
        default:
            return "飞牛影视用账号密码登录。"
        }
    }

    private var formTitle: String {
        let exists = editing.map { draft in
            state.settings.sources.contains { $0.id == draft.id }
        } ?? false
        return (exists ? "编辑" : "添加") + Self.typeNoun(kind)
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
        // 添加 / 编辑表单以弹层盖在页面上，不再是页面里的一段。
        .overlay {
            if formOpen {
                formOverlay
                    .transition(.opacity)
            }
        }
        .animation(.easeOut(duration: 0.18), value: formOpen)
        // 截图巡检：直接把确认卡片弹出来看样式。
        .task {
            // 截图巡检：`DVPLAYER_ADD=1` 启动就展开添加表单，`DVPLAYER_ADD_KIND=local` 切到本地文件夹。
            let env = ProcessInfo.processInfo.environment
            if env["DVPLAYER_ADD"] == "1" {
                beginAdd(kind: env["DVPLAYER_ADD_KIND"] ?? "fnos")
                // 自检：DVPLAYER_ADD_ADVANCED=1 启动就展开「高级选项」；
                // DVPLAYER_ADD_ROWS=N 给本地 / STRM 追加 N 行目录（核对展开态
                // 与长表单滚动不裁切）。
                if env["DVPLAYER_ADD_ADVANCED"] == "1" {
                    advancedExpanded = true
                }
                if let rows = Int(env["DVPLAYER_ADD_ROWS"] ?? ""), rows > 1 {
                    folderPaths = (1...rows).map { "/Volumes/macos-test/dir\($0)" }
                }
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
            beginAdd(kind: request.kind)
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
                Caption(text: "正在连接…", size: 12)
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
            Text("支持飞牛影视、Emby、Jellyfin、Plex 与 SMB / NFS / WebDAV")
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

        return VStack(alignment: .leading, spacing: 0) {
            // 左上类型图标、右上在线点：绿 = 已连接，灰 = 未连接 / 未知。
            // 失败的具体原因放在卡片底部，点不再是红色警示。
            HStack(alignment: .top) {
                SourceIcon(kind: config.kind, size: 42)
                Spacer(minLength: 8)
                Circle()
                    .fill(connected ? Theme.success : Theme.faint)
                    .frame(width: 6, height: 6)
                    .padding(.top, 6)
                    .help(connected ? "在线" : "未连接")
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
                if config.kind == "strm" {
                    Button {
                        scrape(config)
                    } label: {
                        Image(systemName: "sparkles")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.muted)
                            .frame(width: 26, height: 26)
                            .background(Theme.surfaceHover,
                                        in: RoundedRectangle(cornerRadius: 8))
                    }
                    .buttonStyle(.plain)
                    .help("刮削并缓存：只读已扫描的文件名与同目录 NFO/海报")
                }
                Button {
                    beginEdit(config)
                } label: {
                    Image(systemName: "pencil")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 26, height: 26)
                        .background(Theme.surfaceHover,
                                    in: RoundedRectangle(cornerRadius: 8))
                }
                .buttonStyle(.plain)
                .help("编辑这个源")

                Button {
                    // 删除会重连整库，误触代价不小，先弹确认卡片。
                    state.askConfirm(
                        title: "删除服务器",
                        message: "删除服务器「\(config.name)」？\n播放记录与已收藏的进度都还在，\n重新添加这个源就能接上。",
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
                                    in: RoundedRectangle(cornerRadius: 8))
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
        .onTapGesture { state.openSource(config.id) }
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

    /// 只有走 HTTP 的服务器有线路；挂载类源的 `base` 是路径，不能切。
    private static let httpKinds: Set<String> = ["fnos", "feiniu", "emby", "jellyfin", "plex"]

    /// 卡片副标题：HTTP 源显示当前线路别名；本地 / 挂载源仍显示目录或地址。
    @ViewBuilder
    private func cardSubtitle(_ config: SourceConfig) -> some View {
        let lineName = lineNames[config.id] ?? shortAddress(config.base)
        if Self.httpKinds.contains(config.kind) {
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
            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 7))
            .overlay(
                RoundedRectangle(cornerRadius: 7)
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
    private func shortAddress(_ raw: String) -> String {
        var text = raw.trimmingCharacters(in: .whitespaces)
        for prefix in ["https://", "http://"] where text.hasPrefix(prefix) {
            text.removeFirst(prefix.count)
        }
        return text.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }


    private var form: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(formTitle)
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)

            Text(hint)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .fixedSize(horizontal: false, vertical: true)

            // ══ 基础 ══ 必填常用项常显：名称、地址、账号密码、该类型成立所必需的目录。
            // 可选项（备用线路 / 联网刮削 / 代理 / 海报墙）收进下面的「高级选项」（item 274）。
            VStack(alignment: .leading, spacing: 6) {

                FieldLabel(text: "名称")
                InputField(placeholder: usesServerName ? "留空使用服务器名称" : "名称",
                           text: $name, compact: true)
            }

            // Plex 的地址与线路由登录后自动带出，不再让用户手填；网盘没有地址。
            if !needsPlexLogin && !isCloud {
            VStack(alignment: .leading, spacing: 6) {
                FieldLabel(text: isFolder ? "文件夹 / ISO（可以加多个）" : addressLabel)
                if isFolder {
                    VStack(alignment: .leading, spacing: 8) {
                        ForEach(folderPaths.indices, id: \.self) { index in
                            HStack(spacing: 8) {
                                InputField(placeholder: addressPlaceholder,
                                           text: $folderPaths[index], compact: true)
                                if folderPaths.count > 1 {
                                    Button {
                                        folderPaths.remove(at: index)
                                    } label: {
                                        Image(systemName: "minus.circle")
                                            .font(.system(size: 14))
                                            .foregroundStyle(Theme.muted)
                                            .frame(width: 30, height: 30)
                                    }
                                    .buttonStyle(.plain)
                                    .help("移除这个文件夹")
                                }
                            }
                        }
                        HStack(spacing: 10) {
                            Button("选择…") { chooseFolders() }
                                .buttonStyle(SecondaryButtonStyle())
                            Button("+ 添加一个") { folderPaths.append("") }
                                .buttonStyle(SecondaryButtonStyle())
                        }
                        // 联网刮削是可选项，挪进「高级选项」；目录本身是这个类型必需的
                        // 「地址」，整段留在基础常显（item 274 分组）。
                    }
                } else {
                    HStack(spacing: 10) {
                        InputField(placeholder: addressPlaceholder, text: $base, compact: true)
                    }
                }
            }
            }

            if isCloud {
                CloudLoginPanel(
                    kind: kind,
                    proxy: proxy.trimmingCharacters(in: .whitespaces),
                    credential: $cloudCredential,
                    account: $cloudAccount
                )
            }

            if needsPlexLogin {
                VStack(alignment: .leading, spacing: 10) {
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("Plex 账号")
                                .font(.system(size: 13))
                                .foregroundStyle(Theme.text)
                            Text(plexAccountLine)
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                        Spacer(minLength: 0)
                        Button(plexSession == nil ? "登录 Plex" : "取消登录") {
                            plexSession == nil ? startPlexLogin() : resetPlexLogin()
                        }
                        .buttonStyle(PrimaryButtonStyle())
                    }

                    if !plexServers.isEmpty {
                        VStack(alignment: .leading, spacing: 6) {
                            FieldLabel(text: "选择服务器")
                            Picker("", selection: $plexSelectedServer) {
                                ForEach(plexServers) { server in
                                    Text(plexServerLabel(server)).tag(server.machineId)
                                }
                            }
                            .labelsHidden()
                            .pickerStyle(.menu)
                            .onChange(of: plexSelectedServer) { id in
                                applyPlexServer(id)
                            }
                            Text("选中后会自动带出这个服务器的主地址和全部备用线路。")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                    }

                    if let plexStatus {
                        Text(plexStatus)
                            .font(.system(size: 11.5))
                            .foregroundStyle(plexStatusIsError ? Theme.danger : Theme.faint)
                    }
                }
            }

            if needsCredentials {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: credentialsLabel)
                        InputField(placeholder: "用户名", text: $username, compact: true)
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: passwordLabel)
                        InputField(placeholder: isExisting ? "留空表示不修改" : passwordLabel,
                                   text: $password, secure: true, compact: true)
                    }
                }
            }

            // ══ 高级选项 ══ 默认折叠，可选项收进来：备用线路、联网刮削、代理、海报墙。
            // 上面的必填常用项不受影响；编辑已有源时这些项只要已有值，beginEdit 会自动
            // 展开，不把已填的数据藏起来（item 274）。
            Button {
                withAnimation(.easeOut(duration: 0.16)) { advancedExpanded.toggle() }
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: advancedExpanded ? "chevron.down" : "chevron.right")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                    Text(advancedExpanded ? "收起高级选项" : "高级选项")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(Theme.text)
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .padding(.top, 2)

            if advancedExpanded {
                // HTTP 服务器：当前地址连不上时按顺序试这里的备用线路。
                if needsProxy && !needsPlexLogin && !isCloud {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: "线路别名（可选）")
                        HStack(spacing: 8) {
                            Text("主线路")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                                .frame(width: 48, alignment: .leading)
                            InputField(placeholder: "别名，如家里", text: $mainLineName,
                                       compact: true)
                                .frame(width: 126)
                            Text(base.isEmpty ? "当前地址" : shortAddress(base))
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                                .lineLimit(1)
                                .truncationMode(.middle)
                        }
                        ForEach(spareLines.indices, id: \.self) { index in
                            HStack(spacing: 8) {
                                Text("线路 \(index + 2)")
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(Theme.faint)
                                    .frame(width: 48, alignment: .leading)
                                InputField(placeholder: "别名", text: $spareLines[index].name,
                                           compact: true)
                                    .frame(width: 126)
                                InputField(placeholder: addressPlaceholder,
                                           text: $spareLines[index].url, compact: true)
                                Button {
                                    spareLines.remove(at: index)
                                } label: {
                                    Image(systemName: "minus.circle")
                                        .font(.system(size: 14))
                                        .foregroundStyle(Theme.muted)
                                        .frame(width: 30, height: 30)
                                }
                                .buttonStyle(.plain)
                                .help("移除这条线路")
                            }
                        }
                        Button("+ 添加线路") { spareLines.append(LineDraft(name: "", url: "")) }
                            .buttonStyle(SecondaryButtonStyle())
                            .padding(.top, 2)
                        Text("别名显示在卡片和线路选择器上；留空时单线路叫「主线路」，多线路叫「线路 N」。当前地址连不上时会按顺序自动尝试备用线路。")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }

                // 联网刮削（STRM）：可选项，从目录地址区挪进来。
                if kind == "strm" {
                    Toggle("联网刮削（TMDB，默认关）", isOn: $onlineScrape)
                        .font(.system(size: 13))
                        .foregroundStyle(Theme.text)
                        .toggleStyle(DvSwitchStyle())
                        .help("手动刮削时用 TMDB 补齐标题/海报；只在点「刮削」时请求，不访问网盘。")
                }

                if needsProxy {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: "HTTP 代理（可选）")
                        InputField(placeholder: "http://127.0.0.1:7890，留空表示直连",
                                   text: $proxy, compact: true)
                        Text("这个服务器的接口、海报和播放请求都会走这个代理。")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                    }
                }

                // 和设置页的开关行同一套版式：左侧主文案 + 说明，右侧控件。
                HStack(alignment: .center, spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("为此媒体库生成海报墙")
                            .font(.system(size: 13))
                            .foregroundStyle(Theme.text)
                        Text("用库里的海报拼成一张合成封面，替换服务器自带的封面图")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: 0)
                    Toggle("", isOn: $collage.enabled)
                        .toggleStyle(.switch)
                        .labelsHidden()
                }

                if collage.enabled {
                    HStack(alignment: .center, spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("海报墙风格")
                                .font(.system(size: 13))
                                .foregroundStyle(Theme.text)
                            Text("17 款构图，按服务器分别保存")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                        Spacer(minLength: 0)
                        Picker("", selection: $collage.style) {
                            ForEach(LibraryCollageStyle.allCases, id: \.self) { style in
                                Text(style.label).tag(style)
                            }
                        }
                        .labelsHidden()
                        .pickerStyle(.menu)
                        .frame(width: 150)
                    }
                }
            }

            HStack(spacing: 10) {
                Button(saving ? "保存中…" : (isExisting ? "保存" : "添加并连接")) { save() }
                    .buttonStyle(PrimaryButtonStyle())
                    .disabled(saving
                        || (!usesServerName && name.trimmingCharacters(in: .whitespaces).isEmpty)
                        || currentAddressMissing
                        || (isCloud && cloudCredential.isEmpty))

                Button("取消") {
                    closeForm()
                }
                    .buttonStyle(SecondaryButtonStyle())
            }
            .padding(.top, 4)
        }
        .padding(18)
        .frame(maxWidth: 480, alignment: .leading)
        // 卡片呈现对齐选类型弹框的描边语言（发丝描边把表单立成浮在页面上
        // 的弹框）。不挂投影：投影在 ScrollView 里会把子元素的影子合成到
        // 卡片内容上（灰斑），Windows 侧 PanelCard 也是同样理由不挂投影。
        // 翻转旋转挂在这条链上，和 AddSourcePicker 同构。
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 16))
        .overlay(
            RoundedRectangle(cornerRadius: 16).stroke(Theme.line, lineWidth: 1)
        )
        .rotation3DEffect(.degrees(formFlip), axis: (x: 0, y: 1, z: 0),
                          perspective: 0.35)
        .opacity(formFlip > 80 ? 0 : 1)
    }

    /// 表单弹层：新增时从类型弹框翻转进来，编辑直接出现。
    /// 不垫压暗层（Owner item 189：和选类型弹框一样，表单后面不要遮罩）；
    /// 透明层只负责接住卡片外的点击收起表单，行为不变。
    /// 垂直方向：内容不足一屏时上下留白相等（居中），超过一屏时照常滚动不裁切（item 274）。
    /// 弹层容器挂在 PageScroll 的 .overlay 上：顶边让出顶栏（Theme.topBarHeight，
    /// 实测 52）、底边贴窗口底。表单比视口短时两个 Spacer 在容器里居中 → 相对窗口
    /// 上下留白差整一条顶栏高。表单没填满视口时把 ScrollView 上移半条顶栏高，居中
    /// 基准对齐窗口；填满时（长表单正常滚动）不移，顶边留在顶栏下不被遮。
    @State private var formCardHeight = 0.0
    @State private var formViewportHeight = 0.0

    /// 补偿条件：视口到封顶高度且表单放得下（Spacer 真的在均分空余）才补。
    /// 矮窗口里内容恒 820 要滚动、不走居中路，不补（维持存量行为）。
    private var formCenteringShift: CGFloat {
        guard formViewportHeight >= 819.5, formCardHeight > 0,
              formCardHeight <= formViewportHeight
        else { return 0 }
        return -Theme.topBarHeight / 2
    }

    private var formOverlay: some View {
        ZStack {
            Color.black.opacity(0.001)
                .ignoresSafeArea()
                .contentShape(Rectangle())
                .onTapGesture { closeForm() }

            // 居中放在 ScrollView 内容里：内层 VStack minHeight 顶到封顶高度 820，
            // 内容不足一屏时两个 Spacer 均分空余（上下留白相等），超过一屏时
            // VStack 被内容撑开、正常滚动不裁切（item 274，和 Windows 侧
            // MinHeight=ViewportHeight 同一思路）。maxWidth 锁住宽度提案：
            // 内层 VStack 不填宽的话长表单会塌成固有宽度。
            // 量表单卡高度：决定 formCenteringShift 是否回补顶栏半高。
            ScrollView {
                VStack(spacing: 0) {
                    Spacer(minLength: 0)
                    form
                        .padding(12)
                        .background(GeometryReader { g in
                            Color.clear
                                .onAppear {
                                    formCardHeight = g.size.height
                                    Self.logFormGeom("card top=\(g.frame(in: .global).minY) h=\(g.size.height)")
                                }
                                .onChange(of: g.size.height) { formCardHeight = $0 }
                                // offset 生效后位置会变，这里报落定值。
                                .onChange(of: g.frame(in: .global).minY) { minY in
                                    Self.logFormGeom("card settled top=\(minY)")
                                }
                        })
                    Spacer(minLength: 0)
                }
                .frame(maxWidth: .infinity, minHeight: 820)
            }
            .scrollIndicators(.hidden)
            // ScrollView 的内容默认让开安全区（顶部会整块下移一条）；弹层要盖整窗，
            // 居中基准才和窗口一致。
            .ignoresSafeArea()
            .frame(maxWidth: 540, maxHeight: 820)
            // 视口量测放在 .frame 之后：量的是封顶后的真实视口高度。
            .background(GeometryReader { g in
                Color.clear
                    .onAppear { formViewportHeight = g.size.height }
                    .onChange(of: g.size.height) { formViewportHeight = $0 }
            })
            // 短表单上移半条顶栏高，把居中基准从容器拉回窗口（见 formCenteringShift）。
            .offset(y: formCenteringShift)
        }
        // 巡检几何日志：容器顶 = 窗口顶 + 顶栏高、容器底 = 窗口底，用它把
        // 卡片 global 坐标反推成窗口相对上下留白。
        .background(GeometryReader { g in
            Color.clear.onAppear {
                Self.logFormGeom("container top=\(g.frame(in: .global).minY) h=\(g.size.height)")
            }
        })
        // 弹层要盖整窗：不忽略安全区的话底部会少一条，居中基准偏低、上下留白不等。
        .ignoresSafeArea()
    }

    /// 截图巡检才打几何日志（DVPLAYER_SHOT 非空），日常启动不吵。
    private static func logFormGeom(_ message: String) {
        guard ProcessInfo.processInfo.environment["DVPLAYER_SHOT"] != nil else { return }
        NSLog("[FormGeom] \(message)")
    }

    private func closeForm() {
        withAnimation(.easeOut(duration: 0.16)) { formOpen = false }
        formFlip = 90
        resetPlexLogin()
        editing = nil
    }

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
    private func beginAdd(kind requested: String) {
        let selected = SourceKindCatalog.normalize(requested)
        formFlip = 90
        formOpen = true
        DispatchQueue.main.async {
            withAnimation(.easeOut(duration: 0.32)) { formFlip = 0 }
        }
        editing = SourceConfig(name: "", kind: selected, base: "")
        kind = selected
        name = ["local", "strm", "p115", "quark"].contains(selected)
            ? Self.defaultName(for: selected) : ""
        base = ""
        folderPaths = [""]
        onlineScrape = false
        username = ""
        password = ""
        proxy = ""
        cloudCredential = ""
        cloudAccount = ""
        spareLines = []
        mainLineName = ""
        collage = LibraryCollageOptions()
        // 新增路径：高级选项默认折叠（item 274）。
        advancedExpanded = false
    }

    private static func defaultName(for kind: String) -> String {
        switch kind {
        case "local": return "本地文件夹"
        case "strm": return "STRM 文件夹"
        case "smb", "cifs": return "SMB"
        case "nfs": return "NFS"
        case "webdav": return "WebDAV"
        default: return MediaText.sourceKindLabel(kind)
        }
    }

    private var defaultName: String { Self.defaultName(for: kind) }

    /// 选目录或单个 ISO / 视频文件；可以一次选多个。
    private func chooseFolders() {
        let panel = NSOpenPanel()
        panel.title = "选择要加入媒体库的文件夹"
        panel.message = "可以多选；目录会整库扫描，也可以直接选 ISO 或视频文件。"
        panel.canChooseFiles = true
        panel.canChooseDirectories = true
        panel.allowsMultipleSelection = true

        guard panel.runModal() == .OK, !panel.urls.isEmpty else { return }
        let picked = panel.urls.map(\.path)

        if cleanedFolderPaths.isEmpty {
            folderPaths = picked
        } else {
            folderPaths.append(contentsOf: picked)
        }
        // 同一个目录选两次不留重复行。
        var seen = Set<String>()
        folderPaths = folderPaths.filter { seen.insert($0).inserted }

        if name.isEmpty || name == defaultName {
            name = panel.urls[0].lastPathComponent
        }
    }

    private func beginEdit(_ config: SourceConfig) {
        formFlip = 0
        formOpen = true
        editing = config
        kind = config.kind
        name = config.name
        base = config.base
        let saved = config.paths?.filter { !$0.isEmpty } ?? []
        folderPaths = saved.isEmpty ? [config.base] : saved
        username = config.username
        password = config.password
        proxy = config.proxy ?? ""
        cloudCredential = CloudCredentialStore.load(sourceId: config.id) ?? ""
        cloudAccount = config.account ?? ""
        spareLines = (config.lines ?? [])
            .filter { !$0.isEmpty }
            .map { LineDraft(name: config.lineNames?[$0] ?? "", url: $0) }
        mainLineName = config.lineNames?[config.base] ?? ""
        onlineScrape = config.onlineScrape ?? false
        collage = state.settings.libraryCollages[config.id] ?? LibraryCollageOptions()
        // 高级选项默认折叠；但这个源在代理 / 备用线路 / 别名 / 联网刮削 / 海报墙上已有值时
        // 自动展开，编辑不把已填的数据藏起来（item 274）。
        advancedExpanded = !proxy.trimmingCharacters(in: .whitespaces).isEmpty
            || !spareLines.isEmpty || !mainLineName.isEmpty
            || onlineScrape || collage.enabled
    }

    private func save() {
        guard var config = editing else { return }
        // 编辑已有源时类型锁定：沿用保存前的类型，只有新增才用弹框里选的类型。
        config.kind = SourceTypeLock.effectiveKind(
            state.settings.sources.first(where: { $0.id == config.id }),
            selected: kind
        )
        config.name = name.trimmingCharacters(in: .whitespaces)
        if config.isFolderKind {
            let paths = cleanedFolderPaths
            // 只有一个目录时仍然只写 base，老版本核心/老配置都能直接读。
            config.paths = paths.count > 1 ? paths : nil
            config.base = paths.first ?? ""
            config.onlineScrape = config.kind == "strm" ? onlineScrape : nil
        } else {
            config.paths = nil
            config.base = base.trimmingCharacters(in: .whitespaces)
        }
        config.username = username
        // 编辑时密码框是空的：沿用原来的密码，别因为改个名字就把源改失联。
        if password.isEmpty,
           let old = state.settings.sources.first(where: { $0.id == config.id }) {
            config.password = old.password
        } else {
            config.password = password
        }
        config.proxy = proxy.trimmingCharacters(in: .whitespaces)
        if config.kind == "p115" || config.kind == "quark" {
            config.base = ""
            config.paths = nil
            config.username = ""
            config.password = ""
            config.lines = nil
            config.lineNames = nil
            config.credential = cloudCredential.isEmpty ? nil : cloudCredential
            config.account = cloudAccount.isEmpty ? nil : cloudAccount
        }
        // 备用线路只在 HTTP 服务器源上有意义；本地 / 挂载源把地址当路径用。
        config.lines = Self.httpKinds.contains(config.kind) && !cleanedSpareLines.isEmpty
            ? cleanedSpareLines
            : nil
        // 别名以 URL 为键：切线路 / 自动换线都不会让名字错位。
        // Plex 的线路由登录带出、表单里没有别名输入：保留已有别名，别在编辑时丢掉。
        if supportsLineNames(for: config.kind) {
            config.lineNames = cleanedLineNames
        }

        saving = true
        let savedCollage = collage
        Task {
            let ok = await state.saveSource(config, collage: savedCollage)
            // 连接在后台继续（可能被慢源拖很久），这里只负责把表单收起来。
            saving = false
            // Keychain 写失败时表单留在原处，AppState 已弹了原因；
            // 只有真存进去才关表单报「已保存」。
            guard ok else { return }
            closeForm()
            state.showToast("已保存")
        }
    }
}

// MARK: - Plex 网页登录

extension SourcesPage {
    /// 账号行文案：登录后显示服务器数量。
    var plexAccountLine: String {
        if plexSession != nil {
            return "已打开授权页，授权后会自动带回服务器。"
        }
        if !plexServers.isEmpty {
            let lines = plexServers.reduce(0) { $0 + $1.lines.count }
            let lineNote = lines > plexServers.count ? "，共 \(lines) 条线路" : ""
            return "已登录，找到 \(plexServers.count) 台服务器\(lineNote)。"
        }
        return "登录后自动列出这个账号能访问的服务器。"
    }

    func plexServerLabel(_ server: PlexServer) -> String {
        var label = server.name
        if !server.online { label += "（离线）" }
        if !server.owned { label += "（共享）" }
        // 多条线路数：登录后核心会把本地 / 远程 / relay 一起带出来。
        if server.lines.count > 1 { label += " · \(server.lines.count) 条线路" }
        return label
    }

    /// 开始登录：核心给 PIN 与官方地址，浏览器打开后轮询到授权成功。
    func startPlexLogin() {
        plexStatus = nil
        plexStatusIsError = false
        // PlexLogin.start 是阻塞调用（向 plex.tv 申请 PIN，最长 ~15s）：
        // 挪到后台线程，回来再在主线程更新界面并开轮询。
        Task.detached(priority: .userInitiated) {
            let begun: Result<PlexLoginStart, Error>
            do {
                begun = .success(try PlexLogin.start())
            } catch {
                begun = .failure(error)
            }
            await MainActor.run {
                switch begun {
                case .success(let begun):
                    plexSession = begun.session
                    // 只打开核心给出的官方地址，不做任何改写或拼接。
                    if let url = URL(string: begun.authUrl) {
                        NSWorkspace.shared.open(url)
                    }
                    // 浏览器抢焦点后，本进程仍在轮询；授权一完成就把窗口拉回前台，
                    // 不需要用户自己切回来。
                    plexStatus = "已打开 Plex 授权页，授权后会自动完成，无需手动返回。"
                    plexStatusIsError = false
                    pollPlexLogin(session: begun.session, delayMs: max(begun.pollAfterMs, 1000))
                case .failure(let error):
                    plexStatus = "无法开始登录：\(error.localizedDescription)"
                    plexStatusIsError = true
                }
            }
        }
    }

    /// 按核心给的间隔轮询，直到授权、过期或用户取消。
    ///
    /// 整个循环跑在主 actor 上：@State 的读写和 NSApp 调用都在主线程（Swift 5
    /// 模式不强制，但后台改 @State 不严谨）；阻塞的 `PlexLogin.poll` 是同步
    /// 网络调用，跳到后台线程执行，结果回主 actor 处理。
    func pollPlexLogin(session: String, delayMs: Int) {
        plexTask?.cancel()
        plexTask = Task { @MainActor in
            var delay = delayMs
            while !Task.isCancelled, plexSession == session {
                try? await Task.sleep(nanoseconds: UInt64(delay) * 1_000_000)
                if Task.isCancelled || plexSession != session { return }

                let poll: PlexLoginPoll
                do {
                    poll = try await Task.detached(priority: .userInitiated) {
                        try PlexLogin.poll(session: session)
                    }.value
                } catch {
                    // 一次网络抖动不该把整次登录作废：Plex 的 PIN 有 5 分钟，
                    // 期间继续按退避重试。只有会话失效 / 需要重新授权才结束。
                    if let plexError = error as? PlexLoginError,
                       !plexError.isFatalForLogin,
                       plexError.retryable || plexError.code == "PROVIDER_RESPONSE_INVALID" {
                        NSLog("[PlexLogin] 轮询暂时失败（将继续重试）：\(plexError.code) \(plexError.message)")
                        // 把 code 直接显示出来：卡住时用户能一次说清是超时还是别的。
                        plexStatus = "网络暂时不可用（\(plexError.code)），正在重试…"
                        plexStatusIsError = false
                        delay = min(max(delay * 2, 1500), 5000)
                        continue
                    }
                    NSLog("[PlexLogin] 致命错误，结束会话：\(error.localizedDescription)")
                    plexStatus = "登录状态读取失败：\(error.localizedDescription)"
                    plexStatusIsError = true
                    endPlexSession()
                    return
                }

                // 阻塞 poll 期间会话可能已被取消（用户关窗口 / 重新开始登录）：
                // 不再按 poll 结果走——否则主动取消会被误报成「登录已超时」，
                // 旧循环还会 endPlexSession() 误伤新一轮登录。
                if Task.isCancelled || plexSession != session { return }

                if poll.isAuthorized {
                    // 用户刚才在浏览器里点的授权：把程序自己带回前台，
                    // 等同于「验证成功后跳转回程序」。
                    NSApp.activate(ignoringOtherApps: true)
                    NSApp.windows.first(where: { $0.contentView != nil })?.makeKeyAndOrderFront(nil)
                    plexServers = poll.servers
                    plexStatus = poll.servers.isEmpty
                        ? "登录成功，但这个账号没有可见的 Plex 服务器。"
                        : nil
                    plexStatusIsError = poll.servers.isEmpty
                    let preferred = poll.servers.firstIndex { $0.online } ?? 0
                    if poll.servers.indices.contains(preferred) {
                        plexSelectedServer = poll.servers[preferred].machineId
                        applyPlexServer(poll.servers[preferred].machineId)
                    }
                    endPlexSession()
                    return
                }

                if poll.isExpired {
                    plexStatus = "登录已超时，请重新点「登录 Plex」。"
                    plexStatusIsError = true
                    endPlexSession()
                    return
                }

                delay = min(max(poll.pollAfterMs, 1000), 30_000)
            }
        }
    }

    /// 选中服务器就把地址、令牌和备用线路写进表单。
    func applyPlexServer(_ machineId: String) {
        guard let server = plexServers.first(where: { $0.machineId == machineId }) else { return }
        base = server.base
        // 令牌走密码字段：和手动填 X-Plex-Token 是同一条通路，保存逻辑不用第二份。
        password = server.token
        spareLines = server.lines.map { LineDraft(name: "", url: $0) }
        mainLineName = ""
    }

    /// 结束当前登录（保留已选服务器，用户可能还要用）。
    func endPlexSession() {
        if let session = plexSession {
            PlexLogin.cancel(session: session)
        }
        plexTask?.cancel()
        plexTask = nil
        plexSession = nil
    }

    /// 彻底复位：取消登录、清服务器列表、清状态行。
    func resetPlexLogin() {
        endPlexSession()
        plexServers = []
        plexSelectedServer = ""
        plexStatus = nil
        plexStatusIsError = false
    }
}

/// 拖动经过某个源时就让它让位，带动画；松手后高亮消失。
/// 源卡片按类型分组：媒体服务器在前，本地与网络存储在後。
private struct SourceGroup: Identifiable {
    let title: String
    let sources: [SourceConfig]
    var id: String { title }
}

/// 表单里一条可命名线路的草稿。
private struct LineDraft: Identifiable {
    let id = UUID()
    var name: String
    var url: String
}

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
