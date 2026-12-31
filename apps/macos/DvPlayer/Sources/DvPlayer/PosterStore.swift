import AppKit
import CryptoKit
import DvCore

/// 海报加载：内存 → 磁盘 → 核心取地址再下载。
///
/// 图片接口要带鉴权头，`AsyncImage` 用不了，所以自己下载并按路径缓存。
/// 同一个路径并发请求只会真正下载一次。
actor PosterStore {
    static let shared = PosterStore()

    private var memory = NSCache<NSString, NSImage>()
    private var inflight: [String: Task<NSImage?, Never>] = [:]
    private var sessions: [String: URLSession] = [:]
    private let directory: URL

    init() {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        directory = base.appendingPathComponent("DvPlayer/posters", isDirectory: true)
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        memory.countLimit = 400

        // 磁盘缓存没有上限会一直涨：启动时按最旧清一次。
        Task.detached(priority: .utility) { [directory] in
            Self.trimDirectory(directory, limitBytes: 512 * 1024 * 1024)
        }
    }

    /// 目录超过上限就按修改时间从旧到新删，直到回到上限以内。
    private static func trimDirectory(_ directory: URL, limitBytes: Int64) {
        let keys: [URLResourceKey] = [.fileSizeKey, .contentModificationDateKey]
        guard let files = try? FileManager.default.contentsOfDirectory(
            at: directory, includingPropertiesForKeys: keys) else {
            return
        }

        var total: Int64 = 0
        var entries: [(url: URL, size: Int64, date: Date)] = []
        for file in files {
            guard let values = try? file.resourceValues(forKeys: Set(keys)),
                  let size = values.fileSize,
                  let date = values.contentModificationDate else {
                continue
            }
            total += Int64(size)
            entries.append((file, Int64(size), date))
        }

        guard total > limitBytes else { return }
        for entry in entries.sorted(by: { $0.date < $1.date }) {
            if total <= limitBytes { break }
            try? FileManager.default.removeItem(at: entry.url)
            total -= entry.size
        }
    }

    /// `width` 是显示宽度（像素，0 = 按用途默认）。缓存键带宽度：
    /// 同一张海报的网格缩略图和详情大图各存一份，不会互相顶掉。
    func image(path: String?, core: Core?, proxy: String? = nil,
               width: Int = 0, cacheNamespace: String = "", persist: Bool = true) async -> NSImage? {
        guard let path, !path.isEmpty else { return nil }
        let imageKey = width > 0 ? "\(width):\(path)" : path
        let key = cacheNamespace.isEmpty ? imageKey : "\(cacheNamespace)|\(imageKey)"

        if let cached = memory.object(forKey: key as NSString) {
            return cached
        }

        if let task = inflight[key] {
            return await task.value
        }

        let task = Task<NSImage?, Never> { [directory] in
            if persist {
                let url = directory.appendingPathComponent(Self.fileName(key))
                if let data = try? Data(contentsOf: url),
                   let image = NSImage(data: data) {
                    return Self.predecoded(image, pixels: Self.pixelSize(of: data))
                }
            }

            // 本机绝对路径 / file://（网盘索引刮削缓存的海报）：直接读本地文件，
            // 离线也能显示；仍走同一份内存 / 磁盘缓存。
            if path.hasPrefix("/") || path.hasPrefix("file://") {
                let localURL = path.hasPrefix("file://") ? URL(string: path) : URL(fileURLWithPath: path)
                if let localURL, let data = try? Data(contentsOf: localURL),
                   let image = NSImage(data: data) {
                    if persist {
                        try? data.write(to: directory.appendingPathComponent(Self.fileName(key)),
                                        options: .atomic)
                    }
                    return Self.predecoded(image, pixels: Self.pixelSize(of: data))
                }
                return nil
            }

            // 同步对象海报（syncobj:<id>，可能带源前缀）：先用现有对象缓存懒下载
            // 到本地再读，不把对象 ID 当成本地文件或 HTTP 地址。
            if let objectId = Self.objectId(from: path) {
                if let image = await Self.loadObject(
                    objectId: objectId, persist: persist, key: key, directory: directory) {
                    return image
                }
                return nil
            }

            // 完整 URL（每日推荐的 TMDB 图）：不经核心寻址，直接下载，
            // 代理用设置里的 TMDB 代理（对齐 Windows 的 DailyService.LoadImageAsync）。
            let direct = path.hasPrefix("https://") || path.hasPrefix("http://")
            // 豆瓣封面是 s_ratio 小图（约 140px 宽），16:9 卡上主体糊：
            // 换同路径的 l 大图（约 1080px），没有 l 时回退原地址
            // （与 Windows DailyService.LoadImageAsync 一致）。
            var candidates = [path]
            if direct, path.contains("/view/photo/s_ratio_poster/") {
                candidates.insert(path.replacingOccurrences(
                    of: "/view/photo/s_ratio_poster/", with: "/view/photo/l/"), at: 0)
            }
            for candidate in candidates {
                do {
                    let request: URLRequest
                    var proxyAddress: String?
                    if direct {
                        guard let url = URL(string: candidate) else { continue }
                        var req = URLRequest(url: url)
                        // 豆瓣图有防盗链：UA + Referer 才拿得到（头与 DailyImageCache 一致）。
                        req.setValue(DailyAPI.userAgent, forHTTPHeaderField: "User-Agent")
                        if url.host?.contains("douban") == true {
                            req.setValue("https://movie.douban.com/", forHTTPHeaderField: "Referer")
                        }
                        request = req
                        proxyAddress = proxy
                    } else {
                        guard let core,
                              let source = try? await core.imageSource(path, width: width) else {
                            return nil
                        }
                        if let objectId = source.objectId, !objectId.isEmpty {
                            let settings = AppSettings.load()
                            let result = SyncBridge.sync(op: "v2.object.cache", payload: [
                                "dataDir": AppSettings.directory.path,
                                "remote": [
                                    "baseUrl": settings.syncRemoteUrl ?? "",
                                    "username": settings.syncUsername ?? "",
                                    "password": settings.syncPassword ?? "",
                                    "allowHttp": settings.syncRemoteAllowHttp,
                                    "allowSelfSigned": false,
                                ],
                                "passphrase": settings.syncPassphrase ?? "",
                                "objectId": objectId,
                            ])
                            guard result["ok"] as? Bool == true,
                                  let data = result["data"] as? [String: Any],
                                  let localPath = data["path"] as? String,
                                  let dataBytes = try? Data(contentsOf: URL(fileURLWithPath: localPath)),
                                  let image = NSImage(data: dataBytes) else {
                                return nil
                            }
                            if persist {
                                try? dataBytes.write(to: directory.appendingPathComponent(Self.fileName(key)),
                                                     options: .atomic)
                            }
                            return Self.predecoded(image, pixels: Self.pixelSize(of: dataBytes))
                        }
                        // 核心已在本机缓存（catalog/... / syncobj:... 命中）时给 file://
                        // 地址：直接读本地文件，不把 file URL 交给 URLSession。
                        if source.url.hasPrefix("file://") {
                            guard let localURL = URL(string: source.url),
                                  let data = try? Data(contentsOf: localURL),
                                  let image = NSImage(data: data) else {
                                return nil
                            }
                            if persist {
                                try? data.write(to: directory.appendingPathComponent(Self.fileName(key)),
                                                 options: .atomic)
                            }
                            return Self.predecoded(image, pixels: Self.pixelSize(of: data))
                        }
                        guard var req = URL(string: source.url).map({ URLRequest(url: $0) }) else {
                            return nil
                        }
                        for header in source.headers {
                            req.setValue(header.value, forHTTPHeaderField: header.name)
                        }
                        // 飞牛 / Emby 前面的反代或 WAF 会把非 DVPlayer UA 挡成 403；
                        // 核心接口带 DVPlayer/<版本>，海报下载也得带同一个身份。
                        // 源自带的 User-Agent 优先（自定义源抓图可能要求特定 UA）。
                        if !source.headers.contains(where: {
                            $0.name.caseInsensitiveCompare("User-Agent") == .orderedSame
                        }) {
                            let version = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? ""
                            let userAgent = version.isEmpty ? "DVPlayer" : "DVPlayer/\(version)"
                            req.setValue(userAgent, forHTTPHeaderField: "User-Agent")
                        }
                        request = req
                        proxyAddress = source.proxy
                    }
                    let (data, response) = try await session(for: proxyAddress).data(for: request)
                    guard (response as? HTTPURLResponse)?.statusCode ?? 200 < 300,
                          let image = NSImage(data: data) else {
                        continue
                    }
                    // 先写临时文件再改名：下载中断不会留下半张坏图（一直空白）。
                    if persist {
                        try? data.write(to: directory.appendingPathComponent(Self.fileName(key)),
                                        options: .atomic)
                    }
                    // 后台解码（本任务不在主线程）：主线程首绘只剩贴图，
                    // 冷缓存首屏 / 首滚不再叠一波 JPEG 解码突发。
                    return Self.predecoded(image, pixels: Self.pixelSize(of: data))
                } catch {
                    NSLog("[DvPlayer] 海报加载失败 \(path)：\(error.localizedDescription)")
                }
            }
            return nil
        }

        inflight[key] = task
        let image = await task.value
        inflight[key] = nil
        if let image {
            memory.setObject(image, forKey: key as NSString)
        }
        return image
    }

    /// `syncobj:<id>` 或 `<source>:syncobj:<id>` → 对象 ID。
    private static func objectId(from path: String) -> String? {
        if path.hasPrefix("syncobj:") {
            let id = String(path.dropFirst("syncobj:".count))
            return id.isEmpty ? nil : id
        }
        if let range = path.range(of: ":syncobj:") {
            let id = String(path[range.upperBound...])
            return id.isEmpty ? nil : id
        }
        return nil
    }

    /// 用现有 `v2.object.cache` 懒下载同步对象到本地，再读入同一份海报缓存。
    private static func loadObject(objectId: String, persist: Bool, key: String,
                                   directory: URL) async -> NSImage? {
        let settings = AppSettings.load()
        let result = SyncBridge.sync(op: "v2.object.cache", payload: [
            "dataDir": AppSettings.directory.path,
            "remote": [
                "baseUrl": settings.syncRemoteUrl ?? "",
                "username": settings.syncUsername ?? "",
                "password": settings.syncPassword ?? "",
                "allowHttp": settings.syncRemoteAllowHttp,
                "allowSelfSigned": false,
            ],
            "passphrase": settings.syncPassphrase ?? "",
            "objectId": objectId,
        ])
        guard result["ok"] as? Bool == true,
              let data = result["data"] as? [String: Any],
              let localPath = data["path"] as? String,
              let bytes = try? Data(contentsOf: URL(fileURLWithPath: localPath)),
              let image = NSImage(data: bytes) else {
            return nil
        }
        if persist {
            try? bytes.write(to: directory.appendingPathComponent(Self.fileName(key)),
                             options: .atomic)
        }
        return Self.predecoded(image, pixels: Self.pixelSize(of: bytes))
    }

    /// 按服务器的代理设置挑 URLSession：海报和播放走同一个代理。
    /// 没设代理就用 shared，别为每张图新建会话。
    private func session(for proxy: String?) -> URLSession {
        guard var address = proxy?.trimmingCharacters(in: .whitespaces), !address.isEmpty else {
            return .shared
        }
        if !address.contains("://") {
            address = "http://" + address
        }
        if let cached = sessions[address] {
            return cached
        }

        guard let url = URL(string: address), let host = url.host else {
            return .shared
        }

        let port = url.port ?? 8080
        let configuration = URLSessionConfiguration.default
        configuration.connectionProxyDictionary = [
            "HTTPEnable": true,
            "HTTPProxy": host,
            "HTTPPort": port,
            "HTTPSEnable": true,
            "HTTPSProxy": host,
            "HTTPSPort": port,
        ]
        let built = URLSession(configuration: configuration)
        sessions[address] = built
        return built
    }

    /// 后台预解码：把原图画进一块新的位图表示，JPEG / PNG 的解码在这一步
    /// 完成（跑在取图任务里，不在主线程）。返回图的尺寸与原图一致，只是
    /// 表示从「懒解码的数据」换成「已解码的位图」——主线程首绘直接贴图，
    /// 冷缓存首滚不再叠一波解码突发（对齐 Windows PosterLoader 的
    /// `BitmapCacheOption.OnLoad` 口径）。
    ///
    /// 像素尺寸必须由调用方从原始字节解析（见 `pixelSize(of:)`），不能问
    /// `NSImage` 要：`representations` / `size` 一访问就把整张图惰性解码
    /// 拉起来，等于白挪。也正因为不碰表示，动图等多表示文件原样返回。
    static func predecoded(_ image: NSImage, pixels: CGSize?) -> NSImage {
        guard let pixels, pixels.width >= 1, pixels.height >= 1,
              let rep = NSBitmapImageRep(bitmapDataPlanes: nil,
                                         pixelsWide: Int(pixels.width),
                                         pixelsHigh: Int(pixels.height),
                                         bitsPerSample: 8, samplesPerPixel: 4,
                                         hasAlpha: true, isPlanar: false,
                                         colorSpaceName: .deviceRGB,
                                         bytesPerRow: 0, bitsPerPixel: 0),
              let context = NSGraphicsContext(bitmapImageRep: rep) else {
            return image
        }

        // 画进位图即完成源图解码。NSGraphicsContext.current 是线程局部的，
        // 取图任务各自一条线程，互不干扰；用完还原。
        let previous = NSGraphicsContext.current
        NSGraphicsContext.current = context
        image.draw(in: NSRect(origin: .zero, size: pixels))
        NSGraphicsContext.current = previous

        // 输出图的点数尺寸用像素尺寸：消费方都是 resizable + 显式 frame，
        // 只看宽高比；不用 image.size 是因为带 DPI 元数据的 JPEG 会换算点数。
        let out = NSImage(size: NSSize(width: pixels.width, height: pixels.height))
        out.addRepresentation(rep)
        return out
    }

    /// 从图片字节流解析像素尺寸（PNG IHDR / JPEG SOF 段），纯字节读取，
    /// 不触发任何解码。识别不了的格式（动图等）返回 nil，调用方原样用图。
    static func pixelSize(of data: Data) -> CGSize? {
        // Data 切片 startIndex 未必是 0，必要时归一化，下面按绝对偏移读。
        let d = data.startIndex == 0 ? data : Data(data)
        // PNG：8 字节签名后第一个 chunk 是 IHDR，宽高 big-endian 在 16..24。
        if d.count >= 24,
           d[0] == 0x89, d[1] == 0x50, d[2] == 0x4E, d[3] == 0x47,
           d[12] == 0x49, d[13] == 0x48, d[14] == 0x44, d[15] == 0x52 {
            let w = UInt32(d[16]) << 24 | UInt32(d[17]) << 16
                  | UInt32(d[18]) << 8 | UInt32(d[19])
            let h = UInt32(d[20]) << 24 | UInt32(d[21]) << 16
                  | UInt32(d[22]) << 8 | UInt32(d[23])
            return CGSize(width: CGFloat(w), height: CGFloat(h))
        }

        // JPEG：SOI 之后逐段扫，SOF0..SOF15（除 C4 DHT / C8 JPG / CC DAC）
        // 段里带高宽：段长(2) + 精度(1) + 高(2) + 宽(2)。
        guard d.count >= 4, d[0] == 0xFF, d[1] == 0xD8 else { return nil }
        let n = d.count
        var i = 2
        while i + 1 < n {
            guard d[i] == 0xFF else { i += 1; continue }
            // 段标记前可能有填充字节（连续 0xFF），先跳过。
            var m = i + 1
            while m + 1 < n, d[m] == 0xFF { m += 1 }
            guard m + 1 < n else { break }
            let marker = d[m]
            // 无段长的独立标记：TEM、RST0..7、SOI、EOI。
            if marker == 0x01 || (0xD0...0xD9).contains(marker) {
                i = m + 1
                continue
            }
            // SOS 之后是熵编码数据，没有段结构了；单帧 JPEG 的 SOF 必在 SOS 前。
            if marker == 0xDA { break }
            guard m + 2 < n else { break }
            // 段结构：FF <marker> <len 2B> <payload>；len 含自身 2 字节。
            let len = Int(d[m + 1]) << 8 | Int(d[m + 2])
            if (0xC0...0xCF).contains(marker),
               marker != 0xC4, marker != 0xC8, marker != 0xCC, m + 8 < n {
                // SOF payload：精度(1) + 高(2) + 宽(2)，从 m+3 起。
                let h = Int(d[m + 4]) << 8 | Int(d[m + 5])
                let w = Int(d[m + 6]) << 8 | Int(d[m + 7])
                return CGSize(width: CGFloat(w), height: CGFloat(h))
            }
            i = m + 1 + len
        }
        return nil
    }

    private static func fileName(_ path: String) -> String {
        let digest = SHA256.hash(data: Data(path.utf8))
        return digest.map { String(format: "%02x", $0) }.joined() + ".img"
    }
}
