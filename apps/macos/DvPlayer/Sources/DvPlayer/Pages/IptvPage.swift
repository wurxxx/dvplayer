import AppKit
import SwiftUI
import DvCore

/// 「直播」页：订阅配置中心 + 频道浏览。
///
/// 信息结构对齐 APTV（订阅卡片：名称 / 标签 / 频道数 / 分组数 / 刷新时间 /
/// 脱敏地址；卡片上有使用 / 刷新 / 编辑），视觉沿用 DvPlayer 的 surface / line /
/// 圆角与字号层级，不照抄 APTV 的配色。
struct IptvPage: View {
    @EnvironmentObject private var state: AppState

    @State private var list: IptvList?
    @State private var channels: IptvChannels?
    @State private var loading = true
    @State private var error: String?
    @State private var editing: IptvSubscription?
    @State private var refreshingId: String?
    @State private var selectedGroup = ""
    @State private var query = ""
    @State private var favoritesOnly = false
    @State private var programmes: [String: [IptvProgramme]] = [:]
    @State private var latency: [String: Int] = [:]
    @State private var epgLoadedFor: String?
    @State private var globalEpgOpen = false
    @State private var globalEpgDraft = ""
    @State private var dueChecked = false
    @State private var playedForShot = false

    private var active: IptvSubscription? {
        guard let list else { return nil }
        return list.subscriptions.first { $0.id == list.activeId }
            ?? list.subscriptions.first
    }

    private var subscriptions: [IptvSubscription] { list?.subscriptions ?? [] }

    private var reloadKey: String {
        "\(list?.activeId ?? "")|\(selectedGroup)|\(query)|\(favoritesOnly)"
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                header

                if let error {
                    Text(error)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.danger)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 8)
                        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))
                }

                if loading {
                    ProgressView()
                        .controlSize(.small)
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 60)
                } else if subscriptions.isEmpty {
                    emptyState
                } else {
                    subscriptionGrid
                    if let active, active.channelCount > 0 {
                        channelBrowser(active)
                    } else if let active {
                        Text(active.lastStatus == "error"
                             ? "订阅还没有频道：\(active.lastError)"
                             : "还没有频道。点订阅卡片上的「刷新」拉取一次。")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.faint)
                            .padding(.top, 4)
                    }
                }
            }
            .padding(.leading, state.contentLeading)
            .padding(.trailing, Theme.pageMargin)
            // 外壳已给非首页垫了 52px 顶栏带（ShellView），这里只垫行距，
            // 对齐 RecordsPage；再垫一份 topBarHeight 就是双重计算
            // （2d88956 的直播页 bug：标题低了 52px）。
            .padding(.top, 18)
            .padding(.bottom, 48)
        }
        .task {
            await reload()
            // 自动刷新到期的订阅：打开页面时在后台补一次，不挡首屏。
            if !dueChecked {
                dueChecked = true
                Task {
                    _ = try? await IptvCore.shared.refreshDue()
                    channels = nil
                    await reload()
                    await loadChannels()
                }
            }
        }
        .task(id: reloadKey) { await loadChannels() }
        .sheet(item: $editing) { sub in
            IptvEditSheet(subscription: sub) { saved, refresh in
                Task {
                    if refresh {
                        refreshingId = saved.id
                        do {
                            _ = try await IptvCore.shared.refresh(saved.id)
                        } catch {
                            state.showToast("刷新失败：\(error.localizedDescription)")
                        }
                        refreshingId = nil
                    }
                    await reload()
                    await loadChannels()
                }
            }
        }
        .sheet(isPresented: $globalEpgOpen) {
            globalEpgSheet
        }
    }

    // MARK: - 顶部

    private var header: some View {
        HStack(alignment: .bottom, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Text("直播")
                    .font(.system(size: 27, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Text("订阅电视直播源，管理频道、节目单与请求头。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
            }
            Spacer(minLength: 12)
            Button("默认节目单") {
                globalEpgDraft = list?.globalEpgUrl ?? ""
                globalEpgOpen = true
            }
            .buttonStyle(SecondaryButtonStyle())
            Button("添加") { beginAdd() }
                .buttonStyle(IptvAccentButtonStyle())
        }
    }

    private var emptyState: some View {
        VStack(spacing: 10) {
            Image(systemName: "dot.radiowaves.left.and.right")
                .font(.system(size: 28))
                .foregroundStyle(Theme.line)
            Text("还没有直播订阅")
                .font(.system(size: 14))
                .foregroundStyle(Theme.muted)
            Text("支持 M3U / M3U8 与 TXT（分组用 ,#genre#）")
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
            Button("添加") { beginAdd() }
                .buttonStyle(IptvAccentButtonStyle())
                .padding(.top, 6)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 56)
        .background(Theme.surface.opacity(0.5),
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
    }

    // MARK: - 订阅卡片

    private var subscriptionGrid: some View {
        // 和服务器卡片同一套等高网格：同一行底部齐平，卡片里的 Spacer 把操作行顶到底。
        EqualHeightGrid(subscriptions, minItemWidth: 320, spacing: 16) { sub in
            subscriptionCard(sub)
        }
    }

    private func subscriptionCard(_ sub: IptvSubscription) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .top, spacing: 10) {
                // 和服务器卡片同一套：左上类型图标（电视 + 天线），名称与地址在右。
                ZStack {
                    RoundedRectangle(cornerRadius: 10)
                        .fill(IptvColors.accent.opacity(0.14))
                    Image(systemName: "dot.radiowaves.left.and.right")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(IptvColors.accent)
                }
                .frame(width: 38, height: 38)

                VStack(alignment: .leading, spacing: 4) {
                    Text(sub.name.isEmpty ? "直播订阅" : sub.name)
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                    Text(sub.urlMasked)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.muted)
                        .lineLimit(1)
                        .truncationMode(.middle)
                }
                Spacer(minLength: 4)
                if sub.active {
                    // 「使用中」是状态，不是品牌强调：系统成功绿和服务器在线点同色。
                    HStack(spacing: 4) {
                        Image(systemName: "checkmark.circle.fill")
                            .font(.system(size: 12, weight: .semibold))
                        Text("使用中")
                            .font(.system(size: 12, weight: .medium))
                    }
                    .foregroundStyle(Theme.success)
                    .help("当前使用中的订阅")
                } else {
                    Button("使用") { activate(sub) }
                        .buttonStyle(SecondaryButtonStyle())
                }
            }

            HStack(spacing: 6) {
                if sub.autoRefresh {
                    tag(IptvFormat.refreshLabel(minutes: sub.refreshMinutes))
                }
                if !sub.epgUrl.isEmpty || !sub.tvgUrl.isEmpty {
                    tag("EPG")
                }
                tag("\(sub.channelCount) 个频道")
                tag("\(sub.groupCount) 个分组")
            }

            HStack(spacing: 6) {
                Text("最近刷新 \(IptvFormat.timeLabel(ms: sub.lastRefreshMs))")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                if sub.favoriteCount > 0 {
                    Text("· 收藏 \(sub.favoriteCount)")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
            }

            if sub.lastStatus == "error" && !sub.lastError.isEmpty {
                Text(sub.lastError)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.danger)
                    .lineLimit(1)
            }

            // 行高由等高网格拉伸：多出来的空间留在这里，操作行始终贴底。
            Spacer(minLength: 0)

            Divider().overlay(Theme.hairline)

            HStack(spacing: 8) {
                Button {
                    refresh(sub)
                } label: {
                    HStack(spacing: 5) {
                        if refreshingId == sub.id {
                            ProgressView().controlSize(.mini)
                        } else {
                            Image(systemName: "arrow.clockwise").font(.system(size: 11.5))
                        }
                        Text("刷新").font(.system(size: 12.5))
                    }
                }
                .buttonStyle(SecondaryButtonStyle())
                .disabled(refreshingId != nil)

                Button("编辑") { editing = sub }
                    .buttonStyle(SecondaryButtonStyle())

                Spacer(minLength: 0)

                Button {
                    state.askConfirm(
                        title: "删除订阅",
                        message: "删除订阅「\(sub.name)」？\n频道缓存和收藏会一起移除。",
                        confirmTitle: "删除"
                    ) {
                        remove(sub)
                    }
                } label: {
                    HStack(spacing: 4) {
                        Image(systemName: "trash")
                            .font(.system(size: 12.5))
                        Text("删除")
                            .font(.system(size: 12.5))
                    }
                    .foregroundStyle(Theme.danger)
                    .padding(.horizontal, 8)
                    .frame(height: 28)
                }
                .buttonStyle(.plain)
                .help("删除这个订阅")
            }
        }
        .padding(15)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(sub.active ? IptvColors.accent : Theme.hairline,
                        lineWidth: sub.active ? 1.5 : 1)
        )
        .contextMenu {
            Button("编辑") { editing = sub }
            Button("刷新") { refresh(sub) }
            if !sub.active { Button("设为使用中") { activate(sub) } }
        }
    }

    private func tag(_ text: String, accent: Bool = false) -> some View {
        Text(text)
            .font(.system(size: 11.5, weight: .medium))
            .foregroundStyle(accent ? IptvColors.onAccent : Theme.muted)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(accent ? IptvColors.accent : Theme.surfaceHover,
                        in: Capsule())
    }

    // MARK: - 频道

    private func channelBrowser(_ sub: IptvSubscription) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .firstTextBaseline, spacing: 10) {
                Text("频道")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Text("全部 \(sub.channelCount) 个")
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.faint)
                Spacer(minLength: 8)
                SearchField(placeholder: "搜索频道", text: $query, width: 200)
                Button {
                    favoritesOnly.toggle()
                } label: {
                    HStack(spacing: 5) {
                        Image(systemName: favoritesOnly ? "star.fill" : "star")
                            .font(.system(size: 12.5))
                        Text("收藏")
                            .font(.system(size: 12.5))
                    }
                    .foregroundStyle(favoritesOnly ? IptvColors.onAccent : Theme.muted)
                    .padding(.horizontal, 10)
                    .frame(height: 34)
                    .background(favoritesOnly ? IptvColors.accent : Theme.surface,
                                in: RoundedRectangle(cornerRadius: 9))
                    .overlay(RoundedRectangle(cornerRadius: 9)
                        .stroke(favoritesOnly ? Color.clear : Theme.hairline, lineWidth: 1))
                }
                .buttonStyle(.plain)
                .help("只看收藏")
            }

            if !sub.hideGroups {
                groupChips(sub)
            }

            let rows = channels?.channels ?? []
            if rows.isEmpty {
                Text(query.isEmpty ? "这个分组没有频道。" : "没有匹配的频道。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .padding(.vertical, 22)
                    .frame(maxWidth: .infinity)
            } else {
                VStack(spacing: 0) {
                    ForEach(Array(rows.enumerated()), id: \.element.id) { index, channel in
                        channelRow(sub, channel)
                        if index < rows.count - 1 {
                            Rectangle().fill(Theme.hairline).frame(height: 1)
                                .padding(.leading, 58)
                        }
                    }
                }
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusCard))
                .overlay(RoundedRectangle(cornerRadius: Theme.radiusCard)
                    .stroke(Theme.hairline, lineWidth: 1))
            }
        }
        .padding(.top, 6)
    }

    private func groupChips(_ sub: IptvSubscription) -> some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                groupChip("全部", value: "")
                ForEach(channels?.groups ?? []) { group in
                    groupChip("\(group.name) \(group.count)", value: group.name)
                }
            }
            .padding(.vertical, 1)
        }
    }

    private func groupChip(_ label: String, value: String) -> some View {
        let selected = selectedGroup == value
        return Button {
            selectedGroup = value
        } label: {
            Text(label)
                .font(.system(size: 12.5, weight: selected ? .semibold : .regular))
                .foregroundStyle(selected ? IptvColors.onAccent : Theme.muted)
                .padding(.horizontal, 10)
                .padding(.vertical, 5)
                .background(selected ? IptvColors.accent : Theme.surface,
                            in: Capsule())
                .overlay(Capsule().stroke(selected ? Color.clear : Theme.hairline, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private func channelRow(_ sub: IptvSubscription, _ channel: IptvChannel) -> some View {
        HStack(spacing: 10) {
            if !sub.hideLogo {
                logoView(channel)
            }

            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    if let number = channel.number, !number.isEmpty {
                        Text(number)
                            .font(.system(size: 11.5, weight: .semibold))
                            .foregroundStyle(Theme.faint)
                            .frame(minWidth: 20, alignment: .trailing)
                    }
                    Text(channel.name)
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                    if !sub.hideGroups, let group = channel.groups.first, group != "未分组" {
                        Text(group)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 1)
                            .background(Theme.surfaceHover, in: Capsule())
                    }
                }
                if !sub.hidePreview, let line = previewLine(channel) {
                    Text(line)
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                        .lineLimit(1)
                }
            }

            Spacer(minLength: 8)

            if !sub.hideLatency, let ms = latency[channel.id] {
                Text("\(ms) ms")
                    .font(.system(size: 11.5))
                    .foregroundStyle(ms < 200 ? Theme.success : (ms < 600 ? Theme.muted : Theme.danger))
                    .monospacedDigit()
            }

            Button {
                toggleFavorite(sub, channel)
            } label: {
                Image(systemName: channel.favorite ? "star.fill" : "star")
                    .font(.system(size: 12.5))
                    .foregroundStyle(channel.favorite ? Theme.accentInk : Theme.faint)
                    .frame(width: 28, height: 28)
            }
            .buttonStyle(.plain)
            .help(channel.favorite ? "取消收藏" : "收藏")

            Button {
                play(sub, channel)
            } label: {
                Image(systemName: "play.fill")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.text)
                    .frame(width: 30, height: 28)
                    .background(Theme.surfaceHover,
                                in: RoundedRectangle(cornerRadius: 8))
            }
            .buttonStyle(.plain)
            .help("播放 \(channel.name)")
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 9)
        .contentShape(Rectangle())
        .onTapGesture { play(sub, channel) }
    }

    @ViewBuilder
    private func logoView(_ channel: IptvChannel) -> some View {
        if let logo = channel.logo, let url = URL(string: logo) {
            RemoteLogo(url: url)
        } else {
            logoPlaceholder
        }
    }

    private var logoPlaceholder: some View {
        RoundedRectangle(cornerRadius: 7)
            .fill(Theme.surfaceHover)
            .frame(width: 34, height: 34)
            .overlay(
                Image(systemName: "tv")
                    .font(.system(size: 12))
                    .foregroundStyle(Theme.faint)
            )
    }

    private func previewLine(_ channel: IptvChannel) -> String? {
        guard let items = programmes[channel.id], !items.isEmpty else { return nil }
        let now = Int(Date().timeIntervalSince1970 * 1000)
        let current = items.last { programme in
            let end = programme.endMs ?? (programme.startMs + 3_600_000)
            return programme.startMs <= now && end > now
        }
        if let current {
            let end = current.endMs.map { IptvFormat.clock(ms: $0) } ?? ""
            var line = end.isEmpty
                ? "正在播：\(current.title)"
                : "正在播：\(current.title)  \(IptvFormat.clock(ms: current.startMs))–\(end)"
            let currentEnd = current.endMs ?? (current.startMs + 3_600_000)
            if let next = items.first(where: { $0.startMs >= currentEnd }) {
                line += "  ·  下一档：\(next.title) \(IptvFormat.clock(ms: next.startMs))"
            }
            return line
        }
        if let next = items.first(where: { $0.startMs > now }) {
            return "下一档：\(next.title)  \(IptvFormat.clock(ms: next.startMs))"
        }
        return nil
    }

    // MARK: - 数据

    private func reload() async {
        do {
            let fresh = try await IptvCore.shared.list()
            list = fresh
            error = nil
            if let active = active, active.hideGroups { selectedGroup = "" }
            if editing == nil,
               let wanted = ProcessInfo.processInfo.environment["DVPLAYER_IPTV_EDIT"],
               !wanted.isEmpty,
               let sub = fresh.subscriptions.first(where: { $0.id == wanted }) ?? fresh.subscriptions.first {
                editing = sub
            }
        } catch {
            self.error = error.localizedDescription
        }
        loading = false
    }

    private func loadChannels() async {
        guard let sub = active, sub.channelCount > 0 else {
            channels = nil
            return
        }
        do {
            let fresh = try await IptvCore.shared.channels(
                sub.id,
                group: sub.hideGroups ? "" : selectedGroup,
                query: query,
                favoritesOnly: favoritesOnly
            )
            channels = fresh
            if !playedForShot,
               let wanted = ProcessInfo.processInfo.environment["DVPLAYER_IPTV_PLAY"],
               !wanted.isEmpty,
               let channel = fresh.channels.first(where: { $0.name.contains(wanted) }) ?? fresh.channels.first {
                playedForShot = true
                play(sub, channel)
                if let frame = ProcessInfo.processInfo.environment["DVPLAYER_PLAY_FRAME"] {
                    Task {
                        try? await Task.sleep(nanoseconds: 8_000_000_000)
                        PlayerLauncher.shared.current?.mpv.screenshotWindow(to: frame)
                    }
                }
            }
            if epgLoadedFor != sub.id {
                epgLoadedFor = sub.id
                await loadEpg(sub, channels: fresh)
            }
        } catch {
            self.error = error.localizedDescription
        }
    }

    private func loadEpg(_ sub: IptvSubscription, channels: IptvChannels) async {
        guard !sub.hidePreview else { return }
        let ids = Array(channels.channels.prefix(50).map(\.id))
        guard !ids.isEmpty else { return }
        if let epg = try? await IptvCore.shared.epg(sub.id, channelIds: ids) {
            programmes.merge(epg.channels) { _, new in new }
        }
        guard !sub.hideLatency else { return }
        let probeIds = Array(channels.channels.prefix(24).map(\.id))
        if let result = try? await IptvCore.shared.probe(sub.id, channelIds: probeIds) {
            latency.merge(result) { _, new in new }
        }
    }

    private func activate(_ sub: IptvSubscription) {
        Task {
            do {
                _ = try await IptvCore.shared.activate(sub.id)
                selectedGroup = ""
                query = ""
                favoritesOnly = false
                programmes = [:]
                latency = [:]
                epgLoadedFor = nil
                channels = nil
                await reload()
                await loadChannels()
            } catch {
                state.showToast("切换失败：\(error.localizedDescription)")
            }
        }
    }

    private func refresh(_ sub: IptvSubscription) {
        guard refreshingId == nil else { return }
        refreshingId = sub.id
        Task {
            do {
                _ = try await IptvCore.shared.refresh(sub.id)
                programmes = [:]
                latency = [:]
                epgLoadedFor = nil
                channels = nil
                await reload()
                await loadChannels()
                state.showToast("已刷新「\(sub.name)」")
            } catch {
                await reload()
                state.showToast("刷新失败：\(error.localizedDescription)")
            }
            refreshingId = nil
        }
    }

    private func remove(_ sub: IptvSubscription) {
        Task {
            do {
                try await IptvCore.shared.remove(sub.id)
                channels = nil
                await reload()
                await loadChannels()
            } catch {
                state.showToast("删除失败：\(error.localizedDescription)")
            }
        }
    }

    private func toggleFavorite(_ sub: IptvSubscription, _ channel: IptvChannel) {
        Task {
            do {
                _ = try await IptvCore.shared.favorite(sub.id, channelId: channel.id, favorite: !channel.favorite)
                await loadChannels()
                await reload()
            } catch {
                state.showToast("收藏失败：\(error.localizedDescription)")
            }
        }
    }

    private func play(_ sub: IptvSubscription, _ channel: IptvChannel) {
        Task {
            do {
                let plan = try await IptvCore.shared.play(sub.id, channelId: channel.id)
                PlayerLauncher.shared.playLive(
                    title: plan.title,
                    url: plan.url,
                    headers: plan.headers,
                    proxy: plan.proxy
                )
            } catch {
                state.showToast("播放失败：\(error.localizedDescription)")
            }
        }
    }

    private func beginAdd() {
        var draft = IptvSubscription()
        draft.name = ""
        draft.autoRefresh = true
        draft.refreshMinutes = 24 * 60
        editing = draft
    }

    // MARK: - 全局默认节目单

    private var globalEpgSheet: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("默认节目单")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.text)
            Text("订阅没有填节目单、源文件也没有 url-tvg 时使用这个地址。支持 XMLTV 与 DIYP。")
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .fixedSize(horizontal: false, vertical: true)
            VStack(alignment: .leading, spacing: 6) {
                FieldLabel(text: "节目单地址")
                InputField(placeholder: "https://example.com/epg.xml", text: $globalEpgDraft)
            }
            HStack {
                Spacer()
                Button("取消") { globalEpgOpen = false }
                    .buttonStyle(SecondaryButtonStyle())
                Button("保存") {
                    let value = globalEpgDraft
                    globalEpgOpen = false
                    Task {
                        do {
                            try await IptvCore.shared.setGlobalEpg(value)
                            await reload()
                        } catch {
                            state.showToast("保存失败：\(error.localizedDescription)")
                        }
                    }
                }
                .buttonStyle(IptvAccentButtonStyle())
            }
        }
        .padding(22)
        .frame(width: 520)
        .background(Theme.bg)
    }
}

/// 直播页固定琥珀色：不跟各端主题色走。
///
/// 和第二阶段线路选择器同一套：mac / Windows / Android 都是 `#FFB020` +
/// 深字 `#1A1200`；用户换主题色只影响应用其它地方。
enum IptvColors {
    static let accent = Color(hex: 0xFFB020)
    static let onAccent = Color(hex: 0x1A1200)
}

/// 固定琥珀主按钮（添加订阅 / 保存并刷新）。
struct IptvAccentButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: 13, weight: .semibold))
            .foregroundStyle(IptvColors.onAccent)
            .padding(.horizontal, 14)
            .padding(.vertical, 7)
            .background(IptvColors.accent.opacity(configuration.isPressed ? 0.82 : 1),
                        in: RoundedRectangle(cornerRadius: 9))
            .contentShape(RoundedRectangle(cornerRadius: 9))
    }
}

/// 直播页共用的文案格式。三端保持一致（Windows / Android 同名字段同格式）。
enum IptvFormat {
    static func refreshLabel(minutes: Int) -> String {
        if minutes % (24 * 60) == 0 { return "每 \(minutes / (24 * 60)) 天" }
        if minutes % 60 == 0 { return "每 \(minutes / 60) 小时" }
        return "每 \(minutes) 分钟"
    }

    static func timeLabel(ms: Int) -> String {
        guard ms > 0 else { return "从未刷新" }
        let date = Date(timeIntervalSince1970: Double(ms) / 1000)
        let formatter = DateFormatter()
        formatter.dateFormat = "MM-dd HH:mm"
        return formatter.string(from: date)
    }

    static func clock(ms: Int) -> String {
        let date = Date(timeIntervalSince1970: Double(ms) / 1000)
        let formatter = DateFormatter()
        formatter.dateFormat = Calendar.current.isDateInToday(date) ? "HH:mm" : "MM-dd HH:mm"
        return formatter.string(from: date)
    }
}


/// 台标：AsyncImage 在 macOS 上对 HTTP 图片经常停在加载态，
/// 直接走 URLSession + NSImage，行为和海报缓存一致。
///
/// 下载限长 2 MB（台标是图标，超限一律当坏地址）；内存缓存用 actor
/// 收敛——列表滚动时同一个台标会被反复请求，不限长不缓存会把带宽耗光。
private actor IptvLogoLoader {
    static let shared = IptvLogoLoader()
    private static let maxBytes = 2 * 1024 * 1024

    /// 失败也记 null：坏地址不反复重试。
    private var cache: [URL: NSImage?] = [:]
    /// 在途去重：同一 URL 的并发请求共享一个下载 Task。缓存要等下载完成
    /// 才写入，不去重的话首屏几十个 RemoteLogo 同时进来会全部 miss，把同一
    /// 张图并发重复下载（实测 23 次 ≈ 72MB 带宽）；订阅刷新重建列表时同一批
    /// URL 撞上的那波在途下载，也在这里收敛成同一个任务。
    private var inFlight: [URL: Task<NSImage?, Never>] = [:]

    func image(url: URL) async -> NSImage? {
        if let entry = cache[url] {
            return entry
        }
        if let task = inFlight[url] {
            return await task.value
        }
        let task = Task<NSImage?, Never> { [weak self] in
            guard let self else { return nil }
            let image = await self.fetch(url: url)
            await self.remember(url: url, image: image)
            return image
        }
        inFlight[url] = task
        let image = await task.value
        inFlight[url] = nil
        return image
    }

    /// 下载并解码；网络 / 状态码 / 超限 / 解码任何一步失败都返回 nil。
    private func fetch(url: URL) async -> NSImage? {
        // 先 HEAD 预检 Content-Length：超限的直接不下载。整包拉回来再查大小，
        // 带宽已经耗掉了，只省了个解码（3 MB 的大图尤其亏）。HEAD 不被支持 /
        // 没给长度时退回 GET，由下面的限长检查兜底。
        if await Self.overSize(url: url) {
            return nil
        }
        guard let (data, response) = try? await URLSession.shared.data(from: url),
              let http = response as? HTTPURLResponse,
              (200...299).contains(http.statusCode),
              data.count <= Self.maxBytes,
              let image = NSImage(data: data)
        else {
            return nil
        }
        return image
    }

    /// HEAD 预检：Content-Length 明确超过限长才返回 true；
    /// HEAD 失败 / 非 2xx / 没给长度都返回 false（交给 GET 兜底）。
    private static func overSize(url: URL) async -> Bool {
        var request = URLRequest(url: url)
        request.httpMethod = "HEAD"
        guard let (_, response) = try? await URLSession.shared.data(for: request),
              let http = response as? HTTPURLResponse,
              (200...299).contains(http.statusCode),
              let length = http.value(forHTTPHeaderField: "Content-Length").flatMap(Int.init)
        else {
            return false
        }
        return length > Self.maxBytes
    }

    private func remember(url: URL, image: NSImage?) {
        // 频道最多 5 万个，台标不能无限囤：和 Android 对齐，超 512 整表清空重来。
        if cache.count > 512 {
            cache.removeAll()
        }
        cache[url] = image
    }
}

private struct RemoteLogo: View {
    let url: URL
    @State private var image: NSImage?

    var body: some View {
        Group {
            if let image {
                Image(nsImage: image)
                    .resizable()
                    .scaledToFit()
            } else {
                RoundedRectangle(cornerRadius: 7)
                    .fill(Theme.surfaceHover)
                    .overlay(
                        Image(systemName: "tv")
                            .font(.system(size: 12))
                            .foregroundStyle(Theme.faint)
                    )
            }
        }
        .frame(width: 34, height: 34)
        .clipShape(RoundedRectangle(cornerRadius: 7))
        .task(id: url) {
            image = await IptvLogoLoader.shared.image(url: url)
        }
    }
}
