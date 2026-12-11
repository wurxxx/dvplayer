import SwiftUI
import AppKit
import DvCore

/// 「搜索」页：一次搜索覆盖所有已连接源，结果平铺成网格。
struct SearchPage: View {
    @EnvironmentObject private var state: AppState

    /// 查询词住在顶栏全局搜索框（`AppState.searchText`）：
    /// 页面读写同一个值，切页 / 重启都接得上。
    private var keyword: String {
        get { state.searchText }
        nonmutating set { state.searchText = newValue }
    }

    @State private var results: [MediaItem] = []
    @State private var failures: [SourceFailure] = []
    /// 所有源都失败时的错误（单源失败走 failures）。
    @State private var errorText: String?
    @State private var searching = false
    @State private var searched = false
    /// 输入防抖：每次敲字取消上一条待执行的搜索。
    @State private var searchTask: Task<Void, Never>?
    /// 搜索世代号：已经发出去的旧搜索晚到，不能覆盖新词的结果。
    @State private var searchVersion = 0
    /// 最近搜索：最新在前，来源是 `AppSettings.searchHistory`。
    @State private var history: [String] = []
    /// 最多留多少条。
    private static let historyLimit = 10

    private var columns: [GridItem] {
        [GridItem(.adaptive(minimum: 160, maximum: 240), spacing: 16, alignment: .top)]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // 查询框挪到顶栏了（v2 全局搜索），这里只剩「最近搜索」。
            // 页头那一行不再要：顶栏已经有搜索框，重复一个只会把结果往下推。
            PageTitle(text: "搜索")
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 18)

            // 输入框为空时把「最近搜索」放在标题下面，点一下就能重搜。
            if showIdle && !history.isEmpty {
                historyPanel
                    .padding(.leading, state.contentLeading)
                    .padding(.trailing, 32)
                    .padding(.top, 14)
            }

            PageScroll {
                VStack(alignment: .leading, spacing: 14) {
                    if searching {
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            Caption(text: "正在搜索…", size: 12)
                        }
                    } else if searched && results.isEmpty {
                        HStack(spacing: 10) {
                            if let errorText {
                                Text("搜索失败：\(errorText)")
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.danger)
                                    .lineLimit(2)
                            } else {
                                Caption(text: "没有找到匹配的内容。", size: 12)
                            }
                            failureNote
                        }
                    } else if !results.isEmpty {
                        HStack(spacing: 10) {
                            Caption(text: "\(results.count) 个结果 · 跨 \(sourceCount) 个源", size: 12)
                            failureNote
                        }
                    }

                    LazyVGrid(columns: columns, alignment: .leading, spacing: 22) {
                        ForEach(results) { item in
                            // 多来源不在这里选：进详情页的「资源」里切。
                            PosterCard(item: item, width: 168) {
                                state.openDetail(item.id)
                            }
                        }
                    }
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 20)
                .padding(.bottom, 40)
            }
            .overlay {
                if showIdle {
                    EmptyState(icon: "magnifyingglass", title: "搜索所有已连接的源",
                               hint: "输入片名、剧名或关键词")
                }
            }
        }
        .onAppear {
            history = state.settings.searchHistory
            // 截图巡检：`DVPLAYER_SEARCH=<关键词>` 优先；
            // 否则接着上次的查询词，切页回来还在（重启不带，见 AppState）。
            let env = ProcessInfo.processInfo.environment
            if let pick = env["DVPLAYER_SEARCH_PICK"], !pick.isEmpty {
                // 和点「最近搜索」标签走同一条路径。
                pickHistory(pick)
            } else if let wanted = env["DVPLAYER_SEARCH"], !wanted.isEmpty {
                keyword = wanted
            } else if keyword.isEmpty,
                      let saved = state.settings.searchKeyword,
                      !saved.trimmingCharacters(in: .whitespaces).isEmpty {
                keyword = saved
            }

            if env["DVPLAYER_SEARCH_CLEAR"] == "1" {
                clearHistory()
            }
        }
        // 提交（回车）由顶栏搜索框处理，它不在本页视图树里，`.onSubmit` 收不到；
        // 词是同一个状态，`onChange` 里的防抖足够把敲字变成查询。
        .onChange(of: keyword) { _ in
            searchTask?.cancel()
            searchTask = Task {
                // 打完再搜：300ms 内又敲字就作废（取消上一次）。
                try? await Task.sleep(nanoseconds: 300_000_000)
                guard !Task.isCancelled else { return }
                await search()
            }
        }
        .onDisappear {
            searchTask?.cancel()
            // 在途搜索也作废：页面已经不显示了，别让结果晚到再改状态。
            searchVersion &+= 1
            // 还没等到防抖就切页：把输入框里现在的词也留下。
            saveKeyword(keyword.trimmingCharacters(in: .whitespaces))
        }
    }

    /// 某个源挂了不影响其它源，但要让用户知道结果不全。
    @ViewBuilder
    private var failureNote: some View {
        if !failures.isEmpty {
            Text("\(failures.count) 个源没响应："
                 + failures.map(\.sourceName).joined(separator: "、"))
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.danger)
                .lineLimit(1)
                .help(failures.map { "\($0.sourceName)：\($0.error)" }
                    .joined(separator: "\n"))
        }
    }

    private var sourceCount: Int {
        Set(results.flatMap { $0.sources.map(\.sourceId) }).count
    }

    /// 空态：还没搜，或输入框被清空。清空输入时立刻显示历史，不等防抖。
    private var showIdle: Bool {
        keyword.trimmingCharacters(in: .whitespaces).isEmpty || (!searched && !searching)
    }

    /// 最近搜索：点一下重新搜，右侧可清空。
    private var historyPanel: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Caption(text: "最近搜索", size: 12)
                Button("清空") { clearHistory() }
                    .buttonStyle(.plain)
                    .font(.system(size: 12.5))
                    .foregroundStyle(Theme.faint)
                    .help("清空搜索记录")
                Spacer(minLength: 0)
            }

            FlowChips(items: history.map { ($0, $0) }, active: nil) { word in
                pickHistory(word)
            }
        }
        .frame(width: 620, alignment: .leading)
    }

    /// 点历史标签：填回搜索框，交给 `onChange` 的防抖去搜（自检 `DVPLAYER_SEARCH_PICK`
    /// 也走这里）。
    private func pickHistory(_ word: String) {
        keyword = word
    }

    /// 记住这次查询：最新在前、忽略大小写去重、最多 `historyLimit` 条。
    private func remember(_ text: String) {
        guard !text.isEmpty else { return }
        var next = state.settings.searchHistory.filter {
            $0.caseInsensitiveCompare(text) != .orderedSame
        }
        next.insert(text, at: 0)
        if next.count > Self.historyLimit {
            next = Array(next.prefix(Self.historyLimit))
        }
        guard next != state.settings.searchHistory else { return }
        state.settings.searchHistory = next
        state.settings.save()
        history = next
    }

    private func clearHistory() {
        guard !state.settings.searchHistory.isEmpty else { return }
        state.settings.searchHistory = []
        state.settings.save()
        history = []
    }

    private func saveKeyword(_ text: String) {
        guard state.settings.searchKeyword != text else { return }
        state.settings.searchKeyword = text
        state.settings.save()
    }

    private func search() async {
        let text = keyword.trimmingCharacters(in: .whitespaces)
        saveKeyword(text)

        // 防抖只能取消还没发出去的搜索；已经在核心里跑的那一轮要靠版本号拦。
        searchVersion &+= 1
        let version = searchVersion

        guard !text.isEmpty else {
            results = []
            failures = []
            errorText = nil
            searched = false
            return
        }
        remember(text)

        guard let core = state.core else { return }

        searching = true
        defer {
            if version == searchVersion {
                searching = false
            }
        }

        do {
            let result = try await core.search(text)
            guard version == searchVersion else { return }
            results = result.items
            failures = result.failed
            errorText = nil
        } catch {
            guard version == searchVersion else { return }
            // 全失败才抛到这里；单个源失败在 result.failed 里。
            results = []
            failures = []
            errorText = error.localizedDescription
        }

        guard version == searchVersion else { return }
        searched = true
    }
}

/// 「设置」页：播放偏好 + 核心信息。
struct SettingsPage: View {
    @EnvironmentObject private var state: AppState

    /// 更新检查结果；nil = 还没查过。
    @State private var updateState: UpdateChecker.Result?
    @State private var checkingUpdate = false
    /// 应用内更新的进度（设置页点「立即更新」后显示在状态行里）。
    @ObservedObject private var installer = UpdateInstaller.shared

    /// 外观（跟随系统 / 深色 / 浅色）：存 UserDefaults，切换立刻生效。
    @AppStorage(Appearance.defaultsKey) private var appearanceRaw = Appearance.system.rawValue

    /// 主题色改动后 +1，强制色块行重建（选中态靠打勾，不绑 @AppStorage）。
    @State private var accentRevision = 0

    /// 字幕样式落盘防抖：拖动 / 方向键改值只改内存，停手 400ms 再写。
    @State private var subtitleSaveTask: Task<Void, Never>?
    @State private var subtitleStyleDirty = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            PageTitle(text: "设置")
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 18)

            PageScroll {
                VStack(alignment: .leading, spacing: 16) {
                    SurfaceCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 12) {
                            SectionTitle(text: "外观")

                            Text("跟随系统，或固定深色 / 浅色。播放窗始终深色——视频是暗场，"
                                 + "浅色界面不该让控制条变白。")
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)

                            // 不用系统分段控件：浅色下它的选中块是白/浅灰，
                            // 和卡片底几乎融在一起，看着像禁用。这里和媒体库顶栏
                            // 的分段同一套：容器亮一档，选中块用琥珀淡底 + 深琥珀字。
                            HStack(spacing: 2) {
                                ForEach(Appearance.allCases) { mode in
                                    Button {
                                        appearanceRaw = mode.rawValue
                                        mode.apply()
                                    } label: {
                                        Text(mode.title)
                                            .font(.system(size: 13.5,
                                                          weight: appearanceRaw == mode.rawValue
                                                              ? .semibold : .regular))
                                            .foregroundStyle(appearanceRaw == mode.rawValue
                                                             ? Theme.accentInk : Theme.muted)
                                            .padding(.horizontal, 12)
                                            .padding(.vertical, 6)
                                            .background(
                                                RoundedRectangle(cornerRadius: 9)
                                                    .fill(appearanceRaw == mode.rawValue
                                                          ? Theme.accentSoft : .clear)
                                            )
                                    }
                                    .buttonStyle(.plain)
                                }
                            }
                            .padding(2)
                            .background(Theme.surfaceHover, in: RoundedRectangle(cornerRadius: 9))

                            HStack(spacing: 10) {
                                Text("主题色")
                                    .font(.system(size: 14))
                                    .foregroundStyle(Theme.muted)

                                HStack(spacing: 2) {
                                    ForEach(AccentTheme.allCases) { theme in
                                        presetSwatch(theme)
                                    }
                                }
                                // 打勾读的是 UserDefaults，不经过 SwiftUI 的绑定；
                                // 重建这一行让勾跟着当前色走。`.id` 只套色块，
                                // 别把系统取色器一起重建——正在拖色时弹层会被关掉。
                                .id(accentRevision)

                                Rectangle()
                                    .fill(Theme.line)
                                    .frame(width: 1, height: 16)
                                    .padding(.leading, 4)

                                // 自定义：系统取色器，选完立刻生效。
                                Text("自定义")
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.faint)

                                ColorPicker("自定义主题色",
                                            selection: customAccent,
                                            supportsOpacity: false)
                                    .labelsHidden()
                                    .controlSize(.small)
                                    .help("自定义主题色")
                            }
                        }
                    }

                    SyncSettingsCard()

                    SurfaceCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 14) {
                            SectionTitle(text: "播放")

                            Toggle("从上次停下的位置继续", isOn: $state.settings.resumePlayback)
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                                .toggleStyle(DvSwitchStyle())

                            Toggle("预加载下一集", isOn: $state.settings.prefetchNextEpisode)
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                                .toggleStyle(DvSwitchStyle())
                                .help("本集快播完时提前取好下一集的地址并预热连接，连播时衔接更快")

                            Toggle("媒体库随机播放", isOn: $state.settings.libraryShuffle)
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                                .toggleStyle(DvSwitchStyle())
                                .help("开了首页库封面右下角出随机播放按钮，点一下从库里随机挑一条直接起播")

                            Toggle("卡片上显示分辨率角标", isOn: $state.settings.showResolution)
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                                .toggleStyle(DvSwitchStyle())

                            Toggle("启动时自动连接所有源", isOn: $state.settings.autoConnect)
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                                .toggleStyle(DvSwitchStyle())

                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text("打开时显示")
                                        .font(.system(size: 14))
                                        .foregroundStyle(Theme.text)
                                    Text("启动后先看到哪一页")
                                        .font(.system(size: 12.5))
                                        .foregroundStyle(Theme.faint)
                                }
                                Spacer()
                                Picker("", selection: $state.settings.startPage) {
                                    Text("服务器").tag("sources")
                                    Text("每日推荐").tag("daily")
                                    Text("记录").tag("records")
                                    Text("搜索").tag("search")
                                    Text("上次打开的媒体库").tag("lastLibrary")
                                }
                                .labelsHidden()
                                .pickerStyle(.menu)
                                .frame(width: 160)
                            }

                            HStack(spacing: 12) {
                                VStack(alignment: .leading, spacing: 3) {
                                    Text("播放缓冲")
                                        .font(.system(size: 14))
                                        .foregroundStyle(Theme.text)
                                    Text("mpv 最多预读多少；默认 512 MB，原盘可以调到 2 GB / 4 GB")
                                        .font(.system(size: 12.5))
                                        .foregroundStyle(Theme.faint)
                                }
                                Spacer()
                                Picker("", selection: Binding(
                                    get: { state.settings.bufferSizeMb ?? 512 },
                                    set: { state.settings.bufferSizeMb = $0 })
                                ) {
                                    Text("256 MB").tag(256)
                                    Text("512 MB").tag(512)
                                    Text("1 GB").tag(1024)
                                    Text("2 GB").tag(2048)
                                    Text("4 GB").tag(4096)
                                }
                                .labelsHidden()
                                .pickerStyle(.menu)
                                .frame(width: 112)
                            }

                            VStack(alignment: .leading, spacing: 8) {
                                HStack(spacing: 12) {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text("默认音量")
                                            .font(.system(size: 14))
                                            .foregroundStyle(Theme.text)
                                        Text("新打开的播放从这里开始；在播放窗口里调音量也会存回这里。")
                                            .font(.system(size: 12.5))
                                            .foregroundStyle(Theme.faint)
                                            .fixedSize(horizontal: false, vertical: true)
                                    }
                                    Spacer()
                                    Text(playerVolumeText)
                                        .font(.system(size: 12.5, design: .monospaced))
                                        .foregroundStyle(Theme.faint)
                                        .fixedSize(horizontal: true, vertical: false)
                                        .frame(width: 54, alignment: .trailing)
                                }

                                ThemedSlider(value: playerVolumeBinding, in: 0...100, step: 1)
                            }

                            VStack(alignment: .leading, spacing: 8) {
                                HStack(spacing: 12) {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text("HDR 亮度参考")
                                            .font(.system(size: 14))
                                            .foregroundStyle(Theme.text)
                                        Text("HDR 片转 SDR 时的目标白点。默认自动（100 nit）。"
                                             + "觉得 HDR 片偏暗就把数值调小（画面更亮），偏亮就调大；"
                                             + "SDR 内容不受影响。")
                                            .font(.system(size: 12.5))
                                            .foregroundStyle(Theme.faint)
                                            .fixedSize(horizontal: false, vertical: true)
                                    }
                                    Spacer()
                                    Toggle("自动", isOn: hdrPeakAuto)
                                        .toggleStyle(DvSwitchStyle())
                                        .font(.system(size: 12.5))
                                        // 样式里的 Spacer 会把标签撑到整行左边，
                                        // 这里只想要紧凑的「自动 + 开关」。
                                        .fixedSize()
                                }

                                HStack(spacing: 10) {
                                    ThemedSlider(value: hdrPeakSlider, in: 60...200, step: 5,
                                                 onEditingChanged: { editing in
                                                     if !editing { applyHdrPeakToPlayer() }
                                                 },
                                                 isEnabled: !hdrPeakAuto.wrappedValue)
                                    Text(hdrPeakText)
                                        .font(.system(size: 12.5, design: .monospaced))
                                        .foregroundStyle(Theme.faint)
                                        .fixedSize(horizontal: true, vertical: false)
                                        .frame(width: 104, alignment: .trailing)
                                }
                            }
                        }
                    }

                    SurfaceCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 14) {
                            SectionTitle(text: "字幕")
                            Text("预设只改描边 / 阴影；字体、字号、粗体和透明度会保留。"
                                 + "位置 0 在最上、100 在底部（默认）。"
                                 + "内嵌 ASS 默认尊重脚本样式，打开「覆盖 ASS 样式」后才套用下面设置。")
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)

                            HStack(spacing: 8) {
                                Text("预设")
                                    .font(.system(size: 14))
                                    .foregroundStyle(Theme.text)
                                Spacer()
                                HStack(spacing: 6) {
                                    ForEach(SubtitlePreset.allCases, id: \.self) { preset in
                                        subtitlePresetChip(preset)
                                    }
                                }
                            }

                            HStack(spacing: 12) {
                                Text("字体")
                                    .font(.system(size: 14))
                                    .foregroundStyle(Theme.text)
                                Spacer()
                                Picker("", selection: subtitleFontBinding) {
                                    ForEach(SubtitleStyle.fontOptions) { option in
                                        Text(option.label).tag(option.id)
                                    }
                                }
                                .pickerStyle(.menu)
                                .labelsHidden()
                                .frame(width: 132)
                            }

                            Toggle("粗体", isOn: subtitleBoldBinding)
                                .toggleStyle(DvSwitchStyle())
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)

                            subtitleSlider(
                                title: "字号",
                                value: subtitleSizeBinding,
                                range: SubtitleStyle.sizeRange, step: 0.05,
                                valueText: "\(Int((subtitleSizeBinding.wrappedValue * 100).rounded()))%")

                            subtitleSlider(
                                title: "不透明度",
                                value: subtitleOpacityBinding,
                                range: SubtitleStyle.opacityRange, step: 0.05,
                                valueText: "\(Int((subtitleOpacityBinding.wrappedValue * 100).rounded()))%")

                            subtitleSlider(
                                title: "位置",
                                value: subtitlePositionBinding,
                                range: SubtitleStyle.positionRange, step: 1,
                                valueText: "\(Int(subtitlePositionBinding.wrappedValue.rounded()))")

                            Divider().overlay(Theme.line)

                            Text("描边")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(Theme.text)

                            subtitleSlider(
                                title: "描边大小",
                                value: subtitleOutlineSizeBinding,
                                range: SubtitleStyle.outlineSizeRange, step: 0.25,
                                valueText: subtitleDecimalText(subtitleOutlineSizeBinding.wrappedValue))

                            subtitleColorRow(
                                title: "描边颜色",
                                colors: SubtitlePalette.outline,
                                selected: subtitleOutlineColorBinding.wrappedValue,
                                pick: { subtitleOutlineColorBinding.wrappedValue = $0 })

                            Divider().overlay(Theme.line)

                            Text("阴影")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(Theme.text)

                            subtitleSlider(
                                title: "阴影位置",
                                value: subtitleShadowOffsetBinding,
                                range: SubtitleStyle.shadowOffsetRange, step: 0.5,
                                valueText: subtitleDecimalText(subtitleShadowOffsetBinding.wrappedValue))

                            subtitleSlider(
                                title: "阴影柔和度",
                                value: subtitleShadowSizeBinding,
                                range: SubtitleStyle.shadowSizeRange, step: 0.5,
                                valueText: subtitleDecimalText(subtitleShadowSizeBinding.wrappedValue))

                            subtitleColorRow(
                                title: "阴影颜色",
                                colors: SubtitlePalette.shadow,
                                selected: subtitleShadowColorBinding.wrappedValue,
                                pick: { subtitleShadowColorBinding.wrappedValue = $0 })

                            Toggle("覆盖 ASS 样式", isOn: subtitleAssOverrideBinding)
                                .toggleStyle(DvSwitchStyle())
                                .font(.system(size: 14))
                                .foregroundStyle(Theme.text)
                            Text("关闭时只缩放内嵌 ASS；打开后字体、粗体、颜色、描边和阴影也会强制套用，"
                                 + "少数复杂特效字幕可能变形。")
                                .font(.system(size: 11.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)

                            Divider().overlay(Theme.line)

                            Text("辅字幕")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(Theme.text)

                            subtitleSlider(
                                title: "辅字幕字号",
                                value: secondarySubtitleRatioBinding,
                                range: SubtitleStyle.secondaryRatioRange, step: 0.05,
                                valueText: "\(Int((secondarySubtitleRatioBinding.wrappedValue * 100).rounded()))%")

                            subtitleSlider(
                                title: "辅字幕位置",
                                value: secondarySubtitlePositionBinding,
                                range: SubtitleStyle.positionRange, step: 1,
                                valueText: "\(Int(secondarySubtitlePositionBinding.wrappedValue.rounded()))")

                            HStack {
                                Spacer()
                                Button("恢复默认") { resetSubtitleStyle() }
                                    .buttonStyle(.plain)
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.accentInk)
                            }
                        }
                    }

                    SurfaceCard(padding: 18) {
                        DanmakuSettingsCard()
                    }

                    DailySettingsCard()

                    TraktSettingsCard()

                    SurfaceCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 14) {
                            SectionTitle(text: "在线字幕（OpenSubtitles）")
                            Text("注册 OpenSubtitles 后就能拿到 API Key；用户名 / 密码可以不填，"
                                 + "填了下载更稳。")
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)

                            VStack(alignment: .leading, spacing: 6) {
                                FieldLabel(text: "API Key")
                                InputField(placeholder: "OpenSubtitles API Key",
                                           text: textBinding(\.openSubtitlesApiKey), secure: true)
                            }

                            HStack(alignment: .top, spacing: 12) {
                                VStack(alignment: .leading, spacing: 6) {
                                    FieldLabel(text: "用户名（可选）")
                                    InputField(placeholder: "用户名",
                                               text: textBinding(\.openSubtitlesUsername))
                                }
                                VStack(alignment: .leading, spacing: 6) {
                                    FieldLabel(text: "密码（可选）")
                                    InputField(placeholder: "密码",
                                               text: textBinding(\.openSubtitlesPassword), secure: true)
                                }
                            }

                            VStack(alignment: .leading, spacing: 6) {
                                FieldLabel(text: "搜索语言（逗号分隔）")
                                InputField(placeholder: "zh-cn,zh-tw,en",
                                           text: textBinding(\.subtitleLanguages))
                            }

                            Text(subtitleHint)
                                .font(.system(size: 12.5))
                                .foregroundStyle(Theme.faint)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                    }

                    SurfaceCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 10) {
                            SectionTitle(text: "关于")

                            KeyValueRow(key: "共享核心", value: state.coreVersion)
                            KeyValueRow(key: "应用", value: "DV Player for macOS \(appVersion)")

                            // 项目地址：点开默认浏览器，地址本身也完整显示。
                            HStack(alignment: .top, spacing: 12) {
                                Text("项目")
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.faint)
                                    .frame(width: 72, alignment: .leading)

                                Button {
                                    NSWorkspace.shared.open(ProjectInfo.repoURL)
                                } label: {
                                    Text("github.com/\(ProjectInfo.repo)")
                                        .font(.system(size: 12.5))
                                        .foregroundStyle(Theme.accentInk)
                                        .underline()
                                }
                                .buttonStyle(.plain)
                                .help("在浏览器中打开项目主页")

                                Spacer(minLength: 0)
                            }

                            HStack(alignment: .top, spacing: 12) {
                                Text("下载加速")
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.faint)
                                    .frame(width: 72, alignment: .leading)

                                VStack(alignment: .leading, spacing: 6) {
                                    InputField(placeholder: UpdateProxy.defaultValue,
                                               text: githubProxyBinding)
                                    Text("更新包下载走这个 GitHub 加速代理；留空则直连。")
                                        .font(.system(size: 12))
                                        .foregroundStyle(Theme.faint)
                                        .fixedSize(horizontal: false, vertical: true)
                                }
                            }

                            HStack(alignment: .center, spacing: 12) {
                                Text("更新")
                                    .font(.system(size: 12.5))
                                    .foregroundStyle(Theme.faint)
                                    .frame(width: 72, alignment: .leading)

                                HStack(spacing: 7) {
                                    if installer.phase == .downloading, let fraction = installer.fraction {
                                        // 下载阶段有真实进度：显示确定进度条。
                                        ProgressView(value: fraction)
                                            .frame(width: 72)
                                            .tint(Theme.accent)
                                    } else if checkingUpdate || installerBusy {
                                        // 检查 / 安装阶段没有可换算的进度，保持不定量。
                                        ProgressView()
                                            .controlSize(.small)
                                            .tint(Theme.accentInk)
                                    }
                                    Text(updateText)
                                        .font(.system(size: 12.5))
                                        .foregroundStyle(updateTextColor)
                                        .fixedSize(horizontal: false, vertical: true)
                                }

                                Spacer(minLength: 0)

                                Button(updateButtonTitle) {
                                    if availableAsset != nil {
                                        Task { @MainActor in await startInAppUpdate() }
                                    } else if case .available(_, let url, _) = updateState {
                                        NSWorkspace.shared.open(url)
                                    } else {
                                        Task { @MainActor in await checkUpdates(force: true) }
                                    }
                                }
                                .buttonStyle(SecondaryButtonStyle())
                                .disabled(checkingUpdate || installerBusy)
                            }

                            KeyValueRow(key: "配置",
                                        value: AppSettings.fileURL.path)
                        }
                    }

                    Spacer(minLength: 20)
                }
                .padding(.leading, state.contentLeading)
                .padding(.trailing, 32)
                .padding(.top, 20)
                .padding(.bottom, 32)
                .frame(maxWidth: 880, alignment: .leading)
            }
        }
        .onChange(of: state.settings.resumePlayback) { _ in state.settings.save() }
        .onChange(of: state.settings.libraryShuffle) { _ in state.settings.save() }
        .onChange(of: state.settings.prefetchNextEpisode) { _ in state.settings.save() }
        .onChange(of: state.settings.showResolution) { _ in state.settings.save() }
        .onChange(of: state.settings.autoConnect) { _ in state.settings.save() }
        .onChange(of: state.settings.startPage) { _ in state.settings.save() }
        .onChange(of: state.settings.bufferSizeMb) { _ in state.settings.save() }
        .onChange(of: state.settings.hdrPeakNits) { _ in state.settings.save() }
        .onChange(of: state.settings.playerVolume) { _ in state.settings.save() }
        // 进设置页自动查一次（有 10 分钟缓存，切页面不会反复打接口）。
        .task {
            if updateState == nil {
                await checkUpdates(force: false)
            }
        }
        // 离开设置页：还没等到防抖的样式改动立刻写掉。
        .onDisappear { flushSubtitleStyleSave() }
    }

    // MARK: - 主题色

    /// 一个预设色块：当前选中的打勾 + 外圈。
    private func presetSwatch(_ theme: AccentTheme) -> some View {
        // 自检时 DVPLAYER_ACCENT 覆盖了这次运行的颜色：打勾只跟它走，
        // 不能再把存储里那个预设也打上勾（否则一次两个勾）。
        let selected = AccentSettings.environmentOverride.map { $0 == theme.hex }
            ?? (AccentSettings.preset == theme)
        return Button {
            AccentSettings.selectPreset(theme)
            accentRevision += 1
            Theme.refreshWindows()
        } label: {
            Circle()
                .fill(Color(nsColor: theme.fill))
                .frame(width: 20, height: 20)
                .overlay {
                    if selected {
                        Image(systemName: "checkmark")
                            .font(.system(size: 9, weight: .bold))
                            .foregroundStyle(Color(nsColor: AccentPalette.onFill(theme.fill)))
                    }
                }
                .overlay(
                    Circle().stroke(Theme.text.opacity(selected ? 0.45 : 0), lineWidth: 1)
                )
                .padding(4)
        }
        .buttonStyle(.plain)
        .help(theme.title)
    }

    /// 自定义色的绑定：写回 UserDefaults 并重绘整窗。
    private var customAccent: Binding<Color> {
        Binding(
            get: { Color(nsColor: AccentSettings.effectiveFill) },
            set: { color in
                guard let ns = NSColor(color).usingColorSpace(.sRGB) else { return }
                let hex = UInt32((ns.redComponent * 255).rounded()) << 16
                    | UInt32((ns.greenComponent * 255).rounded()) << 8
                    | UInt32((ns.blueComponent * 255).rounded())
                AccentSettings.selectCustom(hex)
                accentRevision += 1
                Theme.refreshWindows()
            }
        )
    }

    // MARK: - 更新检查

    private var installerBusy: Bool {
        installer.phase == .downloading || installer.phase == .installing
    }

    /// 正在下载 / 安装的版本状态（只对当前查到的版本生效）。
    private var installerText: String? {
        guard let version = installer.version,
              case .available(let available, _, _) = updateState,
              available == version else { return nil }
        switch installer.phase {
        case .idle:
            return nil
        case .downloading:
            return "正在下载 v\(version) · \(installer.downloadDetail)"
        case .installing:
            return "正在安装，完成后会自动重启…"
        case .done:
            return "更新完成，正在重启…"
        case .failed(let message):
            return message
        }
    }

    /// 当前版本有没有附上本机架构的安装包（有才能应用内更新）。
    private var availableAsset: URL? {
        if case .available(_, _, let asset) = updateState {
            return asset?.url
        }
        return nil
    }

    private var updateText: String {
        if let installerText {
            return installerText
        }
        if checkingUpdate {
            return "正在检查…"
        }
        guard let updateState else {
            return "还没有检查过"
        }
        switch updateState {
        case .upToDate(let current):
            return "已是最新版本（v\(current)）"
        case .available(let version, _, let asset):
            return asset == nil
                ? "发现新版本 v\(version)（没有可用的本机安装包，请自己下载）"
                : "发现新版本 v\(version)"
        case .noRelease:
            return "GitHub 上还没有发布版本"
        case .failed(let message):
            return message
        }
    }

    private var updateTextColor: Color {
        if case .failed = installer.phase, installerText != nil {
            return Theme.danger
        }
        guard !checkingUpdate, let updateState else {
            return Theme.faint
        }
        switch updateState {
        case .upToDate:
            return Theme.success
        case .available:
            return Theme.accentInk
        case .noRelease:
            return Theme.faint
        case .failed:
            return Theme.danger
        }
    }

    private var updateButtonTitle: String {
        if installerBusy {
            return "更新中…"
        }
        if checkingUpdate {
            return "检查中…"
        }
        if availableAsset != nil {
            return "立即更新"
        }
        if case .available = updateState {
            return "下载更新"
        }
        return updateState == nil ? "检查更新" : "重新检查"
    }

    @MainActor
    private func startInAppUpdate() async {
        if case .failed = installer.phase {
            installer.reset()
        }
        guard let update = state.availableUpdate else { return }
        await installer.install(update, proxy: state.settings.githubProxy)
    }

    @MainActor
    private func checkUpdates(force: Bool) async {
        guard !checkingUpdate else { return }
        checkingUpdate = true
        defer { checkingUpdate = false }

        let result = await UpdateChecker.shared.check(currentVersion: appVersion,
                                                      proxy: state.settings.githubProxy,
                                                      force: force)
        updateState = result
        // 侧栏左下角跟着变：这里查到的新版本也要提示，但不要弹启动卡片。
        state.applyUpdateCheck(result)
    }

    /// 代理可以手动清空（= 直连），所以空白存空串而不是 nil：
    /// 存 nil 会在下次加载时又被默认代理补回来。
    private var githubProxyBinding: Binding<String> {
        Binding(
            get: { state.settings.githubProxy ?? "" },
            set: { value in
                state.settings.githubProxy =
                    value.trimmingCharacters(in: .whitespacesAndNewlines)
                state.settings.save()
            })
    }

    // MARK: - 音量

    private var playerVolumeBinding: Binding<Double> {
        Binding(
            get: { Double(state.settings.playerVolume ?? 60) },
            set: { value in
                state.settings.playerVolume = Int(value.rounded())
                applyVolumeToPlayer()
            })
    }

    private var playerVolumeText: String {
        "\(state.settings.playerVolume ?? 60)%"
    }

    /// 播放窗还开着就立刻跟着变，不用等下一次播放。
    private func applyVolumeToPlayer() {
        guard let session = PlayerLauncher.shared.current else { return }
        session.setVolume(Double(state.settings.playerVolume ?? 60),
                          revealChrome: false, unmute: false)
    }

    // MARK: - 字幕样式

    private var currentSubtitleStyle: SubtitleStyle {
        state.settings.effectiveSubtitleStyle
    }

    /// 改一项样式：写回嵌套对象、推给正在播的播放器、400ms 后落盘。
    private func mutateSubtitleStyle(_ body: (inout SubtitleStyle) -> Void) {
        var style = currentSubtitleStyle
        body(&style)
        state.settings.subtitleStyle = style.normalized()
        PlayerLauncher.shared.current?.applyPerItemSubtitleStyle()
        scheduleSubtitleStyleSave()
    }

    private func subtitleStyleBinding(_ keyPath: WritableKeyPath<SubtitleStyle, Double>) -> Binding<Double> {
        Binding(
            get: { currentSubtitleStyle[keyPath: keyPath] },
            set: { value in mutateSubtitleStyle { $0[keyPath: keyPath] = value } })
    }

    private func subtitleStyleBinding(_ keyPath: WritableKeyPath<SubtitleStyle, String>) -> Binding<String> {
        Binding(
            get: { currentSubtitleStyle[keyPath: keyPath] },
            set: { value in mutateSubtitleStyle { $0[keyPath: keyPath] = value } })
    }

    private func subtitleStyleBinding(_ keyPath: WritableKeyPath<SubtitleStyle, Bool>) -> Binding<Bool> {
        Binding(
            get: { currentSubtitleStyle[keyPath: keyPath] },
            set: { value in mutateSubtitleStyle { $0[keyPath: keyPath] = value } })
    }

    private var subtitleSizeBinding: Binding<Double> { subtitleStyleBinding(\.size) }
    private var subtitleOpacityBinding: Binding<Double> { subtitleStyleBinding(\.opacity) }
    private var subtitlePositionBinding: Binding<Double> { subtitleStyleBinding(\.position) }
    private var subtitleFontBinding: Binding<String> { subtitleStyleBinding(\.font) }
    private var subtitleBoldBinding: Binding<Bool> { subtitleStyleBinding(\.bold) }
    private var subtitleOutlineSizeBinding: Binding<Double> { subtitleStyleBinding(\.outlineSize) }
    private var subtitleOutlineColorBinding: Binding<String> { subtitleStyleBinding(\.outlineColor) }
    private var subtitleShadowOffsetBinding: Binding<Double> { subtitleStyleBinding(\.shadowOffset) }
    private var subtitleShadowSizeBinding: Binding<Double> { subtitleStyleBinding(\.shadowSize) }
    private var subtitleShadowColorBinding: Binding<String> { subtitleStyleBinding(\.shadowColor) }
    private var subtitleAssOverrideBinding: Binding<Bool> { subtitleStyleBinding(\.assOverride) }
    private var secondarySubtitleRatioBinding: Binding<Double> { subtitleStyleBinding(\.secondaryRatio) }
    private var secondarySubtitlePositionBinding: Binding<Double> { subtitleStyleBinding(\.secondaryPosition) }

    private func subtitlePresetChip(_ preset: SubtitlePreset) -> some View {
        let selected = currentSubtitleStyle.preset == preset
        return Button {
            mutateSubtitleStyle { $0 = $0.applying(preset) }
        } label: {
            Text(preset.label)
                .font(.system(size: 12.5, weight: selected ? .semibold : .regular))
                .foregroundStyle(selected ? Theme.accentInk : Theme.faint)
                .padding(.horizontal, 12)
                .padding(.vertical, 5)
                .background(selected ? Theme.accent.opacity(0.18) : Color.white.opacity(0.05),
                            in: Capsule())
        }
        .buttonStyle(.plain)
    }

    private func subtitleColorRow(title: String, colors: [String], selected: String,
                                  pick: @escaping (String) -> Void) -> some View {
        HStack(spacing: 12) {
            Text(title)
                .font(.system(size: 14))
                .foregroundStyle(Theme.text)
            Spacer()
            HStack(spacing: 7) {
                ForEach(colors, id: \.self) { hex in
                    subtitleColorSwatch(hex, selected: hex == selected) { pick(hex) }
                }
            }
        }
    }

    private func subtitleColorSwatch(_ hex: String, selected: Bool,
                                     pick: @escaping () -> Void) -> some View {
        let color = SubtitleColor(hex: hex)
        let fill = color.map { Color(red: $0.red, green: $0.green, blue: $0.blue, opacity: $0.alpha) }
            ?? Theme.faint
        let luminance = color.map { 0.299 * $0.red + 0.587 * $0.green + 0.114 * $0.blue } ?? 1
        return Button(action: pick) {
            Circle()
                .fill(fill)
                .frame(width: 18, height: 18)
                .overlay {
                    Circle()
                        .strokeBorder(selected ? Theme.text.opacity(0.9) : Color.white.opacity(0.16),
                                      lineWidth: selected ? 1.5 : 1)
                }
                .overlay {
                    if selected {
                        Image(systemName: "checkmark")
                            .font(.system(size: 8, weight: .bold))
                            .foregroundStyle(luminance > 0.6 ? Color.black : Color.white)
                    }
                }
        }
        .buttonStyle(.plain)
    }

    private func subtitleDecimalText(_ value: Double) -> String {
        String(format: "%.1f", value)
    }

    /// 恢复默认：和播放页「字幕样式 → 恢复默认」一致。
    private func resetSubtitleStyle() {
        subtitleSaveTask?.cancel()
        subtitleSaveTask = nil
        subtitleStyleDirty = false
        state.settings.subtitleStyle = SubtitleStyle()
        state.settings.save()
        // 设置页只改全局；当前影片若有按影片覆盖，继续以覆盖为准。
        PlayerLauncher.shared.current?.applyPerItemSubtitleStyle()
    }

    private func subtitleSlider(title: String, value: Binding<Double>,
                                range: ClosedRange<Double>, step: Double,
                                valueText: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(title)
                    .font(.system(size: 14))
                    .foregroundStyle(Theme.text)
                Spacer()
                Text(valueText)
                    .font(.system(size: 12.5, design: .monospaced))
                    .foregroundStyle(Theme.faint)
                    .fixedSize(horizontal: true, vertical: false)
                    .frame(width: 54, alignment: .trailing)
            }
            ThemedSlider(value: value, in: range, step: step)
        }
    }

    /// 改字幕样式后 400ms 落盘：拖动时的连续刻度合并成一次写，
    /// 也覆盖方向键这类不经过 `onEditingChanged` 的输入。
    private func scheduleSubtitleStyleSave() {
        subtitleStyleDirty = true
        subtitleSaveTask?.cancel()
        subtitleSaveTask = Task { @MainActor in
            try? await Task.sleep(nanoseconds: 400_000_000)
            guard !Task.isCancelled else { return }
            subtitleStyleDirty = false
            state.settings.save()
        }
    }

    /// 离开设置页：还没等到防抖的改动立刻写掉。
    private func flushSubtitleStyleSave() {
        subtitleSaveTask?.cancel()
        subtitleSaveTask = nil
        guard subtitleStyleDirty else { return }
        subtitleStyleDirty = false
        state.settings.save()
    }

    // MARK: - HDR 亮度参考

    /// 0 / nil = 自动（100 nit）。
    private var hdrPeakAuto: Binding<Bool> {
        Binding(
            get: { (state.settings.hdrPeakNits ?? 0) <= 0 },
            set: { auto in
                if auto {
                    state.settings.hdrPeakNits = 0
                } else if (state.settings.hdrPeakNits ?? 0) <= 0 {
                    state.settings.hdrPeakNits = 100
                }
                DispatchQueue.main.async { applyHdrPeakToPlayer() }
            })
    }

    private var hdrPeakSlider: Binding<Double> {
        Binding(
            get: { Double(state.settings.hdrPeakNits ?? 100) },
            set: { state.settings.hdrPeakNits = Int($0.rounded()) })
    }

    private var hdrPeakText: String {
        let nits = state.settings.hdrPeakNits ?? 0
        return nits > 0 ? "\(nits) nit" : "100 nit（自动）"
    }

    /// 设置页改动时，如果播放窗还开着就同步过去（不用等下一次播放）。
    private func applyHdrPeakToPlayer() {
        guard let session = PlayerLauncher.shared.current else { return }
        session.setHdrPeakNits(state.settings.hdrPeakNits ?? 0)
    }

    // MARK: - 弹幕 / 字幕凭据

    /// 版本号统一由 `AppState` 提供（侧栏更新提示用的是同一个值）。
    private var appVersion: String { state.appVersion }

    private var subtitleHint: String {
        (state.settings.openSubtitlesApiKey ?? "").isEmpty
            ? "还没填 API Key：字幕搜索会提示缺什么，不会联网。"
            : "已配置：播放页「更多 → 搜索字幕」会按当前剧集与语言去搜。"
    }

    /// 文本框：边输入边写回 settings.json，清空就当作没填。
    private func textBinding(_ keyPath: WritableKeyPath<AppSettings, String?>) -> Binding<String> {
        Binding(
            get: { state.settings[keyPath: keyPath] ?? "" },
            set: { value in
                state.settings[keyPath: keyPath] = value.isEmpty ? nil : value
                state.settings.save()
            })
    }

    private func boolBinding(_ keyPath: WritableKeyPath<AppSettings, Bool?>) -> Binding<Bool> {
        Binding(
            get: { state.settings[keyPath: keyPath] ?? false },
            set: { value in
                state.settings[keyPath: keyPath] = value
                state.settings.save()
            })
    }
}

private struct KeyValueRow: View {
    let key: String
    let value: String

    var body: some View {
        HStack(alignment: .top, spacing: 12) {
            Text(key)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.faint)
                .frame(width: 72, alignment: .leading)

            Text(value)
                .font(.system(size: 12.5))
                .foregroundStyle(Theme.muted)
                .textSelection(.enabled)
                .lineLimit(2)

            Spacer(minLength: 0)
        }
    }
}
