import SwiftUI
import DvCore

@main
struct DvPlayerApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate

    var body: some Scene {
        WindowGroup {
            ShellView()
                .environmentObject(AppState.shared)
                .frame(minWidth: 1080, minHeight: 680)
                .task { await AppState.shared.start() }
        }
        .windowStyle(.hiddenTitleBar)
        .defaultSize(width: 1440, height: 900)
        .commands {
            // 单窗口应用，不需要「新建窗口」。
            CommandGroup(replacing: .newItem) {}
        }
    }
}

final class AppDelegate: NSObject, NSApplicationDelegate {
    /// Cmd+Q / 注销：单窗口应用的普通窗口关闭回调不会走，
    /// 这里兜底停 mpv、卸 ISO 并清掉全屏时的 presentationOptions。
    func applicationWillTerminate(_ notification: Notification) {
        PlayerLauncher.shared.shutdownForTermination()
        NSApp.presentationOptions = []
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Emby / Jellyfin 认证头要带设备名和应用版本：建源之前注入。
        Core.setClientInfo()
        LibraryCoverStore.registerFonts()

        // 离线自检：渲一张库封面写盘就退出（构图回归用，不影响正常启动）。
        if let out = ProcessInfo.processInfo.environment["DVPLAYER_COVER_TEST"],
           let paths = ProcessInfo.processInfo.environment["DVPLAYER_COVER_TEST_IMAGES"]?
               .split(separator: ",").map(String.init) {
            let style = ProcessInfo.processInfo.environment["DVPLAYER_COVER_TEST_STYLE"] ?? "slice"
            let title = ProcessInfo.processInfo.environment["DVPLAYER_COVER_TEST_TITLE"] ?? "电影"
            let backdropPaths = ProcessInfo.processInfo
                .environment["DVPLAYER_COVER_TEST_BACKDROPS"]?
                .split(separator: ",").map(String.init) ?? []
            _ = LibraryCoverStore.renderTest(imagePaths: paths, backdropPaths: backdropPaths,
                                             title: title, style: style, to: out)
            NSApp.terminate(nil)
            return
        }
        // 外观：设置里的三选一；截图自检时 DVPLAYER_APPEARANCE 覆盖这一次运行。
        (Appearance.fromEnvironment ?? .current).apply()
        Appearance.scheduleSwitchFromEnvironment()
        AccentSettings.scheduleSwitchFromEnvironment()
        NSApp.setActivationPolicy(.regular)
        NSApp.activate(ignoringOtherApps: true)

        // 上次异常退出可能留下挂载中的 ISO 临时目录。
        // hdiutil detach 可能要几秒：放后台，别让 App 启动第一帧卡住。
        DispatchQueue.global(qos: .utility).async {
            BluRayDisc.cleanupStaleMounts()
        }

        // 起窗就抢焦点，红绿灯才是彩色的（非活动窗口是灰点，深色侧栏上看不清）。
        // 窗口 chrome：没有标题栏，三个按钮浮在侧栏左上角。
        // 系统自带的红绿灯在「没有标题栏 + 内容满窗」时靠不住（非前台会淡成灰点），
        // 所以藏掉它们，由界面里的 WindowControls 画三个同样的圆点（见 ShellView）。
        DispatchQueue.main.async {
            for window in NSApp.windows {
                window.backgroundColor = NSColor(srgbRed: 0x14 / 255.0,
                                                 green: 0x14 / 255.0,
                                                 blue: 0x19 / 255.0,
                                                 alpha: 1)
                window.title = "DV Player"
                window.titlebarAppearsTransparent = true
                window.titleVisibility = .hidden
                window.styleMask.insert(.fullSizeContentView)
                // 无标题栏，整窗背景可拖（系统原生拖动，双击缩放）。
                // 搜索框是 AppKit 的 NSSearchField，整块会自己吃掉点击，
                // 不会被当成拖窗口——点放大镜 / 内边距也能直接输入。
                window.isMovableByWindowBackground = true

                window.standardWindowButton(.closeButton)?.isHidden = true
                window.standardWindowButton(.miniaturizeButton)?.isHidden = true
                window.standardWindowButton(.zoomButton)?.isHidden = true
            }

            NSApp.windows.first(where: { $0.contentView != nil })?.makeKeyAndOrderFront(nil)

            // 1440×900 在 13 寸 / 1280×800 这类屏幕上比可视区还高，系统居中后
            // 顶部会顶到菜单栏上面，顶栏和红绿灯都点不到。放不下就收进
            // `visibleFrame`（已扣掉菜单栏与 Dock），放得下就一点不动。
            Self.fitToVisibleFrame(NSApp.windows.first(where: { $0.contentView != nil }))

            // 自检：`DVPLAYER_WINDOW=1080x700` 换成一个指定的窗口尺寸，
            // 用来验证自适应网格在不同宽度下的列数（不写回设置）。
            if let spec = ProcessInfo.processInfo.environment["DVPLAYER_WINDOW"] {
                let size = spec.split(separator: "x").compactMap { Double($0) }
                if size.count == 2,
                   let window = NSApp.windows.first(where: { $0.contentView != nil }) {
                    window.setContentSize(NSSize(width: size[0], height: size[1]))
                    window.center()
                }
            }
        }

        // 自检：`DVPLAYER_WINDOWTEST=1` 依次点一下三个窗口按钮，验证
        // 关闭 / 最小化 / 缩放真的能用（远程时没法手动点）。
        if ProcessInfo.processInfo.environment["DVPLAYER_WINDOWTEST"] == "1" {
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                Self.runWindowTest()
            }
        }

        // 自检：`DVPLAYER_DRAGTEST=1` 播放开始后连续移动窗口，统计掉帧。
        if ProcessInfo.processInfo.environment["DVPLAYER_DRAGTEST"] == "1" {
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: 6_000_000_000)
                Self.runDragTest()
            }
        }

        // 自检：`DVPLAYER_DISC=<iso>` 不经过媒体库，直接开原盘播放窗。
        // `DVPLAYER_DISC_TITLE=N` 选第 N 个标题（不给就弹标题框，远程没法点）；
        // `DVPLAYER_DISC_START=<秒>` 从这一秒起播（验证章节起播）。
        if let iso = ProcessInfo.processInfo.environment["DVPLAYER_DISC"], !iso.isEmpty {
            Task { @MainActor in
                let env = ProcessInfo.processInfo.environment
                let wanted = Int(env["DVPLAYER_DISC_TITLE"] ?? "")
                let discStart = Double(env["DVPLAYER_DISC_START"] ?? "")
                // 自检要进菜单就强制 `--disc-menu`；正常播放由盘的类型决定
                // （HDMV 进菜单，BD-J 直连正片，见 `DiscUI.open`）。
                let menuKeys = env["DVPLAYER_DISC_MENU_KEYS"] ?? ""
                DiscUI.open(path: iso, autoTitle: wanted,
                            start: discStart.map { max(0, $0) },
                            useMenu: !menuKeys.isEmpty)

                // 挂载 + 读 mpls 要一两秒；等播放窗真的出来。
                var waited = 0
                while PlayerLauncher.shared.current == nil && waited < 60 {
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    waited += 1
                }

                // 自检：盘内菜单按几下再回车，验证「菜单 → 正片」这条链路。
                // `DVPLAYER_DISC_MENU_KEYS=down,down,select` 逗号分隔。
                // 必须等 `disc-menu-active=true`（菜单真画出来了）再按：
                // loadfile 之后立刻发的 discnav 会被 libbluray 丢掉。
                if let keys = env["DVPLAYER_DISC_MENU_KEYS"], !keys.isEmpty {
                    var waitedMenu = 0
                    while PlayerLauncher.shared.current?.mpv.discMenuActive != true
                          && waitedMenu < 40 {
                        try? await Task.sleep(nanoseconds: 250_000_000)
                        waitedMenu += 1
                    }
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    for key in keys.split(separator: ",") {
                        PlayerLauncher.shared.current?.mpv.discNav(String(key))
                        try? await Task.sleep(nanoseconds: 1_200_000_000)
                    }
                }

                let wait = Double(env["DVPLAYER_PLAY_SECONDS"] ?? "") ?? 6
                try? await Task.sleep(nanoseconds: UInt64(max(0.5, wait) * 1_000_000_000))
                if let spec = env["DVPLAYER_PLAY_UI"] {
                    Self.runPlayerUI(spec)
                }
                if let path = env["DVPLAYER_PLAY_FRAME"] {
                    PlayerLauncher.shared.current?.mpv.screenshotWindow(to: path)
                }
                Self.logPlayerState()
                if let path = env["DVPLAYER_PLAY_SHOT"] {
                    PlayerLauncher.shared.current?.showChrome()
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    Self.capture(to: path, window: PlayerLauncher.shared.window)
                }
                if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
            }
        }

        // 自检：`DVPLAYER_FIND=<关键词>` 连上后搜一下，打印结果 id。
        // 远程验证播放 / 字幕时用它拿真实 itemId，不用手动翻页面。
        if let query = ProcessInfo.processInfo.environment["DVPLAYER_FIND"], !query.isEmpty {
            Task { @MainActor in
                await Self.waitForCore()
                do {
                    if let core = AppState.shared.core {
                        // `@fav` 扫收藏、`@scan` 扫各媒体库前 100 条（远程找带字幕的样片），
                        // 其它是普通搜索。
                        var items: [MediaItem]
                        if query == "@fav" {
                            items = try await core.favorites(pageSize: 100).items
                        } else if query == "@scan" {
                            items = []
                            for library in try await core.libraries() {
                                let page = try await core.items(library.id, pageSize: 100)
                                NSLog("[FindTest] library=\(library.title) "
                                      + "cat=\(library.category) n=\(page.items.count)")
                                items += page.items
                            }
                        } else {
                            items = try await core.search(query).items
                        }
                        for item in items {
                            let sources = item.sources.map { source in
                                "\(source.sourceName)#\(source.sourceId):\(source.itemId)"
                            }.joined(separator: " | ")
                            NSLog("[FindTest] \(item.id) | \(item.title) | \(item.kind) "
                                  + "| sources=\(item.sources.count) [\(sources)]")
                        }
                        NSLog("[FindTest] total=\(items.count) query=\(query)")

                        // 电影 / 单个视频顺手读一下媒体信息，标出带字幕的样片；
                        // 找到 5 条（或扫过 300 条）就停，别把整个库都请求一遍。
                        var scanned = 0
                        var found = 0
                        for item in items where (item.kind == "movie" || item.kind == "video")
                            && scanned < 300 && found < 5 {
                            scanned += 1
                            guard let info = try? await core.mediaInfo(item.id),
                                  !info.subtitles.isEmpty else { continue }
                            found += 1
                            NSLog("[FindTest] subs=\(info.subtitles.count) "
                                  + "audios=\(info.audios.count) | \(item.title) | \(item.id)")
                        }
                        NSLog("[FindTest] scanned=\(scanned) withSubs=\(found)")
                    }
                } catch {
                    NSLog("[FindTest] failed: \(error.localizedDescription)")
                }

                if ProcessInfo.processInfo.environment["DVPLAYER_EXIT"] == "1" {
                    NSApp.terminate(nil)
                }
            }
        }

        // 自检：`DVPLAYER_DAILY_SUBSCRIBE=<片名>` 等推荐抓完后推一条到 MoviePilot，
        // 打印服务端返回；验证订阅接口、请求体和失败提示。
        if let wanted = ProcessInfo.processInfo.environment["DVPLAYER_DAILY_SUBSCRIBE"],
           !wanted.isEmpty {
            Task { @MainActor in
                let env = ProcessInfo.processInfo.environment
                for _ in 0..<40 {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    if let item = DailyStore.shared.items.first(where: { $0.title.contains(wanted) }) {
                        let message = await DailyStore.shared.subscribe(
                            item, settings: AppState.shared.settings)
                        NSLog("[DailyTest] %@ -> %@", item.title, message)
                        if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
                        return
                    }
                }
                NSLog("[DailyTest] 没找到条目：%@", wanted)
                if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
            }
        }

        // 自检：`DVPLAYER_DAILY_DETAIL=<片名>` 等推荐抓完后直接打开该条目的资料页，
        // `DVPLAYER_SHOT=<png>` 截资料页（预告片区块等抓取完成后才截），
        // `DVPLAYER_TRAILER_PLAY=1` 再走一遍「点预告片」链路：实时解析 mp4 直链
        // 起播，`DVPLAYER_PLAY_SHOT=<png>` 截播放窗。配合 `DVPLAYER_PAGE=daily` 用。
        if let wanted = ProcessInfo.processInfo.environment["DVPLAYER_DAILY_DETAIL"],
           !wanted.isEmpty {
            Task { @MainActor in
                let env = ProcessInfo.processInfo.environment
                var item: DailyItem?
                for _ in 0..<45 {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    if let hit = DailyStore.shared.items.first(where: { $0.title.contains(wanted) }) {
                        item = hit
                        break
                    }
                }
                guard let item else {
                    NSLog("[DailyTest] 资料页自检：没找到条目 %@", wanted)
                    if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
                    return
                }
                AppState.shared.dailyDetailItem = item
                // 等资料 + 预告片抓取回来再截图（豆瓣失败时要等连接超时再走回退）。
                try? await Task.sleep(nanoseconds: 18_000_000_000)
                if let shot = env["DVPLAYER_SHOT"] {
                    Self.capture(to: shot)
                }

                if env["DVPLAYER_TRAILER_PLAY"] == "1" {
                    let info = DailyAPI.baseInfo(item)
                    guard let loaded = await TrailerLoader.load(state: AppState.shared,
                                                                item: item, info: info),
                          let trailer = loaded.trailers.first else {
                        NSLog("[DailyTest] 预告片自检：没有可播的预告片 %@", wanted)
                        if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
                        return
                    }
                    let error = await TrailerLoader.resolveAndPlay(
                        state: AppState.shared, trailerId: trailer.trailerId,
                        title: "\(info.title) 预告片")
                    NSLog("[DailyTest] 预告片自检 trailer=%@ 起播=%@",
                          trailer.trailerId, error ?? "ok")
                    let wait = Double(env["DVPLAYER_PLAY_SECONDS"] ?? "") ?? 8
                    // 轮询播放轨迹：位置在不在走、有没有被暂停 / EOF，一次看清。
                    for tick in 0..<Int(wait) {
                        try? await Task.sleep(nanoseconds: 1_000_000_000)
                        let session = PlayerLauncher.shared.current
                        NSLog("[DailyTest] tick=\(tick) pos=\(String(format: "%.1f", session?.position ?? -1)) "
                            + "paused=\(session?.paused == true) eof=\(session?.eof == true)")
                        if session == nil { break }
                    }
                    try? await Task.sleep(nanoseconds: UInt64(wait * 1_000_000_000))
                    // 窗口截图可能不含视频图层：要真实解码帧就用 mpv 自己的截帧。
                    if let frame = env["DVPLAYER_PLAY_FRAME"] {
                        PlayerLauncher.shared.current?.mpv.screenshotWindow(to: frame)
                    }
                    if let shot = env["DVPLAYER_PLAY_SHOT"] {
                        PlayerLauncher.shared.current?.showChrome()
                        try? await Task.sleep(nanoseconds: 500_000_000)
                        Self.capture(to: shot, window: PlayerLauncher.shared.window)
                    }
                    // 变参 NSLog 传 Double 在 arm64 上会错位崩，用字符串拼接。
                    let pos = PlayerLauncher.shared.current?.position ?? -1
                    let paused = PlayerLauncher.shared.current?.paused == true
                    NSLog("[DailyTest] 播放状态 pos=\(String(format: "%.1f", pos)) paused=\(paused)")
                }

                if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
            }
        }

        // 自检：`DVPLAYER_LOCAL=<文件>` 直接播一个本地文件（DV 色彩验证用）。
        if let path = ProcessInfo.processInfo.environment["DVPLAYER_LOCAL"], !path.isEmpty {
            Task { @MainActor in
                let env = ProcessInfo.processInfo.environment
                let start = Double(env["DVPLAYER_LOCAL_START"] ?? "")
                PlayerLauncher.shared.playLocalFile(path, startSeconds: start)
                let wait = Double(env["DVPLAYER_PLAY_SECONDS"] ?? "") ?? 6
                // UI 自检（暂停 / 全屏 / 切轨 / 面板）要等起播稳定再拨。
                try? await Task.sleep(nanoseconds: 3_000_000_000)
                if let spec = env["DVPLAYER_PLAY_UI"] {
                    Self.runPlayerUI(spec)
                }
                try? await Task.sleep(nanoseconds: UInt64(max(0.5, wait) * 1_000_000_000))
                if let shot = env["DVPLAYER_PLAY_FRAME"] {
                    PlayerLauncher.shared.current?.mpv.screenshotWindow(to: shot)
                }
                Self.logPlayerState()
                if let shot = env["DVPLAYER_PLAY_SHOT"] {
                    PlayerLauncher.shared.current?.showChrome()
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    Self.capture(to: shot, window: PlayerLauncher.shared.window)
                }
                if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
            }
        }

        // 自检：`DVPLAYER_PLAY=<itemId>` 等核心连上后直接开播放窗。
        // 远程验证用：`DVPLAYER_PLAY_SHOT=<png>` 截播放窗，`DVPLAYER_PLAY_UI=` 拨浮层 / 切轨，
        // `DVPLAYER_PLAY_SECONDS=` 后打印位置，`DVPLAYER_EXIT=1` 收工退出。
        if let itemId = ProcessInfo.processInfo.environment["DVPLAYER_PLAY"], !itemId.isEmpty {
            Task { @MainActor in
                await Self.waitForCore()
                let env = ProcessInfo.processInfo.environment

                // `DVPLAYER_PLAY_RECORD=1`：模拟「继续观看」入口——从观看记录续播，
                // 选集由 `PlaylistLoader` 顺着记录自己找回来。
                if env["DVPLAYER_PLAY_RECORD"] == "1" {
                    // 记录是连上以后才拉的，比 core 晚到几秒。
                    for _ in 0..<240 {
                        if !AppState.shared.records.isEmpty { break }
                        try? await Task.sleep(nanoseconds: 250_000_000)
                    }

                    if let record = AppState.shared.records.first {
                        PlayerLauncher.shared.play(record: record)
                        NSLog("[PlayTest] record \(record.itemId) parent=\(record.parentId ?? "-")")
                    } else {
                        NSLog("[PlayTest] 没有观看记录")
                    }

                    // `DVPLAYER_PLAY_OPENING_SHOT=<png>`：窗口刚弹出、视频还没出画时截一张，
                    // 确认打开阶段是不透明黑底，而不是透出桌面。
                    if let path = env["DVPLAYER_PLAY_OPENING_SHOT"] {
                        try? await Task.sleep(nanoseconds: 200_000_000)
                        Self.capture(to: path, window: PlayerLauncher.shared.window)
                    }

                    let wait = Double(env["DVPLAYER_PLAY_RECORD_WAIT"] ?? "") ?? 3
                    try? await Task.sleep(nanoseconds: UInt64(max(0.5, wait) * 1_000_000_000))
                    if let spec = env["DVPLAYER_PLAY_UI"] {
                        // 等动作（含 wait）真落地再截图 / 取状态：换集起播要几秒，
                        // 不 await 的话截图会抢在换集前面。
                        await Self.runPlayerUI(spec).value
                    }
                    if let path = env["DVPLAYER_PLAY_FRAME"] {
                        PlayerLauncher.shared.current?.mpv.screenshotWindow(to: path)
                    }
                    Self.logPlayerState()
                    if let path = env["DVPLAYER_PLAY_SHOT"] {
                        PlayerLauncher.shared.current?.showChrome()
                        try? await Task.sleep(nanoseconds: 500_000_000)
                        Self.capture(to: path, window: PlayerLauncher.shared.window)
                    }
                    if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
                    return
                }

                // `DVPLAYER_PLAY_CONTAINER=<剧集 id>`：模拟详情页入口，先把这一季的集列出来，
                // 再带 playlist 打开（验证选集面板 / 自动接下一集）。
                var playlist: [PlayerEpisode] = []
                var seriesTitle: String?
                if let containerId = env["DVPLAYER_PLAY_CONTAINER"],
                   let core = AppState.shared.core {
                    if let detail = try? await core.detail(containerId) {
                        seriesTitle = MediaText.clean(detail.title)
                    }
                    if let page = try? await core.children(containerId, page: 1, pageSize: 100) {
                        playlist = PlayerEpisode.list(from: page.items, season: nil)
                    }
                    NSLog("[PlayTest] playlist=\(playlist.count) title=\(seriesTitle ?? "-") "
                          + "first=\(playlist.first?.id ?? "-") last=\(playlist.last?.id ?? "-")")
                }

                PlayerLauncher.shared.play(itemId: itemId,
                                          startSeconds: nil,
                                          playlist: playlist,
                                          seriesTitle: seriesTitle,
                                          hintTitle: seriesTitle)
                NSLog("[PlayTest] open \(itemId)")

                // `DVPLAYER_PLAY_RETRY=1`：等错误面板出来，点一次「重试」再记状态。
                if env["DVPLAYER_PLAY_RETRY"] == "1" {
                    try? await Task.sleep(nanoseconds: 2_000_000_000)
                    PlayerLauncher.shared.current?.retry()
                    NSLog("[PlayTest] retry sent")
                    try? await Task.sleep(nanoseconds: 2_000_000_000)
                    Self.logPlayerState()
                }

                if let path = env["DVPLAYER_PLAY_OPENING_SHOT"] {
                    try? await Task.sleep(nanoseconds: 200_000_000)
                    Self.capture(to: path, window: PlayerLauncher.shared.window)
                }


                if let text = env["DVPLAYER_PLAY_SEEK"], let seconds = Double(text) {
                    try? await Task.sleep(nanoseconds: 2_500_000_000)
                    PlayerLauncher.shared.current?.seek(to: seconds)
                    NSLog("[PlayTest] seek \(seconds)")
                }

                if let path = env["DVPLAYER_PLAY_FRAME"] {
                    try? await Task.sleep(nanoseconds: 4_000_000_000)
                    PlayerLauncher.shared.current?.mpv.screenshotWindow(to: path)
                    NSLog("[PlayTest] frame \(path)")
                }

                if let spec = env["DVPLAYER_PLAY_UI"] {
                    try? await Task.sleep(nanoseconds: 4_000_000_000)
                    Self.runPlayerUI(spec)
                }

                if let text = env["DVPLAYER_PLAY_SECONDS"], let seconds = Double(text) {
                    try? await Task.sleep(nanoseconds: UInt64(max(0.1, seconds) * 1_000_000_000))
                    Self.logPlayerState()
                }

                if let path = env["DVPLAYER_PLAY_SHOT"] {
                    let delay = Double(env["DVPLAYER_PLAY_SHOT_DELAY"] ?? "") ?? 6
                    try? await Task.sleep(nanoseconds: UInt64(max(0.2, delay) * 1_000_000_000))
                    PlayerLauncher.shared.current?.showChrome()
                    // 等 SwiftUI 把浮层真正画进图层，再截。
                    try? await Task.sleep(nanoseconds: 500_000_000)
                    NSLog("[PlayTest] player window=\(PlayerLauncher.shared.window.map { "\($0.frame.width)x\($0.frame.height)" } ?? "-")")
                    Self.capture(to: path, window: PlayerLauncher.shared.window)
                    if env["DVPLAYER_EXIT"] == "1" { NSApp.terminate(nil) }
                    return
                }

                if env["DVPLAYER_EXIT"] == "1" {
                    Self.logPlayerState()
                    NSApp.terminate(nil)
                }
            }
        }

        // 自检：`DVPLAYER_CLICKTEST="x,y"`（左上角原点）在窗口上合成一次点击，
        // 看 firstResponder 有没有变成输入框——排查「搜索框点不进去」用。
        // 配了 `DVPLAYER_SCROLL=end` 时改成「滚到底再点」（坐标按滚动后的位置给），
        // 用来验证详情页底部的媒体信息卡能不能点。
        if let spec = ProcessInfo.processInfo.environment["DVPLAYER_CLICKTEST"],
           ProcessInfo.processInfo.environment["DVPLAYER_SCROLL"] != "end" {
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: 6_000_000_000)
                Self.runClickTest(spec)
            }
        }

        // 截图巡检：`DVPLAYER_SHOT=/路径/xx.png` 打开后截一张壳自己（不需要屏幕录制权限），
        // 配上 `DVPLAYER_EXIT=1` 截完就退，方便脚本跑。
        let env = ProcessInfo.processInfo.environment
        guard let shot = env["DVPLAYER_SHOT"] else { return }

        let delay = Double(env["DVPLAYER_SHOT_DELAY"] ?? "") ?? 2.8

        Task { @MainActor in
            // 截图时先把自己拉到前台：窗口不在前台时系统会把红绿灯画成灰点，
            // 截出来看不出颜色。
            NSApp.activate(ignoringOtherApps: true)
            NSApp.windows.first(where: { $0.contentView != nil })?.makeKeyAndOrderFront(nil)

            try? await Task.sleep(nanoseconds: UInt64(max(0.2, delay) * 1_000_000_000))

            // `DVPLAYER_SCROLL_Y=<像素>`：把长页面往下滚一段（选集行在页面中部）。
            if let dy = Double(env["DVPLAYER_SCROLL_Y"] ?? ""), dy != 0 {
                Self.scrollBy(CGFloat(dy))
                try? await Task.sleep(nanoseconds: 700_000_000)
            }

            // `DVPLAYER_SCROLL=end`：截长页面底部（详情页的媒体信息在那里）。
            if env["DVPLAYER_SCROLL"] == "end" {
                Self.scrollToEnd()
                try? await Task.sleep(nanoseconds: 900_000_000)

                if let spec = env["DVPLAYER_CLICKTEST"] {
                    Self.runClickTest(spec)
                    try? await Task.sleep(nanoseconds: 700_000_000)
                }
            }

            // `DVPLAYER_HOVER="x,y;x2,y2"`：只移鼠标、不点击。用来验证
            // 「鼠标从左往右 / 从中间往左移动时，横幅箭头会不会刚出现就消失」。
            // 多个点用分号分隔，依次移动，中间留出 SwiftUI 更新 hover 的时间。
            if let spec = env["DVPLAYER_HOVER"] {
                for part in spec.split(separator: ";") {
                    await Self.hover(in: String(part))
                    try? await Task.sleep(nanoseconds: 600_000_000)
                }
                try? await Task.sleep(nanoseconds: 800_000_000)
            }

            // `DVPLAYER_TAP="x,y"`：滚动之后在窗口里合成一次点击（左上角原点），
            // 用来验证「点画面进详情 / 点底部条续播」这种命中区拆分。
            // 多个坐标用分号隔开（`x,y;x2,y2`）：依次点击，中间留出页面切换时间，
            // 可以走完「进详情 → 返回」这种两步路径再截图。
            if let spec = env["DVPLAYER_TAP"] {
                for part in spec.split(separator: ";") {
                    // 段也可以是 `scroll:<像素>`：很长的表单（编辑服务器）里
                    // 保存按钮在窗口外，得先滚进视野才点得到。
                    if part.hasPrefix("scroll:"),
                       let dy = Double(part.dropFirst("scroll:".count)) {
                        Self.scrollBy(CGFloat(dy))
                        try? await Task.sleep(nanoseconds: 500_000_000)
                        continue
                    }
                    await Self.tap(in: String(part))
                    let wait = Double(env["DVPLAYER_TAP_WAIT"] ?? "") ?? 1.8
                    try? await Task.sleep(nanoseconds: UInt64(max(0.05, wait) * 1_000_000_000))
                }
            }

            // `DVPLAYER_SCROLL_AFTER=<像素>|end`：点开详情之后再滚，截详情下半截。
            // `DVPLAYER_SCROLL_Y` / `DVPLAYER_SCROLL` 在点击之前执行，拿到的是下面那层页面。
            if let after = env["DVPLAYER_SCROLL_AFTER"], !after.isEmpty {
                if after == "end" {
                    Self.scrollToEnd(frontmost: true)
                } else if let dy = Double(after), dy != 0 {
                    Self.scrollBy(CGFloat(dy), frontmost: true)
                }
                try? await Task.sleep(nanoseconds: 900_000_000)
            }

            // `DVPLAYER_PROBE_SEARCH=1`：打印搜索框的几何，验证光标与占位文字是否
            // 对齐。截图会撞上光标闪烁的隐藏相，直接量数字更可靠。
            if env["DVPLAYER_PROBE_SEARCH"] == "1" {
                Self.probeSearchField()
                if env["DVPLAYER_TYPE_SEARCH"] != nil || env["DVPLAYER_COMPOSE_SEARCH"] != nil {
                    // 让投递的按键被事件循环处理，再截。
                    try? await Task.sleep(nanoseconds: 1_500_000_000)
                    NSApp.activate(ignoringOtherApps: true)
                    NSApp.windows.first(where: { $0.contentView != nil })?
                        .makeKeyAndOrderFront(nil)
                    try? await Task.sleep(nanoseconds: 300_000_000)
                }
            }

            // `DVPLAYER_CLICK_CLEAR=1`：点搜索框的清除按钮，验证它没被
            // 编辑区盖住（编辑区宽度算错时会吃掉这个点击）。
            if env["DVPLAYER_CLICK_CLEAR"] == "1" {
                Self.clickCancelButton()
                try? await Task.sleep(nanoseconds: 1_500_000_000)
            }

            // `DVPLAYER_SHOT_WAIT=<秒>`：滚动 / 点击之后再多等一会儿再截。
            // 远程源的分页请求比 900ms 慢时，用它截「续页已经回来」的样子。
            if let extra = Double(env["DVPLAYER_SHOT_WAIT"] ?? ""), extra > 0 {
                try? await Task.sleep(nanoseconds: UInt64(extra * 1_000_000_000))
            }

            if env["DVPLAYER_SHOT_PLAYER"] == "1",
               let player = PlayerLauncher.shared.window {
                Self.capture(to: shot, window: player)
            } else {
                Self.capture(to: shot)
            }

            // 截图巡检：`DVPLAYER_SHOT_POPOVER=1` 在真实点击打开浮层后，
            // 单独把 popover 窗口截下来（诊断尺寸 / 内容是否被裁）。
            // `DVPLAYER_SHOT_POPOVER_DELAY=<秒>` 控制点击后等多久再截。
            if env["DVPLAYER_SHOT_POPOVER"] == "1" {
                let delay = Double(env["DVPLAYER_SHOT_POPOVER_DELAY"] ?? "") ?? 0.8
                try? await Task.sleep(nanoseconds: UInt64(max(0.1, delay) * 1_000_000_000))
                let windows = NSApp.windows.filter { $0.isVisible && $0.contentView != nil }
                for window in windows {
                    NSLog("[Shot] window \"%@\" %.0fx%.0f", window.title,
                          window.frame.width, window.frame.height)
                }
                let main = windows.max {
                    $0.frame.width * $0.frame.height < $1.frame.width * $1.frame.height
                }
                if let popover = windows.filter({ $0 !== main }).min(by: {
                    $0.frame.width * $0.frame.height < $1.frame.width * $1.frame.height
                }) {
                    let ext = (shot as NSString).pathExtension
                    let base = (shot as NSString).deletingPathExtension
                    let suffix = ext.isEmpty ? "-popover" : "-popover.\(ext)"
                    Self.capture(to: base + suffix, window: popover)
                }
            }

            // 截图巡检：`DVPLAYER_SHOT_LINES=1` 截完主窗口后打开线路选择器，
            // 再把 popover 窗口单独截一张（浮层不在主窗口图层里）。
            if env["DVPLAYER_SHOT_LINES"] == "1" {
                NotificationCenter.default.post(name: .dvOpenLinePicker, object: nil)
                try? await Task.sleep(nanoseconds: 5_500_000_000)
                let main = NSApp.windows
                    .filter { $0.isVisible && $0.contentView != nil }
                    .max { $0.frame.width * $0.frame.height < $1.frame.width * $1.frame.height }
                if let popover = NSApp.windows.first(where: {
                    $0 !== main && $0.isVisible && $0.contentView != nil
                }) {
                    let ext = (shot as NSString).pathExtension
                    let base = (shot as NSString).deletingPathExtension
                    let suffix = ext.isEmpty ? "-lines" : "-lines.\(ext)"
                    Self.capture(to: base + suffix, window: popover)
                }
            }

            // 截图巡检：`DVPLAYER_SHOT_SHEET=1` 再截一张附着的 sheet
            // （选源框、确认框这类浮层不在主窗口的图层里）。
            if env["DVPLAYER_SHOT_SHEET"] == "1",
               let sheet = NSApp.windows.first(where: { $0.sheetParent != nil }) {
                let ext = (shot as NSString).pathExtension
                let base = (shot as NSString).deletingPathExtension
                let suffix = ext.isEmpty ? "-sheet" : "-sheet.\(ext)"
                Self.capture(to: base + suffix, window: sheet)

                // 留着 sheet 的话 NSApp.terminate 会被挡住，截完就收起来。
                sheet.sheetParent?.endSheet(sheet)
                try? await Task.sleep(nanoseconds: 300_000_000)
            }

            if env["DVPLAYER_EXIT"] == "1" {
                NSApp.terminate(nil)
            }
        }
    }

    /// 把主窗口收进屏幕可视区。
    ///
    /// SwiftUI 的 `defaultSize(1440×900)` 不会看屏幕大小：13 寸笔记本的可视高度
    /// 只有 800 出头，窗口按设计尺寸居中后顶部会跑到菜单栏上面，顶栏和红绿灯
    /// 都点不到。放不下就收进 `visibleFrame`（已扣掉菜单栏与 Dock），
    /// 放得下就一点不动，别改大屏上的观感。
    private static func fitToVisibleFrame(_ window: NSWindow?) {
        guard let window, let screen = window.screen ?? NSScreen.main else { return }
        let visible = screen.visibleFrame
        var frame = window.frame
        guard frame.width > visible.width || frame.height > visible.height else { return }

        let before = frame.size
        frame.size.width = min(frame.width, visible.width)
        frame.size.height = min(frame.height, visible.height)
        frame.origin.x = visible.midX - frame.width / 2
        frame.origin.y = visible.midY - frame.height / 2
        window.setFrame(frame, display: true)
        NSLog("[Window] fit %.0fx%.0f -> %.0fx%.0f visible=%.0fx%.0f",
              before.width, before.height, frame.width, frame.height,
              visible.width, visible.height)
    }

    /// 等核心连上（媒体源的手动连接 / 自动连接都在 `AppState.start()` 里）。
    @MainActor
    static func waitForCore() async {
        for _ in 0..<120 {
            // `core` 现在连第一个源连上就有（首页可以提前出），自检要等整轮结束，
            // 否则按 itemId 取播放源时可能撞上还没连完的那个源。
            if AppState.shared.core != nil, !AppState.shared.connecting { return }
            try? await Task.sleep(nanoseconds: 250_000_000)
        }
        NSLog("[PlayTest] core 一直没连上")
    }

    /// 播放页自检：`episodes` / `info` / `audio:N` / `subtitle:N`（-1 关闭）/ `pause` / `close`。
    ///
    /// 支持 `wait:N`（秒，可带小数）在两条动作之间停顿。以前没实现 `wait`，
    /// 它被 switch 的 default 静默吞掉，导致 `pause,wait:3,pause` 会在同一毫秒
    /// 连按两次、等于没暂停——验证播放状态时踩过这个坑。
    /// 返回串行跑完所有动作的 Task：调用方要「动作落地后再截图 / 取状态」时
    /// `await` 它（续播换集自检就靠这个等换集起播）；不关心的调用方忽略返回值。
    @discardableResult
    @MainActor
    static func runPlayerUI(_ spec: String) -> Task<Void, Never> {
        guard let session = PlayerLauncher.shared.current else {
            NSLog("[PlayTest] 没有播放窗")
            return Task {}
        }

        // 和 Windows 的 `--play-features` 一样，支持逗号分隔的多条。
        // 有 wait 时整体放后台串行跑，不阻塞调用方（截图 / 退出那些后续步骤）。
        let items = spec.split(separator: ",").map(String.init)
        return Task { @MainActor in
            for item in items {
                let parts = item.split(separator: ":", maxSplits: 1).map(String.init)
                if parts[0] == "wait" {
                    let seconds = Double(parts.count > 1 ? parts[1] : "") ?? 0
                    if seconds > 0 {
                        try? await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                    }
                    continue
                }
                // 画中画行为自检要串一整条异步序列（等起播 / 合成鼠标 / 写状态），
                // 不走 applyPlayerUI 的同步分支。
                if parts[0] == "pipcheck" {
                    await Self.runPipCheck(session: session)
                    continue
                }
                applyPlayerUI(item, session: session)
            }
        }
    }

    @MainActor
    private static func applyPlayerUI(_ spec: String, session: PlayerSession) {
        let parts = spec.split(separator: ":", maxSplits: 1).map(String.init)
        switch parts[0] {
            case "episodes":
                session.togglePanel(.episodes)
            case "next":
                session.nextEpisode()
                NSLog("[PlayTest] next item=\(session.itemId)")
            case "prev":
                session.previousEpisode()
                NSLog("[PlayTest] prev item=\(session.itemId)")
            case "info":
                session.togglePanel(.info)
            case "pause":
                session.togglePause()
            case "seek":
                if let value = Double(parts.count > 1 ? parts[1] : "") {
                    session.seek(to: value)
                    NSLog("[PlayTest] seek=\(value)")
                }
            case "chapter":
                // 章节跳转自检（DVPLAYER_PLAY_UI=chapter:N）：验 set_property chapter 通道。
                if let index = Int(parts.count > 1 ? parts[1] : "") {
                    session.seekToChapter(index)
                    NSLog("[PlayTest] chapter=\(index) of \(session.chapters.count)")
                }
            case "chapters":
                // 章节面板自检（DVPLAYER_PLAY_UI=chapters）：开合章节列表面板，
                // 截图 / 巡检用。无章节时面板内容区走「没有章节」降级。
                session.togglePanel(.chapters)
                NSLog("[PlayTest] chapters panel toggled n=\(session.chapters.count)")
            case "speed":
                if let value = Double(parts.count > 1 ? parts[1] : ""), value > 0 {
                    session.setSpeed(value)
                }
                NSLog("[PlayTest] speed=\(session.speed)")
            case "mute":
                session.toggleMute()
                NSLog("[PlayTest] mute=\(session.muted)")
            case "volume":
                let percent = Double(parts.count > 1 ? parts[1] : "") ?? 60
                session.setVolume(percent)
                NSLog("[PlayTest] volume=\(session.volume) muted=\(session.muted)")
            case "close":
                session.requestClose()
            case "fullscreen":
                session.toggleFullscreen()
            case "pip":
                // 画中画自检（DVPLAYER_PLAY_UI=pip）：开 / 关悬浮窗。
                session.togglePip()
                NSLog("[PlayTest] pip toggled open=\(session.isPipOpen)")
            case "ontop":
                session.toggleAlwaysOnTop()
                NSLog("[PlayTest] alwaysOnTop=\(session.isAlwaysOnTop)")
            case "hdrpeak":
                let nits = Int(parts.count > 1 ? parts[1] : "") ?? 0
                session.setHdrPeakNits(nits)
                NSLog("[PlayTest] hdrPeak=\(session.hdrPeakNits) label=\(session.hdrPeakLabel)")
            case "audio":
                let index = Int(parts.count > 1 ? parts[1] : "") ?? 0
                if session.audioTracks.indices.contains(index) {
                    session.selectAudio(session.audioTracks[index].id)
                }
                NSLog("[PlayTest] audio=\(index) -> \(session.selectedAudioId) of \(session.audioTracks.count)")
            case "subtitle":
                let index = Int(parts.count > 1 ? parts[1] : "") ?? 0
                if index < 0 {
                    session.selectSubtitle(0)
                } else if session.subtitleTracks.indices.contains(index) {
                    session.selectSubtitle(session.subtitleTracks[index].id)
                }
                NSLog("[PlayTest] subtitle=\(index) -> \(session.selectedSubtitleId) of \(session.subtitleTracks.count)")
            case "secondary":
                // 辅字幕（双语）：-1 = 关，N = 第 N 条轨道。
                let index = Int(parts.count > 1 ? parts[1] : "") ?? 0
                if index < 0 {
                    session.selectSecondarySubtitle(0)
                } else if session.subtitleTracks.indices.contains(index) {
                    session.selectSecondarySubtitle(session.subtitleTracks[index].id)
                }
                NSLog("[PlayTest] secondary=\(index) -> \(session.selectedSecondarySubtitleId) "
                      + "primary=\(session.selectedSubtitleId) of \(session.subtitleTracks.count)")
            case "audioout":
                NSLog("[PlayTest] audio devices=\(session.audioDevices.count) "
                      + "current=\(session.audioDevice.isEmpty ? "-" : session.audioDevice) "
                      + "passthrough=\(session.audioPassthrough) hdr=\(session.hdrPassthrough)")
                for device in session.audioDevices {
                    NSLog("[PlayTest] audio device \(device.name) | \(device.description)")
                }
            case "audiodevice":
                let index = Int(parts.count > 1 ? parts[1] : "") ?? 0
                if session.audioDevices.indices.contains(index) {
                    session.setAudioDevice(session.audioDevices[index].name)
                }
                NSLog("[PlayTest] audio device -> \(session.audioDevice) of \(session.audioDevices.count)")
            case "audiotoggle":
                session.toggleAudioPassthrough()
                session.toggleHdrPassthrough()
                NSLog("[PlayTest] audio toggle passthrough=\(session.audioPassthrough) "
                      + "hdr=\(session.hdrPassthrough) label=\(session.audioOutputLabel)")
            case "aspect":
                if let mode = PlayerAspect(rawValue: parts.count > 1 ? parts[1] : "fit") {
                    session.setAspect(mode)
                }
                NSLog("[PlayTest] aspect=\(session.aspect.rawValue)")
            case "sleep":
                if let minutes = Double(parts.count > 1 ? parts[1] : ""), minutes > 0 {
                    session.setSleep(minutes: minutes)
                } else {
                    session.cancelSleep()
                }
                NSLog("[PlayTest] sleep=\(session.sleepLabel ?? "-")")
            case "sleepepisode":
                session.setSleepEndOfEpisode()
                NSLog("[PlayTest] sleep=\(session.sleepLabel ?? "-")")
            case "nosleep":
                session.cancelSleep()
                NSLog("[PlayTest] sleep=\(session.sleepLabel ?? "-")")
            case "mark":
                switch parts.count > 1 ? parts[1] : "" {
                    case "intro": session.markIntroEnd()
                    case "outro": session.markOutroStart()
                    case "clear": session.clearMarkers()
                    default: break
                }
                NSLog("[PlayTest] markers intro=\(session.markers.introEnd.map { Int($0) } ?? -1) "
                      + "outro=\(session.markers.outroStart.map { Int($0) } ?? -1)")
            case "skipoutro":
                session.skipOutro()
                NSLog("[PlayTest] skipoutro pos=\(Int(session.position))")
            case "danmaku":
                let on = (parts.count > 1 ? parts[1] : "on") != "off"
                session.setDanmaku(enabled: on)
                NSLog("[PlayTest] danmaku=\(session.danmakuEnabled) status=\(session.danmakuStatus ?? "-")")
            case "danmakuarea":
                // 截图巡检：打开 / 收起弹幕面板（搜索与关键词输入框在里面）。
                session.togglePanel(.danmakuArea)
                NSLog("[PlayTest] danmaku panel=\(session.panel)")
            case "danmakufile":
                // 自检 / 调试：直接加载一份本地弹幕文件（不联网），走覆盖层渲染。
                let path = parts.count > 1 ? parts[1] : ""
                if !session.danmakuSettings.enabled {
                    var dm = session.danmakuSettings
                    dm.enabled = true
                    session.updateDanmakuSettings(dm)
                }
                if let data = FileManager.default.contents(atPath: path) {
                    session.importDanmaku(fileName: (path as NSString).lastPathComponent,
                                          data: data)
                    NSLog("[PlayTest] danmakufile=\(path)")
                } else {
                    NSLog("[PlayTest] danmakufile 读不到：\(path)")
                }
            case "danmakushots":
                // 自检 / 调试：进程内连续截播放窗（目录:张数:间隔毫秒），验证弹幕
                // 移动连续性。无头环境里外部 screencapture 没有屏幕录制权限，
                // 进程内渲染不依赖它；每张的单调时间戳写 timestamps.txt。
                let fields = (parts.count > 1 ? parts[1] : "").split(separator: ":")
                    .map(String.init)
                let dir = fields.first ?? ""
                let count = Int(fields.count > 1 ? fields[1] : "") ?? 0
                let intervalMs = Double(fields.count > 2 ? fields[2] : "") ?? 150
                guard !dir.isEmpty, count > 0 else {
                    NSLog("[PlayTest] danmakushots 参数不对")
                    break
                }
                Task { @MainActor in
                    try? FileManager.default.createDirectory(atPath: dir,
                                                             withIntermediateDirectories: true)
                    var stamps = ""
                    for i in 0..<count {
                        stamps += String(format: "%.3f %d\n",
                                         ProcessInfo.processInfo.systemUptime, i)
                        Self.capture(to: String(format: "%@/shot_%03d.png", dir, i),
                                     window: PlayerLauncher.shared.window)
                        try? await Task.sleep(nanoseconds: UInt64(intervalMs * 1_000_000))
                    }
                    try? stamps.write(toFile: dir + "/timestamps.txt",
                                      atomically: true, encoding: .utf8)
                    NSLog("[PlayTest] danmakushots done \(count) -> \(dir)")
                }
            case "subsearch":
                session.openSubtitleSearch()
                NSLog("[PlayTest] subsearch panel=\(session.panel)")
            case "subload":
                let index = Int(parts.count > 1 ? parts[1] : "") ?? 0
                if session.subtitleResults.indices.contains(index) {
                    session.applySubtitle(session.subtitleResults[index])
                }
                NSLog("[PlayTest] subload=\(index) of \(session.subtitleResults.count)")
            case "subauto":
                // 自检：搜索 → 等结果 → 下载并挂上第一条。
                session.openSubtitleSearch()
                Task { @MainActor in
                    try? await Task.sleep(nanoseconds: 3_000_000_000)
                    if let first = session.subtitleResults.first {
                        session.applySubtitle(first)
                    }
                    NSLog("[PlayTest] subauto results=\(session.subtitleResults.count)")
                }
            case "substyle":
                // substyle:scale:position:ratio:secondaryPosition
                // 辅字幕字号是相对主字幕的比例；位置 100 = 默认。
                let nums = (parts.count > 1 ? parts[1] : "")
                    .split(separator: ":")
                    .compactMap { Double($0) }
                if nums.count >= 4 {
                    session.setSubtitleScale(nums[0])
                    session.setSubtitlePosition(nums[1])
                    session.setSecondarySubtitleRatio(nums[2])
                    session.setSecondarySubtitlePosition(nums[3])
                }
                NSLog("[PlayTest] substyle \(session.subtitleScale),\(session.subtitlePosition),"
                      + "\(session.secondarySubtitleRatio),\(session.secondarySubtitlePosition)")
            case "subpanel":
                session.togglePanel(.subtitleStyle)
                NSLog("[PlayTest] subpanel=\(session.panel)")
            case "dmpanel":
                session.togglePanel(.danmakuArea)
                NSLog("[PlayTest] dmpanel=\(session.panel)")
            case "danmakucheck":
                let failures = Self.runDanmakuSelfTest()
                NSLog("[PlayTest] danmakucheck %@", "failures=\(failures.count)"
                      + (failures.isEmpty ? "" : " : \(failures.joined(separator: ", "))"))
            case "subfile":
                // 自检：直接挂一份本地字幕（不联网），用来验证字号 / 位置。
                let path = parts.count > 1 ? parts[1] : ""
                session.mpv.addPrimarySubtitle(path)
                NSLog("[PlayTest] subfile=\(path)")
            case "episode":
                // 自检：等价于点选集面板第 N 行（换集 + 起播），验证
                // 「继续观看」带进来的选集真的能换集。`episode:2` 从 0 数。
                if parts.count > 1, let index = Int(parts[1]),
                   session.playlist.indices.contains(index) {
                    session.playEpisode(session.playlist[index])
                    NSLog("[PlayTest] episode pick index=\(index) " +
                          "id=\(session.playlist[index].id)")
                } else {
                    NSLog("[PlayTest] episode 下标越界：\(spec)")
                }
            case "surfaceprobe":
                // 画面手势自检探针：参数是截图目录（可省）。整体异步跑完，
                // 同批后面的 spec 项不等它。
                Task { @MainActor in
                    await Self.runSurfaceTapProbe(session: session,
                                                  shotDir: parts.count > 1 ? parts[1] : nil)
                }
            default:
                // 以前这里是静默 break：写错的动作名（比如没实现的 wait）
                // 会被当成执行成功，排查时白费时间。现在明确报出来。
                NSLog("[PlayTest] 未知动作，已忽略：\(spec)")
        }

        NSLog("[PlayTest] ui=\(spec) panel=\(session.panel) chrome=\(session.chromeVisible)")
    }

    /// 自检：画面手势的进程内模拟探针（单击显隐 / 双击播放暂停）。
    /// 经 `DVPLAYER_PLAY_UI=surfaceprobe:<目录>` 跑，常配 `DVPLAYER_LOCAL=<样片>`：
    /// 不走真实鼠标事件，直接调真实点击手势的同一条判定入口
    /// `handleSurfaceTap`，验手势判别本身（单击不误触暂停、慢双击不被抢先、
    /// 藏起后鼠标移动不唤出）；真实事件链路留手动回归。状态逐条 NSLog；
    /// 给了目录还会写 `probe-shown.png` / `probe-hidden.png`——与
    /// `DVPLAYER_PLAY_SHOT` 同一套进程内渲染，视频区域是黑的、只见浮层。
    @MainActor
    static func runSurfaceTapProbe(session: PlayerSession, shotDir: String?) async {
        // 等出画：黑底阶段单击不碰控件，探针要等正片开始再跑。
        var waited = 0
        while (session.loading || session.error != nil), waited < 40 {
            try? await Task.sleep(nanoseconds: 250_000_000)
            waited += 1
        }
        guard !session.loading, session.error == nil else {
            NSLog("[TapProbe] 没出画，探针中止 loading=\(session.loading) "
                  + "error=\(session.error ?? "-")")
            return
        }
        guard let size = PlayerLauncher.shared.window?.contentView?.bounds.size,
              size.width > 0, size.height > 0 else {
            NSLog("[TapProbe] 没有播放窗，探针中止")
            return
        }
        if let dir = shotDir {
            try? FileManager.default.createDirectory(atPath: dir,
                                                     withIntermediateDirectories: true)
        }

        let center = CGPoint(x: size.width / 2, y: size.height / 2)
        // 与 PlayerView 手势同口径：出画后双击 = 播放 / 暂停。
        let doubleAction: () -> Void = { session.togglePause() }
        let hideDelay = UInt64((PlayerSession.surfaceChromeHideDelay + 0.4) * 1_000_000_000)

        // 1) 单击：等双击窗口过期后控件应隐藏，且这一单击不切暂停。
        session.showChrome()
        try? await Task.sleep(nanoseconds: 300_000_000)
        let paused0 = session.paused
        session.resetSurfaceTapHistory()
        session.handleSurfaceTap(at: center, onDouble: doubleAction)
        NSLog("[TapProbe] click-single scheduled chrome=\(session.chromeVisible)")
        try? await Task.sleep(nanoseconds: hideDelay)
        NSLog("[TapProbe] single-click hide chrome=\(session.chromeVisible) "
              + "sleeping=\(session.surfaceChromeSleeping) "
              + "pausedUnchanged=\(session.paused == paused0)")
        if let dir = shotDir {
            try? await Task.sleep(nanoseconds: 450_000_000) // 等 0.15s 淡出走完再拍
            Self.capture(to: dir + "/probe-hidden.png", window: PlayerLauncher.shared.window)
        }

        // 2) 隐藏后鼠标移动：不唤出（单击藏起后暂停自动唤出）。
        session.hoverWakeChrome()
        session.hoverWakeChrome()
        NSLog("[TapProbe] hover-after-hide chrome=\(session.chromeVisible) "
              + "sleeping=\(session.surfaceChromeSleeping)")

        // 3) 再单击：控件回来，鼠标移动唤出恢复。
        session.resetSurfaceTapHistory()
        session.handleSurfaceTap(at: center, onDouble: doubleAction)
        NSLog("[TapProbe] single-click show chrome=\(session.chromeVisible) "
              + "sleeping=\(session.surfaceChromeSleeping) "
              + "pausedUnchanged=\(session.paused == paused0)")
        if let dir = shotDir {
            try? await Task.sleep(nanoseconds: 450_000_000) // 等淡入走完再拍
            Self.capture(to: dir + "/probe-shown.png", window: PlayerLauncher.shared.window)
        }

        // 4) 双击（间隔 120ms）：播放 / 暂停，控件保持显示。
        session.resetSurfaceTapHistory()
        session.handleSurfaceTap(at: center, onDouble: doubleAction)
        try? await Task.sleep(nanoseconds: 120_000_000)
        session.handleSurfaceTap(at: center, onDouble: doubleAction)
        try? await Task.sleep(nanoseconds: hideDelay)
        NSLog("[TapProbe] double-click paused=\(session.paused) "
              + "chrome=\(session.chromeVisible) sleeping=\(session.surfaceChromeSleeping)")

        // 5) 慢双击（间隔 600ms，仍在 1 秒窗口内）：第一下排的隐藏必须被取消，
        //    控件不能先被单击收掉，暂停照常生效。
        let paused1 = session.paused
        session.resetSurfaceTapHistory()
        session.handleSurfaceTap(at: center, onDouble: doubleAction)
        try? await Task.sleep(nanoseconds: 600_000_000)
        session.handleSurfaceTap(at: center, onDouble: doubleAction)
        try? await Task.sleep(nanoseconds: hideDelay)
        NSLog("[TapProbe] slow-double-click paused=\(session.paused) "
              + "toggled=\(session.paused != paused1) chrome=\(session.chromeVisible) "
              + "sleeping=\(session.surfaceChromeSleeping)")

        // 收尾：别把片子留在暂停态。
        if session.paused {
            session.togglePause()
        }
        NSLog("[TapProbe] done")
    }

    /// 弹幕排版自检：断言与 Windows `TestDanmakuForShot` 对齐——同轨不重叠、
    /// 密集段丢弃不硬叠、字号不随区域缩、恒速；另加覆盖层口径：plan 与 ASS
    /// 同源、插值夹零 / 封顶 / 倍速、内容矩形黑边映射。
    /// 经 `DVPLAYER_PLAY_UI=danmakucheck` 跑；逐条 NSLog，失败条目进返回值。
    @MainActor
    static func runDanmakuSelfTest() -> [String] {
        var failures: [String] = []
        func check(_ name: String, _ ok: Bool) {
            // NSLog 第一个参数是格式串：名字里的 % 必须走 %@，否则被格式解析吃掉。
            NSLog("[DanmakuCheck] %@  %@", ok ? "PASS" : "FAIL", name)
            if !ok { failures.append(name) }
        }

        // 压力样例：同一秒滚动 + 顶部 + 底部混在一起，长短句都有。
        var stress: [DanmakuComment] = []
        for i in 0..<30 {
            let text = i % 4 == 0
                ? "长一点的滚动弹幕第\(i)条，用来验证同轨不会追尾"
                : "短弹幕\(i)"
            stress.append(DanmakuComment(time: 10 + Double(i) * 0.05, mode: 1, size: 25,
                                         color: 16777215, text: text))
        }
        for i in 0..<6 {
            stress.append(DanmakuComment(time: 10 + Double(i) * 0.1, mode: 5, size: 25,
                                         color: 255, text: "顶部\(i)"))
            stress.append(DanmakuComment(time: 10 + Double(i) * 0.1, mode: 4, size: 25,
                                         color: 255, text: "底部\(i)"))
        }

        func settings(area: Int, font: Int = 100, speed: Int = 100) -> DanmakuSettings {
            var value = DanmakuSettings()
            value.areaPercent = area
            value.fontPercent = font
            value.speedPercent = speed
            return value
        }

        for area in [25, 100] {
            let stats = DanmakuAss.buildDetailed(stress, settings: settings(area: area)).stats
            let overlaps = Self.countDanmakuLaneOverlaps(stats)
            NSLog("[DanmakuCheck] area=\(area) lanes=\(stats.lanes) shown=\(stats.shown) "
                  + "dropped=\(stats.dropped) overlap=\(overlaps)")
            check("area=\(area) 同轨重叠 = 0", overlaps == 0)
        }
        check("25% 密集段有丢弃（不回落硬叠）",
              DanmakuAss.buildDetailed(stress, settings: settings(area: 25)).stats.dropped > 0)

        let sample = [DanmakuComment(time: 1.5, mode: 1, size: 25, color: 16777215,
                                     text: "滚动弹幕")]
        check("25% 区域字号仍是基准 \\fs26",
              DanmakuAss.build(sample, settings: settings(area: 25)).contains("\\fs26"))
        check("fontPercent=150 → \\fs39",
              DanmakuAss.build(sample, settings: settings(area: 25, font: 150))
                  .contains("\\fs39"))

        let slow = DanmakuAss.buildDetailed(sample, settings: settings(area: 100, speed: 50)).stats.events
        let fast = DanmakuAss.buildDetailed(sample, settings: settings(area: 100, speed: 200)).stats.events
        if let s = slow.first(where: { !$0.fixed }), let f = fast.first(where: { !$0.fixed }) {
            check("50% 明显慢于 200%（>3.5 倍）",
                  s.end - s.start > (f.end - f.start) * 3.5)
        } else {
            check("恒速样例存在滚动事件", false)
        }

        var delayed = settings(area: 100)
        delayed.delaySeconds = 3
        if let event = DanmakuAss.buildDetailed([DanmakuComment(time: 2, mode: 1, size: 25,
                                                               color: 16777215, text: "延迟")],
                                                settings: delayed).stats.events.first {
            check("延迟 3 秒 → 开始 5 秒", abs(event.start - 5) < 0.001)
        } else {
            check("延迟样例存在", false)
        }

        var filtered = settings(area: 100)
        filtered.showTop = false
        filtered.blockKeywords = ["屏蔽"]
        let filterSample = [
            DanmakuComment(time: 1, mode: 5, size: 25, color: 16777215, text: "顶部"),
            DanmakuComment(time: 1, mode: 1, size: 25, color: 16777215, text: "屏蔽词"),
            DanmakuComment(time: 1, mode: 1, size: 25, color: 16777215, text: "留下"),
        ]
        let filteredAss = DanmakuAss.build(filterSample, settings: filtered)
        check("类型筛选 + 关键词生效",
              !filteredAss.contains("顶部") && !filteredAss.contains("屏蔽词")
                  && filteredAss.contains("留下"))

        var styled = settings(area: 100)
        styled.opacityPercent = 50
        styled.strokeWidth = 4
        styled.font = .serif
        let styledAss = DanmakuAss.build(sample, settings: styled)
        check("不透明度 / 描边 / 字体写进 ASS",
              styledAss.contains("&H7FFFFFFF") && styledAss.contains("Songti SC")
                  && styledAss.contains(",1,4,0,7,"))

        // 覆盖层排版与 ASS 调试输出必须同源：事件数一致、内容一致。
        let stressPlan = DanmakuAss.plan(stress, settings: settings(area: 100))
        let stressAss = DanmakuAss.build(stress, settings: settings(area: 100))
        let dialogueCount = stressAss.components(separatedBy: "Dialogue:").count - 1
        check("plan 事件数 = ASS Dialogue 行数",
              stressPlan.events.count == dialogueCount && dialogueCount > 0)
        check("plan 保留模式 / 颜色 / 字号",
              stressPlan.events.contains { $0.mode == 5 && $0.color == 255 }
                  && stressPlan.events.contains { $0.mode == 4 }
                  && stressPlan.events.allSatisfy { $0.size >= 20 && $0.size <= 100 })
        check("plan 不透明度 / 描边 / 字体进结构",
              abs(stressPlan.opacity - 1.0) < 0.001 && stressPlan.strokeWidth == 2
                  && stressPlan.font == .system)

        // 插值口径（与 Android danmakuElapsedMs 同测试）：夹零 / 封顶 / 倍速。
        let anchor: Double = 1000
        check("插值：帧比锚点旧夹 0",
              DanmakuInterpolation.elapsedMs(anchorMs: anchor, frameMs: anchor - 0.5,
                                             speed: 1) == 0)
        check("插值：正常外推 200ms",
              abs(DanmakuInterpolation.elapsedMs(anchorMs: anchor,
                                                 frameMs: anchor + 200, speed: 1) - 200) < 0.001)
        check("插值：锚点过期封顶 400ms",
              DanmakuInterpolation.elapsedMs(anchorMs: anchor, frameMs: anchor + 5000,
                                             speed: 1) == 400)
        check("插值：倍速外推放大",
              abs(DanmakuInterpolation.elapsedMs(anchorMs: anchor, frameMs: anchor + 200,
                                                 speed: 2) - 400) < 0.001)

        // 内容矩形：4:3 窗口放 16:9 视频，上下留黑边，弹幕只画在中间带。
        let rect = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                      aspect: .fit, videoAspect: 16.0 / 9.0)
        check("内容矩形：fit 留黑边",
              abs(rect.width - 1440) < 0.001 && abs(rect.height - 810) < 1
                  && abs(rect.offsetY - 135) < 1)
        let fillRect = danmakuContentRect(boxWidth: 1440, boxHeight: 1080,
                                          aspect: .fill, videoAspect: 16.0 / 9.0)
        check("内容矩形：fill 裁切铺满（内容矩形不小于窗口）",
              fillRect.width >= 1440 - 0.001 && fillRect.height >= 1080 - 0.001)
        return failures
    }

    /// 与 Windows CountDanmakuLaneOverlaps 一致：同一轨道上两条弹幕不能重叠；
    /// 滚动弹幕恒速，后一条进场时前一条尾巴须已进屏。
    private static func countDanmakuLaneOverlaps(_ stats: DanmakuLayoutStats) -> Int {
        var overlaps = 0
        let lanes = Dictionary(grouping: stats.events, by: { $0.lane })
        for (_, laneEvents) in lanes {
            let events = laneEvents.sorted { $0.start < $1.start }
            for i in 0..<events.count {
                for j in (i + 1)..<events.count {
                    let first = events[i]
                    let second = events[j]
                    if second.start >= first.end { continue }
                    if first.fixed || second.fixed { overlaps += 1; continue }
                    if first.textWidth > first.velocity * (second.start - first.start) {
                        overlaps += 1
                    }
                }
            }
        }
        return overlaps
    }

    @MainActor
    static func logPlayerState() {
        guard let session = PlayerLauncher.shared.current else {
            NSLog("[PlayTest] 没有播放窗")
            return
        }
        NSLog("[PlayTest] tracks \(session.trackSummary)")
        NSLog("[PlayTest] item=\(session.itemId) pos=\(Int(session.position)) dur=\(Int(session.duration)) "
              + "paused=\(session.paused) eof=\(session.eof) loading=\(session.loading) "
              + "volume=\(Int(session.volume))/muted=\(session.muted) "
              + "settingsVolume=\(AppState.shared.settings.playerVolume ?? -1) "
              + "audio=\(session.audioTracks.count)/aid=\(session.selectedAudioId) "
              + "subs=\(session.subtitleTracks.count)/sid=\(session.selectedSubtitleId) "
              + "playlist=\(session.playlist.count) fullscreen=\(session.isFullscreen) "
              + "discMenu=\(session.discMenuActive) chrome=\(session.chromeVisible) "
              + "aspect=\(session.aspect.rawValue) sleep=\(session.sleepLabel ?? "-") "
              + "intro=\(session.markers.introEnd.map { Int($0) } ?? -1) "
              + "outro=\(session.markers.outroStart.map { Int($0) } ?? -1) "
              + "skipoutro=\(session.showSkipOutro) "
              + "danmaku=\(session.danmakuEnabled)/\(session.danmakuStatus ?? "-") "
              + "subOnline=\(session.subtitleResults.count)/\(session.subtitleSearching) "
              + "subErr=\(session.subtitleError ?? "-") "
              + "cacheSpeed=\(String(format: "%.0f", session.cacheSpeed))B/s "
              + "error=\(session.error ?? "-")")
    }

    /// 自检：`DVPLAYER_DRAGTEST=1` 连续移动播放窗，统计渲染帧率。
    ///
    /// 验证「拖动时视频不掉队」：单窗口后视频和控件同一个窗口，窗口移动时
    /// Core Animation 自己搬 layer，mpv 的渲染队列只负责出新帧，不该被窗口移动
    /// 拖慢。这里记录拖动前后的 `mpv` 掉帧计数和实际窗口移动速率。
    @MainActor
    static func runDragTest() {
        guard let window = PlayerLauncher.shared.window,
              let view = PlayerLauncher.shared.current?.mpv?.videoView else {
            NSLog("[DragTest] 没有播放窗")
            NSApp.terminate(nil)
            return
        }

        let before = PlayerLauncher.shared.current?.mpv?.droppedFrames ?? 0
        let framesBefore = view.drawnFrames
        let origin = window.frame.origin
        let start = Date()
        let steps = 120
        for index in 1...steps {
            var frame = window.frame
            frame.origin.x = origin.x + Double(index) * 3
            window.setFrame(frame, display: true, animate: false)
            // 6ms：比 60Hz（16.6ms）还快，模拟快速拖动。
            Thread.sleep(forTimeInterval: 0.006)

            // 拖到一半抓一帧：确认画面内容跟着走、不是黑帧 / 冻结帧。
            if index == steps / 2, let path = ProcessInfo.processInfo
                .environment["DVPLAYER_DRAGTEST_FRAME"] {
                if view.snapshot(to: path) {
                    NSLog("[DragTest] mid-drag frame -> \(path)")
                } else {
                    NSLog("[DragTest] mid-drag frame 失败")
                }
            }
        }
        let elapsed = Date().timeIntervalSince(start)
        let after = PlayerLauncher.shared.current?.mpv?.droppedFrames ?? 0
        let framesAfter = view.drawnFrames
        NSLog("[DragTest] moves=\(steps) elapsed=\(String(format: "%.2f", elapsed))s "
              + "rate=\(String(format: "%.0f", Double(steps) / elapsed))/s "
              + "dropped \(before)->\(after) frames \(framesBefore)->\(framesAfter) "
              + "fps=\(String(format: "%.0f", Double(framesAfter - framesBefore) / elapsed))")

        var frame = window.frame
        frame.origin = origin
        window.setFrame(frame, display: true, animate: false)
        NSApp.terminate(nil)
    }

    /// 合成一次鼠标点击 + 几个字符，验证控件真的能拿到焦点。
    @MainActor
    static func runClickTest(_ spec: String) {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }),
              let view = window.contentView else {
            NSLog("[ClickTest] 找不到窗口")
            NSApp.terminate(nil)
            return
        }

        let parts = spec.split(separator: ",").compactMap { Double($0) }
        guard parts.count == 2 else {
            NSLog("[ClickTest] 坐标格式应为 x,y")
            NSApp.terminate(nil)
            return
        }

        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
        // 参数按「左上角原点」给，AppKit 用的是左下角原点。
        let point = NSPoint(x: parts[0], y: view.bounds.height - parts[1])
        NSLog("[ClickTest] point=\(point) before=\(String(describing: window.firstResponder))")

        // 走 app 的事件队列：直接 sendEvent 会在「拖动窗口」这种追踪循环里卡住。
        for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
            guard let event = NSEvent.mouseEvent(
                with: type, location: point, modifierFlags: [],
                timestamp: ProcessInfo.processInfo.systemUptime,
                windowNumber: window.windowNumber, context: nil,
                eventNumber: 0, clickCount: 1,
                pressure: type == .leftMouseUp ? 0 : 1) else { continue }
            NSApp.postEvent(event, atStart: false)
            usleep(120_000)
        }

        DispatchQueue.main.asyncAfter(deadline: .now() + 0.4) {
            NSLog("[ClickTest] after=\(String(describing: window.firstResponder))")

            for char in Array("abc") {
                guard let key = NSEvent.keyEvent(
                    with: .keyDown, location: .zero, modifierFlags: [],
                    timestamp: ProcessInfo.processInfo.systemUptime,
                    windowNumber: window.windowNumber, context: nil,
                    characters: String(char), charactersIgnoringModifiers: String(char),
                    isARepeat: false, keyCode: 0) else { continue }
                window.sendEvent(key)
            }

            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) {
                let editor = window.firstResponder as? NSTextView
                NSLog("[ClickTest] text=\(String(describing: editor?.string))")
                NSApp.terminate(nil)
            }
        }
    }

    /// 只把鼠标移到窗口里的某个点（左上角原点），不点击。
    /// 供 `DVPLAYER_HOVER` 验证悬停态：横幅箭头是否稳定出现在鼠标下。
    @MainActor
    static func hover(in spec: String) async {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }),
              let view = window.contentView else {
            NSLog("[Hover] 找不到窗口")
            return
        }

        let parts = spec.split(separator: ",").compactMap { Double($0) }
        guard parts.count == 2 else {
            NSLog("[Hover] 坐标格式应为 x,y")
            return
        }

        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
        for _ in 0..<20 where !window.isKeyWindow {
            try? await Task.sleep(nanoseconds: 100_000_000)
        }

        let point = NSPoint(x: parts[0], y: view.bounds.height - parts[1])
        let screenPoint = window.convertPoint(toScreen: point)
        let mainHeight = NSScreen.screens.first?.frame.height ?? 0
        let cgPoint = CGPoint(x: screenPoint.x, y: mainHeight - screenPoint.y)

        // 走系统级鼠标移动（和真人移动一样），而不是只往窗口里塞事件：
        // tracking area 对「窗口内合成事件」的反应和真实鼠标不同，验证不准。
        window.acceptsMouseMovedEvents = true
        CGWarpMouseCursorPosition(cgPoint)
        if let move = CGEvent(mouseEventSource: nil, mouseType: .mouseMoved,
                              mouseCursorPosition: cgPoint, mouseButton: .left) {
            move.post(tap: .cghidEventTap)
        }
        NSLog("[Hover] at \(parts[0]),\(parts[1]) point=\(point) cg=\(cgPoint)")
    }

    /// 画中画行为自检（`DVPLAYER_PLAY_UI=pipcheck` + `DVPLAYER_PIP_DIR=<目录>`）：
    /// 等起播 → 开悬浮窗 → 悬停出按钮 → 控件行通道 → 取消置顶 → 拖动挪位 →
    /// 恢复到大窗 → 关闭停播。每步把状态写进 `<目录>/state`，并在进程内
    /// 截悬浮窗 / 主窗形态（capture 不需要屏幕录制权限）。鼠标 / 点击走
    /// 系统事件流，和真人同一路（同 `hover(in:)` 的做法）；机器没给合成
    /// 输入权限时 CGEvent 静默丢弃，探针检出后退到进程内按钮入口兜底。
    /// 跑完自行退进程。
    @MainActor
    private static func runPipCheck(session: PlayerSession) async {
        let dir = ProcessInfo.processInfo.environment["DVPLAYER_PIP_DIR"] ?? ""
        guard !dir.isEmpty else {
            NSLog("[PipCheck] 没设 DVPLAYER_PIP_DIR，跳过")
            return
        }
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        func mark(_ state: String) {
            try? state.write(toFile: "\(dir)/state", atomically: true, encoding: .utf8)
            NSLog("[PipCheck] state=\(state)")
        }
        // CG 坐标（左上原点）和屏幕坐标（左下原点）换算用主屏高度。
        let screen = NSScreen.screens.first
        func cg(_ point: NSPoint) -> CGPoint {
            CGPoint(x: point.x, y: (screen?.frame.height ?? 0) - point.y)
        }

        // 等播放真起来（位置在往前走）：不然悬浮窗全黑，截图证明不了什么。
        var playing = false
        for _ in 0..<20 {
            let before = session.position
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            if session.position > before + 0.2 {
                playing = true
                break
            }
        }
        NSLog("[PipCheck] playing=\(playing)")
        // 续播点可能贴着片尾（上一轮跑到 EOF 留下的）：先回到中段，
        // 给后面的快进 / 切集留足时长余量，别半路 EOF 自动退出。
        if session.duration > 30 {
            session.seek(to: 10)
            try? await Task.sleep(nanoseconds: 800_000_000)
            NSLog("[PipCheck] reset pos=\(session.position)")
        }
        NSApp.activate(ignoringOtherApps: true)
        session.showChrome()
        try? await Task.sleep(nanoseconds: 800_000_000)
        mark("playing")
        try? await Task.sleep(nanoseconds: 2_500_000_000)

        // 1) 开悬浮窗：默认置顶 + 右下角，主窗变控制壳。
        session.togglePip()
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        guard let pip = session.pipController?.window else {
            NSLog("[PipCheck] 悬浮窗没开")
            return
        }
        let frame0 = pip.frame
        let visible = pip.screen?.visibleFrame ?? screen?.visibleFrame ?? .zero
        let atBottomRight = abs(frame0.minY - visible.minY - PipGeometry.margin) < 1 &&
                            abs(visible.maxX - frame0.maxX - PipGeometry.margin) < 1
        NSLog("[PipCheck] open frame=\(frame0) bottomRight=\(atBottomRight) " +
              "pinned=\(session.pipController?.isPinned ?? false) level=\(pip.level.rawValue)")
        mark("open")
        // 多留一会：截图脚本在这个区间隔几秒截两张比画面差（验悬浮窗里还在播）。
        try? await Task.sleep(nanoseconds: 4_000_000_000)

        // 2) 悬停：鼠标移到悬浮窗中心，按钮淡入。
        moveMouse(to: cg(NSPoint(x: frame0.midX, y: frame0.midY)))
        try? await Task.sleep(nanoseconds: 1_000_000_000)

        // 合成输入探针：点一次快退，看位置是否真回退 ~10 秒。没有合成输入
        // 权限的机器上 CGEvent / mouseMoved 静默丢弃（悬停不触发、点击拖动
        // 全空转），这时整体退到进程内按钮入口 tapButtonForShot（和
        // Windows TapForShot / ShowHoverForShot 同一思路，验通道接线与
        // 状态流转）。探针只走原始合成点击，别走兜底入口（否则探不出权限）。
        var synthetic = true
        func tapControl(_ which: String) {
            if synthetic,
               let centers = session.pipController?.overlayControlCenters(),
               let c = centers[which] {
                click(screen: cg(c))
            } else {
                session.pipController?.tapButtonForShot(which)
            }
        }
        func tapCorner(_ which: String) {
            if synthetic,
               let centers = session.pipController?.overlayButtonScreenCenters() {
                let c: NSPoint?
                switch which {
                    case "pin": c = centers.pin
                    case "restore": c = centers.restore
                    default: c = centers.close
                }
                if let c { click(screen: cg(c)) }
            } else {
                session.pipController?.tapButtonForShot(which)
            }
        }
        do {
            let p0 = session.position
            if let centers = session.pipController?.overlayControlCenters(),
               let rewind = centers["rewind"] {
                click(screen: cg(rewind))
            }
            try? await Task.sleep(nanoseconds: 700_000_000)
            synthetic = session.position < p0 - 5
            if !synthetic {
                NSLog("[PipCheck] 合成输入不可用，退到进程内按钮入口")
                session.pipController?.showHoverForShot()
            }
        }
        mark("hover")
        try? await Task.sleep(nanoseconds: 2_500_000_000)
        // 进程内截悬浮窗悬停形态（不需要屏幕录制权限）：角标按钮行
        // （置顶 / 恢复到大窗 / 关闭）取证。
        if let pipWin = session.pipController?.window {
            capture(to: "\(dir)/pip-hover.png", window: pipWin)
        }

        // 2.5) 悬停控件行通道验证：先快退再快进（净位移 0，不贴片尾）+ 暂停，
        //    和主窗同口径；暂停验完恢复播放（切集后要验「继续播」）。
        tapControl("rewind")
        try? await Task.sleep(nanoseconds: 800_000_000)
        tapControl("forward")
        try? await Task.sleep(nanoseconds: 800_000_000)
        NSLog("[PipCheck] seek-roundtrip pos=\(session.position)")
        tapControl("play")
        try? await Task.sleep(nanoseconds: 500_000_000)
        NSLog("[PipCheck] paused-after-toggle=\(session.paused)")
        tapControl("play")
        try? await Task.sleep(nanoseconds: 500_000_000)

        // 2.6) 剧集态：注入双标题 playlist + 自检 override（同文件重载），
        //    悬停行显出左右切集钮；点下一集验「切集后视频在悬浮窗内继续播」。
        let currentItem = session.itemId
        session.attachPlaylistForShot([
            PlayerEpisode(id: currentItem, badge: "", meta: "", posterPath: nil,
                          title: "第一集", watched: false),
            PlayerEpisode(id: "shot:next", badge: "", meta: "", posterPath: nil,
                          title: "第二集", watched: false),
        ])
        let shotPath = ProcessInfo.processInfo.environment["DVPLAYER_LOCAL"] ?? ""
        session.episodeSwitchOverride = { [weak session] id in
            guard id.hasPrefix("shot:"), !shotPath.isEmpty else { return }
            session?.mpv?.loadURL(shotPath, headers: [:], start: 0)
        }
        try? await Task.sleep(nanoseconds: 1_200_000_000)
        mark("hover-series")
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        tapControl("next")
        // 等重载起播：自检 override 直接 loadURL 同文件，会话侧要等一轮
        // 首帧观察（最长 4 秒超时兜底），生产切集走 begin() 新引擎没这段。
        try? await Task.sleep(nanoseconds: 5_500_000_000)
        // 「继续播」口径：切集后隔 1.5 秒采两次位置，在往前走才算
        // （loadURL 重载后位置从头起，不能和切集前的旧位置比）。
        let posA = session.position
        try? await Task.sleep(nanoseconds: 1_500_000_000)
        let posB = session.position
        NSLog("[PipCheck] episode-switched pipOpen=\(session.isPipOpen) " +
              "continues=\(posB > posA + 0.2) pos=\(posA)->\(posB)")
        mark("episode-switched")
        try? await Task.sleep(nanoseconds: 1_000_000_000)

        // 3) 取消置顶：点图钉按钮（按钮悬停淡入后才可点，顺带验命中）。
        tapCorner("pin")
        try? await Task.sleep(nanoseconds: 800_000_000)
        NSLog("[PipCheck] unpinned=\(session.pipController?.isPinned ?? true) " +
              "level=\(session.pipController?.window?.level.rawValue ?? -1)")
        mark("unpinned")
        try? await Task.sleep(nanoseconds: 2_500_000_000)

        // 4) 拖动挪位：窗口中心按下、往左上拖、放开；读回 frame 验动了且
        //    没拖出可见区（PipGeometry.clamp 口径）。拖动验的是窗口服务器的
        //    原生拖拽链，没有合成输入权限验不了，跳过并照报。
        if synthetic {
            let start = cg(NSPoint(x: frame0.midX, y: frame0.midY))
            drag(from: start, to: CGPoint(x: start.x - 320, y: start.y - 160))
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            let frame1 = pip.frame
            let moved = frame1.origin != frame0.origin
            let inside = frame1.minX >= visible.minX - 1 && frame1.maxX <= visible.maxX + 1 &&
                         frame1.minY >= visible.minY - 1 && frame1.maxY <= visible.maxY + 1
            NSLog("[PipCheck] dragged before=\(frame0) after=\(frame1) moved=\(moved) inside=\(inside)")
            mark("dragged")
        } else {
            NSLog("[PipCheck] drag skipped: 无合成输入权限")
            mark("drag-skipped")
        }
        try? await Task.sleep(nanoseconds: 2_500_000_000)

        // 5) 恢复到大窗：点恢复按钮，悬浮窗收起、主窗原位回前台，播放继续。
        tapCorner("restore")
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        NSLog("[PipCheck] restored pipOpen=\(session.isPipOpen) " +
              "mainVisible=\(PlayerLauncher.shared.window?.isVisible == true)")
        mark("restored")
        // 进程内截恢复后的主播放窗：原位原尺寸回前台取证。capture 默认
        // 挑最大可见窗，库窗口比播放窗大时会截错，显式指定播放窗。
        // 控制条先唤出（恢复后没有鼠标交互，chrome 是自动隐藏的）。
        session.showChrome()
        try? await Task.sleep(nanoseconds: 600_000_000)
        if let win = PlayerLauncher.shared.window {
            capture(to: "\(dir)/restored.png", window: win)
        }
        try? await Task.sleep(nanoseconds: 2_500_000_000)

        // 5.5) 再开悬浮窗：给关闭按钮的停播验证一个开着的状态。
        session.togglePip()
        try? await Task.sleep(nanoseconds: 1_200_000_000)

        // 6) 关闭 = 真正停止播放：点关闭按钮，会话走和主窗关闭按钮
        //    同一条收尾（停播 + 进度回写），播放窗拆掉、悬浮窗跟着关。
        tapCorner("close")
        var stopped = false
        for _ in 0..<20 {
            if !PlayerLauncher.shared.isOpen {
                stopped = true
                break
            }
            try? await Task.sleep(nanoseconds: 300_000_000)
        }
        NSLog("[PipCheck] stop closed=\(stopped)")
        mark("stopped")
        try? await Task.sleep(nanoseconds: 1_000_000_000)
        NSApp.terminate(nil)
    }

    /// 把系统鼠标移到 CG 坐标（左上原点）：触发 tracking area 的悬停。
    @MainActor
    private static func moveMouse(to cgPoint: CGPoint) {
        CGWarpMouseCursorPosition(cgPoint)
        if let move = CGEvent(mouseEventSource: nil, mouseType: .mouseMoved,
                              mouseCursorPosition: cgPoint, mouseButton: .left) {
            move.post(tap: .cghidEventTap)
        }
    }

    /// 在 CG 坐标合成一次点击（按下 + 放开），同 `tap(in:)` 的做法。
    @MainActor
    private static func click(screen cgPoint: CGPoint) {
        CGWarpMouseCursorPosition(cgPoint)
        usleep(120_000)
        for type in [CGEventType.leftMouseDown, .leftMouseUp] {
            guard let event = CGEvent(mouseEventSource: nil, mouseType: type,
                                      mouseCursorPosition: cgPoint, mouseButton: .left) else { continue }
            event.post(tap: .cghidEventTap)
            usleep(120_000)
        }
    }

    /// 合成一次拖动：按下 → 分步移动 → 放开。整条序列放子线程发：
    /// mouseDown 之后主线程进 `performDrag` 的嵌套追踪循环，主队列可能
    /// 不再推进；子线程发事件不依赖主循环模式，追踪循环照收。
    private static func drag(from start: CGPoint, to end: CGPoint) {
        CGWarpMouseCursorPosition(start)
        Thread {
            Thread.sleep(forTimeInterval: 0.2)
            postMouse(.leftMouseDown, at: start)
            Thread.sleep(forTimeInterval: 0.3)
            let steps = 12
            for i in 1...steps {
                let t = CGFloat(i) / CGFloat(steps)
                postMouse(.leftMouseDragged,
                          at: CGPoint(x: start.x + (end.x - start.x) * t,
                                      y: start.y + (end.y - start.y) * t))
                Thread.sleep(forTimeInterval: 0.04)
            }
            postMouse(.leftMouseUp, at: end)
        }.start()
    }

    private static func postMouse(_ type: CGEventType, at point: CGPoint) {
        guard let event = CGEvent(mouseEventSource: nil, mouseType: type,
                                  mouseCursorPosition: point, mouseButton: .left) else { return }
        event.post(tap: .cghidEventTap)
    }

    /// 在窗口里合成一次点击（参数按左上角原点给），不退出进程，
    /// 供 `DVPLAYER_TAP` 验证命中区。
    @MainActor
    static func tap(in spec: String) async {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }),
              let view = window.contentView else {
            NSLog("[Tap] 找不到窗口")
            return
        }

        let parts = spec.split(separator: ",").compactMap { Double($0) }
        guard parts.count == 2 else {
            NSLog("[Tap] 坐标格式应为 x,y")
            return
        }

        // 窗口不是 key 时合成的点击会被系统丢掉，先真正激活再投递。
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
        for _ in 0..<20 where !window.isKeyWindow {
            try? await Task.sleep(nanoseconds: 100_000_000)
        }

        let point = NSPoint(x: parts[0], y: view.bounds.height - parts[1])
        let hit = view.hitTest(point)
        NSLog("[Tap] at \(parts[0]),\(parts[1]) point=\(point) key=\(window.isKeyWindow) hit=\(String(describing: hit))")

        // 先移一下鼠标，SwiftUI 的 hover / 手势才认这次交互。
        if let move = NSEvent.mouseEvent(
            with: .mouseMoved, location: point, modifierFlags: [],
            timestamp: ProcessInfo.processInfo.systemUptime,
            windowNumber: window.windowNumber, context: nil,
            eventNumber: 0, clickCount: 0, pressure: 0) {
            window.sendEvent(move)
        }

        // down / up 一起投进事件队列，不能直接 sendEvent：
        // `NSSearchFieldCell` 处理 mouseDown 时会进入 `trackMouse:untilMouseUp:`
        // 的同步循环，在里面等 mouseUp。如果这里同步发 down，主线程就被占住，
        // 后面的 mouseUp 永远发不出去——自检会卡死。
        // postEvent 让 AppKit 的事件循环按顺序取，track 循环能立刻拿到 mouseUp。
        var events: [NSEvent] = []
        for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
            guard let event = NSEvent.mouseEvent(
                with: type, location: point, modifierFlags: [],
                timestamp: ProcessInfo.processInfo.systemUptime,
                windowNumber: window.windowNumber, context: nil,
                eventNumber: 0, clickCount: 1,
                pressure: type == .leftMouseUp ? 0 : 1) else { continue }
            events.append(event)
        }
        for event in events {
            NSApp.postEvent(event, atStart: false)
        }
    }

    /// 打印搜索框的几何：占位文字用哪个矩形、光标（field editor）落在哪。
    /// 两者 origin.x 相同才算对齐。若设了 `DVPLAYER_TYPE_SEARCH`，还会合成
    /// 一次键盘输入，验证控件确实可编辑（换 cell 容易把 isEditable 弄丢）。
    @MainActor
    static func probeSearchField() {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }),
              let root = window.contentView else {
            NSLog("[Probe] 找不到窗口")
            return
        }

        func findField(_ view: NSView) -> NSSearchField? {
            if let field = view as? NSSearchField { return field }
            for sub in view.subviews {
                if let found = findField(sub) { return found }
            }
            return nil
        }

        guard let field = findField(root) else {
            NSLog("[Probe] 没找到 NSSearchField")
            return
        }

        let bounds = field.bounds
        let cell = field.cell as? NSSearchFieldCell
        let textRect = cell?.searchTextRect(forBounds: bounds)

        NSLog("[Probe] field frame=\(field.frame) bounds=\(bounds)")
        NSLog("[Probe] searchTextRect=\(String(describing: textRect))")
        if let cell {
            NSLog("[Probe] cancelButtonRect=\(cell.cancelButtonRect(forBounds: bounds))")
        }
        if let font = field.font {
            NSLog("[Probe] font lineHeight=\(ceil(font.ascender - font.descender + font.leading))")
        }

        if let editor = field.currentEditor() as? NSTextView {
            // editor.frame 是相对它自己的 superview，要转到 field 的坐标系才能
            // 和 searchTextRect（相对 field bounds）比较。
            let inField = editor.superview.map { field.convert(editor.frame, from: $0) } ?? editor.frame
            NSLog("[Probe] editor frame=\(editor.frame) 转到 field 内=\(inField)")
            NSLog("[Probe] editor selectedRange=\(editor.selectedRange())")
            if let textRect {
                NSLog("[Probe] 对齐：textRect.x=\(textRect.origin.x) editor.x=\(inField.origin.x) 差=\(inField.origin.x - textRect.origin.x)")
            }
        } else {
            NSLog("[Probe] 没有 field editor（焦点没进输入框）")
        }

        // 真的输入几个字，验证控件可编辑。换 cell 时最容易丢掉的就是这个。
        if let typed = ProcessInfo.processInfo.environment["DVPLAYER_TYPE_SEARCH"],
           !typed.isEmpty,
           let editor = field.currentEditor() as? NSTextView {
            NSLog("[Probe] 输入前 editor.string=\"\(editor.string)\" textColor=\(String(describing: editor.textColor)) font=\(String(describing: editor.font))")
            // 用真实键盘事件走完整输入链路（postEvent 不阻塞主线程），
            // 比直接 insertText 更接近用户实际打字——insertText 绕过了
            // 输入法管线，插进去的字不一定被重绘。
            if let window = field.window {
                for ch in typed {
                    guard let down = NSEvent.keyEvent(
                        with: .keyDown, location: .zero, modifierFlags: [],
                        timestamp: ProcessInfo.processInfo.systemUptime,
                        windowNumber: window.windowNumber, context: nil,
                        characters: String(ch), charactersIgnoringModifiers: String(ch),
                        isARepeat: false, keyCode: 0) else { continue }
                    NSApp.postEvent(down, atStart: false)
                }
            }
            NSLog("[Probe] 已投递 \(typed.count) 个按键")
        }

        // `DVPLAYER_COMPOSE_SEARCH=拼音`：模拟输入法组字（marked text），
        // 验证组字期间占位文字会不会和拼音叠在一起。
        if let composing = ProcessInfo.processInfo.environment["DVPLAYER_COMPOSE_SEARCH"],
           !composing.isEmpty,
           let editor = field.currentEditor() as? NSTextView {
            editor.setMarkedText(
                composing,
                selectedRange: NSRange(location: (composing as NSString).length, length: 0),
                replacementRange: NSRange(location: 0, length: 0))
            NSLog("[Probe] 组字 \"\(composing)\" marked=\(editor.hasMarkedText()) stringValue=\"\(field.stringValue)\" editor.string=\"\(editor.string)\"")
        }
    }

    /// 点搜索框右侧的清除按钮，验证它没被编辑区盖住。
    /// 参数是按钮中心的窗口坐标（左上角原点），默认取 cancelButtonRect 的中心。
    @MainActor
    static func clickCancelButton() {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }),
              let root = window.contentView else {
            NSLog("[Clear] 找不到窗口")
            return
        }

        func findField(_ view: NSView) -> NSSearchField? {
            if let field = view as? NSSearchField { return field }
            for sub in view.subviews {
                if let found = findField(sub) { return found }
            }
            return nil
        }

        guard let field = findField(root),
              let cell = field.cell as? NSSearchFieldCell,
              let editor = field.currentEditor() else {
            NSLog("[Clear] 没有搜索框或没在编辑")
            return
        }

        let buttonRect = cell.cancelButtonRect(forBounds: field.bounds)
        // 转到窗口坐标：按钮矩形是相对 field 的，field 又嵌在 SwiftUI 的
        // 容器里，逐层 convert 上去再翻 y。
        let inWindow = field.convert(buttonRect, to: nil)
        let center = NSPoint(x: inWindow.midX, y: inWindow.midY)
        NSLog("[Clear] 清除按钮 field 内=\(buttonRect) 窗口内=\(inWindow) 中心=\(center) 点前文字=\"\(editor.string)\"")

        for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
            guard let event = NSEvent.mouseEvent(
                with: type, location: center, modifierFlags: [],
                timestamp: ProcessInfo.processInfo.systemUptime,
                windowNumber: window.windowNumber, context: nil,
                eventNumber: 0, clickCount: 1,
                pressure: type == .leftMouseDown ? 1 : 0) else { continue }
            NSApp.postEvent(event, atStart: false)
        }

        DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
            NSLog("[Clear] 点后文字=\"\(field.stringValue)\" 仍在编辑=\(field.currentEditor() != nil)")
        }
    }

    /// 依次点窗口左上角的三个圆点（关闭 / 最小化 / 缩放），把结果打到日志。
    @MainActor
    static func runWindowTest() {
        guard let window = NSApp.windows.first(where: {
            $0.isVisible && $0.level == .normal && $0.contentView != nil
        }) else {
            NSLog("[WindowTest] 找不到窗口")
            NSApp.terminate(nil)
            return
        }

        window.makeKeyAndOrderFront(nil)

        /// 圆点在侧栏左上角：靠左 18、靠上 16，直径 12、间距 8 → 圆心 24 / 44 / 64，y 22。
        func click(_ x: CGFloat) {
            let point = NSPoint(x: x, y: window.frame.height - 22)
            for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
                guard let event = NSEvent.mouseEvent(
                    with: type, location: point, modifierFlags: [],
                    timestamp: ProcessInfo.processInfo.systemUptime,
                    windowNumber: window.windowNumber, context: nil,
                    eventNumber: 0, clickCount: 1,
                    pressure: type == .leftMouseDown ? 1 : 0) else { continue }
                window.sendEvent(event)
            }
        }

        Task { @MainActor in
            let start = window.frame
            NSLog("[WindowTest] 起始 frame=\(start) mini=\(window.isMiniaturized)")

            click(44)
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            NSLog("[WindowTest] 点最小化 → mini=\(window.isMiniaturized)")

            if window.isMiniaturized {
                window.deminiaturize(nil)
                try? await Task.sleep(nanoseconds: 800_000_000)
            }

            click(64)
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            NSLog("[WindowTest] 点缩放 → frame=\(window.frame)")

            if window.frame != start {
                click(64)
                try? await Task.sleep(nanoseconds: 800_000_000)
            }

            click(24)
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            NSLog("[WindowTest] 点关闭 → visible=\(window.isVisible)")

            exit(0)
        }
    }

    /// 把主窗口里第一个纵向滚动视图滚到底，截图巡检长页面用。
    @MainActor
    /// 截图巡检：往下滚 `dy` 像素，用来截页面中段（详情页的选集行）。
    static func scrollBy(_ dy: CGFloat, frontmost: Bool = false) {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }) else { return }
        guard let scroll = findScroll(in: window.contentView, frontmost: frontmost) else { return }
        let current = scroll.contentView.bounds.origin.y
        let maxY = max(0, (scroll.documentView?.bounds.height ?? 0) - scroll.contentView.bounds.height)
        let target = min(max(0, current + dy), maxY)
        scroll.contentView.scroll(to: NSPoint(x: 0, y: target))
        reflectScroll(scroll)
    }

    private static func reflectScroll(_ scroll: NSScrollView) {
        scroll.reflectScrolledClipView(scroll.contentView)
    }

    static func scrollToEnd(frontmost: Bool = false) {
        guard let window = NSApp.windows.first(where: { $0.isVisible && $0.contentView != nil }) else { return }
        guard let scroll = findScroll(in: window.contentView, frontmost: frontmost) else { return }
        guard let document = scroll.documentView else { return }
        let maxY = max(0, document.bounds.height - scroll.contentView.bounds.height)
        scroll.contentView.scroll(to: NSPoint(x: 0, y: maxY))
        scroll.reflectScrolledClipView(scroll.contentView)
    }

    /// `frontmost`：详情页盖在首页上时，首页的滚动视图排在前面，
    /// 默认的深度优先会拿到下面那层。要点开详情再滚就用它从后往前找。
    private static func findScroll(in view: NSView?, frontmost: Bool = false) -> NSScrollView? {
        guard let view else { return nil }
        if let scroll = view as? NSScrollView,
           let document = scroll.documentView,
           document.bounds.height > scroll.contentView.bounds.height {
            return scroll
        }
        let children = frontmost ? view.subviews.reversed() : view.subviews
        for child in children {
            if let found = findScroll(in: child, frontmost: frontmost) { return found }
        }
        return nil
    }

    /// 把主窗口内容画成图片。走 CALayer 渲染，绕开屏幕录制权限。
    ///
    /// 注意：SwiftUI 的视图是 layer-backed，`cacheDisplay` / `dataWithPDF` 拿不到
    /// 内容（整块透明），必须让 layer 自己重新渲染一遍。渲染结果上下是反的，
    /// 翻一次再存。
    ///
    /// 路径以 `.jpg` / `.jpeg` 结尾就出 JPEG（按 1x 渲染，约 200KB）——
    /// 手机上看截图时 PNG（2x，2–5MB）经常加载不完。要原尺寸就设
    /// `DVPLAYER_SHOT_SCALE=2`。
    @MainActor
    static func capture(to path: String, window only: NSWindow? = nil) {
        let visible = NSApp.windows.filter { $0.isVisible && $0.contentView != nil }
        guard let window = only ?? visible.max(by: {
                  $0.frame.width * $0.frame.height < $1.frame.width * $1.frame.height
              }),
              let view = window.contentView else {
            NSLog("[DvPlayer] 截图失败：找不到窗口")
            return
        }

        let env = ProcessInfo.processInfo.environment

        // `DVPLAYER_SHOT_FRAME=1`：连标题栏一起截（红绿灯在这里），
        // 平时只截内容区，省得顶部多一条。
        let target: NSView = env["DVPLAYER_SHOT_FRAME"] == "1"
            ? (view.superview ?? view)
            : view

        let size = target.bounds.size
        NSLog("[Shot] win=\(window.title) num=\(window.windowNumber) size=\(Int(size.width))x\(Int(size.height))")
        guard size.width > 0, size.height > 0 else { return }

        let lowered = path.lowercased()
        let jpeg = lowered.hasSuffix(".jpg") || lowered.hasSuffix(".jpeg")
        let scale = Double(env["DVPLAYER_SHOT_SCALE"] ?? "") ?? (jpeg ? 1 : window.backingScaleFactor)

        guard let canvas = NSBitmapImageRep(bitmapDataPlanes: nil,
                                            pixelsWide: Int(size.width * scale),
                                            pixelsHigh: Int(size.height * scale),
                                            bitsPerSample: 8, samplesPerPixel: 4,
                                            hasAlpha: true, isPlanar: false,
                                            colorSpaceName: .deviceRGB,
                                            bytesPerRow: 0, bitsPerPixel: 0) else {
            return
        }
        canvas.size = size

        guard let context = NSGraphicsContext(bitmapImageRep: canvas) else { return }
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = context

        NSColor(srgbRed: 0x14 / 255.0, green: 0x14 / 255.0, blue: 0x19 / 255.0, alpha: 1)
            .setFill()
        NSBezierPath(rect: target.bounds).fill()

        let cg = context.cgContext
        cg.saveGState()
        // 内容视图的图层是「上下颠倒」的（SwiftUI 的 hosting 用 flipped 坐标），翻一次；
        // 整个窗口（含标题栏）不用翻。普通 NSView 容器（播放窗）本来就是正的。
        if target === view && view.isFlipped {
            cg.translateBy(x: 0, y: size.height)
            cg.scaleBy(x: 1, y: -1)
        }
        target.layer?.render(in: cg)
        cg.restoreGState()

        // 弹层（popover / 菜单）是独立窗口，单独渲染会丢，顺手叠上去。
        let base = window.frame
        // 只叠真正的弹层（popover / 菜单）；普通窗口（主窗口、播放窗）互相独立，不能叠。
        for extra in NSApp.windows where extra !== window && extra.isVisible
            && extra.contentView != nil && (extra.level != .normal || extra is NSPanel) {
            let dx = extra.frame.minX - base.minX
            let dy = extra.frame.minY - base.minY
            cg.saveGState()
            cg.translateBy(x: dx, y: dy)
            // 弹层的内容视图是翻转坐标系，跟主窗口方向相反，再翻一次。
            if let content = extra.contentView, content.isFlipped {
                cg.translateBy(x: 0, y: content.bounds.height)
                cg.scaleBy(x: 1, y: -1)
            }
            extra.contentView?.layer?.render(in: cg)
            cg.restoreGState()
        }

        // 标题栏（红绿灯）是另一个子视图，layer.render 画不到它的按钮，
        // 用 cacheDisplay 单独画一份，再叠到内容顶部——截图才和窗口一致。
        if let bar = window.contentView?.superview?.subviews.first(where: {
            String(describing: type(of: $0)).contains("TitlebarContainer")
        }), let barRep = bar.bitmapImageRepForCachingDisplay(in: bar.bounds) {
            bar.cacheDisplay(in: bar.bounds, to: barRep)
            let barImage = NSImage(size: bar.bounds.size)
            barImage.addRepresentation(barRep)
            barImage.draw(in: NSRect(x: 0, y: size.height - bar.bounds.height,
                                     width: size.width, height: bar.bounds.height),
                          from: .zero, operation: .sourceOver, fraction: 1)
        }

        NSGraphicsContext.restoreGraphicsState()

        let data = jpeg
            ? canvas.representation(using: .jpeg, properties: [.compressionFactor: 0.7])
            : canvas.representation(using: .png, properties: [:])
        guard let data else { return }
        try? data.write(to: URL(fileURLWithPath: path))
        NSLog("[DvPlayer] 截图：\(path)")
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        true
    }
}
