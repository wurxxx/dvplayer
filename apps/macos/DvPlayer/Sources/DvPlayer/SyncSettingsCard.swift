import SwiftUI
import DvCore

/// 设置页「WebDAV 同步」卡：远端、口令、同步项清单。
///
/// 清单只存本机；核心按勾选项过滤分区，未勾选的远端数据原样保留。
/// 刮削缓存和进度文件通过核心导出/应用，服务器配置由本视图做映射。
struct SyncSettingsCard: View {
    @EnvironmentObject private var state: AppState

    @State private var remoteURL = ""
    @State private var username = ""
    @State private var password = ""
    @State private var passphrase = ""
    @State private var newPassphrase = ""
    @State private var categories: Set<String> = []
    @State private var allowHttp = false
    @State private var refreshMinutes = 5
    @State private var busy = false
    @State private var status: String?
    @State private var statusIsError = false
    @State private var scrapeBytes: Int64 = 0
    @State private var scrapeItems = 0

    var body: some View {
        SurfaceCard() {
            VStack(alignment: .leading, spacing: Tokens.rowGap) {
                SectionTitle(text: "WebDAV 同步")

                Text("把本机数据同步到 WebDAV。口令只在本机使用；清单和状态不同步。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                Grid(alignment: .leading, horizontalSpacing: 12, verticalSpacing: 8) {
                    GridRow {
                        Text("地址").font(.system(size: Tokens.caption)).foregroundStyle(Theme.muted)
                        InputField(placeholder: "https://dav.example.com/remote.php/dav/files/me",
                                   text: $remoteURL)
                    }
                    GridRow {
                        Text("用户名").font(.system(size: Tokens.caption)).foregroundStyle(Theme.muted)
                        InputField(placeholder: "WebDAV 用户名", text: $username)
                    }
                    GridRow {
                        Text("密码").font(.system(size: Tokens.caption)).foregroundStyle(Theme.muted)
                        SecretInputField(placeholder: "WebDAV 密码", text: $password)
                    }
                    GridRow {
                        Text("同步口令").font(.system(size: Tokens.caption)).foregroundStyle(Theme.muted)
                        SecretInputField(placeholder: "至少 8 位，所有设备一致", text: $passphrase)
                    }
                    GridRow {
                        Text("新口令").font(.system(size: Tokens.caption)).foregroundStyle(Theme.muted)
                        SecretInputField(placeholder: "留空不修改；填写后点「更新口令」", text: $newPassphrase)
                    }
                }

                Toggle(isOn: $allowHttp) {
                    VStack(alignment: .leading, spacing: 2) {
                        Text("允许明文 HTTP 连接")
                            .font(.system(size: 13.5))
                            .foregroundStyle(Theme.text)
                        Text("不安全，仅限局域网 / 自建环境")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                    }
                }
                .toggleStyle(DvSwitchStyle())

                SettingsDivider()

                VStack(alignment: .leading, spacing: 8) {
                    Text("同步哪些数据")
                        .font(.system(size: Tokens.caption, weight: .semibold))
                        .foregroundStyle(Theme.text)

                    ForEach(SyncCatalog.categories) { category in
                        Toggle(isOn: Binding(
                            get: { categories.contains(category.id) },
                            set: { on in
                                if on { categories.insert(category.id) }
                                else { categories.remove(category.id) }
                            }
                        )) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(category.title)
                                    .font(.system(size: 13.5))
                                    .foregroundStyle(Theme.text)
                                Text(category.detail)
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(category.risky ? Theme.accent : Theme.faint)
                            }
                        }
                        .toggleStyle(DvSwitchStyle())
                    }

                    HStack(spacing: 12) {
                        Text("自动刷新")
                            .font(.system(size: 13.5))
                            .foregroundStyle(Theme.text)
                        ThemedMenu(
                            options: [
                                ThemedMenuOption(value: 0, label: "仅打开时"),
                                ThemedMenuOption(value: 5, label: "每 5 分钟"),
                                ThemedMenuOption(value: 2, label: "每 2 分钟"),
                                ThemedMenuOption(value: 1, label: "每 1 分钟"),
                            ],
                            selection: $refreshMinutes,
                            width: 150)
                    }
                    Text("WebDAV 挂在网盘后面时建议保持“仅打开时”或 5 分钟，减少读取风控。")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                    if categories.contains("scrapes") {
                        Text("刮削缓存：\(scrapeItems) 条 · \(byteText(scrapeBytes))")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                    }
                }

                HStack(spacing: 10) {
                    Button(busy ? "同步中…" : "立即同步") { runSync() }
                        .buttonStyle(PrimaryButtonStyle())
                        .disabled(busy || remoteURL.isEmpty || passphrase.count < 8 || categories.isEmpty)

                    Button("测试连接") { test() }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(busy || remoteURL.isEmpty)

                    Button("更新口令") { changePassphrase() }
                        .buttonStyle(SecondaryButtonStyle())
                        .disabled(busy || remoteURL.isEmpty || passphrase.count < 8 || newPassphrase.count < 8)

                    Spacer()

                    if let status {
                        Text(status)
                            .font(.system(size: Tokens.caption))
                            .foregroundStyle(statusIsError ? Theme.accent : Theme.faint)
                            .lineLimit(2)
                    }
                }
            }
        }
        .onAppear(perform: load)
    }

    private func load() {
        remoteURL = state.settings.syncRemoteUrl ?? ""
        username = state.settings.syncUsername ?? ""
        password = state.settings.syncPassword ?? ""
        passphrase = state.settings.syncPassphrase ?? ""
        let stored = Set(state.settings.syncCategories ?? SyncCatalog.defaults)
        let known = Set(SyncCatalog.categories.map(\.id))
        if stored.isSubset(of: known) {
            categories = stored
        } else {
            var mapped = Set<String>()
            if stored.contains("servers") || stored.contains("strm") || stored.contains("cloudAuth") { mapped.insert("servers") }
            if stored.contains("scrapes") { mapped.insert("scrapes") }
            if stored.contains("player") || stored.contains("libraries") { mapped.insert("player") }
            if stored.contains("history") { mapped.insert("history") }
            categories = mapped.isEmpty ? Set(SyncCatalog.defaults) : mapped
        }
        refreshMinutes = state.settings.syncRefreshMinutes ?? 5
        allowHttp = state.settings.syncRemoteAllowHttp
        refreshScrapeStats()
    }

    @discardableResult
    private func saveFields() -> Bool {
        state.settings.syncRemoteUrl = remoteURL.trimmingCharacters(in: .whitespaces)
        state.settings.syncUsername = username
        state.settings.syncPassword = password
        state.settings.syncPassphrase = passphrase
        state.settings.syncCategories = SyncCatalog.categories.map(\.id).filter(categories.contains)
        state.settings.syncRefreshMinutes = refreshMinutes
        state.settings.syncAllowHttp = allowHttp
        if !state.settings.save() {
            statusIsError = true
            status = "设置保存失败，请检查本机凭据存储权限"
            return false
        }
        return true
    }

    private func refreshScrapeStats() {
        let dir = AppSettings.directory.path
        Task.detached(priority: .utility) {
            let result = SyncBridge.scrapeSync(["op": "stats", "dataDir": dir])
            let data = result["data"] as? [String: Any]
            let items = data?["items"] as? Int ?? 0
            let bytes = Int64(data?["posterBytes"] as? Int ?? 0)
                + Int64(data?["nfoBytes"] as? Int ?? 0)
            await MainActor.run {
                scrapeItems = items
                scrapeBytes = bytes
            }
        }
    }

    private func byteText(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    private func changePassphrase() {
        guard saveFields() else { return }
        let settings = state.settings
        var payload = SyncCatalog.remotePayload(settings: settings)
        payload["newPassphrase"] = newPassphrase
        busy = true
        status = nil
        Task.detached(priority: .userInitiated) {
            let result = SyncBridge.sync(op: "v2.passphrase.change", payload: payload)
            await MainActor.run {
                busy = false
                if result["ok"] as? Bool == true {
                    passphrase = newPassphrase
                    newPassphrase = ""
                    if saveFields() {
                        statusIsError = false
                        status = "同步口令已更新；其它设备请填写新口令"
                    } else {
                        statusIsError = true
                        status = "同步口令已更新，但本机保存失败；请重新填写"
                    }
                } else {
                    statusIsError = true
                    status = "更新口令失败：" + (result["error"] as? String ?? "未知错误")
                }
            }
        }
    }

    private func test() {
        guard saveFields() else { return }
        busy = true
        status = nil
        let payload = SyncCatalog.remotePayload(settings: state.settings)
        Task.detached(priority: .userInitiated) {
            let result = SyncBridge.sync(op: "test", payload: payload)
            await MainActor.run {
                busy = false
                let ok = result["ok"] as? Bool ?? false
                statusIsError = !ok
                status = ok ? "连接正常" : (result["error"] as? String ?? "连接失败")
            }
        }
    }

    private func runSync() {
        guard saveFields() else { return }
        let settings = state.settings
        let categoriesSnapshot = categories
        busy = true
        status = nil
        Task.detached(priority: .userInitiated) {
            guard let sections = SyncCatalog.buildSections(
                settings: settings, categories: categoriesSnapshot
            ) else {
                await MainActor.run {
                    busy = false
                    statusIsError = true
                    status = "本机配置读取失败，已暂停同步"
                }
                return
            }
            var payload = SyncCatalog.remotePayload(settings: settings)
            payload["mode"] = "manual"
            payload["manual"] = true
            payload["firstSync"] = "merge"
            payload["sections"] = sections
            payload["supportedKeys"] = SyncCatalog.supportedKeys
            payload["clocks"] = [:]
            payload["degraded"] = []
            payload["allowRollback"] = false
            payload["enabledSections"] = SyncCatalog.enabledSections(categoriesSnapshot)
            payload["passphrase"] = settings.syncPassphrase ?? ""
            payload["device"] = [
                "name": Host.current().localizedName ?? "macOS",
                "platform": "macOS",
                "appVersion": (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "",
            ]
            let cloudAuthEnabled = SyncCatalog.enabledSections(categoriesSnapshot).contains("cloudAuth")
            if settings.syncCloudAuthBaselineReset != true && cloudAuthEnabled {
                payload["resetSections"] = ["cloudAuth"]
            }
            let result = SyncBridge.sync(op: "v2.sync", payload: payload)
            guard result["ok"] as? Bool == true else {
                await MainActor.run {
                    busy = false
                    statusIsError = true
                    status = result["error"] as? String ?? "同步失败"
                }
                return
            }
            let data = result["data"] as? [String: Any] ?? [:]
            let currentSettings = await MainActor.run { state.settings }
            var updated = currentSettings
            let applied: SyncCatalog.ApplyResult
            do {
                applied = try SyncCatalog.apply(package: data["package"], settings: &updated,
                                                categories: categoriesSnapshot)
            } catch {
                await MainActor.run {
                    busy = false
                    statusIsError = true
                    status = "应用远端数据失败，未推进同步基线：\(error.localizedDescription)"
                }
                return
            }
            _ = updated.save()
            var commitError: String?
            if data["pending"] as? Bool == true,
               let packageId = data["packageId"] as? String, !packageId.isEmpty {
                let commit = SyncBridge.sync(op: "v2.commit", payload: [
                    "dataDir": AppSettings.directory.path, "packageId": packageId])
                if commit["ok"] as? Bool != true {
                    commitError = "已应用，基线提交失败：" + (commit["error"] as? String ?? "未知错误")
                }
            }
            if commitError == nil && updated.syncCloudAuthBaselineReset != true && cloudAuthEnabled {
                updated.syncCloudAuthBaselineReset = true
                _ = updated.save()
            }
            var uploaded = 0
            if categoriesSnapshot.contains("scrapes") {
                uploaded = SyncCatalog.flushObjects(settings: updated)
            }
            _ = SyncCatalog.maintainIfDue(settings: updated, selected: categoriesSnapshot)
            await MainActor.run {
                state.settings = updated
                busy = false
                if applied.sourcesChanged {
                    Task { await state.connectAll() }
                }
                if applied.tmdbChanged {
                    DailyStore.shared.refresh(core: state.core,
                                              settings: state.settings,
                                              force: true)
                }
                if applied.servicesChanged {
                    TraktSettings.invalidate()
                    Task { await TraktClient.shared.reloadTokenFromStore() }
                }
                if uploaded > 0 { SyncAutoRunner.scheduleFollowUp(state: state) }
                if data["catalogChanged"] as? Bool == true {
                    state.notifyCatalogChanged()
                }
                refreshScrapeStats()
                if let commitError {
                    statusIsError = true
                    status = commitError
                } else {
                    statusIsError = false
                    status = "同步成功"
                }
            }
        }
    }
}

struct SyncCategory: Identifiable {
    let id: String
    let title: String
    let detail: String
    let risky: Bool
}

enum SyncCatalog {
    struct Section: Identifiable {
        let id: String
        let title: String
        let detail: String
        let risky: Bool
        let sections: [String]
        let enabledByDefault: Bool
    }

    static let definitions: [Section] = [
        Section(id: "servers", title: "账号与媒体源", detail: "媒体服务器、自定义源、网盘登录态、外部服务凭据、STRM 定义",
                risky: false, sections: ["sources", "customSources", "strmLibraries", "cloudAuth", "services", "desktopServices"], enabledByDefault: true),
        Section(id: "scrapes", title: "网盘媒体库与刮削", detail: "媒体库、刮削元数据、手工匹配与 NFO",
                risky: false, sections: ["scrapes"], enabledByDefault: true),
        Section(id: "player", title: "播放体验", detail: "播放、续播、字幕、弹幕、首页库与显示偏好",
                risky: false, sections: ["libraries", "preferences", "playback", "subtitles", "danmaku"], enabledByDefault: true),
        Section(id: "history", title: "观看记录与进度", detail: "本地、STRM、网盘源的观看进度与继续观看",
                risky: false, sections: ["history"], enabledByDefault: true),
    ]

    static var categories: [SyncCategory] {
        definitions.map {
            SyncCategory(id: $0.id, title: $0.title, detail: $0.detail, risky: $0.risky)
        }
    }

    static var defaults: [String] {
        definitions.filter(\.enabledByDefault).map(\.id)
    }

    static func sections(for id: String) -> [String] {
        definitions.first { $0.id == id }?.sections ?? []
    }

    static func enabledSections(_ categories: Set<String>) -> [String] {
        categories.flatMap { sections(for: $0) }.sorted()
    }

    static let supportedKeys: [String: [String]] = [
        "sources": ["name", "kind", "base", "username", "password", "lines", "lineNames"],
        "customSources": ["name", "assetId", "manifest", "packageBase64", "state"],
        "strmLibraries": ["name", "kind", "base", "paths", "onlineScrape"],
        "libraries": ["home", "collage"],
        "preferences": ["pageSize", "showResolution", "scrapePreferences"],
        "playback": ["resumePlayback", "prefetchNextEpisode", "libraryShuffle", "videoAspect"],
        "subtitles": ["style"],
        "danmaku": [],
        "history": [],
        "scrapes": [],
        "cloudAuth": [],
        "services": ["tmdbApiKey", "tmdbProxy", "moviePilotUrl", "moviePilotToken"],
        "desktopServices": [
            "openSubtitlesApiKey", "openSubtitlesUsername", "openSubtitlesPassword",
            "traktEnabled", "traktClientId", "traktClientSecret",
            "traktAccessToken", "traktRefreshToken", "traktExpiresAt", "traktUsername",
            "githubProxy", "subtitleLanguages",
        ],
    ]

    static func remotePayload(settings: AppSettings) -> [String: Any] {
        [
            "dataDir": AppSettings.directory.path,
            "remote": [
                "baseUrl": settings.syncRemoteUrl ?? "",
                "username": settings.syncUsername ?? "",
                "password": settings.syncPassword ?? "",
                "allowHttp": settings.syncRemoteAllowHttp,
                "allowSelfSigned": false,
            ],
            "passphrase": settings.syncPassphrase ?? "",
        ]
    }

    /// 低优先级上传已采用图片对象；失败不影响主同步，下次再试。
    static func flushObjects(settings: AppSettings) -> Int {
        var payload = remotePayload(settings: settings)
        payload["maxItems"] = 16
        let result = SyncBridge.sync(op: "v2.object.flush", payload: payload)
        guard result["ok"] as? Bool == true,
              let data = result["data"] as? [String: Any] else { return 0 }
        // 上传成功或丢弃了失效引用都需要一次后续同步;后者用来清掉远端悬空引用。
        return (data["uploaded"] as? Int ?? 0) + (data["dropped"] as? Int ?? 0)
    }

    /// 每周最多一次的域/对象垃圾回收；未勾选刮削时跳过对象 GC，避免误删引用。
    static func maintainIfDue(settings: AppSettings, selected: Set<String>) {
        var payload = remotePayload(settings: settings)
        payload["ifDue"] = true
        payload["skipObjects"] = !selected.contains("scrapes")
        _ = SyncBridge.sync(op: "v2.maintain", payload: payload)
    }

    /// 按勾选项构造分区。完整登录态随账号分组同步。
    static func buildSections(settings: AppSettings, categories selectedCategories: Set<String>) -> [String: Any]? {
        var sections: [String: Any] = [:]
        let categories = Set(enabledSections(selectedCategories))
        let dir = AppSettings.directory.path

        if categories.contains("sources") {
            // 普通 sources 分区不包含自定义源；私有资产、清单与实例状态
            // 通过下方 customSources 分区随端到端加密的同步包传输。
            let servers = settings.sources.filter {
                !$0.isFolderKind && $0.kind != "p115" && $0.kind != "quark"
                    && $0.kind != "custom"
            }
            var items: [[String: Any]] = []
            for source in servers {
                guard var data = SyncBridge.object(source) as? [String: Any] else { return nil }
                data.removeValue(forKey: "dataDir")
                data.removeValue(forKey: "proxy")
                data.removeValue(forKey: "credential")
                items.append(["id": source.id, "data": data])
            }
            sections["sources"] = ["kind": "list", "items": items]

            // 自定义源的加密内容包、私有清单与实例状态一起进入端到端加密的 WebDAV 同步；
            // 失败时中止整次构建，避免把空分区误当成远端删除。
            let customRefs: [[String: Any]] = settings.sources
                .filter { $0.kind == "custom" }
                .map { ["id": $0.id, "name": $0.name, "base": $0.base] }
            guard let exported = try? CustomSourceClient.callSync(
                    op: "exportCustomSources",
                    payload: ["dataDir": dir, "sources": customRefs]),
                  let customItems = exported["items"] as? [[String: Any]] else {
                return nil
            }
            let skipped = exported["skipped"] as? [[String: Any]] ?? []
            if !skipped.isEmpty { return nil }
            sections["customSources"] = ["kind": "list", "items": customItems]
        }

        if categories.contains("strmLibraries") {
            let strm = settings.sources.filter { $0.kind == "strm" }
            var items: [[String: Any]] = []
            for source in strm {
                guard var data = SyncBridge.object(source) as? [String: Any] else { return nil }
                data.removeValue(forKey: "dataDir")
                data.removeValue(forKey: "proxy")
                items.append(["id": source.id, "data": data])
            }
            sections["strmLibraries"] = ["kind": "list", "items": items]
        }

        if categories.contains("libraries") {
            // 只导出本机源会把「对方源的条目」变成删除。上次应用过的包里
            // 可能还有本机没有的源（两端源集合不同），把它们原样带回去。
            var ids = settings.sources.map(\.id)
            let extras = Set(settings.homeLibraries.keys)
                .union(settings.libraryCollages.keys)
                .subtracting(ids)
            ids.append(contentsOf: extras.sorted())
            var items: [[String: Any]] = []
            for id in ids {
                var data: [String: Any] = [:]
                if let home = SyncBridge.object(settings.homeLibraries[id] ?? []) {
                    data["home"] = home
                }
                if let collage = SyncBridge.object(settings.libraryCollages[id]
                                                    ?? LibraryCollageOptions()) {
                    data["collage"] = collage
                }
                items.append(["id": id, "data": data])
            }
            sections["libraries"] = ["kind": "map", "items": items]
            var preferences: [String: Any] = [
                "pageSize": settings.pageSize,
                "showResolution": settings.showResolution,
            ]
            if let prefs = SyncBridge.object(settings.effectiveScrapePreferences) {
                preferences["scrapePreferences"] = prefs
            }
            sections["preferences"] = ["kind": "value", "data": preferences]
        }

        if categories.contains("playback") {
            var playback: [String: Any] = [
                "resumePlayback": settings.resumePlayback,
                "prefetchNextEpisode": settings.prefetchNextEpisode,
                "libraryShuffle": settings.libraryShuffle,
            ]
            if let aspect = settings.videoAspect { playback["videoAspect"] = aspect }
            sections["playback"] = ["kind": "value", "data": playback]

            var subtitles: [String: Any] = [:]
            if let style = SyncBridge.object(settings.effectiveSubtitleStyle) {
                subtitles["style"] = style
            }
            sections["subtitles"] = ["kind": "value", "data": subtitles]

            if let danmaku = SyncBridge.object(settings.effectiveDanmaku) {
                sections["danmaku"] = ["kind": "value", "data": danmaku]
            }
        }

        if categories.contains("history") {
            let result = SyncBridge.progressSync(["op": "export", "dataDir": dir])
            if let data = result["data"] as? [String: Any] {
                sections["history"] = data
            }
        }
        if categories.contains("scrapes") {
            let result = SyncBridge.scrapeSync(["op": "export", "dataDir": dir])
            if let data = result["data"] as? [String: Any] {
                sections["scrapes"] = data
            }
        }
        if categories.contains("cloudAuth") {
            var items: [[String: Any]] = []
            for source in settings.sources where source.kind == "p115" || source.kind == "quark" {
                guard var data = SyncBridge.object(source) as? [String: Any] else { return nil }
                data.removeValue(forKey: "dataDir")
                data.removeValue(forKey: "proxy")
                if let credential = CloudCredentialStore.load(sourceId: source.id), !credential.isEmpty {
                    data["credential"] = credential
                } else {
                    data.removeValue(forKey: "credential")
                }
                items.append(["id": source.id, "data": data])
            }
            sections["cloudAuth"] = ["kind": "map", "items": items]
        }
        if categories.contains("services") {
            var data: [String: Any] = [:]
            data["tmdbApiKey"] = settings.tmdbApiKey ?? NSNull()
            data["tmdbProxy"] = settings.tmdbProxy ?? NSNull()
            data["moviePilotUrl"] = settings.moviePilotUrl ?? NSNull()
            data["moviePilotToken"] = settings.moviePilotToken ?? NSNull()
            sections["services"] = ["kind": "value", "data": data]
        }
        if categories.contains("desktopServices") {
            let token = TraktTokenStore.load()
            var data: [String: Any] = [:]
            data["openSubtitlesApiKey"] = settings.openSubtitlesApiKey ?? NSNull()
            data["openSubtitlesUsername"] = settings.openSubtitlesUsername ?? NSNull()
            data["openSubtitlesPassword"] = settings.openSubtitlesPassword ?? NSNull()
            data["traktEnabled"] = settings.traktEnabled ?? NSNull()
            data["traktClientId"] = settings.traktClientId ?? NSNull()
            data["traktClientSecret"] = settings.traktClientSecret ?? NSNull()
            data["traktAccessToken"] = token?.accessToken ?? NSNull()
            data["traktRefreshToken"] = token?.refreshToken ?? NSNull()
            data["traktExpiresAt"] = token.map { Int64($0.expiresAt.timeIntervalSince1970) } ?? NSNull()
            data["traktUsername"] = token?.username ?? NSNull()
            data["githubProxy"] = settings.githubProxy ?? NSNull()
            data["subtitleLanguages"] = settings.subtitleLanguages ?? NSNull()
            sections["desktopServices"] = ["kind": "value", "data": data]
        }
        return sections
    }

    struct ApplyResult {
        var sourcesChanged = false
        var servicesChanged = false
        var tmdbChanged = false
    }

    /// 只应用勾选分区；未勾选分区原样不动。
    @discardableResult
    static func apply(package: Any?, settings: inout AppSettings,
                      categories selectedCategories: Set<String>) throws -> ApplyResult {
        var result = ApplyResult()
        let categories = Set(enabledSections(selectedCategories))
        guard let package = package as? [String: Any],
              let sections = package["sections"] as? [String: Any] else {
            return result
        }
        let dir = AppSettings.directory.path

        if categories.contains("sources"), let section = sections["sources"] {
            let decoded = decodeSourceList(section, local: settings.sources)
                .filter {
                    !$0.isFolderKind && $0.kind != "p115" && $0.kind != "quark"
                        && $0.kind != "custom"
                }
            var remoteById: [String: SourceConfig] = [:]
            for var source in decoded {
                if let old = settings.sources.first(where: { $0.id == source.id }) {
                    source.dataDir = old.dataDir
                    source.proxy = old.proxy
                } else {
                    source.dataDir = dir
                }
                remoteById[source.id] = source
            }
            let existingIds = Set(settings.sources.map(\.id))
            var next: [SourceConfig] = []
            for local in settings.sources {
                if local.isFolderKind || local.kind == "p115" || local.kind == "quark"
                    || local.kind == "custom" {
                    next.append(local)
                } else if let updated = remoteById[local.id] {
                    next.append(updated)
                }
            }
            for source in decoded where !existingIds.contains(source.id) {
                if let updated = remoteById[source.id] { next.append(updated) }
            }
            if next != settings.sources {
                settings.sources = next
                result.sourcesChanged = true
            }
        }

        if categories.contains("customSources"), let section = sections["customSources"] as? [String: Any] {
            guard let items = section["items"] as? [Any] else {
                throw CustomSourceError(kind: .other, message: "自定义源同步数据缺少条目列表")
            }
            let localCustom = settings.sources.filter { $0.kind == "custom" }
            let payload: [String: Any] = [
                "dataDir": dir,
                "localIds": localCustom.map(\.id),
                "items": items,
                "strict": true,
            ]
            let applyResult = try CustomSourceClient.callSync(op: "applyCustomSources", payload: payload)
            let skipped = applyResult["skipped"] as? [[String: Any]] ?? []
            if !skipped.isEmpty {
                throw CustomSourceError(kind: .other, message: "部分自定义源同步数据校验失败，已取消本次恢复")
            }
            guard let appliedRows = applyResult["sources"] as? [[String: Any]] else {
                throw CustomSourceError(kind: .other, message: "核心没有返回自定义源同步结果")
            }
            var appliedById: [String: SourceConfig] = [:]
            var appliedOrder: [String] = []
            for row in appliedRows {
                guard let id = row["id"] as? String, !id.isEmpty,
                      let base = row["base"] as? String, !base.isEmpty else {
                    throw CustomSourceError(kind: .other, message: "核心返回了无效的自定义源同步条目")
                }
                let incomingName = (row["name"] as? String)?
                    .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                let old = settings.sources.first { $0.id == id && $0.kind == "custom" }
                var updated = old ?? SourceConfig(
                    id: id, name: incomingName.isEmpty ? "自定义源" : incomingName,
                    kind: "custom", base: base, dataDir: dir)
                updated.kind = "custom"
                updated.base = base
                if !incomingName.isEmpty { updated.name = incomingName }
                updated.dataDir = old?.dataDir ?? dir
                appliedById[id] = updated
                appliedOrder.append(id)
            }
            let existingIds = Set(localCustom.map(\.id))
            var next: [SourceConfig] = []
            for local in settings.sources {
                if local.kind == "custom" {
                    if let updated = appliedById[local.id] {
                        next.append(updated)
                    }
                } else {
                    next.append(local)
                }
            }
            for id in appliedOrder where !existingIds.contains(id) {
                if let added = appliedById[id] { next.append(added) }
            }
            if next != settings.sources {
                settings.sources = next
                result.sourcesChanged = true
            }
        }

        if categories.contains("cloudAuth"),
           let section = sections["cloudAuth"] as? [String: Any],
           let items = section["items"] as? [[String: Any]] {
            var byId: [String: SourceConfig] = [:]
            var order: [String] = []
            var seen = Set<String>()
            for item in items {
                guard let id = item["id"] as? String else { continue }
                // 自定义源及其密钥不参与云端凭据同步：旧包里万一出现也跳过。
                if item["deleted"] as? Bool == true {
                    if !settings.sources.contains(where: { $0.id == id && $0.kind == "custom" }) {
                        CloudCredentialStore.delete(sourceId: id)
                    }
                    continue
                }
                if seen.insert(id).inserted { order.append(id) }
                guard var data = item["data"] as? [String: Any],
                      let kind = data["kind"] as? String, kind == "p115" || kind == "quark" else { continue }
                let credential = data["credential"] as? String
                data.removeValue(forKey: "credential")
                guard var source = SyncBridge.decodeObject(SourceConfig.self, from: data) else { continue }
                let previous = settings.sources.first(where: { $0.id == source.id })
                if let old = previous {
                    source.dataDir = old.dataDir
                    source.proxy = old.proxy
                } else {
                    source.dataDir = dir
                }
                if let credential, !credential.isEmpty,
                   !CloudCredentialStore.save(sourceId: source.id, credential: credential) {
                    // 凭据落盘失败时保留本机旧源，不能因同步丢掉整个网盘账号。
                    if let old = previous { byId[old.id] = old }
                    continue
                } else if credential == nil || credential?.isEmpty == true,
                          CloudCredentialStore.load(sourceId: source.id) == nil {
                    source.credential = nil
                }
                source.credential = nil
                byId[source.id] = source
            }
            let existingIds = Set(settings.sources.filter {
                $0.kind == "p115" || $0.kind == "quark"
            }.map(\.id))
            var next: [SourceConfig] = []
            for local in settings.sources {
                if local.kind == "p115" || local.kind == "quark" {
                    if let updated = byId[local.id] { next.append(updated) }
                    else if seen.contains(local.id) { next.append(local) }
                    else { CloudCredentialStore.delete(sourceId: local.id) }
                } else {
                    next.append(local)
                }
            }
            for id in order where !existingIds.contains(id) {
                if let added = byId[id] { next.append(added) }
            }
            if next != settings.sources {
                settings.sources = next
                result.sourcesChanged = true
            }
        }

        if categories.contains("strmLibraries"), let section = sections["strmLibraries"] {
            let decoded = decodeSourceList(section, local: settings.sources)
                .filter { $0.kind == "strm" }
            var remoteById: [String: SourceConfig] = [:]
            for var source in decoded {
                source.kind = "strm"
                if let old = settings.sources.first(where: { $0.id == source.id }) {
                    source.dataDir = old.dataDir
                    source.proxy = old.proxy
                } else {
                    source.dataDir = dir
                }
                remoteById[source.id] = source
            }
            let existingIds = Set(settings.sources.filter { $0.kind == "strm" }.map(\.id))
            var next: [SourceConfig] = []
            for local in settings.sources {
                if local.kind == "strm" {
                    if let updated = remoteById[local.id] { next.append(updated) }
                } else {
                    next.append(local)
                }
            }
            for source in decoded where !existingIds.contains(source.id) {
                if let updated = remoteById[source.id] { next.append(updated) }
            }
            if next != settings.sources {
                settings.sources = next
                result.sourcesChanged = true
            }
        }

        if categories.contains("libraries") {
            if let section = sections["libraries"] as? [String: Any],
               let items = section["items"] as? [[String: Any]] {
                settings.homeLibraries = [:]
                settings.libraryCollages = [:]
                for item in items {
                    guard let id = item["id"] as? String,
                          let data = item["data"] as? [String: Any] else { continue }
                    if let home = data["home"],
                       let entries = SyncBridge.decodeObject([HomeLibraryEntry].self, from: home) {
                        settings.homeLibraries[id] = entries
                    }
                    if let collage = data["collage"],
                       let options = SyncBridge.decodeObject(LibraryCollageOptions.self, from: collage) {
                        settings.libraryCollages[id] = options
                    }
                }
            }
            if let section = sections["preferences"] as? [String: Any],
               let data = section["data"] as? [String: Any] {
                if let pageSize = data["pageSize"] as? Int { settings.pageSize = pageSize }
                if let show = data["showResolution"] as? Bool { settings.showResolution = show }
                if let prefs = data["scrapePreferences"],
                   let decoded = SyncBridge.decodeObject(ScrapePreferences.self, from: prefs) {
                    settings.scrapePreferences = decoded
                }
            }
        }

        if categories.contains("playback") {
            if let data = (sections["playback"] as? [String: Any])?["data"] as? [String: Any] {
                if let value = data["resumePlayback"] as? Bool { settings.resumePlayback = value }
                if let value = data["prefetchNextEpisode"] as? Bool { settings.prefetchNextEpisode = value }
                if let value = data["libraryShuffle"] as? Bool { settings.libraryShuffle = value }
                if let value = data["videoAspect"] as? String { settings.videoAspect = value }
                else if data["videoAspect"] is NSNull { settings.videoAspect = nil }
            }
            if let data = (sections["subtitles"] as? [String: Any])?["data"] as? [String: Any] {
                if let style = data["style"],
                   let decoded = SyncBridge.decodeObject(SubtitleStyle.self, from: style) {
                    settings.subtitleStyle = decoded
                }
            }
            if let data = (sections["danmaku"] as? [String: Any])?["data"],
               let decoded = SyncBridge.decodeObject(DanmakuSettings.self, from: data) {
                settings.danmaku = decoded
            }
        }

        if categories.contains("history"), let section = sections["history"] {
            _ = SyncBridge.progressSync(["op": "apply", "dataDir": dir, "section": section])
        }
        if categories.contains("scrapes"), let section = sections["scrapes"] {
            _ = SyncBridge.scrapeSync(["op": "apply", "dataDir": dir, "section": section])
        }

        if categories.contains("services"),
           let data = (sections["services"] as? [String: Any])?["data"] as? [String: Any] {
            let tmdbKeyChanged = applyString(data, "tmdbApiKey", \.tmdbApiKey, in: &settings)
            let tmdbProxyChanged = applyString(data, "tmdbProxy", \.tmdbProxy, in: &settings)
            let pilotUrlChanged = applyString(data, "moviePilotUrl", \.moviePilotUrl, in: &settings)
            let pilotTokenChanged = applyString(data, "moviePilotToken", \.moviePilotToken, in: &settings)
            if tmdbKeyChanged || tmdbProxyChanged {
                result.tmdbChanged = true
                result.servicesChanged = true
            }
            if pilotUrlChanged || pilotTokenChanged {
                result.servicesChanged = true
            }
        }

        if categories.contains("desktopServices"),
           let data = (sections["desktopServices"] as? [String: Any])?["data"] as? [String: Any] {
            let changed = [
                applyString(data, "openSubtitlesApiKey", \.openSubtitlesApiKey, in: &settings),
                applyString(data, "openSubtitlesUsername", \.openSubtitlesUsername, in: &settings),
                applyString(data, "openSubtitlesPassword", \.openSubtitlesPassword, in: &settings),
                applyString(data, "traktClientId", \.traktClientId, in: &settings),
                applyString(data, "traktClientSecret", \.traktClientSecret, in: &settings),
                applyRawString(data, "githubProxy", \.githubProxy, in: &settings),
                applyString(data, "subtitleLanguages", \.subtitleLanguages, in: &settings),
            ].contains(true)
            var traktChanged = changed
            if data.keys.contains("traktEnabled") {
                let next = data["traktEnabled"] as? Bool
                if settings.traktEnabled != next {
                    settings.traktEnabled = next
                    traktChanged = true
                }
            }
            if data.keys.contains("traktAccessToken") || data.keys.contains("traktRefreshToken") {
                let access = cleanedString(data["traktAccessToken"])
                let refresh = cleanedString(data["traktRefreshToken"])
                let expires = (data["traktExpiresAt"] as? NSNumber)?.int64Value
                let username = cleanedString(data["traktUsername"])
                if let access, let refresh, let expires {
                    let next = TraktToken(accessToken: access, refreshToken: refresh,
                                          expiresAt: Date(timeIntervalSince1970: TimeInterval(expires)),
                                          username: username)
                    let old = TraktTokenStore.load()
                    let tokenChanged = old?.accessToken != next.accessToken
                        || old?.refreshToken != next.refreshToken
                        || old?.expiresAt != next.expiresAt
                        || old?.username != next.username
                    if tokenChanged {
                        TraktTokenStore.save(next)
                        traktChanged = true
                    }
                } else if access == nil || refresh == nil,
                          TraktTokenStore.load() != nil {
                    TraktTokenStore.clear()
                    traktChanged = true
                }
            }
            if traktChanged { result.servicesChanged = true }
        }
        return result
    }

    private static func cleanedString(_ value: Any?) -> String? {
        guard let raw = value as? String else { return nil }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : trimmed
    }

    private static func applyString(_ data: [String: Any], _ key: String,
                                    _ path: WritableKeyPath<AppSettings, String?>,
                                    in settings: inout AppSettings) -> Bool {
        guard data.keys.contains(key) else { return false }
        let next = cleanedString(data[key])
        guard settings[keyPath: path] != next else { return false }
        settings[keyPath: path] = next
        return true
    }

    private static func applyRawString(_ data: [String: Any], _ key: String,
                                       _ path: WritableKeyPath<AppSettings, String?>,
                                       in settings: inout AppSettings) -> Bool {
        guard data.keys.contains(key) else { return false }
        let next = data[key] as? String
        guard settings[keyPath: path] != next else { return false }
        settings[keyPath: path] = next
        return true
    }

    private static func decodeSourceList(_ section: Any, local: [SourceConfig]) -> [SourceConfig] {
        guard let section = section as? [String: Any],
              let items = section["items"] as? [[String: Any]] else { return [] }
        var out: [SourceConfig] = []
        for item in items {
            if item["deleted"] as? Bool == true { continue }
            guard var data = item["data"] as? [String: Any] else { continue }
            // 关闭「包含服务器登录凭据」时，既不上传也不应用远端密码；
            // 缺字段时保留本机同 id 源的密码，避免把源应用成无密码状态。
            if data["password"] == nil {
                let id = (data["id"] as? String) ?? (item["id"] as? String) ?? ""
                data.removeValue(forKey: "password")
                data["password"] = local.first(where: { $0.id == id })?.password ?? ""
            }
            guard let source = SyncBridge.decodeObject(SourceConfig.self, from: data) else { continue }
            out.append(source)
        }
        return out
    }
}

/// 应用前台自动同步：只在已配置同步、口令有效且当前无退避时运行。
/// 触发来自应用启动/回到前台和前台定时器；WebDAV 请求次数受核心 schedule 限制。
enum SyncAutoRunner {
    private static let lock = NSLock()
    private static var running = false
    @MainActor private static var localTask: Task<Void, Never>?

    /// 网盘媒体库 / 刮削等 catalog 修改后 5 秒去抖上传，最少间隔 30 秒。
    /// 和设置页编辑 / 前台定时走同一个 `trigger`，不另起同步系统。
    @MainActor static func scheduleLocalChange(state: AppState, delaySeconds: UInt64 = 5) {
        localTask?.cancel()
        localTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: delaySeconds * 1_000_000_000)
            guard !Task.isCancelled else { return }
            localTask = nil
            trigger(state: state, minIntervalOverride: 30_000)
        }
    }

    @MainActor static func scheduleFollowUp(state: AppState) {
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 35_000_000_000)
            trigger(state: state, minIntervalOverride: 30_000)
        }
    }

    @MainActor static func trigger(state: AppState, minIntervalOverride: Int? = nil) {
        lock.lock()
        if running {
            lock.unlock()
            return
        }
        let settings = state.settings
        guard let url = settings.syncRemoteUrl, !url.trimmingCharacters(in: .whitespaces).isEmpty,
              let passphrase = settings.syncPassphrase, passphrase.count >= 8 else {
            lock.unlock()
            return
        }
        let stored = Set(settings.syncCategories ?? SyncCatalog.defaults)
        let categories = normalize(stored)
        guard !categories.isEmpty else {
            lock.unlock()
            return
        }
        let refreshMinutes = max(0, settings.syncRefreshMinutes ?? 5)
        let minIntervalMs = minIntervalOverride ?? (refreshMinutes * 60_000)
        running = true
        lock.unlock()
        Task.detached(priority: .utility) {
            defer {
                lock.lock(); running = false; lock.unlock()
            }
            guard let sections = SyncCatalog.buildSections(
                settings: settings, categories: categories
            ) else { return }
            var payload = SyncCatalog.remotePayload(settings: settings)
            payload["mode"] = "auto"
            payload["manual"] = false
            payload["firstSync"] = "merge"
            payload["sections"] = sections
            payload["supportedKeys"] = SyncCatalog.supportedKeys
            payload["clocks"] = [:]
            payload["degraded"] = []
            payload["allowRollback"] = false
            payload["enabledSections"] = SyncCatalog.enabledSections(categories)
            payload["passphrase"] = passphrase
            let cloudAuthEnabled = SyncCatalog.enabledSections(categories).contains("cloudAuth")
            if settings.syncCloudAuthBaselineReset != true && cloudAuthEnabled {
                payload["resetSections"] = ["cloudAuth"]
            }
            payload["device"] = [
                "name": Host.current().localizedName ?? "macOS",
                "platform": "macOS",
                "appVersion": (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "",
            ]
            let schedule = SyncBridge.sync(op: "v2.schedule", payload: [
                "dataDir": AppSettings.directory.path,
                "minIntervalMs": minIntervalMs,
            ])
            guard schedule["ok"] as? Bool == true,
                  (schedule["data"] as? [String: Any])?["allowed"] as? Bool == true else { return }
            let result = SyncBridge.sync(op: "v2.sync", payload: payload)
            guard result["ok"] as? Bool == true else { return }
            let data = result["data"] as? [String: Any] ?? [:]
            let currentSettings = await MainActor.run { state.settings }
            var updated = currentSettings
            let applied: SyncCatalog.ApplyResult
            do {
                applied = try SyncCatalog.apply(package: data["package"], settings: &updated,
                                                categories: categories)
            } catch {
                return
            }
            _ = updated.save()
            var commitOK = true
            if data["pending"] as? Bool == true,
               let packageId = data["packageId"] as? String, !packageId.isEmpty {
                let commit = SyncBridge.sync(op: "v2.commit", payload: [
                    "dataDir": AppSettings.directory.path, "packageId": packageId,
                ])
                commitOK = commit["ok"] as? Bool == true
            }
            if commitOK && updated.syncCloudAuthBaselineReset != true && cloudAuthEnabled {
                updated.syncCloudAuthBaselineReset = true
                _ = updated.save()
            }
            var uploaded = 0
            if categories.contains("scrapes") {
                uploaded = SyncCatalog.flushObjects(settings: updated)
            }
            _ = SyncCatalog.maintainIfDue(settings: updated, selected: categories)
            await MainActor.run {
                state.settings = updated
                if applied.sourcesChanged {
                    Task { await state.connectAll() }
                }
                if applied.tmdbChanged {
                    DailyStore.shared.refresh(core: state.core,
                                              settings: state.settings,
                                              force: true)
                }
                if applied.servicesChanged {
                    TraktSettings.invalidate()
                    Task { await TraktClient.shared.reloadTokenFromStore() }
                }
                if data["catalogChanged"] as? Bool == true {
                    state.notifyCatalogChanged()
                }
                if uploaded > 0 {
                    SyncAutoRunner.scheduleFollowUp(state: state)
                }
            }
        }
    }

    private static func normalize(_ stored: Set<String>) -> Set<String> {
        let known = Set(SyncCatalog.categories.map(\.id))
        if stored.isSubset(of: known) { return stored }
        var mapped = Set<String>()
        if stored.contains("servers") || stored.contains("strm") || stored.contains("cloudAuth") { mapped.insert("servers") }
        if stored.contains("scrapes") { mapped.insert("scrapes") }
        if stored.contains("player") || stored.contains("libraries") { mapped.insert("player") }
        if stored.contains("history") { mapped.insert("history") }
        return mapped.isEmpty ? Set(SyncCatalog.defaults) : mapped
    }
}
