import SwiftUI
import AppKit
import DvCore

/// 直播源下的每个 live 媒体库就是一个分组，不从频道名推断分组。
struct CustomLiveView: View {
    @EnvironmentObject private var state: AppState
    let sourceId: String
    let library: MediaLibrary

    @State private var selectedLibrary: MediaLibrary?
    @State private var refreshSerial = 0
    @State private var search = ""
    @FocusState private var refreshFocused: Bool

    var body: some View {
        let live = state.libraries.filter { $0.category.lowercased() == "live" }
        let groups = live.filter { $0.sourceId == sourceId }
        let current = groups.first { $0.id == selectedLibrary?.id && $0.sourceId == selectedLibrary?.sourceId } ?? library
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 14) {
                Text("直播")
                    .font(.system(size: Tokens.page, weight: .semibold))
                    .foregroundStyle(Theme.text)
                sourceMenu(live)
                Spacer(minLength: 8)
                SearchField(placeholder: "搜索频道或节目…", text: $search, width: 230)
                    .accessibilityLabel("搜索频道或节目")
                Button {
                    refreshSerial &+= 1
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: Tokens.control, weight: .medium))
                        .frame(height: 22)
                }
                .buttonStyle(LiveGhostButtonStyle())
                .focused($refreshFocused)
                .liveFocusRing(refreshFocused)
                .help("刷新节目单")
                .accessibilityLabel("刷新节目单")
            }
            if groups.count > 1 {
                ScrollViewReader { proxy in
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 4) {
                            ForEach(groups) { group in
                                LiveTab(title: groupTitle(group), selected: current.id == group.id) {
                                    selectedLibrary = group
                                }
                                .help(group.title)
                                .id(group.id)
                            }
                        }
                    }
                    .onChange(of: current.id) { proxy.scrollTo($0, anchor: .center) }
                }
            }
            LiveChannels(library: current, refreshSerial: refreshSerial, search: $search)
                .id(current)
        }
        .padding(.leading, state.contentLeading)
        .padding(.trailing, Theme.pageMargin)
        .padding(.top, Theme.topBarHeight + 12)
        .padding(.bottom, 24)
        .onChange(of: sourceId) { _ in selectedLibrary = nil }
    }

    private func sourceMenu(_ live: [MediaLibrary]) -> some View {
        var seen = Set<String>()
        let sources = live.map(\.sourceId).filter { seen.insert($0).inserted }
        return Menu {
            ForEach(sources, id: \.self) { id in
                Button {
                    if id != sourceId { state.openSource(id) }
                } label: {
                    let name = state.settings.sources.first { $0.id == id }?.name
                        ?? state.connections.first { $0.id == id }?.name ?? "直播来源"
                    if id == sourceId { Label(name, systemImage: "checkmark") } else { Text(name) }
                }
            }
        } label: {
            Text(state.scopeName)
                .lineLimit(1)
                .foregroundStyle(Theme.text)
        }
        .menuStyle(.borderlessButton)
        .frame(width: 156, height: Tokens.inputHeight)
        .padding(.horizontal, 12)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl).stroke(Theme.line))
        .accessibilityLabel("直播来源：\(state.scopeName)")
    }

    private func groupTitle(_ group: MediaLibrary) -> String {
        let prefix = state.scopeName + " · "
        guard group.title.hasPrefix(prefix), group.title.count > prefix.count else { return group.title }
        return String(group.title.dropFirst(prefix.count))
    }
}

/// 直播页文案与频道徽标：和 Windows 版同一套标题规范化 / 技术码隐藏规则。
private enum LiveText {
    private static let badgeColors: [Color] = [
        Color(hex: 0x2D7BE4), Color(hex: 0xF26B38), Color(hex: 0xD43C4C), Color(hex: 0xA653D6),
        Color(hex: 0x1FA096), Color(hex: 0xCC8223), Color(hex: 0x5174E8), Color(hex: 0x1297A5),
    ]

    static func displayTitle(_ title: String?) -> String {
        let value = title ?? ""
        guard value.unicodeScalars.contains(where: { $0.value >= 0x3400 && $0.value <= 0x9FFF }) else {
            return value
        }
        return value.replacingOccurrences(of: ":", with: "：")
    }

    static func isUsefulChannelLogo(_ path: String?) -> Bool {
        path?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false
    }

    static func badgeLabel(_ title: String?) -> String {
        let value = (title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let prefix = value.prefix { $0.isASCII && $0.isLetter }
        if !prefix.isEmpty {
            let number = value.dropFirst(prefix.count).drop(while: { $0.isWhitespace || $0 == "-" })
                .prefix { $0.isNumber || $0 == "+" }
            if !number.isEmpty { return (String(prefix.prefix(1)) + number.prefix(3)).uppercased() }
            return prefix.prefix(4).uppercased()
        }
        let cjk = String(value.prefix { ch in
            guard let scalar = ch.unicodeScalars.first else { return false }
            return scalar.value >= 0x3400 && scalar.value <= 0x9FFF
        }.prefix(2))
        if !cjk.isEmpty { return cjk }
        return String(value.prefix(2)).uppercased()
    }

    static func badgeColor(for title: String) -> Color {
        var hash = 0
        for scalar in title.unicodeScalars {
            hash = (hash &* 31 &+ Int(scalar.value)) & 0x7fffffff
        }
        return badgeColors[hash % badgeColors.count]
    }

    static func liveBadge(_ channel: MediaItem) -> String {
        if let resolution = readableResolution(channel.resolution) {
            return "正在直播 · \(resolution)"
        }
        return "正在直播"
    }
}

/// 弱化的次要操作（刷新 / 加载更多）：低对比文字 + 发丝描边，不抢主按钮。
private struct LiveGhostButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.system(size: Tokens.control))
            .foregroundStyle(configuration.isPressed ? Theme.text : Theme.muted)
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(Theme.surface.opacity(configuration.isPressed ? 0.75 : 0.45),
                        in: RoundedRectangle(cornerRadius: Theme.radiusControl))
            .overlay(
                RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(Theme.hairline, lineWidth: 1)
            )
            .contentShape(RoundedRectangle(cornerRadius: Theme.radiusControl))
    }
}

/// 交互控件统一的 1.5px 主题色焦点环，只在键盘焦点到达时显示。
private struct LiveFocusRing: ViewModifier {
    let focused: Bool
    var cornerRadius: CGFloat = Theme.radiusControl

    func body(content: Content) -> some View {
        content.overlay {
            RoundedRectangle(cornerRadius: cornerRadius)
                .strokeBorder(Theme.accent, lineWidth: 1.5)
                .opacity(focused ? 1 : 0)
                .allowsHitTesting(false)
        }
    }
}

private extension View {
    func liveFocusRing(_ focused: Bool,
                       cornerRadius: CGFloat = Theme.radiusControl) -> some View {
        modifier(LiveFocusRing(focused: focused, cornerRadius: cornerRadius))
    }
}

private struct LiveTab: View {
    let title: String
    let selected: Bool
    let action: () -> Void

    @FocusState private var focused: Bool

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: Tokens.control, weight: selected ? .semibold : .regular))
                .foregroundStyle(selected ? Theme.accentInk : Theme.muted)
                .lineLimit(1)
                .frame(maxWidth: 200)
                .padding(.horizontal, 11)
                .frame(height: 30)
                .background(selected ? Theme.accentSoft : .clear,
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .focused($focused)
        .liveFocusRing(focused)
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

/// 一次性频道预取结果：频道图与当前节目副标题。
private struct LiveChannelMeta: @unchecked Sendable {
    let id: String
    let logo: NSImage?
    let subtitle: String?
}

private struct LiveChannels: View {
    @EnvironmentObject private var state: AppState
    let library: MediaLibrary
    let refreshSerial: Int
    @Binding var search: String

    @State private var channels: [MediaItem] = []
    @State private var selectedChannelId: String?
    @State private var page = 1
    @State private var hasMore = false
    @State private var loading = true
    @State private var channelError: String?
    @State private var playError: String?
    @State private var playTask: Task<Void, Never>?
    @State private var refreshChannelId: String?
    @State private var scheduleRevision = 0
    @State private var subtitleCache: [String: String] = [:]
    @State private var logoCache: [String: NSImage] = [:]
    @State private var prefetchGeneration = 0
    @FocusState private var focusedChannelId: String?
    @FocusState private var loadMoreFocused: Bool

    private var visibleChannels: [MediaItem] {
        let query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return channels }
        return channels.filter { channel in
            channel.title.localizedCaseInsensitiveContains(query)
                || LiveText.displayTitle(channel.title).localizedCaseInsensitiveContains(query)
                || (subtitleCache[channel.id]?.localizedCaseInsensitiveContains(query) ?? false)
        }
    }

    var body: some View {
        let visible = visibleChannels
        let channel = visible.first { $0.id == selectedChannelId } ?? visible.first
        VStack(alignment: .leading, spacing: 8) {
            if let channelError { Text(channelError).foregroundStyle(Theme.danger) }
            if let playError { Text(playError).foregroundStyle(Theme.danger) }
            GeometryReader { geo in
                HStack(spacing: 14) {
                    channelColumn(visible, selected: channel?.id)
                        .frame(width: min(300, max(220, geo.size.width * 0.3)))
                        .background(panel)
                    Group {
                        if let channel {
                            LiveNowPanel(channel: channel,
                                         refresh: channel.id == refreshChannelId,
                                         onCurrentProgramme: { title in
                                             subtitleCache[channel.id] = title ?? ""
                                         },
                                         onWatch: play)
                                .id("\(channel.id)|\(scheduleRevision)|\(channel.id == refreshChannelId ? 1 : 0)")
                        } else if loading && channels.isEmpty {
                            ProgressView("正在读取频道…")
                                .controlSize(.small)
                                .frame(maxWidth: .infinity, maxHeight: .infinity)
                        } else {
                            Text("请选择频道")
                                .font(.system(size: Tokens.control))
                                .foregroundStyle(Theme.faint)
                                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .center)
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    .background(Theme.surface)
                    .clipShape(RoundedRectangle(cornerRadius: Theme.radiusCard))
                    .overlay(
                        RoundedRectangle(cornerRadius: Theme.radiusCard)
                            .stroke(Theme.hairline, lineWidth: 1)
                    )
                }
            }
        }
        .font(.system(size: Tokens.control))
        .task(id: [state.homeRefreshSerial, refreshSerial]) { await loadChannels(reset: true) }
        .task(id: loading && hasMore) {
            if loading && hasMore { await loadChannels(reset: false) }
        }
        .onChange(of: search) { _ in
            let visible = visibleChannels
            if let selected = selectedChannelId, visible.contains(where: { $0.id == selected }) {
                return
            }
            selectedChannelId = visible.first?.id
        }
        .onChange(of: channel?.id) { _ in cancelPlaybackRequest() }
        .onDisappear { cancelPlaybackRequest() }
    }

    private var panel: some View {
        RoundedRectangle(cornerRadius: Theme.radiusCard)
            .fill(Theme.surface)
            .overlay(RoundedRectangle(cornerRadius: Theme.radiusCard).stroke(Theme.hairline))
    }

    private func channelColumn(_ visible: [MediaItem], selected: String?) -> some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    if loading && channels.isEmpty {
                        ProgressView("正在读取频道…")
                            .controlSize(.small)
                            .padding(8)
                    } else if visible.isEmpty && channelError == nil {
                        Text(channels.isEmpty ? "这个分组还没有频道" : "没有匹配的频道")
                            .foregroundStyle(Theme.faint)
                            .padding(8)
                    }
                    ForEach(visible) { channel in
                        channelRow(channel, selected: channel.id == selected)
                            .id(channel.id)
                    }
                    if hasMore {
                        Button {
                            if !loading { loading = true }
                        } label: {
                            HStack(spacing: 6) {
                                Text(loading ? "正在加载…" : "加载更多")
                            }
                        }
                        .buttonStyle(LiveGhostButtonStyle())
                        .focused($loadMoreFocused)
                        .liveFocusRing(loadMoreFocused)
                        .padding(.top, 4)
                    }
                }
                .padding(.horizontal, 8)
                .padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .onChange(of: search) { _ in
                let visible = visibleChannels
                if let first = visible.first { proxy.scrollTo(first.id, anchor: .top) }
            }
        }
    }

    private func channelRow(_ channel: MediaItem, selected: Bool) -> some View {
        let focused = focusedChannelId == channel.id
        let subtitle = subtitleCache[channel.id] ?? ""
        return Button {
            selectedChannelId = channel.id
        } label: {
            ZStack(alignment: .leading) {
                HStack(spacing: 10) {
                    channelLogo(channel)
                    VStack(alignment: .leading, spacing: 3) {
                        Text(LiveText.displayTitle(channel.title))
                            .font(.system(size: Tokens.control, weight: selected ? .semibold : .regular))
                            .foregroundStyle(selected ? Theme.text : Theme.muted)
                            .lineLimit(1)
                            .truncationMode(.tail)
                        if !subtitle.isEmpty {
                            Text(subtitle)
                                .font(.system(size: Tokens.caption))
                                .foregroundStyle(Theme.muted)
                                .lineLimit(1)
                                .truncationMode(.tail)
                        }
                    }
                    Spacer(minLength: 0)
                    if selected {
                        Circle()
                            .fill(Theme.success)
                            .frame(width: 6, height: 6)
                    }
                }
                .padding(.leading, selected ? 9 : 7)
                .padding(.trailing, 8)
                .padding(.vertical, 7)
                .frame(maxWidth: .infinity, minHeight: 40, alignment: .leading)
                .background(selected ? Theme.surfaceHover : .clear,
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                if selected {
                    Capsule()
                        .fill(Theme.accent)
                        .frame(width: 3, height: 22)
                        .padding(.leading, 3)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .focused($focusedChannelId, equals: channel.id)
        .liveFocusRing(focused)
        .help(LiveText.displayTitle(channel.title))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }

    private func channelLogo(_ channel: MediaItem) -> some View {
        Group {
            if let image = logoCache[channel.id] {
                Image(nsImage: image)
                    .resizable()
                    .scaledToFill()
            } else {
                Text(LiveText.badgeLabel(channel.title))
                    .font(.system(size: Tokens.micro, weight: .semibold))
                    .foregroundStyle(Color.white.opacity(0.9))
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .background(LiveText.badgeColor(for: channel.title))
            }
        }
        .frame(width: 34, height: 34)
        .clipShape(RoundedRectangle(cornerRadius: Theme.radiusBadge))
    }

    @MainActor
    private func loadChannels(reset: Bool) async {
        if reset {
            cancelPlaybackRequest()
            prefetchGeneration &+= 1
            channels = []
            hasMore = false
            loading = true
        }
        channelError = nil
        guard let core = state.core else {
            channelError = "未连接"
            loading = false
            return
        }
        let targetPage = reset ? 1 : page + 1
        do {
            let result = try await core.items(library.id, page: targetPage, pageSize: 200)
            guard !Task.isCancelled else { return }
            if reset {
                channels = result.items
                let visible = visibleChannels
                if !visible.contains(where: { $0.id == selectedChannelId }) {
                    selectedChannelId = visible.first?.id
                }
                refreshChannelId = selectedChannelId
                scheduleRevision &+= 1
            } else {
                var seen = Set(channels.map(\.id))
                for item in result.items where seen.insert(item.id).inserted { channels.append(item) }
            }
            page = targetPage
            hasMore = result.more
            loading = false
            if reset {
                let generation = prefetchGeneration
                await prefetchChannelMeta(Array(channels.prefix(18)), generation: generation)
            }
        } catch {
            guard !Task.isCancelled else { return }
            channelError = (reset ? "读取频道失败：" : "加载更多频道失败：") + error.localizedDescription
            loading = false
        }
    }

    /// 有限并发预取频道图与当前节目副标题（前 18 行）。刷新 / 换分组时整批作废，
    /// 结果只在代际仍一致时落缓存，避免旧请求串到新频道列表。
    @MainActor
    private func prefetchChannelMeta(_ targets: [MediaItem], generation: Int) async {
        guard let core = state.core else { return }
        let selected = selectedChannelId
        var index = 0
        while index < targets.count {
            guard !Task.isCancelled, generation == prefetchGeneration else { return }
            let end = min(index + 3, targets.count)
            let chunk = Array(targets[index..<end])
            await withTaskGroup(of: LiveChannelMeta.self) { group in
                for item in chunk {
                    let needLogo = logoCache[item.id] == nil && LiveText.isUsefulChannelLogo(item.posterPath)
                    let needSubtitle = item.id != selected && subtitleCache[item.id] == nil
                    if !needLogo && !needSubtitle { continue }
                    let path = item.posterPath
                    let id = item.id
                    group.addTask {
                        var logo: NSImage?
                        if needLogo {
                            logo = await PosterStore.shared.image(path: path, core: core, width: 96)
                        }
                        var subtitle: String?
                        if needSubtitle, let rows = try? await core.liveProgrammes(id, refresh: false) {
                            let sorted = rows.sorted { $0.startMs < $1.startMs }
                            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
                            if let current = LiveSchedule.currentProgramme(sorted, nowMs: nowMs) {
                                subtitle = LiveText.displayTitle(current.title)
                            } else {
                                subtitle = ""
                            }
                        }
                        return LiveChannelMeta(id: id, logo: logo, subtitle: subtitle)
                    }
                }
                for await meta in group {
                    guard !Task.isCancelled, generation == prefetchGeneration else {
                        group.cancelAll()
                        return
                    }
                    if let logo = meta.logo { logoCache[meta.id] = logo }
                    if let subtitle = meta.subtitle { subtitleCache[meta.id] = subtitle }
                }
            }
            index = end
        }
    }

    private func cancelPlaybackRequest() {
        playTask?.cancel()
        playTask = nil
        playError = nil
    }

    private func play(itemId: String, title: String) {
        cancelPlaybackRequest()
        guard let core = state.core else {
            playError = "未连接"
            return
        }
        playTask = Task {
            do {
                let source = try await core.playSource(itemId)
                guard !Task.isCancelled, state.scope == library.sourceId else { return }
                PlayerLauncher.shared.playLive(title: title, url: source.url,
                                               headers: source.headers, proxy: source.proxy ?? "")
            } catch {
                guard !Task.isCancelled else { return }
                playError = "播放失败：\(error.localizedDescription)"
            }
        }
    }
}

/// 节目单已按开始时间升序排列。只有缺少结束时间时才用直播标记补充判断。
enum LiveSchedule {
    static func currentProgramme(_ rows: [LiveProgramme], nowMs: Int64) -> LiveProgramme? {
        let timed = rows.last { row in
            guard row.startMs <= nowMs, let end = row.endMs else { return false }
            return nowMs < end
        }
        if let timed { return timed }
        return rows.first { $0.isLive && $0.startMs <= nowMs && $0.endMs == nil }
    }

    static func catchups(_ rows: [LiveProgramme], channelId: String, nowMs: Int64)
        -> [(programme: LiveProgramme, itemId: String)] {
        rows.reversed().compactMap { row in
            guard row.canCatchup, !row.isLive, let end = row.endMs, row.startMs < end, end <= nowMs,
                  let itemId = row.playItemId, itemId != channelId,
                  !itemId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
            return (row, itemId)
        }
    }
}

private struct LiveNowPanel: View {
    @EnvironmentObject private var state: AppState
    let channel: MediaItem
    let refresh: Bool
    let onCurrentProgramme: (String?) -> Void
    let onWatch: (String, String) -> Void

    @State private var programmes: [LiveProgramme] = []
    @State private var loading = true
    @State private var showAllUpcoming = false

    private static let timeFormatter: DateFormatter = {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "zh_CN")
        formatter.dateFormat = "HH:mm"
        return formatter
    }()

    var body: some View {
        TimelineView(.periodic(from: .now, by: 30)) { context in
            let nowMs = Int64(context.date.timeIntervalSince1970 * 1000)
            let current = LiveSchedule.currentProgramme(programmes, nowMs: nowMs)
            let upcoming = programmes.filter { $0.startMs > nowMs && $0.id != current?.id }
            let catchups = LiveSchedule.catchups(programmes, channelId: channel.id, nowMs: nowMs)
            ScrollView {
                VStack(alignment: .leading, spacing: 0) {
                    hero(current: current, nowMs: nowMs)
                    if !upcoming.isEmpty {
                        upcomingSection(upcoming)
                    }
                    if !catchups.isEmpty {
                        catchupSection(catchups)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
        .task(id: refresh) { await load() }
    }

    @MainActor
    private func load() async {
        loading = true
        programmes = []
        showAllUpcoming = false
        guard let core = state.core else {
            loading = false
            onCurrentProgramme(nil)
            return
        }
        do {
            let rows = try await core.liveProgrammes(channel.id, refresh: refresh)
            guard !Task.isCancelled else { return }
            let sorted = rows.sorted { $0.startMs < $1.startMs }
            programmes = sorted
            let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
            if let current = LiveSchedule.currentProgramme(sorted, nowMs: nowMs) {
                onCurrentProgramme(LiveText.displayTitle(current.title))
            } else {
                onCurrentProgramme(nil)
            }
        } catch {
            guard !Task.isCancelled else { return }
            programmes = []
            onCurrentProgramme(nil)
        }
        loading = false
    }

    private func heroPath(for current: LiveProgramme?) -> String? {
        if let poster = current?.posterPath, !poster.isEmpty { return poster }
        return LiveText.isUsefulChannelLogo(channel.posterPath) ? channel.posterPath : nil
    }

    private func hero(current: LiveProgramme?, nowMs: Int64) -> some View {
        let title = current.map { LiveText.displayTitle($0.title) }
            ?? LiveText.displayTitle(channel.title)
        let subtitle: String
        if let current {
            subtitle = LiveText.displayTitle(channel.title) + " · " + Self.timeRange(current)
        } else {
            subtitle = loading ? "正在读取节目单…" : "当前暂无节目"
        }
        let heroPath = heroPath(for: current)
        return ZStack(alignment: .bottomLeading) {
            LiveHeroBackground(path: heroPath)
                .id(heroPath ?? "")
            VStack(alignment: .leading, spacing: 0) {
                HStack(alignment: .center, spacing: 10) {
                    HStack(spacing: 6) {
                        Circle()
                            .fill(Theme.success)
                            .frame(width: 7, height: 7)
                        Text(LiveText.liveBadge(channel))
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.onImageText)
                    }
                    .padding(.horizontal, 10)
                    .padding(.vertical, 5)
                    .background(Theme.onImagePillBg, in: Capsule())
                    Spacer(minLength: 8)
                    Button {
                        onWatch(channel.id, channel.title)
                    } label: {
                        Label("立即观看", systemImage: "play.fill")
                    }
                    .buttonStyle(PrimaryButtonStyle())
                    .controlSize(.small)
                    .fixedSize()
                }
                Spacer(minLength: 8)
                Text(title)
                    .font(.system(size: Tokens.display, weight: .semibold))
                    .foregroundStyle(Theme.onImageText)
                    .lineLimit(1)
                    .truncationMode(.tail)
                Text(subtitle)
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.onImageSecondary)
                    .lineLimit(1)
                    .padding(.top, 4)
                if let current, let end = current.endMs, end > current.startMs {
                    let elapsed = max(0, (nowMs - current.startMs) / 60000)
                    let remaining = max(1, Int(ceil(Double(end - nowMs) / 60000)))
                    ProgressBar(value: Self.progress(current, nowMs: nowMs),
                                height: 3,
                                tint: Theme.accent,
                                track: Color.black.opacity(0.35))
                        .padding(.top, 12)
                        .padding(.bottom, 6)
                    HStack(spacing: 8) {
                        Text("已播 \(elapsed) 分钟")
                            .font(.system(size: Tokens.caption))
                            .monospacedDigit()
                            .foregroundStyle(Theme.onImageSecondary)
                        Spacer(minLength: 0)
                        Text("剩余 \(remaining) 分钟")
                            .font(.system(size: Tokens.caption))
                            .monospacedDigit()
                            .foregroundStyle(Theme.accent)
                    }
                }
            }
            .padding(18)
        }
        .frame(height: 210)
        .clipped()
    }

    private func upcomingSection(_ upcoming: [LiveProgramme]) -> some View {
        let rows = showAllUpcoming ? upcoming : Array(upcoming.prefix(6))
        return VStack(alignment: .leading, spacing: 2) {
            HStack {
                Text("接下来")
                    .font(.system(size: Tokens.caption, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                Spacer(minLength: 8)
                if upcoming.count > 6 {
                    Button {
                        showAllUpcoming.toggle()
                    } label: {
                        Text(showAllUpcoming ? "收起节目单" : "完整节目单 ›")
                    }
                    .buttonStyle(LiveGhostButtonStyle())
                }
            }
            .padding(.bottom, 2)
            ForEach(rows) { row in
                HStack(alignment: .center, spacing: 12) {
                    Text(Self.startTime(row))
                        .font(.system(size: Tokens.caption))
                        .monospacedDigit()
                        .foregroundStyle(Theme.muted)
                        .frame(width: 52, alignment: .leading)
                    Text(LiveText.displayTitle(row.title))
                        .font(.system(size: Tokens.control))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .help(LiveText.displayTitle(row.title))
                    Spacer(minLength: 8)
                    Text(Self.durationText(row))
                        .font(.system(size: Tokens.caption))
                        .monospacedDigit()
                        .foregroundStyle(Theme.muted)
                }
                .padding(.vertical, 10)
                .overlay(alignment: .bottom) {
                    Rectangle()
                        .fill(Theme.hairline)
                        .frame(height: 1)
                }
            }
        }
        .padding(.horizontal, 18)
        .padding(.top, 14)
        .padding(.bottom, 10)
    }

    private func catchupSection(_ rows: [(programme: LiveProgramme, itemId: String)]) -> some View {
        LazyVStack(alignment: .leading, spacing: 2) {
            Text("节目回看")
                .font(.system(size: Tokens.caption, weight: .semibold))
                .foregroundStyle(Theme.muted)
            ForEach(rows, id: \.programme.id) { entry in
                let row = entry.programme
                Button {
                    onWatch(entry.itemId, row.title)
                } label: {
                    HStack(spacing: 12) {
                        Text(Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                             format: .dateTime.month().day().hour().minute())
                            .font(.system(size: Tokens.caption))
                            .monospacedDigit()
                            .foregroundStyle(Theme.muted)
                        Text(LiveText.displayTitle(row.title))
                            .font(.system(size: Tokens.control))
                            .foregroundStyle(Theme.text)
                            .lineLimit(1)
                        Spacer(minLength: 8)
                        Label("回看", systemImage: "play.fill")
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.accent)
                    }
                    .padding(.vertical, 10)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help(LiveText.displayTitle(row.title))
            }
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 14)
    }

    private static func startTime(_ row: LiveProgramme) -> String {
        timeFormatter.string(from: Date(timeIntervalSince1970: Double(row.startMs) / 1000))
    }

    private static func timeRange(_ row: LiveProgramme) -> String {
        let start = startTime(row)
        guard let endMs = row.endMs else { return start }
        let end = timeFormatter.string(from: Date(timeIntervalSince1970: Double(endMs) / 1000))
        return "\(start) – \(end)"
    }

    private static func durationText(_ row: LiveProgramme) -> String {
        guard let endMs = row.endMs, endMs > row.startMs else { return "" }
        let minutes = max(1, Int((Double(endMs - row.startMs) / 60000).rounded()))
        return "\(minutes) 分钟"
    }

    private static func progress(_ row: LiveProgramme, nowMs: Int64) -> Double {
        guard let end = row.endMs, end > row.startMs else { return 0 }
        let total = Double(end - row.startMs)
        let elapsed = Double(max(row.startMs, min(nowMs, end)) - row.startMs)
        return min(1, max(0, elapsed / total))
    }
}

/// Hero 背景：当前节目 / 频道 `posterPath` + 暗色渐变；无图回退主题底。
private struct LiveHeroBackground: View {
    @EnvironmentObject private var state: AppState
    let path: String?
    @State private var image: NSImage?

    var body: some View {
        ZStack {
            Theme.surfaceHover
            if let image {
                Image(nsImage: image)
                    .resizable()
                    .scaledToFill()
            }
            LinearGradient(
                stops: [
                    .init(color: Color(hex: 0x0B0B0D, alpha: 0.86), location: 0),
                    .init(color: Color(hex: 0x0B0B0D, alpha: 0.58), location: 0.55),
                    .init(color: Color(hex: 0x0B0B0D, alpha: 0.14), location: 1),
                ],
                startPoint: .bottom,
                endPoint: .top
            )
        }
        .task(id: path) {
            image = nil
            guard let path, !path.isEmpty, let core = state.core else { return }
            let loaded = await PosterStore.shared.image(path: path, core: core, width: 1280)
            guard !Task.isCancelled else { return }
            image = loaded
        }
    }
}
