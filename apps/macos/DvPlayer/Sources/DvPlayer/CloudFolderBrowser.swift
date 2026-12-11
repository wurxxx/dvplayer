import SwiftUI
import DvCore

/// 网盘目录浏览：一层层进文件夹，视频点开走现有详情 / 播放。
///
/// 复用库内网格（筛选 / 排序 / 分页都在 `BrowseView`），只多维护一条父链，
/// 让「返回」先回上一层目录，而不是直接退出详情。
struct CloudFolderBrowser: View {
    let itemId: String
    let title: String
    let onBack: () -> Void

    @EnvironmentObject private var state: AppState
    @State private var stack: [(id: String, title: String)] = []
    @State private var refresh = 0
    @State private var scraping = false
    @State private var scrapeNote: String?

    private var current: (id: String, title: String) {
        stack.last ?? (itemId, title)
    }

    var body: some View {
        BrowseView(
            scopeId: current.id,
            title: current.title,
            isLibrary: false,
            refreshToken: refresh,
            onBack: {
                if !stack.isEmpty {
                    stack.removeLast()
                    refresh &+= 1
                } else {
                    onBack()
                }
            },
            onOpen: { id in
                state.homeDetailId = id
            },
            onOpenFolder: { item in
                stack.append((item.id, item.title))
                refresh &+= 1
            }
        )
        .id(current.id)
        .overlay(alignment: .bottomTrailing) {
            Button {
                scrapeCurrent()
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "sparkles")
                    Text(scraping ? "刮削中…" : "刮削本目录")
                }
                .font(.system(size: 12.5, weight: .medium))
                .padding(.horizontal, 14)
                .padding(.vertical, 9)
                .background(Theme.surface, in: Capsule())
                .overlay(Capsule().stroke(Theme.line, lineWidth: 1))
            }
            .buttonStyle(.plain)
            .disabled(scraping)
            .padding(22)
            .help("只读取当前已加载的文件名；联网刮削仅在源设置开启时请求 TMDB")
        }
        .overlay(alignment: .bottomLeading) {
            if let scrapeNote {
                Text(scrapeNote)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .padding(22)
            }
        }
    }

    private func scrapeCurrent() {
        guard let core = state.core, !scraping else { return }
        scraping = true
        scrapeNote = nil
        let scope = current.id
        Task {
            do {
                let page = try await core.children(scope, pageSize: 200)
                let items = page.items
                guard let sourceId = items.first?.sourceId, !items.isEmpty else {
                    scraping = false
                    scrapeNote = "这一层没有可刮削的条目"
                    return
                }
                let prefix = sourceId + ":"
                var list: [[String: Any]] = []
                for item in items.prefix(200) {
                    var entry: [String: Any] = [
                        "sourceId": sourceId,
                        "itemId": item.id.hasPrefix(prefix)
                            ? String(item.id.dropFirst(prefix.count)) : item.id,
                        "name": item.title,
                        "kind": item.kind.lowercased() == "folder" ? "tv" : "movie",
                    ]
                    if let poster = item.posterPath, poster.hasPrefix("http") {
                        entry["thumbUrl"] = poster.hasPrefix(prefix)
                            ? String(poster.dropFirst(prefix.count)) : poster
                    }
                    list.append(entry)
                }
                let payload: [String: Any] = [
                    "dataDir": AppSettings.directory.path,
                    "sourceId": sourceId,
                    "online": state.settings.sources.first { $0.id == sourceId }?.onlineScrape ?? false,
                    "tmdbApiKey": state.settings.tmdbApiKey ?? "",
                    "proxy": state.settings.tmdbProxy ?? "",
                    "items": list,
                ]
                let result = await Task.detached(priority: .userInitiated) {
                    CloudScrape.run(payload)
                }.value
                let ok = result["ok"] as? Bool ?? false
                let stats = result["data"] as? [String: Any]
                scrapeNote = ok
                    ? "已刮削 \(stats?["scraped"] as? Int ?? 0) 条"
                    : (result["error"] as? String ?? "刮削失败")
                refresh &+= 1
            } catch {
                scrapeNote = "刮削失败：\(error.localizedDescription)"
            }
            scraping = false
        }
    }
}
