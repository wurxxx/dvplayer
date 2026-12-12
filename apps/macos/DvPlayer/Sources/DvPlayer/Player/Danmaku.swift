import Foundation
import DvCore
import CryptoKit

/// 一条弹幕（弹弹play 的 `<d p="…">` / v2 JSON 的 `{"p":…,"m":…}`）。
struct DanmakuComment: Sendable {
    /// 出现时间（秒）。
    let time: Double
    /// 1–3 滚动，4 底部，5 顶部。
    let mode: Int
    let size: Int
    /// 0xRRGGBB。
    let color: Int
    let text: String
}

/// 手动搜索的一条候选：片名 + 年份 + 这一集的标题。
struct DanmakuSearchResult: Sendable, Equatable {
    let animeTitle: String
    let year: Int?
    let episodeTitle: String
    let episodeId: Int
}

enum DanmakuError: LocalizedError {
    case notMatched
    /// 电影按片名去库里找剧场版，没找到对得上的条目。
    case noMovie
    /// 状态码 + 服务器给的 `X-Error-Message`（`Invalid AppId` 这类，没给就是空）。
    case http(Int, String)
    case empty
    /// 响应 / 文件过大（准则：每个下载都有大小上限）。
    case tooLarge
    /// 源地址拼不出合法 URL（地址含空格 / 控制字符这类非法字符）。
    case invalidAddress

    var errorDescription: String? {
        switch self {
            case .notMatched:
                return "弹弹play 没匹配到这一集"
            case .noMovie:
                return "弹弹play 库里没有这部片"
            case .http(let code, let detail):
                return detail.isEmpty
                    ? "弹弹play 返回 HTTP \(code)"
                    : "弹弹play 返回 HTTP \(code)（\(detail)）"
            case .empty:
                return "这一集没有弹幕"
            case .tooLarge:
                return "弹幕接口返回过大"
            case .invalidAddress:
                return "弹幕地址无效"
        }
    }
}

/// 从搜索结果里挑 episodeId / 拍平手动搜索候选。
///
/// 年份只调顺序：候选里带 `year` 且同年（±1）的排前面；一条都没有年份信息时
/// 维持服务器顺序，不会因为年份反而搜不到。
enum DanmakuMatch {
    static let maxSearchResults = 60

    /// 片名比对：去掉空白和标点再比，全半角 / 空格差异不影响。
    static func normalized(_ title: String) -> String {
        title.lowercased().filter { $0.isLetter || $0.isNumber }
    }

    /// 标题里是不是这一集：「第1」不能命中「第10」，数字后面还是数字就不算。
    /// 也兼容「第 1 集」这种中间带空格的写法。
    static func matchesEpisode(_ title: String, _ episode: Int) -> Bool {
        let number = String(episode)
        for prefix in ["第", "第 "] {
            let needle = prefix + number
            var searchRange = title.startIndex..<title.endIndex
            while let range = title.range(of: needle, range: searchRange) {
                if range.upperBound == title.endIndex || !title[range.upperBound].isNumber {
                    return true
                }
                searchRange = range.upperBound..<title.endIndex
            }
        }
        return false
    }

    static func year(of anime: [String: Any]) -> Int? {
        let raw: String?
        if let value = anime["year"] as? String {
            raw = value
        } else if let value = anime["year"] as? NSNumber {
            raw = value.stringValue
        } else {
            raw = nil
        }
        guard let year = raw.flatMap({ Int($0.prefix(4)) }), (1900...2100).contains(year) else {
            return nil
        }
        return year
    }

    static func orderedAnimes(_ animes: [[String: Any]], preferYear: Int?) -> [[String: Any]] {
        guard let preferYear else { return animes }
        var matched: [[String: Any]] = []
        var rest: [[String: Any]] = []
        for anime in animes {
            if let year = year(of: anime), abs(year - preferYear) <= 1 {
                matched.append(anime)
            } else {
                rest.append(anime)
            }
        }
        return matched + rest
    }

    /// 找这一集的 episodeId（先按集号匹配标题，再按顺序兜底）。
    static func episodeId(from animes: [[String: Any]], episode: Int,
                          preferYear: Int?) -> Int? {
        for anime in orderedAnimes(animes, preferYear: preferYear) {
            guard let episodes = anime["episodes"] as? [[String: Any]], !episodes.isEmpty else {
                continue
            }
            for item in episodes {
                let title = item["episodeTitle"] as? String ?? ""
                if matchesEpisode(title, episode), let id = item["episodeId"] as? Int {
                    return id
                }
            }
            if episodes.indices.contains(episode - 1),
               let id = episodes[episode - 1]["episodeId"] as? Int {
                return id
            }
            if let id = episodes.first?["episodeId"] as? Int {
                return id
            }
        }
        return nil
    }

    /// 电影（剧场版）没有集号：只认 `type == "movie"` 且片名对得上的条目。
    static func movieEpisodeId(from animes: [[String: Any]], title: String,
                               preferYear: Int?) -> Int? {
        let wanted = normalized(title)
        for anime in orderedAnimes(animes, preferYear: preferYear) {
            guard (anime["type"] as? String) == "movie" else { continue }
            let name = normalized(anime["animeTitle"] as? String ?? "")
            guard name == wanted else { continue }
            if let episodes = anime["episodes"] as? [[String: Any]],
               let id = episodes.first?["episodeId"] as? Int {
                return id
            }
        }
        return nil
    }

    /// 手动搜索：把结果拍平成「一部片 × 一集」的候选列表。
    static func searchResults(from animes: [[String: Any]],
                              preferYear: Int?) -> [DanmakuSearchResult] {
        var out: [DanmakuSearchResult] = []
        for anime in orderedAnimes(animes, preferYear: preferYear) {
            guard let title = anime["animeTitle"] as? String,
                  let episodes = anime["episodes"] as? [[String: Any]] else { continue }
            let year = year(of: anime)
            for item in episodes {
                guard let id = item["episodeId"] as? Int else { continue }
                out.append(DanmakuSearchResult(animeTitle: title, year: year,
                                               episodeTitle: item["episodeTitle"] as? String ?? "",
                                               episodeId: id))
                if out.count >= maxSearchResults { return out }
            }
        }
        return out
    }
}

/// 弹弹play v2 客户端（AppId + 签名鉴权）。
///
/// 做四件事：按「剧名 + 集号」找 episodeId、取这一集的弹幕、手动搜索、检测源。
/// 鉴权三件套：`X-AppId` / `X-Timestamp` / `X-Signature`，
/// 签名 = Base64(SHA256(AppId + Timestamp + Path + AppSecret))。
///
/// 每个请求都有超时和响应大小上限；日志里不打印地址和请求头。
final class DanmakuService {
    static let shared = DanmakuService()

    private let session: URLSession
    /// 搜索响应上限；弹幕体上限放宽到 8 MB。
    private let searchLimit = 512 * 1024
    private let commentLimit = 8 * 1024 * 1024
    private let pingLimit = 64 * 1024

    init(session: URLSession? = nil) {
        if let session {
            self.session = session
            return
        }
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 15
        config.timeoutIntervalForResource = 30
        self.session = URLSession(configuration: config)
    }

    /// 内置源允许用环境变量指到本地 mock（自检 / 调试）；自定义源用用户填的地址。
    private func base(for settings: DanmakuSettings) -> String {
        let selected = settings.activeSourceUrl
        if selected == DanmakuSource.builtInURL,
           let override = ProcessInfo.processInfo.environment["DVPLAYER_DANDANPLAY_BASE"],
           override.hasPrefix("http") {
            return override
        }
        return selected.replacingOccurrences(of: "/+$", with: "", options: .regularExpression)
    }

    /// 鉴权三件套：`X-AppId` / `X-Timestamp` / `X-Signature`。
    /// 自定义源没有内置凭据时只发通用头，不把内置凭据签给第三方地址。
    private func headers(path: String, appId: String, appSecret: String) -> [String: String] {
        var headers = [
            "Accept": "application/json",
            "User-Agent": "DVPlayer/1.0",
        ]
        guard !appId.isEmpty, !appSecret.isEmpty else { return headers }
        let timestamp = String(Int(Date().timeIntervalSince1970))
        let raw = appId + timestamp + path + appSecret
        let digest = SHA256.hash(data: Data(raw.utf8))
        headers["X-AppId"] = appId
        headers["X-Timestamp"] = timestamp
        headers["X-Signature"] = Data(digest).base64EncodedString()
        return headers
    }

    private func searchAnimes(anime: String, episode: Int, settings: DanmakuSettings,
                              appId: String, appSecret: String) async throws -> [[String: Any]] {
        let path = "/api/v2/search/episodes"
        guard var components = URLComponents(string: base(for: settings) + path) else {
            throw DanmakuError.invalidAddress
        }
        components.queryItems = [
            URLQueryItem(name: "anime", value: anime),
            URLQueryItem(name: "episode", value: String(episode)),
        ]
        let data = try await get(components: components, path: path, appId: appId,
                                 appSecret: appSecret, limit: searchLimit)
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let animes = root["animes"] as? [[String: Any]] else {
            throw DanmakuError.notMatched
        }
        return animes
    }

    /// 按「剧名 + 集号」取弹幕；电影传 `episode == nil`。
    func fetch(title: String, episode: Int?, year: Int?, settings: DanmakuSettings,
               appId: String, appSecret: String) async throws -> (episodeId: Int, comments: [DanmakuComment]) {
        let s = settings.normalized()
        let preferYear = s.matchYear ? year : nil
        let animes = try await searchAnimes(anime: title, episode: episode ?? 1,
                                            settings: s, appId: appId, appSecret: appSecret)
        let episodeId: Int
        if let episode {
            guard let id = DanmakuMatch.episodeId(from: animes, episode: episode,
                                                  preferYear: preferYear) else {
                throw DanmakuError.notMatched
            }
            episodeId = id
        } else {
            guard let id = DanmakuMatch.movieEpisodeId(from: animes, title: title,
                                                       preferYear: preferYear) else {
                throw DanmakuError.noMovie
            }
            episodeId = id
        }
        let comments = try await comments(episodeId: episodeId, settings: s,
                                          appId: appId, appSecret: appSecret)
        return (episodeId, comments)
    }

    /// 手动搜索：返回候选列表（最多 60 条）。
    func search(title: String, episode: Int?, year: Int?, settings: DanmakuSettings,
                appId: String, appSecret: String) async throws -> [DanmakuSearchResult] {
        let s = settings.normalized()
        let animes = try await searchAnimes(anime: title, episode: episode ?? 1,
                                            settings: s, appId: appId, appSecret: appSecret)
        let preferYear = s.matchYear ? year : nil
        return DanmakuMatch.searchResults(from: animes, preferYear: preferYear)
    }

    /// 取一集的弹幕并解析。
    func comments(episodeId: Int, settings: DanmakuSettings,
                  appId: String, appSecret: String) async throws -> [DanmakuComment] {
        let s = settings.normalized()
        let path = "/api/v2/comment/\(episodeId)"
        guard var components = URLComponents(string: base(for: s) + path) else {
            throw DanmakuError.invalidAddress
        }
        components.queryItems = [
            URLQueryItem(name: "withRelated", value: "true"),
            URLQueryItem(name: "chConvert", value: String(s.convert.chConvert)),
        ]
        let data = try await get(components: components, path: path, appId: appId,
                                 appSecret: appSecret, limit: commentLimit)
        let comments = DanmakuParser.parse(data)
        guard !comments.isEmpty else { throw DanmakuError.empty }
        return comments
    }

    /// 检测源是否连通：任意 HTTP 响应都算「连通」（401/400 说明服务在），
    /// 超时 / DNS 失败才算不通。结果直接给用户看，不落日志。
    func ping(url: String) async -> String {
        let trimmed = url.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "/+$", with: "", options: .regularExpression)
        guard var components = URLComponents(string: trimmed + "/api/v2/search/episodes") else {
            return "地址无效"
        }
        components.queryItems = [
            URLQueryItem(name: "anime", value: "test"),
            URLQueryItem(name: "episode", value: "1"),
        ]
        guard let target = components.url else { return "地址无效" }
        var request = URLRequest(url: target)
        request.timeoutInterval = 6
        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else { return "连接失败" }
            if data.count > pingLimit { return "响应过大" }
            return http.statusCode >= 500 ? "HTTP \(http.statusCode)" : "连通（HTTP \(http.statusCode)）"
        } catch {
            return error.localizedDescription
        }
    }

    private func get(components: URLComponents, path: String, appId: String,
                     appSecret: String, limit: Int) async throws -> Data {
        guard let url = components.url else { throw DanmakuError.notMatched }
        var request = URLRequest(url: url)
        request.timeoutInterval = 15
        for (key, value) in headers(path: path, appId: appId, appSecret: appSecret) {
            request.setValue(value, forHTTPHeaderField: key)
        }
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw DanmakuError.notMatched }
        guard http.statusCode == 200 else {
            // X-Error-Message 是服务器给的任意文本，会进 toast / 状态栏：先清洗
            // （口径同 Android sanitizeErrorDetail / Windows Danmaku.cs）。
            throw DanmakuError.http(http.statusCode,
                                    Self.sanitizeErrorDetail(http.value(forHTTPHeaderField: "X-Error-Message") ?? ""))
        }
        guard data.count <= limit else { throw DanmakuError.tooLarge }
        return data
    }

    /// X-Error-Message 是服务器给的任意文本：去控制字符（防终端 / toast 注入）、
    /// 收首尾空白、限长，别把乱码或超长串直接甩给用户。口径同 Android 的
    /// sanitizeErrorDetail 与 Windows Danmaku.cs 的 SanitizeErrorDetail
    /// （ISO 控制字符：U+0000–U+001F、U+007F–U+009F）。
    private static func sanitizeErrorDetail(_ raw: String) -> String {
        if raw.isEmpty { return "" }
        let cleaned = String(raw.unicodeScalars.filter { scalar in
            let value = scalar.value
            return !(value <= 0x1F || (value >= 0x7F && value <= 0x9F))
        }).trimmingCharacters(in: .whitespacesAndNewlines)
        let max = 200
        return cleaned.count > max ? String(cleaned.prefix(max)) + "…" : cleaned
    }
}

/// 弹幕体解析。
///
/// 弹弹play v2 的 `/api/v2/comment` 现在只回 JSON
/// （`{"count":N,"comments":[{"p":"time,mode,color,uid","m":"text"}]}`），
/// 老版本回 XML（`<i><d p="time,mode,size,color,…">text</d></i>`）。两种都认。
enum DanmakuParser {
    static func parse(_ data: Data) -> [DanmakuComment] {
        if let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
           let list = root["comments"] as? [[String: Any]] {
            let comments = list.compactMap(comment(from:))
            if !comments.isEmpty { return comments }
        }
        return DanmakuXML.parse(data)
    }

    /// v2 的 `p` 只有 4 段（时间,模式,颜色,用户），没有字号。
    private static func comment(from item: [String: Any]) -> DanmakuComment? {
        guard let raw = item["p"] as? String,
              let text = (item["m"] as? String)?
                  .trimmingCharacters(in: .whitespacesAndNewlines),
              !text.isEmpty else { return nil }

        let fields = raw.split(separator: ",", omittingEmptySubsequences: false)
        guard fields.count >= 4,
              let time = Double(fields[0]),
              let mode = Int(fields[1]) else { return nil }

        var size = 0
        var color = 0
        if fields.count >= 8 {
            guard let xmlSize = Int(fields[2]), let xmlColor = Int(fields[3]) else { return nil }
            size = xmlSize
            color = xmlColor
        } else {
            guard let jsonColor = Int(fields[2]) else { return nil }
            color = jsonColor
        }

        return DanmakuComment(time: time, mode: mode, size: size, color: color, text: text)
    }
}

/// 弹幕 XML (`<i><d p="time,mode,size,color,…">text</d>`) 解析。
enum DanmakuXML {
    static func parse(_ data: Data) -> [DanmakuComment] {
        let parser = XMLParser(data: data)
        let delegate = Delegate()
        parser.delegate = delegate
        parser.parse()
        return delegate.comments
    }

    private final class Delegate: NSObject, XMLParserDelegate {
        var comments: [DanmakuComment] = []
        private var currentAttributes: String?
        private var currentText = ""

        func parser(_ parser: XMLParser, didStartElement elementName: String,
                     namespaceURI: String?, qualifiedName qName: String?,
                     attributes attributeDict: [String: String]) {
            guard elementName == "d" else { return }
            currentAttributes = attributeDict["p"]
            currentText = ""
        }

        func parser(_ parser: XMLParser, foundCharacters string: String) {
            guard currentAttributes != nil else { return }
            currentText += string
        }

        func parser(_ parser: XMLParser, didEndElement elementName: String,
                     namespaceURI: String?, qualifiedName qName: String?) {
            guard elementName == "d", let raw = currentAttributes else { return }
            currentAttributes = nil

            let fields = raw.split(separator: ",", omittingEmptySubsequences: false)
            guard fields.count >= 4,
                  let time = Double(fields[0]),
                  let mode = Int(fields[1]),
                  let size = Int(fields[2]),
                  let color = Int(fields[3]) else { return }

            let text = currentText.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !text.isEmpty else { return }
            comments.append(DanmakuComment(time: time, mode: mode, size: size,
                                           color: color, text: text))
        }
    }
}

/// 本地弹幕文件导入：xml / json / ass（ssa）。
///
/// 只在本次播放生效，不写设置。文件大小上限 20 MB，解析条数上限 10 万；
/// 排版本来只取 1000 条，这里防的是损坏 / 恶意文件。
enum DanmakuImport {
    static let maxBytes = 20 * 1024 * 1024
    static let maxComments = 100_000

    private static let tagPattern = try! NSRegularExpression(pattern: "\\{[^}]*\\}")
    private static let colorPattern = try! NSRegularExpression(pattern: "\\\\c&H([0-9A-Fa-f]{6})&")
    private static let sizePattern = try! NSRegularExpression(pattern: "\\\\fs(\\d+)")

    static func parse(fileName: String, data: Data) throws -> [DanmakuComment] {
        guard data.count <= maxBytes else { throw DanmakuError.tooLarge }
        guard let text = String(data: data, encoding: .utf8), !text.isEmpty else {
            throw DanmakuError.empty
        }
        let body = text.hasPrefix("\u{FEFF}") ? String(text.dropFirst()) : text
        let ext = (fileName as NSString).pathExtension.lowercased()
        let comments: [DanmakuComment]
        switch ext {
            case "ass", "ssa":
                comments = parseAss(body)
            case "xml":
                comments = DanmakuParser.parse(data)
            case "json":
                comments = DanmakuParser.parse(data)
            default:
                let trimmed = body.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmed.hasPrefix("<") || trimmed.hasPrefix("{") {
                    comments = DanmakuParser.parse(data)
                } else if body.contains("[Events]") {
                    comments = parseAss(body)
                } else {
                    comments = DanmakuParser.parse(data)
                }
        }
        let capped = Array(comments.prefix(maxComments))
        guard !capped.isEmpty else {
            throw DanmakuError.empty
        }
        return capped
    }

    private static func parseAss(_ text: String) -> [DanmakuComment] {
        var out: [DanmakuComment] = []
        for line in text.split(separator: "\n", omittingEmptySubsequences: false) {
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            guard trimmed.lowercased().hasPrefix("dialogue:") else { continue }
            let afterColon = trimmed.dropFirst("Dialogue:".count)
            // 前 9 段是时间 / 样式 / 边距，最后一段是文本；文本里的逗号不算分隔符。
            let fields = afterColon.split(separator: ",", maxSplits: 9,
                                          omittingEmptySubsequences: false)
            guard fields.count >= 10 else { continue }
            guard let start = assSeconds(String(fields[1])) else { continue }
            let rawText = String(fields[9])
            let body = clean(rawText)
            guard !body.isEmpty else { continue }

            let mode: Int
            if rawText.contains("\\move(") {
                mode = 1
            } else if rawText.contains("\\an8") {
                mode = 5
            } else if rawText.contains("\\an2") {
                mode = 4
            } else {
                mode = 1
            }
            // 拆步：链式 flatMap+map+?? 的单表达式在新版 Swift 编译器下
            // type-check 超时（CI mac 打包 error: unable to type-check ...）。
            let colorHex = firstMatch(colorPattern, in: rawText).flatMap { Int($0, radix: 16) }
            let color: Int
            if let bgr = colorHex {
                color = ((bgr & 0xFF) << 16) | (bgr & 0xFF00) | ((bgr >> 16) & 0xFF)
            } else {
                color = 0xFFFFFF
            }
            let size = firstMatch(sizePattern, in: rawText).flatMap { Int($0) } ?? 0
            out.append(DanmakuComment(time: start, mode: mode, size: min(200, max(0, size)),
                                      color: color, text: body))
        }
        return out
    }

    /// `h:mm:ss.cc` → 秒；按实际段数从右往左读。
    private static func assSeconds(_ raw: String) -> Double? {
        let parts = raw.trimmingCharacters(in: .whitespaces)
            .replacingOccurrences(of: ",", with: ".")
            .split(separator: ":")
        guard (2...3).contains(parts.count),
              let seconds = Double(parts[parts.count - 1]),
              let minutes = Double(parts[parts.count - 2]) else { return nil }
        var hours = 0.0
        if parts.count == 3 {
            guard let parsed = Double(parts[0]) else { return nil }
            hours = parsed
        }
        return hours * 3600 + minutes * 60 + seconds
    }

    private static func clean(_ text: String) -> String {
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        var body = tagPattern.stringByReplacingMatches(in: text, range: range, withTemplate: "")
        body = body.replacingOccurrences(of: "\\N", with: " ")
            .replacingOccurrences(of: "\\n", with: " ")
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
        return body.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func firstMatch(_ pattern: NSRegularExpression, in text: String) -> String? {
        let range = NSRange(text.startIndex..<text.endIndex, in: text)
        guard let match = pattern.firstMatch(in: text, range: range),
              match.numberOfRanges > 1,
              let found = Range(match.range(at: 1), in: text) else { return nil }
        return String(text[found])
    }
}

/// 已排进 ASS 的一条弹幕，自检用它验证同一条轨道上没有重叠。
struct DanmakuLayoutEvent: Sendable {
    let start: Double
    let end: Double
    let lane: Int
    let textWidth: Double
    let fixed: Bool
    let velocity: Double
}

/// 一次排版的结果：轨道数、显示 / 丢弃条数，以及每条弹幕的落点。
struct DanmakuLayoutStats: Sendable {
    let lanes: Int
    let shown: Int
    let dropped: Int
    let events: [DanmakuLayoutEvent]
}

/// 弹幕 → ASS。滚动 / 顶部 / 底部统一轨道，避免同一行叠字。
///
/// 排版与 Windows 端 `DanmakuAss.Layout` 对齐：
/// - 区域只收缩可用高度，字号由 fontPercent 单独控制；
/// - 固定弹幕（顶 / 底）先占 4 秒轨道窗口，滚动弹幕整段避开；
/// - 滚动按恒定像素速度移动（100% 平均约 9 秒一屏），同轨前后两条不会追尾；
/// - 轨道占满时丢弃这一条，不再回落到第 0 轨硬叠；
/// - 延迟 / 行距 / 行数 / 类型筛选 / 固定转浮动 / 不透明度 / 描边 / 字体都写进 ASS。
enum DanmakuAss {
    static let width = 1920.0
    static let height = 1080.0

    /// 最多写多少条：按全片时间均匀取样，不再只取最早的 3000 条。
    private static let maxComments = 1000

    /// 100% 速度下滚动弹幕的横向像素速度，平均一条约 9 秒划过一屏。
    private static let baseScrollVelocity = 260.0

    /// 同一条轨道上前后两条滚动弹幕之间至少留的像素空隙。
    private static let gapWidth = 72.0

    /// 排版版本：算法变了就换缓存名，旧缓存不能再被读到。
    private static let layoutVersion = 3

    /// 写进缓存目录，返回文件路径。缓存名带设置的指纹：
    /// 任意一项变了就是另一份 ASS，不会读到旧设置的文件。
    static func write(comments: [DanmakuComment], episodeId: Int,
                      settings: DanmakuSettings) -> URL? {
        let s = settings.normalized()
        let folder = cacheFolder
        try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let url = folder.appendingPathComponent(
            "DVPlayer-danmaku-\(episodeId)-v\(layoutVersion)-\(fingerprint(s)).ass")

        let (ass, stats) = layout(comments, settings: s)
        do {
            try ass.write(to: url, atomically: true, encoding: .utf8)
            cleanupOlderCaches(episodeId: episodeId, current: url)
            NSLog("[Danmaku] ass area=\(s.areaPercent) font=\(s.fontPercent) "
                + "speed=\(s.speedPercent) delay=\(s.delaySeconds) lanes=\(s.lanes) "
                + "lanesUsed=\(stats.lanes) shown=\(stats.shown) dropped=\(stats.dropped) "
                + "file=\(url.lastPathComponent)")
            return url
        } catch {
            NSLog("[Danmaku] 写 ASS 失败：\(error.localizedDescription)")
            return nil
        }
    }

    /// 同一集的旧参数文件删掉，别让缓存目录随调设置越积越多。
    private static func cleanupOlderCaches(episodeId: Int, current: URL) {
        let folder = cacheFolder
        let fm = FileManager.default
        let prefix = "DVPlayer-danmaku-\(episodeId)-"
        if let files = try? fm.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil) {
            for file in files
            where file.lastPathComponent.hasPrefix(prefix)
                && file.lastPathComponent.hasSuffix(".ass")
                && file != current {
                try? fm.removeItem(at: file)
            }
        }
        // 早期版本的名字，没有参数后缀。
        let legacy = folder.appendingPathComponent("DVPlayer-danmaku-\(episodeId).ass")
        try? fm.removeItem(at: legacy)
    }

    static var cacheFolder: URL {
        let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        return base.appendingPathComponent("DvPlayer/danmaku", isDirectory: true)
    }

    static func build(_ comments: [DanmakuComment], settings: DanmakuSettings) -> String {
        layout(comments, settings: settings.normalized()).ass
    }

    /// 自检用：和 ASS 一起返回排版统计（轨道数、显示 / 丢弃条数、每条落点）。
    static func buildDetailed(_ comments: [DanmakuComment], settings: DanmakuSettings)
        -> (ass: String, stats: DanmakuLayoutStats) {
        layout(comments, settings: settings.normalized())
    }

    /// 设置指纹：影响 ASS 的字段全算进去，改一项就换缓存名。
    static func fingerprint(_ settings: DanmakuSettings) -> String {
        let s = settings
        let raw = [
            String(s.areaPercent), String(s.fontPercent), String(s.speedPercent),
            String(s.opacityPercent), String(s.strokeWidth), String(s.lineSpacingPercent),
            String(s.delaySeconds), String(s.lanes), s.font.rawValue,
            s.showFloating ? "1" : "0", s.showTop ? "1" : "0", s.showBottom ? "1" : "0",
            s.fixedToScroll ? "1" : "0",
            s.blockKeywords.joined(separator: "\u{1F}"),
        ].joined(separator: "|")
        var hash: UInt64 = 1469598103934665603
        for byte in raw.utf8 {
            hash ^= UInt64(byte)
            hash = hash &* 1099511628211
        }
        return String(format: "%08x", UInt32(truncatingIfNeeded: hash))
    }

    /// 统一轨道排版：滚动 / 顶部 / 底部共用同一份轨道。
    private static func layout(_ comments: [DanmakuComment], settings: DanmakuSettings)
        -> (ass: String, stats: DanmakuLayoutStats) {
        let s = settings.normalized()
        let areaClamped = s.areaPercent
        let scale = Double(areaClamped) / 100.0
        let usableHeight = height * scale
        let fontScale = Double(s.fontPercent) / 100.0
        let baseLine = min(108.0, max(40.0, (62.0 * fontScale).rounded()))
        let lineHeight = min(160.0, max(32.0, (baseLine * Double(s.lineSpacingPercent) / 100).rounded()))
        let scrollInset = min(30.0, max(6.0, (30.0 * scale).rounded()))

        let autoLanes = max(1, Int((usableHeight - scrollInset - lineHeight * 0.5) / lineHeight))
        let lanes = s.lanes > 0 ? min(autoLanes, s.lanes) : autoLanes

        let alpha = (100 - s.opacityPercent) * 255 / 100
        let fontName = s.font == .serif ? "Songti SC" : "PingFang SC"
        var lines: [String] = [
            "[Script Info]",
            "ScriptType: v4.00+",
            "PlayResX: \(Int(width))",
            "PlayResY: \(Int(height))",
            "WrapStyle: 2",
            "ScaledBorderAndShadow: yes",
            "",
            "[V4+ Styles]",
            "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding",
            "Style: DM,\(fontName),48,&H\(String(format: "%02X", alpha))FFFFFF,&H00FFFFFF,&H00000000,&H80000000,0,0,0,0,100,100,0,0,1,\(s.strokeWidth),0,7,0,0,0,1",
            "",
            "[Events]",
            "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
        ]

        var styleCache: [String: String] = [:]
        var items: [(start: Double, mode: Int, size: Int, text: String, style: String)] = []
        for comment in sample(comments) {
            guard s.showsMode(comment.mode), !s.blocks(comment.text) else { continue }
            let text = sanitize(comment.text)
            guard !text.isEmpty else { continue }
            let nominal = comment.size > 0 ? min(64, max(28, comment.size * 2)) : 48
            let size = min(100, max(20, Int((Double(nominal) * fontScale).rounded())))
            let styleKey = "\(size)|\(comment.color)"
            let style: String
            if let cached = styleCache[styleKey] {
                style = cached
            } else {
                let made = "{\\fs\(size)\\c\(assColor(comment.color))}"
                styleCache[styleKey] = made
                style = made
            }
            let mode = s.effectiveMode(comment.mode)
            let start = max(0, comment.time + Double(s.delaySeconds))
            items.append((start, mode, size, text, style))
        }

        // 固定弹幕优先：先给顶部 / 底部排 4 秒的轨道窗口，滚动弹幕再绕开。
        var fixedWindows: [[(start: Double, end: Double)]] =
            Array(repeating: [], count: lanes)
        var events: [DanmakuLayoutEvent] = []
        var shown = 0
        var dropped = 0

        for item in items where item.mode == 4 || item.mode == 5 {
            let isTop = item.mode == 5
            var fixedLane = -1
            for i in 0..<lanes {
                let index = isTop ? i : lanes - 1 - i
                let windows = fixedWindows[index]
                let freeAt = windows.last?.end ?? 0
                if freeAt <= item.start {
                    fixedLane = index
                    break
                }
            }
            if fixedLane < 0 {
                dropped += 1
                continue
            }

            let end = item.start + 4
            let yTop = scrollInset + Double(fixedLane) * lineHeight
            let position = isTop
                ? "{\\an8\\pos(\(Int(width / 2)),\(Int(yTop)))}"
                : "{\\an2\\pos(\(Int(width / 2)),\(Int(yTop + lineHeight)))}"
            lines.append(dialogue(start: item.start, end: end,
                                  text: position + item.text, style: item.style))
            events.append(DanmakuLayoutEvent(start: item.start, end: end, lane: fixedLane,
                                             textWidth: 0, fixed: true, velocity: 0))
            fixedWindows[fixedLane].append((item.start, end))
            shown += 1
        }

        let velocity = baseScrollVelocity * Double(s.speedPercent) / 100.0
        let gap = gapWidth * fontScale
        var scrollFreeAt = [Double](repeating: 0, count: lanes)

        for item in items where item.mode != 4 && item.mode != 5 {
            let textWidth = Double(item.text.count) * Double(item.size) * 0.95
            let releaseAfter = (textWidth + gap) / velocity
            let clearAfter = (width + textWidth) / velocity
            let end = item.start + clearAfter
            var scrollLane = -1
            for lane in 0..<lanes {
                if scrollFreeAt[lane] > item.start { continue }
                if fixedWindowOverlaps(fixedWindows[lane], start: item.start, end: end) { continue }
                scrollLane = lane
                break
            }
            if scrollLane < 0 {
                dropped += 1
                continue
            }

            let laneY = scrollInset + Double(scrollLane) * lineHeight
            scrollFreeAt[scrollLane] = item.start + releaseAfter
            let effect = "{\\move(\(Int(width)),\(Int(laneY)),\(Int(-textWidth)),\(Int(laneY)))}"
            lines.append(dialogue(start: item.start, end: end,
                                  text: effect + item.text, style: item.style))
            events.append(DanmakuLayoutEvent(start: item.start, end: end, lane: scrollLane,
                                             textWidth: textWidth, fixed: false, velocity: velocity))
            shown += 1
        }

        return (lines.joined(separator: "\n") + "\n",
                DanmakuLayoutStats(lanes: lanes, shown: shown, dropped: dropped, events: events))
    }

    private static func fixedWindowOverlaps(_ windows: [(start: Double, end: Double)],
                                            start: Double, end: Double) -> Bool {
        for window in windows {
            if window.start >= end { break }
            if window.end > start { return true }
        }
        return false
    }

    /// 按时间排序后全片均匀取样，最多 `maxComments` 条。
    private static func sample(_ comments: [DanmakuComment]) -> [DanmakuComment] {
        let ordered = comments.sorted { $0.time < $1.time }
        guard ordered.count > maxComments else { return ordered }
        var picked: [DanmakuComment] = []
        picked.reserveCapacity(maxComments)
        for i in 0..<maxComments {
            let index = Int(Int64(i) * Int64(ordered.count) / Int64(maxComments))
            if index < ordered.count { picked.append(ordered[index]) }
        }
        return picked
    }

    private static func dialogue(start: Double, end: Double, text: String,
                                  style: String) -> String {
        "Dialogue: 0,\(timestamp(start)),\(timestamp(end)),DM,,0,0,0,,"
            + style + text
    }

    private static func timestamp(_ seconds: Double) -> String {
        let total = max(0, seconds)
        let hours = Int(total) / 3600
        let minutes = Int(total) % 3600 / 60
        let secs = total - Double(Int(total))
        return String(format: "%d:%02d:%05.2f", hours, minutes, Double(Int(total) % 60) + secs)
    }

    /// ASS 颜色是 `&HAABBGGRR`。
    private static func assColor(_ rgb: Int) -> String {
        let r = (rgb >> 16) & 0xFF
        let g = (rgb >> 8) & 0xFF
        let b = rgb & 0xFF
        return String(format: "&H00%02X%02X%02X&", b, g, r)
    }

    /// ASS 的 `{}` 是样式指令，`\` 是转义符；弹幕文本里全换成全角 / 空格。
    private static func sanitize(_ text: String) -> String {
        text
            .replacingOccurrences(of: "\r", with: " ")
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "{", with: "｛")
            .replacingOccurrences(of: "}", with: "｝")
            .replacingOccurrences(of: "\\", with: "／")
            .trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
