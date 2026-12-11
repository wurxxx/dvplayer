import AppKit
import SwiftUI
import DvCore

/// 播放页的浮层（视频在 mpv 自己的窗口里，这个视图透明地盖在它上面）。
///
/// 布局照 Windows 的 `PlayWindow.xaml`：顶部片名 + 右上角窗口按钮、
/// 底部规格标签和控制条、右侧截图 / 选集、右侧选集面板、媒体信息面板。
struct PlayerView: View {
    @ObservedObject var session: PlayerSession
    let actions: PlayerActions
    /// 浮层宽度：竖屏短剧的窗口只有 400 来像素，底部控制条要换两行。
    @State private var viewWidth: CGFloat = 0
    /// 浮层高度：右侧面板高度跟着它走，矮窗口里别被上下切掉。
    @State private var viewHeight: CGFloat = 0
    /// 弹幕面板：手动搜索 / 关键词输入。
    @State private var danmakuSearchOpen = false
    @State private var danmakuSearchTitle = ""
    @State private var danmakuSearchEpisode = ""
    @State private var danmakuSearchYear = ""
    @State private var danmakuKeyword = ""

    /// 盘内菜单的鼠标坐标：mpv 的 `discnav` 要 0..1 相对**视频画面**，
    /// 不是整个窗口。窗口比例和视频不一样时有黑边，直接除窗口宽高会点偏。
    private func discPoint(_ point: CGPoint) -> (Double, Double) {
        let w = max(1, viewWidth)
        let h = max(1, viewHeight)
        let aspect: CGFloat
        switch session.aspect {
            case .fill, .stretch:
                // panscan / 拉伸是铺满窗口，没有黑边。
                aspect = w / h
            case .ratio16x9:
                aspect = 16.0 / 9.0
            case .ratio4x3:
                aspect = 4.0 / 3.0
            default:
                let video = CGFloat(session.videoAspect)
                aspect = video > 0.05 ? video : 16.0 / 9.0
        }

        var shownW = w
        var shownH = w / aspect
        if shownH > h {
            shownH = h
            shownW = h * aspect
        }

        let ox = (w - shownW) / 2
        let oy = (h - shownH) / 2
        let x = min(1, max(0, (point.x - ox) / shownW))
        let y = min(1, max(0, (point.y - oy) / shownH))
        return (Double(x), Double(y))
    }

    var body: some View {
        ZStack {
            // 点画面：单击暂停、双击全屏；鼠标一动把控制条叫回来。
            // 打开阶段黑底不吞点击，但单击也不要切暂停（只是把窗口选中 / 拖动）；
            // 双击按 macOS 习惯最大化 / 还原——进全屏会把左上角三个圆点收掉。
            Color.clear
                .contentShape(Rectangle())
                .onTapGesture(count: 2) {
                    // 盘内菜单里双击就是连点两次按钮，别顺带切全屏。
                    if session.discMenuActive {
                        return
                    }
                    if session.loading || session.error != nil {
                        actions.zoom()
                    } else {
                        session.toggleFullscreen()
                    }
                }
                .onTapGesture { location in
                    // 盘内菜单在显示：点击归菜单按钮（discnav mouse-click），
                    // 不是「暂停」。菜单收起后才恢复单击暂停。
                    if session.discMenuActive {
                        let p = discPoint(location)
                        session.clickDiscMenu(x: p.0, y: p.1)
                        return
                    }
                    if !session.loading && session.error == nil {
                        session.togglePause()
                    }
                }
                .onContinuousHover { phase in
                    if case .active(let point) = phase {
                        if session.discMenuActive {
                            // 菜单按钮高亮跟着鼠标走，别再叫壳的控制条。
                            let p = discPoint(point)
                            session.moveDiscMenuMouse(x: p.0, y: p.1)
                        } else {
                            session.showChrome()
                        }
                    }
                }

            // 无标题栏，顶栏那块按住拖窗口；打开 / 打开失败时双击同样是最大化。
            // 盘内菜单期间整块画面都归菜单：不做拖拽、不拦点击，菜单按钮顶上去了
            // 也能点到（Windows 那边同样处理）。
            if !session.discMenuActive {
                VStack(spacing: 0) {
                    PlayerDragArea(action: actions.beginDrag,
                                   onDoubleClick: {
                                       if session.loading || session.error != nil {
                                           actions.zoom()
                                       } else {
                                           actions.toggleFullscreen()
                                       }
                                   })
                        .frame(height: 30)
                    Spacer(minLength: 0)
                }
            }

            // 打开 / 切集 / 打开失败：浮层是透明的，视频还没出画时下面就是桌面。
            // 先铺一层不透明的黑，首帧到了再淡出（loading = false）；
            // 错误面板也压在黑底上，不能把桌面透出来。
            if session.loading || session.error != nil {
                Color.black
                    .ignoresSafeArea()
                    .allowsHitTesting(false)
                    .transition(.opacity)
            }

            if session.loading {
                loadingPanel
                    .allowsHitTesting(false)
                    .transition(.opacity)
            }

            if let error = session.error {
                errorPanel(error)
            }

            // 盘内菜单期间只留盘自己的界面：片名 / 置顶 / 截图 / 选集按钮都收掉。
            if !session.loading && session.error == nil && !session.discMenuActive
                && (session.chromeVisible || session.panel != .none) {
                topBar
                    .frame(maxHeight: .infinity, alignment: .top)
                    // 控制条藏起来时不能拦点击：透明度 0 的视图仍然参与命中测试，
                    // 会把右上角（置顶按钮那块）的画面点击吞掉。
                    .allowsHitTesting(session.chromeVisible)
                rightActions
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
                    .padding(.trailing, 18)
            }

            // 红绿灯放在 topBar **之后**：topBar 顶部那条黑色渐变会盖住
            // 先画的东西，按钮被压暗（截图里三个点发灰发暗就是这个）。
            //
            // 盘内菜单期间也保留：红绿灯是窗口装饰，不是播放控件。菜单里想
            // 关窗 / 最大化，不能只剩 Esc。
            if session.isFullscreen == false {
                windowDots
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
            }

            if !session.loading && session.error == nil && session.chromeVisible {
                bottomBar
                    .frame(maxHeight: .infinity, alignment: .bottom)
            }

            if session.panel == .episodes && !session.discMenuActive {
                episodesPanel
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
                    .padding(.trailing, 74)
                    .padding(.vertical, panelInsetV)
            }

            if session.panel == .info && !session.discMenuActive {
                infoPanel
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
                    .padding(.trailing, 74)
                    .padding(.vertical, panelInsetV)
            }

            if session.panel == .subtitles && !session.discMenuActive {
                subtitlesPanel
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
                    .padding(.trailing, 74)
                    .padding(.vertical, panelInsetV)
            }

            if session.panel == .subtitleStyle && !session.discMenuActive {
                subtitleStylePanel
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
                    .padding(.trailing, 74)
                    .padding(.vertical, panelInsetV)
            }

            if session.panel == .danmakuArea && !session.discMenuActive {
                danmakuAreaPanel
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .trailing)
                    .padding(.trailing, 74)
                    .padding(.vertical, panelInsetV)
            }

            // 片尾区间到了浮出来，不自动跳，给用户自己决定。
            if session.showSkipOutro {
                skipOutroButton
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                    .padding(.trailing, 24)
                    .padding(.bottom, 118)
            }

            // 播放中缓冲：只显示一个小状态，画面和浮层都留着（打开阶段由黑底负责）。
            if session.buffering && !session.loading {
                bufferingPanel
            }

            if let toast = session.toast {
                toastView(toast)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    .padding(.bottom, 132)
            }
        }
        .animation(.easeOut(duration: 0.14), value: session.loading)
        .animation(.easeOut(duration: 0.18), value: session.buffering)
        .background(
            GeometryReader { proxy in
                Color.clear
                    .onAppear {
                        viewWidth = proxy.size.width
                        viewHeight = proxy.size.height
                    }
                    .onChange(of: proxy.size.width) { width in viewWidth = width }
                    .onChange(of: proxy.size.height) { height in viewHeight = height }
            }
        )
        // 播放窗是「无标题栏 + 内容满窗」，SwiftUI 默认会按标题栏留 28pt 安全区，
        // 结果窗口按钮和顶栏比 Windows 低一截。这里铺满整窗。
        .ignoresSafeArea()
        .onAppear { session.showChrome() }
    }

    // MARK: - 顶部

    private var topBar: some View {
        ZStack(alignment: .top) {
            LinearGradient(colors: [.black.opacity(0.6), .clear],
                           startPoint: .top, endPoint: .bottom)
                .frame(height: 100)
                .allowsHitTesting(false)

            Text(session.title)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(Color.white.opacity(0.95))
                .lineLimit(1)
                .truncationMode(.tail)
                .frame(maxWidth: 560)
                .padding(.top, 14)
                .allowsHitTesting(false)
        }
        .overlay(alignment: .topTrailing) {
            HStack(spacing: 6) {
                // 缓冲 / 下载速度（和 Windows 的 SpeedText 一样，0.05 MB/s 以下不显示）。
                if session.cacheSpeed / 1024 / 1024 >= 0.05 {
                    Text(String(format: "%.1f MB/s", session.cacheSpeed / 1024 / 1024))
                        .font(.system(size: 11.5, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(Color.white.opacity(0.92))
                        .padding(.horizontal, 7)
                        .padding(.vertical, 3)
                        .background(Color.black.opacity(0.4),
                                    in: RoundedRectangle(cornerRadius: 5))
                }

                if abs(session.speed - 1) > 0.01 {
                    Text(speedLabel(session.speed))
                        .font(.system(size: 11.5, weight: .semibold))
                        .monospacedDigit()
                        .foregroundStyle(Color.white.opacity(0.92))
                        .padding(.horizontal, 7)
                        .padding(.vertical, 3)
                        .background(Color.black.opacity(0.4),
                                    in: RoundedRectangle(cornerRadius: 5))
                }

                if session.muted {
                    Image(systemName: "speaker.slash.fill")
                        .font(.system(size: 11))
                        .foregroundStyle(Color.white.opacity(0.92))
                        .padding(.horizontal, 7)
                        .padding(.vertical, 4)
                        .background(Color.black.opacity(0.4),
                                    in: RoundedRectangle(cornerRadius: 5))
                }

                // 窗口置顶（播放页的图钉）：置顶后切到别的 App 也盖在上面。
                // 这个要能点，所以放在 allowsHitTesting(false) 之外。
                Button {
                    session.toggleAlwaysOnTop()
                } label: {
                    Image(systemName: session.isAlwaysOnTop ? "pin.fill" : "pin")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(session.isAlwaysOnTop
                                         ? Theme.accent
                                         : Color.white.opacity(0.92))
                        .frame(width: 26, height: 22)
                        .background(Color.black.opacity(0.4),
                                    in: RoundedRectangle(cornerRadius: 5))
                }
                .buttonStyle(.plain)
                .help(session.isAlwaysOnTop ? "取消置顶" : "窗口置顶")
            }
            .padding(.top, 13)
            .padding(.trailing, 18)
        }
        .opacity(session.chromeVisible ? 1 : 0)
        .animation(.easeOut(duration: 0.15), value: session.chromeVisible)
    }

    private var windowDots: some View {
        HStack(spacing: 8) {
            PlayerDot(color: Color(hex: 0xFF5F57), glyph: "xmark") { actions.close() }
            PlayerDot(color: Color(hex: 0xFEBC2E), glyph: "minus") { actions.minimize() }
            PlayerDot(color: Color(hex: 0x28C840), glyph: "plus") { actions.zoom() }
        }
        .padding(.leading, 18)
        .padding(.top, 14)
    }

    private var rightActions: some View {
        VStack(spacing: 8) {
            PlayerCircleButton(icon: "camera", tip: "截图") {
                session.screenshot()
            }
            if session.playlist.count > 1 {
                PlayerCircleButton(icon: "list.bullet.rectangle",
                                   tip: session.isDisc ? "标题" : "选集",
                                   active: session.panel == .episodes) {
                    session.togglePanel(.episodes)
                }
            }
        }
        .opacity(session.chromeVisible || session.panel != .none ? 1 : 0)
        .animation(.easeOut(duration: 0.15), value: session.chromeVisible)
    }

    // MARK: - 底部

    private var bottomBar: some View {
        VStack(alignment: .leading, spacing: 10) {
            if !session.chips.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 7) {
                        ForEach(session.chips, id: \.self) { chip in
                            Text(chip)
                                .font(.system(size: 11.5))
                                .foregroundStyle(Color.white.opacity(0.9))
                                .padding(.horizontal, 7)
                                .padding(.vertical, 3)
                                .background(Color.black.opacity(0.4),
                                            in: RoundedRectangle(cornerRadius: 4))
                                .allowsHitTesting(false)
                        }
                    }
                }
            }

            if isCompact {
                // 竖屏窗口：只留传输 + 进度 + 「更多」，其余工具在更多菜单里。
                HStack(spacing: 6) {
                    playRow
                    moreMenu
                }
            } else {
                HStack(spacing: 6) {
                    playRow
                    toolsRow
                        .layoutPriority(1)
                }
            }
        }
        .padding(.horizontal, 24)
        .padding(.bottom, 18)
        .padding(.top, 60)
        .background(alignment: .bottom) {
            LinearGradient(colors: [.clear, .black.opacity(0.5), .black.opacity(0.9)],
                           startPoint: .top, endPoint: .bottom)
                .allowsHitTesting(false)
        }
        .opacity(session.chromeVisible ? 1 : 0)
        .animation(.easeOut(duration: 0.15), value: session.chromeVisible)
    }

    private var isCompact: Bool { viewWidth > 0 && viewWidth < 640 }

    // MARK: - 右侧面板尺寸
    //
    // 竖屏短剧的窗口只有 380～420 宽，固定 380 宽 + 右边 74 的留白会把面板左边切掉。
    // 宽度按窗口收窄（最窄 280），高度按窗口限高（最矮 200，列表自己滚动）。

    private var panelWidth: CGFloat {
        min(380, max(280, viewWidth - 74 - 12))
    }

    private var panelInsetV: CGFloat { viewHeight >= 640 ? 40 : 16 }

    private var panelMaxHeight: CGFloat {
        max(200, min(580, viewHeight - panelInsetV * 2))
    }

    /// 面板窄的时候缩略图跟着缩，别把标题 / 时长挤没。
    private var thumbWidth: CGFloat { panelWidth < 340 ? 100 : 132 }
    private var thumbHeight: CGFloat { (thumbWidth * 74 / 132).rounded() }

    private var playRow: some View {
        HStack(spacing: 6) {
            PlayerBarButton(icon: "backward.end.fill", size: 13) {
                session.previousEpisode()
            }
            .help("上一集（PageUp）")

            PlayerBarButton(icon: session.paused ? "play.fill" : "pause.fill", size: 16) {
                session.togglePause()
            }
            .help("播放 / 暂停（空格）")

            PlayerBarButton(icon: "forward.end.fill", size: 13) {
                session.nextEpisode()
            }
            .help("下一集（PageDown）")

            Text(timeText(session.seekPosition))
                .font(.system(size: 12.5))
                .monospacedDigit()
                .foregroundStyle(Color.white.opacity(0.9))
                .frame(width: 56, alignment: .leading)
                .padding(.leading, 4)

            seekBar

            Text(timeText(session.duration))
                .font(.system(size: 12.5))
                .monospacedDigit()
                .foregroundStyle(Color.white.opacity(0.7))
                .frame(width: 66, alignment: .leading)
        }
    }

    /// 三层进度条：已观看（主色）/ 已缓冲（亮白）/ 未观看（暗白）。
    /// 用自绘而不是 Slider，才能把缓存那一段单独染色；拖动和点击都还行。
    private var seekBar: some View {
        GeometryReader { proxy in
            let width = max(1, proxy.size.width)
            let total = max(1, session.duration)
            let played = min(max(session.isScrubbing ? session.seekPosition : session.position,
                                 0), total)
            let buffered = min(max(session.bufferedPosition, played), total)
            let playedWidth = width * played / total
            let bufferedWidth = width * buffered / total

            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(0.22))
                    .frame(height: 4)

                Capsule()
                    .fill(Color.white.opacity(0.55))
                    .frame(width: bufferedWidth, height: 4)

                Capsule()
                    .fill(Theme.accent)
                    .frame(width: playedWidth, height: 4)

                Circle()
                    .fill(Color.white)
                    .frame(width: session.isScrubbing ? 11 : 9,
                           height: session.isScrubbing ? 11 : 9)
                    .shadow(color: .black.opacity(0.35), radius: 2, y: 1)
                    .position(x: min(max(playedWidth, 5), width - 5), y: 9)
            }
            .frame(height: 18)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { value in
                        if !session.isScrubbing {
                            session.setScrubbing(true)
                        }
                        let ratio = Double(value.location.x / width)
                        session.seekPosition = min(max(ratio, 0), 1) * total
                    }
                    .onEnded { _ in
                        session.setScrubbing(false)
                    }
            )
        }
        .frame(height: 18)
    }

    private var toolsRow: some View {
        HStack(spacing: 6) {
            PlayerBarButton(icon: session.muted ? "speaker.slash.fill" : "speaker.wave.2.fill",
                            size: 13) {
                session.toggleMute()
            }
            .help("静音（M）")

            Slider(value: Binding(get: { session.volume },
                                  set: { session.setVolume($0) }),
                   in: 0...100)
                .frame(width: 84)
                .tint(.white)
                .controlSize(.small)

            audioMenu
            subtitleMenu
            if session.danmakuSettings.enabled {
                danmakuButton
            }
            speedMenu

            PlayerBarButton(icon: session.isFullscreen
                                ? "arrow.down.right.and.arrow.up.left"
                                : "arrow.up.left.and.arrow.down.right",
                            size: 13) {
                session.toggleFullscreen()
            }
            .help("全屏（F / 双击画面）")

            moreMenu
        }
    }

    // MARK: - 菜单

    private var skipOutroButton: some View {
        Button {
            session.skipOutro()
        } label: {
            HStack(spacing: 6) {
                Image(systemName: "forward.end.fill")
                    .font(.system(size: 11))
                Text("跳过片尾")
                    .font(.system(size: 12.5, weight: .medium))
            }
            .foregroundStyle(Color.white.opacity(0.95))
            .padding(.horizontal, 14)
            .padding(.vertical, 8)
            .background(Color.black.opacity(0.62),
                        in: RoundedRectangle(cornerRadius: 8))
            .overlay {
                RoundedRectangle(cornerRadius: 8)
                    .stroke(Color.white.opacity(0.18), lineWidth: 1)
            }
        }
        .buttonStyle(.plain)
        .help("直接接下一集")
    }

    @ViewBuilder
    private var audioMenuItems: some View {
        if session.audioTracks.isEmpty {
            Text("没有音轨信息")
        }
        ForEach(session.audioTracks) { track in
            Button {
                session.selectAudio(track.id)
            } label: {
                if session.selectedAudioId == track.id {
                    Label(trackLabel(track), systemImage: "checkmark")
                } else {
                    Text(trackLabel(track))
                }
            }
        }
    }

    private var audioMenu: some View {
        Menu {
            audioMenuItems
        } label: {
            PlayerMenuIcon(icon: "waveform")
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .fixedSize()
        .help("音轨")
    }

    @ViewBuilder
    private var subtitleMenuItems: some View {
        Button {
            session.selectSubtitle(0)
        } label: {
            if session.selectedSubtitleId == 0 {
                Label("关闭字幕", systemImage: "checkmark")
            } else {
                Text("关闭字幕")
            }
        }

        if session.subtitleTracks.isEmpty {
            Divider()
            Text("没有字幕轨")
        } else {
            Divider()
            ForEach(session.subtitleTracks) { track in
                Button {
                    session.selectSubtitle(track.id)
                } label: {
                    if session.selectedSubtitleId == track.id {
                        Label(trackLabel(track), systemImage: "checkmark")
                    } else {
                        Text(trackLabel(track))
                    }
                }
            }

            // 辅字幕（双语）：和主字幕同时显示，字号小一档。
            // 同一轨不能选两次，所以列表里剔掉主字幕那条。
            Divider()
            Menu("辅字幕") {
                Button {
                    session.selectSecondarySubtitle(0)
                } label: {
                    if session.selectedSecondarySubtitleId == 0 {
                        Label("关闭辅字幕", systemImage: "checkmark")
                    } else {
                        Text("关闭辅字幕")
                    }
                }

                if secondarySubtitleCandidates.isEmpty {
                    Divider()
                    Text("没有其它字幕轨")
                } else {
                    Divider()
                    ForEach(secondarySubtitleCandidates) { track in
                        Button {
                            session.selectSecondarySubtitle(track.id)
                        } label: {
                            if session.selectedSecondarySubtitleId == track.id {
                                Label(trackLabel(track), systemImage: "checkmark")
                            } else {
                                Text(trackLabel(track))
                            }
                        }
                    }
                }
            }
        }

        // 字号 / 位置：播放中随时调，改完立刻生效。
        Divider()
        Button("字幕样式…") { session.togglePanel(.subtitleStyle) }
    }

    /// 能当辅字幕的轨道：除主字幕那条之外的都行（同一轨会叠两层）。
    private var secondarySubtitleCandidates: [PlayerTrack] {
        session.subtitleTracks.filter { $0.id != session.selectedSubtitleId }
    }

    private var subtitleMenu: some View {
        Menu {
            subtitleMenuItems
        } label: {
            PlayerMenuIcon(icon: "captions.bubble")
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .fixedSize()
        .help("字幕")
    }

    /// 弹幕开关：就在字幕后面，点一下切换。
    /// 放在「更多」里要展开两层菜单，看片时太麻烦。
    /// 用文字「弹」而不是气泡图标：图标和字幕的 `captions.bubble` 太像。
    private var danmakuButton: some View {
        Button {
            toggleDanmakuFromControls()
        } label: {
            PlayerMenuIcon(text: "弹", active: session.danmakuEnabled)
        }
        .buttonStyle(.plain)
        .help(session.danmakuEnabled ? "弹幕：开" : "弹幕：关")
    }

    /// 关→开顺手弹出区域面板让用户边看边调；开→关只关弹幕。
    /// 在按钮闭包里现读状态，别在视图构造时把 `danmakuEnabled` 捕获成旧值。
    private func toggleDanmakuFromControls() {
        let enabling = !session.danmakuEnabled
        session.setDanmaku(enabled: enabling)
        guard enabling else { return }
        // 面板已经是弹幕设置时保持打开，别被 togglePanel 反手关掉。
        if session.panel != .danmakuArea {
            session.togglePanel(.danmakuArea)
        }
    }

    @ViewBuilder
    private var speedMenuItems: some View {
        ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { speed in
            Button {
                session.setSpeed(speed)
            } label: {
                if abs(session.speed - speed) < 0.01 {
                    Label(speedLabel(speed), systemImage: "checkmark")
                } else {
                    Text(speedLabel(speed))
                }
            }
        }
    }

    private var speedMenu: some View {
        Menu {
            speedMenuItems
        } label: {
            Text(speedLabel(session.speed))
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(Color.white.opacity(0.9))
                .frame(width: 34, height: 26)
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .fixedSize()
        .help("播放速度")
    }

    private var moreMenu: some View {
        Menu {
            Button("上一集") { session.previousEpisode() }
            Button("下一集") { session.nextEpisode() }
            Divider()

            Menu("画面比例（\(session.aspect.label)）") {
                ForEach(PlayerAspect.allCases) { mode in
                    Button {
                        session.setAspect(mode)
                    } label: {
                        if session.aspect == mode {
                            Label(mode.label, systemImage: "checkmark")
                        } else {
                            Text(mode.label)
                        }
                    }
                }
            }

            Menu("音频输出（\(session.audioOutputLabel)）") {
                if session.audioDevices.isEmpty {
                    Text("还没读到音频设备，稍后再试")
                }

                ForEach(session.audioDevices) { device in
                    let label = device.name == "auto" ? "系统默认（自动选择）" : device.label
                    Button {
                        session.setAudioDevice(device.name)
                    } label: {
                        if session.audioDevice == device.name {
                            Label(label, systemImage: "checkmark")
                        } else {
                            Text(label)
                        }
                    }
                }

                Divider()
                Button(session.audioPassthrough ? "音频直通：开" : "音频直通：关") {
                    session.toggleAudioPassthrough()
                }
                Button(session.hdrPassthrough ? "HDR 直通：开" : "HDR 直通：关") {
                    session.toggleHdrPassthrough()
                }
            }

            Menu("HDR 亮度参考（\(session.hdrPeakLabel)）") {
                Button {
                    session.setHdrPeakNits(0)
                } label: {
                    if session.hdrPeakNits == 0 {
                        Label("自动（100 nit）", systemImage: "checkmark")
                    } else {
                        Text("自动（100 nit）")
                    }
                }
                Divider()
                ForEach([60, 80, 100, 120, 150, 180, 200], id: \.self) { nits in
                    Button {
                        session.setHdrPeakNits(nits)
                    } label: {
                        if session.hdrPeakNits == nits {
                            Label("\(nits) nit", systemImage: "checkmark")
                        } else {
                            Text("\(nits) nit")
                        }
                    }
                }
            }

            Menu(session.sleepLabel.map { "定时关闭（\($0)）" } ?? "定时关闭") {
                Button("不定时") { session.cancelSleep() }
                Divider()
                Button("15 分钟后") { session.setSleep(minutes: 15) }
                Button("30 分钟后") { session.setSleep(minutes: 30) }
                Button("45 分钟后") { session.setSleep(minutes: 45) }
                Button("60 分钟后") { session.setSleep(minutes: 60) }
                Button("90 分钟后") { session.setSleep(minutes: 90) }
                Divider()
                Button("本集结束后") { session.setSleepEndOfEpisode() }
            }

            Divider()

            if let intro = session.markers.introEnd {
                Button("清除片头标记（\(timeText(intro))）") { session.clearIntro() }
            } else {
                Button("把当前位置设为片头结束") { session.markIntroEnd() }
            }
            if let outro = session.markers.outroStart {
                Button("清除片尾标记（\(timeText(outro))）") { session.clearOutro() }
            } else {
                Button("把当前位置设为片尾开始") { session.markOutroStart() }
            }
            if !session.markers.isEmpty {
                Button("清除本剧全部标记") { session.clearMarkers() }
            }

            Divider()
            Button("搜索字幕…") { session.openSubtitleSearch() }
            Button("字幕样式…") { session.togglePanel(.subtitleStyle) }
            if session.danmakuSettings.enabled {
                Button("弹幕设置（\(areaLabel)）…") { session.togglePanel(.danmakuArea) }
            }

            if isCompact {
                // 窄窗口控制条上放不下的工具，收到这里。
                Divider()
                Button(session.muted ? "取消静音" : "静音") { session.toggleMute() }
                Button("音量 +10") { session.setVolume(session.volume + 10) }
                Button("音量 −10") { session.setVolume(session.volume - 10) }
                Menu("音轨") { audioMenuItems }
                Menu("字幕") { subtitleMenuItems }
                if session.danmakuSettings.enabled {
                    Button(session.danmakuEnabled ? "弹幕：开" : "弹幕：关") {
                        toggleDanmakuFromControls()
                    }
                    Button("弹幕设置（\(areaLabel)）…") { session.togglePanel(.danmakuArea) }
                }
                Menu("倍速") { speedMenuItems }
            }

            Button("媒体信息") { session.togglePanel(.info) }
            Button("截图") { session.screenshot() }
            Button(session.isFullscreen ? "退出全屏" : "全屏") {
                session.toggleFullscreen()
            }
            Divider()
            Button("关闭") { actions.close() }
        } label: {
            PlayerMenuIcon(icon: "ellipsis")
        }
        .menuStyle(.borderlessButton)
        .menuIndicator(.hidden)
        .fixedSize()
        .help("更多")
    }

    private func trackLabel(_ track: PlayerTrack) -> String {
        track.detail.isEmpty ? track.name : "\(track.name)（\(track.detail)）"
    }

    private func speedLabel(_ speed: Double) -> String {
        "\(speed == speed.rounded() ? String(Int(speed)) : String(format: "%.2g", speed))×"
    }

    private func timeText(_ seconds: Double) -> String {
        let total = Int(max(0, seconds))
        if total >= 3600 {
            return String(format: "%d:%02d:%02d", total / 3600, (total % 3600) / 60, total % 60)
        }
        return String(format: "%02d:%02d", total / 60, total % 60)
    }

    // MARK: - 选集 / 媒体信息

    private var subtitlesPanel: some View {
        VStack(spacing: 0) {
            HStack {
                Text("字幕搜索")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Spacer()
                if session.subtitleSearching {
                    ProgressView()
                        .controlSize(.small)
                } else if !session.subtitleResults.isEmpty {
                    Text("\(session.subtitleResults.count) 条")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)
                }
                Button {
                    session.panel = .none
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.faint)
                }
                .buttonStyle(.plain)
                .padding(.leading, 8)
            }
            .padding(.horizontal, 14)
            .padding(.top, 12)
            .padding(.bottom, 8)

            if let error = session.subtitleError {
                Text(error)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Color(hex: 0xFF6B6B))
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 18)
                    .padding(.vertical, 24)
            } else if session.subtitleSearching {
                Text("正在搜索…")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .padding(.vertical, 30)
            } else if session.subtitleResults.isEmpty {
                Text("没有结果")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .padding(.vertical, 30)
            } else {
                ScrollView {
                    LazyVStack(spacing: 6) {
                        ForEach(session.subtitleResults) { result in
                            Button {
                                session.applySubtitle(result)
                            } label: {
                                VStack(alignment: .leading, spacing: 5) {
                                    Text(result.languageLabel)
                                        .font(.system(size: 13.5, weight: .semibold))
                                        .foregroundStyle(Theme.text)
                                    Text(result.detail)
                                        .font(.system(size: 11.5))
                                        .foregroundStyle(Theme.faint)
                                        .lineLimit(2)
                                        .multilineTextAlignment(.leading)
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 9)
                                .background(Color.white.opacity(0.05),
                                            in: RoundedRectangle(cornerRadius: 7))
                            }
                            .buttonStyle(.plain)
                        }
                    }
                    .padding(.horizontal, 8)
                    .padding(.bottom, 10)
                }
            }
        }
        .frame(width: panelWidth)
        .frame(maxHeight: panelMaxHeight)
        .background(Theme.onImagePanelBg,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay {
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Color.white.opacity(0.15), lineWidth: 1)
        }
    }

    /// 字幕样式：字号 / 位置边看边调，改完立刻生效并写回设置。
    private var subtitleStylePanel: some View {
        VStack(spacing: 0) {
            HStack {
                Text("字幕样式")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Spacer()
                Button {
                    session.panel = .none
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.faint)
                }
                .buttonStyle(.plain)
                .padding(.leading, 8)
            }
            .padding(.horizontal, 14)
            .padding(.top, 12)
            .padding(.bottom, 8)

            VStack(alignment: .leading, spacing: 16) {
                subtitleStyleSlider(
                    title: "主字幕字号",
                    value: Binding(get: { session.subtitleScale },
                                   set: { session.setSubtitleScale($0, persistOverride: true) }),
                    range: 0.6...1.6, step: 0.05,
                    valueText: "\(Int((session.subtitleScale * 100).rounded()))%")

                subtitleStyleSlider(
                    title: "主字幕位置",
                    value: Binding(get: { session.subtitlePosition },
                                   set: { session.setSubtitlePosition($0, persistOverride: true) }),
                    range: 0...100, step: 1,
                    valueText: "\(Int(session.subtitlePosition.rounded()))")

                Divider().overlay(Color.white.opacity(0.12))

                subtitleStyleSlider(
                    title: "辅字幕字号",
                    value: Binding(get: { session.secondarySubtitleRatio },
                                   set: { session.setSecondarySubtitleRatio($0, persistOverride: true) }),
                    range: 0.4...1.2, step: 0.05,
                    valueText: "\(Int((session.secondarySubtitleRatio * 100).rounded()))%")

                subtitleStyleSlider(
                    title: "辅字幕位置",
                    value: Binding(get: { session.secondarySubtitlePosition },
                                   set: { session.setSecondarySubtitlePosition($0, persistOverride: true) }),
                    range: 0...100, step: 1,
                    valueText: "\(Int(session.secondarySubtitlePosition.rounded()))")

                Text("位置 0 在最上、100 在底部（默认）；主字幕默认 100，辅字幕默认 90。辅字幕字号是相对主字幕的比例。")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: false, vertical: true)

                HStack {
                    Spacer()
                    Button("恢复默认") { session.resetSubtitleStyle() }
                        .buttonStyle(.plain)
                        .font(.system(size: 12.5))
                        .foregroundStyle(Theme.accentInk)
                }
            }
            .padding(.horizontal, 14)
            .padding(.bottom, 14)
        }
        .frame(width: panelWidth)
        .background(Theme.onImagePanelBg,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay {
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Color.white.opacity(0.15), lineWidth: 1)
        }
    }

    private func subtitleStyleSlider(title: String, value: Binding<Double>,
                                     range: ClosedRange<Double>, step: Double,
                                     valueText: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(title)
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(Theme.text)
                Spacer()
                Text(valueText)
                    .font(.system(size: 11.5, design: .monospaced))
                    .foregroundStyle(Theme.faint)
            }
            ThemedSlider(value: value, in: range, step: step, controlSize: .small)
        }
    }

    /// 弹幕面板：开关 / 源 / 搜索 / 导入 / 显示设置 / 关键词 / 关闭。
    /// 显示设置与设置页共用 `DanmakuDisplayEditor`；改任何一项只重排，不重新联网。
    private var danmakuAreaPanel: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Text("弹幕")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Spacer()
                Toggle("", isOn: Binding(
                    get: { session.danmakuItemEnabled },
                    set: { session.setDanmaku(enabled: $0) }))
                    .labelsHidden()
                    .toggleStyle(DvSwitchStyle())
                    .controlSize(.mini)
                Button {
                    session.panel = .none
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.faint)
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 14)
            .padding(.top, 12)
            .padding(.bottom, 8)

            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    Text("\(session.danmakuSettings.activeSourceName) · 按「剧名 + 集号」匹配")
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.faint)

                    if let status = session.danmakuStatus {
                        Text(status)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.faint)
                            .fixedSize(horizontal: false, vertical: true)
                    }

                    HStack(spacing: 8) {
                        Button("导入本地文件…") { importDanmakuFile() }
                            .buttonStyle(.plain)
                            .font(.system(size: 11.5))
                            .padding(.horizontal, 9)
                            .padding(.vertical, 5)
                            .background(RoundedRectangle(cornerRadius: 6)
                                .fill(Color.white.opacity(0.07)))
                            .foregroundStyle(Theme.accentInk)
                        Spacer()
                        Menu {
                            ForEach(session.danmakuSettings.sources) { source in
                                Button {
                                    var next = session.danmakuSettings
                                    next.sourceUrl = source.url
                                    session.updateDanmakuSettings(next)
                                } label: {
                                    if source.url == session.danmakuSettings.activeSourceUrl {
                                        Label(source.name, systemImage: "checkmark")
                                    } else {
                                        Text(source.name)
                                    }
                                }
                            }
                        } label: {
                            Text("源：\(session.danmakuSettings.activeSourceName)")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.text)
                        }
                        .menuStyle(.borderlessButton)
                        .menuIndicator(.hidden)
                        .fixedSize()
                    }

                    Divider().overlay(Theme.line)

                    Button(danmakuSearchOpen ? "收起搜索" : "手动搜索…") {
                        danmakuSearchOpen.toggle()
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.accentInk)

                    if danmakuSearchOpen {
                        HStack(spacing: 6) {
                            TextField("片名", text: $danmakuSearchTitle)
                                .textFieldStyle(.roundedBorder)
                                .font(.system(size: 11.5))
                            TextField("集", text: $danmakuSearchEpisode)
                                .textFieldStyle(.roundedBorder)
                                .font(.system(size: 11.5))
                                .frame(width: 42)
                            TextField("年", text: $danmakuSearchYear)
                                .textFieldStyle(.roundedBorder)
                                .font(.system(size: 11.5))
                                .frame(width: 50)
                            Button("搜索") {
                                session.searchDanmaku(
                                    title: danmakuSearchTitle.trimmingCharacters(
                                        in: .whitespacesAndNewlines),
                                    episode: Int(danmakuSearchEpisode),
                                    year: Int(danmakuSearchYear))
                            }
                            .buttonStyle(.plain)
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.accentInk)
                            .disabled(session.danmakuSearching
                                      || danmakuSearchTitle.trimmingCharacters(
                                        in: .whitespacesAndNewlines).isEmpty)
                        }
                        if session.danmakuSearching {
                            Text("搜索中…")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                        }
                        if let error = session.danmakuSearchError {
                            Text(error)
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        ForEach(Array(session.danmakuSearchResults.enumerated()),
                                id: \.offset) { _, result in
                            Button {
                                session.loadDanmakuResult(result)
                                danmakuSearchOpen = false
                            } label: {
                                VStack(alignment: .leading, spacing: 1) {
                                    Text(result.animeTitle
                                         + (result.year.map { " · \($0)" } ?? ""))
                                        .font(.system(size: 11.5))
                                        .foregroundStyle(Theme.text)
                                        .lineLimit(1)
                                    if !result.episodeTitle.isEmpty {
                                        Text(result.episodeTitle)
                                            .font(.system(size: 10.5))
                                            .foregroundStyle(Theme.faint)
                                            .lineLimit(1)
                                    }
                                }
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .contentShape(Rectangle())
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    Divider().overlay(Theme.line)

                    DanmakuDisplayEditor(settings: session.danmakuSettings) { next in
                        session.updateDanmakuSettings(next)
                    }

                    Divider().overlay(Theme.line)

                    HStack {
                        Text("过滤关键词")
                            .font(.system(size: 11.5))
                            .foregroundStyle(Theme.text)
                        Spacer()
                        Text("\(session.danmakuSettings.blockKeywords.count) 个")
                            .font(.system(size: 10.5))
                            .foregroundStyle(Theme.faint)
                    }
                    HStack(spacing: 6) {
                        TextField("要屏蔽的词", text: $danmakuKeyword)
                            .textFieldStyle(.roundedBorder)
                            .font(.system(size: 11.5))
                        Button("添加") {
                            let next = session.danmakuSettings.addingKeyword(danmakuKeyword)
                            if next != session.danmakuSettings {
                                session.updateDanmakuSettings(next)
                            }
                            danmakuKeyword = ""
                        }
                        .buttonStyle(.plain)
                        .font(.system(size: 11.5))
                        .foregroundStyle(Theme.accentInk)
                    }
                    if !session.danmakuSettings.blockKeywords.isEmpty {
                        ScrollView(.horizontal, showsIndicators: false) {
                            HStack(spacing: 6) {
                                ForEach(session.danmakuSettings.blockKeywords, id: \.self) { word in
                                    Button {
                                        var next = session.danmakuSettings
                                        next.blockKeywords.removeAll { $0 == word }
                                        session.updateDanmakuSettings(next)
                                    } label: {
                                        HStack(spacing: 4) {
                                            Text(word)
                                            Text("×")
                                        }
                                        .font(.system(size: 10.5))
                                        .foregroundStyle(Theme.text)
                                        .padding(.horizontal, 7)
                                        .padding(.vertical, 3)
                                        .background(RoundedRectangle(cornerRadius: 6)
                                            .fill(Color.white.opacity(0.06)))
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, 14)
                .padding(.bottom, 14)
            }
            .frame(maxHeight: 480)
        }
        .frame(width: panelWidth)
        .background(Theme.onImagePanelBg,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay {
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Color.white.opacity(0.15), lineWidth: 1)
        }
    }

    /// 导入本地弹幕：先看文件大小上限，再交给会话解析（xml / json / ass）。
    private func importDanmakuFile() {
        let panel = NSOpenPanel()
        panel.allowedFileTypes = ["xml", "json", "ass", "ssa"]
        panel.allowsMultipleSelection = false
        panel.canChooseDirectories = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            guard size <= DanmakuImport.maxBytes else {
                session.toast("文件超过 20 MB，未导入")
                return
            }
            let data = try Data(contentsOf: url)
            session.importDanmaku(fileName: url.lastPathComponent, data: data)
        } catch {
            session.toast("读不到这个文件：\(error.localizedDescription)")
        }
    }

    private func areaPresetLabel(_ value: Int) -> String {
        switch value {
        case 100: return "全屏"
        case 75: return "3/4 屏"
        case 50: return "半屏"
        case 25: return "1/4 屏"
        default: return "自定义 \(value)%"
        }
    }

    /// 「更多」菜单里显示当前档：命中预设显示档名，否则显示自定义百分比。
    private var areaLabel: String {
        let area = session.danmakuSettings.areaPercent
        return [100, 75, 50, 25].contains(area) ? areaPresetLabel(area) : "自定义 \(area)%"
    }

    private var episodesPanel: some View {
        VStack(spacing: 0) {
            HStack {
                Text(session.isDisc ? "标题" : "选集")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Spacer()
                Text(session.isDisc
                     ? "\(session.playlist.count) 个标题"
                     : "\(session.playlist.count) 集")
                    .font(.system(size: 11.5))
                    .foregroundStyle(Theme.faint)
            }
            .padding(.horizontal, 14)
            .padding(.top, 12)
            .padding(.bottom, 8)

            if session.playlist.isEmpty {
                Text("正在读取选集…")
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .padding(.vertical, 30)
            } else {
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(spacing: 6) {
                            ForEach(session.playlist) { episode in
                                episodeRow(episode)
                                    .id(episode.id)
                            }
                        }
                        .padding(.horizontal, 8)
                        .padding(.bottom, 10)
                    }
                    .onAppear {
                        // 打开面板时直接落到正在播的那一集。
                        proxy.scrollTo(session.itemId, anchor: .center)
                    }
                    .onChange(of: session.itemId) { id in
                        withAnimation(.easeOut(duration: 0.2)) {
                            proxy.scrollTo(id, anchor: .center)
                        }
                    }
                }
            }
        }
        .frame(width: panelWidth)
        .frame(maxHeight: panelMaxHeight)
        .background(Theme.onImagePanelBg,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay {
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Color.white.opacity(0.15), lineWidth: 1)
        }
    }

    private func episodeRow(_ episode: PlayerEpisode) -> some View {
        let active = episode.id == session.itemId
        return Button {
            session.playEpisode(episode)
        } label: {
            HStack(spacing: 12) {
                ZStack(alignment: .topTrailing) {
                    PosterImage(path: episode.posterPath, title: episode.title)
                        .frame(width: thumbWidth, height: thumbHeight)
                        .clipShape(RoundedRectangle(cornerRadius: 7))

                    // 已看角标：和详情页选集卡同一条口径（Emby / 飞牛 watched 透传）。
                    if episode.watched {
                        HStack(spacing: 3) {
                            Image(systemName: "checkmark")
                                .font(.system(size: 9, weight: .bold))
                            Text("已看")
                                .font(.system(size: 10.5, weight: .semibold))
                        }
                        .foregroundStyle(Theme.successOnImage)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 3)
                        .background(Theme.onImageBadgeBg,
                                    in: RoundedRectangle(cornerRadius: Theme.radiusBadge))
                        .padding(4)
                    }
                }

                VStack(alignment: .leading, spacing: 5) {
                    Text(episode.badge)
                        .font(.system(size: 14.5, weight: .semibold))
                        .foregroundStyle(Theme.text)
                        .lineLimit(1)
                    if !episode.meta.isEmpty {
                        Text(episode.meta)
                            .font(.system(size: 12))
                            .foregroundStyle(Theme.faint)
                            .lineLimit(1)
                    }
                    Spacer(minLength: 0)
                }
                Spacer(minLength: 0)
            }
            .padding(6)
            .background(active ? Color.white.opacity(0.08) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 10))
            .overlay {
                if active {
                    RoundedRectangle(cornerRadius: 9)
                        .stroke(Theme.accent, lineWidth: 2)
                        .padding(-1)
                }
            }
            .contentShape(RoundedRectangle(cornerRadius: 10))
        }
        .buttonStyle(.plain)
    }

    private var infoPanel: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                Text("媒体信息")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundStyle(Theme.text)
                Spacer()
                Button {
                    session.panel = .none
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Theme.muted)
                }
                .buttonStyle(.plain)
            }
            .padding(.horizontal, 18)
            .padding(.top, 14)
            .padding(.bottom, 10)

            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    if let source = session.source {
                        infoSection("视频", lines: videoLines(source))
                    }
                    if let info = session.mediaInfo, !info.audios.isEmpty {
                        infoSection("音频 · \(info.audios.count) 条",
                                    lines: audioLines(info))
                    }
                    if let info = session.mediaInfo, !info.subtitles.isEmpty {
                        infoSection("字幕 · \(info.subtitles.count) 条",
                                    lines: subtitleLines(info))
                    }
                }
                .padding(.horizontal, 18)
                .padding(.bottom, 16)
            }
        }
        .frame(width: panelWidth)
        .frame(maxHeight: min(panelMaxHeight, 520))
        .background(Theme.onImagePanelBg,
                    in: RoundedRectangle(cornerRadius: Theme.radiusCard))
        .overlay {
            RoundedRectangle(cornerRadius: Theme.radiusCard)
                .stroke(Color.white.opacity(0.15), lineWidth: 1)
        }
    }

    private func infoSection(_ title: String, lines: [(String, String)]) -> some View {
        VStack(alignment: .leading, spacing: 7) {
            Text(title)
                .font(.system(size: 12.5, weight: .semibold))
                .foregroundStyle(Theme.muted)
            ForEach(Array(lines.enumerated()), id: \.offset) { _, line in
                HStack(alignment: .top, spacing: 12) {
                    Text(line.0)
                        .font(.system(size: 12))
                        .foregroundStyle(Theme.faint)
                        .frame(width: 72, alignment: .leading)
                    Text(line.1)
                        .font(.system(size: 12))
                        .foregroundStyle(Color.white.opacity(0.82))
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
    }

    private func videoLines(_ source: PlaySource) -> [(String, String)] {
        let video = session.mediaInfo?.video
        var lines: [(String, String)] = []
        lines.append(("编码", video?.codec ?? source.videoCodec ?? "--"))
        let size: String? = {
            guard let width = video?.width, let height = video?.height,
                  width > 0, height > 0 else { return nil }
            return "\(width)x\(height)"
        }()
        lines.append(("分辨率", video?.resolutionLabel ?? source.resolution ?? size ?? "--"))
        lines.append(("动态范围", video?.colorRange ?? source.colorRange ?? "SDR"))
        if source.dolbyVision || video?.dolbyVision == true {
            lines.append(("杜比视界", "是"))
        }
        if let fps = video?.frameRate, fps > 0 {
            lines.append(("帧率", "\(Int(fps.rounded())) FPS"))
        }
        if let bitRate = video?.bitRate, bitRate > 0 {
            lines.append(("码率", String(format: "%.1f Mbps", Double(bitRate) / 1_000_000)))
        }
        if let audio = video?.title, !audio.isEmpty {
            lines.append(("标题", audio))
        }
        return lines
    }

    private func audioLines(_ info: MediaInfo) -> [(String, String)] {
        info.audios.enumerated().map { index, audio in
            var parts: [String] = []
            if let language = audio.language, !language.isEmpty { parts.append(language) }
            if let codec = audio.codec, !codec.isEmpty { parts.append(codec) }
            if let channels = audio.channels, channels > 0 { parts.append("\(channels) ch") }
            if audio.isDefault == true { parts.append("默认") }
            let label = TrackPrefs.audioName(language: audio.language,
                                             title: audio.title,
                                             codec: audio.codec)
            let selected = session.selectedAudioId == session.audioTracks[safe: index]?.id
            return (label, (selected ? "✓ " : "") + parts.joined(separator: " · "))
        }
    }

    private func subtitleLines(_ info: MediaInfo) -> [(String, String)] {
        let labels = TrackPrefs.subtitleLabels(info.subtitles.map { subtitle in
            (language: subtitle.language, title: subtitle.title)
        })

        return info.subtitles.enumerated().map { index, subtitle in
            var parts: [String] = []
            if let codec = subtitle.codec, !codec.isEmpty { parts.append(codec) }
            if subtitle.isBitmap == true { parts.append("图形字幕") }
            if subtitle.isExternal == true { parts.append("外挂") }
            let label = labels[index]
            let selected = session.selectedSubtitleId == session.subtitleTracks[safe: index]?.id
            return (label, (selected ? "✓ " : "") + parts.joined(separator: " · "))
        }
    }

    // MARK: - 提示

    private var loadingPanel: some View {
        VStack(spacing: 11) {
            ProgressView()
                .controlSize(.regular)
                .tint(Color.white.opacity(0.85))

            Text(session.title)
                .font(.system(size: 22, weight: .semibold))
                .foregroundStyle(Color.white.opacity(0.9))
                .multilineTextAlignment(.center)
                .frame(maxWidth: 720)
            Text("正在打开…")
                .font(.system(size: 13.5))
                .foregroundStyle(Color.white.opacity(0.6))
        }
        .padding(28)
    }

    /// 播放中缓冲的小胶囊：有画面时只标记状态，不盖黑整窗。
    private var bufferingPanel: some View {
        HStack(spacing: 10) {
            ProgressView()
                .controlSize(.small)
                .tint(Color.white.opacity(0.9))
            Text("正在缓冲…")
                .font(.system(size: 13))
                .foregroundStyle(Color.white.opacity(0.92))
        }
        .padding(.horizontal, 18)
        .padding(.vertical, 12)
        .background(Color.black.opacity(0.62), in: Capsule())
        .overlay(Capsule().stroke(Color.white.opacity(0.12), lineWidth: 1))
        .allowsHitTesting(false)
        .transition(.opacity)
    }

    private func errorPanel(_ message: String) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("播放失败")
                .font(.system(size: 16, weight: .semibold))
                .foregroundStyle(Theme.danger)
            Text(message)
                .font(.system(size: 13))
                .foregroundStyle(Color.white.opacity(0.75))
                .fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 10) {
                Button("重试") { session.retry() }
                    .buttonStyle(.borderedProminent)
                Button("关闭") { actions.close() }
                    .buttonStyle(.bordered)
            }
            .padding(.top, 6)
        }
        .padding(24)
        .frame(maxWidth: 560, alignment: .leading)
        .background(Theme.surface, in: RoundedRectangle(cornerRadius: 14))
    }

    private func toastView(_ text: String) -> some View {
        Text(text)
            .font(.system(size: 13.5))
            .foregroundStyle(Color.white.opacity(0.95))
            .padding(.horizontal, 14)
            .padding(.vertical, 7)
            .background(Color.black.opacity(0.7), in: Capsule())
    }
}

// MARK: - 小控件

private struct PlayerDot: View {
    let color: Color
    let glyph: String
    let action: () -> Void

    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            Circle()
                .fill(color)
                .frame(width: 12, height: 12)
                .overlay {
                    if hovering {
                        Image(systemName: glyph)
                            .font(.system(size: 7, weight: .bold))
                            .foregroundStyle(Color.black.opacity(0.6))
                    }
                }
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
    }
}

private struct PlayerCircleButton: View {
    let icon: String
    var tip: String = ""
    var active: Bool = false
    let action: () -> Void

    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 15))
                .foregroundStyle(Color.white.opacity(0.9))
                .frame(width: 36, height: 36)
                .background(hovering || active ? Color.white.opacity(0.16) : Color.black.opacity(0.3),
                            in: Circle())
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
        .help(tip)
    }
}

private struct PlayerBarButton: View {
    let icon: String
    var size: CGFloat = 14
    let action: () -> Void

    @State private var hovering = false

    var body: some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: size))
                .foregroundStyle(Color.white.opacity(0.92))
                .frame(width: 30, height: 26)
                .background(hovering ? Color.white.opacity(0.14) : Color.clear,
                            in: RoundedRectangle(cornerRadius: 7))
        }
        .buttonStyle(.plain)
        .onHover { hovering = $0 }
    }
}

private struct PlayerMenuIcon: View {
    var icon: String = ""
    /// 文字按钮：弹幕用「弹」，和 Windows 一致，也和字幕的图标区分开。
    var text: String?
    /// 开关类按钮（弹幕）：打开时用强调色，一眼能看出状态。
    var active = false
    @State private var hovering = false

    var body: some View {
        label
            .foregroundStyle(active ? Theme.accent : Color.white.opacity(0.9))
            .frame(width: 30, height: 26)
            .background(hovering ? Color.white.opacity(0.14) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 7))
            .onHover { hovering = $0 }
    }

    @ViewBuilder
    private var label: some View {
        if let text {
            Text(text)
                .font(.system(size: 13, weight: .semibold))
        } else {
            Image(systemName: icon)
                .font(.system(size: 14))
        }
    }
}

/// 无标题栏的拖窗区：按住移动窗口，双击全屏。
private struct PlayerDragArea: NSViewRepresentable {
    /// 真正开始移动了才触发（点一下 / 双击不触发）。
    let action: () -> Void
    let onDoubleClick: () -> Void

    func makeNSView(context: Context) -> NSView {
        let view = DragView()
        view.action = action
        view.onDoubleClick = onDoubleClick
        return view
    }

    func updateNSView(_ nsView: NSView, context: Context) {
        guard let view = nsView as? DragView else { return }
        view.action = action
        view.onDoubleClick = onDoubleClick
    }

    private final class DragView: NSView {
        var action: (() -> Void)?
        var onDoubleClick: (() -> Void)?
        private var downPoint: NSPoint?

        override func mouseDown(with event: NSEvent) {
            if event.clickCount == 2 {
                onDoubleClick?()
                return
            }
            downPoint = event.locationInWindow
        }

        /// 按下不算拖动：先等鼠标真的移动几像素，再交给 mpv 原生拖动。
        /// 这样单击 / 双击（最大化）都不会被抢走。
        override func mouseDragged(with event: NSEvent) {
            guard let down = downPoint else { return }
            let dx = event.locationInWindow.x - down.x
            let dy = event.locationInWindow.y - down.y
            guard dx * dx + dy * dy > 16 else { return }
            downPoint = nil
            action?()
        }

        override func mouseUp(with event: NSEvent) {
            downPoint = nil
        }
    }
}

private extension Array {
    subscript(safe index: Int) -> Element? {
        indices.contains(index) ? self[index] : nil
    }
}
