import XCTest
import DvCore

/// 「添加」弹框的类型注册表：桌面端（macOS / Windows）同一份 id、顺序、分组与
/// 文案（本测试锁 macOS 这份）；未实现的网盘 / 文件协议不出现；未知类型兜底到飞牛影视。
final class SourceKindCatalogTests: XCTestCase {
    func testAddableKindsKeepThreeEndOrder() {
        XCTAssertEqual(SourceKindCatalog.addable.map(\.id),
                       ["local", "p115", "quark", "smb", "nfs", "webdav", "strm", "fnos",
                        "emby", "jellyfin", "plex", "iptv"])
        XCTAssertEqual(SourceKindCatalog.addable.map(\.label),
                       ["本地文件夹", "115 网盘", "夸克网盘", "SMB", "NFS", "WebDAV", "STRM 文件夹", "飞牛影视",
                        "Emby", "Jellyfin", "Plex", "IPTV"])
    }

    func testGroupsMatchProductCopy() {
        XCTAssertEqual(SourceKindGroup.allCases.map(\.title),
                       ["网盘与 NAS", "媒体服务器", "直播"])
        XCTAssertEqual(SourceKindCatalog.entries(in: .storage).map(\.id),
                       ["local", "p115", "quark", "smb", "nfs", "webdav", "strm"])
        XCTAssertEqual(SourceKindCatalog.entries(in: .media).map(\.id),
                       ["fnos", "emby", "jellyfin", "plex"])
        XCTAssertEqual(SourceKindCatalog.entries(in: .live).map(\.id), ["iptv"])
    }

    func testUnimplementedKindsStayHidden() {
        for kind in ["115", "sftp"] {
            XCTAssertNil(SourceKindCatalog.entry(kind))
        }
    }

    func testAliasesAndUnknownFallback() {
        XCTAssertEqual(SourceKindCatalog.normalize("feiniu"), "fnos")
        XCTAssertEqual(SourceKindCatalog.normalize("FNOS"), "fnos")
        XCTAssertEqual(SourceKindCatalog.normalize("future"), "fnos")
        XCTAssertEqual(SourceKindCatalog.entry("future"), nil)
    }

    func testAddPickerGroupsFollowTheEntry() {
        // 服务器页只显示网盘 / NAS 与媒体服务器（live 被入口过滤掉）。
        XCTAssertEqual(SourceKindCatalog.groups(for: [.storage, .media]), [.storage, .media])
        XCTAssertEqual(SourceKindCatalog.groups(for: [.live]), [.live])
        XCTAssertEqual(SourceKindCatalog.groups(for: [.media, .live, .storage]),
                       [.storage, .media, .live])
        XCTAssertEqual(Set(SourceKindCatalog.groups(for: [.storage, .media])), [.storage, .media])
    }
}
