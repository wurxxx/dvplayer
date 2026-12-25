import XCTest
import DvCore

/// 自定义源 Swift 绑定层的纯数据测试：错误分类（具名 errorCode / 文案兜底）、
/// TVBox / 设置字段 / manifest 解码、设置校验、Paged.hasMore 兼容与本地只读路径。
/// 不调用 FFI（核心链路由 Rust 侧测试覆盖），也不访问真实网络或第三方源。
final class CustomSourceTests: XCTestCase {
    private func decode<T: Decodable>(_ type: T.Type, _ object: [String: Any]) throws -> T {
        let data = try JSONSerialization.data(withJSONObject: object)
        return try JSONDecoder().decode(type, from: data)
    }

    func testErrorClassificationPrefersNamedCode() {
        let key = CustomSourceError.from(message: "任意", errorCode: "KEY_REQUIRED")
        XCTAssertEqual(key.kind, .other)
        XCTAssertFalse(key.message.contains("密钥"))
        let decrypt = CustomSourceError.from(message: "任意", errorCode: "DECRYPT_FAILED")
        XCTAssertEqual(decrypt.kind, .other)
        XCTAssertEqual(CustomSourceError.from(message: "任意", errorCode: "HTTP_CONFIRM_REQUIRED").kind,
                       .httpConfirmRequired)
        XCTAssertEqual(CustomSourceError.from(message: "任意", errorCode: "CONFIRM_REQUIRED").kind,
                       .hostConfirmRequired)
        XCTAssertEqual(CustomSourceError.from(message: "任意", errorCode: "INTERACTION_REQUIRED").kind,
                       .interactionRequired)
        XCTAssertEqual(CustomSourceError.from(message: "任意", errorCode: "NO_SUPPORTED_SITE").kind,
                       .noSupportedSite)
    }

    func testErrorClassificationFallsBackToText() {
        let locked = CustomSourceError.from(
            message: "LOCKED: 加密来源已锁定，请输入导入密钥解锁")
        XCTAssertEqual(locked.kind, .other)
        XCTAssertFalse(locked.message.contains("密钥"))
        XCTAssertEqual(CustomSourceError.from(
            message: "该地址使用明文 HTTP，需确认允许后重试").kind, .httpConfirmRequired)
        XCTAssertEqual(CustomSourceError.from(
            message: "站点地址改变，需要重新确认授权域名：example.com").kind, .hostConfirmRequired)
        let decrypt = CustomSourceError.from(
            message: "导入密钥不正确或文件已被篡改")
        XCTAssertEqual(decrypt.kind, .other)
        XCTAssertFalse(decrypt.message.contains("密钥"))
        let needKey = CustomSourceError.from(
            message: "订阅内容已加密，需要输入导入密钥")
        XCTAssertEqual(needKey.kind, .other)
        XCTAssertFalse(needKey.message.contains("密钥"))
        XCTAssertEqual(CustomSourceError.from(message: "下载失败").kind, .other)
    }

    func testPreviewDecodesTVBoxCountsSitesLivesAndSettings() throws {
        let json: [String: Any] = [
            "stagingId": "stage-1",
            "inputName": "synthetic.json",
            "needsKey": false,
            "responseType": "json",
            "canConfirm": true,
            "locked": false,
            "format": "tvbox",
            "displayName": "合成 TVBox",
            "version": "tvbox",
            "api": "tvbox",
            "requires": ["html", "http"],
            "permissions": [
                "domains": ["api.example.com", "live.example.com"],
                "capabilities": ["html", "http"],
                "unsupported": ["browserSession"],
                "http": true,
            ],
            "fingerprint": String(repeating: "a", count: 64),
            "encrypted": false,
            "signaturePresent": false,
            "trust": "unsigned",
            "settingsFields": [],
            "allowedHosts": ["api.example.com"],
            "duplicateAssets": [["assetId": "cs-old", "displayName": "旧来源"]],
            "tvbox": [
                "warehouses": [["index": 0, "name": "仓库一", "host": "cfg.example.com"]],
                "sites": [
                    ["index": 0, "key": "s1", "name": "可用站点", "type": 1,
                     "api": "https://api.example.com/", "extKind": "none", "status": "supported",
                     "reason": "", "searchable": true, "quickSearch": true, "filterable": false,
                     "http": false],
                    ["index": 1, "key": "s2", "name": "外部爬虫站点", "type": 3,
                     "api": "csp_Foo", "extKind": "object", "status": "unsupported",
                     "reason": "需要外部爬虫运行环境", "searchable": false, "quickSearch": false,
                     "filterable": false, "http": true],
                ],
                "lives": [
                    ["index": 0, "name": "直播A", "type": 0, "status": "validate",
                     "reason": "", "http": false, "urlHost": "live.example.com", "hasUa": false],
                ],
                "counts": [
                    "sites": 2, "supportedSites": 1, "unsupportedSites": 1,
                    "lives": 1, "parses": 4,
                ],
                "spiderPresent": true,
                "spiderDeclaredMd5": true,
            ],
        ]
        let preview = try decode(CustomPreview.self, json)
        XCTAssertEqual(preview.stagingId, "stage-1")
        XCTAssertEqual(preview.manifest.format, "tvbox")
        XCTAssertEqual(preview.manifest.formatLabel, "TVBox 配置")
        XCTAssertEqual(preview.manifest.trustLabel, "未签名")
        XCTAssertTrue(preview.canConfirm)
        XCTAssertFalse(preview.locked)
        XCTAssertEqual(preview.duplicateAssets.map(\.assetId), ["cs-old"])
        XCTAssertEqual(preview.tvbox?.counts.sites, 2)
        XCTAssertEqual(preview.tvbox?.counts.supportedSites, 1)
        XCTAssertEqual(preview.tvbox?.sites.first?.isSupported, true)
        XCTAssertEqual(preview.tvbox?.sites.last?.isSupported, false)
        XCTAssertEqual(preview.tvbox?.sites.last?.reason, "需要外部爬虫运行环境")
        XCTAssertEqual(preview.tvbox?.lives.first?.isImportable, true)
        XCTAssertEqual(preview.tvbox?.warehouses.first?.host, "cfg.example.com")
        XCTAssertEqual(preview.manifest.permissions.unsupported, ["browserSession"])
        XCTAssertTrue(preview.manifest.permissions.http)
    }

    func testLockedPreviewDecodesWithoutPermissions() throws {
        let json: [String: Any] = [
            "ok": true,
            "locked": true,
            "encrypted": true,
            "needsKey": true,
            "canConfirm": false,
            "fingerprint": "abc",
            "size": 1234,
            "format": "encrypted",
            "responseType": "encrypted",
        ]
        let preview = try decode(CustomPreview.self, json)
        XCTAssertTrue(preview.locked)
        XCTAssertTrue(preview.manifest.encrypted)
        XCTAssertFalse(preview.canConfirm)
        XCTAssertNil(preview.stagingId)
        XCTAssertEqual(preview.size, 1234)
        XCTAssertEqual(preview.manifest.formatLabel, "DVPlayer")
        XCTAssertTrue(preview.manifest.permissions.domains.isEmpty)
    }

    func testSettingsFieldsAndValidation() throws {
        let fields: [[String: Any]] = [
            ["key": "site", "label": "站点地址", "type": "url", "required": true,
             "default": "https://demo.example.com/", "help": "站点根地址"],
            ["key": "limit", "label": "每页数量", "type": "number", "required": false,
             "default": 20, "min": 1, "max": 100, "step": 1],
            ["key": "timeout", "label": "超时", "type": "number", "required": false, "default": 35],
            ["key": "quality", "label": "画质", "type": "select", "required": false,
             "default": "auto",
             "options": [
                ["label": "自动", "value": "auto", "home": true],
                ["label": "1080P", "value": "1080"],
             ]],
            ["key": "cache", "label": "启用缓存", "type": "bool", "required": false, "default": true],
        ]
        let fieldsData = try JSONSerialization.data(withJSONObject: fields)
        let decoded = try JSONDecoder().decode([CustomSettingsField].self, from: fieldsData)
        XCTAssertEqual(decoded.map(\.key), ["site", "limit", "timeout", "quality", "cache"])
        XCTAssertEqual(decoded[0].defaultValue.stringValue, "https://demo.example.com/")
        XCTAssertEqual(decoded[1].defaultValue.numberValue, 20)
        XCTAssertEqual(decoded[1].min, 1)
        XCTAssertEqual(decoded[1].max, 100)
        XCTAssertEqual(decoded[3].options.count, 2)
        XCTAssertEqual(decoded[3].options.first?.home, true)
        XCTAssertEqual(decoded[4].defaultValue.boolValue, true)

        var values = CustomSettingsValidation.initialValues(fields: decoded)
        XCTAssertEqual(values["site"]?.stringValue, "https://demo.example.com/")
        XCTAssertEqual(values["limit"]?.numberValue, 20)
        XCTAssertEqual(values["quality"]?.stringValue, "auto")
        XCTAssertTrue(CustomSettingsValidation.issues(fields: decoded, values: values).isEmpty)

        values["site"] = CustomJSONValue.string("ftp://bad.example.com")
        values["limit"] = CustomJSONValue.number(200)
        values["timeout"] = CustomJSONValue.string("abc")
        let issues = CustomSettingsValidation.issues(fields: decoded, values: values)
        XCTAssertTrue(issues.contains { $0.contains("站点地址") })
        XCTAssertTrue(issues.contains { $0.contains("每页数量") })
        XCTAssertTrue(issues.contains { $0.contains("超时") })

        values["site"] = CustomJSONValue.string("https://ok.example.com/")
        values["limit"] = CustomJSONValue.number(50)
        values["timeout"] = CustomJSONValue.number(35)
        XCTAssertTrue(CustomSettingsValidation.issues(fields: decoded, values: values).isEmpty)

        // 保存过的值保留，未知 key 不进入提交表。
        let initial = CustomSettingsValidation.initialValues(
            fields: decoded,
            existing: ["limit": CustomJSONValue.number(42),
                       "unknown": CustomJSONValue.string("x")])
        XCTAssertEqual(initial["limit"]?.numberValue, 42)
        XCTAssertNil(initial["unknown"])
    }

    func testStoredManifestKeepsOnlyOnlineFlagAndNonSensitiveTVBoxSummary() throws {
        let manifest: [String: Any] = [
            "assetId": "cs-1",
            "format": "tvbox",
            "displayName": "合成订阅",
            "permissions": ["domains": ["cfg.example.com"], "capabilities": ["html"], "unsupported": [], "http": false],
            "fingerprint": "fp",
            "encrypted": true,
            "trust": "encrypted-local",
            "settingsFields": [],
            "allowedHosts": ["cfg.example.com"],
            "sourceUrl": "http://private.example.com/sub?token=SECRET",
            "tvbox": [
                "sites": [
                    ["key": "s1", "name": "站点", "type": 1, "api": "https://api.example.com/?k=SECRET",
                     "status": "supported", "reason": "", "searchable": true, "quickSearch": false,
                     "filterable": true, "http": false],
                ],
                "lives": [
                    ["name": "直播", "type": 0, "url": "https://live.example.com/x?token=SECRET",
                     "status": "validate", "reason": "", "http": false],
                ],
                "parseCount": 2,
            ],
            "previousFingerprint": "old-fp",
        ]
        let decoded = try decode(CustomManifest.self, manifest)
        XCTAssertTrue(decoded.hasOnlineSubscription)
        XCTAssertTrue(decoded.hasHttpSubscription)
        XCTAssertEqual(decoded.previousFingerprint, "old-fp")
        XCTAssertEqual(decoded.tvbox?.sites.map(\.key), ["s1"])
        XCTAssertEqual(decoded.tvbox?.sites.first?.searchable, true)
        XCTAssertEqual(decoded.tvbox?.sites.first?.filterable, true)
        XCTAssertEqual(decoded.tvbox?.lives.map(\.name), ["直播"])

        // 公共摘要没有 sourceUrl / tvbox 时也能正常解（不把未知当错误）。
        let publicManifest = try decode(CustomManifest.self, [
            "assetId": "cs-2",
            "format": "dvplayer",
            "displayName": "脚本",
            "fingerprint": "fp2",
            "permissions": ["domains": [], "capabilities": ["html"], "unsupported": [], "http": false],
        ])
        XCTAssertFalse(publicManifest.hasOnlineSubscription)
        XCTAssertFalse(publicManifest.hasHttpSubscription)
        XCTAssertNil(publicManifest.tvbox)
        XCTAssertEqual(publicManifest.formatLabel, "DVPlayer 脚本")
    }

    func testLiveProgrammeDecoding() throws {
        let programme = try decode(LiveProgramme.self, [
            "id": "p-1",
            "title": "新闻联播",
            "description": "摘要",
            "posterPath": "poster.jpg",
            "startMs": 1_700_000_000_000,
            "endMs": 1_700_001_800_000,
            "canCatchup": true,
            "isLive": false,
            "playItemId": "src:p-1",
        ])
        XCTAssertEqual(programme.id, "p-1")
        XCTAssertEqual(programme.title, "新闻联播")
        XCTAssertEqual(programme.description, "摘要")
        XCTAssertEqual(programme.startMs, 1_700_000_000_000)
        XCTAssertEqual(programme.endMs, 1_700_001_800_000)
        XCTAssertTrue(programme.canCatchup)
        XCTAssertFalse(programme.isLive)
        XCTAssertEqual(programme.playItemId, "src:p-1")
        XCTAssertEqual(programme.posterPath, "poster.jpg")

        let minimal = try decode(LiveProgramme.self, [
            "id": "p-2",
            "title": "精简条目",
            "startMs": 123,
        ])
        XCTAssertFalse(minimal.canCatchup)
        XCTAssertFalse(minimal.isLive)
        XCTAssertNil(minimal.endMs)
        XCTAssertNil(minimal.playItemId)
    }

    func testInstanceInfoDecodesSavedSettingsAndTVBoxSummary() throws {
        let json: [String: Any] = [
            "assetId": "cs-1",
            "instanceId": "cs-inst",
            "manifest": [
                "assetId": "cs-1",
                "format": "tvbox",
                "displayName": "订阅",
                "permissions": ["domains": ["cfg.example.com"], "capabilities": ["html"], "unsupported": [], "http": true],
                "fingerprint": "fp",
                "settingsFields": [
                    ["key": "site", "label": "站点", "type": "url", "required": true, "default": "https://demo.example.com/"],
                    ["key": "limit", "label": "数量", "type": "number", "required": false, "default": 20],
                ],
            ],
            "settings": ["site": "https://saved.example.com/", "limit": 33],
            "allowHttpConfirmed": true,
            "enabledSites": ["s1"],
            "enabledLives": [0],
            "defaultSite": "s1",
            "hiddenSites": ["s2"],
            "tvbox": [
                "sites": [
                    ["key": "s1", "name": "站点一", "type": 1, "status": "supported",
                     "reason": "", "searchable": true, "quickSearch": false, "filterable": false, "http": false],
                    ["key": "s2", "name": "站点二", "type": 1, "status": "supported",
                     "reason": "", "searchable": false, "quickSearch": false, "filterable": true, "http": true],
                ],
                "lives": [
                    ["index": 0, "name": "直播", "type": 0, "status": "validate",
                     "reason": "", "http": false, "urlHost": "live.example.com", "hasUa": false],
                ],
                "warehouses": [],
            ],
        ]
        let info = try decode(CustomInstanceInfo.self, json)
        XCTAssertEqual(info.assetId, "cs-1")
        XCTAssertEqual(info.instanceId, "cs-inst")
        XCTAssertEqual(info.settings["site"]?.stringValue, "https://saved.example.com/")
        XCTAssertEqual(info.settings["limit"]?.numberValue, 33)
        XCTAssertTrue(info.allowHttpConfirmed)
        XCTAssertEqual(info.enabledSites, ["s1"])
        XCTAssertEqual(info.enabledLives, [0])
        XCTAssertEqual(info.defaultSite, "s1")
        XCTAssertEqual(info.hiddenSites, ["s2"])
        let merged = info.mergedManifest
        XCTAssertEqual(merged.tvbox?.sites.map(\.key), ["s1", "s2"])
        XCTAssertEqual(merged.tvbox?.sites.first?.searchable, true)
        XCTAssertEqual(merged.tvbox?.sites.last?.filterable, true)
        XCTAssertEqual(merged.tvbox?.lives.map(\.name), ["直播"])

        // 管理页预填必须保留保存值，而不是回落到字段默认值。
        let values = CustomSettingsValidation.initialValues(
            fields: merged.settingsFields, existing: info.settings)
        XCTAssertEqual(values["site"]?.stringValue, "https://saved.example.com/")
        XCTAssertEqual(values["limit"]?.numberValue, 33)
    }

    func testPagedHasMoreCompatibility() throws {
        let modern = try decode(Paged<MediaItem>.self, [
            "items": [], "total": -1, "page": 1, "pageSize": 60, "hasMore": true,
            "nextCursor": "cursor-2",
        ])
        XCTAssertTrue(modern.more)
        XCTAssertNil(modern.knownTotal)
        XCTAssertEqual(modern.nextCursor, "cursor-2")

        let modernLast = try decode(Paged<MediaItem>.self, [
            "items": [], "total": 0, "page": 2, "pageSize": 60, "hasMore": false,
        ])
        XCTAssertFalse(modernLast.more)

        // 老核心没有 hasMore：回退 page * pageSize < total。
        let legacy = try decode(Paged<MediaItem>.self, [
            "items": [], "total": 100, "page": 1, "pageSize": 60,
        ])
        XCTAssertTrue(legacy.more)
        XCTAssertEqual(legacy.knownTotal, 100)
        XCTAssertNil(legacy.nextCursor)

        let legacyLast = try decode(Paged<MediaItem>.self, [
            "items": [], "total": 100, "page": 2, "pageSize": 60,
        ])
        XCTAssertFalse(legacyLast.more)

        let legacyUnknown = try decode(Paged<MediaItem>.self, [
            "items": [], "total": -1, "page": 1, "pageSize": 60,
        ])
        XCTAssertFalse(legacyUnknown.more)
    }

    func testLocalStoreSafeNameAndStateRead() throws {
        XCTAssertEqual(CustomLocalStore.safeName("cs-abc_123"), "cs-abc_123")
        let hashed = CustomLocalStore.safeName("含 空格/id")
        XCTAssertTrue(hashed.hasPrefix("h-"))
        XCTAssertEqual(hashed.count, 34)

        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("dv-custom-state-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let instanceId = "cs-inst-1"
        let instanceDir = root
            .appendingPathComponent("custom-sources/instances", isDirectory: true)
            .appendingPathComponent(instanceId, isDirectory: true)
        try FileManager.default.createDirectory(at: instanceDir, withIntermediateDirectories: true)
        let state: [String: Any] = [
            "settings": ["site": "https://demo.example.com/", "limit": 20],
            "allowHttpConfirmed": true,
            "enabledSites": ["s1"],
            "enabledLives": [0, 2],
            "defaultSite": "s1",
            "hiddenSites": ["s2"],
        ]
        let data = try JSONSerialization.data(withJSONObject: state)
        try data.write(to: instanceDir.appendingPathComponent("state.json"))

        let loaded = CustomLocalStore.loadState(dataDir: root.path, instanceId: instanceId)
        XCTAssertEqual(loaded.settings["site"]?.stringValue, "https://demo.example.com/")
        XCTAssertEqual(loaded.settings["limit"]?.numberValue, 20)
        XCTAssertTrue(loaded.allowHttpConfirmed)
        XCTAssertEqual(loaded.enabledSites, ["s1"])
        XCTAssertEqual(loaded.enabledLives, [0, 2])
        XCTAssertEqual(loaded.defaultSite, "s1")
        XCTAssertEqual(loaded.hiddenSites, ["s2"])

        // 缺失 / 损坏都退回默认值，不抛错。
        XCTAssertTrue(CustomLocalStore.loadState(dataDir: root.path, instanceId: "missing")
            .enabledSites.isEmpty)
    }

    /// 走真实 `dv_custom_call` C ABI（不联网）：本地预览合成 TVBox 配置 + diag + listAssets，
    /// 以及明文 HTTP 订阅地址在未确认时返回 `HTTP_CONFIRM_REQUIRED`（在发请求之前拦下）。
    func testPreviewThroughCustomFFI() async throws {
        let root = FileManager.default.temporaryDirectory
            .appendingPathComponent("dv-custom-preview-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }

        let config: [String: Any] = [
            "sites": [
                ["key": "c1", "name": "CSP 站点", "type": 3, "api": "csp_Demo",
                 "searchable": 0],
            ],
            "lives": [
                ["name": "合成直播", "type": 0, "url": "https://live.example.com/a.m3u"],
            ],
        ]
        let bytes = try JSONSerialization.data(withJSONObject: config)
        let preview = try await CustomSourceClient.preview(
            dataDir: root.path,
            source: "file",
            name: "synthetic.json",
            contentBase64: bytes.base64EncodedString())
        XCTAssertEqual(preview.manifest.format, "tvbox")
        XCTAssertEqual(preview.tvbox?.counts.sites, 1)
        XCTAssertEqual(preview.tvbox?.counts.supportedSites, 0)
        XCTAssertEqual(preview.tvbox?.counts.unsupportedSites, 1)
        XCTAssertEqual(preview.tvbox?.counts.lives, 1)
        XCTAssertEqual(preview.tvbox?.sites.first?.status, "unsupported")
        XCTAssertEqual(preview.tvbox?.lives.first?.isImportable, true)
        XCTAssertTrue(preview.canConfirm) // 直播可单独确认
        XCTAssertFalse(preview.locked)
        XCTAssertNotNil(preview.stagingId)
        XCTAssertFalse(preview.manifest.fingerprint.isEmpty)

        let diagnostics = try await CustomSourceClient.diagnostics()
        XCTAssertGreaterThan(diagnostics.maxInputBytes, 0)
        XCTAssertGreaterThanOrEqual(diagnostics.maxScriptBytes, 0)

        let assets = try await CustomSourceClient.listAssets(dataDir: root.path)
        XCTAssertTrue(assets.isEmpty)

        // instanceInfo 操作已被核心识别；缺少实例绑定时报 NOT_FOUND 而不是 UNSUPPORTED。
        do {
            _ = try await CustomSourceClient.instanceInfo(
                dataDir: root.path, instanceId: "missing-instance")
            XCTFail("不存在的实例应报错")
        } catch let error as CustomSourceError {
            XCTAssertNotEqual(error.kind, .unsupported)
            XCTAssertFalse(error.message.isEmpty)
        }

        // 明文 HTTP 订阅未确认：核心在联网前就返回 HTTP_CONFIRM_REQUIRED。
        do {
            _ = try await CustomSourceClient.preview(
                dataDir: root.path,
                source: "url",
                url: "http://plain.example.invalid/config.json",
                allowHttp: false)
            XCTFail("未确认明文 HTTP 时应拒绝")
        } catch let error as CustomSourceError {
            XCTAssertEqual(error.kind, .httpConfirmRequired)
            XCTAssertFalse(error.message.isEmpty)
        }
    }

    func testJSONValueConvertsToSerializableObjects() throws {
        let value: CustomJSONValue = .object([
            "text": .string("中文"),
            "count": .number(3),
            "flag": .bool(true),
            "nothing": .null,
        ])
        XCTAssertTrue(JSONSerialization.isValidJSONObject(value.rawJSON))
        let text = try JSONSerialization.data(withJSONObject: value.rawJSON)
        let decoded = try JSONDecoder().decode(CustomJSONValue.self, from: text)
        XCTAssertEqual(decoded, value)
    }

    // MARK: - 首页栏目 moreTarget 与 scoped 筛选请求的 DTO 兼容

    func testHomeSectionDecodesMoreTarget() throws {
        let section: HomeSection = try decode(HomeSection.self, [
            "id": "src:l:hot", "title": "热门", "kind": "section",
            "moreId": "src:l:hot", "moreTarget": "list", "items": [],
        ])
        XCTAssertEqual(section.moreId, "src:l:hot")
        XCTAssertEqual(section.moreTarget, "list")

        let item: HomeSection = try decode(HomeSection.self, [
            "id": "src:s:1", "title": "精选", "kind": "section",
            "moreId": "src:i:abc", "moreTarget": "item", "items": [],
        ])
        XCTAssertEqual(item.moreTarget, "item")
    }

    /// 旧核心没有 moreTarget 字段：必须解码成功且为 nil，由调用方走 legacy 分派。
    func testHomeSectionDecodesWithoutMoreTarget() throws {
        let section: HomeSection = try decode(HomeSection.self, [
            "id": "src:l:hot", "title": "热门", "kind": "section",
            "moreId": "src:l:hot", "items": [],
        ])
        XCTAssertEqual(section.moreId, "src:l:hot")
        XCTAssertNil(section.moreTarget)
    }

    /// scoped 筛选请求的 query 是 ListQuery JSON：filters / cursor 等键名必须和
    /// core 的 serde camelCase 对齐，多选值保持数组编码。
    func testListQueryEncodesScopedFilterRequest() throws {
        let query = ListQuery(kinds: ["movie"],
                              filters: [
                                  "genre": .string("comedy"),
                                  "tags": .array([.string("a"), .string("b")]),
                              ],
                              cursor: "cur-1")
        let data = try JSONEncoder().encode(query)
        let object = try JSONSerialization.jsonObject(with: data) as? [String: Any]
        XCTAssertEqual(object?["kinds"] as? [String], ["movie"])
        XCTAssertEqual(object?["cursor"] as? String, "cur-1")
        let filters = object?["filters"] as? [String: Any]
        XCTAssertEqual(filters?["genre"] as? String, "comedy")
        XCTAssertEqual(filters?["tags"] as? [String], ["a", "b"])

        // 空 query（默认条件）编码后核心按默认 ListQuery 处理，不能出现 null filters。
        let empty = try JSONEncoder().encode(ListQuery())
        let emptyObject = try JSONSerialization.jsonObject(with: empty) as? [String: Any]
        XCTAssertTrue((emptyObject?["filters"] as? [String: Any] ?? [:]).isEmpty)
    }
}
