import AppKit
import CoreText
import DvCore

actor LibraryCoverStore {
    static let shared = LibraryCoverStore()

    struct Key: Hashable {
        let sourceID: String
        let libraryID: String
        let title: String
        let style: LibraryCollageStyle
        let connection: Int
        let refresh: Int
        /// 封面模板版本：改渲染参数时递增，旧缓存自然失效。
        let version: Int

        init(sourceID: String, libraryID: String, title: String,
             style: LibraryCollageStyle, connection: Int, refresh: Int,
             version: Int = 3) {
            self.sourceID = sourceID
            self.libraryID = libraryID
            self.title = title
            self.style = style
            self.connection = connection
            self.refresh = refresh
            self.version = version
        }
    }

    private struct Cached {
        let image: NSImage
        let expires: Date
        var used: Date
    }
    private struct Flight {
        let token: UUID
        let task: Task<NSImage?, Never>
    }

    private var cache: [Key: Cached] = [:]
    private var inflight: [Key: Flight] = [:]
    private var activeLoads = 0
    private let imageNamespace = UUID().uuidString
    private let maximumCached = 32
    private let maximumLoads = 3

    func cover(key: Key, core: Core) async -> NSImage? {
        let now = Date()
        cache = cache.filter { $0.value.expires > now }
        if var cached = cache[key] {
            cached.used = now
            cache[key] = cached
            return cached.image
        }
        if let running = inflight[key] { return await running.task.value }

        let token = UUID()
        let task = Task<NSImage?, Never> { await self.load(key: key, core: core) }
        inflight[key] = Flight(token: token, task: task)
        let result = await task.value
        // Invalidation may already have started a replacement with the same key.
        guard inflight[key]?.token == token else { return nil }
        inflight[key] = nil
        if let result, !task.isCancelled {
            while cache.count >= maximumCached,
                  let oldest = cache.min(by: { $0.value.used < $1.value.used })?.key {
                cache[oldest] = nil
            }
            cache[key] = Cached(image: result, expires: Date().addingTimeInterval(600), used: Date())
        }
        return result
    }

    func invalidate(sourceID: String) {
        cache = cache.filter { $0.key.sourceID != sourceID }
        for key in Array(inflight.keys) where key.sourceID == sourceID {
            inflight.removeValue(forKey: key)?.task.cancel()
        }
    }

    private func load(key: Key, core: Core) async -> NSImage? {
        while activeLoads >= maximumLoads {
            do { try await Task.sleep(nanoseconds: 100_000_000) }
            catch { return nil }
        }
        guard !Task.isCancelled else { return nil }
        activeLoads += 1
        defer { activeLoads -= 1 }

        let needs = key.style.artworkNeeds
        let paths = await LibraryCollageClient(core: core).recentArtwork(
            libraryID: key.libraryID,
            posters: max(1, needs.posters),
            backdrops: max(1, needs.backdrops))
        guard !Task.isCancelled else { return nil }
        var posters: [NSImage] = []
        var backdrops: [NSImage] = []
        // A new connection or manual refresh must not reuse images from an old account/line.
        let namespace = "\(imageNamespace):\(key.sourceID):\(key.connection):\(key.refresh)"
        for path in paths.posters {
            guard !Task.isCancelled else { return nil }
            if let image = await PosterStore.shared.image(path: path, core: core, width: 240,
                                                           cacheNamespace: namespace, persist: false) {
                posters.append(image)
            }
        }
        for path in paths.backdrops {
            guard !Task.isCancelled else { return nil }
            if let image = await PosterStore.shared.image(path: path, core: core, width: 240,
                                                           cacheNamespace: namespace, persist: false) {
                backdrops.append(image)
            }
        }
        guard !Task.isCancelled, !posters.isEmpty || !backdrops.isEmpty else { return nil }
        // Empty sides fall back to the other list; a single image repeats.
        return await LibraryCollageRenderer.compose(
            LibraryCollageMaterial(posters: posters, backdrops: backdrops),
            title: key.title, style: key.style)
    }

    @MainActor static func registerFonts() { LibraryCollageRenderer.registerFonts() }

    /// 离线自检（`DVPLAYER_COVER_TEST`）：用几张本地海报渲一张封面写盘，
    /// 不开界面也能核对构图和字体。
    @MainActor @discardableResult
    static func renderTest(imagePaths: [String], backdropPaths: [String] = [],
                           title: String, style: String, to path: String) -> Bool {
        registerFonts()
        let posters = imagePaths.compactMap { NSImage(contentsOfFile: $0) }
        let backdrops = backdropPaths.compactMap { NSImage(contentsOfFile: $0) }
        guard !posters.isEmpty || !backdrops.isEmpty,
              let image = LibraryCollageRenderer.compose(
                  LibraryCollageMaterial(posters: posters, backdrops: backdrops),
                  title: title,
                  style: LibraryCollageStyle(rawValue: style) ?? .slice),
              let tiff = image.tiffRepresentation,
              let rep = NSBitmapImageRep(data: tiff),
              let png = rep.representation(using: .png, properties: [:])
        else { return false }
        return (try? png.write(to: URL(fileURLWithPath: path))) != nil
    }
}

private struct LibraryCollageClient {
    let core: Core

    private static func art(_ item: MediaItem) -> String? {
        if let poster = item.posterPath, !poster.isEmpty { return poster }
        return backdrop(item)
    }

    private static func backdrop(_ item: MediaItem) -> String? {
        if let backdrop = item.backdropPath, !backdrop.isEmpty { return backdrop }
        return nil
    }

    struct ArtworkPaths {
        let posters: [String]
        let backdrops: [String]
    }

    func recentArtwork(libraryID: String, posters posterLimit: Int,
                       backdrops backdropLimit: Int) async -> ArtworkPaths {
        let query = ListQuery(sort: "added", descending: true)
        var items: [MediaItem] = []
        // Series and movie libraries both work; do not first query movie-only contents.
        if let page = try? await core.items(libraryID, page: 1, pageSize: 40, query: query) {
            items = page.items
        }
        if items.isEmpty, !Task.isCancelled,
           let page = try? await core.items(libraryID, page: 1, pageSize: 40) {
            items = page.items
        }

        var posters: [String] = []
        var backdrops: [String] = []
        var seenPosters = Set<String>()
        var seenBackdrops = Set<String>()
        for item in items {
            if posters.count < posterLimit, let poster = item.posterPath, !poster.isEmpty,
               seenPosters.insert(poster).inserted {
                posters.append(poster)
            }
            if backdrops.count < backdropLimit, let backdrop = item.backdropPath,
               !backdrop.isEmpty, seenBackdrops.insert(backdrop).inserted {
                backdrops.append(backdrop)
            }
            if posters.count >= posterLimit && backdrops.count >= backdropLimit { break }
        }
        // One usable image is enough: the renderer repeats it and each side falls
        // back to the other list when a library has only posters or only stills.
        if posters.isEmpty, let fallback = items.compactMap(Self.art).first {
            posters = [fallback]
        }
        if backdrops.isEmpty, let fallback = items.compactMap(Self.backdrop).first {
            backdrops = [fallback]
        }
        return ArtworkPaths(posters: posters, backdrops: backdrops)
    }
}
