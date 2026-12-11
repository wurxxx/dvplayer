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
    @State private var categories: Set<String> = []
    @State private var includeCredentials = true
    @State private var busy = false
    @State private var status: String?
    @State private var statusIsError = false
    @State private var scrapeBytes: Int64 = 0
    @State private var scrapeItems = 0

    var body: some View {
        SurfaceCard(padding: 18) {
            VStack(alignment: .leading, spacing: 14) {
                SectionTitle(text: "WebDAV 同步")

                Text("把本机配置加密后同步到 WebDAV。口令只在本机使用；清单和状态不同步。")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                Grid(alignment: .leading, horizontalSpacing: 12, verticalSpacing: 8) {
                    GridRow {
                        Text("地址").font(.system(size: 13)).foregroundStyle(Theme.muted)
                        InputField(placeholder: "https://dav.example.com/remote.php/dav/files/me",
                                   text: $remoteURL)
                    }
                    GridRow {
                        Text("用户名").font(.system(size: 13)).foregroundStyle(Theme.muted)
                        InputField(placeholder: "WebDAV 用户名", text: $username)
                    }
                    GridRow {
                        Text("密码").font(.system(size: 13)).foregroundStyle(Theme.muted)
                        SecureField("WebDAV 密码", text: $password)
                            .textFieldStyle(.plain)
                            .padding(.horizontal, 10)
                            .frame(height: 30)
                            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 8))
                    }
                    GridRow {
                        Text("同步口令").font(.system(size: 13)).foregroundStyle(Theme.muted)
                        SecureField("至少 8 位，所有设备一致", text: $passphrase)
                            .textFieldStyle(.plain)
                            .padding(.horizontal, 10)
                            .frame(height: 30)
                            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 8))
                    }
                }

                Divider().overlay(Theme.hairline)

                VStack(alignment: .leading, spacing: 8) {
                    Text("同步哪些数据")
                        .font(.system(size: 13, weight: .semibold))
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

                    if categories.contains("servers") {
                        Toggle(isOn: $includeCredentials) {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("包含服务器登录凭据")
                                    .font(.system(size: 13.5))
                                    .foregroundStyle(Theme.text)
                                Text("密码会随同步包加密上传；关闭则只同步地址和用户名。")
                                    .font(.system(size: 11.5))
                                    .foregroundStyle(Theme.faint)
                            }
                        }
                        .toggleStyle(DvSwitchStyle())
                        .padding(.leading, 18)
                    }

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

                    Spacer()

                    if let status {
                        Text(status)
                            .font(.system(size: 12))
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
        categories = Set(state.settings.syncCategories ?? SyncCatalog.defaults)
        includeCredentials = state.settings.syncIncludeCredentials ?? true
        refreshScrapeStats()
    }

    private func saveFields() {
        state.settings.syncRemoteUrl = remoteURL.trimmingCharacters(in: .whitespaces)
        state.settings.syncUsername = username
        state.settings.syncPassword = password
        state.settings.syncPassphrase = passphrase
        state.settings.syncCategories = SyncCatalog.categories.map(\.id).filter(categories.contains)
        state.settings.syncIncludeCredentials = includeCredentials
        state.settings.save()
    }

    private func refreshScrapeStats() {
        let dir = AppSettings.directory.path
        let result = SyncBridge.scrapeSync(["op": "stats", "dataDir": dir])
        if let data = result["data"] as? [String: Any] {
            scrapeItems = data["items"] as? Int ?? 0
            scrapeBytes = Int64(data["posterBytes"] as? Int ?? 0)
                + Int64(data["nfoBytes"] as? Int ?? 0)
        }
    }

    private func byteText(_ bytes: Int64) -> String {
        ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file)
    }

    private func test() {
        saveFields()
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
        saveFields()
        let settings = state.settings
        let sections = SyncCatalog.buildSections(settings: settings, categories: categories,
                                                 includeCredentials: includeCredentials)
        guard let sections else {
            statusIsError = true
            status = "本机配置读取失败，已暂停同步"
            return
        }
        var payload = SyncCatalog.remotePayload(settings: settings)
        payload["mode"] = "auto"
        payload["firstSync"] = "merge"
        payload["sections"] = sections
        payload["supportedKeys"] = SyncCatalog.supportedKeys
        payload["clocks"] = [:]
        payload["degraded"] = []
        payload["allowRollback"] = false
        payload["enabledSections"] = SyncCatalog.enabledSections(categories)
        payload["passphrase"] = settings.syncPassphrase ?? ""
        payload["device"] = [
            "name": Host.current().localizedName ?? "macOS",
            "platform": "macOS",
            "appVersion": (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "",
        ]
        busy = true
        status = nil
        Task.detached(priority: .userInitiated) {
            let result = SyncBridge.sync(op: "sync", payload: payload)
            await MainActor.run {
                busy = false
                guard result["ok"] as? Bool == true else {
                    statusIsError = true
                    status = result["error"] as? String ?? "同步失败"
                    return
                }
                let data = result["data"] as? [String: Any] ?? [:]
                var updated = settings
                let applied = SyncCatalog.apply(package: data["package"], settings: &updated,
                                                categories: categories)
                state.settings = updated
                if applied.sourcesChanged {
                    Task { await state.connectAll() }
                }
                state.settings.save()
                if data["pending"] as? Bool == true,
                   let packageId = data["packageId"] as? String, !packageId.isEmpty {
                    let commit = SyncBridge.sync(op: "commit", payload: [
                        "dataDir": AppSettings.directory.path, "packageId": packageId])
                    if commit["ok"] as? Bool != true {
                        statusIsError = true
                        status = "已应用，基线提交失败：" + (commit["error"] as? String ?? "未知错误")
                        return
                    }
                }
                refreshScrapeStats()
                let statusText = data["status"] as? String ?? "done"
                let conflicts = (data["conflicts"] as? [String])?.count ?? 0
                statusIsError = conflicts > 0
                status = conflicts > 0 ? "\(statusText) · \(conflicts) 个冲突" : statusText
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
        Section(id: "servers", title: "服务器配置", detail: "Emby / 飞牛 / Plex 等地址、用户名与线路",
                risky: false, sections: ["sources"], enabledByDefault: true),
        Section(id: "libraries", title: "媒体库与显示偏好", detail: "首页库顺序、别名、封面风格、每页条数",
                risky: false, sections: ["libraries", "preferences"], enabledByDefault: true),
        Section(id: "player", title: "播放、字幕与弹幕", detail: "续播、预加载、字幕样式、弹幕设置",
                risky: false, sections: ["playback", "subtitles", "danmaku"], enabledByDefault: true),
        Section(id: "history", title: "观看记录 / 进度", detail: "本机本地、STRM、网盘源的进度文件",
                risky: false, sections: ["history"], enabledByDefault: true),
        Section(id: "scrapes", title: "刮削数据（NFO / 海报）", detail: "手动刮削的元数据与本地缓存，可能较大",
                risky: false, sections: ["scrapes"], enabledByDefault: true),
        Section(id: "strm", title: "STRM 库定义", detail: "STRM 文件夹路径与联网刮削开关",
                risky: false, sections: ["strmLibraries"], enabledByDefault: true),
        Section(id: "cloudAuth", title: "网盘登录态", detail: "115 / 夸克 Cookie，默认不同步，风险最高",
                risky: true, sections: ["cloudAuth"], enabledByDefault: false),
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
        "strmLibraries": ["name", "kind", "base", "paths", "onlineScrape"],
        "libraries": ["home", "collage"],
        "preferences": ["pageSize", "showResolution"],
        "playback": ["resumePlayback", "prefetchNextEpisode", "libraryShuffle", "videoAspect"],
        "subtitles": ["style", "languages"],
        "danmaku": [],
        "history": [],
        "scrapes": [],
        "cloudAuth": [],
    ]

    static func remotePayload(settings: AppSettings) -> [String: Any] {
        [
            "dataDir": AppSettings.directory.path,
            "remote": [
                "baseUrl": settings.syncRemoteUrl ?? "",
                "username": settings.syncUsername ?? "",
                "password": settings.syncPassword ?? "",
                "allowHttp": true,
                "allowSelfSigned": false,
            ],
            "passphrase": settings.syncPassphrase ?? "",
        ]
    }

    /// 按勾选项构造分区。服务器配置按 `includeCredentials` 剥密码。
    static func buildSections(settings: AppSettings, categories: Set<String>,
                              includeCredentials: Bool) -> [String: Any]? {
        var sections: [String: Any] = [:]
        let dir = AppSettings.directory.path

        if categories.contains("servers") {
            let servers = settings.sources.filter {
                !$0.isFolderKind && $0.kind != "p115" && $0.kind != "quark"
            }
            var items: [[String: Any]] = []
            for source in servers {
                guard var data = SyncBridge.object(source) as? [String: Any] else { return nil }
                data.removeValue(forKey: "dataDir")
                data.removeValue(forKey: "proxy")
                if !includeCredentials { data.removeValue(forKey: "password") }
                items.append(["id": source.id, "data": data])
            }
            sections["sources"] = ["kind": "list", "items": items]
        }

        if categories.contains("strm") {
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
            sections["preferences"] = [
                "kind": "value",
                "data": ["pageSize": settings.pageSize, "showResolution": settings.showResolution],
            ]
        }

        if categories.contains("player") {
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
            if let languages = settings.subtitleLanguages { subtitles["languages"] = languages }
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
        // cloudAuth 在网盘登录态分支实现；本机没有 115/夸克源时留空。
        if categories.contains("cloudAuth") {
            sections["cloudAuth"] = ["kind": "map", "items": []]
        }
        return sections
    }

    struct ApplyResult {
        var sourcesChanged = false
    }

    /// 只应用勾选分区；未勾选分区原样不动。
    @discardableResult
    static func apply(package: Any?, settings: inout AppSettings,
                      categories: Set<String>) -> ApplyResult {
        var result = ApplyResult()
        guard let package = package as? [String: Any],
              let sections = package["sections"] as? [String: Any] else {
            return result
        }
        let dir = AppSettings.directory.path

        if categories.contains("servers"), let section = sections["sources"] {
            let remote = decodeSourceList(section, local: settings.sources)
            var kept = settings.sources.filter { $0.isFolderKind || $0.kind == "p115" || $0.kind == "quark" }
            for var source in remote {
                if let old = settings.sources.first(where: { $0.id == source.id }) {
                    source.dataDir = old.dataDir
                    source.proxy = old.proxy
                }
                kept.removeAll { $0.id == source.id }
                kept.append(source)
            }
            settings.sources = kept
            result.sourcesChanged = true
        }

        if categories.contains("strm"), let section = sections["strmLibraries"] {
            let remote = decodeSourceList(section, local: settings.sources)
            var kept = settings.sources.filter { !$0.isFolderKind }
            for var source in remote {
                if let old = settings.sources.first(where: { $0.id == source.id }) {
                    source.dataDir = old.dataDir
                    source.proxy = old.proxy
                }
                kept.removeAll { $0.id == source.id }
                kept.append(source)
            }
            settings.sources = kept
            result.sourcesChanged = true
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
            }
        }

        if categories.contains("player") {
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
                if let languages = data["languages"] as? String { settings.subtitleLanguages = languages }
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
        return result
    }

    private static func decodeSourceList(_ section: Any, local: [SourceConfig]) -> [SourceConfig] {
        guard let section = section as? [String: Any],
              let items = section["items"] as? [[String: Any]] else { return [] }
        var out: [SourceConfig] = []
        for item in items {
            if item["deleted"] as? Bool == true { continue }
            guard var data = item["data"] as? [String: Any] else { continue }
            // 关闭「包含服务器登录凭据」时，上传的条目没有 password 字段。
            // 应用时必须保留本机同 id 源的密码，不能因为缺字段解码失败把源丢掉。
            if data["password"] == nil {
                let id = (data["id"] as? String) ?? (item["id"] as? String) ?? ""
                data["password"] = local.first(where: { $0.id == id })?.password ?? ""
            }
            guard let source = SyncBridge.decodeObject(SourceConfig.self, from: data) else { continue }
            out.append(source)
        }
        return out
    }
}
