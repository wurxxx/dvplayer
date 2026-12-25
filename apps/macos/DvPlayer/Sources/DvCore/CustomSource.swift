import Foundation
import CryptoKit
import DvCoreC

// MARK: - 错误

/// 自定义源操作的错误分类。优先使用核心响应里的具名 `errorCode`，
/// 旧核心只给文案时退回按已知提示文本分类，供界面决定 HTTP 确认 / 域名确认。
public enum CustomSourceErrorKind: String, Sendable, Equatable {
    case httpConfirmRequired
    case hostConfirmRequired
    case interactionRequired
    case unsupported
    case noSupportedSite
    case other
}

public struct CustomSourceError: Error, LocalizedError, Equatable, Sendable {
    public let kind: CustomSourceErrorKind
    public let message: String

    public init(kind: CustomSourceErrorKind, message: String) {
        self.kind = kind
        self.message = message
    }

    public var errorDescription: String? { message }

    /// 加密源的完整性校验失败等错误统一显示为可读提示，不再引导用户输入密钥。
    private static let unavailableMessage = "无法打开该来源文件"

    /// `errorCode` 是核心统一外壳里的具名错误码（可选，老版本没有）。
    /// `message` 只用于兜底分类和直接展示给用户；不包含脚本 / 请求体。
    public static func from(message: String, errorCode: String? = nil) -> CustomSourceError {
        let cleaned = message.trimmingCharacters(in: .whitespacesAndNewlines)
        let code = (errorCode ?? "").trimmingCharacters(in: .whitespacesAndNewlines).uppercased()
        let upper = cleaned.uppercased()
        if ["KEY_REQUIRED", "DECRYPT_FAILED", "INVALID_KEY", "LOCKED"].contains(code)
            || cleaned.contains("密钥") || cleaned.contains("已锁定")
            || upper.contains("LOCKED") || upper.contains("KEY_REQUIRED")
            || upper.contains("DECRYPT_FAILED") {
            return CustomSourceError(kind: .other, message: unavailableMessage)
        }
        let kind: CustomSourceErrorKind
        switch code {
        case "HTTP_CONFIRM_REQUIRED": kind = .httpConfirmRequired
        case "CONFIRM_REQUIRED": kind = .hostConfirmRequired
        case "INTERACTION_REQUIRED": kind = .interactionRequired
        case "UNSUPPORTED": kind = .unsupported
        case "NO_SUPPORTED_SITE": kind = .noSupportedSite
        default: kind = classify(cleaned)
        }
        return CustomSourceError(kind: kind, message: cleaned.isEmpty ? "操作失败" : cleaned)
    }

    private static func classify(_ message: String) -> CustomSourceErrorKind {
        let upper = message.uppercased()
        if message.contains("明文 HTTP") || upper.contains("HTTP_CONFIRM_REQUIRED") {
            return .httpConfirmRequired
        }
        if message.contains("重新确认授权域名") || message.contains("CONFIRM_REQUIRED") {
            return .hostConfirmRequired
        }
        if message.contains("没有可用的站点") || upper.contains("NO_SUPPORTED_SITE") {
            return .noSupportedSite
        }
        if upper.contains("UNSUPPORTED") || message.contains("不支持") {
            return .unsupported
        }
        return .other
    }
}

// MARK: - 通用 JSON 值（动态设置字段）

/// 设置项的默认值 / 当前值。只做 JSON 搬运，不解释业务含义。
public indirect enum CustomJSONValue: Codable, Hashable, Sendable {
    case string(String)
    case number(Double)
    case bool(Bool)
    case array([CustomJSONValue])
    case object([String: CustomJSONValue])
    case null

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let value = try? container.decode(Bool.self) {
            self = .bool(value)
        } else if let value = try? container.decode(Int.self) {
            self = .number(Double(value))
        } else if let value = try? container.decode(Double.self) {
            self = .number(value)
        } else if let value = try? container.decode(String.self) {
            self = .string(value)
        } else if let value = try? container.decode([CustomJSONValue].self) {
            self = .array(value)
        } else if let value = try? container.decode([String: CustomJSONValue].self) {
            self = .object(value)
        } else {
            throw DecodingError.dataCorruptedError(in: container,
                                                   debugDescription: "不支持的 JSON 值")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .string(let value): try container.encode(value)
        case .number(let value): try container.encode(value)
        case .bool(let value): try container.encode(value)
        case .array(let value): try container.encode(value)
        case .object(let value): try container.encode(value)
        case .null: try container.encodeNil()
        }
    }

    public var stringValue: String? {
        if case .string(let value) = self { return value }
        return nil
    }

    public var numberValue: Double? {
        if case .number(let value) = self { return value }
        return nil
    }

    public var boolValue: Bool? {
        if case .bool(let value) = self { return value }
        return nil
    }

    /// 发送前转成 JSONSerialization 可接受的对象。
    public var rawJSON: Any {
        switch self {
        case .string(let value): return value
        case .number(let value): return value
        case .bool(let value): return value
        case .array(let value): return value.map(\.rawJSON)
        case .object(let value):
            var out: [String: Any] = [:]
            for (key, item) in value { out[key] = item.rawJSON }
            return out
        case .null: return NSNull()
        }
    }

    /// 表单里显示文本用：不把 30.0 写成 30。
    public var displayText: String {
        switch self {
        case .string(let value): return value
        case .number(let value):
            if value.rounded() == value, abs(value) < Double(Int.max / 2) {
                return String(Int(value))
            }
            return String(value)
        case .bool(let value): return value ? "开" : "关"
        case .array, .object: return ""
        case .null: return ""
        }
    }
}

// MARK: - 源声明模型

public struct CustomPermissions: Decodable, Hashable, Sendable {
    public var domains: [String] = []
    public var mediaDomains: [String] = []
    public var imageDomains: [String] = []
    public var capabilities: [String] = []
    public var optionalCapabilities: [String] = []
    public var unsupported: [String] = []
    public var requiredUnsupported: [String] = []
    public var http: Bool = false

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        domains = (try? c.decodeIfPresent([String].self, forKey: .domains)) ?? []
        mediaDomains = (try? c.decodeIfPresent([String].self, forKey: .mediaDomains)) ?? []
        imageDomains = (try? c.decodeIfPresent([String].self, forKey: .imageDomains)) ?? []
        capabilities = (try? c.decodeIfPresent([String].self, forKey: .capabilities)) ?? []
        optionalCapabilities = (try? c.decodeIfPresent([String].self, forKey: .optionalCapabilities)) ?? []
        unsupported = (try? c.decodeIfPresent([String].self, forKey: .unsupported)) ?? []
        requiredUnsupported = (try? c.decodeIfPresent([String].self, forKey: .requiredUnsupported)) ?? []
        http = (try? c.decodeIfPresent(Bool.self, forKey: .http)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case domains, mediaDomains, imageDomains, capabilities, optionalCapabilities,
             unsupported, requiredUnsupported, http
    }
}

public struct CustomFieldOption: Decodable, Hashable, Sendable, Identifiable {
    public var label: String = ""
    public var value: CustomJSONValue = .null
    public var home: Bool = false
    public var id: String { label + "|" + value.displayText }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        label = (try? c.decodeIfPresent(String.self, forKey: .label)) ?? ""
        value = (try? c.decodeIfPresent(CustomJSONValue.self, forKey: .value)) ?? .null
        home = (try? c.decodeIfPresent(Bool.self, forKey: .home)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case label, value, home
    }
}

public struct CustomSettingsField: Decodable, Hashable, Sendable, Identifiable {
    public var key: String = ""
    public var label: String = ""
    /// `url` / `text` / `number` / `select` / `bool`
    public var kind: String = "text"
    public var required: Bool = false
    public var defaultValue: CustomJSONValue = .null
    public var help: String = ""
    public var min: Double?
    public var max: Double?
    public var step: Double?
    public var options: [CustomFieldOption] = []
    public var id: String { key }

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        key = (try? c.decodeIfPresent(String.self, forKey: .key)) ?? ""
        label = (try? c.decodeIfPresent(String.self, forKey: .label)) ?? ""
        kind = (try? c.decodeIfPresent(String.self, forKey: .type)) ?? "text"
        required = (try? c.decodeIfPresent(Bool.self, forKey: .required)) ?? false
        defaultValue = (try? c.decodeIfPresent(CustomJSONValue.self, forKey: .defaultValue)) ?? .null
        help = (try? c.decodeIfPresent(String.self, forKey: .help)) ?? ""
        min = try? c.decodeIfPresent(Double.self, forKey: .min)
        max = try? c.decodeIfPresent(Double.self, forKey: .max)
        step = try? c.decodeIfPresent(Double.self, forKey: .step)
        options = (try? c.decodeIfPresent([CustomFieldOption].self, forKey: .options)) ?? []
    }

    private enum CodingKeys: String, CodingKey {
        case key, label, type = "type", required, defaultValue = "default",
             help, min, max, step, options
    }
}

/// 管理页从私有 manifest.json 里读到的 TVBox 站点摘要（只取非敏感字段，
/// 不读取 / 不保存站点的 api URL 或直播地址）。
public struct CustomStoredTvBoxSite: Decodable, Hashable, Sendable, Identifiable {
    public var key: String = ""
    public var name: String = ""
    public var siteType: Int?
    public var status: String = ""
    public var reason: String = ""
    public var searchable: Bool = false
    public var quickSearch: Bool = false
    public var filterable: Bool = false
    public var http: Bool = false
    public var id: String { key }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        key = (try? c.decodeIfPresent(String.self, forKey: .key)) ?? ""
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        siteType = try? c.decodeIfPresent(Int.self, forKey: .siteType)
        status = (try? c.decodeIfPresent(String.self, forKey: .status)) ?? ""
        reason = (try? c.decodeIfPresent(String.self, forKey: .reason)) ?? ""
        searchable = (try? c.decodeIfPresent(Bool.self, forKey: .searchable)) ?? false
        quickSearch = (try? c.decodeIfPresent(Bool.self, forKey: .quickSearch)) ?? false
        filterable = (try? c.decodeIfPresent(Bool.self, forKey: .filterable)) ?? false
        http = (try? c.decodeIfPresent(Bool.self, forKey: .http)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case key, name, siteType = "type", status, reason,
             searchable, quickSearch, filterable, http
    }
}

public struct CustomStoredTvBoxLive: Decodable, Hashable, Sendable, Identifiable {
    public var name: String = ""
    public var liveType: Int?
    public var status: String = ""
    public var reason: String = ""
    public var http: Bool = false
    public var id: String { name + "|" + status + "|" + String(http) }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        liveType = try? c.decodeIfPresent(Int.self, forKey: .liveType)
        status = (try? c.decodeIfPresent(String.self, forKey: .status)) ?? ""
        reason = (try? c.decodeIfPresent(String.self, forKey: .reason)) ?? ""
        http = (try? c.decodeIfPresent(Bool.self, forKey: .http)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case name, liveType = "type", status, reason, http
    }
}

public struct CustomStoredTvBox: Decodable, Hashable, Sendable {
    public var sites: [CustomStoredTvBoxSite] = []
    public var lives: [CustomStoredTvBoxLive] = []

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sites = (try? c.decodeIfPresent([CustomStoredTvBoxSite].self, forKey: .sites)) ?? []
        lives = (try? c.decodeIfPresent([CustomStoredTvBoxLive].self, forKey: .lives)) ?? []
    }

    private enum CodingKeys: String, CodingKey {
        case sites, lives
    }
}

/// 非敏感来源元数据。公共 manifest 和私有 manifest.json 都能解；
/// 私有 manifest 还带 tvbox 摘要 / 上一版本指纹 / 是否有订阅地址（只存 Bool，不存地址）。
public struct CustomManifest: Decodable, Hashable, Sendable {
    public var assetId: String = ""
    /// `dvplayer` / `tvbox` / `playlist` / `encrypted`
    public var format: String = ""
    public var displayName: String = ""
    public var version: String = ""
    public var author: String = ""
    public var definitionId: String = ""
    public var api: String = ""
    public var schema: Int = 1
    public var revision: Int = 1
    public var features: [String] = []
    public var containerVersion: Int = 0
    public var requires: [String] = []
    public var allowHttpDeclared: Bool = false
    public var permissions: CustomPermissions = CustomPermissions()
    public var fingerprint: String = ""
    public var encrypted: Bool = false
    public var signaturePresent: Bool = false
    public var trust: String = ""
    public var settingsFields: [CustomSettingsField] = []
    public var allowedHosts: [String] = []
    public var fetchedAtMs: UInt64?
    public var etag: String?
    public var lastModified: String?
    public var tvbox: CustomStoredTvBox?
    public var previousFingerprint: String?
    public var iconPng: String?
    /// 私有 manifest 里有非空订阅地址；只保留 bool，不保存 / 显示地址。
    public var hasOnlineSubscription: Bool = false
    /// 私有 manifest 的订阅地址是明文 http://（导入时已要求用户确认）；
    /// 刷新同址时沿用该确认，不自动把 https 降级成 http。
    public var hasHttpSubscription: Bool = false

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        assetId = (try? c.decodeIfPresent(String.self, forKey: .assetId)) ?? ""
        format = (try? c.decodeIfPresent(String.self, forKey: .format)) ?? ""
        displayName = (try? c.decodeIfPresent(String.self, forKey: .displayName)) ?? ""
        version = (try? c.decodeIfPresent(String.self, forKey: .version)) ?? ""
        author = (try? c.decodeIfPresent(String.self, forKey: .author)) ?? ""
        definitionId = (try? c.decodeIfPresent(String.self, forKey: .definitionId)) ?? ""
        api = (try? c.decodeIfPresent(String.self, forKey: .api)) ?? ""
        schema = (try? c.decodeIfPresent(Int.self, forKey: .schema)) ?? 1
        revision = (try? c.decodeIfPresent(Int.self, forKey: .revision)) ?? 1
        features = (try? c.decodeIfPresent([String].self, forKey: .features)) ?? []
        containerVersion = (try? c.decodeIfPresent(Int.self, forKey: .containerVersion)) ?? 0
        requires = (try? c.decodeIfPresent([String].self, forKey: .requires)) ?? []
        allowHttpDeclared = (try? c.decodeIfPresent(Bool.self, forKey: .allowHttpDeclared)) ?? false
        permissions = (try? c.decodeIfPresent(CustomPermissions.self, forKey: .permissions))
            ?? CustomPermissions()
        fingerprint = (try? c.decodeIfPresent(String.self, forKey: .fingerprint)) ?? ""
        encrypted = (try? c.decodeIfPresent(Bool.self, forKey: .encrypted)) ?? false
        signaturePresent = (try? c.decodeIfPresent(Bool.self, forKey: .signaturePresent)) ?? false
        trust = (try? c.decodeIfPresent(String.self, forKey: .trust)) ?? ""
        settingsFields = (try? c.decodeIfPresent([CustomSettingsField].self, forKey: .settingsFields))
            ?? []
        allowedHosts = (try? c.decodeIfPresent([String].self, forKey: .allowedHosts)) ?? []
        fetchedAtMs = try? c.decodeIfPresent(UInt64.self, forKey: .fetchedAtMs)
        etag = try? c.decodeIfPresent(String.self, forKey: .etag)
        lastModified = try? c.decodeIfPresent(String.self, forKey: .lastModified)
        tvbox = try? c.decodeIfPresent(CustomStoredTvBox.self, forKey: .tvbox)
        previousFingerprint = try? c.decodeIfPresent(String.self, forKey: .previousFingerprint)
        iconPng = try? c.decodeIfPresent(String.self, forKey: .iconPng)
        let sourceUrl = (try? c.decodeIfPresent(String.self, forKey: .sourceUrl)) ?? ""
        let trimmedSource = sourceUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        hasOnlineSubscription = !trimmedSource.isEmpty
        hasHttpSubscription = trimmedSource.lowercased().hasPrefix("http://")
    }

    private enum CodingKeys: String, CodingKey {
        case assetId, format, displayName, version, author, definitionId, api,
             schema, revision, features, containerVersion, requires,
             allowHttpDeclared, permissions, fingerprint, encrypted, signaturePresent, trust,
             settingsFields, allowedHosts, fetchedAtMs, etag, lastModified, tvbox,
             previousFingerprint, sourceUrl, iconPng
    }

    public var formatLabel: String {
        switch format.lowercased() {
        case "dvplayer": return "DVPlayer 脚本"
        case "tvbox": return "TVBox 配置"
        case "playlist": return "直播清单"
        case "encrypted": return "DVPlayer"
        case "": return "未知来源"
        default: return "自定义源"
        }
    }

    public var trustLabel: String {
        switch trust.lowercased() {
        case "unsigned": return "未签名"
        case "encrypted-local": return "本地文件"
        case "signed-unverified": return "已携带签名（未验证发布者）"
        case "": return "未知"
        default: return trust
        }
    }
}

// MARK: - 预览 / 探测 / 操作响应

public struct CustomDuplicateAsset: Decodable, Hashable, Sendable {
    public var assetId: String = ""
    public var displayName: String = ""

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        assetId = (try? c.decodeIfPresent(String.self, forKey: .assetId)) ?? ""
        displayName = (try? c.decodeIfPresent(String.self, forKey: .displayName)) ?? ""
    }

    private enum CodingKeys: String, CodingKey { case assetId, displayName }
}

public struct CustomWarehousePreview: Decodable, Hashable, Sendable, Identifiable {
    public var index: Int = 0
    public var name: String = ""
    public var host: String = ""
    public var id: Int { index }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        index = (try? c.decodeIfPresent(Int.self, forKey: .index)) ?? 0
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        host = (try? c.decodeIfPresent(String.self, forKey: .host)) ?? ""
    }

    private enum CodingKeys: String, CodingKey { case index, name, host }
}

public struct CustomTvBoxSitePreview: Decodable, Hashable, Sendable, Identifiable {
    public var index: Int = 0
    public var key: String = ""
    public var name: String = ""
    public var siteType: Int?
    public var api: String = ""
    public var extKind: String = ""
    public var status: String = ""
    public var reason: String = ""
    public var searchable: Bool = false
    public var quickSearch: Bool = false
    public var filterable: Bool = false
    public var http: Bool = false
    public var id: String { key.isEmpty ? String(index) : key }
    public var isSupported: Bool { status == "supported" }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        index = (try? c.decodeIfPresent(Int.self, forKey: .index)) ?? 0
        key = (try? c.decodeIfPresent(String.self, forKey: .key)) ?? ""
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        siteType = try? c.decodeIfPresent(Int.self, forKey: .siteType)
        api = (try? c.decodeIfPresent(String.self, forKey: .api)) ?? ""
        extKind = (try? c.decodeIfPresent(String.self, forKey: .extKind)) ?? ""
        status = (try? c.decodeIfPresent(String.self, forKey: .status)) ?? ""
        reason = (try? c.decodeIfPresent(String.self, forKey: .reason)) ?? ""
        searchable = (try? c.decodeIfPresent(Bool.self, forKey: .searchable)) ?? false
        quickSearch = (try? c.decodeIfPresent(Bool.self, forKey: .quickSearch)) ?? false
        filterable = (try? c.decodeIfPresent(Bool.self, forKey: .filterable)) ?? false
        http = (try? c.decodeIfPresent(Bool.self, forKey: .http)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case index, key, name, siteType = "type", api, extKind, status, reason,
             searchable, quickSearch, filterable, http
    }
}

public struct CustomTvBoxLivePreview: Decodable, Hashable, Sendable, Identifiable {
    public var index: Int = 0
    public var name: String = ""
    public var liveType: Int?
    public var status: String = ""
    public var reason: String = ""
    public var http: Bool = false
    public var urlHost: String = ""
    public var hasUa: Bool = false
    public var id: Int { index }
    public var isImportable: Bool { status == "validate" }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        index = (try? c.decodeIfPresent(Int.self, forKey: .index)) ?? 0
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        liveType = try? c.decodeIfPresent(Int.self, forKey: .liveType)
        status = (try? c.decodeIfPresent(String.self, forKey: .status)) ?? ""
        reason = (try? c.decodeIfPresent(String.self, forKey: .reason)) ?? ""
        http = (try? c.decodeIfPresent(Bool.self, forKey: .http)) ?? false
        urlHost = (try? c.decodeIfPresent(String.self, forKey: .urlHost)) ?? ""
        hasUa = (try? c.decodeIfPresent(Bool.self, forKey: .hasUa)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case index, name, liveType = "type", status, reason, http, urlHost, hasUa
    }
}

public struct CustomTvBoxCounts: Decodable, Hashable, Sendable {
    public var sites: Int = 0
    public var supportedSites: Int = 0
    public var unsupportedSites: Int = 0
    public var lives: Int = 0
    public var parses: Int = 0

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        sites = (try? c.decodeIfPresent(Int.self, forKey: .sites)) ?? 0
        supportedSites = (try? c.decodeIfPresent(Int.self, forKey: .supportedSites)) ?? 0
        unsupportedSites = (try? c.decodeIfPresent(Int.self, forKey: .unsupportedSites)) ?? 0
        lives = (try? c.decodeIfPresent(Int.self, forKey: .lives)) ?? 0
        parses = (try? c.decodeIfPresent(Int.self, forKey: .parses)) ?? 0
    }

    private enum CodingKeys: String, CodingKey {
        case sites, supportedSites, unsupportedSites, lives, parses
    }
}

public struct CustomTvBoxPreview: Decodable, Hashable, Sendable {
    public var warehouses: [CustomWarehousePreview] = []
    public var sites: [CustomTvBoxSitePreview] = []
    public var lives: [CustomTvBoxLivePreview] = []
    public var counts: CustomTvBoxCounts = CustomTvBoxCounts()
    public var spiderPresent: Bool = false
    public var spiderDeclaredMd5: Bool = false

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        warehouses = (try? c.decodeIfPresent([CustomWarehousePreview].self, forKey: .warehouses)) ?? []
        sites = (try? c.decodeIfPresent([CustomTvBoxSitePreview].self, forKey: .sites)) ?? []
        lives = (try? c.decodeIfPresent([CustomTvBoxLivePreview].self, forKey: .lives)) ?? []
        counts = (try? c.decodeIfPresent(CustomTvBoxCounts.self, forKey: .counts)) ?? CustomTvBoxCounts()
        spiderPresent = (try? c.decodeIfPresent(Bool.self, forKey: .spiderPresent)) ?? false
        spiderDeclaredMd5 = (try? c.decodeIfPresent(Bool.self, forKey: .spiderDeclaredMd5)) ?? false
    }

    private enum CodingKeys: String, CodingKey {
        case warehouses, sites, lives, counts, spiderPresent, spiderDeclaredMd5
    }
}

public struct CustomPlaylistPreview: Decodable, Hashable, Sendable {
    public var channelCount: Int = 0
    public var groups: [String] = []
    public var tvgUrls: Int = 0
    public var localFileOnly: Bool = false

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        channelCount = (try? c.decodeIfPresent(Int.self, forKey: .channelCount)) ?? 0
        groups = (try? c.decodeIfPresent([String].self, forKey: .groups)) ?? []
        tvgUrls = (try? c.decodeIfPresent(Int.self, forKey: .tvgUrls)) ?? 0
        localFileOnly = (try? c.decodeIfPresent(Bool.self, forKey: .localFileOnly)) ?? false
    }

    private enum CodingKeys: String, CodingKey { case channelCount, groups, tvgUrls, localFileOnly }
}

public struct CustomPreview: Decodable, Hashable, Sendable {
    public var manifest: CustomManifest = CustomManifest()
    public var stagingId: String?
    public var inputName: String?
    public var needsKey: Bool = false
    public var responseType: String = ""
    public var canConfirm: Bool = false
    public var locked: Bool = false
    public var size: Int?
    public var duplicateAssets: [CustomDuplicateAsset] = []
    public var tvbox: CustomTvBoxPreview?
    public var playlist: CustomPlaylistPreview?
    public var requiresWarehouseSelection: Bool = false
    public var warehouseParent: [String] = []

    public init(from decoder: Decoder) throws {
        manifest = (try? CustomManifest(from: decoder)) ?? CustomManifest()
        let c = try decoder.container(keyedBy: CodingKeys.self)
        stagingId = try? c.decodeIfPresent(String.self, forKey: .stagingId)
        inputName = try? c.decodeIfPresent(String.self, forKey: .inputName)
        needsKey = (try? c.decodeIfPresent(Bool.self, forKey: .needsKey)) ?? false
        responseType = (try? c.decodeIfPresent(String.self, forKey: .responseType)) ?? ""
        canConfirm = (try? c.decodeIfPresent(Bool.self, forKey: .canConfirm)) ?? false
        locked = (try? c.decodeIfPresent(Bool.self, forKey: .locked)) ?? (manifest.format == "encrypted")
        size = try? c.decodeIfPresent(Int.self, forKey: .size)
        duplicateAssets = (try? c.decodeIfPresent([CustomDuplicateAsset].self, forKey: .duplicateAssets))
            ?? []
        tvbox = try? c.decodeIfPresent(CustomTvBoxPreview.self, forKey: .tvbox)
        playlist = try? c.decodeIfPresent(CustomPlaylistPreview.self, forKey: .playlist)
        requiresWarehouseSelection = (try? c.decodeIfPresent(Bool.self, forKey: .requiresWarehouseSelection))
            ?? false
        warehouseParent = (try? c.decodeIfPresent([String].self, forKey: .warehouseParent)) ?? []
        if locked {
            canConfirm = false
        }
    }

    private enum CodingKeys: String, CodingKey {
        case stagingId, inputName, needsKey, responseType, canConfirm, locked, size,
             duplicateAssets, tvbox, playlist, requiresWarehouseSelection, warehouseParent
    }
}

public struct CustomProbeSiteResult: Decodable, Hashable, Sendable, Identifiable {
    public var key: String = ""
    public var name: String = ""
    public var ok: Bool = false
    public var error: String?
    public var id: String { key }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        key = (try? c.decodeIfPresent(String.self, forKey: .key)) ?? ""
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        ok = (try? c.decodeIfPresent(Bool.self, forKey: .ok)) ?? false
        error = try? c.decodeIfPresent(String.self, forKey: .error)
    }

    private enum CodingKeys: String, CodingKey { case key, name, ok, error }
}

public struct CustomProbeLiveResult: Decodable, Hashable, Sendable, Identifiable {
    public var index: Int = 0
    public var name: String = ""
    public var ok: Bool = false
    public var channelCount: Int?
    public var groups: [String] = []
    public var error: String?
    public var id: Int { index }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        index = (try? c.decodeIfPresent(Int.self, forKey: .index)) ?? 0
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        ok = (try? c.decodeIfPresent(Bool.self, forKey: .ok)) ?? false
        channelCount = try? c.decodeIfPresent(Int.self, forKey: .channelCount)
        groups = (try? c.decodeIfPresent([String].self, forKey: .groups)) ?? []
        error = try? c.decodeIfPresent(String.self, forKey: .error)
    }

    private enum CodingKeys: String, CodingKey { case index, name, ok, channelCount, groups, error }
}

public struct CustomProbeScriptResult: Decodable, Hashable, Sendable {
    public var ok: Bool = false
    public var channelCount: Int?
    public var error: String?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        ok = (try? c.decodeIfPresent(Bool.self, forKey: .ok)) ?? false
        channelCount = try? c.decodeIfPresent(Int.self, forKey: .channelCount)
        error = try? c.decodeIfPresent(String.self, forKey: .error)
    }

    private enum CodingKeys: String, CodingKey { case ok, channelCount, error }
}

public struct CustomProbeReport: Decodable, Hashable, Sendable {
    public var ok: Bool = true
    public var sites: [CustomProbeSiteResult] = []
    public var lives: [CustomProbeLiveResult] = []
    public var script: CustomProbeScriptResult?

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        ok = (try? c.decodeIfPresent(Bool.self, forKey: .ok)) ?? true
        sites = (try? c.decodeIfPresent([CustomProbeSiteResult].self, forKey: .sites)) ?? []
        lives = (try? c.decodeIfPresent([CustomProbeLiveResult].self, forKey: .lives)) ?? []
        script = try? c.decodeIfPresent(CustomProbeScriptResult.self, forKey: .script)
    }

    private enum CodingKeys: String, CodingKey { case ok, sites, lives, script }
}

public struct CustomSourceRef: Decodable, Hashable, Sendable {
    public var id: String = ""
    public var name: String = ""
    public var kind: String = "custom"
    public var base: String = ""
    public var dataDir: String?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = (try? c.decodeIfPresent(String.self, forKey: .id)) ?? ""
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        kind = (try? c.decodeIfPresent(String.self, forKey: .kind)) ?? "custom"
        base = (try? c.decodeIfPresent(String.self, forKey: .base)) ?? ""
        dataDir = try? c.decodeIfPresent(String.self, forKey: .dataDir)
    }

    private enum CodingKeys: String, CodingKey { case id, name, kind, base, dataDir }

    /// 普通 SourceConfig 只带本机引用。
    public func makeConfig() -> SourceConfig {
        SourceConfig(id: id, name: name, kind: "custom", base: base, dataDir: dataDir)
    }
}

public struct CustomLiveImportItem: Decodable, Hashable, Sendable {
    public var id: CustomJSONValue?
    public var name: String?
    public var urlHost: String?
    public var reason: String?
    public var error: String?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try? c.decodeIfPresent(CustomJSONValue.self, forKey: .id)
        name = try? c.decodeIfPresent(String.self, forKey: .name)
        urlHost = try? c.decodeIfPresent(String.self, forKey: .urlHost)
        reason = try? c.decodeIfPresent(String.self, forKey: .reason)
        error = try? c.decodeIfPresent(String.self, forKey: .error)
    }

    private enum CodingKeys: String, CodingKey { case id, name, urlHost, reason, error }
}

public struct CustomLiveImport: Decodable, Hashable, Sendable {
    public var added: [CustomLiveImportItem] = []
    public var skipped: [CustomLiveImportItem] = []
    public var errors: [CustomLiveImportItem] = []

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        added = (try? c.decodeIfPresent([CustomLiveImportItem].self, forKey: .added)) ?? []
        skipped = (try? c.decodeIfPresent([CustomLiveImportItem].self, forKey: .skipped)) ?? []
        errors = (try? c.decodeIfPresent([CustomLiveImportItem].self, forKey: .errors)) ?? []
    }

    private enum CodingKeys: String, CodingKey { case added, skipped, errors }
}

public struct CustomLiveResult: Decodable, Hashable, Sendable {
    public var index: Int = 0
    public var name: String = ""
    public var ok: Bool = false
    public var channelCount: Int?
    public var groups: [String] = []
    public var error: String?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        index = (try? c.decodeIfPresent(Int.self, forKey: .index)) ?? 0
        name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
        ok = (try? c.decodeIfPresent(Bool.self, forKey: .ok)) ?? false
        channelCount = try? c.decodeIfPresent(Int.self, forKey: .channelCount)
        groups = (try? c.decodeIfPresent([String].self, forKey: .groups)) ?? []
        error = try? c.decodeIfPresent(String.self, forKey: .error)
    }

    private enum CodingKeys: String, CodingKey { case index, name, ok, channelCount, groups, error }
}

public struct CustomConfirmResult: Decodable, Hashable, Sendable {
    public var assetId: String?
    public var sourceConfig: CustomSourceRef?
    public var manifest: CustomManifest?
    public var results: CustomProbeReport?
    public var liveImport: CustomLiveImport?
    public var liveResult: CustomLiveResult?
    public var enabledSites: [String] = []
    public var enabledLives: [Int] = []

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        assetId = try? c.decodeIfPresent(String.self, forKey: .assetId)
        sourceConfig = try? c.decodeIfPresent(CustomSourceRef.self, forKey: .sourceConfig)
        manifest = try? c.decodeIfPresent(CustomManifest.self, forKey: .manifest)
        results = try? c.decodeIfPresent(CustomProbeReport.self, forKey: .results)
        liveImport = try? c.decodeIfPresent(CustomLiveImport.self, forKey: .liveImport)
        liveResult = try? c.decodeIfPresent(CustomLiveResult.self, forKey: .liveResult)
        enabledSites = (try? c.decodeIfPresent([String].self, forKey: .enabledSites)) ?? []
        let rawLives = (try? c.decodeIfPresent([CustomJSONValue].self, forKey: .enabledLives)) ?? []
        enabledLives = rawLives.compactMap { value -> Int? in
            if let n = value.numberValue { return Int(n) }
            return nil
        }
    }

    private enum CodingKeys: String, CodingKey {
        case assetId, sourceConfig, manifest, results, liveImport, liveResult,
             enabledSites, enabledLives
    }
}

public struct CustomRefreshResult: Decodable, Hashable, Sendable {
    public var upToDate: Bool = false
    public var updated: Bool = false
    public var requiresConfirmation: Bool = false
    public var changes: [String] = []
    public var removedSites: [String] = []
    public var newFingerprint: String?
    public var newPermissions: CustomPermissions?
    public var responseType: String = ""
    public var manifest: CustomManifest?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        upToDate = (try? c.decodeIfPresent(Bool.self, forKey: .upToDate)) ?? false
        updated = (try? c.decodeIfPresent(Bool.self, forKey: .updated)) ?? false
        requiresConfirmation = (try? c.decodeIfPresent(Bool.self, forKey: .requiresConfirmation)) ?? false
        changes = (try? c.decodeIfPresent([String].self, forKey: .changes)) ?? []
        removedSites = (try? c.decodeIfPresent([String].self, forKey: .removedSites)) ?? []
        newFingerprint = try? c.decodeIfPresent(String.self, forKey: .newFingerprint)
        newPermissions = try? c.decodeIfPresent(CustomPermissions.self, forKey: .newPermissions)
        responseType = (try? c.decodeIfPresent(String.self, forKey: .responseType)) ?? ""
        manifest = try? c.decodeIfPresent(CustomManifest.self, forKey: .manifest)
    }

    private enum CodingKeys: String, CodingKey {
        case upToDate, updated, requiresConfirmation, changes, removedSites,
             newFingerprint, newPermissions, responseType, manifest
    }
}

public struct CustomAssetUpdateResult: Decodable, Hashable, Sendable {
    public var updated: Bool = false
    public var requiresConfirmation: Bool = false
    public var changes: [String] = []
    public var newFingerprint: String?
    public var manifest: CustomManifest?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        updated = (try? c.decodeIfPresent(Bool.self, forKey: .updated)) ?? false
        requiresConfirmation = (try? c.decodeIfPresent(Bool.self, forKey: .requiresConfirmation)) ?? false
        changes = (try? c.decodeIfPresent([String].self, forKey: .changes)) ?? []
        newFingerprint = try? c.decodeIfPresent(String.self, forKey: .newFingerprint)
        manifest = try? c.decodeIfPresent(CustomManifest.self, forKey: .manifest)
    }

    private enum CodingKeys: String, CodingKey {
        case updated, requiresConfirmation, changes, newFingerprint, manifest
    }
}

public struct CustomRemoveResult: Decodable, Hashable, Sendable {
    public var removed: Bool = false
    public var assetRemoved: Bool = false

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        removed = (try? c.decodeIfPresent(Bool.self, forKey: .removed)) ?? false
        assetRemoved = (try? c.decodeIfPresent(Bool.self, forKey: .assetRemoved)) ?? false
    }

    private enum CodingKeys: String, CodingKey { case removed, assetRemoved }
}

/// `instanceInfo` 返回：管理页打开 / 刷新用。包含当前实例合并后的设置值、
/// 明文 HTTP 确认状态、启用 / 默认 / 隐藏站点和 TVBox 摘要（站点不含 api URL）。
public struct CustomInstanceInfo: Decodable, Hashable, Sendable {
    public var assetId: String = ""
    public var instanceId: String = ""
    public var manifest: CustomManifest = CustomManifest()
    public var settings: [String: CustomJSONValue] = [:]
    public var allowHttpConfirmed: Bool = false
    public var enabledSites: [String] = []
    public var enabledLives: [Int] = []
    public var defaultSite: String?
    public var hiddenSites: [String] = []
    public var tvbox: CustomStoredTvBox?

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        assetId = (try? c.decodeIfPresent(String.self, forKey: .assetId)) ?? ""
        instanceId = (try? c.decodeIfPresent(String.self, forKey: .instanceId)) ?? ""
        manifest = (try? c.decodeIfPresent(CustomManifest.self, forKey: .manifest)) ?? CustomManifest()
        settings = (try? c.decodeIfPresent([String: CustomJSONValue].self, forKey: .settings)) ?? [:]
        allowHttpConfirmed = (try? c.decodeIfPresent(Bool.self, forKey: .allowHttpConfirmed)) ?? false
        enabledSites = (try? c.decodeIfPresent([String].self, forKey: .enabledSites)) ?? []
        let rawLives = (try? c.decodeIfPresent([CustomJSONValue].self, forKey: .enabledLives)) ?? []
        enabledLives = rawLives.compactMap { value -> Int? in
            if let n = value.numberValue { return Int(n) }
            return nil
        }
        defaultSite = try? c.decodeIfPresent(String.self, forKey: .defaultSite)
        hiddenSites = (try? c.decodeIfPresent([String].self, forKey: .hiddenSites)) ?? []
        tvbox = try? c.decodeIfPresent(CustomStoredTvBox.self, forKey: .tvbox)
    }

    private enum CodingKeys: String, CodingKey {
        case assetId, instanceId, manifest, settings, allowHttpConfirmed,
             enabledSites, enabledLives, defaultSite, hiddenSites, tvbox
    }

    /// 把实例的 TVBox 摘要（不含 api URL）合进 manifest，供管理页统一读。
    public var mergedManifest: CustomManifest {
        var copy = manifest
        if copy.tvbox == nil, let tvbox { copy.tvbox = tvbox }
        return copy
    }
}

public struct CustomDiagnostics: Decodable, Hashable, Sendable {
    public var maxInputBytes: Int = 5 * 1024 * 1024 + 1024
    public var maxScriptBytes: Int = 5 * 1024 * 1024

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        maxInputBytes = (try? c.decodeIfPresent(Int.self, forKey: .maxInputBytes))
            ?? (5 * 1024 * 1024 + 1024)
        maxScriptBytes = (try? c.decodeIfPresent(Int.self, forKey: .maxScriptBytes))
            ?? (5 * 1024 * 1024)
    }

    private enum CodingKeys: String, CodingKey { case maxInputBytes, maxScriptBytes }
}

// MARK: - 客户端

/// `dv_custom_call` 的 Swift 绑定与强类型解码。
///
/// 阻塞的 FFI 调用在独立并发队列上跑，不挡主线程。
public enum CustomSourceClient {
    private static let queue = DispatchQueue(label: "com.dvplayer.core.custom",
                                             qos: .userInitiated,
                                             attributes: .concurrent)

    /// 与应用数据目录一致；自定义源的私有资产与实例状态都在这里。
    public static var dataDir: String { AppSettings.directory.path }

    private static func encodePayload(_ payload: [String: Any]) throws -> String {
        do {
            return try Core.encodeJSON(payload)
        } catch {
            throw CustomSourceError(kind: .other, message: "参数无法序列化")
        }
    }

    private static func invoke(op: String, payloadText: String) throws -> [String: Any] {
        let pointer: UnsafeMutablePointer<CChar>? = op.withCString { opPtr in
            payloadText.withCString { payloadPtr in
                dv_custom_call(opPtr, payloadPtr, nil)
            }
        }
        guard let pointer else {
            throw ApiError("核心返回了空指针")
        }
        let text = String(cString: pointer)
        dv_string_free(pointer)
        guard let data = text.data(using: .utf8),
              let object = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw CustomSourceError(kind: .other, message: "核心返回的不是合法 JSON")
        }
        guard object["ok"] as? Bool == true else {
            let message = object["error"] as? String ?? "操作失败"
            let errorCode = object["errorCode"] as? String
            throw CustomSourceError.from(message: message, errorCode: errorCode)
        }
        guard let payload = object["data"] as? [String: Any] else {
            throw CustomSourceError(kind: .other, message: "核心没有返回数据")
        }
        return payload
    }

    /// 原始调用：返回 `data` 字段的 JSON 对象。失败按统一外壳抛出带分类的错误。
    public static func call(op: String, payload: [String: Any] = [:]) async throws -> [String: Any] {
        let payloadText = try encodePayload(payload)
        return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<[String: Any], Error>) in
            queue.async {
                do {
                    continuation.resume(returning: try invoke(op: op, payloadText: payloadText))
                } catch {
                    continuation.resume(throwing: error)
                }
            }
        }
    }

    /// 同步调用：供后台同步线程在构建/应用同步分区时使用，调用方不得在主线程调用。
    public static func callSync(op: String, payload: [String: Any] = [:]) throws -> [String: Any] {
        try invoke(op: op, payloadText: try encodePayload(payload))
    }

    private static func decode<T: Decodable>(_ type: T.Type,
                                             _ object: [String: Any]) throws -> T {
        guard JSONSerialization.isValidJSONObject(object),
              let data = try? JSONSerialization.data(withJSONObject: object) else {
            throw CustomSourceError(kind: .other, message: "核心返回的数据无法解析")
        }
        do {
            return try JSONDecoder().decode(type, from: data)
        } catch {
            throw CustomSourceError(kind: .other,
                                    message: "核心返回的数据无法解析：\(error.localizedDescription)")
        }
    }

    private static func settingsObject(_ settings: [String: CustomJSONValue]) -> [String: Any] {
        var out: [String: Any] = [:]
        for (key, value) in settings { out[key] = value.rawJSON }
        return out
    }

    // MARK: 操作

    public static func preview(
        dataDir: String = CustomSourceClient.dataDir,
        source: String,
        name: String? = nil,
        contentBase64: String? = nil,
        url: String? = nil,
        userAgent: String? = nil,
        allowHttp: Bool = false,
        requestId: String? = nil
    ) async throws -> CustomPreview {
        var payload: [String: Any] = [
            "dataDir": dataDir,
            "source": source,
            "allowHttp": allowHttp,
        ]
        if let name, !name.isEmpty { payload["name"] = name }
        if let contentBase64 { payload["contentBase64"] = contentBase64 }
        if let url { payload["url"] = url }
        if let userAgent, !userAgent.trimmingCharacters(in: .whitespaces).isEmpty {
            payload["userAgent"] = userAgent
        }
        if let requestId, !requestId.isEmpty { payload["requestId"] = requestId }
        return try decode(CustomPreview.self,
                          try await call(op: "preview", payload: payload))
    }

    public static func selectWarehouse(
        dataDir: String = CustomSourceClient.dataDir,
        stagingId: String,
        index: Int,
        allowHttp: Bool = false,
        requestId: String? = nil
    ) async throws -> CustomPreview {
        var payload: [String: Any] = [
            "dataDir": dataDir,
            "stagingId": stagingId,
            "index": index,
            "allowHttp": allowHttp,
        ]
        if let requestId, !requestId.isEmpty { payload["requestId"] = requestId }
        return try decode(CustomPreview.self,
                          try await call(op: "selectWarehouse", payload: payload))
    }

    public static func probe(
        dataDir: String = CustomSourceClient.dataDir,
        stagingId: String,
        selectedSites: [String]? = nil,
        selectedLives: [Int]? = nil,
        allowHttpConfirmed: Bool = false,
        proxy: String = ""
    ) async throws -> CustomProbeReport {
        var payload: [String: Any] = [
            "dataDir": dataDir,
            "stagingId": stagingId,
            "allowHttpConfirmed": allowHttpConfirmed,
        ]
        if let selectedSites { payload["selectedSites"] = selectedSites }
        if let selectedLives { payload["selectedLives"] = selectedLives }
        if !proxy.isEmpty { payload["proxy"] = proxy }
        return try decode(CustomProbeReport.self,
                          try await call(op: "probe", payload: payload))
    }

    public static func confirm(
        dataDir: String = CustomSourceClient.dataDir,
        stagingId: String,
        name: String,
        settings: [String: CustomJSONValue] = [:],
        allowHttpConfirmed: Bool = false,
        sourceId: String? = nil,
        proxy: String? = nil,
        selectedSites: [String]? = nil,
        selectedLives: [Int]? = nil
    ) async throws -> CustomConfirmResult {
        var payload: [String: Any] = [
            "dataDir": dataDir,
            "stagingId": stagingId,
            "settings": settingsObject(settings),
            "allowHttpConfirmed": allowHttpConfirmed,
        ]
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmedName.isEmpty { payload["name"] = trimmedName }
        if let sourceId, !sourceId.isEmpty { payload["sourceId"] = sourceId }
        if let proxy, !proxy.isEmpty { payload["proxy"] = proxy }
        if let selectedSites { payload["selectedSites"] = selectedSites }
        if let selectedLives { payload["selectedLives"] = selectedLives }
        return try decode(CustomConfirmResult.self,
                          try await call(op: "confirm", payload: payload))
    }

    public static func updateSettings(
        dataDir: String = CustomSourceClient.dataDir,
        assetId: String,
        instanceId: String,
        settings: [String: CustomJSONValue],
        confirmHosts: Bool? = nil,
        allowHttpConfirmed: Bool? = nil,
        enabledSites: [String]? = nil,
        defaultSite: String? = nil,
        hiddenSites: [String]? = nil
    ) async throws -> CustomManifest? {
        var payload: [String: Any] = [
            "dataDir": dataDir,
            "assetId": assetId,
            "instanceId": instanceId,
            "settings": settingsObject(settings),
        ]
        if let confirmHosts { payload["confirmHosts"] = confirmHosts }
        if let allowHttpConfirmed { payload["allowHttpConfirmed"] = allowHttpConfirmed }
        if let enabledSites { payload["enabledSites"] = enabledSites }
        if let defaultSite { payload["defaultSite"] = defaultSite }
        if let hiddenSites { payload["hiddenSites"] = hiddenSites }
        let data = try await call(op: "updateSettings", payload: payload)
        return try? decode(CustomManifest.self, data)
    }

    public static func refresh(
        dataDir: String = CustomSourceClient.dataDir,
        assetId: String,
        allowHttp: Bool? = nil,
        userAgent: String? = nil,
        confirmChanges: Bool = false,
        confirmRemovedSites: Bool = false,
        requestId: String? = nil
    ) async throws -> CustomRefreshResult {
        var payload: [String: Any] = [
            "dataDir": dataDir,
            "assetId": assetId,
            "confirmChanges": confirmChanges,
            "confirmRemovedSites": confirmRemovedSites,
        ]
        if let allowHttp { payload["allowHttp"] = allowHttp }
        if let userAgent, !userAgent.trimmingCharacters(in: .whitespaces).isEmpty {
            payload["userAgent"] = userAgent
        }
        if let requestId, !requestId.isEmpty { payload["requestId"] = requestId }
        return try decode(CustomRefreshResult.self,
                          try await call(op: "refresh", payload: payload))
    }

    public static func updateAsset(
        dataDir: String = CustomSourceClient.dataDir,
        assetId: String,
        stagingId: String,
        confirmChanges: Bool = false
    ) async throws -> CustomAssetUpdateResult {
        let payload: [String: Any] = [
            "dataDir": dataDir,
            "assetId": assetId,
            "stagingId": stagingId,
            "confirmChanges": confirmChanges,
        ]
        return try decode(CustomAssetUpdateResult.self,
                          try await call(op: "updateAsset", payload: payload))
    }

    public static func removeInstance(
        dataDir: String = CustomSourceClient.dataDir,
        instanceId: String,
        assetId: String?
    ) async throws -> CustomRemoveResult {
        var payload: [String: Any] = ["dataDir": dataDir, "instanceId": instanceId]
        if let assetId, !assetId.isEmpty { payload["assetId"] = assetId }
        return try decode(CustomRemoveResult.self,
                          try await call(op: "removeInstance", payload: payload))
    }

    public static func listAssets(dataDir: String = CustomSourceClient.dataDir) async throws
        -> [CustomManifest] {
        let data = try await call(op: "listAssets", payload: ["dataDir": dataDir])
        let raw = data["assets"] as? [[String: Any]] ?? []
        return raw.compactMap { try? decode(CustomManifest.self, $0) }
    }

    public static func diagnostics() async throws -> CustomDiagnostics {
        try decode(CustomDiagnostics.self, try await call(op: "diagnostics"))
    }

    /// 读取已有实例当前状态：合并后的设置值、HTTP 确认、启用 / 默认 / 隐藏
    /// 站点与 TVBox 摘要（站点不含 api 地址）。管理页用它预填，避免用默认值
    /// 覆盖已保存的设置。
    public static func instanceInfo(
        dataDir: String = CustomSourceClient.dataDir,
        instanceId: String,
        assetId: String? = nil
    ) async throws -> CustomInstanceInfo {
        var payload: [String: Any] = ["dataDir": dataDir, "instanceId": instanceId]
        if let assetId, !assetId.isEmpty { payload["assetId"] = assetId }
        return try decode(CustomInstanceInfo.self,
                          try await call(op: "instanceInfo", payload: payload))
    }

    @discardableResult
    public static func cancel(requestId: String) async -> Bool {
        guard let data = try? await call(op: "cancel", payload: ["requestId": requestId]) else {
            return false
        }
        return data["cancelled"] as? Bool ?? false
    }
}

// MARK: - 本机凭据与状态

/// 管理页只读当前实例状态：核心没有单独的读实例设置接口，这里按核心
/// 文档化的私有目录布局（`custom-sources/instances/<id>/state.json`）只读回
/// 表单初值；写入一律走 `updateSettings` 等核心操作。
public struct CustomInstanceState: Decodable, Sendable {
    public var settings: [String: CustomJSONValue] = [:]
    public var allowHttpConfirmed: Bool = false
    public var enabledSites: [String] = []
    public var enabledLives: [Int] = []
    public var defaultSite: String?
    public var hiddenSites: [String] = []

    public init() {}

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        settings = (try? c.decodeIfPresent([String: CustomJSONValue].self, forKey: .settings)) ?? [:]
        allowHttpConfirmed = (try? c.decodeIfPresent(Bool.self, forKey: .allowHttpConfirmed)) ?? false
        enabledSites = (try? c.decodeIfPresent([String].self, forKey: .enabledSites)) ?? []
        var lives: [Int] = []
        if let raw = try? c.decodeIfPresent([CustomJSONValue].self, forKey: .enabledLives) {
            lives = raw.compactMap { Int($0.numberValue ?? -1) }
        }
        enabledLives = lives
        defaultSite = try? c.decodeIfPresent(String.self, forKey: .defaultSite)
        hiddenSites = (try? c.decodeIfPresent([String].self, forKey: .hiddenSites)) ?? []
    }

    private enum CodingKeys: String, CodingKey {
        case settings, allowHttpConfirmed, enabledSites, enabledLives, defaultSite, hiddenSites
    }
}

public enum CustomLocalStore {
    /// 与核心 `store::safe_name` 同口径：`[A-Za-z0-9_-]{1,96}` 原样，其它取 SHA-256 前 32 位。
    public static func safeName(_ id: String) -> String {
        let valid = !id.isEmpty && id.utf8.count <= 96 && id.utf8.allSatisfy { byte in
            (byte >= 48 && byte <= 57) || (byte >= 65 && byte <= 90)
                || (byte >= 97 && byte <= 122) || byte == 45 || byte == 95
        }
        if valid { return id }
        let digest = SHA256.hash(data: Data(id.utf8))
        let hex = digest.map { String(format: "%02x", $0) }.joined()
        return "h-" + String(hex.prefix(32))
    }

    private static func root(_ dataDir: String) -> URL {
        URL(fileURLWithPath: dataDir, isDirectory: true)
            .appendingPathComponent("custom-sources", isDirectory: true)
    }

    /// 只读实例 `state.json`；缺失 / 损坏返回默认值。
    public static func loadState(dataDir: String = CustomSourceClient.dataDir,
                                 instanceId: String) -> CustomInstanceState {
        let path = root(dataDir)
            .appendingPathComponent("instances", isDirectory: true)
            .appendingPathComponent(safeName(instanceId), isDirectory: true)
            .appendingPathComponent("state.json")
        guard let data = try? Data(contentsOf: path),
              let state = try? JSONDecoder().decode(CustomInstanceState.self, from: data) else {
            return CustomInstanceState()
        }
        return state
    }

    /// 只读私有 `manifest.json`，补 `listAssets` 公共摘要里没有的 TVBox 站点 /
    /// 直播摘要与「是否有在线订阅」标记。不读取订阅地址或脚本内容。
    public static func loadManifest(dataDir: String = CustomSourceClient.dataDir,
                                    assetId: String) -> CustomManifest? {
        let path = root(dataDir)
            .appendingPathComponent("assets", isDirectory: true)
            .appendingPathComponent(safeName(assetId), isDirectory: true)
            .appendingPathComponent("manifest.json")
        guard let data = try? Data(contentsOf: path),
              let manifest = try? JSONDecoder().decode(CustomManifest.self, from: data) else {
            return nil
        }
        return manifest
    }
}

// MARK: - 动态设置校验（纯逻辑，供界面与测试共用）

public enum CustomSettingsValidation {
    /// 初始化设置表单值：按声明字段填默认值；已有保存值只保留声明内的 key。
    public static func initialValues(fields: [CustomSettingsField],
                                     existing: [String: CustomJSONValue] = [:])
        -> [String: CustomJSONValue] {
        var out: [String: CustomJSONValue] = [:]
        for field in fields {
            if let saved = existing[field.key] {
                out[field.key] = saved
                continue
            }
            switch field.kind.lowercased() {
            case "url", "text":
                out[field.key] = field.defaultValue.stringValue != nil
                    ? field.defaultValue : .string("")
            case "number":
                out[field.key] = field.defaultValue.numberValue != nil
                    ? field.defaultValue : .number(0)
            case "bool":
                out[field.key] = field.defaultValue.boolValue != nil
                    ? field.defaultValue : .bool(false)
            case "select":
                if field.options.contains(where: { $0.value == field.defaultValue }) {
                    out[field.key] = field.defaultValue
                } else if let first = field.options.first {
                    out[field.key] = first.value
                } else {
                    out[field.key] = .null
                }
            default:
                out[field.key] = field.defaultValue
            }
        }
        return out
    }

    /// 返回中文错误列表；空数组表示可以提交。与核心 validate_settings 保持同口径。
    public static func issues(fields: [CustomSettingsField],
                              values: [String: CustomJSONValue]) -> [String] {
        var issues: [String] = []
        for field in fields {
            let label = field.label.isEmpty ? field.key : field.label
            let value = values[field.key] ?? field.defaultValue
            switch field.kind.lowercased() {
            case "url":
                let text = (value.stringValue ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                if text.isEmpty {
                    if field.required { issues.append("「\(label)」不能为空") }
                } else if let url = URL(string: text),
                          let scheme = url.scheme?.lowercased(),
                          scheme == "http" || scheme == "https", url.host != nil {
                    // 合法
                } else {
                    issues.append("「\(label)」需要有效的 http(s) 地址")
                }
            case "text":
                let text = value.stringValue ?? ""
                if field.required && text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    issues.append("「\(label)」不能为空")
                }
                if text.count > 2048 {
                    issues.append("「\(label)」过长")
                }
            case "number":
                guard let number = value.numberValue, number.isFinite else {
                    issues.append("「\(label)」需要数字")
                    continue
                }
                if let min = field.min, number < min {
                    issues.append("「\(label)」不能小于 \(formatNumber(min))")
                }
                if let max = field.max, number > max {
                    issues.append("「\(label)」不能大于 \(formatNumber(max))")
                }
            case "bool":
                if value.boolValue == nil {
                    issues.append("「\(label)」需要开关值")
                }
            case "select":
                let allowed = field.options.contains { option in
                    option.value == value
                        || (option.value.stringValue != nil
                            && option.value.stringValue == value.stringValue)
                }
                if !allowed {
                    issues.append("「\(label)」不在可选值中")
                }
            default:
                break
            }
        }
        return Array(Set(issues)).sorted()
    }

    public static func formatNumber(_ value: Double) -> String {
        if value.rounded() == value, abs(value) < Double(Int.max / 2) {
            return String(Int(value))
        }
        return String(value)
    }
}

/// 能力 / 权限文案。未知能力保留原样，避免编造支持。
public enum CustomCapabilityLabel {
    public static func label(_ capability: String) -> String {
        switch capability.lowercased() {
        case "html": return "HTML 解析"
        case "browsersession": return "浏览器会话"
        case "browsermedia": return "浏览器媒体"
        case "browserheaders": return "浏览器请求头"
        case "browserhtmlcheck": return "浏览器页面检测"
        case "http": return "HTTP 请求"
        case "crypto": return "数据工具"
        case "storage": return "本机存储"
        case "media": return "媒体取流"
        case "media.playlist": return "媒体播放列表"
        case "media.request": return "媒体请求代理"
        case "programmes": return "节目单"
        case "filters": return "分类筛选"
        default: return capability
        }
    }
}
