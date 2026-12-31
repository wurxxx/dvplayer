import SwiftUI
import AppKit
import DvCore

extension SearchMeta {
    var coverageText: String? {
        coverageText(stalled: false)
    }

    func coverageText(stalled: Bool) -> String? {
        var labels: [String] = []
        if let indexedCount, indexedCount >= 0 {
            var count = "已索引 \(indexedCount)"
            if let totalCount, totalCount >= indexedCount { count += " / \(totalCount)" }
            labels.append(count)
        }
        if indexing == true { labels.append(stalled ? "索引未完成" : "正在更新索引") }
        if degraded == true { labels.append("搜索结果可能不完整") }
        return labels.isEmpty ? nil : labels.joined(separator: " · ")
    }
}

/// 「搜索」页：范围条（全部 / 单源 / 单库 / 自定义聚合）+ 聚合结果网格。
/// 搜索走共享核心 `discover`（按源与库的并集范围，失败源单独提示）。
struct SearchPage: View {
    @EnvironmentObject private var state: AppState

    /// 查询词住在顶栏全局搜索框（`AppState.searchText`）：
    /// 页面读写同一个值，切页 / 重启都接得上。
    private var keyword: String {
        get { state.searchText }
        nonmutating set { state.searchText = newValue }
    }

    @State private var results: [MediaItem] = []
    @State private var discoveryErrors: [String] = []
    /// 所有源都失败时的错误（单源失败走 discoveryErrors）。
    @State private var errorText: String?
    @State private var searching = false
    @State private var loadingMore = false
    @State private var searched = false
    @State private var more = false
    @State private var nextCursor: String?
    @State private var coverageText: String?
    @State private var lastMeta: SearchMeta?
    @State private var indexRefreshTask: Task<Void, Never>?
    /// 输入防抖：每次敲字取消上一条待执行的搜索。
    @State private var searchTask: Task<Void, Never>?
    /// 搜索世代号：已经发出去的旧搜索晚到，不能覆盖新词的结果。
    @State private var searchVersion = 0
    /// 最近搜索：最新在前，来源是 `AppSettings.searchHistory`。
    @State private var history: [String] = []
    /// 范围条里的库清单（服务端库 + 网盘媒体库）与快捷目录。
    @State private var scopeLibraries: [ScopeLibrary] = []
    @State private var scopeLoaded = false
    @State private var editingAggregate: AggregateEditorRequest?
    private static let historyLimit = 10

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 160, maximum: 240), spacing: 16, alignment: .top)]
    }

    /// 常规搜索范围解析输入：源列表与上次源回退都只使用非隐私源。
    private var normalScopeSettings: AppSettings {
        var copy = state.settings
        copy.sources = state.normalSources
        if let last = copy.lastSourceId, state.isPrivateSource(last) {
            copy.lastSourceId = state.normalSources.first?.id
        }
        return copy
    }

    private var plan: SearchScopePlan {
        SearchScopes.resolve(normalScopeSettings,
                             allowedSourceIds: state.normalSourceIdSet)
    }

    private var selection: SearchScopeSelection { state.settings.searchScope }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            PageTitle(text: "搜索")
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 20)

            scopeBar
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 12)

            if showIdle && !history.isEmpty {
                historyPanel
                    .padding(.leading, state.contentLeading)
                    .padding(.trailing, Theme.pageMargin)
                    .padding(.top, 12)
            }

            PageScroll {
                VStack(alignment: .leading, spacing: 14) {
                    if searching && results.isEmpty {
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            Caption(text: "正在搜索…")
                        }
                    } else if searched && results.isEmpty {
                        HStack(spacing: 10) {
                            if let errorText {
                                Text("搜索失败：\(errorText)")
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.danger)
                                    .lineLimit(2)
                            } else {
                                Caption(text: plan.empty ? "这个范围里还没有可用的库" : "没有找到匹配的内容。")
                            }
                            failureNote
                        }
                    } else if !results.isEmpty {
                        HStack(spacing: 10) {
                            Caption(text: "\(results.count) 个结果 · 跨 \(sourceCount) 个源")
                            failureNote
                        }
                    }

                    if let coverageText {
                        Caption(text: coverageText)
                    }
                    if !results.isEmpty {
                        LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                            ForEach(results) { item in
                                // 多来源不在这里选：进详情页的「资源」里切。
                                PosterCard(item: item, width: 168) {
                                    state.openDetail(item.id)
                                }
                            }
                        }
                        if more {
                            Button(loadingMore ? "加载中…" : "加载更多") {
                                Task { await search(append: true) }
                            }
                            .buttonStyle(SecondaryButtonStyle())
                            .disabled(loadingMore)
                            .frame(maxWidth: .infinity)
                        }
                    } else if !searched && !searching && scopeLoaded && !plan.empty {
                        Caption(text: "当前范围：\(plan.title) · 输入片名、剧名或关键词开始搜索")
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 18)
                .padding(.bottom, 40)
            }
            .overlay {
                if showIdle && results.isEmpty && !searching {
                    EmptyState(icon: "magnifyingglass",
                               title: plan.empty ? "这个范围里还没有可用的库" : "搜索 \(plan.title)",
                               hint: plan.empty ? "换个范围，或先在「服务器」里添加媒体源" : "输入片名、剧名或关键词")
                }
            }
        }
        .task {
            await loadScopes()
        }
        .onChange(of: state.catalogRevision) { _ in
            Task { await loadScopes() }
        }
        .onChange(of: state.connectionSerial) { _ in
            Task { await loadScopes() }
        }
        .onChange(of: state.settings.disableCrossSource) { _ in
            Task { await search() }
        }
        .sheet(item: $editingAggregate) { request in
            ScopeAggregateEditor(existing: request.aggregate,
                                 libraries: scopeLibraries,
                                 shortcuts: [] ) { aggregate in
                saveAggregate(aggregate, replacing: request.aggregate)
            } onDelete: { id in
                deleteAggregate(id)
            }
            .environmentObject(state)
        }
        .onAppear {
            history = state.settings.searchHistory
            let env = ProcessInfo.processInfo.environment
            if let pick = env["DVPLAYER_SEARCH_PICK"], !pick.isEmpty {
                pickHistory(pick)
            } else if let wanted = env["DVPLAYER_SEARCH"], !wanted.isEmpty {
                keyword = wanted
            } else if keyword.isEmpty,
                      let saved = state.settings.searchKeyword,
                      !saved.trimmingCharacters(in: .whitespaces).isEmpty {
                keyword = saved
            }
            if env["DVPLAYER_SEARCH_CLEAR"] == "1" {
                clearHistory()
            }
        }
        .onChange(of: keyword) { _ in
            searchTask?.cancel()
            searchTask = Task {
                try? await Task.sleep(nanoseconds: 300_000_000)
                guard !Task.isCancelled else { return }
                await search()
            }
        }
        .onDisappear {
            searchTask?.cancel()
            indexRefreshTask?.cancel()
            searchVersion &+= 1
            saveKeyword(keyword.trimmingCharacters(in: .whitespaces))
        }
    }

    // MARK: - 范围条

    private var scopeBar: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 6) {
                if !state.settings.disableCrossSource {
                    scopeChip("所有媒体库", active: selection.kind == SearchScopeKinds.all) {
                        selectScope(SearchScopeSelection())
                    }
                }
                ForEach(state.normalSources) { source in
                    sourceChip(source)
                }
                if selection.kind == SearchScopeKinds.library {
                    let title = (selection.title?.isEmpty == false) ? selection.title! : "当前库"
                    scopeChip("\(title)  ×", active: true) {
                        selectScope(SearchScopeSelection(
                            kind: SearchScopeKinds.source,
                            sourceId: selection.sourceId,
                            title: SearchScopes.sourceName(state.settings, selection.sourceId)))
                    }
                }
                ForEach(state.settings.searchAggregates) { aggregate in
                    aggregateChip(aggregate)
                }
                scopeChip("+ 聚合", active: false) {
                    editingAggregate = AggregateEditorRequest(aggregate: nil)
                }
                scopeOptionsMenu
            }
            .padding(.vertical, 2)
        }
    }

    private func scopeChip(_ title: String, active: Bool,
                           action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: Tokens.caption, weight: active ? .semibold : .regular))
                .foregroundStyle(active ? Theme.accentInk : Theme.muted)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(active ? Theme.accentSoft : Theme.surface,
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
                    .stroke(active ? Theme.accent.opacity(0.5) : Theme.hairline, lineWidth: 1))
        }
        .buttonStyle(.plain)
    }

    private func sourceChip(_ source: SourceConfig) -> some View {
        let libs = scopeLibraries.filter { $0.sourceId == source.id }
        let crossing = !state.settings.disableCrossSource
        let active = selection.kind == SearchScopeKinds.source && selection.sourceId == source.id
            || (selection.kind == SearchScopeKinds.library && selection.sourceId == source.id && false)
            || (!crossing && plan.sources == [source.id])
        return HStack(spacing: 0) {
            Button {
                selectScope(SearchScopeSelection(kind: SearchScopeKinds.source,
                                                 sourceId: source.id, title: source.name))
            } label: {
                Text(source.name)
                    .font(.system(size: Tokens.caption, weight: active ? .semibold : .regular))
                    .foregroundStyle(active ? Theme.accentInk : Theme.muted)
                    .lineLimit(1)
                    .padding(.leading, 10)
                    .padding(.trailing, libs.isEmpty ? 10 : 4)
                    .padding(.vertical, 6)
            }
            .buttonStyle(.plain)
            if !libs.isEmpty && crossing {
                Menu {
                    Button("整个源 · \(source.name)") {
                        selectScope(SearchScopeSelection(kind: SearchScopeKinds.source,
                                                         sourceId: source.id, title: source.name))
                    }
                    ForEach(libs) { library in
                        if !library.cloud || library.libraryId.hasPrefix("catalog:") {
                            Button(library.title + (library.cloud ? "（网盘）" : "")) {
                                selectScope(SearchScopeSelection(
                                    kind: SearchScopeKinds.library,
                                    sourceId: library.sourceId,
                                    libraryId: library.libraryId,
                                    title: library.title))
                            }
                        }
                    }
                } label: {
                    Image(systemName: "chevron.down")
                        .font(.system(size: 8, weight: .semibold))
                        .foregroundStyle(Theme.faint)
                        .padding(.trailing, 8)
                        .padding(.vertical, 8)
                }
                .menuStyle(.borderlessButton)
                .fixedSize()
                .help("按库筛选")
            }
        }
        .background(active ? Theme.accentSoft : Theme.surface,
                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
            .stroke(active ? Theme.accent.opacity(0.5) : Theme.hairline, lineWidth: 1))
        .help(source.name)
    }

    private func aggregateChip(_ aggregate: SearchAggregate) -> some View {
        let active = selection.kind == SearchScopeKinds.aggregate && selection.aggregateId == aggregate.id
        return HStack(spacing: 0) {
            Button {
                selectScope(SearchScopeSelection(kind: SearchScopeKinds.aggregate,
                                                 aggregateId: aggregate.id,
                                                 title: aggregate.name))
            } label: {
                Text(aggregate.name)
                    .font(.system(size: Tokens.caption, weight: active ? .semibold : .regular))
                    .foregroundStyle(active ? Theme.accentInk : Theme.muted)
                    .lineLimit(1)
                    .padding(.leading, 10)
                    .padding(.trailing, 4)
                    .padding(.vertical, 6)
            }
            .buttonStyle(.plain)
            Menu {
                Button("编辑…") { editingAggregate = AggregateEditorRequest(aggregate: aggregate) }
                Button("上移") {
                    SearchScopes.move(&state.settings, id: aggregate.id, delta: -1)
                    state.settings.save()
                }
                Button("下移") {
                    SearchScopes.move(&state.settings, id: aggregate.id, delta: 1)
                    state.settings.save()
                }
                Divider()
                Button("删除", role: .destructive) { deleteAggregate(aggregate.id) }
            } label: {
                Image(systemName: "ellipsis")
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundStyle(Theme.faint)
                    .padding(.trailing, 8)
                    .padding(.vertical, 8)
            }
            .menuStyle(.borderlessButton)
            .fixedSize()
        }
        .background(active ? Theme.accentSoft : Theme.surface,
                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        .overlay(RoundedRectangle(cornerRadius: Theme.radiusControl)
            .stroke(active ? Theme.accent.opacity(0.5) : Theme.hairline, lineWidth: 1))
    }

    private var scopeOptionsMenu: some View {
        Menu {
            Button(state.settings.disableCrossSource ? "启用跨源聚合搜索" : "关闭跨源聚合搜索") {
                state.settings.disableCrossSource.toggle()
                state.settings.save()
            }
            Button("新建聚合…") { editingAggregate = AggregateEditorRequest(aggregate: nil) }
            Button("刷新媒体库清单") { Task { await loadScopes() } }
        } label: {
            Image(systemName: "ellipsis.circle")
                .font(.system(size: 13))
                .foregroundStyle(Theme.muted)
                .frame(width: 28, height: 28)
        }
        .menuStyle(.borderlessButton)
        .fixedSize()
        .help("搜索范围设置")
    }

    private func selectScope(_ next: SearchScopeSelection) {
        var updated = next
        if updated.kind == SearchScopeKinds.source, (updated.title ?? "").isEmpty {
            updated.title = SearchScopes.sourceName(state.settings, updated.sourceId)
        }
        state.settings.searchScope = updated
        state.settings.save()
        searchTask?.cancel()
        if updated.kind == SearchScopeKinds.all && keyword.trimmingCharacters(in: .whitespaces).isEmpty {
            searchVersion &+= 1
            searching = false
            loadingMore = false
            coverageText = nil
            results = []
            discoveryErrors = []
            errorText = nil
            searched = false
            more = false
        } else {
            Task { await search() }
        }
    }

    private func saveAggregate(_ aggregate: SearchAggregate, replacing existing: SearchAggregate?) {
        var value = aggregate
        if value.id.isEmpty {
            value.id = SearchScopes.newAggregateId(state.settings.searchAggregates)
        }
        value.name = value.name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? "未命名聚合" : value.name.trimmingCharacters(in: .whitespacesAndNewlines)
        if let index = state.settings.searchAggregates.firstIndex(where: { $0.id == value.id }) {
            state.settings.searchAggregates[index] = value
        } else {
            state.settings.searchAggregates.append(value)
        }
        SearchScopes.normalize(&state.settings)
        state.settings.save()
        selectScope(SearchScopeSelection(kind: SearchScopeKinds.aggregate,
                                         aggregateId: value.id, title: value.name))
    }

    private func deleteAggregate(_ id: String) {
        state.settings.searchAggregates.removeAll { $0.id == id }
        if state.settings.searchScope.kind == SearchScopeKinds.aggregate,
           state.settings.searchScope.aggregateId == id {
            state.settings.searchScope = SearchScopeSelection()
        }
        state.settings.save()
    }

    private func loadScopes() async {
        let result = await ScopeCatalog.libraries(state: state)
        scopeLibraries = result.libraries
        scopeLoaded = true
        if keyword.trimmingCharacters(in: .whitespaces).isEmpty,
           state.settings.searchScope.kind != SearchScopeKinds.all {
            await search()
        }
    }

    /// 某个源挂了不影响其它源，但要让用户知道结果不全（核心给中文错误文案）。
    @ViewBuilder
    private var failureNote: some View {
        if !discoveryErrors.isEmpty {
            Text(discoveryErrors.joined(separator: " · "))
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.danger)
                .lineLimit(2)
                .help(discoveryErrors.joined(separator: "\n"))
        }
    }

    private var sourceCount: Int {
        Set(results.flatMap { item -> [String] in
            item.sources.isEmpty ? [item.sourceId] : item.sources.map(\.sourceId)
        }).count
    }

    /// 空态：还没搜，或输入框被清空。清空输入时立刻显示历史，不等防抖。
    private var showIdle: Bool {
        let trimmed = keyword.trimmingCharacters(in: .whitespaces)
        if !trimmed.isEmpty { return false }
        if selection.kind == SearchScopeKinds.all && !state.settings.disableCrossSource {
            return true
        }
        return results.isEmpty && !searching
    }

    private var historyPanel: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Caption(text: "最近搜索")
                Button("清空") { clearHistory() }
                    .buttonStyle(.plain)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .help("清空搜索记录")
                Spacer(minLength: 0)
            }
            FlowChips(items: history.map { ($0, $0) }, active: nil) { word in
                pickHistory(word)
            }
        }
        .frame(width: 620, alignment: .leading)
    }

    private func pickHistory(_ word: String) {
        keyword = word
    }

    private func remember(_ text: String) {
        guard !text.isEmpty else { return }
        var next = state.settings.searchHistory.filter {
            $0.caseInsensitiveCompare(text) != .orderedSame
        }
        next.insert(text, at: 0)
        if next.count > Self.historyLimit {
            next = Array(next.prefix(Self.historyLimit))
        }
        guard next != state.settings.searchHistory else { return }
        state.settings.searchHistory = next
        state.settings.save()
        history = next
    }

    private func clearHistory() {
        guard !state.settings.searchHistory.isEmpty else { return }
        state.settings.searchHistory = []
        state.settings.save()
        history = []
    }

    private func saveKeyword(_ text: String) {
        guard state.settings.searchKeyword != text else { return }
        state.settings.searchKeyword = text
        state.settings.save()
    }

    /// 把范围计划收敛成安全的普通 discover 参数；返回 nil 表示本地短路空页不调 hub。
    private func resolvedDiscoverPlan(for currentPlan: SearchScopePlan) async -> NormalDiscoverPlan? {
        guard let core = state.core else { return nil }
        // hub 当前真实挂载的源 id（不含仅配置未挂载的 id，避免误报部分来源未连接）。
        let mountedIds = (try? await core.sources())?.map(\.id)
            ?? state.connections.filter(\.usable).map(\.id)
        var libraryOwners = Dictionary(state.libraries.map { ($0.id, $0.sourceId) },
                                       uniquingKeysWith: { first, _ in first })
        for item in scopeLibraries {
            libraryOwners[item.libraryId] = item.sourceId
        }
        let normalized = PrivacyFilterRules.buildNormalDiscoverPlan(
            plan: currentPlan,
            isGlobalAll: currentPlan.crossSource && currentPlan.sources.isEmpty && currentPlan.libraries.isEmpty && !currentPlan.empty,
            nonPrivateSourceIds: state.normalSourceIdSet,
            mountedSourceIds: mountedIds,
            privateSourceIds: state.privateSourceIdSet,
            libraryOwners: libraryOwners)
        return normalized.localEmpty ? nil : normalized
    }

    private func search(append: Bool = false) async {
        let text = keyword.trimmingCharacters(in: .whitespaces)
        saveKeyword(text)

        searchVersion &+= 1
        let version = searchVersion
        let currentPlan = plan
        let isAllScope = state.settings.searchScope.kind == SearchScopeKinds.all

        if !append {
            indexRefreshTask?.cancel()
            nextCursor = nil
            coverageText = nil
            lastMeta = nil
            if currentPlan.empty {
                results = []
                discoveryErrors = []
                errorText = nil
                searched = true
                more = false
                return
            }
            if text.isEmpty && isAllScope {
                results = []
                discoveryErrors = []
                errorText = nil
                searched = false
                more = false
                return
            }
        }
        guard let core = state.core else {
            errorText = "共享核心未连接"
            return
        }
        if append { loadingMore = true } else { searching = true }
        defer {
            if version == searchVersion {
                searching = false
                loadingMore = false
            }
        }
        guard let discoverPlan = await resolvedDiscoverPlan(for: currentPlan) else {
            guard version == searchVersion else { return }
            results = []
            discoveryErrors = []
            nextCursor = nil
            more = false
            errorText = nil
            searched = true
            return
        }
        let requestCursor = append ? nextCursor : nil
        let offset = append && requestCursor == nil ? results.count : 0
        let limit = max(1, state.settings.pageSize)
        do {
            let data = try await core.discover(
                query: text, sources: discoverPlan.sources, libraries: discoverPlan.libraries,
                offset: offset, limit: limit, cursor: requestCursor)
            guard version == searchVersion else { return }
            let cleanItems = PrivacyFilterRules.filterItems(
                data.items, privateSourceIds: state.privateSourceIdSet)
            if append {
                let existing = Set(results.map(\.id))
                results.append(contentsOf: cleanItems.filter { !existing.contains($0.id) })
            } else {
                results = cleanItems
                if !text.isEmpty { remember(text) }
            }
            discoveryErrors = data.errors
            if let meta = data.meta {
                lastMeta = meta
                coverageText = meta.coverageText(stalled: false)
            }
            nextCursor = data.nextCursor
            more = data.more && !data.items.isEmpty
            errorText = nil
            if !append, data.meta?.indexing == true, !text.isEmpty {
                scheduleIndexRefresh(query: text, version: version, previousIndexed: data.meta?.indexedCount)
            }
        } catch {
            guard version == searchVersion else { return }
            if !append {
                results = []
                discoveryErrors = []
                nextCursor = nil
                more = false
                errorText = error.localizedDescription
            }
        }
        guard version == searchVersion else { return }
        searched = true
    }

    private func scheduleIndexRefresh(query: String, version: Int, previousIndexed: Int?) {
        indexRefreshTask?.cancel()
        indexRefreshTask = Task {
            var prev = previousIndexed
            for _ in 0..<30 {
                try? await Task.sleep(nanoseconds: 1_200_000_000)
                guard !Task.isCancelled, version == searchVersion, let core = state.core else { return }
                let currentPlan = plan
                guard let discoverPlan = await resolvedDiscoverPlan(for: currentPlan) else { return }
                let limit = max(1, state.settings.pageSize)
                do {
                    let data = try await core.discover(
                        query: query, sources: discoverPlan.sources, libraries: discoverPlan.libraries,
                        offset: 0, limit: limit, cursor: nil)
                    guard !Task.isCancelled, version == searchVersion else { return }
                    let cleanItems = PrivacyFilterRules.filterItems(
                        data.items, privateSourceIds: state.privateSourceIdSet)
                    if !cleanItems.isEmpty {
                        results = cleanItems
                    }
                    discoveryErrors = data.errors
                    nextCursor = data.nextCursor
                    more = data.more && !data.items.isEmpty
                    guard let meta = data.meta else { return }
                    lastMeta = meta
                    let stalled = meta.indexing == true
                        && prev != nil && meta.indexedCount != nil
                        && (meta.indexedCount ?? 0) <= (prev ?? 0)
                    coverageText = meta.coverageText(stalled: stalled)
                    if meta.indexing != true || stalled { return }
                    prev = meta.indexedCount
                } catch {
                    guard !Task.isCancelled, version == searchVersion else { return }
                    coverageText = lastMeta?.coverageText(stalled: true)
                    return
                }
            }
            guard !Task.isCancelled, version == searchVersion else { return }
            coverageText = lastMeta?.coverageText(stalled: true)
        }
    }
}

private struct AggregateEditorRequest: Identifiable {
    let id = UUID()
    let aggregate: SearchAggregate?
}

/// 自定义聚合范围编辑器：只引用本机已存在的源 / 库，可保存或删除。
private struct ScopeAggregateEditor: View {
    @EnvironmentObject private var state: AppState
    @Environment(\.dismiss) private var dismiss

    let existing: SearchAggregate?
    let libraries: [ScopeLibrary]
    let shortcuts: [ScopeShortcut]
    let onSave: (SearchAggregate) -> Void
    let onDelete: (String) -> Void

    @State private var name: String
    @State private var members: [SearchScopeMember]

    init(existing: SearchAggregate?, libraries: [ScopeLibrary], shortcuts: [ScopeShortcut],
         onSave: @escaping (SearchAggregate) -> Void,
         onDelete: @escaping (String) -> Void) {
        self.existing = existing
        self.libraries = libraries
        self.shortcuts = shortcuts
        self.onSave = onSave
        self.onDelete = onDelete
        _name = State(initialValue: existing?.name ?? "")
        _members = State(initialValue: existing?.members ?? [])
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text(existing == nil ? "新建聚合范围" : "编辑聚合范围")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Spacer()
                Button(action: { dismiss() }) {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                        .frame(width: 26, height: 26)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .help("关闭")
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 14)
            Rectangle().fill(Theme.line).frame(height: 1)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    FieldLabel(text: "聚合名称")
                    InputField(placeholder: "例如：追番 / 电影合集", text: $name)
                    Text("只引用本机已存在的源与库，不复制数据，也不能嵌套聚合。")
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.faint)
                    ForEach(state.normalSources) { source in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(source.name)
                                .font(.system(size: Tokens.caption, weight: .semibold))
                                .foregroundStyle(Theme.text)
                            toggle(member: SearchScopeMember(sourceId: source.id, libraryId: nil,
                                                              title: "整个源"),
                                   label: "整个源 · \(source.name)")
                            ForEach(libraries.filter { $0.sourceId == source.id }) { library in
                                toggle(member: SearchScopeMember(sourceId: source.id,
                                                                 libraryId: library.libraryId,
                                                                 title: library.title),
                                       label: library.title + (library.cloud ? "（网盘）" : ""))
                            }
                        }
                        .padding(10)
                        .background(Theme.surfaceHover.opacity(0.4),
                                    in: RoundedRectangle(cornerRadius: Theme.radiusControl))
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 14)
            }
            .frame(maxHeight: 430)
            Rectangle().fill(Theme.line).frame(height: 1)
            HStack(spacing: 8) {
                if let existing {
                    Button("删除聚合", role: .destructive) {
                        onDelete(existing.id)
                        dismiss()
                    }
                    .buttonStyle(SecondaryButtonStyle())
                }
                Spacer()
                Button("取消") { dismiss() }
                    .buttonStyle(SecondaryButtonStyle())
                Button("保存") {
                    onSave(SearchAggregate(id: existing?.id ?? "", name: name,
                                           members: members))
                    dismiss()
                }
                .buttonStyle(PrimaryButtonStyle())
                .disabled(name.trimmingCharacters(in: .whitespaces).isEmpty || members.isEmpty)
            }
            .padding(16)
        }
        .frame(width: 560, height: 620)
        .background(Theme.surface)
    }

    private func toggle(member: SearchScopeMember, label: String) -> some View {
        let selected = members.contains {
            $0.sourceId == member.sourceId && ($0.libraryId ?? "") == (member.libraryId ?? "")
        }
        return Button {
            if selected {
                members.removeAll {
                    $0.sourceId == member.sourceId && ($0.libraryId ?? "") == (member.libraryId ?? "")
                }
            } else {
                members.append(member)
            }
        } label: {
            HStack(spacing: 8) {
                Image(systemName: selected ? "checkmark.square.fill" : "square")
                    .foregroundStyle(selected ? Theme.accentInk : Theme.muted)
                Text(label)
                    .font(.system(size: Tokens.control))
                    .foregroundStyle(Theme.text)
                    .lineLimit(1)
                Spacer()
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

/// 设置页分组：与 Windows 设置页的分段一一对应，每组是一批卡片。
/// 两端保持同名同序；平台专属参数只落在有它的那端。
enum SettingsSection: String, CaseIterable, Identifiable {
    case general
    case list
    case play
    case content
    case extras
    case trakt
    case about

    var id: String { rawValue }

    var title: String {
        switch self {
        case .general: return "通用"
        case .list: return "列表"
        case .play: return "播放"
        case .content: return "内容与同步"
        case .extras: return "弹幕 / 字幕"
        case .trakt: return "Trakt"
        case .about: return "关于"
        }
    }
}

/// 「设置」页：按分组摆放的偏好与核心信息。
struct SettingsPage: View {
    @EnvironmentObject private var state: AppState

    /// 更新检查结果；nil = 还没查过。
    @State private var updateState: UpdateChecker.Result?
    @State private var checkingUpdate = false
    /// 应用内更新的进度（设置页点「立即更新」后显示在状态行里）。
    @ObservedObject private var installer = UpdateInstaller.shared

    /// 外观（跟随系统 / 深色 / 浅色）：存 UserDefaults，切换立刻生效。
    @AppStorage(Appearance.defaultsKey) private var appearanceRaw = Appearance.system.rawValue

    /// 主题色改动后 +1，强制色块行重建（选中态靠打勾，不绑 @AppStorage）。
    @State private var accentRevision = 0

    /// 字幕样式落盘防抖：拖动 / 方向键改值只改内存，停手 400ms 再写。
    @State private var subtitleSaveTask: Task<Void, Never>?
    @State private var subtitleStyleDirty = false
    @State private var showScrapePrefs = false

    /// 当前分组。自检：`DVPLAYER_SETTINGS_TAB=about` 等直接落到对应分组。
    @State private var section: SettingsSection = {
        let raw = ProcessInfo.processInfo.environment["DVPLAYER_SETTINGS_TAB"] ?? ""
        return SettingsSection(rawValue: raw) ?? .general
    }()

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            PageTitle(text: "设置")
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 20)

            sectionTabs
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 14)

            PageScroll {
                VStack(alignment: .leading, spacing: 16) {
                    sectionContent

                    Spacer(minLength: 20)
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, Theme.pageMargin)
                .padding(.top, 20)
                .padding(.bottom, 32)
                .frame(maxWidth: 880, alignment: .leading)
            }
        }
        .onChange(of: state.settings.resumePlayback) { _ in state.settings.save() }
        .onChange(of: state.settings.libraryShuffle) { _ in state.settings.save() }
        .onChange(of: state.settings.prefetchNextEpisode) { _ in state.settings.save() }
        .onChange(of: state.settings.showResolution) { _ in state.settings.save() }
        .onChange(of: state.settings.autoConnect) { _ in state.settings.save() }
        .onChange(of: state.settings.startPage) { _ in state.settings.save() }
        .onChange(of: state.settings.disableCrossSource) { _ in state.settings.save() }
        .onChange(of: state.settings.bufferSizeMb) { _ in state.settings.save() }
        .onChange(of: state.settings.hdrPeakNits) { _ in state.settings.save() }
        .onChange(of: state.settings.playerVolume) { _ in state.settings.save() }
        // 进设置页自动查一次（有 10 分钟缓存，切页面不会反复打接口）。
        .task {
            if updateState == nil {
                await checkUpdates(force: false)
            }
        }
        // 离开设置页：还没等到防抖的样式改动立刻写掉。
        .onDisappear { flushSubtitleStyleSave() }
        .sheet(isPresented: $showScrapePrefs) {
            CatalogScrapePreferencesSheet(libraryId: nil)
                .environmentObject(state)
        }
        // 外部跳转（侧栏「可更新」等）：指定了分组就进页面后直接落过去。
        .onAppear {
            if let request = state.settingsSectionRequest,
               let wanted = SettingsSection(rawValue: request) {
                section = wanted
            }
            state.settingsSectionRequest = nil
        }
    }

    // MARK: - 分组切换

    /// 分组标签行：容器垫一档浅灰、选中块主题色淡底，和每日推荐页的分栏同一套。
    private var sectionTabs: some View {
        HStack(spacing: 2) {
            ForEach(SettingsSection.allCases) { item in
                Button {
                    section = item
                } label: {
                    Text(item.title)
                        .font(.system(size: 13.5,
                                      weight: section == item ? .semibold : .regular))
                        .foregroundStyle(section == item ? Theme.accentInk : Theme.muted)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 6)
                        .background(
                            RoundedRectangle(cornerRadius: 9)
                                .fill(section == item ? Theme.accentSoft : .clear)
                        )
                }
                .buttonStyle(.plain)
            }
        }
        .padding(2)
        .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 9))
    }

    @ViewBuilder
    private var sectionContent: some View {
        switch section {
        case .general:
            appearanceCard
            launchCard
            serversCard
        case .list:
            libraryCard
        case .play:
            playerCard
            progressWritebackCard
        case .content:
            scrapeSettingsCard
            DailySettingsCard()
            SyncSettingsCard()
            searchScopeCard
        case .extras:
            subtitleStyleCard
            SurfaceCard() {
                DanmakuSettingsCard()
            }
            onlineSubtitlesCard
        case .trakt:
            TraktSettingsCard()
        case .about:
            aboutCard
        }
    }

    // MARK: - 通用

    /// 通用 → 外观。
    private var appearanceCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "外观")

                Text("跟随系统，或固定深色 / 浅色。播放窗始终深色——视频是暗场，"
                     + "浅色界面不该让控制条变白。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                // 不用系统分段控件：浅色下它的选中块是白/浅灰，
                // 和卡片底几乎融在一起，看着像禁用。这里和媒体库顶栏
                // 的分段同一套：容器亮一档，选中块用琥珀淡底 + 深琥珀字。
                HStack(spacing: 2) {
                    ForEach(Appearance.allCases) { mode in
                        Button {
                            appearanceRaw = mode.rawValue
                            mode.apply()
                        } label: {
                            Text(mode.title)
                                .font(.system(size: Tokens.control,
                                              weight: appearanceRaw == mode.rawValue
                                                  ? .semibold : .regular))
                                .foregroundStyle(appearanceRaw == mode.rawValue
                                                 ? Theme.accentInk : Theme.muted)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(
                                    RoundedRectangle(cornerRadius: Theme.radiusControl)
                                        .fill(appearanceRaw == mode.rawValue
                                              ? Theme.accentSoft : .clear)
                                )
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(2)
                .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: Theme.radiusControl))

                HStack(spacing: 10) {
                    Text("主题色")
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.muted)

                    HStack(spacing: 2) {
                        ForEach(AccentTheme.allCases) { theme in
                            presetSwatch(theme)
                        }
                    }
                    // 打勾读的是 UserDefaults，不经过 SwiftUI 的绑定；
                    // 重建这一行让勾跟着当前色走。`.id` 只套色块，
                    // 别把系统取色器一起重建——正在拖色时弹层会被关掉。
                    .id(accentRevision)

                    Rectangle()
                        .fill(Theme.line)
                        .frame(width: 1, height: 16)
                        .padding(.leading, 4)

                    // 自定义：系统取色器，选完立刻生效。
                    Text("自定义")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)

                    ColorPicker("自定义主题色",
                                selection: customAccent,
                                supportsOpacity: false)
                        .labelsHidden()
                        .controlSize(.small)
                        .help("自定义主题色")
                }
            }
        }
    }

    /// 通用 → 启动：自动连接与启动落地页。
    private var launchCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "启动")

                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("启动时自动连接")
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.text)
                        Text("打开 DV Player 后连接所有已配置的服务器")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.faint)
                    }
                    Spacer()
                    Toggle("", isOn: $state.settings.autoConnect)
                        .labelsHidden()
                        .toggleStyle(DvSwitchStyle())
                }

                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("打开时显示")
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.text)
                        Text("启动后先看到哪一页")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.faint)
                    }
                    Spacer()
                    ThemedMenu(
                        options: [
                            ThemedMenuOption(value: "sources", label: "服务器"),
                            ThemedMenuOption(value: "daily", label: "每日推荐"),
                            ThemedMenuOption(value: "records", label: "记录"),
                            ThemedMenuOption(value: "search", label: "搜索"),
                            ThemedMenuOption(value: "lastLibrary", label: "上次打开的媒体库"),
                        ],
                        selection: $state.settings.startPage,
                        width: 160)
                }
            }
        }
    }

    /// 通用 → 服务器：连接情况摘要 + 管理入口（源列表本身在「服务器」页维护）。
    private var serversCard: some View {
        SurfaceCard() {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 3) {
                    SectionTitle(text: "服务器")
                    Text(sourceSummaryText)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                }
                Spacer()
                Button("管理服务器") {
                    state.page = .sources
                }
                .buttonStyle(SecondaryButtonStyle())
            }
        }
    }

    /// 服务器卡摘要，与 Windows「服务器」卡同一口径。
    private var sourceSummaryText: String {
        let total = state.normalSources.count
        let ok = state.normalConnections.filter(\.ok).count
        if total == 0 {
            return "还没有配置媒体源"
        }
        return ok == total
            ? "\(total) 个源，全部已连接"
            : "\(total) 个源，\(ok) 个已连接"
    }

    // MARK: - 列表

    /// 列表 → 媒体库：卡片显示选项。
    private var libraryCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "媒体库")

                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("显示分辨率角标")
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.text)
                        Text("在卡片右上角标出 1080P / 4K")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.faint)
                    }
                    Spacer()
                    Toggle("", isOn: $state.settings.showResolution)
                        .labelsHidden()
                        .toggleStyle(DvSwitchStyle())
                }
            }
        }
    }

    // MARK: - 播放

    /// 播放 → 播放器。
    private var playerCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "播放器")

                Toggle("从上次位置继续", isOn: $state.settings.resumePlayback)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                    .toggleStyle(DvSwitchStyle())

                Toggle("预加载下一集", isOn: $state.settings.prefetchNextEpisode)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                    .toggleStyle(DvSwitchStyle())
                    .help("本集快播完时提前取好下一集的地址并预热连接，连播时衔接更快")

                Toggle("媒体库随机播放", isOn: $state.settings.libraryShuffle)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                    .toggleStyle(DvSwitchStyle())
                    .help("开了首页库封面右下角出随机播放按钮，点一下从库里随机挑一条直接起播")

                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text("缓冲大小")
                            .font(.system(size: 14))
                            .foregroundStyle(Theme.text)
                        Text("mpv 最多预读多少；默认 512 MB，原盘可以调到 2 GB / 4 GB")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.faint)
                    }
                    Spacer()
                    ThemedMenu(
                        options: [
                            ThemedMenuOption(value: 256, label: "256 MB"),
                            ThemedMenuOption(value: 512, label: "512 MB"),
                            ThemedMenuOption(value: 1024, label: "1 GB"),
                            ThemedMenuOption(value: 2048, label: "2 GB"),
                            ThemedMenuOption(value: 4096, label: "4 GB"),
                        ],
                        selection: Binding(
                            get: { state.settings.bufferSizeMb ?? 512 },
                            set: { state.settings.bufferSizeMb = $0 }),
                        width: 160)
                }

                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("默认音量")
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                            Text("新打开的播放从这里开始；在播放窗口里调音量也会存回这里。")
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        Spacer()
                        Text(playerVolumeText)
                            .font(.system(size: 12.5, design: .monospaced))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: true, vertical: false)
                            .frame(width: 54, alignment: .trailing)
                    }

                    ThemedSlider(value: playerVolumeBinding, in: 0...100, step: 1)
                }

                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("HDR 亮度参考")
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                            Text("HDR 片转 SDR 时的目标白点。默认自动（100 nit）。"
                                 + "觉得 HDR 片偏暗就把数值调小（画面更亮），偏亮就调大；"
                                 + "SDR 内容不受影响。")
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        Spacer()
                        Toggle("自动", isOn: hdrPeakAuto)
                            .toggleStyle(DvSwitchStyle())
                            .font(.system(size: 12.5))
                            // 样式里的 Spacer 会把标签撑到整行左边，
                            // 这里只想要紧凑的「自动 + 开关」。
                            .fixedSize()
                    }

                    HStack(spacing: 10) {
                        ThemedSlider(value: hdrPeakSlider, in: 60...200, step: 5,
                                     onEditingChanged: { editing in
                                         if !editing { applyHdrPeakToPlayer() }
                                     },
                                     isEnabled: !hdrPeakAuto.wrappedValue)
                        Text(hdrPeakText)
                            .font(.system(size: 12.5, design: .monospaced))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: true, vertical: false)
                            .frame(width: 104, alignment: .trailing)
                    }
                }
            }
        }
    }

    /// 播放 → 进度回写：只作说明——回写是核心行为，没有开关。
    private var progressWritebackCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "进度回写")
                Text("播放中每 10 秒把位置写回源，关闭播放器时再写一次。飞牛与 Emby 各自用自己的接口。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    // MARK: - 内容与同步

    /// 内容与同步 → 刮削设置：TMDB 连接与全局刮削偏好。
    private var scrapeSettingsCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "刮削设置")
                Text("网盘媒体库与每日推荐共用 TMDB 连接。只在启用联网刮削时发送片名、年份或作品 ID。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "TMDB API Key（可选）")
                    SecretInputField(placeholder: "留空则只显示豆瓣热门",
                                     text: tmdbKeyBinding)
                    Text("在 themoviedb.org 免费申请 v3 API Key。填了才会显示 TMDB 趋势榜。")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }

                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "TMDB 代理（可选）")
                    InputField(placeholder: "http://127.0.0.1:7897",
                               text: textBinding(\.tmdbProxy))
                    Text("留空表示直连。只影响 TMDB 的 API 和海报，豆瓣 / MoviePilot 不走。")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                        .fixedSize(horizontal: false, vertical: true)
                }

                HStack(spacing: 10) {
                    Button("自动刮削与图片偏好…") { showScrapePrefs = true }
                        .buttonStyle(SecondaryButtonStyle())
                    Text("自动刮削、语言、海报尺寸与读取范围")
                        .font(.system(size: Tokens.caption))
                        .foregroundStyle(Theme.faint)
                }
            }
        }
    }

    /// 内容与同步 → 搜索范围：全局搜索的聚合范围（搜索页的范围菜单里也能切）。
    private var searchScopeCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "搜索范围")
                Toggle("关闭跨源聚合搜索", isOn: $state.settings.disableCrossSource)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                    .toggleStyle(DvSwitchStyle())
                    .help("关闭后全局搜索只查一个源，聚合与「全部」不再跨源；单源与单库范围仍可用")
                Text("搜索页范围的库清单同时来自服务端库与网盘自建媒体库；聚合范围只存本机引用。")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    /// TMDB Key 填 / 清空时重抓一次：当天缓存里可能只有豆瓣，
    /// 不重抓的话用户回到推荐页会以为 Key 没生效。
    private var tmdbKeyBinding: Binding<String> {
        Binding(
            get: { state.settings.tmdbApiKey ?? "" },
            set: { value in
                let old = (state.settings.tmdbApiKey ?? "")
                    .trimmingCharacters(in: .whitespacesAndNewlines)
                let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
                state.settings.tmdbApiKey = trimmed.isEmpty ? nil : trimmed
                state.settings.save()
                SyncAutoRunner.scheduleLocalChange(state: state)

                if old.isEmpty != trimmed.isEmpty {
                    DailyStore.shared.refresh(core: state.core,
                                              settings: state.settings,
                                              force: true)
                }
            })
    }

    // MARK: - 弹幕 / 字幕

    /// 弹幕 / 字幕 → 字幕样式。
    private var subtitleStyleCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "字幕样式")
                Text("预设只改描边 / 阴影；字体、字号、粗体和透明度会保留。"
                     + "位置 0 在最上、100 在底部（默认）。"
                     + "内嵌 ASS 默认尊重脚本样式，打开「覆盖 ASS 样式」后才套用下面设置。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                HStack(spacing: 8) {
                    Text("预设")
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.text)
                    Spacer()
                    HStack(spacing: 6) {
                        ForEach(SubtitlePreset.allCases, id: \.self) { preset in
                            subtitlePresetChip(preset)
                        }
                    }
                }

                HStack(spacing: 12) {
                    Text("字体")
                        .font(.system(size: 14))
                        .foregroundStyle(Theme.text)
                    Spacer()
                    ThemedMenu(
                        options: SubtitleStyle.fontOptions.map {
                            ThemedMenuOption(value: $0.id, label: $0.label)
                        },
                        selection: subtitleFontBinding,
                        width: 160)
                }

                Toggle("粗体", isOn: subtitleBoldBinding)
                    .toggleStyle(DvSwitchStyle())
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)

                subtitleSlider(
                    title: "字号",
                    value: subtitleSizeBinding,
                    range: SubtitleStyle.sizeRange, step: 0.05,
                    valueText: "\(Int((subtitleSizeBinding.wrappedValue * 100).rounded()))%")

                subtitleSlider(
                    title: "不透明度",
                    value: subtitleOpacityBinding,
                    range: SubtitleStyle.opacityRange, step: 0.05,
                    valueText: "\(Int((subtitleOpacityBinding.wrappedValue * 100).rounded()))%")

                subtitleSlider(
                    title: "主字幕位置",
                    value: subtitlePositionBinding,
                    range: SubtitleStyle.positionRange, step: 1,
                    valueText: "\(Int(subtitlePositionBinding.wrappedValue.rounded()))")

                SettingsDivider()

                Text("描边")
                    .font(.system(size: Tokens.caption, weight: .semibold))
                    .foregroundStyle(Theme.text)

                subtitleSlider(
                    title: "描边大小",
                    value: subtitleOutlineSizeBinding,
                    range: SubtitleStyle.outlineSizeRange, step: 0.25,
                    valueText: subtitleDecimalText(subtitleOutlineSizeBinding.wrappedValue))

                subtitleColorRow(
                    title: "描边颜色",
                    colors: SubtitlePalette.outline,
                    selected: subtitleOutlineColorBinding.wrappedValue,
                    pick: { subtitleOutlineColorBinding.wrappedValue = $0 })

                SettingsDivider()

                Text("阴影")
                    .font(.system(size: Tokens.caption, weight: .semibold))
                    .foregroundStyle(Theme.text)

                subtitleSlider(
                    title: "阴影位置",
                    value: subtitleShadowOffsetBinding,
                    range: SubtitleStyle.shadowOffsetRange, step: 0.5,
                    valueText: subtitleDecimalText(subtitleShadowOffsetBinding.wrappedValue))

                subtitleSlider(
                    title: "阴影柔和度",
                    value: subtitleShadowSizeBinding,
                    range: SubtitleStyle.shadowSizeRange, step: 0.5,
                    valueText: subtitleDecimalText(subtitleShadowSizeBinding.wrappedValue))

                subtitleColorRow(
                    title: "阴影颜色",
                    colors: SubtitlePalette.shadow,
                    selected: subtitleShadowColorBinding.wrappedValue,
                    pick: { subtitleShadowColorBinding.wrappedValue = $0 })

                Toggle("覆盖 ASS 样式", isOn: subtitleAssOverrideBinding)
                    .toggleStyle(DvSwitchStyle())
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                Text("关闭时只缩放内嵌 ASS；打开后字体、粗体、颜色、描边和阴影也会强制套用，"
                     + "少数复杂特效字幕可能变形。")
                    .font(.system(size: Tokens.caption))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                SettingsDivider()

                Text("辅字幕")
                    .font(.system(size: Tokens.caption, weight: .semibold))
                    .foregroundStyle(Theme.text)

                subtitleSlider(
                    title: "辅字幕字号",
                    value: secondarySubtitleRatioBinding,
                    range: SubtitleStyle.secondaryRatioRange, step: 0.05,
                    valueText: "\(Int((secondarySubtitleRatioBinding.wrappedValue * 100).rounded()))%")

                subtitleSlider(
                    title: "辅字幕位置",
                    value: secondarySubtitlePositionBinding,
                    range: SubtitleStyle.positionRange, step: 1,
                    valueText: "\(Int(secondarySubtitlePositionBinding.wrappedValue.rounded()))")

                HStack {
                    Spacer()
                    Button("恢复默认") { resetSubtitleStyle() }
                        .buttonStyle(.plain)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.accentInk)
                }
            }
        }
    }

    /// 弹幕 / 字幕 → 在线字幕。
    private var onlineSubtitlesCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "在线字幕（OpenSubtitles）")
                Text("注册 OpenSubtitles 后就能拿到 API Key；用户名 / 密码可以不填，"
                     + "填了下载更稳。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "API Key")
                    SecretInputField(placeholder: "OpenSubtitles API Key",
                                     text: textBinding(\.openSubtitlesApiKey))
                }

                HStack(alignment: .top, spacing: 12) {
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: "用户名（可选）")
                        InputField(placeholder: "用户名",
                                   text: textBinding(\.openSubtitlesUsername))
                    }
                    VStack(alignment: .leading, spacing: 6) {
                        FieldLabel(text: "密码（可选）")
                        SecretInputField(placeholder: "密码",
                                         text: textBinding(\.openSubtitlesPassword))
                    }
                }

                VStack(alignment: .leading, spacing: 6) {
                    FieldLabel(text: "搜索语言（逗号分隔）")
                    InputField(placeholder: "zh-cn,zh-tw,en",
                               text: textBinding(\.subtitleLanguages))
                }

                Text(subtitleHint)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
    }

    // MARK: - 关于

    /// 关于 → 版本。
    private var aboutCard: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "版本")

                KeyValueRow(key: "共享核心", value: state.coreVersion)
                KeyValueRow(key: "应用", value: "DV Player for macOS \(appVersion)")

                // 项目地址：点开默认浏览器，地址本身也完整显示。
                HStack(alignment: .top, spacing: 12) {
                    Text("项目")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                        .frame(width: 72, alignment: .leading)

                    Button {
                        NSWorkspace.shared.open(ProjectInfo.repoURL)
                    } label: {
                        Text("github.com/\(ProjectInfo.repo)")
                            .font(.system(size: 12.5))
                            .foregroundStyle(Theme.accentInk)
                            .underline()
                    }
                    .buttonStyle(.plain)
                    .help("在浏览器中打开项目主页")

                    Spacer(minLength: 0)
                }

                HStack(alignment: .top, spacing: 12) {
                    Text("下载加速")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                        .frame(width: 72, alignment: .leading)

                    VStack(alignment: .leading, spacing: 6) {
                        InputField(placeholder: UpdateProxy.defaultValue,
                                   text: githubProxyBinding)
                        Text("更新包下载走这个 GitHub 加速代理；留空则直连。")
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                }

                HStack(alignment: .center, spacing: 12) {
                    Text("更新")
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.faint)
                        .frame(width: 72, alignment: .leading)

                    HStack(spacing: 7) {
                        if installer.phase == .downloading, let fraction = installer.fraction {
                            // 下载阶段有真实进度：显示确定进度条。
                            ProgressView(value: fraction)
                                .frame(width: 72)
                                .tint(Theme.accent)
                        } else if checkingUpdate || installerBusy {
                            // 检查 / 安装阶段没有可换算的进度，保持不定量。
                            ProgressView()
                                .controlSize(.small)
                                .tint(Theme.accentInk)
                        }
                        Text(updateText)
                            .font(.system(size: 12.5))
                            .foregroundStyle(updateTextColor)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    Spacer(minLength: 0)

                    Button(updateButtonTitle) {
                        if availableAsset != nil {
                            Task { @MainActor in await startInAppUpdate() }
                        } else if case .available(_, let url, _, _) = updateState {
                            NSWorkspace.shared.open(url)
                        } else {
                            Task { @MainActor in await checkUpdates(force: true) }
                        }
                    }
                    .buttonStyle(SecondaryButtonStyle())
                    .disabled(checkingUpdate || installerBusy)
                }

                KeyValueRow(key: "配置",
                            value: AppSettings.fileURL.path)
            }
        }
    }

    // MARK: - 主题色

    /// 一个预设色块：当前选中的打勾 + 外圈。
    private func presetSwatch(_ theme: AccentTheme) -> some View {
        // 自检时 DVPLAYER_ACCENT 覆盖了这次运行的颜色：打勾只跟它走，
        // 不能再把存储里那个预设也打上勾（否则一次两个勾）。
        let selected = AccentSettings.environmentOverride.map { $0 == theme.hex }
            ?? (AccentSettings.preset == theme)
        return Button {
            AccentSettings.selectPreset(theme)
            accentRevision += 1
            Theme.refreshWindows()
        } label: {
            Circle()
                .fill(Color(nsColor: theme.fill))
                .frame(width: 20, height: 20)
                .overlay {
                    if selected {
                        Image(systemName: "checkmark")
                            .font(.system(size: 9, weight: .bold))
                            .foregroundStyle(Color(nsColor: AccentPalette.onFill(theme.fill)))
                    }
                }
                .overlay(
                    Circle().stroke(Theme.text.opacity(selected ? 0.45 : 0), lineWidth: 1)
                )
                .padding(4)
        }
        .buttonStyle(.plain)
        .help(theme.title)
    }

    /// 自定义色的绑定：写回 UserDefaults 并重绘整窗。
    private var customAccent: Binding<Color> {
        Binding(
            get: { Color(nsColor: AccentSettings.effectiveFill) },
            set: { color in
                guard let ns = NSColor(color).usingColorSpace(.sRGB) else { return }
                let hex = UInt32((ns.redComponent * 255).rounded()) << 16
                    | UInt32((ns.greenComponent * 255).rounded()) << 8
                    | UInt32((ns.blueComponent * 255).rounded())
                AccentSettings.selectCustom(hex)
                accentRevision += 1
                Theme.refreshWindows()
            }
        )
    }

    // MARK: - 更新检查

    private var installerBusy: Bool {
        installer.phase == .downloading || installer.phase == .installing
    }

    /// 正在下载 / 安装的版本状态（只对当前查到的版本生效）。
    private var installerText: String? {
        guard let version = installer.version,
              case .available(let available, _, _, _) = updateState,
              available == version else { return nil }
        switch installer.phase {
        case .idle:
            return nil
        case .downloading:
            return "正在下载 v\(version) · \(installer.downloadDetail)"
        case .installing:
            return "正在安装，完成后会自动重启…"
        case .done:
            return "更新完成，正在重启…"
        case .failed(let message):
            return message
        }
    }

    /// 当前版本有没有附上本机架构的安装包（有才能应用内更新）。
    private var availableAsset: URL? {
        if case .available(_, _, let asset, _) = updateState {
            return asset?.url
        }
        return nil
    }

    private var updateText: String {
        if let installerText {
            return installerText
        }
        if checkingUpdate {
            return "正在检查…"
        }
        guard let updateState else {
            return "还没有检查过"
        }
        switch updateState {
        case .upToDate(let current):
            return "已是最新版本（v\(current)）"
        case .available(let version, _, let asset, _):
            return asset == nil
                ? "发现新版本 v\(version)（没有可用的本机安装包，请自己下载）"
                : "发现新版本 v\(version)"
        case .noRelease:
            return "GitHub 上还没有发布版本"
        case .failed(let message):
            return message
        }
    }

    private var updateTextColor: Color {
        if case .failed = installer.phase, installerText != nil {
            return Theme.danger
        }
        guard !checkingUpdate, let updateState else {
            return Theme.faint
        }
        switch updateState {
        case .upToDate:
            return Theme.success
        case .available:
            return Theme.accentInk
        case .noRelease:
            return Theme.faint
        case .failed:
            return Theme.danger
        }
    }

    private var updateButtonTitle: String {
        if installerBusy {
            return "更新中…"
        }
        if checkingUpdate {
            return "检查中…"
        }
        if availableAsset != nil {
            return "立即更新"
        }
        if case .available = updateState {
            return "下载更新"
        }
        return updateState == nil ? "检查更新" : "重新检查"
    }

    @MainActor
    private func startInAppUpdate() async {
        if case .failed = installer.phase {
            installer.reset()
        }
        guard let update = state.availableUpdate else { return }
        await installer.install(update, proxy: state.settings.githubProxy)
    }

    @MainActor
    private func checkUpdates(force: Bool) async {
        guard !checkingUpdate else { return }
        checkingUpdate = true
        defer { checkingUpdate = false }

        let result = await UpdateChecker.shared.check(currentVersion: appVersion,
                                                      proxy: state.settings.githubProxy,
                                                      force: force)
        updateState = result
        // 侧栏左下角跟着变：这里查到的新版本也要提示，但不要弹启动卡片。
        state.applyUpdateCheck(result)
    }

    /// 代理可以手动清空（= 直连），所以空白存空串而不是 nil：
    /// 存 nil 会在下次加载时又被默认代理补回来。
    private var githubProxyBinding: Binding<String> {
        Binding(
            get: { state.settings.githubProxy ?? "" },
            set: { value in
                state.settings.githubProxy =
                    value.trimmingCharacters(in: .whitespacesAndNewlines)
                state.settings.save()
            })
    }

    // MARK: - 音量

    private var playerVolumeBinding: Binding<Double> {
        Binding(
            get: { Double(state.settings.playerVolume ?? 60) },
            set: { value in
                state.settings.playerVolume = Int(value.rounded())
                applyVolumeToPlayer()
            })
    }

    private var playerVolumeText: String {
        "\(state.settings.playerVolume ?? 60)%"
    }

    /// 播放窗还开着就立刻跟着变，不用等下一次播放。
    private func applyVolumeToPlayer() {
        guard let session = PlayerLauncher.shared.current else { return }
        session.setVolume(Double(state.settings.playerVolume ?? 60),
                          revealChrome: false, unmute: false)
    }

    // MARK: - 字幕样式

    private var currentSubtitleStyle: SubtitleStyle {
        state.settings.effectiveSubtitleStyle
    }

    /// 改一项样式：写回嵌套对象、推给正在播的播放器、400ms 后落盘。
    private func mutateSubtitleStyle(_ body: (inout SubtitleStyle) -> Void) {
        var style = currentSubtitleStyle
        body(&style)
        state.settings.subtitleStyle = style.normalized()
        PlayerLauncher.shared.current?.applyPerItemSubtitleStyle()
        scheduleSubtitleStyleSave()
    }

    private func subtitleStyleBinding(_ keyPath: WritableKeyPath<SubtitleStyle, Double>) -> Binding<Double> {
        Binding(
            get: { currentSubtitleStyle[keyPath: keyPath] },
            set: { value in mutateSubtitleStyle { $0[keyPath: keyPath] = value } })
    }

    private func subtitleStyleBinding(_ keyPath: WritableKeyPath<SubtitleStyle, String>) -> Binding<String> {
        Binding(
            get: { currentSubtitleStyle[keyPath: keyPath] },
            set: { value in mutateSubtitleStyle { $0[keyPath: keyPath] = value } })
    }

    private func subtitleStyleBinding(_ keyPath: WritableKeyPath<SubtitleStyle, Bool>) -> Binding<Bool> {
        Binding(
            get: { currentSubtitleStyle[keyPath: keyPath] },
            set: { value in mutateSubtitleStyle { $0[keyPath: keyPath] = value } })
    }

    private var subtitleSizeBinding: Binding<Double> { subtitleStyleBinding(\.size) }
    private var subtitleOpacityBinding: Binding<Double> { subtitleStyleBinding(\.opacity) }
    private var subtitlePositionBinding: Binding<Double> { subtitleStyleBinding(\.position) }
    private var subtitleFontBinding: Binding<String> { subtitleStyleBinding(\.font) }
    private var subtitleBoldBinding: Binding<Bool> { subtitleStyleBinding(\.bold) }
    private var subtitleOutlineSizeBinding: Binding<Double> { subtitleStyleBinding(\.outlineSize) }
    private var subtitleOutlineColorBinding: Binding<String> { subtitleStyleBinding(\.outlineColor) }
    private var subtitleShadowOffsetBinding: Binding<Double> { subtitleStyleBinding(\.shadowOffset) }
    private var subtitleShadowSizeBinding: Binding<Double> { subtitleStyleBinding(\.shadowSize) }
    private var subtitleShadowColorBinding: Binding<String> { subtitleStyleBinding(\.shadowColor) }
    private var subtitleAssOverrideBinding: Binding<Bool> { subtitleStyleBinding(\.assOverride) }
    private var secondarySubtitleRatioBinding: Binding<Double> { subtitleStyleBinding(\.secondaryRatio) }
    private var secondarySubtitlePositionBinding: Binding<Double> { subtitleStyleBinding(\.secondaryPosition) }

    private func subtitlePresetChip(_ preset: SubtitlePreset) -> some View {
        let selected = currentSubtitleStyle.preset == preset
        return Button {
            mutateSubtitleStyle { $0 = $0.applying(preset) }
        } label: {
            Text(preset.label)
                .font(.system(size: 12.5, weight: selected ? .semibold : .regular))
                .foregroundStyle(selected ? Theme.accentInk : Theme.faint)
                .padding(.horizontal, 12)
                .padding(.vertical, 6)
                .background(selected ? Theme.accent.opacity(0.18) : Color.white.opacity(0.05),
                            in: RoundedRectangle(cornerRadius: Theme.radiusControl))
        }
        .buttonStyle(.plain)
    }

    private func subtitleColorRow(title: String, colors: [String], selected: String,
                                  pick: @escaping (String) -> Void) -> some View {
        HStack(spacing: 12) {
            Text(title)
                .font(.system(size: 14))
                .foregroundStyle(Theme.text)
            Spacer()
            HStack(spacing: 7) {
                ForEach(colors, id: \.self) { hex in
                    subtitleColorSwatch(hex, selected: hex == selected) { pick(hex) }
                }
            }
        }
    }

    private func subtitleColorSwatch(_ hex: String, selected: Bool,
                                     pick: @escaping () -> Void) -> some View {
        let color = SubtitleColor(hex: hex)
        let fill = color.map { Color(red: $0.red, green: $0.green, blue: $0.blue, opacity: $0.alpha) }
            ?? Theme.faint
        let luminance = color.map { 0.299 * $0.red + 0.587 * $0.green + 0.114 * $0.blue } ?? 1
        return Button(action: pick) {
            Circle()
                .fill(fill)
                .frame(width: 18, height: 18)
                .overlay {
                    Circle()
                        .strokeBorder(selected ? Theme.text.opacity(0.9) : Color.white.opacity(0.16),
                                      lineWidth: selected ? 1.5 : 1)
                }
                .overlay {
                    if selected {
                        Image(systemName: "checkmark")
                            .font(.system(size: 8, weight: .bold))
                            .foregroundStyle(luminance > 0.6 ? Color.black : Color.white)
                    }
                }
        }
        .buttonStyle(.plain)
    }

    private func subtitleDecimalText(_ value: Double) -> String {
        String(format: "%.1f", value)
    }

    /// 恢复默认：和播放页「字幕样式 → 恢复默认」一致。
    private func resetSubtitleStyle() {
        subtitleSaveTask?.cancel()
        subtitleSaveTask = nil
        subtitleStyleDirty = false
        state.settings.subtitleStyle = SubtitleStyle()
        state.settings.save()
        // 设置页只改全局；当前影片若有按影片覆盖，继续以覆盖为准。
        PlayerLauncher.shared.current?.applyPerItemSubtitleStyle()
    }

    private func subtitleSlider(title: String, value: Binding<Double>,
                                range: ClosedRange<Double>, step: Double,
                                valueText: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(title)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                Spacer()
                Text(valueText)
                    .font(.system(size: 12.5, design: .monospaced))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: true, vertical: false)
                    .frame(width: 54, alignment: .trailing)
            }
            ThemedSlider(value: value, in: range, step: step)
        }
    }

    /// 改字幕样式后 400ms 落盘：拖动时的连续刻度合并成一次写，
    /// 也覆盖方向键这类不经过 `onEditingChanged` 的输入。
    private func scheduleSubtitleStyleSave() {
        subtitleStyleDirty = true
        subtitleSaveTask?.cancel()
        subtitleSaveTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            subtitleStyleDirty = false
            state.settings.save()
        }
    }

    /// 离开设置页：还没等到防抖的改动立刻写掉。
    private func flushSubtitleStyleSave() {
        subtitleSaveTask?.cancel()
        subtitleSaveTask = nil
        guard subtitleStyleDirty else { return }
        subtitleStyleDirty = false
        state.settings.save()
    }

    // MARK: - HDR 亮度参考

    /// 0 / nil = 自动（100 nit）。
    private var hdrPeakAuto: Binding<Bool> {
        Binding(
            get: { (state.settings.hdrPeakNits ?? 0) <= 0 },
            set: { auto in
                if auto {
                    state.settings.hdrPeakNits = 0
                } else if (state.settings.hdrPeakNits ?? 0) <= 0 {
                    state.settings.hdrPeakNits = 100
                }
                DispatchQueue.main.async { applyHdrPeakToPlayer() }
            })
    }

    private var hdrPeakSlider: Binding<Double> {
        Binding(
            get: { Double(state.settings.hdrPeakNits ?? 100) },
            set: { state.settings.hdrPeakNits = Int($0.rounded()) })
    }

    private var hdrPeakText: String {
        let nits = state.settings.hdrPeakNits ?? 0
        return nits > 0 ? "\(nits) nit" : "100 nit（自动）"
    }

    /// 设置页改动时，如果播放窗还开着就同步过去（不用等下一次播放）。
    private func applyHdrPeakToPlayer() {
        guard let session = PlayerLauncher.shared.current else { return }
        session.setHdrPeakNits(state.settings.hdrPeakNits ?? 0)
    }

    // MARK: - 弹幕 / 字幕凭据

    /// 版本号统一由 `AppState` 提供（侧栏更新提示用的是同一个值）。
    private var appVersion: String { state.appVersion }

    private var subtitleHint: String {
        (state.settings.openSubtitlesApiKey ?? "").isEmpty
            ? "还没填 API Key：字幕搜索会提示缺什么，不会联网。"
            : "已配置：播放页「更多 → 搜索字幕」会按当前剧集与语言去搜。"
    }

    /// 文本框：边输入边写回 settings.json，清空就当作没填。
    private func textBinding(_ keyPath: WritableKeyPath<AppSettings, String?>) -> Binding<String> {
        Binding(
            get: { state.settings[keyPath: keyPath] ?? "" },
            set: { value in
                state.settings[keyPath: keyPath] = value.isEmpty ? nil : value
                state.settings.save()
                SyncAutoRunner.scheduleLocalChange(state: state)
            })
    }

    private func boolBinding(_ keyPath: WritableKeyPath<AppSettings, Bool?>) -> Binding<Bool> {
        Binding(
            get: { state.settings[keyPath: keyPath] ?? false },
            set: { value in
                state.settings[keyPath: keyPath] = value
                state.settings.save()
            })
    }
}

private struct KeyValueRow: View {
    let key: String
    let value: String

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Text(key)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .frame(width: 72, alignment: .leading)

            Text(value)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.muted)
                .textSelection(.enabled)
                .lineLimit(2)

            Spacer(minLength: 0)
        }
    }
}
