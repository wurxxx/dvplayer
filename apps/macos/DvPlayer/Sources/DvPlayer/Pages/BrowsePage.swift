import SwiftUI
import DvCore

/// 库 / 季 / 目录的网格视图：类别、排序、风格筛选 + 海报网格。
struct BrowseView: View {
    let scopeId: String
    let title: String
    var isLibrary: Bool = true
    let onBack: () -> Void
    let onOpen: (String) -> Void
    /// 目录卡片：有回调时进下一层；没有时保持旧行为（当普通条目打开）。
    var onOpenFolder: ((MediaItem) -> Void)?
    /// 详情页关掉后 +1：重新拉一遍已加载的页（观看进度、收藏状态会变），
    /// 但不重置分类 / 排序 / 分页和滚动位置。
    var refreshToken: Int = 0

    @EnvironmentObject private var state: AppState

    @State private var items: [MediaItem] = []
    @State private var total = 0
    /// 还能继续翻页：以核心的 hasMore 为准（自定义源可能没有总数）。
    @State private var hasMore = false
    @State private var page = 1
    @State private var loading = false
    @State private var category = "全部"
    @State private var sort = "added"
    @State private var descending = true
    @State private var genres: [Genre] = []
    @State private var genre: String?
    @State private var filterDefinitions: [FilterDefinition] = []
    @State private var selectedFilters: [String: CustomJSONValue] = [:]
    @State private var filtersLoadedFor: String?
    @State private var filterError: String?
    @State private var nextCursor: String?
    /// 列表请求的世代号：切排序 / 分类后，旧请求晚到的结果不能落到界面上。
    @State private var loadVersion = 0
    /// 上次第一页实际条数：从详情回来刷新时按它替换，第一页变短不留旧尾巴。
    @State private var firstPageCount = 0

    private let pageSize = 60

    init(library: MediaLibrary, onBack: @escaping () -> Void,
         onOpen: @escaping (String) -> Void,
         onOpenFolder: ((MediaItem) -> Void)? = nil) {
        scopeId = library.id
        title = MediaText.clean(library.title)
        isLibrary = true
        sourceIdOverride = nil
        self.onBack = onBack
        self.onOpen = onOpen
        self.onOpenFolder = onOpenFolder
    }

    init(scopeId: String, title: String, isLibrary: Bool,
         /// 自定义源 id：虚拟列表没有对应的 MediaLibrary，无法从库列表反查源，
         /// 由调用方直接传入；真实库留空，沿用旧的库→源查找。
         sourceId: String? = nil,
         refreshToken: Int = 0,
         onBack: @escaping () -> Void, onOpen: @escaping (String) -> Void,
         onOpenFolder: ((MediaItem) -> Void)? = nil) {
        self.scopeId = scopeId
        self.title = title
        self.isLibrary = isLibrary
        self.sourceIdOverride = sourceId
        self.refreshToken = refreshToken
        self.onBack = onBack
        self.onOpen = onOpen
        self.onOpenFolder = onOpenFolder
    }

    private let sourceIdOverride: String?

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 160, maximum: 240), spacing: 16, alignment: .top)]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            header
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                // 网格叠层保留全局顶栏（源胶囊 / 刷新 / 右侧搜索同一条，
                // y 0–52）：返回钮和标题不能挤进顶栏带——收起态 ☰ 胶囊
                // （x 14–132，y 8–44）和源胶囊 / 刷新（x 144 起）都在这条带里，
                // 以前 header 从 y=12 起排，返回钮整个埋进胶囊玻璃里点不到。
                // 整行下移到顶栏（52）+ 首页行距 12 之下，顶栏带上的控件
                // 自然全部让开；展开态左缘 264 也照旧躲 224 面板。
                .padding(.top, Theme.topBarHeight + 12)

            controls
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 14)

            // 网格页要能看出「还能往下滚」，这里把纵向滚动条常显出来。
            PageScroll(showsScroller: true) {
                LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                    ForEach(items) { item in
                        // 库内 Grid 开「已看」角标。
                        PosterCard(item: item, width: 168, showsWatchedBadge: true) {
                            if item.kind == "folder", let onOpenFolder {
                                onOpenFolder(item)
                            } else {
                                onOpen(item.id)
                            }
                        }
                            .onAppear { autoLoadMore(after: item) }
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 18)
                .padding(.bottom, 20)

                if hasMore {
                    Button(loading ? "加载中…" : "加载更多") { Task { await load(reset: false) } }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(loading)
                        .padding(.bottom, 36)
                }
            }
            .overlay {
                if loading && items.isEmpty {
                    ProgressView().controlSize(.large)
                } else if !loading && items.isEmpty {
                    EmptyState(icon: "rectangle.on.rectangle.slash",
                               title: "没有内容",
                               hint: "换个类别看看")
                }
            }
        }
        .task(id: reloadKey) { await load(reset: true) }
        .onChange(of: refreshToken) { _ in
            Task { await refreshLoadedPages() }
        }
        // 截图巡检：`DVPLAYER_CAT=电影` 直接落到某个类别。
        .onAppear {
            if let cat = ProcessInfo.processInfo.environment["DVPLAYER_CAT"],
               !cat.isEmpty, cat != category {
                category = cat
            }
        }
    }

    private var reloadKey: String {
        "\(scopeId)|\(category)|\(genre ?? "")|\(sort)|\(descending)|\(filterFingerprint)"
    }

    private var header: some View {
        HStack(spacing: 10) {
            Button(action: onBack) {
                Image(systemName: "chevron.left")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.muted)
                    .frame(width: 32, height: 32)
                    .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))
                    // 裸 SF Symbol 的命中区只有字形那一小块：不加 contentShape
                    // 时整颗按钮几乎点不中（用户报「点返回没反应」即此）。
                    .contentShape(RoundedRectangle(cornerRadius: 9))
            }
            .buttonStyle(.plain)

            PageTitle(text: title, size: 21)

            Spacer(minLength: 0)
        }
    }

    private var controls: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 10) {
                HStack(spacing: 2) {
                    ForEach(["全部", "剧集", "电影", "风格", "文件夹"], id: \.self) { name in
                        Button {
                            category = name
                            genre = nil
                        } label: {
                            Text(name)
                                .font(.system(size: 13.5))
                                .foregroundStyle(category == name ? Theme.accentInk : Theme.muted)
                                .padding(.horizontal, 15)
                                .padding(.vertical, 6)
                                .background(
                                    RoundedRectangle(cornerRadius: 9)
                                        .fill(category == name ? Theme.accentSoft : .clear)
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(2)
                .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))

                Spacer()

                ThemedMenu(
                    options: [
                        ThemedMenuOption(value: "added", label: "添加日期"),
                        ThemedMenuOption(value: "name", label: "名称"),
                        ThemedMenuOption(value: "release", label: "发行日期"),
                        ThemedMenuOption(value: "rating", label: "评分"),
                    ],
                    selection: $sort,
                    width: 130)

                Button {
                    descending.toggle()
                } label: {
                    Image(systemName: descending ? "arrow.down" : "arrow.up")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 30, height: 28)
                        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 9))
                        .contentShape(RoundedRectangle(cornerRadius: 9))
                }
                .buttonStyle(.plain)

                if !items.isEmpty {
                    Caption(text: total > 0 ? "共 \(total) 条" : "已加载 \(items.count) 条")
                }
            }

            if category == "风格" && !genres.isEmpty {
                FlowChips(items: genres.map { ($0.id, $0.title) }, active: genre) { id in
                    genre = (genre == id) ? nil : id
                }
            }

            if let filterError {
                Caption(text: filterError)
            }
            ForEach(filterDefinitions, id: \.key) { definition in
                if let dependency = definition.dependsOn, selectedFilters[dependency] == nil {
                    EmptyView()
                } else {
                    customFilterControl(definition)
                }
            }
        }
    }

    private var kinds: [String] {
        switch category {
        case "剧集": return ["tv", "series"]
        case "电影": return ["movie"]
        case "文件夹": return ["folder"]
        default: return []
        }
    }

    /// 从详情页回来：只重拉第一页并原地替换。筛选条件、分页和滚动位置都不动；
    /// 卡片 id 没变，ForEach 只更新进度这类字段，不会跳回顶部。
    ///
    /// 以前把已加载的每一页都重拉一遍：飞牛一页 1.3 秒，翻过 3 页就要等 4 秒。
    /// 更深页的进度晚一点刷新没关系，滚到那儿会重新取。
    private func refreshLoadedPages() async {
        guard let core = state.core, !items.isEmpty else { return }

        loadVersion &+= 1
        let version = loadVersion
        let hadMultiplePages = items.count > firstPageCount
        let query = ListQuery(kinds: kinds, genre: genre, sort: sort, descending: descending,
                              filters: selectedFilters)
        loading = true
        defer {
            if version == loadVersion {
                loading = false
            }
        }

        do {
            let first = isLibrary
                ? try await core.items(scopeId, page: 1, pageSize: pageSize, query: query)
                : try await core.children(scopeId, page: 1, pageSize: pageSize, query: query)
            guard version == loadVersion else { return }

            // 第一页变短时只替换上次第一页那一段，多出来的旧尾巴一起删掉，
            // 否则旧第一页末尾的条目会留在列表里成幽灵卡。
            let replacesAll = items.count <= first.items.count
            if replacesAll {
                items = first.items
            } else {
                items.replaceSubrange(0..<min(firstPageCount, items.count),
                                      with: first.items)
            }
            firstPageCount = first.items.count
            total = first.total
            if replacesAll || !hadMultiplePages {
                nextCursor = first.nextCursor
                hasMore = first.more
            }
            // 后续页还在界面上时保留末页的 nextCursor / hasMore，
            // 不能用刚刷新的第一页状态覆盖续页位置。
        } catch {
            // 后台刷新失败就保持原样：返回详情不该弹错。
        }
    }

    /// 滚到「剩 6 条」就自动续页，不用等真的滚到最后一条（飞牛一页要 1 秒多）。
    private func autoLoadMore(after item: MediaItem) {
        guard !loading, hasMore,
              let index = items.firstIndex(where: { $0.id == item.id }),
              index >= items.count - 6 else { return }
        Task { await load(reset: false) }
    }

    private func load(reset: Bool) async {
        guard let core = state.core else { return }
        // 自动续页和「加载更多」按钮可能同时触发：已经在加载就不再拉一页。
        if !reset && loading { return }

        // 切排序 / 切分类时 .task(id:) 会重跑，但旧请求还不能取消；
        // 用世代号保证只有最后一次的结果能落到界面上。
        loadVersion &+= 1
        let version = loadVersion

        if reset {
            page = 1
            items = []
            hasMore = false
            nextCursor = nil
        }

        let pageToLoad = page
        loading = true
        defer {
            if version == loadVersion {
                loading = false
            }
        }

        if category == "风格" && genres.isEmpty {
            let loaded = (try? await core.genres(scopeId)) ?? []
            guard version == loadVersion else { return }
            genres = loaded
        }

        let filtersReady = await loadCustomFilters(core: core, version: version)
        guard filtersReady else { return }
        let requestCursor = reset ? nil : nextCursor
        let query = ListQuery(kinds: kinds, genre: genre, sort: sort, descending: descending,
                              filters: selectedFilters, cursor: requestCursor)
        do {
            let result = isLibrary
                ? try await core.items(scopeId, page: pageToLoad, pageSize: pageSize, query: query)
                : try await core.children(scopeId, page: pageToLoad, pageSize: pageSize, query: query)

            // 等待期间换了排序 / 分类：这一页属于旧条件，直接丢掉。
            guard version == loadVersion else { return }

            items = reset ? result.items : items + result.items
            if pageToLoad == 1 {
                firstPageCount = result.items.count
            }
            total = result.total

            // 游标没有进展（源把下一页游标设成与本次请求相同）：
            // 本页条目照常落地，之后停止续页，避免死循环重复拉同一页。
            if requestCursor != nil && result.nextCursor == requestCursor {
                hasMore = false
                nextCursor = nil
                state.showToast("分页游标没有进展")
                return
            }

            nextCursor = result.nextCursor
            hasMore = result.more
            page = pageToLoad + 1
        } catch {
            guard version == loadVersion else { return }
            if reset { items = [] }
            state.showToast("读取失败：\(error.localizedDescription)")
        }
    }

    private var customSourceId: String? {
        if let sourceIdOverride { return sourceIdOverride }
        guard isLibrary,
              let library = state.libraries.first(where: { $0.id == scopeId }),
              state.settings.sources.first(where: { $0.id == library.sourceId })?.kind == "custom"
        else { return nil }
        return library.sourceId
    }

    /// 只有被其它筛选依赖的「上游」键变化才需要重取定义；下游自身的选中变化
    /// 不影响定义，避免每次点选项都往返核心。
    private var upstreamFilterFingerprint: String {
        let upstreamKeys = Set(filterDefinitions.compactMap { $0.dependsOn })
        return selectedFilters
            .filter { upstreamKeys.contains($0.key) }
            .sorted { $0.key < $1.key }
            .map { "\($0.key)=\(String(describing: $0.value))" }
            .joined(separator: ",")
    }

    private var filterFingerprint: String {
        selectedFilters
            .sorted { $0.key < $1.key }
            .map { "\($0.key)=\(String(describing: $0.value))" }
            .joined(separator: ",")
    }

    private func loadCustomFilters(core: Core, version: Int) async -> Bool {
        guard let sourceId = customSourceId else {
            filterDefinitions = []
            selectedFilters = [:]
            filtersLoadedFor = nil
            filterError = nil
            return true
        }
        let scopeKey = "\(sourceId)|\(scopeId)|\(kinds.joined(separator: ","))"
        let key = "\(scopeKey)|\(upstreamFilterFingerprint)"
        guard filtersLoadedFor != key else { return true }
        // 只有换源 / 换浏览范围 / 换类别时旧定义才不适用，需要清空；
        // 同范围里因上游选项变化触发的刷新保留旧定义和已选值，
        // 多选值的数组编码不会在刷新期间丢失。
        let scopeChanged = filtersLoadedFor.map { !$0.hasPrefix("\(scopeKey)|") } ?? true
        if scopeChanged {
            filterDefinitions = []
            selectedFilters = [:]
            nextCursor = nil
        }
        filterError = nil
        do {
            // 带着当前范围和已选条件取定义：上游选中会改变下游可选项。
            let query = ListQuery(kinds: kinds, filters: selectedFilters)
            let loaded = try await core.customFilters(sourceId, scopeId: scopeId, query: query)
            guard version == loadVersion else { return false }
            filterDefinitions = loaded
            filtersLoadedFor = key
            pruneFilterSelections()
        } catch {
            guard version == loadVersion else { return false }
            // 筛选能力缺失 / 取定义失败不影响浏览：列表照常加载。
            filtersLoadedFor = key
            filterError = Self.customFilterErrorMessage(error)
        }
        return true
    }

    /// 定义刷新后清理已经孤立的选中值。
    private func pruneFilterSelections() {
        selectedFilters = Self.retainValidFilterSelection(selectedFilters,
                                                           definitions: filterDefinitions)
    }

    /// 把选中值裁到新定义仍提供的子集，并清除失去上游依赖的下游条件。
    /// 单选保留标量、多选保留数组；空选项或数组裁完为空时整键移除。
    static func retainValidFilterSelection(_ current: [String: CustomJSONValue],
                                           definitions: [FilterDefinition]) -> [String: CustomJSONValue] {
        if current.isEmpty { return current }
        let byKey = Dictionary(definitions.map { ($0.key, $0) },
                               uniquingKeysWith: { first, _ in first })
        var next: [String: CustomJSONValue] = [:]
        for (key, value) in current {
            guard let definition = byKey[key] else { continue }
            let offered = Set(definition.options.map(\.value))
            switch value {
            case let .string(text):
                if offered.contains(text) { next[key] = value }
            case let .array(values):
                let kept = values.filter { item in
                    if case let .string(text) = item { return offered.contains(text) }
                    return false
                }
                if !kept.isEmpty { next[key] = .array(kept) }
            default:
                next[key] = value
            }
        }

        var changed = true
        while changed {
            changed = false
            for filter in definitions {
                if let dependency = filter.dependsOn,
                   next[dependency] == nil,
                   next[filter.key] != nil {
                    next.removeValue(forKey: filter.key)
                    changed = true
                }
            }
        }
        return next
    }

    /// 缺失可选筛选能力是正常状态，不常驻显示为错误；真实取数失败仍保留原文。
    static func customFilterErrorMessage(_ error: Error) -> String? {
        let message = error.localizedDescription
        return message.contains("没有筛选能力") ? nil : message
    }

    private func filterValues(_ key: String) -> [String] {
        guard let value = selectedFilters[key] else { return [] }
        switch value {
        case let .string(text):
            return [text]
        case let .array(values):
            return values.compactMap { value in
                if case let .string(text) = value { return text }
                return nil
            }
        default:
            return []
        }
    }

    private func updatedFilterSelection(key: String, value: CustomJSONValue?) -> [String: CustomJSONValue] {
        var next = selectedFilters
        if let value {
            next[key] = value
        } else {
            next.removeValue(forKey: key)
        }

        // 上游换成另一个非空值也要失效下游；仅检查“依赖是否缺失”会漏掉这种改串。
        var queue = [key]
        var visited: Set<String> = [key]
        while !queue.isEmpty {
            let parent = queue.removeFirst()
            for filter in filterDefinitions where filter.dependsOn == parent && !visited.contains(filter.key) {
                visited.insert(filter.key)
                next.removeValue(forKey: filter.key)
                queue.append(filter.key)
            }
        }

        // 同时清理定义变化后已经孤立的旧值，循环依赖不会让这里死循环。
        var changed = true
        while changed {
            changed = false
            for filter in filterDefinitions {
                if let dependency = filter.dependsOn,
                   next[dependency] == nil,
                   next[filter.key] != nil {
                    next.removeValue(forKey: filter.key)
                    changed = true
                }
            }
        }
        return next
    }

    private func selectFilter(_ definition: FilterDefinition, value: String) {
        let current = filterValues(definition.key)
        let nextValue: CustomJSONValue?
        if definition.type.lowercased() == "multi" {
            let values = current.contains(value) ? current.filter { $0 != value } : current + [value]
            if values.isEmpty {
                nextValue = nil
            } else {
                nextValue = .array(values.map { .string($0) })
            }
        } else if current == [value] {
            nextValue = nil
        } else {
            nextValue = .string(value)
        }
        selectedFilters = updatedFilterSelection(key: definition.key, value: nextValue)
    }

    private func customFilterControl(_ definition: FilterDefinition) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Caption(text: definition.label)
            FlowLayout(spacing: 8) {
                ForEach(definition.options, id: \.value) { option in
                    let active = filterValues(definition.key).contains(option.value)
                    Button {
                        selectFilter(definition, value: option.value)
                    } label: {
                        Text(option.label)
                            .font(.system(size: 13))
                            .foregroundStyle(active ? Theme.accentInk : Theme.muted)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(active ? Theme.accentSoft : Theme.surface,
                                        in: RoundedRectangle(cornerRadius: 9))
                    }
                    .buttonStyle(.plain)
                }
            }
        }
    }
}

/// 一行会自动换行的标签（风格）。
struct FlowChips: View {
    let items: [(id: String, title: String)]
    let active: String?
    let onTap: (String) -> Void

    var body: some View {
        FlowLayout(spacing: 8) {
            ForEach(items, id: \.id) { item in
                Button {
                    onTap(item.id)
                } label: {
                    Text(item.title)
                        .font(.system(size: 13.5))
                        .foregroundStyle(active == item.id ? Theme.accentInk : Theme.muted)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(active == item.id ? Theme.accentSoft : Theme.surface,
                                    in: RoundedRectangle(cornerRadius: 9))
                }
                .buttonStyle(.plain)
            }
        }
    }
}

/// 最简的自动换行布局：macOS 13 没有自带 Layout，自己算行。
struct FlowLayout: Layout {
    var spacing: CGFloat = 8

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 800
        var x: CGFloat = 0
        var y: CGFloat = 0
        var lineHeight: CGFloat = 0

        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x + size.width > width && x > 0 {
                x = 0
                y += lineHeight + spacing
                lineHeight = 0
            }
            x += size.width + spacing
            lineHeight = max(lineHeight, size.height)
        }

        return CGSize(width: width, height: y + lineHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize,
                       subviews: Subviews, cache: inout ()) {
        var x = bounds.minX
        var y = bounds.minY
        var lineHeight: CGFloat = 0

        for view in subviews {
            let size = view.sizeThatFits(.unspecified)
            if x + size.width > bounds.maxX && x > bounds.minX {
                x = bounds.minX
                y += lineHeight + spacing
                lineHeight = 0
            }
            view.place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
            x += size.width + spacing
            lineHeight = max(lineHeight, size.height)
        }
    }
}
