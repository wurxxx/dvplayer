import AppKit
import Combine
import SwiftUI
import DvCore

/// v3 外壳（docs/UI-DESIGN.md §6）：默认收起的导航 + 顶栏（源胶囊 / 全局搜索）。
///
/// 布局：内容（首页聚焦横幅、详情页大图）铺满整个窗口一直延伸到最左边；
/// 导航收起时左上角只剩一颗玻璃胶囊（窗口按钮 + ☰），悬停 400ms 预览展开、
/// ⌘B / ☰ 常驻展开——展开是**推挤**：正文左缘被 224px 面板推开（navSpring）。
/// 导航栏「透出 Hero」靠首页写进 `AppState.railArtwork` 的同源镜像层 +
/// 窗口内模糊（`VisualEffectBackdrop`），颜色跟着画面走。
struct ShellView: View {
    @EnvironmentObject private var state: AppState

    var body: some View {
        ZStack(alignment: .leading) {
            ZStack(alignment: .bottom) {
                Theme.bg
                // v3 整页氛围底：Hero 提取的主色从上往下渐隐，切帧时缓慢过渡。
                AmbientTint.pageGradient(state.heroTint)
                    .animation(.easeInOut(duration: 0.6), value: state.heroTint)
                    .allowsHitTesting(false)
                VStack(spacing: 0) {
                    // 顶栏是浮层：正文先让出它的高度（详情页没有顶栏，满高）。
                    // 首页例外：hero 要一直铺到窗口顶（参考图的沉浸感），
                    // 顶栏不垫 scrim（Owner 2026-12-11：Hero 顶部要清晰），
                    // 控件可读性靠各自的玻璃底。
                    if topBarVisible && state.page != .home {
                        Spacer(minLength: Theme.topBarHeight)
                            .frame(height: Theme.topBarHeight)
                    }
                    content
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Theme.bg)

            RailView()

            if topBarVisible {
                // 外层撑满整窗、只负责贴顶；内层定高 52 收命中。
                // 直接 `frame(maxWidth:.infinity, alignment:.topLeading)` 不给纵向，
                // 会被 ZStack(.leading) 垂直居中——顶栏浮到窗口中间。
                VStack {
                    TopBar()
                    Spacer(minLength: 0)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            }
        }
        .background(Theme.bg)
        .ignoresSafeArea(.container, edges: .top)
        // 导航展开 / 收起时，正文左缘、顶栏都走同一条 spring 推挤（§6.10）。
        .animation(Theme.navSpring, value: state.railOpen)
        // 确认卡片盖住整窗（含侧栏），和 Windows 的模态确认框一致。
        .overlay {
            if let request = state.confirm {
                ConfirmDialogView(request: request,
                                  onCancel: { state.confirm = nil },
                                  onConfirm: {
                                      state.confirm = nil
                                      request.action()
                                  })
            }
        }
        // 统一「添加」弹框：只渲染当前入口允许的分组（服务器页不含「直播」）。
        .overlay {
            if state.addPickerOpen {
                AddSourcePicker(groups: state.addPickerGroups,
                                onPick: { state.requestAdd(kind: $0) },
                                onCancel: { state.addPickerOpen = false })
            }
        }
        .animation(.easeOut(duration: 0.16), value: state.addPickerOpen)
        // 截图巡检：`DVPLAYER_ADD_PICKER=1` 启动就打开添加弹框。
        .task {
            if ProcessInfo.processInfo.environment["DVPLAYER_ADD_PICKER"] == "1" {
                state.openAddPicker()
            }
        }
        // 启动检测到新版本：盖在整窗上的更新卡片，可直接更新或自己去下载。
        .overlay {
            if let update = state.updatePrompt {
                UpdatePromptView(update: update,
                                 onDismiss: { state.updatePrompt = nil })
            }
        }
        .animation(.easeOut(duration: 0.16), value: state.updatePrompt?.version)
        .overlay(alignment: .bottom) {
            if let toast = state.toast {
                Text(toast)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.text)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Theme.surfaceHover, in: Capsule())
                    .overlay(Capsule().stroke(Theme.line, lineWidth: 1))
                    .padding(.bottom, 26)
                    .transition(.opacity)
            }
        }
        .animation(.easeOut(duration: 0.18), value: state.toast)
        .animation(.easeOut(duration: 0.16), value: state.confirm?.id)
    }

    /// 详情页自带全套浮层控制（返回 / 片名），不再压一条全局顶栏。
    /// 首页本地详情（`homeDetailId`）与每日推荐资料页（`dailyDetailItem`）
    /// 叠在页面内部，外壳不知情时顶栏该藏没藏：首页还会被源胶囊
    /// （与返回钮同一条 leading）盖住返回钮。
    /// 2026-12-11 Owner 定稿：胶囊不挪位（窗口圆点留在左上才是 macOS
    /// 的样子），详情返回钮让到胶囊右边同一行（`contentLeadingTop`），
    /// 正文 / 标题保持满幅 40。
    private var topBarVisible: Bool {
        !state.detailOpen
    }

    @ViewBuilder
    private var content: some View {
        // 详情页盖在页面上，而不是替换它：以前 `if detail { … } else { pageContent }`
        // 会让底下的搜索 / 记录 / 库首页整页销毁，返回时再全量重拉一次。
        ZStack {
            pageContent
                .allowsHitTesting(state.detailItemId == nil)

            if let detail = state.detailItemId {
                // 详情页里切源会换 itemId：`.id` 让它整页重建，
                // 免得上一部的选集 / 演职人员残留在新片下面。
                DetailPage(itemId: detail, onBack: { state.detailItemId = nil })
                    .id(detail)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                    .transition(.opacity)
            }
        }
    }

    @ViewBuilder
    private var pageContent: some View {
        switch state.page {
        case .home:
            LibrariesPage()
        case .sources:
            SourcesPage()
        case .daily:
            DailyPage()
        case .records:
            RecordsPage()
        case .search:
            SearchPage()
        case .iptv:
            IptvPage()
        case .settings:
            SettingsPage()
        }
    }
}

// MARK: - 导航栏（v3.1：☰ 胶囊 ⇄ 224px 推挤面板，纯点击开合）

/// v3.1 导航外壳（docs/UI-DESIGN.md §8）：收起 = 左上角一颗玻璃胶囊
/// （窗口按钮 + ☰），正文全幅；点 ☰ / ⌘B 展开（记忆），展开态点面板头部
/// 的 ☰ / ⌘B 收回。**悬停不做预览展开**——面板能被悬停自动收回时，用户
/// 找不到（也点不到）收回入口。展开是**推挤**不是浮出：面板占 224px，
/// 正文左缘跟着 Theme.navSpring 被推开。
private struct RailView: View {
    @EnvironmentObject private var state: AppState

    private var open: Bool { state.railOpen }

    var body: some View {
        ZStack(alignment: .topLeading) {
            panel
                // 收起 = 整块面板滑进左缘裁剪窗口外（不是裁剩一条）。
                .offset(x: open ? 0 : -Theme.railExpandedWidth)
                // `clipped` 只裁绘制不改命中：滑出去了，224×全高那块还会
                // 截走正文左缘（返回按钮、最左分类 tab）的真实点击。
                .allowsHitTesting(open)
                .animation(Theme.navSpring, value: open)
            // 展开时胶囊淡掉：面板头部自带窗口按钮，别出现两套红绿灯。
            pill
                .opacity(open ? 0 : 1)
                .animation(.easeInOut(duration: 0.18), value: open)
        }
        .frame(width: Theme.railExpandedWidth)
        .frame(maxHeight: .infinity, alignment: .top)
        .clipped()
        .background(
            // 全局开合快捷键（v3.1）：⌘B 为主、⌘. 保留。挂在裁剪层外的
            // 辅助按钮上——⌘. 原来挂胶囊，展开态胶囊淡到 0 还能不能抢键
            // 看响应链细节，这里永远在窗口响应链里。
            HStack(spacing: 0) {
                Button("") { state.railOpen.toggle() }
                    .keyboardShortcut("b", modifiers: .command)
                Button("") { state.railOpen.toggle() }
                    .keyboardShortcut(".", modifiers: .command)
            }
            .frame(width: 0, height: 0)
            .opacity(0)
            .accessibilityHidden(true)
        )
    }

    /// 展开面板：固定 224 宽，外层窗口级裁剪把它横向推入 / 抽出。
    private var panel: some View {
        VStack(alignment: .leading, spacing: 0) {
            // 头部：没有标题栏，三个窗口按钮自己画（系统红绿灯在这种窗型下
            // 会淡掉）；右侧 ☰ = 展开态的鼠标收回入口（v3.1 纯点击开合）。
            HStack(spacing: 8) {
                WindowControls()
                Spacer(minLength: 8)
                Button {
                    state.railOpen = false
                } label: {
                    Image(systemName: "line.3.horizontal")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 30, height: 30)
                        .contentShape(RoundedRectangle(cornerRadius: Theme.radiusControl))
                }
                .buttonStyle(.plain)
                .help("收起导航栏（⌘B）")
            }
            .padding(.leading, 18)
            .padding(.trailing, 12)
            // 头部行 30 高：11 + 15 = 26 = 顶栏中线，红绿灯与源胶囊同线。
            .padding(.top, 11)

            nav
                .padding(.horizontal, 10)
                .padding(.top, 18)

            if !state.connections.isEmpty {
                Text("服务器")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .padding(.leading, 22)
                    .padding(.top, 18)
                    .padding(.bottom, 6)

                serverNav
                    .padding(.horizontal, 10)
            }

            Spacer(minLength: 12)

            status
                .padding(.horizontal, 20)
                .padding(.bottom, 14)
        }
        .frame(width: Theme.railExpandedWidth)
        .frame(maxHeight: .infinity)
        .background {
            // 玻璃三层：同源镜像副本（首页 Hero 图）→ 窗口内模糊 → tint。
            // 系统关透明效果时 NSVisualEffectView 自己不糊，tint 也换成实色侧栏。
            // 必须 clip 到面板宽：镜像副本比面板宽（+120 给模糊采样留余量），而
            // background 闭包默认不裁剪，溢出段会把**没模糊的原图**直接盖在
            // 正文上——区块标题左半被压暗，看着像一层的半透明双影。
            ZStack {
                if let art = state.railArtwork {
                    PosterImage(path: art, title: "")
                        .frame(width: Theme.railExpandedWidth + 120)
                        .offset(x: -40)
                        .transition(.opacity)
                }
                VisualEffectBackdrop()
                if reduceTransparency {
                    Theme.sidebar
                } else {
                    Theme.glass
                }
            }
            .frame(width: Theme.railExpandedWidth)
            .clipped()
            // 纯装饰：镜像副本比面板宽 120px（给模糊采样留余量），clipped 只裁
            // 绘制不改命中，溢出段会压住正文左缘（详情页返回按钮）的点击。
            .allowsHitTesting(false)
        }
        .overlay(alignment: .trailing) {
            Rectangle()
                .fill(Theme.glassStroke)
                .frame(width: 1)
        }
        .animation(.easeInOut(duration: 0.6), value: state.railArtwork)
    }

    /// 收起态左上角：一颗玻璃胶囊 = 三个窗口按钮 + ☰。收起不是留一条
    /// 突兀的细边，而是收成一簇完整的按钮；点 ☰ = 常驻展开。
    /// 胶囊不挪位：详情打开时返回钮让到它右边同一行（见 DetailPage）。
    private var pill: some View {
        HStack(spacing: 10) {
            WindowControls()

            Button {
                state.railOpen.toggle()
            } label: {
                Image(systemName: "line.3.horizontal")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 30, height: 30)
                    .background(Theme.glassPanel,
                                in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                        .stroke(Theme.hairline, lineWidth: 1))
                    .contentShape(RoundedRectangle(cornerRadius: Theme.radiusControl))
            }
            .buttonStyle(.plain)
            .help("展开导航栏（⌘B）")
            // 收起态唯一的更新提示：胶囊右上角一颗红点。展开后由左下角的
            // 「可更新 vX」和「设置」项的小红点承接，这里随胶囊一起淡掉。
            // 位置压在圆角边框上（别飘到胶囊外面去，看着像另一个控件）。
            .overlay(alignment: .topTrailing) {
                if state.availableUpdate != nil {
                    Circle()
                        .fill(Theme.danger)
                        .frame(width: 7, height: 7)
                        .offset(x: -1, y: 1)
                        .allowsHitTesting(false)
                }
            }
        }
        .padding(.horizontal, 13)
        .frame(height: 36)
        .background {
            ZStack {
                VisualEffectBackdrop()
                if reduceTransparency {
                    Theme.sidebar
                } else {
                    Theme.glass
                }
            }
        }
        .clipShape(Capsule())
        .padding(.leading, 14)
        // 中心 y = 8 + 36/2 = 26 = 顶栏 52 的中线，和源胶囊 / 搜索框同线；
        // 详情返回钮也让到胶囊右边同一行、压这条中线（top=9）。
        .padding(.top, 8)
        // 展开后胶囊的活干完了：别让一颗隐形的按钮挡在面板头部前面。
        .allowsHitTesting(!open)
    }

    private var reduceTransparency: Bool {
        NSWorkspace.shared.accessibilityDisplayShouldReduceTransparency
    }

    /// 导航项（面板恒为 224 展开样式）。
    private var nav: some View {
        VStack(spacing: 2) {
            railItem(icon: "house", title: "首页",
                     selected: state.page == .home) { state.page = .home }
            railItem(icon: "sparkles", title: "每日推荐",
                     selected: state.page == .daily) { state.page = .daily }
            railItem(icon: "clock.arrow.circlepath", title: "记录",
                     selected: state.page == .records) { state.page = .records }
            railItem(icon: "magnifyingglass", title: "搜索",
                     selected: state.page == .search) { state.page = .search }
            railItem(icon: "dot.radiowaves.left.and.right", title: "直播",
                     selected: state.page == .iptv) { state.page = .iptv }
            railItem(icon: "server.rack", title: "服务器",
                     selected: state.page == .sources) { state.page = .sources }
            railItem(icon: "gearshape", title: "设置",
                     selected: state.page == .settings,
                     badge: state.availableUpdate != nil) { state.page = .settings }
        }
    }

    @ViewBuilder
    private func railItem(icon: String, title: String, selected: Bool,
                          badge: Bool = false, action: @escaping () -> Void) -> some View {
        SidebarItem(icon: icon, title: title, selected: selected,
                    badge: badge, action: action)
    }

    /// 展开面板里的服务器列表：和顶栏源胶囊共用 `state.scope`，点某台 = 它的首页。
    private var serverNav: some View {
        VStack(spacing: 2) {
            ForEach(state.connections) { connection in
                SidebarItem(
                    icon: "rectangle.stack",
                    title: connection.name,
                    selected: state.page == .home && state.scope == connection.id,
                    dot: state.pendingConnections.contains(connection.id)
                        ? Theme.faint
                        : (connection.ok ? Theme.success : Theme.danger),
                    sourceKind: connection.kind,
                    size: 13.5,
                    highlighted: dropTargetId == connection.id
                ) {
                    state.openSource(connection.id)
                }
                .animation(.easeOut(duration: 0.12), value: dropTargetId)
                .onDrag {
                    draggingId = connection.id
                    return NSItemProvider(object: connection.id as NSString)
                }
                .onDrop(
                    of: [.text],
                    delegate: SourceDropDelegate(
                        targetId: connection.id,
                        draggingId: $draggingId,
                        dropTargetId: $dropTargetId,
                        move: { id, target in state.moveSource(id, to: target) }
                    )
                )
                .contextMenu {
                    let ids = state.settings.sources.map(\.id)
                    let index = ids.firstIndex(of: connection.id)
                    Button("上移") {
                        if let index, index > 0 {
                            state.moveSource(connection.id, to: ids[index - 1])
                        }
                    }
                    .disabled(index == nil || index == 0)
                    Button("下移") {
                        if let index, index < ids.count - 1 {
                            state.moveSource(connection.id, to: ids[index + 1])
                        }
                    }
                    .disabled(index == nil || index == ids.count - 1)
                    Divider()
                    Button("移到最前") {
                        if let first = ids.first, first != connection.id {
                            state.moveSource(connection.id, to: first)
                        }
                    }
                    .disabled(ids.first == connection.id)
                    Button("移到最后") {
                        if let last = ids.last, last != connection.id {
                            state.moveSource(connection.id, to: last)
                        }
                    }
                    .disabled(ids.last == connection.id)
                }
            }
        }
    }

    /// 左下角只留版本；连没连上看服务器行的状态点。
    /// 启动时查到新版本就在版本号下面加一行，点开「设置 → 关于」看详情。
    private var status: some View {
        VStack(alignment: .leading, spacing: 3) {
            Text("版本 \(state.appVersion)")
                .font(.system(size: 11.5))
                .foregroundStyle(Theme.faint)
                .lineLimit(1)

            if let update = state.availableUpdate {
                Button {
                    state.page = .settings
                } label: {
                    Text("可更新 v\(update.version)")
                        .font(.system(size: 11.5, weight: .medium))
                        .foregroundStyle(Theme.accentInk)
                        .lineLimit(1)
                }
                .buttonStyle(.plain)
                .help("发现新版本 v\(update.version)，点开「设置 → 关于」下载")
            }
        }
    }

    // 拖动排序的临时状态（和展开面板里的服务器行共用）。
    @State private var dropTargetId: String?
    @State private var draggingId: String?
}

/// 展开面板里的文字行（旧侧栏同款，服务器行带状态点 / 源图标）。
private struct SidebarItem: View {
    let icon: String
    let title: String
    let selected: Bool
    var dot: Color?
    /// 右上角小红点（「设置」有新版本时）。
    var badge: Bool = false
    /// 服务器项：名字左边放这个源自己的图标，连接状态点叠在图标右下角。
    var sourceKind: String?
    var size: CGFloat = 14
    /// 拖动时的落点高亮。
    var highlighted: Bool = false
    let action: () -> Void

    @State private var hovering = false

    var body: some View {
        // 不用 Button：Button 会独占总标事件，服务器项就没法拖拽排序了。
        HStack(spacing: 12) {
            if let sourceKind {
                ZStack(alignment: .bottomTrailing) {
                    SourceIcon(kind: sourceKind, size: 18)

                    if let dot {
                        Circle()
                            .fill(dot)
                            .frame(width: 6, height: 6)
                            .overlay(
                                Circle().stroke(Theme.sidebar, lineWidth: 1.4)
                            )
                            .offset(x: 1.5, y: 1.5)
                    }
                }
                .frame(width: 16, alignment: .leading)
            } else if let dot {
                Circle().fill(dot).frame(width: 6, height: 6)
                    .frame(width: 16)
            } else {
                Image(systemName: icon)
                    .font(.system(size: 14))
                    .frame(width: 16)
            }

            Text(title)
                .font(.system(size: size))
                .lineLimit(1)
                .truncationMode(.tail)

            Spacer(minLength: 0)
        }
        .foregroundStyle(selected ? Theme.accentInk : Theme.muted)
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(
            RoundedRectangle(cornerRadius: Theme.radiusControl)
                .fill(highlighted ? Theme.accent.opacity(0.16)
                      : (selected ? Theme.accentSoft
                                  : (hovering ? Theme.navHover : .clear)))
        )
        .overlay {
            RoundedRectangle(cornerRadius: Theme.radiusControl)
                .stroke(Theme.accent, lineWidth: highlighted ? 1 : 0)
        }
        .overlay(alignment: .topTrailing) {
            // 小红点（发现新版本）。
            if badge {
                Circle()
                    .fill(Theme.danger)
                    .frame(width: 7, height: 7)
                    .padding(7)
            }
        }
        .contentShape(Rectangle())
        .onTapGesture { action() }
        .onHover { hovering = $0 }
    }
}

// MARK: - 顶栏（源胶囊 + 全局搜索）

/// 浮在内容顶上的 52px 顶栏：左 = 源胶囊，右 = 全局搜索。
/// 不做实底也不垫渐变（§3 顶栏规则，Owner 2026-12-11）：Hero 顶部保持清晰，
/// 控件可读性靠各自的玻璃底。
private struct TopBar: View {
    @EnvironmentObject private var state: AppState
    @State private var showSources = false

    var body: some View {
        HStack(spacing: 12) {
            // 源胶囊只在首页出现：每日推荐 / 记录 / 搜索 / 服务器 / 设置都不读
            // `scope`（它们是跨源全量），胶囊留在那里显示的「当前范围」并不生效，
            // 用户会以为这些页面也跟着源过滤（2026-12-01 用户报「左栏和顶栏逻辑冲突」）。
            // 范围只在它真起作用的地方显示。
            if state.page == .home {
                sourcePill
            }

            // 刷新：只重拉首页（今日主推换盐重排），不是重新连接。
            if state.page == .home {
                Button {
                    state.homeRefreshSerial += 1
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 32, height: 32)
                        .background(Theme.glassPanel, in: Circle())
                        .overlay(Circle().stroke(Theme.hairline, lineWidth: 1))
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .help("刷新首页 / 换一批今日主推")
            }

            Spacer()

            GlobalSearchField()
        }
        .padding(.leading, state.contentLeadingTop)
        .padding(.trailing, 28)
        .frame(height: Theme.topBarHeight)
        // 顶栏不垫渐变也不做实底（§3 顶栏规则，Owner 2026-12-11：Hero 顶部
        // 要清晰，旧那条 76px 压暗带在 Hero 头上切出一条黑带）。滚动内容从
        // 下面穿过时，控件靠自己的玻璃底（glassPanel 胶囊 / 圆钮）读得清。
        .overlay(alignment: .topLeading) {
            if showSources {
                sourcePanel
                    .padding(.leading, state.contentLeadingTop)
                    .padding(.top, Theme.topBarHeight - 4)
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }
        }
        // 面板打开时，点哪儿都要先关它。
        .background {
            if showSources {
                Color.black.opacity(0.001)
                    .contentShape(Rectangle())
                    .onTapGesture { showSources = false }
            }
        }
        .animation(.easeOut(duration: 0.16), value: showSources)
    }

    /// 源胶囊：状态点 + 当前源名 + ▾。切源主入口（和导航栏展开面板共用 scope）。
    private var sourcePill: some View {
        Button {
            showSources.toggle()
        } label: {
            HStack(spacing: 7) {
                if let ok = state.scopeConnected {
                    Circle()
                        .fill(ok ? Theme.success : Theme.danger)
                        .frame(width: 6, height: 6)
                }
                Text(state.scopeName)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                Image(systemName: "chevron.down")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.faint)
            }
            .padding(.horizontal, 12)
            .frame(height: 32)
            .background(Theme.glassPanel, in: Capsule())
            .overlay(Capsule().stroke(Theme.hairline, lineWidth: 1))
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .help("切换媒体源")
    }

    /// 源切换弹层：全部源 + 各服务器（状态点 / 勾）+ 管理入口。
    private var sourcePanel: some View {
        VStack(alignment: .leading, spacing: 2) {
            scopeRow(id: AppState.scopeAll, name: "全部源", kind: nil, ok: nil)

            ForEach(state.connections) { connection in
                scopeRow(id: connection.id, name: connection.name,
                         kind: connection.kind,
                         ok: state.pendingConnections.contains(connection.id)
                             ? nil : connection.ok)
            }

            Rectangle()
                .fill(Theme.hairline)
                .frame(height: 1)
                .padding(.vertical, 5)

            Button {
                showSources = false
                state.page = .sources
            } label: {
                HStack(spacing: 10) {
                    Image(systemName: "gear")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 18)
                    Text("管理服务器…")
                        .font(.system(size: 13))
                        .foregroundStyle(Theme.text)
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 7)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
        .padding(6)
        .frame(width: 248, alignment: .leading)
        .background(Theme.menuPanel, in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(
            RoundedRectangle(cornerRadius: Theme.radiusControl)
                .stroke(Theme.hairline, lineWidth: 1)
        )
        .shadow(color: .black.opacity(0.35), radius: 18, y: 6)
    }

    private func scopeRow(id: String, name: String, kind: String?, ok: Bool?) -> some View {
        Button {
            showSources = false
            state.openSource(id)
        } label: {
            HStack(spacing: 10) {
                if let kind {
                    SourceIcon(kind: kind, size: 16)
                        .frame(width: 18)
                } else {
                    Image(systemName: "square.stack.3d.up")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 18)
                }
                Text(name)
                    .font(.system(size: 13))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                Spacer(minLength: 0)
                if let ok {
                    Circle()
                        .fill(ok ? Theme.success : Theme.danger)
                        .frame(width: 6, height: 6)
                }
                if state.scope == id {
                    Image(systemName: "checkmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.accentInk)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// 顶栏全局搜索：敲字即切到搜索页；词存 `AppState.searchText`，两端口径一致。
private struct GlobalSearchField: View {
    @EnvironmentObject private var state: AppState
    @FocusState private var focused: Bool

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "magnifyingglass")
                .font(.system(size: 12))
                .foregroundStyle(Theme.faint)

            TextField("搜索片名、剧名或关键词", text: $state.searchText)
                .textFieldStyle(.plain)
                .font(.system(size: 13))
                .focused($focused)
                .frame(width: 200)
                .onSubmit { state.page = .search }

            if !state.searchText.isEmpty {
                Button {
                    state.searchText = ""
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.faint)
                }
                .buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 10)
        .frame(height: 32)
        .background(Theme.glassPanel, in: Capsule())
        .overlay(Capsule().stroke(Theme.hairline, lineWidth: 1))
        // 一边打字一边落到搜索页：别让人敲完还得点一下。
        .onChange(of: state.searchText) { text in
            if !text.trimmingCharacters(in: .whitespaces).isEmpty, state.page != .search {
                state.page = .search
            }
        }
    }
}

/// 侧栏左上角的三个窗口按钮（关闭 / 最小化 / 最大化）。
///
/// macOS 26 里 `.hiddenTitleBar` + 内容满窗的系统红绿灯在窗口不在前台时
/// 会淡成灰点，深色侧栏上基本看不见，所以藏掉系统按钮，自己画一组同样的圆点：
/// 始终有颜色，鼠标移上去浮出符号，行为和系统一致。
struct WindowControls: View {
    @State private var hovering = false
    @State private var active = true

    var body: some View {
        HStack(spacing: 8) {
            dot(color: 0xFF5F57, glyph: "xmark") { window?.performClose(nil) }
            dot(color: 0xFEBC2E, glyph: "minus") { window?.performMiniaturize(nil) }
            dot(color: 0x28C840, glyph: "plus") { window?.performZoom(nil) }
        }
        .onHover { hovering = $0 }
        // 窗口不在前台时和系统红绿灯一样变灰，别一直红黄绿地亮着。
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            active = true
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in
            active = false
        }
    }

    private var window: NSWindow? {
        NSApp.windows.first {
            $0.isVisible && $0.level == .normal && $0.contentView != nil
        }
    }

    private func dot(color: UInt32, glyph: String,
                     action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Circle()
                .fill(active ? Color(hex: color) : Theme.iconIdle)
                .frame(width: 12, height: 12)
                .overlay {
                    if hovering && active {
                        Image(systemName: glyph)
                            .font(.system(size: 7, weight: .bold))
                            .foregroundStyle(Color.black.opacity(0.6))
                    }
                }
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .help(glyph == "xmark" ? "关闭" : (glyph == "minus" ? "最小化" : "缩放"))
    }
}

/// 侧栏的毛玻璃底。
///
/// 侧栏是**薄**的——首页背后是暗画面时看着像实心深灰，
/// 详情页背后是亮画面时能明显透出暖色调。
/// 所以不能靠厚遮罩压死颜色，颜色要透出来，只把细节轮廓交给模糊。
/// 遮罩那一层在 `ShellView` 里压，不放在这里。
struct VisualEffectBackdrop: NSViewRepresentable {
    // `.hudWindow` 在深色模式下自带一层白色叠加，侧栏会比背后画面还亮
    // （实测背后 #1d1c23 时侧栏是 #322f32），发灰。
    // `.sidebar` 才是往下压的深色材质。
    var material: NSVisualEffectView.Material = .sidebar

    func makeNSView(context: Context) -> NSVisualEffectView {
        let view = NSVisualEffectView()
        view.material = material
        // 要模糊的是「同一窗口里侧栏背后的 Hero 大图」，不是桌面壁纸：
        // `.behindWindow` 取的是窗口后面的桌面，颜色不会跟着画面走。
        view.blendingMode = .withinWindow
        view.state = .active
        view.isEmphasized = false
        return view
    }

    func updateNSView(_ view: NSVisualEffectView, context: Context) {
        if view.material != material { view.material = material }
    }
}

/// 品牌图：打包进 `Contents/Resources/DvPlayer-256.png`（build.sh 从
/// `assets/branding/` 拷过来）。没有就退回侧栏自绘的图标。
enum BrandAssets {
    static let icon: NSImage? = {
        guard let url = Bundle.main.url(forResource: "DvPlayer-256", withExtension: "png") else {
            return nil
        }
        return NSImage(contentsOf: url)
    }()
}
