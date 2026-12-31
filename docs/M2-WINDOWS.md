# M2 · Windows 客户端

Windows 壳是 WPF（`apps/windows/DvPlayer`），视频交给官方 mpv 子进程，浮层是
逐像素透明的独立窗口。播放页的产品规则和 macOS 共用，写在
[UI-DESIGN.md](UI-DESIGN.md) 的「播放页」一节；这份文档只记 Windows 侧的落点和
两端的差异。

> 状态：0.1.9 已发布（本地源多目录与 BDMV 目录原盘、下一集预加载、启动页「上次打开的媒体库」）。

## 1. 功能落点

| 功能 | 代码 | 说明 |
| --- | --- | --- |
| 画面比例 | `Player/PlayerAspect.cs`、`Views/PlayWindow.xaml.cs` | `PlayerAspect` 与 macOS 一一对应，`ToMpv()` 给 `keepaspect` / `panscan` / `video-aspect-override`，值写 `videoAspect`；「适应窗口」按 `video-params/aspect` 改窗口形状（竖屏短剧不留黑边），全屏 / 最大化不抢尺寸 |
| 定时关闭 | `Views/PlayWindow.xaml.cs` | `_sleepDeadline` / `_sleepAtEof`，`OnTick` 里的 `CheckSleep()`；到点先 toast 再关窗，进度照常回写 |
| 预加载下一集 | `Services/NextEpisodePrefetch.cs`、`Views/PlayWindow.xaml.cs` | 按「距本集结束还剩多少秒」判断（设了片尾开始就按片尾起点算），剩余 ≤ 90 秒时后台取下一集播放源、读 512 KB 预热连接；切集（含播完自动接下一集）命中缓存就省掉一次取地址，失败退回普通切集。设置 → 播放可关；`DVPLAYER_PREFETCH_TEST=1` 放大阈值自检 |
| 片头片尾 | `Services/SkipMarkers.cs` | `%LOCALAPPDATA%\dvplayer\skip-markers.json`，按剧名（电影按条目 id）存 `introEnd` / `outroStart`，和 macOS 同格式 |
| 弹幕 | `Player/Danmaku.cs` | 弹弹play v2 签名（`Base64(SHA256(AppId+Timestamp+Path+AppSecret))`）→ JSON / XML 解析 → 写 ASS → `sub-add` + `secondary-sid`；电影没有集号时按片名找 `type == "movie"` 的条目 |
| 在线字幕 | `Player/OpenSubtitles.cs` | OpenSubtitles REST v1：搜索 → `/downloads` 取临时链接 → 存缓存 → `sub-add select` |
| 搜索历史 | `Views/SearchPage.xaml(.cs)`、`Services/AppSettings.cs` | `searchHistory` 存最近 10 条（最新在前、忽略大小写去重）；输入框为空（空态）时贴在标题下方、左对齐（和 macOS 同位置），点标签回到搜索框重搜，「清空」清掉记录 |
| 每日推荐 | `Services/DailyService.cs`、`Views/DailyPage.xaml`、`Views/DailyDetailPage.xaml` | 启动时抓 TMDB（要 API Key）/ 豆瓣热门，按天缓存 `daily.json`；电影 / 剧集两个 tab（只有一类时不出 tab），卡片只留「已订阅」和「在库」（在库为亮绿）；`MediaCore.Search` + 标题归一化匹配本地源，命中的点开进 `SeriesPage`，没命中的打开 `DailyDetailPage`（豆瓣 / TMDB 资料），在页内点「添加订阅」推到 MoviePilot（`POST /api/v1/subscribe/?apikey=`；不要带 Bearer，会被当成登录令牌校验）。TMDB 可单独填代理（只影响 TMDB），设置页在「内容与同步 → 刮削设置」，详见 [DAILY.md](DAILY.md) |
| Trakt | `Player/TraktClient.cs`、`Views/SettingsPage.xaml` | 设备码登录；token 存 `traktAccessToken` / `traktRefreshToken` / `traktExpiresAt`（DPAPI）；scrobble 挂 `time-pos` / `pause` / EOF / 关窗，串行发送；匹配优先 `TmdbId` / `ImdbId`（Emby 的 `ProviderIds`），没有才回落标题 + 年份；详情页「Trakt」菜单做评分 / 收藏 / 待看；打包内置 Client ID |

配置项都在 `Services/AppSettings.cs`：`videoAspect`、`danmakuEnabled`、
`openSubtitlesApiKey` / `openSubtitlesUsername` / `openSubtitlesPassword`、
`subtitleLanguages`、`traktEnabled` / `traktClientId` / `traktClientSecret`、
`tmdbApiKey` / `moviePilotUrl` / `moviePilotToken`（后两个凭据落盘时 DPAPI 密封）。弹幕凭据不在设置里：打包时由
`packaging/build-release.ps1` 从本地密钥文件读出来，以程序集元数据写进 exe
（详见 [SECRETS.md](SECRETS.md)）。

### 1.1 外观与主题色

- 外观三选一（跟随系统 / 深色 / 浅色），存 `AppSettings.Appearance`；`ThemeService`
  整窗换 `Palette.Dark.xaml` / `Palette.Light.xaml`，控件走 `DynamicResource` 即时重绘。
  播放窗固定深色，只跟主题色、不跟深浅。
- 主题色 7 个预设 + 自定义 hex：只存主色，`AccentTheme` 按 HSL 派生强调 / 深字 /
  淡底 / 反白四档，保证浅色对 `#F4F5F7`、深色对 `#1F1F27` 都 ≥ 4.5:1。
- 选中态统一「主题色淡底 + 深字」，开关旋钮白色。
- 详情页整页铺一张图（高度取 `PageScroll.ActualHeight`），同源模糊 26%→68%，
  分档黑纱压暗，底边用 `HeroScrimBrush` 收进页面底色；有图时文字一律白色。
  资源区只有一个来源时也显示那一行，箭头隐藏。
- 自检：`--appearance light|dark|system`、`--accent blue|7C3AED|custom:3B82F6`，都不写回设置。

### 1.2 毛玻璃分层

参考 glass-player 的视觉语言做了一层「玻璃」，但**没有**抄它的抓屏折射
（`WDA_EXCLUDEFROMCAPTURE` + CPU 折射会让窗口从截图 / 录屏里消失，正好废掉
`--screenshot` / `--play-shot` 的回归）。用的是 Win11 原生 Mica + 手绘高光边。

- 主窗 `WindowBackdropType="Mica"`、窗口 `Background="Transparent"`：Mica 画在
  窗口背景下面，只有半透明的地方才透得出来。内容区 `Frame` 仍是不透明 `BgBrush`
  （详情 / 每日推荐那几条 hero 渐变的收尾就是页面底色，不能半透明），所以只让
  侧栏吃 Mica。
- 色板新增 5 个 key：`WindowGlassBrush`（侧栏半透明底）、`CardGlassBrush` /
  `CardGlassHoverBrush`（卡片玻璃面）、`CardRimBrush`（顶部高光边——玻璃感主要靠
  它和 1px 描边，不是靠透明度）、`AccentGlowBrush`（侧栏底部强调色光晕，换色时由
  `ThemeService` 重算）。
- 不支持 Mica 的机器（Win10）由 `ThemeService.ApplyGlassFallback` 把
  `WindowGlassBrush` 换成实色 `SidebarBrush`，避免半透明底下露出一片发灰的桌面。
- 卡片样式 `MediaCard` / `PanelCard` 换成玻璃面 + `CardRimBrush` 描边。面板**不加**
  `DropShadowEffect`——那会让整块子树的文字失去 ClearType、正文字发虚。
- 导航选中：强调色淡底胶囊 + 左侧 3px 强调色竖条（「一处最响」）。
- 播放窗浮层统一走一套「浅玻璃」（`PlayWindow.xaml` 里的 `PlayGlass*`）：控制条胶囊
  `ChromeGlass` 闲置 `#80000000`（50%）、鼠标压上来 `#A6000000`，和右侧截图 / 选集圆钮同色；
  控制条按键、侧面板、右键菜单（`PlayContextMenu` / `PlayMenuItem`）都用同一族透明底
  （面板 / 菜单 `#A6000000`，按下 `#BF000000`），不再混用实色深底 / 白色 tint。
  底层那条 230 高的黑渐变保留、负责在亮画面上压对比度；
  窄窗把边距设在胶囊上（`ChromeGlass.Margin`），`ChromeStack` 只留固定内边距。
- 自检：`--appearance dark|light` 起窗后读 DWM `SystemBackdropType` 应为 `2`（Mica），
  真机截图里侧栏能透出壁纸色即为生效。

## 2. 播放后端：自建共享链接 mpv（子进程默认）

`mpv\` 里是 `scripts/windows/build-mpv-shared.sh` 从源码编出来的**共享链接**
mpv：`mpv.exe` 3.3 MB，旁边 37 个 DLL（FFmpeg / libplacebo / libass /
libbluray / libdvdnav / shaderc / dav1d…），整个目录 65.8 MB。官方 shinchiro
构建是单文件静态 116 MB，换成自建后 portable zip 从 115.0 MB 降到 89.9 MB、
setup 从 83.5 MB 降到 64.5 MB。版本组、编译选项和实测数据见
[ADR-0012](adr/0012-windows-libmpv-backend.md)。

默认是子进程：`mpv\mpv.exe --wid` + 命名管道 IPC。打包时用
`-Backend libmpv` 可以换成进程内的 `libmpv-2.dll`（C API，仍然是 `wid`，不是
render API），运行时再设 `DVPLAYER_MPV_BACKEND=libmpv` 才会走这条路。自建
构建里 `libmpv-2.dll` 也是共享链接的（3.3 MB），依赖同一批 DLL。默认仍保持
子进程（崩溃隔离），DV P7 FEL 两个后端都真机验证过。

日志：mpv 自己的日志两个后端都写到 `%LOCALAPPDATA%\dvplayer\mpv.log`
（进程内后端靠 `log-file`，子进程靠重定向 stderr）；进程内后端还有
`mpv-shell.log`，放壳侧的初始化 / 选项错误。

应用自己的运行日志是 `%LOCALAPPDATA%\dvplayer\player.log`（超过 4 MB 轮转成
`player.log.1`），时间戳带日期和毫秒。每次启动先写一行版本 / 核心 / 系统 / 源数量，
再写配置路径；每个源建连前写一行

```
connect <名称> id=… kind=emby base=http://host:8096 user="alice" pass=set(8) proxy=-
```

建连结果写

```
source <名称> (emby) -> fail in 812 ms: api error 401: Invalid username or password.
```

口令只记有没有和多长（能看出粘贴时多带了空格 / 换行），不记原文。错误文本里带
HTTP 状态码；登录请求被反代重定向（http → https）时还会追加最终地址和提示，
用来区分「地址不对」和「账号真不对」。核心里的 `eprintln!` 不进 player.log，
从 cmd / PowerShell 启动 `DvPlayer.exe` 才能在窗口里看到。

## 3. Windows 侧的落点与差异

### 3.1 应用与更新

- **页面菜单没有子菜单**：WPF 的 `DarkMenuItem` 模板没有 `Popup` / 箭头，所以
  主界面里 Trakt 的评分是**连开一层菜单**（先点「评分」再选分数）。
  播放窗的 `PlayMenuItem` 模板带 `PART_Popup` / 箭头，「更多」里的画面比例、
  定时关闭、音频输出（含 HDR 亮度参考）以及窄窗的音轨 / 字幕 / 倍速都是**真子菜单**。
  所有层级共用 `MenuEntry` 树和同一个 `ShowMenu` 入口：同一时间只开一个冒层菜单，
  旧菜单收干净之后才开新的，不会再出现两个菜单叠在一起。
- **Trakt 的 token 放在配置文件里**：macOS 单独存 `trakt.json`（0600），Windows
  放进 `settings.json` 的 `traktAccessToken` / `traktRefreshToken` / `traktExpiresAt`，
  和其它凭据一样在存盘时走 DPAPI 密封。设置页的「Trakt」分段用设备码登录，
  不需要在 App 里输 Trakt 密码。
- **启动页跟着设置走**：`Settings.StartPage` 对应侧栏那一项（`daily` / `records` /
  `search` / `settings`，默认服务器）；选「上次打开的媒体库」时没有对应菜单项，
  `SelectNav("last")` 直接开 `LastSourceId` 那个源的媒体首页（记录不存在或源已删就
  退回服务器页）。老配置里的 `libraries` 归一到服务器页，不会出现「选中服务器却
  显示某个源首页」。
- **启动检查更新 / 「关于」页**：应用启动后在后台查 GitHub Releases 的 latest
  （15 秒超时；成功结果按当前版本缓存 10 分钟，失败 / 断网不缓存）；有新版就在
  左下角版本号下面加一行「可更新 vX」，点它进「设置 → 关于」。「关于」页显示
  应用 / 共享核心版本、完整项目地址（点开系统浏览器）和更新状态，发现新版本时
  按钮变成「下载更新」。所有行共用一个 `Grid`（110 / * / Auto 三列），值列不会
  一行一个缩进；「已连接」这类能从侧栏状态点看出来的信息不重复放。启动更新弹窗
  读取 Release 正文并展示「更新内容」（分组标题 + 圆点条目，超高时卡内滚动，
  最多 40 行，`UpdateNotes.Parse` 与 Android 同口径）。
- **主窗口启动尺寸跟着工作区**：设计稿 1440×900 是按 100% 缩放算的，
  125% / 150% 缩放的笔记本工作区只有 1000×600 多 DIP，按原尺寸居中会把窗口
  顶出屏幕上方（顶栏和右上角三个按钮点不到）。`MainWindow.FitToWorkArea()`
  在构造时把宽高夹到「工作区 − 32」，`MinWidth` / `MinHeight` 同步放宽，
  位置仍交给 XAML 的 `CenterScreen`——只要尺寸不超过工作区，居中就不会算出
  负的顶边。回归：`--window-test` 会打印几组典型工作区的验算
  （`适配 1080p@150% 工作区=1280x693 → 窗口=1248x661 居中顶边=16 越界=否`）。
- **关闭到托盘**（默认打开）：设置 → 通用 →「关闭时最小化到托盘」打开后，点右上角 × 只是
  隐藏主窗口，连接留着；托盘常驻图标（`Shell_NotifyIcon`，不引 WinForms，
  免得自包含包多带十几 MB），左键单击 / 双击显示主界面，右键菜单是应用自己的深色
  菜单：「显示主界面 / 退出」（套 `AppTheme` 的 `DarkContextMenu` / `DarkMenuItem` /
  `DarkMenuSeparator`，和媒体库右键菜单同一套模板）。**正在播放时关主窗口不影响
  播放**：播放窗是独立窗口，主界面收进托盘后它照常显示、继续播（日志
  `players=1`）；从托盘回来主界面只是重新显示，播放不用手动继续。带 `--` 参数
  的自检不受影响（跑完照常退出），否则截图 / 播放自检会被拦在托盘里。回归：
  `--tray-test <目录> --play <id>`，日志
  `icon=created` / `icon rect=...` / `persisted=True` /
  `player ready=True paused=False pos=...` /
  `after close visible=False ... player paused=False shown=True` /
  `after close player ... pos=<比关闭前更大>` /
  `menu open=True items=显示主界面/退出` /
  `after show ... player paused=False`；同目录的 `tray-menu.png` 应该是深色底。
- **单实例**：普通双击只允许一个进程。已经在跑时（窗口显示着或在托盘里都一样），
  第二次启动只广播一条自定义窗口消息把已有实例叫出来（`ShowFromTray`），进程直接
  `Environment.Exit(0)`，不会再多一个主窗口 / 托盘图标。注意不能用 `Shutdown()`：
  它返回后 WPF 仍会按 `StartupUri` 建一次主窗。带 `--` 参数的自检不参与单实例，
  远程回归连着跑不受影响。回归：先启动一个实例，再启动第二个，日志应有
  `single instance: already running, activating it` 和 `window shown from tray`，
  进程数始终是 1。
- **托盘图标**：用 `ExtractIconEx` 从 exe 内嵌资源取图标——`LoadImage` 不能直接读
  exe，之前失败后 `hIcon=0`，通知区域只剩一块空白。`shell32` 的
  `Shell_NotifyIconGetRect` 能确认图标真的注册到了通知区域（`--tray-test` 会打印
  `icon rect=...`）。Windows 11 默认把新图标收进「^ 显示隐藏的图标」面板，
  想让它常驻任务栏就在系统设置里把 DV Player 拖出来。

### 3.2 播放窗

- **顶栏状态与置顶**：右上角显示缓存 / 下载速度（mpv `cache-speed`，低于
  0.05 MB/s 不显示，和 macOS 同一阈值），旁边是窗口置顶图钉：置顶时图钉换成
  强调色，浮层和视频层两个窗口同时 `Topmost`，状态落 `settings.json` 的
  `alwaysOnTop`，下次开播放窗还是置顶。片名从左边 18 开始、占按钮组剩下的宽度
  （超长才 `CharacterEllipsis`），右侧速度 / 图钉 / 窗口按钮按内容宽排。以前片名
  居中再左右各留 150：竖屏短剧窗口只有 420 来像素时标题被截断，左边还空一大块。
  右上角的窗口按钮（图钉 / 最小化 / 最大化 / 关闭）按 Windows 11 系统标题栏尺寸做：
  46×32、直角、图标 10 号，悬停 `#1AFFFFFF`、关闭悬停 `#C42B1C`；顶栏高度也收到
  32，四个按钮贴满顶栏、贴到窗口右上角（没有上下 / 右边的留白），和系统窗口放一起
  看不出差别；窄窗（宽度 < 700）顺手把缓存速度文本收掉，把宽度让给片名；
  回到宽窗按记下的 `cache-speed` 恢复显示（不等 mpv 下一次推送，暂停 / 本地缓存
  时它不推这个属性）。片名容器用 `Grid` 不用水平 `StackPanel`：StackPanel 量孩子
  给的是无限宽，`TextTrimming` 在无限约束下不生效，长片名会整行排出去压到右边
  窗口按钮上（之前靠 `MaxWidth=560` 兜着，去掉后必须换成有限约束）。
  回归：`--play <id> --play-narrow-shot <png>`（430×760 窄窗）看标题靠左且完整、
  按钮不挤；同一目录还会存 `narrow-long.png`（塞一条超长片名），日志
  `long title ... overflow=False` 核对标题右边缘没越过按钮左边缘；
  顶部深色渐变单独铺在 `TopBar` 外面（`TopScrim`，到 100 高才完全透明）：以前它是
  48 高顶栏的子元素，超出部分被顶栏裁掉，48 处留一条硬边，竖屏窗口放大后看着像
  给顶栏套了个框。`--play <id> --play-start 0 --play-shot <目录>` 看 `play.png`；
  置顶用 `--play <id> --play-pin --play-shot <目录>`，日志应有
  `pin test click1 … topmost=True surface=True`。
  **图钉关着时，控制条自动隐藏不能把播放窗重新激活，也不能动别人的焦点**：
  `AnimateChrome(0)` 只在播放窗是前台窗口（`IsActive`）时才 `ParkChromeFocus()`。
  以前无条件收焦点：更早的版本直接 `Focus()` 窗口，WPF 的 `Window.Focus()`
  会把窗口激活、提到最前；现在这条路是 `Keyboard.ClearFocus()` + 把焦点停到
  `Root`，但 `Keyboard.ClearFocus()` 是**全局**的，会连着把主界面 / 设置页输入框
  的焦点一起清掉。控制条每次显示又都会重置 3 秒隐藏计时器，于是用户点回主界面/
  设置页后，计时器一到点就走到这里，播放窗抢回前台压在库窗口上——图钉开没开都
  一样。只有 DvPlayer 自己的窗口会中招：别的程序在前台时会被系统前台锁挡住。
  回归：图钉关 → 鼠标划过播放窗让控制条出现 → 3 秒内点主界面 → 等 5 秒，主界面
  应一直是前台（`GetForegroundWindow` 不变），播放窗仍在主界面下面；再在主界面
  输入框里打字，控制条隐藏时焦点不应丢。
- **键盘快进**：← / → 各 10 秒，按住 Shift 是 30 秒（和 macOS 一致）。事件用
  `PreviewKeyDown` 挂在窗口上——以前用 `KeyDown`，点过进度条后焦点在 Slider 上，
  左右键会被滑块自己吃掉。回归：`--play <id> --play-keys --play-shot <目录>`，
  日志应有 `key test right … delta=10.x` / `key test shift-right … delta=30.x`。
- **选集面板「已看」角标**：`EpisodePanel` 每行缩略图右上角画「已看」角标，口径
  和详情页选集卡同一条——`isWatched == true`（Emby / 飞牛 `watched` 透传）**或**
  播放记录进度 `progress >= 0.995`（和历史「看完不画进度条 / 不续播」同一阈值；
  duration 缺失时核心给 `progress = 0`，不算已看）。`PlayEpisode.Watched` 由
  `Playlists`（续播）和详情页 `BuildPlaylist`（EpisodeTile.IsWatched）带进播放窗；
  原盘标题没有这个概念，不画。Android 详情页暂不动（不一致可接受）。
  回归：`--play-record <序号> --play-wait 12`，看 `play-record-episodes.png`
  里对应行的绿色「已看」角标。
- **打开 / 切集遮罩**：`PlayWindow` 的 `OpeningCover` 一直是不透明黑，首帧判定看
  「播放位置真的推进」（`time-pos > 起播点 + 0.5`，片头跳过后从跳到的位置算），
  慢网络下 `time-pos` 停在续播点不会误收黑底；期间黑底中间一直是带转圈的
  「正在加载…」胶囊（和播放中「正在缓冲…」同一套胶囊样式），同时播放器壳
  （顶栏片名 + 右上角窗口按钮 / 右侧截图·选集 / 底部控制条）已经亮出来，
  点播放直接看到播放页在加载，而不是单独的连接过渡页。壳的命中测试在
  `_ready=false` 时照旧关着，只有右上角窗口按钮可点；首帧到达后黑底连同
  加载胶囊淡出 180ms，壳保持可见并开始正常闲置计时。
  打开阶段按住黑底任意位置都能拖窗口，单击只是选中窗口、不切暂停；
  鼠标指针照常显示箭头（贴近四边换成改大小光标），
  不会因为 `_chromeVisible=false` 被设成 `Cursors.None`。
  打开阶段在黑底上**双击是最大化 / 还原**，不是全屏：全屏会把顶栏和右上角三个
  按钮一起收掉，窗口也没法拖，指针会跟着消失；最大化符合 Windows
  习惯，也保住了这几个操作入口。全屏里切集（`_ready=false`）同样不再把指针设成
  `Cursors.None`，`AnimateChrome` / `SetChromeOpacity` 淡出时也不会。
  **播放中**卡住（mpv `paused-for-cache`，停超过 400ms）则在画面中间浮一个
  「正在缓冲…」小胶囊，画面、控制条都不盖掉。回归：`--play <id> --play-cover-shot
  <目录>`（配合 `DVPLAYER_OPENING_HOLD=1` 假装首帧不来，截 1.5 / 12 / 31 秒三张）。
- **最大化 = 真正全屏**：出画后点右上角最大化进的是全屏，不是
  「铺满工作区」：窗口改成整块显示器（含任务栏区域），浮层和视频层一起置顶，并用
  `ITaskbarList2.MarkFullscreenWindow` 通知系统；全屏里右上角的最小化 / 最大化 /
  关闭收掉，退出用回车 / F11 / Esc / 底部全屏按钮（菜单开着时 Esc 先收菜单，
  再退全屏，最后关窗）。窗口在前台时任务栏让位
  （`WindowFromPoint` 打在任务栏位置命中的是播放窗），退回窗口态后任务栏和右上角
  按钮都回来。打开阶段（黑底）最大化仍只铺满工作区；从那里再进全屏时，退出全屏
  会还原到最大化之前那次的大小（而不是停在铺满工作区、标记却写着「最大化」）。
  回归：
  `--play <id> --play-fullscreen-shot <png>`，日志应有
  `fullscreen on bounds=0,0 <显示器宽高> topmost=True surface=True`、
  `fullscreen cover covered=True`、`exit fullscreen ... bounds=<窗口宽高>`、
  `windowed cover covered=False`；同目录的 `play-fullscreen.png` 没有窗口按钮，
  `play-windowed.png` 有。
  键盘回归：`--play-file <样片> --play-fullscreen-keys <目录>`（真实 `keybd_event`），
  日志应有 `fullscreen key enter-on fullscreen=True`、`esc-exit fullscreen=False closed=False`、
  `enter-off`、`f11-on` / `f11-off`、`panel-enter-check`（面板开着时回车仍能切全屏）、
  `panel-closed ... fullscreen=True`、`text-enter` / `text-esc`（输入框聚焦时不动全屏、
  Esc 只收面板）、`stale-after fullscreen=False`（面板已收但焦点残留搜索框时 Esc 仍退全屏）、
  `menu-esc ... isOpen=False fullscreen=True`、最后 `after-esc-exit fullscreen=False` 与
  `after-esc-close ... closed=True`。输入法激活时 WPF 会把按键报成 `ImeProcessed` / `System`，
  `OnKeyDown` 用虚键码（`VirtualKeyOf`）解码，不能只看 `e.Key`；菜单 Popup 是独立窗口，
  开着时也在 `OnOpenMenuKeyDown` 里接管 Esc / F11 / 回车。
- **控制条 / 面板 / 菜单一起收**：5 秒没操作就淡出，鼠标停在控制条、顶栏、右侧
  截图 / 选集、右侧任一开着的面板、或者壳的菜单（含二级子菜单）上都算「还在操作」，
  计时器重置，不收起。真空闲时把开着的菜单和右侧四个面板一起收掉，再淡出控制条
  （面板不做淡出，直接收）。**同一时间只留一层浮层**：开菜单会收掉右侧面板，开面板
  也会收掉菜单，不会出现「弹幕设置面板 + 倍速菜单」这类双菜单。右侧面板的高度跟着窗口算，底边夹在控制条上沿
  （`ChromeTop`）以上，矮窗口里占满可用高度，不压控制条。
  单击画面空白 = 收菜单 / 面板 + **切换控件显隐**：控件正显示时单击，延迟到双击
  窗口过期（`SurfaceChromeHideDelayMs = SurfaceDoubleClickMs + 150`）再隐藏——期间
  来了第二下就算双击，隐藏被取消，单击不会抢在双击前面。控件被单击藏起后
  （`_chromeSleeping`）鼠标移动不再整屏唤出，而是**按位置分区唤出**：到顶部
  （`TopBarHeight + 16`，片名 / 状态 + 右上置顶 / 最小化 / 最大化 / 关闭）只亮顶部组，
  到右侧中间带（约 96px 宽）只亮截图 / 选集，到底部（`ChromeTop - 16` 以下）只亮
  底部控制条；移到中心空白只恢复指针，离开触发区对应组淡出。鼠标移动时指针始终
  可见，5 秒无操作后连同已唤出的分区一起收起；下一次点击画面 / 按键才全量显示三组。
  闲置到点自动隐藏走同一套分区唤出。盘内菜单 / 打开黑底期间窗口按钮保持可见可点。
  **1 秒内双击**才暂停 / 播放
  （`SurfaceDoubleClickMs = 1000`，自己记时间戳，不用系统 500ms 的 `ClickCount`）。
  双击不再切全屏，全屏走 F11 / 全屏按钮。回归：`--play-file ... --chrome-shot
  <目录> --play-bounds 1092x614`，日志应有 `chrome shot click-single paused=False`、
  `click-double paused=True`、`menu-hover ... menuOpen=True`、`menu-closed ...
  visible=False`、`submenu ... open=True root=True`、`click-panel ... subtitle=Collapsed`，
  以及 `panel ... panelBottom < chromeTop`；`--play-input <目录>` 日志应有
  `double-click paused=True`、`single-click hide chrome=False sleeping=True`、
  `hover-after-hide chrome=False sleeping=True hover=None cursorHidden=False`、
  `hover-bottom ... hover=Bottom top=0 right=0 bottom=1`、`hover-right ... hover=Right
  right=1`、`hover-top ... hover=Top top=1`、`hover-leave ... hover=None top=0 right=0
  bottom=0`、`single-click show chrome=True ... pausedUnchanged=True`。
  控制台会话锁屏时合成鼠标事件进不来、`--play-input` 会整条失败（截图是锁屏界面）；
  这种时候用 `--play-click-probe <目录>`——进程内模拟探针，直接调真实 MouseUp 的
  同一条判定入口 `HandleSurfaceClickUp`，不走 SendInput，锁屏也能跑；日志应有
  `probe single-click hide chrome=False sleeping=True`、`probe hover-center ...
  hover=None cursorHidden=False`、`probe hover-bottom ... hover=Bottom ... bottom=1`、
  `probe hover-right ... hover=Right ... right=1`、`probe hover-top ... hover=Top ...
  top=1`、`probe hover-leave ... hover=None ... top=0 right=0 bottom=0`、
  `probe single-click show chrome=True`、`probe double-click paused=True`、
  `probe slow-double-click ... toggled=True chrome=True`，截图 `probe-shown.png`
  （控件在）/ `probe-hidden.png`（控件全隐）。
- **续播取较长的进度**：电影 / 视频在同一部片的其它源或 Trakt 上看得更多时，按
  百分比取较长的那条，用当前源片长换算；剧集按「同季同集号」到其它源找同一集
  （集号优先，未刮削目录按数组顺序取第 N 集），只认 1%–99.5%，另一源已看完的集
  不覆盖。片长兜底：`PlaySource.duration` → 当前集 `RuntimeSeconds` → 详情
  `RuntimeSeconds`；差不足 1% 保留本地，≥99.5% 视为看完从头播。Trakt 位置由
  `/scrobble` 维护，详情页只读 `/sync/playback`。回归：`resume merge … /
  resume keep own …`、`cross episode E20 best=…` 落 `player.log`。
- **进来就定位到续播集**：详情页算出的续播集（进度 1%–99%）除了决定播放目标，
  还让 `EpisodeTile.IsActive` 亮起（集卡强调色描边、集号变色；进度条往里缩 4px、
  高亮集改成白色，免得和描边连成一条；≥99.5% 算看完，不画进度条、也不续播），
  「播放」按钮写成
  `播放 第 20 集 01:47`；`AutoScrollToResume()` 在布局完成后把该集滚到选集行
  最左边，只做一次（补页 / 刷新不会把用户自己滚的位置拽回去）。续播集落在后面的
  分页时，`AppendEpisodesAsync` 拿到那页后再定位。回归：`--series <剧集 id>
  --series-wait 30`，`series.png` 里第一张卡是描边的 E20、按钮带「第 20 集」。
- **集数多时的快捷选集**：一季超过 30 集，选集标题下面多一排 `1-30 / 31-60 …`
  段按钮；点一下把横向选集行滚到那一段的第 1 集（还没拉到页先补，状态栏写
  「正在加载第 31-60 集…」），被点的段高亮。段按钮**放不下就换行**（`WrapPanel`），
  不用横向滚动——这行没有箭头，滚到后面就点不回前面的段了（827 集时 28 段铺 3 行）。
  换行后每个段按钮留了 8 px 下边距，两排之间不会贴在一起。
  切季会清掉高亮；没点过时高亮跟着续播点所在的那段。回归：`--series <id>
  --series-scroll 520 --range 301`，`series-range.png` 里集行从 E301 开始、
  `301-330` 高亮。
- **播放打开失败**：取地址失败或 mpv 启动失败时窗口不关，黑底上留「播放失败 +
  原因」和「重试 / 关闭」。重试分两种：还是占位源（手上没有地址）就重新向核心
  要一次播放地址，已经有地址就按原参数重开 mpv；重试时才发现是原盘，会关掉占位窗
  换成原盘窗口。回归：`--play bogus --play-fail-shot <目录>`，日志里应有
  `play open failed` / `play retry`，截图为窗内错误面板（不关窗）。
- **Emby 进度上报走播放会话**：`Sessions/Playing`（注册会话）→ 每 10 秒
  `Sessions/Playing/Progress` → 关窗 / 播完 `Sessions/Playing/Stopped`。
  实测那台 Emby 的反代对 `/Users/{uid}/Items/{id}/UserData` 返回 404，而且只发
  `Progress` 不落盘；`Stopped` 之后 `UserData.PlaybackPositionTicks` 才会更新。
  关窗时等一下这次上报（`wait: true`），否则进程退出会把后台任务带走。
  回归：播放 80 秒后关窗，`player.log` 出现 `report ok ... stopped=True`，
  服务器该条目的位置同步到 ~73 秒。
- **播放结束回详情刷新**：详情页的 `PlayAndWaitAsync` 等播放窗真的关掉后才调用
  `RefreshAfterPlaybackAsync`，清详情 / 播放源缓存并重取；否则起播那一刻服务端
  还没收到新进度。自检：`--series-play [秒]`（可配 `--series-play-start <秒>`），
  产物 `series-after-play.png`；日志应有 `series play open` → `series play closed`
  → 新的 `detailMs`，续播秒数与「资源」卡进度一致。

### 3.3 服务器、详情与记录

- **点服务器卡片直接进源首页**：卡片整块可点（悬停提亮、手型光标），单击就进这个源
  的媒体首页；卡片里的编辑 / 删除按钮不触发打开，拖动排序时（`_sourceDragging`
  为真）也不打开，松手只换位置。回归：点「公司」卡片 → 进它的媒体首页；点编辑 →
  出编辑表单、页面不跳；拖第一张到第二张 → 顺序互换且仍在服务器页。
- **服务器图标**：服务器卡片和侧栏名字左边都显示源自己的图标。飞牛用官方牛头
  （品牌蓝底 + 白色剪影），Emby 用官方 app 图标（绿菱形 + 白三角），Jellyfin 用
  官方标志（紫 → 青三角），WebDAV 用项目历史标志（蓝云 + web DAV 字样，
  取自 homarr-labs/dashboard-icons，Apache-2.0），本地 / SMB / NFS 各是
  文件夹 / 共享 / 硬盘。Emby / Jellyfin 不再自己画三角，直接取官方素材。图标由
  `scripts/make-source-icons.py` 生成到 `Assets/sources/`（macOS 打包用仓库里同一份
  `assets/sources/`）。侧栏的状态点从名字前面挪到图标右下角：连上绿点、失败红点。
- **Emby / Jellyfin 的报错按源类型显示**：两者共用同一份适配器，以前 Jellyfin
  源出错也写「Emby：」。现在 `EmbySource` 带一个 `label`，Jellyfin 显示
  「Jellyfin：…」。回归：加一个 Jellyfin 源、用户名密码都留空，状态行是
  「连接失败：Jellyfin：用户名或 API Key 至少填一个」。
- **网络服务器代理**：服务器表单新增「HTTP 代理（可选）」，只对飞牛 / Emby /
  Jellyfin 显示，落 `settings.json` 的 `proxy`（空 = 直连，允许只写
  `127.0.0.1:7890`）。这个源的接口请求（核心 `http_client`）、海报下载
  （`PosterLoader` 按代理缓存 `HttpClient`）和播放（mpv `--http-proxy`）全走它；
  已配置过的老源会原样带过来。
- **多线路**：同类型源可再填若干「备用线路」，`base` 是当前线路、`lines` 是备用地址。
  连接失败时核心按「当前 → 备用」顺序自动重试，成功的那条写回 `settings.json`，
  下次启动先试它；卡片上的线路按钮可以手动切换。只对飞牛 / Emby / Jellyfin 生效，
  SMB / NFS / WebDAV 挂载和本地目录永远只用 `base`。建连超时 8 秒：
  拒绝连接 / 不可达的线路很快失败；能建连但服务端不回包的线路仍按 30 秒
  总超时算。
- **详情页一次取全**：`MediaCore.MediaBundle` 一次拿媒体信息 + 播放源（核心
  `dv_hub_media_bundle`），飞牛共用 `/play/info` + `/stream`（`/stream` 按
  media_guid 缓存 30 分钟，重播只再取 `/play/info`）；Emby / Jellyfin
  详情请求已带 `Fields=MediaSources`，直接复用条目里的版本信息跳过 `PlaybackInfo`，
  服务端没给时仍回退原 POST。轨道清单在核心缓存
  30 分钟，重进详情只取续播点；播放回写后核心会清掉详情缓存，看完一集回详情
  「继续观看」不会还指着上一集。
- **海报按显示尺寸取**：`PosterLoader.LoadAsync(path, width)` 把宽度传给
  `ImageSource(path, width)`（核心 `dv_hub_image_source_w`），飞牛走 `?w=`、
  Emby / Jellyfin 走 `maxWidth`；磁盘缓存按完整 URL（含宽度）分开存。
- **详情 / 海报缓存都有上限**：`DetailCache` 每个快照含详情 + 演职 + 季集，
  120 秒 TTL 之外再加 24 条上限，按最近最少使用淘汰（`Put` 时顺手清过期）。
  `PosterLoader` 的内存缓存留 240 张；磁盘缓存
  （`%LOCALAPPDATA%\dvplayer\cache`）在启动后第一次取图时后台清一次，超过 30 天
  或总量超过 256 MB 就从最旧的开始删，顺带清掉停了一小时以上的 `.part`。
  回归日志：`poster cache 255MB`。
- **源首页每行默认「添加时间」倒序**：首页每个库的预览显式传
  `sort=added&descending=true`（飞牛 → `create_time DESC`，Emby →
  `DateCreated` 降序），和点进库里的默认排序一致。以前不传排序，各家服务器用
  自己的默认值（飞牛的默认是入库倒序，别的版本 / 别的源不一定），
  nas 的库看起来就和飞牛不一样。
- **从详情页返回保留列表状态**：`LibrariesPage.KeepAlive = true`，GoBack 回来时沿用
  同一个页面实例，网格的类别 / 排序 / 风格 / 分页和滚动位置都还在；`OnLoaded`
  发现是同一份连接数据时只调 `RefreshBrowseAsync()` 重拉已加载的页（不重置筛选、
  不跳回顶部），别整页重建。
- **详情页链接**：链接区固定先「豆瓣」（按片名搜索），`MediaDetailDto.TmdbId` /
  `ImdbId` 有值时再加「TMDB」（`themoviedb.org/{movie|tv}/{id}`）和「IMDb」
  （`imdb.com/title/{id}/`）。Emby / Jellyfin 取 `ProviderIds`；飞牛取详情
  的 `imdb_id` 和 `trim_id`（`tm<数字>` 电影 / `tt<数字>` 剧集，去前缀就是 TMDB
  id，见 `FNOS-API.md` §4.3）。未刮削的 `Directory` 没有 id，只显示豆瓣。
- **详情页 genre 行**（TagBar 下、简介上）：点分隔的风格名，`LibrariesPage.GenreLabel`
  映射中文、没收录的原样显示；per-item genres 由 core 各源提取（`MediaDetailDto.Genres`），
  源没给数据时整行收起（不留空行 / 占位），前景色跟技术徽标同一套（图上白字 / 页底弱化色）。
- **详情页「文件信息」**：放在媒体信息之后，三行——文件大小、添加日期、位置。
  电影 / 单集显示完整文件路径；剧集 / 季的「位置」是目录，大小 / 日期不显示
  （拿某一集的数据当整部剧会误导）。数据都在 `MediaInfo`：飞牛取 `/stream` 的
  `file_stream.path` / `size` / `create_time`，Emby / Jellyfin 取
  `PlaybackInfo` 的 `Path` / `Size` 和条目的 `DateCreated`，本地源直接 stat
  文件（创建时间，系统不支持时退回修改时间）。大小按 1024 进制显示 `49.7 GB`，
  日期用 `yyyy-MM-dd`。
- **字幕菜单只写「语言 · 标题」**：`TrackPrefs.SubtitleLabel` 把 `chi` / `eng` 这类
  语言码翻成中文名，`HDMV PGS_SUBTITLE`、`subrip` 这类容器 / 编码标题和纯序号
  （`1`、`2`）当作没有标题；只有语言就只显示语言，两个都没有用「字幕 N」，
  重名再追加序号（`中文 1`）。mpv 只给容器标题时，按轨序从服务器的
  `MediaInfo.Subtitles` 补语言（原盘 / remux 的 `track-list` 常常 `lang` 为空）。
- **同目录外挂字幕**：`Services/SidecarSubtitles.cs` 在视频目录（不递归）找
  `srt/ass/ssa/vtt/sup/idx`，规则和 macOS 同一套（去分隔符互为前缀、多出部分
  全是数字才拒绝、语言从多出的整词认）。`MpvProcess` / `LibMpvProcess` 都带
  `sub-auto=no`，避免 mpv 再按同名加载一次。
- **外挂字幕要等 `path` 事件**：控制通道刚连上时 `sub-add` 会被 mpv 丢掉，
  所以观察 mpv 的 `path` 属性，文件加载后才 `AddSidecarSubtitlesOnce()`；
  之后按 `external-filename` 给轨补语言 / 标题，认不出语言写「外挂」。
  字幕偏好等外挂轨全部到齐再套用。回归日志：
  `sidecar subs 5: zh-Hans:…` / `sidecar tracks 1|zh-Hans|简体;…`。
- **服务端外挂字幕**：`PlaySourceDto.SubtitleStreams` 里 `IsExternal` 的轨带
  `Url`（核心拼 `/Videos/{id}/{mediaSourceId}/Subtitles/{index}/Stream.{format}`），
  播放器带源自己的请求头 / 代理下载到 `%LOCALAPPDATA%\dvplayer\cache\subtitles`，
  `path` 事件后 `sub-add`。`_pendingServerSubs > 0` 时不套用字幕偏好。
  `chs` / `cht` 记为「简体 / 繁体」，菜单显示「中文 · 简体 / 中文 · 繁体」。
  回归日志：`server subs 2: chs:ass:0, cht:ass:1` / `server subtitle …`。
- **弹幕轨按文件名认**：`sub-add` 在 JSON IPC 里不返回轨道 id，Windows 的
  `MpvIpc` 也没有命令回复，所以靠 `track-list` 推送，按
  `external-filename` 含 `DVPlayer-danmaku` 识别并排除出字幕菜单。
- **弹幕只挂第二字幕**：没有主字幕时把 `sid` 置 `no`；关闭弹幕时按加弹幕前
  记下的 `sid` 还原。
- **字幕搜索只下主字幕**：结果直接 `sub-add select`；弹幕还开着时再把
  `secondary-sid` 绑回去，两者同屏。
- **窄窗口只留一行**：窗口宽 < 700（竖屏短剧）时，`UpdateChromeLayout` 把静音 /
  音量 / 音轨 / 字幕 / 倍速 / 全屏收起来，只留传输 + 进度 + 「更多」；这些工具
  作为菜单项补进「更多」（音量 ±10，音轨 / 字幕 / 倍速 走同一棵菜单树的子菜单）。
  窄窗左右边距和两个时间标签同时收窄，进度条才留得下。
- **音频输出 / HDR 直通**：「更多 → 音频输出」列出 mpv `audio-device-list` 的
  设备（当前项打勾），加「音频直通」「HDR 直通」两个开关：直通写
  `audio-spdif=ac3,eac3,dts,dts-hd,truehd`，HDR 写 `target-colorspace-hint`。
  三项都落 `settings.json`（`audioPassthrough` / `hdrPassthrough` /
  `audioDevice`），`MpvProcess` 起 mpv 时当命令行参数带上，换集重启也保持；
  播放页「更多」的标题会带当前设备 / 直通 / HDR 状态。
- **动态范围徽标读实际输出**：`current-tracks/video` 的
  `dolby-vision-profile` + `video-params` 的 `transfer` → `DV P5/P7/P8`、
  `HDR10`、`HLG`、`SDR`，服务端刮削的 `ColorRange` 只在 mpv 还没回报时兜底。
  P7 再按 RPU 判 FEL / MEL：`PlayWindow.ProbeDolbyVisionIfNeeded` 在
  `_dvProfile == 7` 时后台调核心 `dv_probe_dovi`（只读码流前缀 8 MB，
  解析 `disable_residual_flag`），按条目缓存，徽标拼成 `DV P7 (FEL)` /
  `DV P7 (MEL)`；原盘 `bd://` 与探测失败都退回 `DV P7`。
- **本地文件夹源**：「服务器」页 → 添加 → 类型「本地文件夹」→ 选目录 →
  目录里的视频 / ISO / 解开的蓝光目录（含 `BDMV`）变成媒体库条目
  （卡片墙、详情、选集、继续观看全部统一，见 `LOCAL-SOURCE.md`）。核心按
  `Season 01` / `S01E02` 分季分集，`playSource` 给绝对路径；
  ISO 与 BDMV 目录条目 `disc=true`，界面再读标题。
  一个源可以加多个目录（「选择文件夹…」可多选，「+ 添加一个」再补一个），
  合并成同一套媒体库；某个目录不可用时只跳过它。同目录已刮削的 `.nfo` 与
  海报 / 背景图会一起读，详情页显示简介、评分、演职人员。
- **蓝光原盘**：ISO / BDMV 目录条目的标题列表来自 `mpv.com` 打开盘时 libbluray 打的
  `title: N (时长) (xxxxx.mpls)`，不自己挂 ISO；播放用
  `--bluray-device=<iso 或含 BDMV 的目录>` + `bd://mpls/<n>`，
  目录统一交给 `BluRayDisc.DevicePath()` 归一化。进度回写核心（本地源）。
  打开 ISO 进**盘里自带的菜单**（`--disc-menu` + `discnav`，见 `BLU-RAY.md`
  §5.4）：菜单画面和按钮高亮由 mpv 的 IG overlay 渲染，方向键 / 回车 / 鼠标
  转发给 libbluray 的按钮导航；点按钮后 mpv 自己切正片，壳不重开播放器。
  菜单期间壳的控制条 / 片名 / 右侧按钮全部收掉，只留右上角窗口按钮。
  菜单收起后条目 id 从 `iso:<盘>:menu` 绑到实际正片 `iso:<盘>:mpls<N>`，
  续播点才记得对。
  **BD-J 盘例外**：probe 日志里有 `BD-J Titles: N`（N>0）或
  `Playing without menus` 时菜单跑不起来，直接播最长正片（条目标题面板切），
  免得停在菜单背景视频、控制条又被收掉。
  **DVD 镜像**（`VIDEO_TS`）：蓝光探测读不到标题时，用 mpv 的
  `--dvd-device=<iso>` + `dvdnav://` + `--disc-menu` 进盘自己的 DVD 菜单，
  键鼠转发 / 控件收放和蓝光同一条 `discnav` 路；条目 id 是 `iso:<盘>:dvd`。
  自检：进菜单 `--disc-menu <iso> --disc-shot <目录>`，按菜单按钮
  `--disc-menu-keys=select,down,down,select`（逗号分隔）；
  DVD 的须知页常要先放几十秒，加 `--disc-menu-delay 35`；
  直接播某个标题 `--play-iso` / `--play-iso-title` / `--play-start`；
  只截「标题」面板用 `--disc-list` / `--disc-shot`。
- **搜索页只搜媒体库**：去掉「媒体库 / 记录」分段和本地记录搜索（`_recordIndex` /
  `SearchRecordsAsync` 一并删掉），和 macOS 一样只有一条跨源媒体搜索：结果数 / 失败源
  写在标题下方一行，输入框为空时显示最近搜索（也贴在标题下方，和 macOS 一致），行为不变。
- **记录页「通用」的收藏行**：继续观看下面接一行「视频收藏」（168×252 竖卡 +
  左右箭头，空时给一句提示），和 macOS 的通用页一致。三个分段面板的显隐统一走
  `ApplyTabVisibility()`：收藏是异步拉的，晚到时之前会直接把「收藏」整块设成可见，
  结果竖版海报盖在「继续观看」那一行上（像是记录串了图）。
- **记录页的卡片墙**：「观看」也是 `Controls/PosterGrid`（`CardRatio="1.7778"`
  = 16:9 横卡、`MinCardWidth="220"`），不再用固定 248 宽的 `WrapPanel`；
  「收藏」本来就是同一组件。`PosterGrid` 新增 `CardRatio` / `MinCardWidth`
  两个依赖属性，列数与卡片高度都由它们算，窗口变宽铺满、不留右侧空白。
  外层 `ScrollViewer` 里套一层 `StackPanel`，网格才能拿到视口宽度。
- **进度条三层**：`Views/PlayWindow.xaml` 里 `SeekHost` 垫三条 `Border`
  （未观看 `#3DFFFFFF` / 已缓冲 `#A6FFFFFF` / 已观看 `AccentBrush`），上面盖
  只画滑块的 `SeekBarHit` Slider；`UpdateSeekBars()` 按 `demuxer-cache-time`
  和当前进度算像素宽度。`demuxer-cache-time` 是绝对时间戳（实测缓存满时约等于
  片长：96.7 vs 96）。鼠标停在轨道上时 `SeekHoverLayer` 在光标处画竖线、上方
  浮出该位置的时间（`Format`，`mm:ss` / `h:mm:ss`）；移出、开始拖动、控制条
  收起时消失，悬停本身不 seek。
- **预加载下一集**：设置 → 播放 →「预加载下一集」，默认开。`time-pos` 按「距本集
  结束还剩多少秒」判断：设了片尾开始（`SkipMarker.OutroStart`）就按片尾起点算
  （到点就会跳过片尾接下一集），没设才按整片时长；剩余 ≤ 90 秒时
  `NextEpisodePrefetch` 后台调 `Playback.ResolveAsync` 取下一集地址，
  再用带同样请求头 / 代理的 `Range: 0-512KB` 请求把连接和服务器会话热起来；
  `SwitchToAsync` 先 `Take` 缓存，命中就不再查核心。播完自动接下一集也走同一条缓存。
  只预热、不预解码：预热失败或不命中就是原来的切集路径。日志
  `[Prefetch] trigger` / `ready` / `hit`。
- **缓冲大小可配**：设置 → 播放 →「缓冲大小」，`AppSettings.BufferSizeMb`
  默认 512，可选 256 / 512 / 1024 / 2048 / 4096；`MpvProcess` 映射成
  `--demuxer-max-bytes`（回看缓冲取一半），起播日志带 `buffer=<MB>MiB`。
  `DVPLAYER_BUFFER_MB` 可临时覆盖，自检时压到 8 才能看到「未缓冲」那一段。
- **硬件解码显卡可选**：设置 → 播放 →「硬件解码显卡」，默认「自动」。多显卡
  机器上从 DXGI 枚举出的适配器里选（`Services/VideoAdapters.cs`，
  `IDXGIFactory1.EnumAdapters1` + `GetDesc1`，跳过 WARP 软件适配器）。选中的
  描述写进 `AppSettings.VideoAdapter`，`MpvProcess` / `LibMpvProcess` 映射成
  `--d3d11-adapter`（mpv 按前缀、忽略大小写匹配，同时作用于 D3D11 渲染和
  D3D11VA 硬解）。`VideoAdapters.Match` 先找完全相等的描述，再容忍「驱动改名
  加了后缀」的单向前缀；命中多块或找不到（换机 / 拔卡）就回退自动，不会静默
  用错卡、也不会把播放搞坏；改完下次起播生效。
- **字幕样式可调**：设置 →「弹幕 / 字幕」→「字幕样式」，或播放页字幕菜单 /
  「更多」→「字幕样式…」。主字幕 `sub-scale` / `sub-pos`，辅字幕
  `secondary-sub-scale` / `secondary-sub-pos`（字号为主字幕 × 比例，位置
  0–100，0 最上、100 默认底部），默认 100% / 100、80% / 90，跨文件保留。`MpvProcess` / `LibMpvProcess` 起播时带上，
  播放中改由 `PlayWindow.PushSubtitleStyle` 走 IPC 立刻生效；弹幕占着
  `secondary-sid` 时不推 secondary，避免把弹幕一起缩小。
- **没有独立的字幕搜索面板**：受控环境里不方便做 380 宽的右侧面板，
  「搜索字幕…」在「更多」里就地弹出结果菜单（语言 + 发行名 + 下载数），
  点一条即下载并选中。

## 4. 远程自检

Windows 主机在 `D:\dvplayer`，没有 `.git`，改完用 zip + scp 覆盖
`apps\windows`，再 `dotnet build -c Release`。播放相关的自检走两个参数：

```
DvPlayer.exe --play <itemId> --play-series <剧容器 id> \
  --play-check D:\dvplayer\shots\feat \
  --play-features aspect:fill,mark:intro:8,mark:outro:16,danmaku,subtitle,menu,skipoutro,sleep:6 \
  --play-start 0
```

- `--play-start 0`：强制从头放，不接续播记录（`--play-shot` 也认这个参数）。
- `--play-record [序号]`：续播自检——拿观看记录第 N 条（默认第一条），走和
  「继续观看」同一条 `Playlists.PlayRecordAsync`，等 `--play-wait` 秒后截
  `play-record-episodes.png`，日志 `record episodes panel … rows=N` 核对选集
  真的拼进来了。
- `--play-record <序号> --play-episode <N>`：续播自检后再等价于点选集面板第 N 行
  （0 起）：换集 + 起播，等 9 秒再截 `play-record-episode-switch.png`；日志应有
  `--play-episode index=N picked=True` 和 `episode switch state …`，用来验证
  「继续观看」带进来的选集真的能换集。
- `--play <id> --play-series <容器 id>`：普通播放路径也会先拼选集再开窗（预加载下一集
  只在这种形态下生效）；配 `--play-start <秒>` 把起播点挪到片尾，可验「播完自动接下一集」。
- 带画面的验证要用 `scripts\windows\run-session2.ps1` 在交互会话里起：SSH 会话在
  session 0，mpv 建不了 swapchain，`time-pos` 一直没数据，播放进度和预加载都不会发生。
- `--play-keys` / `--play-pin`：真实键盘 / 鼠标事件验证左右键快进（含 Shift ±30）
  和右上角图钉置顶，结果看 `player.log` 的 `key test` / `pin test` 行。
- `--search-text <词>`：进搜索页直接带一个查询；`--search-history-pick <词>` 走
  「点历史标签」同一条路径（验证重搜与历史排序），`--search-history-clear` 走
  「清空」同一条路径。历史存在 `AppSettings.SearchHistory`。
- `--libs-test`：逐个媒体库往 `player.log` 写 `libs test` 行（总数 + 前 6 条的
  id / 标题 / 海报），用来核对多库时数据有没有串号——同一台服务器的不同库
  总数和条目必须不一样。
- `DVPLAYER_PREFETCH_TEST=1`：把「预加载下一集」的阈值放大到起播就触发，验证
  `player.log` 里的 `[Prefetch] ready` 和切集时的 `[Prefetch] hit`。
- `--gpu-list`：把 DXGI 枚举到的显卡写进 `player.log`（`gpu adapters: ...`），
  下一行 `gpu selected="..." resolved="..."` 是设置里的卡和它解析到的适配器
  （`(auto)` = 回退自动）；设置页的「硬件解码显卡」下拉读的就是同一份列表。
- `mark:intro:<秒>` / `mark:outro:<秒>`：**开窗前**写进 `skip-markers.json`，
  这样起播才走得到片头跳过。
- `--play-features` 的项：`aspect:<fit|fill|stretch|16:9|4:3>`、`sleep:<秒>`、
  `danmaku`（离线解析 + ASS 生成自检）、`subtitle`（搜索 + 下载整轮）、
  `menu`（截「更多」菜单到 `play-more.png`）、`submenu`（截字幕菜单到
  `play-submenu.png`，验证「语言 · 标题」文案）、`overlay`（垫黑截浮层，
  进度条 / 控制条看 `play-overlay.png`）、`skipoutro`。
- `audioout` / `audiotoggle`：打开音频输出菜单、切一次直通 / HDR 并写日志（无桌面自检用）。
- `frame`：让 mpv 把当前解码帧写到 `<目录>\video-frame.png`，锁屏 / 无桌面也能验真实画面。
- `--screenshot <目录> settings --settings-tab play`：设置页直接停在「播放」分组，
  核对缓冲大小这类项；`--settings-tab content` 停在「内容与同步」，`--settings-tab about`
  停在「关于」，核对版本 / 项目地址 / 更新状态（更新检查是异步的，切换后要等结果回来再截）。
- `--appearance light|dark|system`：这次运行强制用某个外观（不写回设置），
  配合 `--screenshot` 每页截深浅两套；设置页「通用 → 外观」里改会当场写入
  `settings.json` 并立刻换色板。
- `--accent blue|7C3AED|custom:3B82F6`：这次运行强制用某个主题色（预设 id
  或 hex，不写回设置）；设置页「通用 → 外观 → 主题色」里点色块或拖 RGB
  滑块会当场写回配置并立刻重绘。
- `--play-cover-shot <目录>`：抓打开遮罩。设 `DVPLAYER_OPENING_HOLD=1`（假装首帧
  不来）时，1.5 / 12 / 31 秒三张都必须是纯黑 + 播放器壳（顶栏片名 / 右侧按钮 /
  底部控制条）+ 中间带转圈的「正在加载…」胶囊，不能透出桌面。
- `DVPLAYER_BUFFERING_HOLD=1`：出画后强制显示中间的「正在缓冲…」小胶囊（验证播放中
  卡顿时只浮状态、不盖画面）。
- 结果全部写 `%LOCALAPPDATA%\dvplayer\player.log`，状态行类似
  `features state aspect=fill intro=8 outro=16 sleep=0:03 danmaku=... outroPrompt=Visible pos=16`。

### SSH 会话里的画面

远程 SSH 会话拿不到 D3D 交换链（mpv 报 `Failed to create swapchain … 0x887a0022`），
时间轴不会走，位置类的功能就验不了。设 `DVPLAYER_MPV_HEADLESS=1` 让 mpv 用
`--vo=null --ao=null`，不输出画面但照常按实时推进 `time-pos`。
**这个开关只给自检用**，正常启动不要设。

弹幕 / 字幕的真实接口需要凭据（弹弹play AppId + AppSecret、OpenSubtitles API Key）。
弹幕凭据是内置的：打包时写进 exe 的程序集元数据，用户不用填；设置页只有默认开
弹幕的开关。在线字幕仍在「弹幕 / 字幕」分组里自己填（API Key / 密码用
`PasswordBox`）：边输入边写 `settings.json`，卡片底部一行小字显示
「已配置 / 还没填全」。没配时「搜索字幕」只给一句提示，不联网。
离线自检用 `DVPLAYER_DANDANPLAY_BASE` / `DVPLAYER_OPENSUBTITLES_BASE` 指向本地
假服务器（仓库里 `scripts/windows/fake-player-api.ps1`，拷到主机上跑），可以完整验证签名之外的每条链路：
搜索、下载、`sub-add`、`secondary-sid` 绑定、切集重挂。

## 5. 踩过的坑

- `sub-add` 的 IPC 回复是 `null`，拿不到轨道 id；只能等 `observe_property`
  推 `track-list`，再从 `external-filename` 里认。
- 弹幕 ASS 的 `{\an8\pos(...)}` 写在 C# 内插字符串里要小心：`{{` 是字面量花括号，
  再拼 `\` 会被当成表达式；用字符串拼接生成标签最稳。
- 定时关闭和「本集结束后」是两条路：前者按墙钟计时（暂停也算），后者在
  `eof-reached` 里直接关窗，不走「接下一集」。
- 片尾按钮只在 `outroStart ≤ pos < duration - 1` 区间显示，退回去会收起来；
  点了是把 `time-pos` 推到 `duration - 0.4`，让 mpv 走正常 EOF，不自己写下一集逻辑。
