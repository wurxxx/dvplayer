import Foundation
import DvCore

/// 项目主页与发布页：设置页「关于」里点得开，更新检查也读这里的 Releases。
enum ProjectInfo {
    static let repo = "wurxxx/dvplayer"
    static let repoURL = URL(string: "https://github.com/\(repo)")!
    static let releasesURL = URL(string: "https://github.com/\(repo)/releases")!
    static let latestReleaseAPI =
        URL(string: "https://api.github.com/repos/\(repo)/releases/latest")!

    /// 当前 CPU 架构对应的产物名片段（Release 资产里用它筛安装包）。
    static var assetArch: String {
        #if arch(arm64)
        return "macos-arm64"
        #else
        return "macos-x86_64"
        #endif
    }
}

/// GitHub 加速代理：拼在 GitHub 地址前面（如
/// `https://gh-proxy.org/https://github.com/...`）。空 = 直连。
enum UpdateProxy {
    static let defaultValue = AppSettings.defaultGithubProxy

    static func normalized(_ raw: String?) -> String {
        let value = (raw ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty else { return "" }
        return value.hasSuffix("/") ? value : value + "/"
    }

    /// 只代理 GitHub 的地址；别的域名原样返回。
    static func apply(_ url: URL, proxy: String?) -> URL {
        let base = normalized(proxy)
        guard !base.isEmpty,
              let host = url.host,
              host == "github.com" || host == "api.github.com" else {
            return url
        }
        return URL(string: base + url.absoluteString) ?? url
    }
}

/// 当前架构的安装包，以及用来校验下载内容的 SHA-256。
///
/// 摘要只采信**直连 GitHub API** 的响应：走代理拿到的那份 API 内容不可
/// 信（代理可以换包），所以那种情况下不给 `asset`，界面退回「自己下载」。
struct UpdateAsset {
    let url: URL
    let sha256: String
    let size: Int64?
}

/// 启动时查到的可用更新：侧栏左下角据此提示。
struct AvailableUpdate {
    let version: String
    let url: URL
    /// 当前平台架构的安装包；Release 里没附 / 没有可信摘要时为空。
    var asset: UpdateAsset? = nil
    /// Release 正文（markdown），更新弹窗里展示「更新内容」。
    var notes: String? = nil

    var assetURL: URL? { asset?.url }
}

/// 更新检查：问 GitHub 最新 Release，和当前版本比。
///
/// 结果在进程内缓存 10 分钟：设置页来回切不重复打接口（未登录的 GitHub API
/// 每小时只有 60 次）。手动点「重新检查」走 `force` 绕过缓存。
actor UpdateChecker {
    enum Result {
        case upToDate(current: String)
        case available(version: String, url: URL, asset: UpdateAsset?, notes: String?)
        case noRelease
        case failed(String)
    }

    static let shared = UpdateChecker()

    private var cached: (at: Date, version: String, proxy: String, result: Result)?
    private let cacheTTL: TimeInterval = 10 * 60

    private struct Asset: Decodable {
        let name: String
        let browser_download_url: String
        /// 形如 `sha256:...`；旧 Release 没有这个字段。
        let digest: String?
        let size: Int64?
    }

    private struct Release: Decodable {
        let tag_name: String
        let html_url: String
        let assets: [Asset]?
        let body: String?
    }

    func check(currentVersion: String, proxy: String? = nil,
               force: Bool = false) async -> Result {
        let proxyKey = UpdateProxy.normalized(proxy)
        if !force, let cached,
           cached.version == currentVersion,
           cached.proxy == proxyKey,
           Date().timeIntervalSince(cached.at) < cacheTTL {
            return cached.result
        }

        let result = await fetch(currentVersion: currentVersion, proxy: proxy)
        switch result {
        case .upToDate, .available:
            cached = (Date(), currentVersion, proxyKey, result)
        case .noRelease, .failed:
            break
        }
        return result
    }

    private func fetch(currentVersion: String, proxy: String?) async -> Result {
        let direct = await request(ProjectInfo.latestReleaseAPI,
                                   currentVersion: currentVersion,
                                   trusted: true)
        // API 直连失败时再试代理：国内网络下 api.github.com 经常先超时。
        // 代理返回的资产地址不给应用内安装（无法信任其中的摘要）。
        if case .failed = direct {
            let proxied = UpdateProxy.apply(ProjectInfo.latestReleaseAPI, proxy: proxy)
            if proxied != ProjectInfo.latestReleaseAPI {
                return await request(proxied, currentVersion: currentVersion,
                                     trusted: false)
            }
        }
        return direct
    }

    private func request(_ url: URL, currentVersion: String,
                         trusted: Bool) async -> Result {
        var request = URLRequest(url: url)
        request.timeoutInterval = 15
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        request.setValue("DVPlayer/\(currentVersion)", forHTTPHeaderField: "User-Agent")

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let http = response as? HTTPURLResponse else {
                return .failed("网络响应异常")
            }
            // 仓库还没有发布过 Release：不是错误，只是没得更新。
            if http.statusCode == 404 {
                return .noRelease
            }
            guard http.statusCode == 200 else {
                return .failed("GitHub 返回 HTTP \(http.statusCode)")
            }

            let release = try JSONDecoder().decode(Release.self, from: data)
            let version = Self.normalize(release.tag_name)
            guard !version.isEmpty else {
                return .failed("发布信息不完整")
            }
            // 代理返回的 html_url 不可信：统一落到项目自己的 Release 页。
            let url = trusted
                ? (URL(string: release.html_url) ?? ProjectInfo.releasesURL)
                : ProjectInfo.releasesURL

            return Self.isNewer(version, than: currentVersion)
                ? .available(version: version, url: url,
                             asset: trusted ? Self.pickAsset(release.assets ?? []) : nil,
                             notes: release.body)
                : .upToDate(current: Self.normalize(currentVersion))
        } catch let error as URLError where error.code == .notConnectedToInternet {
            return .failed("网络不可用")
        } catch {
            return .failed("检查失败：\(error.localizedDescription)")
        }
    }

    /// 选当前 CPU 架构的安装包。只认 zip：解压即可替换 `.app`，不用挂载 dmg。
    /// 必须有 GitHub 给出的 `sha256:` 摘要才启用应用内安装；否则返回 nil，
    /// 界面退回「自己下载」。
    private static func pickAsset(_ assets: [Asset]) -> UpdateAsset? {
        guard let chosen = assets.first(where: {
            $0.name.contains(ProjectInfo.assetArch)
                && $0.name.lowercased().hasSuffix(".zip")
        }),
        let url = URL(string: chosen.browser_download_url),
        let digest = chosen.digest?.lowercased(),
        digest.hasPrefix("sha256:"),
        digest.count > "sha256:".count else {
            return nil
        }
        return UpdateAsset(url: url,
                           sha256: String(digest.dropFirst("sha256:".count)),
                           size: chosen.size)
    }

    /// `v0.1.5` / `0.1.5-beta` / `0.1.5+abc` → `0.1.5`。
    static func normalize(_ raw: String) -> String {
        var value = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if value.first == "v" || value.first == "V" {
            value.removeFirst()
        }
        if let cut = value.firstIndex(where: { $0 == "-" || $0 == "+" }) {
            value = String(value[..<cut])
        }
        return value
    }

    /// 按数字段比较（0.1.10 > 0.1.9）；缺的段当 0。
    static func isNewer(_ candidate: String, than current: String) -> Bool {
        let left = normalize(candidate).split(separator: ".").map { Int($0) ?? 0 }
        let right = normalize(current).split(separator: ".").map { Int($0) ?? 0 }
        for index in 0..<max(left.count, right.count) {
            let a = index < left.count ? left[index] : 0
            let b = index < right.count ? right[index] : 0
            if a != b {
                return a > b
            }
        }
        return false
    }
}
