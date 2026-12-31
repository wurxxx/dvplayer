# M2 · Android / TV 客户端

> 状态：A0–A10 已在真机落地（2026-11-28），手机端可直接用——媒体库 / 首页 /
> 详情 / 搜索 / 观看 / 设置 / 播放全部接通真实数据。还缺 A1 的 TV / 盒子项、
> A11（TV 冒烟）、TV 大屏 UI 与真实原盘样片。
> 决策见 [ADR-0013](adr/0013-android-two-shells.md)（双壳）、
> [ADR-0014](adr/0014-android-dual-engine.md)（双内核）、
> [ADR-0015](adr/0015-android-vfs.md)（存储）、
> [ADR-0016](adr/0016-android-player-native.md)（native 层）。
> 主验机 OnePlus NE2210（Android 16 / 骁龙 8 Gen 1），降级机 HBY 5502（Android 9 / MT6765）。

## 1. 范围与边界

产品能力与桌面一致：多源（飞牛 / Emby / 本地 / SMB / NFS / WebDAV）、聚合搜索、
续播、蓝光原盘、PGS / ASS / SRT、HDR / DV、音频直通。Android 的差异如实呈现：

| 项 | 边界 |
| --- | --- |
| 解码 | 平台 `MediaCodec`；DV P5 走 mpv 软解（IPTPQc2 需 libplacebo 整形）；DV P7 / P8 硬解优先（硬解帧按 PTS 注入 RPU，libplacebo 整形后 SDR tone-map） |
| DV P7 | 公共 API 拿不到增强层，只播 BL（BL + RPU 注入整形） |
| DV | libplacebo + libdovi 做 DV 整形；P5 软解，P7 / P8 硬解 + RPU 注入（2026-12-25 起 in-band RPU 按 PTS 注入硬解帧） |
| DV P8 | BL 本身就是 HDR10，硬解即可（+ RPU 注入）；真 DV 显示 + HDR 直出开启时交 Media3 直出 |
| 原盘 | 只支持未加密 ISO / BDMV；AACS / AACS2 明确拒绝 |
| 直通 | 按 `AudioDeviceInfo.getEncodings()`，手机基本没有 |
| 蓝光菜单 | 不跑 BD-J，用标题列表代替 |

## 2. 模块

```
apps/android/
├── app-phone/       applicationId com.dvplayer.app         手机入口、权限、PiP
├── app-tv/          applicationId com.dvplayer.app.tv      LEANBACK_LAUNCHER、banner
├── ui-phone/        手机屏幕 + 导航（Material3）
├── ui-tv/           TV 屏幕 + 导航（androidx.tv:tv-material）
├── feature/         共享 ViewModel / UiState / 交互逻辑
├── player/          引擎契约、路由、音频焦点、MediaSession、字幕样式、诊断
├── player-media3/   Media3 适配
├── player-mpv/      libmpv JNI + EGL 渲染线程 + 属性桥
├── player-disc/     libbluray JNI（title / 章节），与 mpv 共用同一份 libbluray
├── data/            仓库层、hub 生命周期、源配置、图片加载
├── design/          颜色 / 字号 / 间距 / 图标 / 字符串
├── core/            JNI 声明 + camelCase 模型（kotlinx.serialization）
└── build-logic/     约定插件（Compose、JDK 17、minSdk、R8、jniLibs、16KB、ABI splits）
```

```
app-phone ─┐
           ├→ ui-phone / ui-tv → feature → player ─┬→ player-media3
app-tv ────┘                          │            ├→ player-mpv
                                      │            └→ player-disc
                                      └→ data / design → core → libdvplayer_media.so
```

共享状态、不共享屏幕布局：`tv-material` 与 `material3` 的组件 API 不是一套，
ViewModel 只写一份，屏幕各写一份。

## 3. 双内核

### 3.1 契约

```kotlin
interface PlaybackEngine {
    val events: Flow<EngineEvent>              // 低频：轨道、错误、结束
    val capabilities: EngineCapabilities
    fun attach(surface: Surface, width: Int, height: Int)
    fun open(media: EngineMedia, startMs: Long)
    fun play(); fun pause()
    fun seekTo(ms: Long, exact: Boolean)
    fun setSpeed(speed: Float)
    fun setTrack(kind: TrackKind, id: String?)
    fun setSubtitleStyle(style: SubtitleStyle)
    fun snapshot(): EngineSnapshot             // 位置 / 缓冲，4Hz 轮询
    fun release()
}
```

四条不能省的约定：

- **Surface 归属**：壳持有 `SurfaceView`；Media3 用 `setVideoSurface`，mpv 用
  `ANativeWindow_fromSurface` + EGL。
- **字幕归属**：`subtitleMode = ENGINE | CUES`。ENGINE 时壳关掉自己的字幕层，
  样式映射到 `sub-scale` / `sub-pos` / `sub-ass-override`。
- **轨道匹配**：按「类型 + 语言 + 编码 + 序号」回选，不按 id。
- **错误码**：带 `retryableWithOtherEngine`，自动回退只认它。

两个引擎共用：音频焦点、MediaSession / 通知、PiP、进度回写、字幕样式映射、
诊断采集。Media3 自带的焦点管理要关掉，避免双重处理。

### 3.2 路由（最终版）

**默认 mpv。** `EngineRouter` 按顺序判，先命中先返回：

| # | 条件 | 内核 | 原因 |
| --- | --- | --- | --- |
| 1 | 非本地（含 `://`） | mpv | 跳过探测；桥接 / HTTP 都能喂 |
| 2 | 原盘（ISO / BDMV） | mpv | 只有它链了 libbluray，Media3 不认识盘结构 |
| 3 | DV（P5 / P7 / P8） | mpv | 平台解码器丢 DV 元数据；libplacebo 整形（P5 软解；P7 / P8 硬解优先 + RPU 注入；TV 真 DV 设备见下） |
| 4 | 设备不支持 HDR10+ | mpv | 不必解 SEI |
| 5 | 片源带 ST2094-40（HDR10+） | Media3 | 只有平台 MediaCodec 能把动态元数据交给显示端 |
| 6 | 其余 | mpv | 默认内核，负责 ASS / 原盘 / 软解 |

DV 必须排在 HDR10+ 之前：P7 的 SEI 会被 HDR10+ 探针误认成 ST2094-40（实测过）。
本地文件先探 DV，再用 `Hdr10PlusProbe` 解 12 帧看输出格式里有没有
`hdr10-plus-info`。

**TV 端覆盖（`TvRoutePolicy`，2026-12-19）**：非 DV 与手机同规则；DV 按设备能力、
片源与「HDR 直出」开关再分（`TvPlaybackActivity` 不再调用 `EngineRouter`，只调
`TvRoutePolicy`）：

- 原盘（`disc=true`）留 mpv（`DV 原盘 → mpv 整形`）。
- 设备真能输出 DV（显示端声明 `DOLBY_VISION` 且平台有 `video/dolby-vision` 解码器）、
  无代理、P5 / P8、且「HDR 直出」开启，且解码器覆盖该片源 profile（profile 未知时
  退回「有任意 DV 解码器」）：改交 Media3，让平台解码器把 DV 交给显示端（实际输出
  标签 `DV P5/P8 直出`，由 Media3 `outputInfo` 回报）。mpv 的 EGL 路径写不了 DV
  元数据；P7 双轨始终留 mpv。
- 解码器明确不覆盖该片源 profile（如设备只有 P5 解码器、片源是 P8）：不算该
  profile 的真 DV 设备——P8 留 mpv 硬解优先（GL 路径注入 RPU + SDR tone-map，
  见下），P5 不再按「无 DV 能力」交 Media3 只播 BL，同样留 mpv SDR 呈现
  （`Media3Player.outputInfo` 按同一份解码器 profile 能力回报，不会误报 `DV Px 直出`）。
- 关闭「HDR 直出」时：真 DV 设备的 P5 / P8 不再切 Media3，P5 / P8 留 mpv 走 SDR；
  同时 HDR10+ 源也不再切 Media3（`hdr10PlusToMedia3 && hdrPassthrough`），避免
  Media3 侧没有强制 SDR 手段。
- 没有 DV 能力（显示端不支持 DV 或平台无任何 DV 解码器）一律留 mpv 整形：P5 走
  mpv 软解（IPTPQc2 少了 RPU / 平台解码器直出发绿紫，不再交 Media3 只播 BL）；
  P7 / P8 硬解优先（旧「无 DV 能力且 HDR 直出开启时 P5 交 Media3 只播 BL」的兜底
  口径已废除）。
- P7 / P8 始终留 mpv：不支持 GL ES 3.0 且 `mpvEmbed` 可用、「HDR 直出」开启时
  自动路由走 `MPV_EMBED` 硬解直出（embed 不做 tone-map，只出 BL，实际输出由
  `HdrOutputPolicy` 标签回报）；其余情况（GL ES 3.0 设备 / 关闭 HDR 直出 / 无
  embed 能力）走 mpv GL，硬解帧已注入 RPU（dovi_rpu 侧通道），libplacebo reshape
  后 SDR tone-map，无 HDR10 直出分支（实际输出由播放页动态范围标签回报，不再
  重复写 note）。P7 双轨在 embed 下关闭 mpv `hwdec-software-fallback`：EL 无法在
  同一 Surface 上硬解，允许软解会让 EL 软解卡住配对 filter、BL 迟迟不出画（见
  §10.9.4）。
- 带代理的源不切 Media3（默认 HttpDataSource 不走代理）：P5 留 mpv SDR
  （`DV P5 → SDR（需代理）`）。
- 有平台硬解的片源交 Media3（2026-12-20 定；2026-12-21 起已被下面 AUTO 重建规则
  取代，此处只留背景）：非 DV、
  非原盘、无代理、且片源编码有平台对应 MIME 的硬件解码器（`VideoDecoderProbe.hardwareCodecs()`
  探测 H.264 / HEVC / VP8 / VP9 / AV1 / MPEG2 / MPEG4 / VC1 / WMV3）时，从 mpv 改交
  Media3 走 MediaCodec 直出（note `H.264 → Media3 硬解` / `HEVC → Media3 硬解` 等）。
  根因见 §10.1「mpv 硬解在 TV 盒子上落软解的真因」：mpv 的 ffmpeg mediacodec-copy
  路径会让 Rockchip `omx@1.0-service` 在 `Rkvpu_Post_OutputFrame` 栈溢出崩溃，mpv
  静默落软解；而同一解码器经 Media3 直出正常。DV 规则先判，不受影响；设备无对应
  硬解的编码仍留 mpv（软解）。
- 音频直通（设备限制，2026-12-20）：设备无 AC3 / EAC3 / DTS / TrueHD 解码器且系统
  音频为 HDMI 解码模式（`rk_audio_settings=Device:HDMI;Mode:Decode`）时，系统拒绝
  创建 AC3 直通 AudioTrack（`getOutputForDevice() could not find output`），AC3
  片源无声属设备限制。用 `settings put global rk_audio_settings 'Device:HDMI;Mode:Auto'`
  切到直通模式无效：AudioSetting 构造只读全局设置且要求 `Device` / `Mode` / `Format`
  三段齐全，电视 EDID 只声明 PCM 2ch（无 AC3/EAC3 声明），且直通输出要 HDMI 下游设备
  支持对应编码；系统设置原生入口在「设置 → 声音 → 环绕声直通」。AAC 等平台支持编码正常。
- Media3 FFmpeg 音频扩展（2026-12-20）：`player-media3-ffmpeg` 模块内置 Media3 官方
  `decoder_ffmpeg` 的 Java 源码（`androidx.media3.decoder.ffmpeg.*`）+ JNI
  （`ffmpeg_jni.cc` / `CMakeLists.txt`），由 `scripts/android/build-ffmpeg-audio.sh`
  编出只含音频解码器的 FFmpeg 静态库（AC3 / EAC3 / DTS / TrueHD / ALAC / MP3 / AMR /
  PCM）并组装 `libffmpegJNI.so`。`Media3Player` 在 `FfmpegLibrary.isAvailable()` 为
  true 时把 `DefaultRenderersFactory` 的扩展渲染器模式设为 `ON`：MediaCodec 不支持的
  音频（本机无 AC3 解码器）自动回落到 `FfmpegAudioRenderer` 软解成 PCM 走普通
  AudioTrack；视频仍走 Media3 `OMX.rk.*` 硬解直出。没带 `libffmpegJNI.so` 的构建
  （本地没编 ffmpeg）行为不变。

- **TV 解码器路由重建（2026-12-21，`TvRoutePolicy.DecodePreference`，默认 `AUTO`）**：
  自动按设备能力 + 片源探测（`MatroskaProbe.probeInfo` 读 EBML / SeekHead / Cues /
  Tracks 的视频编码与字幕轨，补本地源缺的轨道元数据，
  `VideoDecoderProbe.hardwareCodecs()` 探平台硬解，`mpvEmbed` 由设备能力决定）
  决定「引擎 + 解码方式 + mpv 是否 embed + 是否强制软解」：
  1. 原盘 / 带代理 → mpv（`hdrEnabled` 且 `mpvEmbed` 可用且该编码有硬解 →
     `MPV_EMBED`，否则 `MPV_HW`；DV P5 同样按此条件走 `MPV_EMBED`（直出偏色），
     不满足 embed 条件或明确探测到该编码没硬解 → `MPV_SOFT` 兜底）；note
     `DV 原盘 → mpv 整形`；带代理 P5 标降级 `DV P5 → SDR（需代理）`。
     编码未知（如本地源 `media_info` 无编码元数据）或平台硬解集合为空（探测失败）
     算能力未知，不武断软解，按硬解起播。
  2. DV：真 DV 设备（`dvDisplay && dvDecoder` 且 `dvProfiles` 覆盖该 profile，
     空集 = 未知按旧口径）且「HDR 直出」开启 → P5 / P8 交 Media3；其余情况
     （无 DV 能力 / 解码器不覆盖 profile / 「HDR 直出」关闭）一律留 mpv：
     P5 在非 GL3（自动档关 embed）以外的设备、`mpvEmbed` 可用、「HDR 直出」开启
     且该编码有硬解时走 `MPV_EMBED` 硬解直出（满帧但 MediaCodec 丢 RPU 偏色），
     否则走 mpv 软解；P7 / P8 硬解优先，非 GL3 且 `mpvEmbed` 可用、「HDR 直出」开启
     时走 `MPV_EMBED`（embed 不做 tone-map，只出 BL），否则走 mpv GL（RPU 注入 +
     libplacebo reshape 后 SDR tone-map）。关闭「HDR 直出」时一律不用 embed。
  3. 非 DV：MKV（`matroska=true`，例外见下）、容器探测失败 / 未知（`matroska=null`，
     保守留 mpv）、`media3Seekable=false`（确认缺 Cues 的 MKV）、关闭「HDR 直出」、
     或关闭「HDR10+ 切 Media3」→ mpv（embed 能力可用且「HDR 直出」开启则
     `MPV_EMBED`，否则 `MPV_HW`；有硬解集合但缺该编码 → `MPV_SOFT` + 降级
     `<编码> 无平台硬解 → mpv 软解`）；note 与实际模式一致，如
     `MKV → mpv 硬解（embed 直出）` / `MKV → mpv 硬解（seek 可靠）` /
     `MKV 无索引 → mpv 硬解（seek 可靠）` / `容器未知 → mpv 硬解（embed 直出）` /
     `HDR 直出关闭 → mpv SDR` / `已关闭 HDR10+ 切 Media3 → mpv`（与容器说明用
     ` · ` 合并）。TV 侧暂无 HDR10+ 探测，关闭开关时所有非 DV 非 MKV 片源也留
     mpv（范围比「只拦 HDR10+ 片源」宽，保守口径）。
     **例外（2026-12-26）**：MKV 带字幕（内嵌 / 本地 Tracks 探测 / 服务端外挂，
     `Device.hasSubtitles`）且确认有 Cues（`media3Seekable=true`）且有平台硬解 →
     交 Media3（note `MKV 字幕 → Media3 硬解`）。原因：mpv embed（`vo=mediacodec_embed`）
     不渲染字幕 / OSD，MTK 等设备上 AUTO 的 MKV 全走 embed 导致字幕完全不可用；无字幕
     或无索引 MKV 仍留 mpv。
     **DV P7 / P8 带字幕例外（2026-12-26 P7 RK3528 实测，P8 后按用户要求纳入）**：非 DV 直出
     （`!dvDirect`）且非 GL ES 3.0、**开启 HDR 直出（`hdrEnabled`）**的设备上，P7/P8
     原本落 mpv embed 导致字幕完全无法挂载/显示；现对 `dvProfile in {7, 8} && hdrEnabled
     && hasSubtitles && hasHw` 且容器可 seek（MKV 有 Cues，或已知非 MKV 如 MP4）的片源
     改走 Media3 硬解 BL（note `DV P7 带字幕 → Media3 硬解` / `DV P8 带字幕 → Media3 硬解`），
     字幕由 `SubtitleView` 内的 ass-media（ASS/SSA）与 pgssub 供位图的 PGS / 原生文本渲染并支持服务端外挂。
     无字幕 P7/P8、P5、GL3 设备、真 DV 直出设备、关闭 HDR 直出与手动解码方式档维持原
     路由（关闭 HDR 直出时不自动交无 SDR tone-map 的 Media3）；Media3 失败仍回退 mpv embed。
  4. 其余有平台硬解 → Media3（note `<编码> → Media3 硬解`，如 `HEVC → Media3 硬解`）。
  5. 平台探测到（硬解集合非空且编码已知）没有该编码硬解 → mpv 软解兜底
     （`forceSoftDecode=true`，降级 `<编码> 无平台硬解 → mpv 软解`）。
  - **10-bit 视频在 GL ES 2.x 设备上的强制策略（2026-12-26，`TvPlaybackActivity` /
    `TvPlaybackSession`）**：`!glEs3Device && (sourceHighBitDepth || runtimeHighBitDepth)`
    时不允许 MPV GL 起播 10-bit（RK3528 / Mali-450 上 MPV GL 硬解 10-bit 帧导入黑屏，
    mpv 软解约 0.58x 实时不可用）。预判命中且 `media3FallbackUsable`（非原盘 / 无解密 /
    无音频直链 / 无代理 / 非 DV）→ 改走 Media3 硬解（说明「10-bit 视频在此设备无法用
    MPV GL 渲染，已改用 Media3 硬解」）；Media3 不可用 → 改走 `MPV_EMBED` 硬解直出
    （不渲染字幕 / OSD，并提示）。运行期才发现位深 > 8-bit（片源元数据缺位深 / 直链）
    由 `TvPlaybackSession.maybeFallbackMpvRender()` 回调走同一路径（优先 Media3 续播，
    否则重建 embed）。用户从 Media3 手动切 MPV：只有目标是 MPV GL 时被拦截并弹提示，目标
    本身是合法 embed / 软解 / 运行期或失败回退 embed 时放行（见 §3.3）。
    该策略只限制 **10-bit 视频的 MPV GL 渲染**，与字幕格式 / 字幕能力无关（见 §10.9.3）。
  - **MPV embed 首帧兜底重挂只认 detach（2026-12-26）**：`TvPlaybackSession` 记录
    本次 attach 之后是否收到过 detach；`reattachStalledSurfaceIfNeeded()` 只在
    「确实发生过 detach + 1.5s 后仍 `vo-configured != yes`」时重挂同一 Surface，
    attach 后没有 detach 的慢起播不再误触发（P7 EL 软解慢起播曾被 2.5s 定时重挂，
    同步重设 `hwdec/wid/vo` 卡死事件线程，三条命令各 3s 超时后触发 stall 重建，见
    §10.9.4）。
  - 手动「解码方式」（设置页，`PlaybackPrefs.decodePreference`，存
    `dv_playback.xml` 的 `decode_preference`，只存枚举名字符串，白名单
    `DecodePreferences`）优先于自动。三档（AUTO / MPV / MEDIA3）；旧的五档
    （AUTO / MPV_EMBED / MEDIA3 / MPV_GL / MPV_SOFT）已收敛：mpv 的 embed /
    GL / 软解子档不再是用户选项，读到旧值按 `migrateDecodePreference` 迁移
    （mpv 子档 → `MPV`，Media3 意图保留）并写回存储：
    - `AUTO`：按上面的自动规则。
    - `MPV`：一律 mpv；embed / GL / 软解按设备能力自动切换（与 AUTO 同口径：
      embed 闸门 `hdrEnabled && !glEs3`、硬解可用性、软解兜底；DV P5 满足
      embed 硬解条件时同样走 embed）。note 按实际 mode 写 `手动：mpv 硬解
      （embed）` / `手动：mpv 硬解（GL）` / `手动：mpv 软解（原因）`。
    - `MEDIA3`：非原盘、无代理且 `media3Seekable != false` 交 Media3（含可 seek
      的 MKV，note `手动：Media3 硬解`）；原盘 / 代理 / 确认无索引 MKV 退回
      mpv（note `原盘需 mpv 整形` / `代理仅 mpv 支持` / `MKV 无索引 → mpv
      硬解（seek 可靠）` 或软解版），降级 / 软解原因照实保留。
    - 加密源（ClearKey `decryptionKey`）与音频直链（`audioUrl`）无论档位都
      固定 mpv；此时若路由判的是 Media3，播放页说明改写覆盖原因（`加密源需
      mpv 解码` / `音频直链仅 mpv 支持`），不显示与实际引擎不符的档位文案。
  - `Decision` 新增 `mpvEmbed` / `forceSoftDecode` / `mode: DecodeMode?`
    （`MPV_EMBED` / `MPV_HW` / `MPV_SOFT` / `MEDIA3`）；`Device` 用 `matroska:
    Boolean? = false`（`true` = MKV，`false` = 确认非 MKV，`null` = 探测失败 /
    未知）、`media3Seekable` / `mpvEmbed`。`MatroskaProbe.Info.isMatroska` 改为
    `Boolean?`：读失败 / 超时 / HTTP 非 200/206 / 头部不足返回 `null`（未知），
    明确非 EBML 才返回 `false`；`hasCues` 按 Media3 口径（只认 `SeekHead` 指向
    Cues 的条目）：顶层 Cues 或 SeekHead 含 Cues → `true`，SeekHead 完整但无
    Cues 条目，或扫到首个 Cluster 仍未见 SeekHead → `false`（头部 256KB 内即可
    下结论，大文件缺索引不再误判为未知），头部在 SeekHead 之前截断 / 元素长度
    读不动 → `null`。`TvPlaybackActivity` 不再调用
    `EngineRouter`（死代码清理），只调 `TvRoutePolicy` 并打路由日志；
    `TvPlaybackSession` 按 `decodeMode` 设置 embed / 强制软解；`ReadyPlayback`
    把路由软解（`MPV_SOFT` 或 stall 软解重试）同步到 `ui.softwareDecode`，设置
    面板的「解码方式」行与实际一致；embed 会话的 `decodeSwitchable=false`
    （embed 直出链路不支持热切软解），`setSoftwareDecode` 也拒绝。
  - 实际输出标签：`MpvPlayer.outputInfo()` 在 embed 下也返回真实视频 / 音频标签
    （不再返回 null）：视频按 `video-params/gamma` + DV profile + 显示端能力 +
    「HDR 直出」用 `HdrOutputPolicy.decide` 得出 `HDR10` / `HLG` / `DV P8 →
    HDR10` / `DV P5 → SDR` / `SDR`；音频走 `audioOutputLabel()`（embed 的
    `ao=audiotrack` 下回报解码后的实际输出）。播放页规格行在 embed 下不再用
    `spec.dynamicRange` 回退到片源声称的 `Dolby Vision`。
  - embed native 健壮性（`mpv_gl.cpp`）：`play()` 仅在 VO 未就绪时暂存
    `pending_file`，就绪直接 `load_file` 并清 pending（避免 `update_colorspace`
    唤醒渲染线程重复 `loadfile` 回片头）；GL 在 `install_window` 成功就绪时同步
    `ready_generation`（在 `p->mu` 下保护），`play()` 用 `pending_generation <=
    ready_generation` 判断是否可直接加载；一次唤醒同时有 detach 与新 Surface 时
    先 `disable_embed_vo` 再 `enable_embed_vo`，`MpvNative_detach` 释放并清空尚未
    接管的 `pending_surface`，但保留 `pending_file`（起播瞬间 Surface 重建时新
    attach 世代更大，`load_pending_if_ready` 仍会加载暂存的当前 URL）；
    `MPV_EVENT_COMMAND_REPLY` 按 `ev->error` 判异步命令
    成败（`run_cmd_on_core` 返回真实成功），`enable_embed_vo` 失败时
    `disable_embed_vo` 回滚且不置 `active` / `ready_generation` / `gl_ready`；
    `disable_embed_vo` 清 `ready_generation` 与 `gl_ready`。
- **mpv 硬解（embed）音频无声修复（2026-12-21）**：设备 HDMI Decode 下 EDID
  只声明 PCM（`deviceReportsPassthrough = audioEncodings.isNotEmpty()` 为 false）
  时，mpv `audio-spdif` 会被回落软解，而自带 ffmpeg 无 AC3 / EAC3 / DTS / TrueHD
  解码器 → 无声。`TvPlaybackSession` 仅在设备声明直通编码时才启用
  `audioPassthrough`（`setAudioPassthrough(enabled = prefs.audioPassthrough &&
  deviceReportsPassthrough)`）并打 `Log.w`；native `mpv_gl.cpp` 在 embed 模式
  固定 `ao=audiotrack`（`vo=mediacodec_embed` + `hwdec=mediacodec`）。真机确认
  `ao=audiotrack`、HAL PCM 16-bit、信号约 -52dB、AudioTrack 活跃。Media3 的 AC3
  仍由 `FfmpegAudioRenderer` 软解成 PCM。
- **设置页焦点归还（2026-12-21）**：`TvPickerDialog` 与设置页同树（`DialogShell`
  是普通 Box，不是独立 Dialog 窗口），选完 `picker=null` 后弹层子树移除，Compose
  把焦点重落到页面第一个可聚焦控件（发现组 TMDB / MoviePilot 输入行）。
  `TvSettingsScreen` 记录打开弹层的行（`TvPickerFocus` keys：解码方式 / 缓存时长 /
  播放缓冲），弹层由开到关时在 `LaunchedEffect(picker != null)` 的组合协程里延迟
  重试 `FocusRequester.requestFocus()`，直到该行 `onFocusChanged` 置真。
  `TvSettingRow` 的 `Modifier.focusRequester` 必须放在 `clickable` 之前：
  requestFocus 沿修饰符链向子节点找焦点目标，放到 clickable 后面会静默落空；且
  不能在独立 `CoroutineScope` 里调 `withFrameNanos`（缺 Compose 的
  `MonotonicFrameClock`，会抛 `DiagnosticCoroutineContextException` 崩溃）。（真机
  验证脚本用 `input tap` 会进入触摸模式使 `clickable` 行暂时不可聚焦，属测试手法问题；
  遥控器 DPAD 操作不会进入触摸模式。）

`Media3Player.outputInfo()` 按显示端能力快照与「HDR 直出」开关回报实际输出：
DV 片在无 DV 能力时 `DV P5 → 只播 BL`、关闭 HDR 直出时 `DV P5/P8 → SDR`；
HDR10 / HLG 在开关关闭或显示端不支持时标 `HDR10 → SDR` / `HLG → SDR`，不按文件
声称格式直出。

运行时失败跨内核回退一次（只 Media3 → mpv，不来回踢皮球）：TV 端由
`TvPlaybackSession` 在 Media3 报错时回调播放页（带上失败原因），用 mpv 重建
会话，规格行显示「Media3 失败 → 回退 mpv」，有原因时附摘要（`Media3 失败 →
回退 mpv（<原因摘要>）`，完整文本在 logcat「播放失败」日志）；手机侧仍走
Intent `fallback=1`。用户手动指定优先。

规格行解码 chip 跟随内核回报的实际解码方式（`TvPlaybackState.hardwareDecode`，
与手机端解码指示同口径：读不到保持上一个值），内核没回报时退回路由 / 软解
重建 / 热切状态。运行期硬解失败落软解——mpv `hwdec=mediacodec,auto-safe`
自动回退或 Media3 解码器回退到软解码器——说明行补「硬解不可用 → 已回退
软解」，每会话只通知一次（`runtimeSoftFallbackDue` 判据：硬解→软解跳变且
非己方主动软解）；软解兜底重建（「正在以软件解码重试…」）与面板热切各有
说明，不重复报。

### 3.3 切换

不是无缝，是「停一个、按当前位置重开」：先让旧会话完全关闭
（`TvPlaybackSession.closeAndThen`：`engine.close()`，mpv 还要等渲染线程退出），
关闭期间旧 `SurfaceView` 保持挂载；关闭完成后回主线程再改状态重建新会话
（实测约 145–330ms，无 Surface 销毁 / 复用竞态，见 §10.9.3）。

- **偏好 handoff**：旧会话 `handoffSnapshot()` 带出 `TvPlaybackHandoff(speed, aspect,
  subtitleOff, subtitle identity, audio identity, externalSubtitleUrl)`；新会话构造时恢复
  倍速 / 画面比例 / 字幕开关，服务端外挂字幕（含内核已报出的外挂轨，靠 mpv
  `external-filename` / Media3 `SubtitleConfiguration.id` 认出）重新 `addSubtitle`，
  首次 Tracks 到达后用 `matchedTrack` 按 index / language / title 在新引擎轨道里匹配字幕
  与音轨 id；显式 handoff 存在时抑制自动默认字幕。Media3 只能在主线程操作。
- **TV 内核行 UI**（设置面板「播放」区顶部，`TvPlaybackSettings.kernelSwitchable` /
  `currentKernel`）：右侧显示当前内核名称徽标（`Media3` / `MPV`，不是「开 / 关」开关），
  副标题提示下一个内核（`当前：Media3（OK 切到 MPV）`）；原盘 / 加密 / 音频直链 / 代理源
  不提供内核切换。10-bit 在本机被策略锁定（`kernelBlockedNote`）时行内直接显示
  `10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解`，OK 仍回调并弹 2.6s 居中操作
  提示（`TvPlaybackUi.showNotice` / `noticeHint`），不再静默；原路由是合法 `MPV_EMBED` /
  `MPV_SOFT`、运行期已回退 embed、或 Media3 失败后目标转 embed 兜底（`engineFallback>0`）
  时切回 MPV 仍放行。
- **实际重建**：普通片源手动切到 MPV 时，原路由不是 embed 的统一走 GL（`embed=false`，
  保留 mpv 自己的字幕渲染：文本 libass / PGS pgssub + OSD）；仅原路由本来就是
  `mpv embed` 时才走 embed。运行期自动回退仍只有 Media3 失败 → mpv 一次（用户手动切到
  Media3 后失败不回踢）；10-bit 运行期发现属另一条回退（见 §3.2、§10.9.3）。

### 3.4 设备能力

`DeviceProfile` 探测一次、按系统版本缓存、可导出：

| 字段 | 来源 |
| --- | --- |
| HDR 类型（HDR10 / HDR10+ / HLG / DV） | `Display.getHdrCapabilities()` |
| DV profile | `MediaCodecList` 查 `video/dolby-vision`，按 `Format` 验证 |
| 直通编码 | `AudioDeviceInfo.getEncodings()` |
| 4K 解码能力 | `MediaCodecInfo.isFormatSupported(Format)`（Main10 / 3840×2160 / 60fps） |
| tunneling / HDR 合成器 | `MediaCodecInfo.isTunnelingSupported` + `Display` |
| 机型档 | 型号 + 系统版本白名单（spike 踩过的坑） |

能力探测页从调试工具变成发布必需项：默认引擎的路由全靠它。

## 4. 格式矩阵

逐格结果在 [DECODE.md](DECODE.md) §8。摘要：

- **mpv**：原盘、ASS / SRT 文本字幕（libass，含内嵌字体）、PGS 位图字幕（内置 `pgssub`
  解码 + OSD，GL 路径可加载并生成 OSD 纹理；`vo=mediacodec_embed` 不渲染任何字幕 / OSD）、
  DV 整形（P5 软解；P7 / P8 硬解优先 + RPU 注入，SDR tone-map）、DTS / TrueHD 软解、
  HDR10 / HLG 直出（已验）。RK3528 /
  Mali-450 / GL ES 2.0 上 **10-bit HEVC（Main10）MPV GL 硬解黑屏、软解约 0.58x 实时
  不可用**，TV 端改走 Media3 硬解（或直链回退 embed，见 §3.2、§10.9.3）。
- **Media3**：HDR10 / HDR10+ 直通（含动态元数据）、tunneling（设备支持时）、
  平台直通；ASS 只有基础文本；PGS / Sup 位图字幕由 `PgsParser` / `SupSubtitleParser`
  出位图 cue，`SubtitleView` 显示（《沙丘2》已验证 `onCues cue 1 位图 1 文本 0`）。
- **两套都没有**：DV P7 增强层、AACS / AACS2、3D MVC、BD-J 菜单。

## 5. 原盘

见 [BLU-RAY.md](BLU-RAY.md) §5.3。要点：

- 本地 ISO / BDMV 目录**直接用普通路径**交给 mpv：`bdmv_dir_stream_open` 会识别
  `.iso` 与含 `BDMV/MovieObject.bdmv` 的目录，验证后内部转
  `bluray://<title>/<device>`。不要自己拼 `bluray://`——这条协议的路径是
  `bluray://title/device`，拼成 `bluray:///abs/path` 会被当成相对路径。
- 光盘设备（`/dev/sr0`）才需要 `--bluray-device`，移动端用不上。
- `:player-disc` 用 libbluray 1.5 列 title / 章节（含 HDR / DV 标记与章节名）。
- NAS 原盘 v1 先下载到缓存；边读边播排 M2-B 之后。
- Media3 不参与原盘。

## 6. 存储与 VFS

```
:feature → :core 的 Vfs（list / stat / open / seek）
                    ├── SmbVfs    smbj（SMB2/3）
                    ├── NfsVfs    纯 Kotlin NFSv3（AUTH_SYS）
                    └── DavVfs    OkHttp（PROPFIND + Range）
                          │  目录树 JSON
                          ▼
        core/media vfs 源适配器（复用 SxxExx / 第 N 集 认集号）
                          ▼
        player-media3 DataSource / player-mpv 自定义 stream
```

核心要补的三件事：

| 项 | 原因 |
| --- | --- |
| `dv_hub_replace(id, config)` | VFS 重扫；现在没有 remove / replace，只能重建 hub |
| `dv_probe_dovi_bytes(ptr, len)` | VFS / SAF 拿不到路径，判定逻辑仍只在 `core/dovi` |
| `sources/vfs.rs` + 共享扫描函数 | 复用 `local.rs` 的目录树与集号解析 |

## 7. 实测记录

| 阶段 | 内容 | 状态 |
| --- | --- | --- |
| A0 | 构建链（JDK 17 / SDK 36 / NDK r28、libmpv、16KB） | 完成 |
| A1 | 可行性 spike（设备能力六项） | 手机侧完成；TV / 盒子 / DV 显示项缺（门禁未关） |
| A2 | 骨架（两个 app、约定插件、`:design` / `:core`） | 完成 |
| A3 | 数据层（`core/media-jni`、hub 生命周期、库 / 详情 / 记录） | 完成（§7.1.1）：41 个 `dv_*` 全转发，`verify-core.sh` 19 步通过 |
| A4 | 引擎契约 + mpv（EGL、属性桥、会话、章节、续播、ASS） | 完成 |
| A5 | HDR 输出（dataspace、静态元数据、帧率匹配） | 完成 |
| A6 | Media3（HDR10+、音频、PGS / Sup、契约对齐） | 完成 |
| A7 | 路由 / 切换 / 回退 | 完成 |
| A8 | 原盘入口 | 入口链完成；真实原盘样片缺 |
| A9 | VFS（WebDAV / SMB / NFS / 桥接） | WebDAV + SMB + NFS 完成 |
| A10 | PiP / 前台服务 / 下载 | 完成 |
| A11 | TV 冒烟 | 未开始 |

**A1 与 A11 是门禁**：A1 决定例外表，A11 不通过就不开 M2-B。A1 的静态部分已用
`:core` 的 `Capabilities.collect()` 落地（`MediaCodecList` / `Display` /
`AudioManager` 采 `DeviceProfile`，JSON + 摘要，首页显示，日志 tag `DvCaps`）；
六项里只有「后台 / PiP」能在 HBY 5502 上验完，其余依赖 §8 的设备。

> 2026-11-26 复测：开发机上只剩 x86_64 模拟器，A5 的直出、A6 的 Media3、
> A11 的 tunneling 都没法重跑（`h264_mediacodec` 无 JVM、10-bit HEVC
> `ERROR_CODE_DECODING_FAILED`）。这些项在 §9.1「待验」里单列，别拿模拟器结果
> 当成真机结论。

### 7.1 构建链（A0）

- `scripts/android/{env,build-native,check-apk}.sh`：JDK 17 / SDK 36 / NDK r28；
  `cargo ndk` 出 `arm64-v8a` + `armeabi-v7a`（x86_64 只给模拟器，默认不编）；
  `zipalign -c -P 16` + ELF `LOAD` 对齐校验。
- AGP 8.13.2 / Gradle 8.13 / Kotlin 2.2.21，约定插件在 `build-logic`。
- Compose BOM 钉 **2026.06.01**（ui 1.11.x，minCompileSdk 35）。2026.11.01 的
  Compose 1.13 要 compileSdk 37 / AGP 9.1，和当前基线冲突。

`scripts/android/build-mpv.sh`：依赖全静态，只产一个 `libmpv.so`。

| 依赖 | 版本 / 选项 |
| --- | --- |
| mpv | **`1eb941f`**（含 `ad9d850 libmpv: add a gpu-next render backend`），与桌面端同 commit |
| FFmpeg | n9.0.2（`--disable-gpl --disable-version3`，`-fPIC`） |
| libplacebo | v7.387.0（`vulkan=disabled`，`-Ddovi=enabled -Dlibdovi=enabled`） |
| libdovi | 3.4.0（Rust crate，cbindgen + `cargo build --features capi` 出 staticlib，手写 `dovi.pc`） |
| libass / libbluray | 0.17.4 / 1.5.0 + libudfread 1.2.0 |
| mbedTLS | 3.6.4（静态；FFmpeg 的 https / TLS 后端） |
| 字体 | freetype / fontconfig / harfbuzz / fribidi / libunibreak |

- 不产 `libavcodec.so.62` 这种版本化 soname；`NEEDED` 只剩
  `libm / libc / libdl / libandroid / libmediandk / libOpenSLES / libEGL`。
- harfbuzz 是 C++ 静态库，mpv 用 C 链接器，所以 `libc++_static.a` /
  `libc++abi.a` / `libunwind.a` 静态链进 `libmpv.so`，不额外带 `libc++_shared.so`。
- strip 后 arm64 约 **28.0 MiB**（29,310,920 字节；含 libdovi / mbedTLS；
  x86_64 只给模拟器，平时不编），`LOAD` 对齐 `0x4000`；armeabi-v7a 约
  **24.8 MiB**（TV 老盒子，CI 一起编），32 位 ARM 永远 4KB 页，`LOAD` 下限只
  要求 `0x1000`——check-apk.sh 按 ABI 分对齐下限（权威值是本脚本的 verify()）。
- **包体裁剪**：试过 `--enable-small`（28.0 → 22.8 MiB），但 4K HEVC 软解 17.5
  秒掉了 314 帧（`-O3` 时 1 帧）。P5 必须软解，已回退；继续裁只能逐组件关
  decoder / demuxer，会牺牲格式覆盖，暂不做。
- **https / 证书**：FFmpeg 之前没编 TLS，libmpv 直接报
  `recompile FFmpeg with openssl...`。现在静态链 mbedTLS 3.6.4 +
  `--enable-mbedtls`；mbedTLS 是 Apache-2.0，FFmpeg 归为 version3，所以
  **Android 这份 libmpv 按 LGPLv3 分发**（桌面端用 securetransport / schannel，
  仍是 2.1）。系统 CA 在 conscrypt 的 APEX 里，native mbedTLS 读不到，所以把
  curl 维护的 Mozilla `cacert.pem`（118 张，约 200KB）打进 APK（首次用到复制到
  `filesDir/ca/`，用 `scripts/android/update-cacert.sh` 刷新）。默认
  `tls-verify=no`（自签名 NAS 常见）；源配置里的「允许自签名证书」关掉后，
  播放会话在 `load` 之前把 `tls-verify` 设为 `yes` 并传内置 CA 包（默认打开
  时保持 `no`）。实测（`verify-tls.sh`）：自签 + 校验被拦（flags: 8）、
  自签 + 默认正常起播、公网 HLS + 校验正常（`drops 2`）；`https_server.py`
  （自签 + Range）经 mpv 播到 EOF，`206`、`drops 0`。真机上把源级开关关掉后，
  `DvMpv` 日志为 `TLS 校验=开 CA=.../cacert.pem`，公网 HTTPS 源照常起播。
- `--stage` 同步 `libmpv.so` 与 mpv 头文件（`client.h` / `render.h` /
  `render_gl.h`）到 `player-mpv/.../include/mpv/`。
- **换 mpv 版本时必须删** `build/android-mpv/src/mpv`、`.../arm64/build/mpv`、
  `.../arm64/prefix/.done/mpv`：`ensure_tar` 看到源码目录已存在就跳过，只改
  版本号不会换源码。
- 自检：`scripts/android/{mpv-probe.c,check-mpv.sh}` 推到设备上 `dlopen` + 读
  client API 版本 + `mpv_create`；模拟器、HBY 5502、APK 里抽出的 `.so` 都通过
  （`client API: 2.6`）。

### 7.1.1 数据层 JNI（A3）

`core/media` 的 41 个 `dv_*` 现在全部经 `core/media-jni` 转发到 Kotlin：
`Native.kt`（external 声明）→ `Models.kt`（camelCase 模型）→ `MediaHub.kt`
（`MediaHub` / `MediaSourceHandle` / `DvCore`）。界面不直接碰 JNI。

| 约定 | 说明 |
| --- | --- |
| 句柄 | Kotlin `Long`，就是 Rust 的 `*mut SourceHandle` / `*mut HubHandle`；`close()` 调 `*_free` |
| 返回 | 统一 JSON 外壳 `{"ok":true,"data":…}` / `{"ok":false,"error":…,"code":…}`，`CoreException` 承载失败 |
| 流式回调 | `hubAddManyStream` 逐条 emit 的是**裸 `SourceConnect` 对象**，没有外壳；返回值才有 |
| 线程 | 核心是阻塞的（内部同步 HTTP），调用方必须在工作线程；hub 内部有锁，多线程安全 |
| `internal` | **external 方法不能标 `internal`**：Kotlin 会改名成 `coreVersion$core_debug`，JNI 找不到符号 |
| 布尔 | `hubSetFavorite/hubSetWatched` 的 JNI 参数是 `jint`，Kotlin 侧用 `Int`（0/1） |
| TLS | Android 没有 OpenSSL / SChannel，`reqwest` 按 target 切到 `rustls-tls-webpki-roots`；桌面仍是 `native-tls` |
| 打包 | `cargo ndk` 会把 `libdvplayer_media.so` 也复制出来（`media` 是 cdylib），脚本删掉它——`_jni.so` 已静态链入 |

`tests/android/verify-core.sh` 是这条链的回归：起 `CoreSmokeActivity`，
跑「建连 → 库 → 条目 → 详情 → 播放源 → 进度 / 记录 → 搜索 → 流式建连 →
DV 探测」，断言 19 步全过。2026-11-26 x86_64 模拟器（`p5.mkv`）：

```
✓ version 0.1.4        ✓ sourceKinds fnos,emby,jellyfin,local
✓ hub.add / libraries / items (1 条) / detail / playSource (direct=true)
✓ hubMediaInfo         ✓ reportProgress→records   ✓ setWatched / removeRecord
✓ hub.search (1 命中)  ✓ children / people / genres / favorites
✓ 错误路径 detail 不存在 → CoreException
✓ hub.addManyStream 回调 2 条，返回 2 条
✓ probeDovi P5 MEL disableResidual=true
RESULT PASS (19 步)
```

CI 的 `apk` job 现在会装 Rust + `cargo-ndk 4.1.2`、编双架构核心，
再打两个壳，`check-apk.sh` 会一并校验 `libdvplayer_media_jni.so` 的 ELF 对齐
（16KB 校验只对 64 位，v7a 按 `0x1000` 下限）。

### 7.2 出画与播放控制（A4）

`:player-mpv` 是 C++ / CMake 模块，渲染线程独占 EGL 与 `mpv_render_context`。
HBY 5502（Android 9）与 OnePlus 上 720p H.264 走 `mediacodec-copy` 出画，
时间码正常。

属性桥全部走 libmpv：暂停 `set pause`、seek `seek <秒> absolute`、倍速
`set speed`、轨道 `track-list/N/{type,id,title,lang,codec,selected,external}`、
切轨 `set vid/aid/sid`、外部字幕 `sub-add <path> select`、章节
`chapter-list/N/{title,time}`。状态用 200ms 轮询线程推送；Media3 用主线程 250ms
轮询，行为一致。

多轨样片（2 音轨 + 1 内嵌字幕 + 3 章节）实测：mpv `pos 40.625s · 暂停` →
`+10s → 50.625s` → `audio:音轨 2*` → `sub:test.srt*`；Media3 同流程，载入外部
字幕后位置与音轨都保持。

- **章节**：mpv 读 `chapter-list`；Media3 的 `Mp4Extractor` 不解析 `chpl`，新增
  `Mp4Chapters` 直接读 `moov/udta/chpl`。两边都得到「第一章 / 第二章 / 第三章」，
  「下一章」4.7s → 20s → 40s。
- **续播**：`PlaybackMemory` 按片源地址存位置（`SharedPreferences`），片尾 5 秒
  内清记录。实测 51.4s 退出，重启后 `续播：51377 ms`。
- **会话 / 通知**：`MediaSessionController` 用平台 `MediaSession`，通知用
  `Notification.MediaStyle`（id 1001）。`dumpsys media_session` 显示
  `state=PLAYING(3) position=3791`；`dispatch pause` → `PAUSED(2)`，
  `dispatch play` 恢复；ColorOS 状态栏胶囊能识别。
- **ASS**：mpv 走 libass，`{\pos}` / `\c` / `\fscx` 都生效（截图为证）。Media3 的
  `SsaParser` 能出字但忽略 `\pos`、按 PlayRes 放大字号。**ASS 参考内核是 mpv**。

### 7.3 HDR 输出（A5）

片源识别：PQ 片源 `prim=bt.2020`、`gamma=pq`、`max-luma=10000`；HLG 片源
`gamma=hlg`、`max-luma=1000`。**两件事必须一起做**，只改一个不会真进 HDR：

1. **EGLSurface 的 GL colorspace**：PQ 用 `EGL_GL_COLORSPACE_BT2020_PQ_EXT`
   （`0x3340`），HLG 用 `EGL_GL_COLORSPACE_BT2020_HLG_EXT`（`0x3540`），
   `eglCreateWindowSurface` 时传 `EGL_GL_COLORSPACE_KHR` 重建；不支持时回退
   `EGL_GL_COLORSPACE_SRGB_KHR` 并把 dataspace 退回 SRGB。
2. **Buffer dataspace**：`ANativeWindow_setBuffersDataSpace(window, ...)`，PQ
   `0x9C60000`、HLG `0xA060000`。这是 API 28 才有的符号，minSdk 26 用
   `dlsym("libandroid.so", ...)` 取，取不到就只做 EGL colorspace。

渲染线程监听 `video-params/{primaries,gamma}`，变化时重建 `EGLSurface` 再写
dataspace。`target-colorspace-hint=yes` 让 mpv 透传色彩空间、不做 tone mapping。

实测（OnePlus）：PQ `dataspace=BT2020_PQ (163971072)`、HLG
`dataspace=BT2020_HLG (168165376)`，SurfaceFlinger 层 `composition type=DEVICE`。

**静态元数据**：mastering display 的 SMPTE2086 / CTA861_3 用
`EGL_EXT_surface_SMPTE2086_metadata` / `EGL_EXT_surface_CTA861_3_metadata` 挂到
`EGLSurface`：浮点属性按 IEEE-754 位模式塞进 `EGLint`，且必须在 `eglSwapBuffers`
**之前**设置。OnePlus 上 PQ 层 `hdr metadata types=1`。不要走
`ASurfaceControl_createFromWindow` + `ASurfaceTransaction_setHdrMetadata_*`：
它只能建 child layer，元数据挂不到 SurfaceView 自己的 buffer layer（实测多出
一个无 buffer 的 `dvplayer-mpv` 层，真正显示的层 types 仍是 0）。这条路已移除。

**HDR10+**：样片用 `hdr10plus_tool inject` 注入每帧 ST2094-40 SEI（240 帧校验）。
mpv 只有软解能读到（`AV_FRAME_DATA_DYNAMIC_HDR_PLUS`），`mediacodec-copy` 不产，
软解后 `scene-max-r/g/b` 与注入的 `MaxScl` 对上（`776.8/658.9/691.2 · avg 26.3`）。
但**写不进显示端**：NDK 只有 `HDR10PLUS_SEI = 3` 枚举、没有 setter，通用
`SurfaceControl::setHdrMetadata` 是 libgui 的 C++ ABI。所以 mpv 下 HDR10+ 片源按
HDR10 静态元数据播；动态元数据归 Media3（见 7.5）。

**帧率匹配**：先钉模式再起播。mp4 用 `FrameRateProbe`（`MediaExtractor`）在
load 前读容器帧率，切完模式等 400ms 再 load；mkv 的帧率在 EBML
`DefaultDuration` 里（`MediaExtractor` 不填 `KEY_FRAME_RATE`），由 `MpvPlayer`
起播后每 50ms 轮询 `container-fps`、拿到就回调。之后按「同分辨率、刷新率是
片源帧率整数倍且倍数最小」选模式，写 `preferredDisplayModeId`（同时设
`preferredRefreshRate`）；API 30+ 再调
`Surface.setFrameRate(fps, FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)`。`onStop` 把
`preferredDisplayModeId` 交还系统（设 0）。

起播丢帧实测：P5 mkv（24p 软解）从 6–7 帧降到 1；4K HDR10 mp4（24p 硬解）从
3 帧降到 1，之后都不再增长。

| 片源 | 选中模式 | 倍数 |
| --- | --- | --- |
| 30p | mode 4 @ 60Hz | ×2（最小整数倍，不盲目上 120） |
| 24p | mode 6 @ 120Hz | ×5 |
| 23.976p | mode 6 @ 120Hz | ×5.005 |
| 25p | mode 6 @ 120Hz | ×4.8（无整数倍，退回最高刷新率） |

24p 时 `dumpsys display` 的 `mActiveModeId=6`、SurfaceFlinger `vsyncRate=120.00Hz`；
切模式不重建 Surface（`EGLSurface` 日志只有 SRGB→PQ 两次）。

**已知边界**：

- OnePlus 的 `dumpsys display` 仍是 `mActiveColorMode=0`、`hdrSdrRatio NaN`——
  ColorOS 不把 HDR 当 color mode，以 SurfaceFlinger 层的
  `dataspace=BT2020_PQ/HLG` + `DEVICE` 合成为准。
- HLG 静态元数据：`apply_static_hdr` 对 PQ / HLG 都写；实测 HLG 层
  `hdr metadata types=1`，CTA861_3 要片源带 `max-cll/max-fall` 才写。
- SDR 回退：`--es force_sdr 1` 时设 `target-colorspace-hint=no`、
  `target-prim=bt.709`、`target-trc=bt.1886`、`tone-mapping=auto`、
  `hdr-compute-peak=yes`，并强制 dataspace SRGB；实测 SF 层 `V0_SRGB types=0`。
  什么时候回退由 A7 路由按 `DeviceProfile` 判，现在只是验证页开关。
- 帧率匹配目前只在验证页；正式实现要挪进播放器控制器，并处理 VFR。

**TV 端显示能力判定与「HDR 直出」开关（2026-12-19）**：`:player` 的
`DisplayHdrProbe` 读 `Display.hdrCapabilities`（API 24+，API 23 退回空类型 + 峰值
口径）与 `MediaCodecList` 的 `video/dolby-vision`；`HdrOutputPolicy` 统一决策：

- 显示端声明了 `HDR10` / `HLG` 类型即视为能直出对应 HDR，**不再要求峰值 ≥ 1000
  nit**；拿不到类型声明（手机 / 老设备）才退回旧峰值门槛（保持手机行为）。
- `hdrEnabled=false`（TV 设置「HDR 直出」关闭）一律 SDR tone mapping。
- DV：P5 恒 SDR（IPTPQc2 无兼容层）；P7 / P8 也一律 SDR tone-map（DV 要经
  RPU 整形再 tone map；硬解帧已按 PTS 注入 in-band RPU，BL-only 固定补偿已移除）。
- 起播前 `preDecideHdrOutput()` 按显示能力先置 SDR 消掉首帧直出窗口；`MpvPlayer`
  的实际输出标签取 `video-params/gamma` + native 实际生效的
  `target-colorspace-hint`（`yes` 才是真直出），播放页规格行显示实际输出
  （如 `DV P8 → SDR` / `DV P5 → SDR` / `HDR10 → SDR`），不显示文件声称格式。

### 7.4 Dolby Vision

`:player` 的 `DolbyVisionProbe` 在文件头 1MB / 尾 2MB 找 `dvcC` / `dvvC` 与紧随其后的
配置记录（`version_major=1`，profile 1..9）。MP4 在四字符码后 4 字节；MKV 的 `dvcC`
是 `BlockAddIDType`、后面还有 EBML 长度，命中后在 +4..+12 里找 `01 00` 开头。
VFS 拿不到路径，所以有随机读版本 `probe(readAt, size)`，先用 `VfsFile` 探再起播。

**P5 发紫的三层根因**（第 2 层修完还紫，是第 3 层的构建缓存没生效）：

1. **Android 的 mpv 没有 gpu-next 后端**（决定性）。v0.42.0 tarball 的
   `render_backends[]` 只有 `gpu` / `sw`，render API 落到老 `gpu`，它一上来就
   `mp_image_params_restore_dovi_mapping()` 把 DV 映射连 RPU 剥掉，IPTPQc2 被当
   BT.2020 输出 → 绿紫；桌面端早就是 gpu-next，所以同一张 `p5.mkv` 在 Mac 正常。
   修法：mpv 钉含 `gpu-next render backend` 的 `1eb941f`，并在 `create_render_context()`
   显式传 `MPV_RENDER_PARAM_RENDERER="gpu-next"`——不能靠默认探测，gpu-next 失败
   会**静默**回退到老 gpu。
2. **libplacebo 编译时把 DOVI 关了**（`-Ddovi=disabled -Dlibdovi=disabled`），
   gpu-next 也拿不到 RPU。已补 libdovi 并全开。
3. **构建缓存让修好的参数没生效**：`.done` 标记只判断「文件存在」，改成
   `-Ddovi=enabled` 后旧标记仍算完成，x86_64 那份 libplacebo 一直是 disabled，
   `PL_HAVE_DOVI` 未定义；libplacebo 用它门控 `PL_HAVE_LAV_DOLBY_VISION`，mpv 又
   用后者门控 DV 元数据映射——RPU 一句都没传给渲染器，于是又紫。
   防复发（`scripts/android/build-mpv.sh`）：`.done` 写「配方」（源码目录 +
   configure/meson 参数），对不上就重建；`ensure_tar` 记包名，换 `MPV_COMMIT`
   会重新解压；`verify()` 硬查 `PL_HAVE_DOVI`，缺了直接 `die`。

**判断 DV 链路通没通只看一行日志**：`[vd] Decoder format:` 是
`yuv420p10 dolbyvision/bt.2020/pq/...` 才对；出现 `auto/auto/auto` 就是 RPU 没
进渲染器，比看截图快。

**硬解偏色的真凶是静态元数据，不是解码器**（2026-11-30 定位）：`mediacodec-copy`
的帧确实没有 `AV_FRAME_DATA_DOVI_METADATA`（实测 `pixfmt=nv12`、`CL=unknown`），
但这只丢增强层，不会让颜色错。真正的问题在 `apply_static_hdr()`：容器没给
MaxCLL / MaxFALL 时，libplacebo 会把 `hdr.max_luma` 填成 PQ 的名义峰值 **10000**，
我们把这个「推断值」原样写进 `EGL_SMPTE2086_MAX_LUMINANCE_EXT`，显示端就按
10000 尼特做 tone mapping，整幅画面被压暗发灰。同一部片同一位置实测：

| 路径 | `hwdec` | 写的静态元数据 | 画面中心平均亮度 |
| --- | --- | --- | --- |
| 硬解 + 旧代码 | `mediacodec-copy` | `max=10000` | (5, 50, 82)，总和 137 |
| 软解 | `no` | `max=1001`（RPU） | (25, 135, 174)，总和 334 |
| 硬解 + 不写推断值 | `mediacodec-copy` | 不写 | 与软解同一个画面（青色天空、饱和沙尘） |

修法：`max_luma >= 9999 && max_cll == 0 && max_fall == 0` 视为「元数据缺失」，
不写 EGL 元数据，交给显示端按默认约 1000 尼特处理（等同没有 MDCV 的 HDR10）。
这也顺带修好了所有「容器没写静态元数据」的 HDR10 硬解片。

**解码策略：P5 软解，P7 / P8 硬解**。P5 的像素是 IPTPQc2，没有 RPU 直接渲染成
绿紫，必须软解；P7 / P8 的 in-band RPU 已按 PTS 注入硬解帧（decoder format
`dolbyvision`），libplacebo reshape 后色相不会错（见上表），4K24 硬解还有余量。
但要**按 SDR 呈现**才不会暗、艳，见下面的 `tone-mapping=mobius`。

**profile 从哪来**：本地文件起播前用 `DolbyVisionProbe` 探 `dvcC` / `dvvC`（P5
就直接软解，不用先闪一帧绿紫）；网络源起播前不读码流（8 MB 前缀会拖慢起播），
由 mpv 打开文件后报的 `current-tracks/video/dolby-vision-profile` 补判——MKV 的
`dvcC` 在文件头，demux 阶段就解析好了，`FFmpeg` 侧 MP4 同名 side data 也一样。

**运行时切软解必须重建视频链**：只 `set hwdec=no` 会让视频链停在半新半旧的状态
（解码格式变成 `dolbyvision`，filter / VO 还是硬解那套），实测**整屏发绿**。
正确做法是 `hwdec=no` 后把视频轨关掉再打开（`vid=no` → `vid=auto`），等于重建
整条链，画面与「起播前就设软解」一致。P5 的 `vid` 重建放在下一轮状态轮询里做，
不阻塞。

**软解兜底性能**（P5 走这条路，OnePlus NE2210 4K24 P7 FEL 实测）：`mpv_render_context_render + swap`
稳定 23 ms/帧（24p 的预算是 41.6 ms），`estimated-vf-fps` 23.976，
`decoder-frame-drop-count` 恒 0。

**修完元数据还不够：Android 拿不到 DV 的 RPU，只能按裸 HDR10 映射**（2026-11-30 定）。
同一部片、同一个 libmpv 版本（0.42.0 / libplacebo 7.387.0），Mac 产品播放器的画面
明显更浓、更透，Android 发灰。逐项排除后根因只有一条——**解码器给不给 DV 元数据**：

| 端 | 解码 | `[vd] Decoder format` |
| --- | --- | --- |
| macOS（VideoToolbox） | `hwdec=auto-safe` | `3840x2160 p010 dolbyvision/bt.2020/pq/...` |
| Android 硬解（MediaCodec） | `mediacodec-copy` | `3840x2160 nv12 bt.2020-ncl/.../pq/...` |
| Android 软解 | `hwdec no` | `yuv420p10 dolbyvision/...`，但 P7 的 BL 会被当成 IPT 整形 → 整屏发绿，不可用 |

VideoToolbox 把 RPU / EL 一起交给 libplacebo（`pl_shader_dovi_reshape` 生效），
`mediacodec-copy` 只给 BL。所以同一套 `tone-mapping=mobius`，Mac 是 DV 母版的颜色，
Android 是裸 PQ 的 BL：中位亮度能对上，色度只有一半、暗部整体抬起。这也解释了为什么
反复调曲线都「灰」——缺的不是参数，是元数据。

**最终参数**（`mpv_gl.cpp` 的 `force_sdr_output()` 与 `setHdrPassthrough(false)` 的 SDR
分支，只在这条 DV→SDR 路径生效）：

- `tone-mapping=mobius`、`target-prim` / `target-trc` / `hdr-compute-peak` 全 `auto`：
  与 Mac 同一条链路（SDR surface 是 sRGB，gpu-next 自己推）。
- `target-peak=300`：不照抄 Mac 的 100——同一个值在 Android 上实测偏亮（中位 190 vs
  Mac 141），按 Mac 参考帧校准到 300（中位 140.5）。
- BL-only 补偿 `contrast=20 / saturation=45 / gamma=-13`：把缺 RPU 造成的「色度减半 +
  暗部抬起」按 Mac 参考帧的直方图补回来。普通 SDR 片不经过这条路径；HDR 直出时会
  复位成 0，不会串到别的片。（2026-12-25 更新：in-band RPU 已按 PTS 注入成
  DOVI side data，硬解帧与软解同一条 reshape 路径，该补偿已撤除——reshape
  之上再叠会过饱和。）
- 落地位置仍是 `MpvPlayer.setDolbyVisionProfile()`（本地预探）与
  `checkDolbyVisionProfile()`（网络源运行时补判）命中 DV 后统一调
  `setHdrPassthrough(false)`；**非 DV 片仍走 HDR 直出**，解码策略不变（P7/P8 硬解、P5 软解）。

实测（fnOS `歪心狼对阵 ACME` P7 FEL 4K24，暂停在 05:05 / 305.013s；画面区 2560×1072，
`lum=0.2126R+0.7152G+0.0722B`；Mac 截图已按 ICC 转到 sRGB）：

| 配置 | p1 | p25 | p50 | p75 | p95 | 平均色度 |
| --- | --- | --- | --- | --- | --- | --- |
| Mac 产品播放器（参考） | 17.1 | 96.2 | 141.6 | 172.3 | 195.2 | 41.6 |
| mobius + peak 100（照抄 Mac） | 79.7 | 158.4 | 190.4 | 211.0 | 222.2 | 27.6 |
| mobius + peak 500 | 44.2 | 108.2 | 133.8 | 153.1 | 167.4 | 22.6 |
| mobius + peak 300 | 55.5 | 123.0 | 150.3 | 171.1 | 186.6 | 24.2 |
| mobius + peak 300 + 补偿（采用） | 32.9 | 107.8 | 140.5 | 166.1 | 186.2 | 43.1 |

`target-peak` 在这条链路上是单调的：100 → 中位 190、300 → 150、500 → 134（数值越大画面越暗）。

硬解与软解同帧差约 10% 亮度、饱和度相对低 17%，是丢 EL + RPU 的代价；色调一致，
硬解 4K24 余量更大（`mediacodec-copy`、0 解码丢帧），所以默认走硬解。

实测：

| 片源 | 结果 |
| --- | --- |
| `samples/p5.mkv`（3840×2160 24p） | `hwdec no`、`prim bt2020 · trc pq · sig-peak 4.93`、fps 24；起播切 120Hz×5 有少量呈现丢弃，之后 0，`decoder-frame-drop-count` 恒 0 |
| `samples/p7-fel.mkv` | `profile=7`、硬解、`Decoder format` 无 `dolbyvision`、静态元数据不写、23.976fps、0 丢帧 |
| fnOS `歪心狼对阵 ACME`（P7 FEL 4K24 65Mbps） | mpv 报 `dolby-vision-profile=7` → `mediacodec-copy`；`max=10000` 不写，再按下面「DV 走 SDR」呈现，`estimated-vf-fps` 23.976、解码丢帧 0 |
| fnOS `这货哪来的`（1080p SDR） | 无 profile、`mediacodec-copy`、不切软解、不写 HDR 元数据 |
| 4K HDR10（`dv-hdr10-4k-30s.mp4`） | 无 profile、`mediacodec-copy`、`prim bt2020 · trc pq` |
| SMB `Lovesick S01E01`（9.36GB，2160p DV P5） | 探到 `profile=5` 自动软解；20s 窗口 19 帧全在起播 seek，之后 12s 不再增长；cache 14.1s，读速 ~4.8MB/s |

**判颜色只认 mpv 自己的截图**：`screencap` 拿的是 SurfaceFlinger 合成后的输出，
BT2020/PQ → SDR 由系统 tone mapping 负责，和 mpv 截的不是一张图（NFS 上的
`Lovesick` 用 `screencap` 时天空明显过饱和）。同一帧与 Mac 产品播放器比：

| 渲染路径 | 平均 RGB | 结论 |
| --- | --- | --- |
| Mac 产品播放器（gpu-next，参考） | (49,42,37) | 暖肤色 ✓ |
| Android gpu-next（修后） | (41,35,31) | 同比例暖肤色 ✓ |
| Mac `--vf=format:dolbyvision=no`（剥 DV） | (107,88,96) | 品红 ✗ |
| Android 老 gpu（修前） | 整屏洋红 / 紫 | ✗ |

修后两端的 R:G:B 比例是 1.32:1.13:1 与 1.32:1.14:1；Android 整体低约 16%，是手机
PQ 直出、截图再转 SDR 的亮度差，不是色偏。跨端只比**色相 / 串色 / 白是否中性**，
亮度要等真机 HDR 屏看。反过来验「mpv 的 HDR 输出本身没偏色」用合成 HDR10 彩条：
mpv 与 Media3 两条路径 `screencap` 的六条彩条中心色几乎相同。

两个操作坑：4K 软解 seek 后要 3–10 秒才有第一帧，`shot_at` 贴着 `seek_to` 会
「no frame」；`gpu-next + GLES` 下截图偶发 `Taking screenshot failed.`，验证页
重试 3 次。

一键回归：`tests/android/verify-dv.sh [<p5.mkv>] [-s <serial>]` —— 推片源、
`hwdec no` 起播、断言 `Decoder format` 里有 `dolbyvision`（断了退出码 1），再打
一张截图的 `R/G`、`B/G` 供人判读，十几秒就能报出根因 3 复发。

4K P5 软解在骁龙 8 Gen 1 上能跑满 24p，不需要「只降级不软解」的兜底；低端机以后
按 `dumpsys media.codec` 的 DV 解码器能力再分流。

**TV 端 DV 输出（2026-12-19，2026-12-26 按当前实现修正）**：路由见 §3.2
`TvRoutePolicy`；显示端判定与 `HdrOutputPolicy` 见 §7.3。TV 上真 DV 设备（显示端
DV + 平台解码器、profile 覆盖片源、无代理）且「HDR 直出」开启时 P5 / P8 改走 Media3
平台解码器直出；无 DV 能力 / 解码器不覆盖 profile 时一律留 mpv 整形（P5 软解，
P7 / P8 硬解优先；`HdrOutputPolicy` 对 mpv 输出标签报 `DV P5 → SDR` /
`DV P7/P8 → SDR`，不再有旧「P5 无 DV 能力时 Media3 只播 BL」的兜底）；P7 / P8
始终留 mpv（非 GL3 老盒子自动路由走 `MPV_EMBED` 硬解直出，其余走 GL + in-band
RPU 注入 + libplacebo reshape 后 SDR tone-map，无 HDR10 直出分支）；带代理的 P5
留 mpv SDR（`DV P5 → SDR（需代理）`）。手机端保持 `RoutingPolicy` 原规则与既有峰值
口径。

### 7.4.1 HDR 直出的设备前提（模拟器上暴露的真 bug）

`target-colorspace-hint=yes` 是「把 PQ 原样交给显示端」，要求显示端**真的接住
PQ**。设备支持 HDR 只是第一个前提，EGLSurface 能不能用
`EGL_GL_COLORSPACE_BT2020_PQ_EXT` 建出来是另一个：模拟器（SwiftShader）扩展里
连 `EGL_KHR_gl_colorspace` 都没有，带属性建面一律 `EGL_BAD_ATTRIBUTE`，只能无属性
创建 → surface 实际是 sRGB，而 mpv 仍按直出渲染 PQ，HDR / DV 片源整片偏色，
SDR 片源正常。

修法（`mpv_gl.cpp`，命中任一处就永久关直出）：

1. `init_egl` 没有 `EGL_KHR_gl_colorspace`：在**建面之前**就设好
   `target-colorspace-hint=no / target-prim=bt.709 / target-trc=bt.1886 /
   tone-mapping=auto`，首帧就是 tone map 过的；
2. 带 PQ/HLG 属性建面失败、回退成 sRGB surface；
3. 之后 Java 再调 `setHdrPassthrough(true)` 也忽略（否则一次误调又整屏偏色）。

日志出现 `EGL 无 EGL_KHR_gl_colorspace：改由 mpv 做 HDR→SDR tone mapping`
就是走了回退。模拟器上用 mpv 截图验过：8-bit / 10-bit BT.709 彩条与 ffmpeg 解
同一帧差 1–3，HDR10 PQ 彩条白 `(221,221,221)` 完全中性、二次色两通道相等。

HDR10 彩条里 2020 纯色映射到 709 会「变淡」（绿 `(0,214,126)`、蓝 `(0,50,170)`），
这是 mpv 默认的 perceptual gamut mapping，不是矩阵错：`--es mpv_prop
"gamut-mapping-mode=clip"` 下同样三条回到 `(0,233,0)` / `(0,0,231)`。要不要换
默认值，等真机 / 电视上对参考片再定。

判「偏色」看**白色物体是否中性**，不是整帧平均色：`Lovesick` 晾衣绳那个镜头
（NFS 310s 附近）整体偏暖是逆光 + 纱帘的调色，同一帧 HDR 直出与 `force_sdr`
的高光 R−B 都是 +50 左右。

新设备（真机 / 电视 / 盒子）先跑一遍：

```bash
tests/android/verify-color.sh -s <serial>                  # 真机
tests/android/verify-color.sh -s emulator-5554 --hwdec no  # 模拟器
```

脚本自己生成片源、推设备、用 mpv 截图，按「白是否中性 / 主通道够不够亮 / 有没有
串色 / 黑位」判，退出码非 0 即失败，最后打印本次的直出降级日志。

### 7.4.2 SDR 片「整体抬亮」（2026-11-30 定：SDR surface 多编码一次 sRGB）

现象：手机（NE2210）SDR 画面整体抬亮（黑位 21→76、p50 108→171），同一份 APK 在
5502 盒子上正常。

**根因**：SDR 出画时给 EGLSurface 传了 `EGL_GL_COLORSPACE_SRGB_KHR`，驱动据此把
默认 framebuffer 当 sRGB 目标，而 gpu-next 写进去的已是 sRGB 编码值，被硬件再编码
一次。5502 没有 `EGL_KHR_gl_colorspace`，走无属性建面，所以一直是对的。

**修复**：`egl_colorspace_for()` 在 SDR 时返回 0（无属性建面），只有真 HDR
（BT2020 PQ / HLG）才带 colorspace 属性。

旧结论「两个测量假象叠加、渲染链没有 bug」是错的，抬亮是真实 bug；当时只在一台
设备上调参，把设备分支差异当成了片源问题。教训：跨端比色先找一台正常的设备做基线，
再二分定位差异；抬亮签名接近 `OETF(in)` 时优先怀疑多编码一次。

DV 校准表同理：单次截帧有 seek 抖动，同一续播位置两次抓到的是不同镜头，
逐数字复现不了。回归时以同帧（position 触发）+ 色调/色度比例判断，不逐位比
percentile。

### 7.5 Media3（A6）

`Media3Player` 是 ExoPlayer 的最小封装（SurfaceView + 播放 + 格式回调）；
`Hdr10PlusProbe` 直连 `MediaExtractor` + `MediaCodec` 看**输出格式**。三条路径
在同一台 OnePlus 上：

| 路径 | dataspace | SF 层 `hdr metadata types` |
| --- | --- | --- |
| mpv 软解 | `BT2020_PQ` | 1（SMPTE2086，EGL 扩展写入） |
| Media3 硬解，真 HDR10 | `BT2020_ITU_PQ` | 1（平台 `hdr-static-info`，25 字节） |
| Media3 硬解，HDR10+ | `BT2020_ITU_PQ` | 4（`hdr10-plus-info`，64 字节） |

`4` 是 `HDR10PLUS_SEI` 位标志（SMPTE2086=1、CTA861_3=2、HDR10PLUS=4）。同一份
PQ 片源去掉 ST2094-40 后 `types` 从 4 回落到 1，说明不是误报。**HDR10+ 只能走
Media3。**

4K HDR10（`gen-hdr-sample.py` 生成 3840×2160 / 24p / Main10 / BT.2020 PQ）：
mpv `nv12 · mediacodec-copy`、`mode 6 @ 120Hz`，启动掉 3 帧后不再增长（10 秒样片
启动 6 帧，只是预热时机差异）；Media3 `hvc1.2.6.L153.B0`、
`ColorInfo(BT2020, Limited range, ST2084 PQ, 10bit)`，30 秒全程 **0 掉帧**。

能力与字幕：

- **音频**：OnePlus 有 `audio/ffmpeg`（`OMX.ffmpeg.vtrial.decoder`），DTS 5.1 /
  TrueHD 5.1 样片直接交给 Media3 能播，mpv 侧也正常——这台机器不需要自建 FFmpeg
  音频扩展；缺 `audio/ffmpeg` 的低端盒子才需要，按 `DeviceProfile.audioCodecs` 判。
- **tunneling**：手机 `MediaCodec` 没有 `FEATURE_TunneledPlayback`，等 TV / 盒子
  （B3 / A11）验。TV 会话现在以 `enableTunneling=true` 打开
  `DefaultTrackSelector.Parameters.setTunnelingEnabled(true)`，设备与解码器都声明
  支持时由系统同一时钟走隧道播放，不支持时自动不启用。
- **TV 音频直通 / 解码**：TV 设置新增「音频直通」开关（默认开）与「HDR 直出」开关
  （默认开）。Media3 侧 AudioSink 按输出设备声明的编码自动旁路 AC3 / EAC3 /
  DTS / DTS-HD / TrueHD，设备没有对应解码器也能出声；关掉直通时 `Media3Player`
  用 `DecodeOnlyAudioSink` 包一层，强制压缩音轨走解码。TV 会话同时接管音频焦点
  （`handleAudioFocus=true`，手机仍由 `PlaybackAudioControl` 管）。
- **PGS**：内嵌 PGS 由 `PgsParser` 出位图 cue，`SubtitleView` 正常显示。
- **外部 `.sup`**：`PgsParser` 只认 Matroska 载荷，裸 `.sup` 每段前还有 13 字节
  `PG` 头，整文件喂进去会越界。新增 `SupSubtitleParser` 按 `.sup` 分段拆，复用
  PCS/ODS/PDS/END 解析；无 `PG` 头的数据原样交给 `PgsParser`。MIME 是
  `MimeTypes.APPLICATION_PGS`（`application/pgs`，写错会被当 SRT 静默丢掉）。
- **外挂字幕选中**：内嵌与外部 PGS 的 MIME 相同、`Format.id` 又不填，reload 后
  内嵌轨会抢回默认。给 `SubtitleConfiguration` 设 `label=文件名`，在
  `onTracksChanged` 里按 label 找回外挂轨并强制选中。
- **mpv 字幕时序**：`loadfile` 后立刻 `sub-add` 会赶在文件打开前，mpv 拒绝。
  `MpvPlayer` 在拿到 duration 前挂起字幕，`pollLoop` 看到片长再补
  `sub-add ... select`；播放中调用仍立即生效。
- mpv 的 `sub-auto` 会默认加载同名外挂字幕，验证内嵌轨时要改名或去掉同名文件。

### 7.6 路由 / 切换 / 回退（A7）

- 自动路由实测：`dv-hdr10plus.mp4` → `engine media3`（「片源带 HDR10+，动态元数据
  交 Media3」），`dv-multitrack.mp4` → mpv（「无 HDR10+，用默认 mpv」）。
  `--es engine` 仍优先于自动路由。
- 切内核：mpv → media3 从 ~4s 接着播到 `pos 7.4s`，轨道 / 章节 / 会话按 Media3
  重建；再切回 mpv 接着播（`pos 27.5s`）。三个坑：
  - 启动 Intent 带 `FLAG_ACTIVITY_NEW_TASK`，直接复制再 `startActivity + finish`
    会把新 activity 也收掉；要新建只带 url / engine / sub / hwdec / force_sdr /
    seek_to / speed / paused 的干净 Intent。
  - mpv 的 `destroy` 会 join 渲染线程并等 mpv 退出，偶尔卡十几秒；放到后台线程，
    主线程只做 `detach`。
  - 帧率匹配在 `onStop` 设 `preferredDisplayModeId=0`；ColorOS 上
    `mActiveModeId` 不一定马上回默认（别的应用也请求了 120Hz），以窗口属性为准。
- 自动重试：Media3 起播失败时把 `positionMs` 放进新 Intent 换 mpv（`fallback=1`）。
  用 `rv20.rm`（Media3 不支持、mpv 能解）实测：`ExoPlaybackException: Source error`
  → 同进程 `engine=mpv` 重新加载，`切换后恢复：0ms`，正常播到 EOF。

### 7.7 原盘入口（A8）

`:player` 的 `DiscSource` 在加载前识别原盘，路由直接判给 mpv：

- **目录**：`<root>/BDMV/index.bdmv` 存在 → `root`；直接给到 `BDMV` 时自动上跳。
- **ISO**：≥ 1MB、32768 处有 UDF 卷识别序列（`BEA01` / `NSR02` / `NSR03`）、
  且前 4MB 出现 `BDMV` 目录名，两个条件都满足才算，避免误判普通 UDF 镜像。
- 验证页状态行显示「原盘 BDMV 目录 / ISO 镜像」。

用合成结构（`movie-disc/BDMV/{index.bdmv,MovieObject.bdmv}` 与合成 UDF
`fake-bd.iso`）验过入口链路：路由都正确，mpv 打开后报 `unrecognized file
format`（没有真实播放列表，符合预期）。**真实原盘播放仍未验**，缺未加密样片。

### 7.8 VFS（A9）

**WebDAV**：`DavVfs` 用 OkHttp（`HttpURLConnection` 不允许 `PROPFIND`），
`Depth: 1` + Basic 认证，解析 `207 Multi-Status`，`HttpUrl.resolve` 处理绝对 /
相对 `href`，目录名 URL 解码。播放时 mpv 设
`http-header-fields=Authorization: Basic ...`；Manifest 的
`network_security_config` 放开局域网明文，HTTPS 仍只信系统 CA。
验证环境：`tests/android/dav_server.py` + `adb reverse tcp:8099`。实测中文目录、
`seek_to 4000` 后 `position=5600 → 7600`、错误密码返回 401 不静默。https 源的
mpv 播放由 mbedTLS 提供（见 7.1），Media3 侧走 OkHttp 自己的 TLS。

**SMB**：`SmbVfs` 用 smbj 0.13.0（SMB2/3，不支持 SMB1），一个连接 + 一个会话，
按共享名复用 `DiskShare`。路径手工拆分 + 每段 `Uri.encode`（`java.net.URI` 拒绝
空格 / `[ ]` / `!`），实测 `Shippuu! Iron Leaguer Blu-ray BOX [BIXA-9069]`、
`[DVDISO]ポケットモンスター…`、`Sailor Moon` 都能进出。

播放不走 SMB：mpv 与 Media3 都不认 `smb://`。`VfsHttpBridge` 把 `VfsFile` 通过
`127.0.0.1:<随机端口>` 暴露成 HTTP，只做 GET / HEAD / `Range`，读块 256KB，
必须 keep-alive（4K 每秒几十次读）；连接线程里的异常只结束当前连接。实测：

| 项 | 结果 |
| --- | --- |
| 浏览 | `影视` 根 20 项；`Bomberman Jetters JP BDMV` 9 项；`乐高幻影忍者合集.S01` 280 项；`大风车` 579 项；BDMV 目录全部可进出，中文 / 空格正常 |
| mpv + 桥接 | `Lovesick S01E01`（9.36GB，DV）→ `seek_to 15000` 后 `pos 15140ms`；cache 1.5s → 27.9s，读速 ~4.5MB/s |
| Media3 + 桥接 | `乐高…S01E22`（3.28GB，SDR HEVC）→ `first frame rendered`，seek 发 `bytes=` → 206，`drops 0` |

`Range` 语义：mpv 先读尾部 moov（`bytes=<size-170K>-`），再按 seek 位置要
`bytes=<offset>-`；Media3 seek 同样发 `bytes=`。两者都走这条路径，没有额外
DataSource。

**NFS**：纯 Kotlin 的 NFSv3 客户端（`core/vfs/nfs/`），不用 libnfs——XDR、
ONC RPC 记录标记、AUTH_SYS、rpcbind `GETPORT`、`MOUNT`、`LOOKUP`、
`READDIRPLUS`（cookie 分页）、`READ` 全在 Kotlin 里，没有额外 native 库要编、
要过 16KB 对齐，也能在 Mac 的 JVM 上直接测。

- 地址 `nfs://host/export/sub`：导出点只有服务器知道，`MOUNT` 从最深路径往上
  逐个试，成功那层就是导出点，余下段用 `LOOKUP` 走。
- 只支持 AUTH_SYS；uid / gid 默认 `65534`（anonymous），按 IP 放行或 all_squash
  的导出直接可读，要特定身份时构造传入。
- 端口走 rpcbind（111），`GETPORT` 查不到时退回 2049；`Nfs3Client` 留了端口注入
  口，单测与「rpcbind 被墙」都能用。播放和 SMB 一样经 `VfsHttpBridge`。

`FakeNfsServer`（测试源码里的真 NFSv3 服务器）端到端覆盖：列目录、导出点在更浅
一层时逐级回退、按偏移随机读、中文目录名、AUTH_SYS 传 uid/gid、桥接 `Range`、
找不到导出点的报错、300 项目录分页。

真服务器：NAS 自己就开了 NFS，导出 `/fs/1000/nfs`（匿名可读）。先在 Mac 的
JVM 上用门控测试 `NfsLiveTest`（`NFS_LIVE=1 NFS_URL=...`）校准协议，
再上手机：

| 项 | 结果 |
| --- | --- |
| Mac JVM 列表 / 读 | `nfs://<nas-ip>/fs/1000/nfs` 自动挂到 3 段导出点，2 项；进 `影视` 20 项；读 95GB ISO 前 4KB 成功 |
| 手机浏览 | `影视` 20 项；`保种2` deep=1 递归 101 项；中文、空格、`@` 全对（URL 每段编码） |
| 手机播 1080p AVC | `seek_to 60000` → `pos=60200ms`，bw ~8.4MB/s，`drops 0`，`hwdec=mediacodec-copy` |
| 手机播 4K DV P5 | `seek_to 300000` → `pos=300884ms`，`DV profile=5` 软解，`prim bt.2020 · trc pq`，`drops` 停在 5，bw ~8.5MB/s |

`adb shell` 同 SMB：路径里的中文先 percent-encode 再传给 `--es nfs` / `--es nfs_play`，
否则设备端 shell 会改字节。脚本见 `tests/android/verify-nfs.sh`。

**未做**：共享名枚举（SMB2 无公开接口，目前用
`tests/android/smb-enum.py` 的 impacket `srvsvc.NetShareEnumAll` 在桌面问，App 里
要求用户知道共享名）；`VfsEntry` 接核心虚拟源（`dv_hub_replace`）。
**SMB / NFS 上的 BDMV 原盘还不能直接播**：桥接只服务单文件，libbluray 需要本地路径或
可列目录的流；当前要播原盘得先下载，或走能直接给出路径的本地存储 / ISO。

### 7.9 手机特性（A10）

- **PiP**：按钮与按 Home 都能进画中画，Surface 缩到 787×443 时 mpv 重建
  `EGLSurface`。重建时置 `force_render`，即使没有新帧也把上一帧重画进新 buffer，
  否则 PiP 窗口是黑的。
- **前台服务**：`PlaybackForegroundService` 把那条 MediaStyle 通知提升为前台
  （id 1001，`foregroundServiceType="mediaPlayback"`）。实测
  `isForeground=true foregroundId=1001`，按 Home 后 position 继续增长
  （2.0s → 14.1s），进程 60 秒后仍存活，`dispatch pause/play` 正常。
- **下载**：`MediaDownloader` 落 `filesDir/downloads`（Android 11+ 的 external
  专属目录部分 ROM 上 adb / 播放器读不到），先写 `.part`，用
  `Range: bytes=<已下载>-` 续传，服务器不回 206 就从头下，完成后改名。实测 11.9MB
  全新下载、5MB 断点续传后 `md5sum` 一致、离线播放正常。
- **媒体下载**：把可直连的媒体源存到本机、下完直接入库可播（详情页 → 下载）。
  - **可下载范围**：Emby / Jellyfin / fnos / Plex / 自定义源里播放地址是
    单文件 http 直链（`isDirect`）的条目——带鉴权头与代理走同一套
    `PlaySource`。strm（只有引用不是文件）、本地源（已是本机文件）、
    115 / 夸克（网盘签名链另走流程）、直播（不是文件）不提供；m3u8 / mpd
    是播放列表不是单文件，同样排除。自定义源走本地媒体代理时 `isDirect`
    为 false，自动落在范围外。
  - **落盘**：`getExternalFilesDir(null)/downloads`（应用专属目录，免权限；
    拿不到时退回 `filesDir/downloads`）。先写 `.part`（名字带条目标题短哈希，
    同标题不同条目不写串），`Range` 续传；服务器回 416 说明断点比文件还长
    （源被改过 / `.part` 已完整没来得及改名），删掉 `.part` 自动从头重下
    一次，再 416 才报错。文件名 = 清洗后的标题 + 后缀（URL 后缀 →
    Content-Type → Content-Disposition → 兜底 mp4）。
  - **队列与进度**：串行下载（并发 1），进度按 250ms 节流；速度是指数平滑
    估算（EMA），总量未知时只报已下大小与速度。失败 / 取消可重试（`.part`
    在就续传），排队中取消是原子的——不会出现「取消了还被泵起来跑」。
  - **入库**：第一个文件落地时创建固定本地源「下载」（id `downloads`，
    kind `local`，目录为空时不建，避免重扫报「没有认得的视频文件」）；
    每次完成后 `reconnect` 触发目录树签名重扫，文件立刻出现在媒体库可播。
    kind `local` 本就不参与 WebDAV 同步目录。任务里删已完成文件会同步
    重扫，库里条目跟着消失。
  - **界面**：详情页动作行一颗「下载」圆钮（随任务态变文案：下载 / 排队中 /
    x% / 下载中 / 已下载 / 重试）；`DownloadsSheet` 弹层列全部任务（进度条、
    取消 / 重试 / 删除、清掉已结束）；有排队或下载中任务时 tab 栏上方出现
    进行中胶囊（百分比或速度摘要），点开弹层。完成 / 失败走应用内通知，
    不常驻。
  - **边界**：下载挂在进程作用域上，应用被杀即停（没有前台服务）；网盘
    （115 / 夸克）下载未做；同标题条目最终文件名相同，第二个会看到第一个
    的文件直接按完成处理（`.part` 阶段有哈希隔离，最终名没有）。
- **本地副本优先**：原源点播放先查持久下载索引
  （`filesDir/download-index.json`，条目 id → 本地路径）：有副本且文件实存
  → 播放地址换成本地路径（离线可播、省流量），播放页轻提示「播放本地下载
  副本」；记录在但文件被删、或无记录 → 回退原网络直链，行为与现态一致。
  匹配粒度与下载侧同为条目级（电影整片 / 剧集单集各自匹配）；索引在下载
  完成落盘时种、删除已完成任务时摘，文件被外部删掉不摘（裁决实查存在性）；
  重启后对已有副本的条目再入队直接按「已下载」处理，不重传。
- **下载条目点开跳回原源详情**：媒体库「下载」源里的条目点开，若下载索引里
  有该文件标题的条目、且条目对应的原源仍在源列表并当前连接正常，直接跳
  **原源条目的详情页**（完整服务端元数据）；原源不可连（含源已删）、或索引
  无记录（孤儿文件 / 手改目录）时留在本地条目详情。匹配桥是下载文件名主干
  （索引新增 `fileTitle` 字段，完成落盘时种、旧记录装索引时从路径现推补齐）：
  本地库按文件名收条目、条目 id 由核心编码，文件名主干是点击点同步可得的
  唯一两侧一致的字段；可连判定复用既有源连接状态（源列表 + 连接结果快照），
  不新造探测——断网后未刷新连接前快照可能是旧值，与根页源卡同口径。裁决是
  纯函数三态（`DownloadIndex.resolveOriginalJumpTarget`），接线在源首页条目
  点开处（导航层），详情页本体与回调签名不变；搜索页 / 观看记录页的点开路径
  未接此裁决。
- **下载钮文案 / 配色回落持久索引**：下载钮（含「已下载」态）原先只读内存
  任务表，进程重启后表空、副本明明在盘上按钮却回到「下载」且灰色。文案与
  配色裁决收进纯函数 `MediaDownloadPolicy.downloadButtonLabel` /
  `downloadButtonActive`：内存任务态优先（排队中 / 下载中百分比 / 已下载 /
  重试），无任务或已取消时回落持久索引的副本存在性
  （`DownloadIndex.localCopyFor`，实查文件）——与播放副本优先、下载条目跳回
  原源详情共用同一份持久真相。本地源条目详情本就不给下载钮（849 口径：
  本地文件没有下载语义），「已下载」态只出现在可下载源类型的详情上。
- **状态栏 / 刘海 / 挖孔**：内容页（`MainActivity`）改为**显示状态栏、只隐藏
  导航栏**——整页沉浸时 `statusBars` 的 inset 是 0，刘海屏顶部会空出一条和镜头
  一样高的白带，比遮住更难解释。顶部安全边取 `statusBars` 与 `displayCutout` 的
  较大值（`DvSafeTop`）：普通页由 `DvScaffold` 留白，大图页（源首页 / 详情）
  整页不缩、只把返回键压到刘海下面（`10.dp + DvSafeTop`）。播放页仍是全屏沉浸，
  顶栏用 `dvSafeEdgesPadding()`，横屏时连左右挖孔一起让开。真机 OnePlus NE2210
  （挖孔 128px / 42.7dp）验过：状态栏完整显示，媒体库标题与设置 / 观看页标题
  齐平（y=181px），源首页 / 详情返回键、播放页关闭键都在镜头下方。
- **边界**：无音轨的片源按 Home 后 Surface 被销毁，mpv 以显示为时钟不再推进，
  position 停住（带音轨不受影响）。播放器还没搬进服务——正式页要把
  MediaSession 与引擎一起搬进去，否则 Activity 被回收时播放会停。
  `Surface.setFrameRate` 在 Surface 已释放时会抛 `IllegalStateException`，统一走
  `setSurfaceFrameRate()`（先查 `isValid` + `runCatching`）。

### 7.9.1 手机播放页（静态布局 + 真实数据映射）

播放页先在 `:ui-phone` 里做成可独立预览的静态稿，再接核心数据——这样间距、
淡出、手势这些细节不依赖 NAS 和内核就能迭代。

**布局**（`PlayerScreen`）：

| 区域 | 手机横屏 | 手机竖屏 |
| --- | --- | --- |
| 顶栏 | 40dp，半透明渐变压在画面上 | 同左，保留状态栏 |
| 视频 | 铺满全屏（接内核后换成 `SurfaceView`） | 宽度 × 16:9，在顶栏下 |
| 底部控制层 | 片名 + 规格 + 时间进度 + 44dp 按钮行合成一个 `PlayerBottomChrome`，背后压一层底部渐变 | 同一个控件，竖屏只留进度 + 按钮，悬浮在画面内底部 |
| 视频下方 | — | 简介 + 选集横滑 |

`PlayerBottomChrome` 把「片名 / 规格 / 时间进度 / 按钮」放在同一个 Column、
只画一次背景。之前拆成「元信息」和「按钮」两个控件各自加渐变，交界处会露出
色差，看起来像两块内容。

- 3 秒无操作淡出；面板 / 菜单 / 拖动期间不淡出。
- 图标：顶栏 22dp（全屏 20dp），底部播放键 26 / 暂停 28dp、快退快进 26dp，
  选集 / 音轨 22dp、字幕 24dp。规格 chip 固定 10sp / 12sp、Medium——不写字号会
  继承 Material 的 16sp，比时间码（10–11sp）还大，HEVC / 1080p 那行会抢眼。
- 控制层出现时叠 `PlayerScrim`：顶 112dp 0.70 → 透明、底 190dp 透明 → 0.86。
  视频是 SurfaceView，Compose 采不到它背后的像素，做不了真正的背景模糊，渐变是
  等效替代。
- 顶栏右侧显示 `↓ 68.3 MB/s`（`cache-speed`，低于 0.05 MB/s 不显示）；进度条
  三层配色：已播 = 强调色、已缓冲 = `#DADBE1`、未缓冲 = `#4A4B50`，缓冲位置取
  `demuxer-cache-time` 与 `demuxer-cache-duration` 的较大者。缓冲 / 未缓冲用
  不透明色，白色半透会和底下的画面混色，亮画面上两段会挤成同一个灰度。
- 手势：点击唤出 / 收起、双击暂停、长按 2×、左右滑 seek；锁屏后只剩画面，
  长按解锁。
- 面板：音轨 / 字幕 / 选集 / 媒体信息；齿轮菜单里是内核、媒体信息、画面比例、
  选集、定时关闭。

**数据映射**（`PlayerUiModelFactory`）：核心的 `MediaDetail` / `PlaySource` /
`MediaInfo` 在 `:ui-phone` 里映射成 `PlayerUiModel`，UI 不碰核心类型。缺字段
如实写「未提供」，不编：

- 规格行：内核 / 动态范围 / 分辨率 / 帧率 / 码率，取自 `MediaInfo.video`；
- 音轨：优先 `MediaInfo.audios`，为空时退回 `PlaySource.audioStreams`；
- 字幕：第一项固定「关闭字幕」，语言码转中文（chi / eng / jpn…）；
- 媒体信息面板：视频 / 音轨 / 字幕 / 源 / 续播点；色彩范围缺失时给出显式提示，
  音轨为空时显示「源未提供音轨信息」。

**进入方式**（`PlaybackActivity`）：

```bash
# 演示数据（布局验收）
adb shell am start -n com.dvplayer.app/.PlaybackActivity --es mode landscape

# 真实条目
adb shell am start -n com.dvplayer.app/.PlaybackActivity \
    --es item 'local-smoke:f/p5.mkv' \
    --es config '{"id":"local-smoke","name":"本地冒烟","kind":"local","base":"..."}'
```

源配置落在 `:core` 的 `SourceStore`（SharedPreferences + JSON；密码仍走
`CredentialStore` 的 Keystore）。`--es config` 只用于调试，不落盘。

**实测**（Genymotion Android 12 / x86_64，`samples/p5.mkv`）：片名 `p5`、引擎
`mpv`、源「本地冒烟（local）」、直连、请求头 0；媒体信息面板 7 个视频字段全为
「未提供」，底部提示「源未提供色彩范围」；竖 / 横屏与各面板逐张截图，控制层在
两种方向下都没有「两块背景」的接缝。

#### 7.9.2 接内核（SurfaceView + mpv / Media3）

布局确定后播放页接到 `:player` 的 `PlayerEngine`，UI 不再模拟状态。

**分层**

| 层 | 职责 |
| --- | --- |
| `PlaybackSession`（app-phone） | 建内核、把 `PlayerEvent` 翻成 `PlayerPlaybackState`、退出写回进度 |
| `PlayerScreen`（ui-phone） | 受控：`playback` 为 null 时用 `PlayerUiModel` 的静态值（截图 / 预览），传入后位置 / 时长 / 暂停 / 倍速 / 轨道全听内核 |
| `PlaybackActivity` | `Load.Ready` 带上 `PlaySource` + `EngineId` + DV profile / `dvDetected`；`SurfaceView` + `AndroidView` 出画 |

- 窗口 `ColorDrawable(BLACK)` + Compose 根节点 `Color.Transparent`，SurfaceView
  才能透出来；视频按 `videoAspect` 居中，横屏片上下留黑。
- 本地文件走 `EngineRouter`（原盘 / DV / HDR10+ 判定），`--es engine mpv|Media3` 可强制。
- Media3 必须 `attachView(SurfaceView)`（裸 `attach(surface)` 不出画），并用
  `onVideoSizeChanged` 回填真实比例。
- 续播：直接读 `PlaybackMemory.position()`。**不能走 `PlaybackController.resume`**——
  local 源首播 `durationSeconds=0` 会被它当成「时长未知」放弃续播。
- `keep-open=yes`：播完停最后一帧，duration 不归零、画面不黑。
- `eglCreateWindowSurface` 修复：设备没有 `EGL_KHR_gl_colorspace` 时直接无属性建面。
  旧逻辑先试带属性两次，MTK 驱动在连续拒绝后窗口进入坏状态，连无属性创建都
  返回 `EGL_BAD_ALLOC`（HBY 5502 实测，整条出画路径断掉）。
- `mpv_wait_event` 用 200ms 超时 + `quit` 原子标记，不再用 `-1` 无限等：
  `mpv_terminate_destroy` 在 MTK 上不会唤醒阻塞中的 wait_event，`join` 永远卡住，
  退出播放页要等 ANR 超时。

**真机实测**（HBY 5502 / MT6762 / Android 9 / 720×1280 / 无 HDR）

| 项 | 结果 |
| --- | --- |
| 出画（mpv） | ✓ 修 EGL colorspace bug 后正常 |
| 暂停 / 播放 | ✓ |
| 进度条拖动 | ✓ 01:08 → 00:39 |
| ±10 秒 | ✓ |
| 倍速 1.25× | ✓ |
| 长按 2× / 松手恢复 | ✓ |
| 双击暂停 | ✓ |
| 左右滑 seek | ✓ |
| 右侧上下滑音量 | ✓ speaker 0 → 7（系统 `STREAM_MUSIC` 同步） |
| 左侧上下滑亮度 | ✓ 窗口级 `screenBrightness` |
| 退出重进续播 | ✓ 61.6s 记录，重进从 01:08 继续 |
| 横竖屏切换 | ✓ 不重新 loadfile |
| 音轨面板 / 切换 | ✓ 英语 / 日语 eac3 |
| 字幕面板 | ✓ 真实轨道 |
| 播完停在最后一帧 | ✓ 按钮回到「播放」，再点从头播 |
| HDR10 → SDR tone mapping | ✓ 无 colorspace 扩展时自动降级，颜色不偏 |
| Media3 内核 | ✓ `--es engine Media3` 出画、暂停、seek、旋转 |
| DV P5 软解 | ✓ 出画（4K HEVC 10bit，8 线程软解，CPU 约 670%，轻微音画不同步） |

**还没接**：后台播放（把引擎搬进前台服务）、SMB / NFS 的桥接握手（现在仍需
验证页 `prepareBridge` 手动建桥）。选集已是真实数据：播放页的横滑列表来自
`MediaHub.children`，点一集走 `onPlayEpisode` 切集。

**播完自动下一集**：设置里的开关存进 `PlaybackPrefs`（默认关）。播放页把内核
的 `ended` 当触发点，按当前集在选集里的位置取下一集、走同一个 `onPlayEpisode`
换片；最后一集 / 电影停在最后一帧。真机（NE2210）用 70 集的剧集验证：看到
上一集结尾后自动起下一集，`DvPlayback` 日志有「播完自动下一集：<itemId>」。

**HDR10+ 切 Media3**：开关同样持久化（默认开）。关掉时 `EngineRouter` 不再解
SEI，`RoutingPolicy` 直接给 mpv；DV / 原盘 / 网络流的既有优先级不变。
`RoutingPolicyTest` 覆盖了「关掉后探测到 HDR10+ 也留在 mpv」。

#### 7.9.3 详情页与大屏适配（2026-11-28）

手机端界面（媒体库 / 源首页 / 分类 / 搜索 / 详情 / 观看 / 设置 / 添加源）
已接通真实源数据。布局按**窗口宽度**分档（`DvWindow`，`apps/android/design/…/DvWindow.kt`），
不看物理屏幕：分屏、折叠屏展开、桌面窗口拖动都跟着变。

| 窗口宽度 | 档位 | 差异 |
| --- | --- | --- |
| < 600dp | compact | 单列：海报在上、信息在下；海报网格 3 列（设计已定，大屏手机也不加列） |
| 600–839dp | medium | 详情改「左海报 200dp + 右信息」双栏；网格 4 列；列表页内容收进 760dp 居中 |
| ≥ 840dp | expanded | 详情海报 250dp；网格 5 列 |
| ≥ 1200dp | wide | 网格 6 列 |

底部 tab 在宽屏只限宽居中（`DvSpace.TabBarMaxWidth = 500dp`），不加侧栏。

**详情页背景**（手机 `PosterFieldBackdrop`、平板 `HeroBackdrop` +
整页 wash）。两个档位不一样，因为「文字压不压在图上」决定了对比度从哪里来：

| | 手机（compact） | 平板（medium 以上） |
| --- | --- | --- |
| 背景 | 一张**预合成位图**画在滚动内容里：清晰顶随内容上移 + 融合带连续 变柔 + 糊场延续到内容底部 | 上清下糊大图（`HeroBackdrop`）铺满第一屏，下部 继续模糊成同源氛围色 wash |
| 清晰顶 | **海报**优先：竖海报高度足够覆盖融合带；fanart 是横图（高度可能 不足视口一半），会把融合带整条跳过、图底硬切进 wash | fanart 优先（铺满第一屏） |
| 文字 | 恒白字：背景上垫保色相低 alpha scrim；无图条目不画背景，露深纯色底 | 恒白字压模糊图上 |

- 氛围色取样（`rememberAmbientColor`）只给平板 wash 用；手机侧 wash 主色在
  `PosterFieldBackdrop` 内取样（单管道，取图一次两用），不在外面重复取样。
- 手机 hero 文案从屏高 40%（`InfoTopFraction`）起排；无图（没剧照 / 海报）
  条目没有底图，正文直接从顶上排（30dp）。
- 源里没有带图的条目时，首页 hero 高度降到 96dp（只放返回键和源名），
  不留一整屏空白。
- **首屏骨架（2026-12-03）**：进源首页后，继续观看 / 我的媒体 / 每库第一行
  要按库逐个请求，慢的时候会空好几秒。数据回来前按真实卡片尺寸铺一层呼吸
  骨架（hero 392dp、16:9 大卡 200dp、库卡 232×126、2:3 海报 104dp），数据
  回来时直接替换、位置不跳；本地源没有带图条目时 hero 从骨架高度收到 96dp，
  用 220ms 过渡，不会像页面塌了一下。每个源只铺一次，从详情返回时用缓存不再闪。
- **空态判定**：本地源常常没有带图条目，`heroes` 为空但列表里有东西；「这个
  源里还没有内容」只在继续观看和所有库行都为空时出现（以前没图就误报）。
- 详情页恒暗底：有图时整层被预合成背景盖住；无图时露这层深纯色底
  （不跟浅色主题回浅底——文字恒白）。
- 详情页调色板跟随 App 的深浅设置（`DvTheme`，不再自己读
  `isSystemInDarkTheme()`，否则「固定浅色 / 深色」下会和其它页不一致，强调色
  也会掉回默认蓝）。播放键是白底深字全圆角播放胶囊（不借 accent 色相，
  两行：播放 / 集号）；技术 chip 排已去掉（4k / DTS 等技术信息底部媒体信息
  已有），分辨率 badge 是描线小片、不填充、白字。
- **genre 行**（meta 行下、简介上）：点分隔的风格名，`genreLabel` 映射中文、
  没收录的原样显示；per-item genres 由 core 各源提取，源没给数据时整行隐藏、
  不留空行 / 占位。

**其它**

- 选集 30 集一段（总数 > 30 才出现「1-30 / 31-60 …」快捷段），进详情自动滚到
  续播集，并用强调色描边高亮。选集卡 12dp 圆角、`E01` 角标走拉丁字体、按下 0.96
  回弹；当前集标题用 `accentInk`（浅色下纯强调色对比度不够）。
- 分节间距统一 32dp；「媒体信息」标题上留 24dp。

#### 7.9.4 外观设置：深浅三档 + 主题色（2026-11-29）

设置 → 外观拆成两块，偏好存 `SharedPreferences`（`dv_appearance`）：

| 键 | 值 | 默认 |
| --- | --- | --- |
| `appearance.mode` | `system` / `dark` / `light` | `system` |
| `appearance.accent` | 预设 id（`amber` / `orange` / `red` / `purple` / `blue` / `cyan` / `green`）或 `custom:RRGGBB` | 不写（取 `blue`） |

- 只存主色，四档由 `design/DvAccent.kt` 派生（`accent` / `accentInk` /
  `accentSoft` / `onAccent`），规则与桌面端一致，见 UI-DESIGN §5。
  `:design:testDebugUnitTest` 里的 `DvAccentTest` 断言 7 预设 × 深浅全过 4.5:1。
- `PhoneApp` 读一次外观并包 `DvTheme(darkTheme, accent)`，改设置整页立刻重绘；
  播放页在另一个 Activity，用 `AppearancePrefs.accentOf(context)` 只读取一次。
- 自定义色是 RGB 三滑块（`design/DvSlider.kt`，3dp 轨道 + 12dp 圆点，不用
  Material 的 Slider）：拖动时每帧改状态、整页实时换色，松手才落盘。
- 中性层（背景 / 卡片 / 文字）不随主题色变；播放页固定深色，强调色跟设置走。
- 动效与加载态：hero 轮播 Crossfade 650ms + Ken Burns（1.0 → 1.045 / 6.5s，
  只给 hero 图，换图归位）；首屏列表错峰淡入（每项 26ms、最多 8 项，
  `rememberSaveable` 保证不重播）；按压 0.96–0.97 弹簧回弹；骨架屏
  `DvSkeleton` 用呼吸明暗而不是横扫高光（低端机上整排渐变位移会掉帧）。
  首页 hero 渐隐几何起点 0.46、smoothstep 到底；效果层（光晕 / 阴影）全撤，
  可读靠每主题固定墨色（见 UI-DESIGN）。
- 首页 hero 大图在位图里逐行渐模糊（上清下糊，`progressiveFadeCover`，
  带 LRU 缓存避免滚回重算）；渐隐终点收进 wash(0.5) 合成色、与首页 wash 层
  顶同值直连——零缝不变量。没有第二块颜色也没有硬边；hero 不另加运行时
  模糊层。
- hero 不再做模糊：底边压暗就能收干净，多一层模糊反而多出一条「模糊带」。
- 字体回到系统 `sans-serif`：之前只给数字与英文打包的 Space Grotesk 与中文
  混排时落差太明显，已连字体文件与 OFL 许可一起删掉；数字保留 `tnum`。海报卡改
  12dp 圆角 + 发丝边 + 按压 0.97 回弹；首页 hero 文字墨色每主题固定（浅色
  近黑系 / 深色白系），轮播指示是圆点、坐图下 wash 上。

> 平板横屏（1280×720dp）用 `wm size` 模拟不了：单边上限 1440 px，只能等真机
> 或桌面窗口。用完必须 `wm size reset; wm density reset`。

#### 7.9.5 媒体库维护页：网格 / 列表双版式（2026-11-29）

媒体 tab 的第一页从「一列源卡片」改成可切换的两种版式，默认**网格**：

| 版式 | 手机（< 600dp） | 平板 |
| --- | --- | --- |
| 网格（默认） | 2 列，卡片高 134dp，图标 27dp | medium 3 列 / expanded 4 列 / wide 5 列 |
| 列表 | 单列，图标 36dp，指标靠右 | 同左，内容收进页面边距 |

- **工具条与标题同一行**：左边「媒体库」（源数量那行在标题下面），右边胶囊
  （4 个图标：添加源 / 重新连接 / **切换网格↔列表** / ⋯排序）。竖着排会在右上角
  空出一大块、标题被挤到工具条下面，看着像两组不相干的东西。重新连接会重连
  该页所有源（失败的会显示成连接中再落到失败），排序有「最近打开 / 名称」两项。
- **卡片 = 品牌图标 + 源名 + 类型·地址 + 状态点 + 指标 + ⋯**。指标是
  「库名 + 条目数」（取该源最大的两个库，多的显示 `+N`），不显示延迟——核心
  `SurfaceConnection.latencyMs` / `ms` 从来没回填，写 0 是假数据。库拿不到计数
  时显示 `—`，不隐藏整个库。
- **真实品牌图标**：直接复用桌面端那套 `assets/sources/<kind>.png`（128×128，
  `scripts/make-source-icons.py` 生成），拷进 `design/src/main/res/drawable-xxhdpi/`
  的 `source_*.png`。`SourceIcon` 按种类取图，别名与桌面 `SourceIcon.name` 一致
  （`feiniu → fnos`、`cifs → smb`，不认识的回退本地）。彩色图不做 tint、不套
  底色，状态点做在图标右下角。
- **卡片材质**：深色 `#0B0F16 → #0A0D14` 竖向渐变 + 左上角一团源色（径向
  26%，浅色 12%）+ 顶部中间亮两头淡的 1dp 高光；源色取图标主色（飞牛
  `#2E6BFF`、Emby `#52B54B`、Jellyfin `#9A63D2`、本地 `#46586E`、SMB
  `#2A6CB8`、NFS `#C05020`、WebDAV `#3681F7`）。无阴影、无模糊。
- **添加 / 编辑是底部抽屉**（`AddSourceSheet`），不是弹窗：spring 从底部滑入、
  蒙层同步淡入，拖把手下拉或点蒙层收起，收起动画走完才真正提交 / 关闭；键盘
  弹起时抽屉让出 IME 高度，表单在抽屉内滚动，底部按钮常驻。这样不占独立
  window，系统栏不用再单独隐藏一次。
- **⋯ 菜单 = 重新连接 / 编辑 / 删除**。删除要二次确认（确认框仍是弹窗，弹窗
  自己会隐藏系统栏，否则一出来状态栏就冒回去）；删除后
  `PhoneRepository.removeSource` 会把旧 `MediaHub` 标记为脏，下次 `connect()`
  丢掉句柄重建——`MediaHub` 没有「移除源」的 API，继续用旧句柄浏览被删的库会从
  `libraries()` 里复活。
- **编辑**复用同一个抽屉：名称 / 种类 / 地址 / 用户名预填，保留 `id`、
  `dataDir`、`proxy`；密码留空表示**不改**（不是清空），保存后只重连这一条。
- **HTTP 代理**（只在网络源显示，和桌面端同一个语义）：填了就这条源的所有请求
  都走它——接口与海报在核心 `http_client(&config.proxy)` / 图片请求的
  `URL.openConnection(proxy)`，播放给 mpv 设 `http-proxy`（`PlaybackSession`
  在 `load()` 之前设，`PlaybackHolder.open` 把 proxy 纳入会话复用判断，改了代理
  会重建内核）。只写 `127.0.0.1:7890` 也认，自动补 `http://`；留空直连。填错不
  拦着——核心和 App 都退回直连并在日志里说一句，免得一个笔误让源彻底不可用。
- **状态**：连接中的点做呼吸闪烁；失败卡片显示「连接失败 · 点一下重试」和一句
  人话（`friendlyError` 把 `reset by peer` / 超时 / 401 收成可读的提示），点卡片
  直接重连。
- **偏好**存 `dv_library`（与源配置、外观分开）：`view`（`grid` / `list`）、
  `sort`（`recent` / `name`）、`last_opened.<sourceId>`（epoch ms）。「最近打开」
  在打开源首页时写入，重启后排序和版式都保持。
- 设置页那个旧源列表也换成品牌图标 + 中文类型名，删除同样走这套二次确认。

**真机验证**（HBY 5502 / 720×1280 / density 260，NAS 经 Mac 转发）

| 项 | 结果 |
| --- | --- |
| 深 / 浅 × 网格 / 列表 | ✓ 图标是真实品牌图、卡片源色跟图标一致、指标显示库名与条目数 |
| 失败态 | ✓ 停掉转发后「重新连接」：头部变「1 个需要处理」，卡片红点 + 人话错误；点卡片恢复 |
| 编辑 | ✓ 预填名称 / 地址 / 用户名，密码留空保存后仍能连上、条目数不变 |
| 删除 | ✓ 二次确认 → 卡片消失、配置落盘、重建 hub 后不再复活 |
| 空态 | ✓ 0 个源时显示「还没有媒体源」+ 添加按钮 |
| 重启 | ✓ 网格 / 列表与「最近打开」排序保持 |
| 抽屉高度 | ✓ 网络源 5 栏（含代理）一屏放得下、按钮贴底；本地目录 2 栏自动收短，不留空白；键盘弹起时抽屉整体上抬，代理栏与「保存」都在键盘之上 |
| HTTP 代理 | ✓ 手机上直连 NAS 会被 reset，把源代理指向 Mac 上的调试 HTTP 代理后：登录、条目列表、详情、海报、`media/range` 拉流全部出现在代理日志里，mpv 正常出画；清空代理保存后立刻变成「连接被网络拦截」，证明三条路都真的走代理 |

#### 7.9.7 播放缓冲设置与播放层对比度（2026-11-30）

- **播放缓冲**：设置 → 播放新增「播放缓冲」，256 MB / 512 MB / 1 GB / 2 GB /
  4 GB，默认 512 MB，存 `dv_playback`（`PlaybackPrefs`）。mpv 侧在 `load` 之前写
  `cache=yes`、`demuxer-max-bytes=<N>MiB`、`demuxer-max-back-bytes=<N/2>MiB`
  （回看缓存给一半，拖回去不用重下）；Media3 侧用 `DefaultLoadControl` 的
  `setTargetBufferBytes`，这个 API 收 Int 字节，平台上限约 2 GB。Media3 下发前
  还会按 `Runtime.getRuntime().maxMemory() / 4` 封顶（见
  `CacheBudget.media3TargetBufferBytes`，2026-12-26 补：256MB 堆上 512MB 预算会
  在 P7 播放约 35s 后 OOM，见 §10.9.4）。设置改动在下一次新建会话生效（播放中
  进不了设置页）。
- **缓冲位置 / 速度**：`PlaybackState` 新增 `bufferedMs`、`cacheSpeedBps`，
  mpv 读 `demuxer-cache-time`、`demuxer-cache-duration`、`cache-speed`；Media3 用
  `bufferedPosition`（没有字节速度，不显示）。真机 fnOS 4K 65 Mbps 实测
  `cache-speed` 10.7 MB/s，缓存领先约 50 秒；46 秒短剧几秒内整段缓存完，
  进度条整条亮起「已缓冲」。
- **控制层对比度**：亮画面上原来的「全透明」控制层白字不可读，现在上下各叠一层
  渐变（顶 0.70、底 0.86）。视频是 SurfaceView，Compose 拿不到背后的像素，
  `Modifier.blur` 只能糊自己的内容，做不到背景模糊，所以用渐变；视觉上等效，
  也不额外耗 GPU。
- **进度条**：已播 = 强调色、已缓冲 = `#DADBE1`、未缓冲 = `#4A4B50`，三段一眼
  分得开；之前的两段白色半透在亮画面上几乎一样，还跟着底下的画面变色。
- **无海报的源首页**：本地目录这类 hero 为空的源，顶部窄栏改用页面底色 +
  深色返回键 / 源名（源首页原来恒用白字压在图上，浅色主题下几乎看不见）。
  真机 OnePlus NE2210 验证：本地源首页返回键和源名清晰，4K / 短剧两种网络源的
  速度行、三层进度条、上下渐变都正常。

#### 7.9.6 播放失败提示与本地源多目录（2026-11-30）

**播放失败不再黑屏。** 以前 mpv 打开失败只在 logcat 留一行（
`播放结束: reason=4 error=unrecognized file format`），`PlaybackSession` 里的
`is PlayerEvent.Error -> Unit` 又把它吞掉，界面停在黑屏、连「为什么」都没有。

| 层 | 做法 |
| --- | --- |
| native（`mpv_gl.cpp`） | 事件线程把**错误级日志**和 `end-file` 的 `error` 存进 `last_error`；`MpvNative.takeLastError` 取走即清空；`MpvNative.fileIssued` 说明 loadfile 是否真的交给了 mpv（GL 就绪前 native 会暂存） |
| mpv（`MpvPlayer`） | 起播看门狗：loadfile 已发出、却连续 3 次（约 600ms）看到 `idle-active=yes`，或 15 秒内没有时长 / 位置 / 轨道，就报一次 `PlayerEvent.Error`。成功起播（拿到时长 / 位置 / 轨道）后不再触发；`load()` 重置状态，重试不会带着旧错误 |
| Media3 | 本来就有 `onPlayerError` → `PlayerEvent.Error(errorCodeName)`，这次把它翻成人话 |
| `PlaybackSession` | 新增 `error: StateFlow<String?>`；错误翻成中文（`ERROR_CODE_*` 按 IO / HTTP / 解析 / 解码 / DRM 分类；mpv 的 `Failed to recognize file format.` → 「无法识别文件格式，文件可能损坏或不是视频」）。新增 `retry()`：清错误、按上次位置重新 load，并复位音轨 / 字幕偏好 |
| `PlayerScreen` | 新增 `playbackError` / `onRetry`；盖一层 90% 黑（`PlayerPlaybackErrorOverlay`）：「播放失败」+ 原因 + 重试 / 返回。蒙层吃掉点击，手势不会漏到下面；PiP 里不显示 |
| `PlaybackActivity` | 收集 `session.error` 传给播放页，重试直接调 `session.retry()`，不退出播放页 |

看门狗只认「打开失败 / 起播超时」，不判断播到一半卡住：那种情况
`idle-active` 不为 yes、时长也早已拿到，交给用户自己切内核 / 重试。

**本地源多目录。** 核心 `SourceConfig.paths` 早就支持（`sources/mod.rs`：
非空就用它当 roots，条目合并），Android 侧只是缺 UI 和字段：

- `core.Models.SourceConfig` 补 `paths: List<String> = emptyList()`（序列化默认
  空，老配置不用迁移）。
- 添加 / 编辑抽屉：本地类型在「目录」下面可以「＋ 添加目录」，第二个起一行一个、
  右侧「删除」（第一个目录是主目录，不能删）。保存时去空白、去重：
  **单目录只写 `base`、`paths` 留空；多目录 `base = paths[0]`、`paths` 存全部**
  —— 和桌面 `SourcesPage` 的 `cleanedFolderPaths` 同义。
- 卡片副标题：多目录显示「本地文件夹 · N 个文件夹」。不拼第一个路径——手机一行
  放不下，截断成「2 个文件…」反而像文件数；具体路径在编辑抽屉里逐行可见。

**真机验证**（HBY 5502 / 720×1280 / density 260）

| 项 | 结果 |
| --- | --- |
| 坏文件（`bad-play.mp4` 写 11 字节文本） | ✓ 约 1 秒后出「播放失败 · 无法识别文件格式，文件可能损坏或不是视频」，不再是黑屏 |
| 重试 | ✓ 点「重试」重新 `loadfile`，仍坏就再报一次（logcat 两条 `播放失败`），界面不卡死 |
| 返回 | ✓ 回详情页 / 媒体库，播放页正常关闭 |
| 正常片（`test720.mkv`） | ✓ 起播 10 秒无错误提示，进度 00:00:05，看门狗不误报 |
| 多目录 | ✓ 编辑本地源加第二个目录后 `dv_sources.xml` 里 `base` 是首目录、`paths` 两项；源首页 3 → 4 条（第二个目录的 `extra.mkv` 合并进来）；卡片副标题「2 个文件夹」 |
| 编辑回填 / 删目录 | ✓ 再打开抽屉两个目录都在；删掉第二个保存后 `paths=[]`、条目数回到 3 |

#### 7.9.7 跳过片头片尾（2026-12-02）

**规则**（和桌面端同一套，另加开关与片尾模式）：

| 项 | 做法 |
| --- | --- |
| 标记 | 齿轮菜单里的「片头片尾」：把当前位置设为**片头结束** / **片尾开始**（按钮在每行「清除」左边），各自可清除；面板里显示当前生效的区间（`00:00 - 00:30`、`01:33 - 02:24`） |
| 开关 | 面板顶部总开关，按剧存；关掉后标记保留但不生效（不跳片头、不提示片尾） |
| 片尾模式 | 「跳过按钮 / 自动跳过」：默认按钮（进片尾区间浮胶囊，和桌面端一致）；选自动则进区间直接切下一集（没有下一集就 seek 到 `duration-400`）。多季剧**只在本季选集内切下一集**，季末 / 当前集不在选集里时同样退化为跳到末尾 |
| 按剧记 | 键是**剧名**，同一部剧所有集通用；电影 / 单集视频没有剧名，退回条目 id。剧名优先取当前集播放记录的 `seriesTitle`（记录里的 `parentId` 只到季，季标题会把同一部剧按季拆键）；当前集没记录时用同季任一记录补，最后才用选集标题。存 `filesDir/skip-markers.json`（kotlinx.serialization），先写临时文件再 rename，文件坏了当没标过。**限制**：从季 id 进来、这一季又没有任何播放记录（或详情 / 记录请求失败）时，只能退回季名，之后记录出现会留下孤儿标记；正常「继续观看 → 季页」一定有记录，不受影响 |
| 片头 | 只在**本次起播点**落在片头里时跳一次；续播点已经在片头后面不动，用户自己拖回片头也不会再弹。标记 ≤1 秒、或离结尾不到 1 秒视为误触。开关关掉时不跳 |
| 片尾 | 进入区间按上面的模式浮胶囊或自动切；胶囊会避开菜单 / 面板，不在它们上面浮 |

**界面**：面板改成**接近不透明的深色卡片**（参考主流播放器，`#F21C1C20`，
约 95%，留一点画面透光）：标题 + 开关、分段选择、两条标记行（标题 + 已读区间 +
设为 / 清除）、底部「清除本剧全部标记」。横屏时浮在右侧（宽 ≤34% 屏宽、
高 ≤90%），竖屏是底部卡片；内容一屏放得下，超长才滚动。

**实现**：片头跳转在会话创建前就把起播点算成 `launchStartMs`
（`marker.introTarget(startMs, durationMs)`），不依赖 UI 在 mpv loading 阶段
seek——那时 seek 会被丢掉（实测位置不动、`duration` 却已经报出来）。播放页只
拿 `startNotice` 弹一次「已跳过片头」提示；片尾胶囊由 `marker.inOutro` 判定，
自动模式在 `PlaybackActivity` 里按位置触发一次 `skipOutro()`。

**验证**（HBY 5502 720×1280，同一部剧；面板等视觉项另在 NE2210 上过）：

| 项 | 结果 |
| --- | --- |
| 标记面板（竖屏 / 横屏） | ✓ 接近不透明（95% 透光）卡片；开关、分段、区间与「设为 / 清除」都在屏内，按钮在清除左侧 |
| 片头自动跳 | ✓ 片头结束标 30 秒，第 73 集（2:24）起播后位置 00:34 |
| 跨集记忆 | ✓ 同剧另一集同样从 30 秒起播，验证键确实是剧名而不是条目 id |
| 从季 id 起播 | ✓ 继续观看 / 季页把季 id 当 `series`：记录里的剧名优先，真机写入的键是剧名「最后一个房间尾号6」而不是季名；键推导另有单测 |
| 片尾胶囊 | ✓ 拖到 1:45 浮「跳过片尾」；菜单 / 面板打开时自动收起 |
| 点胶囊切集 | ✓ 切到下一集并继续播；新集同样按片头标记跳过一次 |
| 自动跳过 | ✓ 选「自动跳过」（`autoOutro`）后拖进片尾区间，自动切下一集并跳到新集片头 30 秒 |
| 总开关 | ✓ 关掉后开关变灰、落盘 `enabled: false`，拖进片尾不跳也不浮胶囊 |
| 单集兜底 | ✓ 没有下一集时 seek 到结尾前 400ms（停在 PAUSED），交给正常播完 |

**单测**：`SkipMarkerTest` 16 条（片头命中 / 续播点已在片头后 / ≤1 秒与贴结尾
误触 / 片尾区间 / 开关关闭不生效 / 开关与模式落盘 / 键推导：季 id 优先记录剧名、
剧 id 无记录、电影退回条目 id / 记录选取：当前集优先、季 id 用同季记录、
无季上下文不误用空 parentId / 空标记 / 存储读写与空标记删除）。

#### 7.9.8 图片加载与滚动性能（2026-12-03）

源首页在 HBY 5502（Android 9）上滑几屏后会明显发卡，真机 `dumpsys meminfo`
看到 Native Heap 涨到 **575 MB**、滚动时连续 `GC freed ... LOS objects`。
原因是三处叠在一起：

1. `PhoneRepository` 的图片 `LruCache(32 * 1024 * 1024)` 没重写 `sizeOf`，
   Android 默认每张图记 1 个单位——等于**永不淘汰**，滑过的海报全留在内存里；
2. 海报按服务器原图解码（横版图单张 4–12 MB），小卡片也解大图；
3. hero 的 `progressiveFadeCover` 每次重新组合都重算一遍（80–250 ms），
   `LazyColumn` 把滚出屏幕的 hero 释放后，滚回来正好又算一次。

修法：

| 位置 | 做法 |
| --- | --- |
| `PhoneRepository.images` | 重写 `sizeOf = byteCount`，32 MB 按真实字节淘汰 |
| `PhoneRepository.bitmap(path, targetWidth)` | 按显示宽度算 `inSampleSize`（2 的幂）再解码；缓存键带目标宽度，hero 的大图和卡片的小图互不挤占 |
| `RemoteImage` | `BoxWithConstraints` 拿到实际宽度传给仓库；占位渐变只在没有图时画，图到了不再多一层整块渐变 |
| `HeroBackdrop` | 处理后的 hero 位图进 12 MB 的 `LruCache`（键含尺寸 / 渐隐起点 / 页面底色），滚回顶部直接复用 |
| `pressScale` / `appearStagger` | `graphicsLayer` 只在按压 / 淡入动画期间挂，静止时摘掉，列表里不再每张卡常驻一层 |

**验证**（HBY 5502，肥牛源）：

- Native Heap：575 MB → **约 40–50 MB**（滚动全程稳定，不再有连续 GC 日志）；
- 海报 / hero 清晰度肉眼无变化（海报按 2 的幂降到 ≥ 显示宽度）；
- 上下滑 6 个来回，长帧从 500 ms 级降到 250 ms / 300 ms 级，主要落在 hero
  可见时；hero 以下的列表段 99th 约 60 ms。该机设置页同样的注入滑动也有
  30–50% 的 >16ms 帧，帧率统计受注入滑动影响较大，内存和长帧更有参考价值。

**单测**：采样因子（`imageSampleSize`）和缓存键（`imageCacheKey`）抽成不依赖
Android 的纯函数，`ImageDecodeTest` 3 条覆盖「取能覆盖显示宽度的最小 2 的幂」
「宽度无效不采样」「不同目标宽度分键」。真正的 `BitmapFactory` 解码与内存曲线
仍靠真机验证。

#### 7.9.9 媒体库首页下拉刷新（2026-12-03）

进入某个源之后的首页（`SourceHomeScreen`）支持下拉刷新：在列表顶部往下拉过
阈值松手，顶部浮出一枚小圆环转圈，等首屏数据回齐再收起。

- 触发用 `refreshTick`：`onRefresh` 同步置 `refreshing` 并 +1（晚一帧的话指示器会先
  弹回再浮出），实际拉取放在 `LaunchedEffect(tick)` 里，组合阶段不直接起协程。
  刷新中和首屏还没加载完时不重复触发。
- 重新做的和首次进页面一致：各库第一页、继续观看、每库条目数（`refreshCounts`），
  再按详情补一轮 hero 横版图。刷新时把原来那张 hero 挪到当前 index 上，index 不变
  就不换 Crossfade 的 slot，新图没到之前继续垫着旧图，不会先闪一下黑；补详情排序后
  hero 仍可能换一张，但不会黑屏。
- 失败保留旧内容：`loadSourceHome(preserveOnFailure = true)`，某个库这次没拉到时
  沿用上一次的列表；整轮一个库都没拿到（断网 / 源离线）时连 hero、候选、继续观看
  和条目数都不动——核心在断网时 `records()` 会返回空表而不是抛错，照常刷新会把
  「继续观看」整段清掉。也不会用没补过详情的旧行重建一份降级 hero，或把
  `heroUpgraded` 标成已升级。条目数请求失败同样保留旧值。
- hero 补全带世代号：首屏的 `upgradeHeroes` 可能还在补详情，这时下拉刷新会 +1
  让旧一轮立即作废（不再写 `heroes` / `heroUpgraded`），避免旧候选晚回来把刚
  刷新的 hero 覆盖回去。
- 指示器是自己画的玻璃圆片（`RefreshIndicator` / `SpinningArc`）：40dp、半透明白
  加发丝描边，和 hero 上的标签同一套材质；下拉时弧线随拉动比例变长，刷新时匀速转。
  不用不透明页面色（压亮剧照像一块黑饼），也不用 Material 默认指示器（浅色主题下
  会冒出 `surfaceContainerHigh` 的灰紫圆片）。
- 手势用 `PullToRefreshBox`（material3 1.5）：只在列表顶部接管下拉，hero 的
  横向拖拽切图不受影响。

**验证**（OnePlus NE2210）：真机下拉 → 圆环出现、刷新中旋转、数据回齐后收起；
刷新全程 hero 不黑屏；飞行模式下下拉（8 个库全部失败）→ 列表、hero、继续观看、
条目数全部保持原样，指示器几秒内收起，App 不崩。

#### 7.9.10 添加 / 编辑媒体源：多线路输入重做（2026-12-03）

原来的主线路是「协议 / 主机 / 端口」三栏，备用线路却是一条完整 URL 的单行
输入框，两种格式不一致；而且三栏并排在小屏上会把地址栏挤得只剩几十 dp，
长一点的主机名看不全。重做后：

- **协议、地址、端口竖排**：协议两个胶囊一行，服务器地址占满整行，端口单独
  一行（140dp）。主地址和备用线路共用同一个 `AddressFields`，输入习惯一致。
- **备用线路收进摘要卡**：默认只占一行，显示「备用线路 N 条」和
  `host:port · host:port` 预览；点开才展开逐条编辑。编辑已有源时默认收起，
  不把表单撑长；点「＋ 添加」会自动展开。
- **逐条编辑**：每条线路一张小卡，头部是「备用线路 N」+ 上移 / 下移 / 删除。
  新增的一行自动展开、请求焦点，键盘弹起时自动滚到可见位置。
- **错误就地显示**：每条线路独立校验，端口超范围只标红端口栏，地址问题标红
  地址栏；错误文字放在地址栏上方，键盘弹起时也看得见。收起状态下如果有
  非法线路，摘要卡标红并显示「有 N 条地址需要修改」。
- **粘贴多行**：展开后点「粘贴多行」读剪贴板，按行拆成多条线路；空白行会被
  清掉，不合法（`SourceAddress.parse` 失败）的行忽略。
- **保存语义不变**：第一条线路写 `base`，其余写 `lines`；空行、与主线路重复
  的、互相重复的都去掉。新建时端口留空补该类型的默认端口（Emby 8096、
  FnOS 8005），编辑时不补，避免把 80 / 443 反代改成别的端口。

**验证**（OnePlus NE2210）：真机新建一个 Emby 源（主地址
`192.168.1.10:8096` + 备用 `10.0.0.5:8005`）→ 保存后 `dv_sources.xml` 里
`base` 与 `lines` 正确；编辑时摘要卡显示「1 条 / 10.0.0.5」、展开后回填无误；
再加一条并上移 → 保存后 `lines` 顺序为 `["http://10.0.0.6",
"http://10.0.0.5:8005"]`，源卡片菜单里的「切换线路」也按新顺序列出。
空剪贴板点「粘贴多行」不崩、不改列表。

#### 7.9.11 续播位置与进度上报（2026-12-03）

详情页显示「播放 第 22 集 00:20」，点进去却从 0 开始：起播位置只读本地
`PlaybackMemory`，完全没看服务端 `play.positionSeconds`；播放中也不上报，
服务端 `ts` 永远停在第一次写入的值。桌面版 `PlayerSession` 有完整链路
（续播只读服务端、每 10 秒 `report`、关窗 `stop(flush:)`），手机端这次对齐：

- **续播取较晚值**：本地 `PlaybackMemory.position(url)` 与服务端
  `positionSeconds * 1000` 取 `maxOf`。本地按完整 URL 存、换线路 / 换设备就
  对不上，服务端补这一块；服务端上报慢半拍时本地也不会回退。门槛 5 秒，
  和桌面 `resumeThreshold` 一致。
- **片尾从头播**：`model.durationMs`（`play.durationSeconds` →
  `detail.runtimeSeconds` 兜底）不为 0 且位置落在片尾 5 秒内 → 0 起播，
  和 `PlaybackMemory` 的 `END_MARGIN_MS` 一致；时长为 0 时不判断，等内核
  报出时长后在 `PlaybackSession` 的 `pendingSeek` 里再兜一次。
- **每 10 秒上报**：`PlaybackSession.reportProgress` 按
  `REPORT_EVERY_MS = 10_000` 节流，位置没变不重复报；`close()` 补一次
  `reportStopped`，用独立 scope，不随 `reportScope.cancel()` 丢掉。
- **起播不覆盖续播点**：位置为 0 或 `pendingSeekMs > 0` 时不上报；消费
  `pendingSeek` 的那次事件把节流时钟从 0 起算，避免把 1–999ms 的 seek 前
  位置写成 0（对齐桌面「从 load 起算 10 秒」）。
- **退出读写竞态**：`reportStopped` 的 Job 暴露给 `PlaybackHolder`，关播放
  时 `join()` 落地后再发 `PlaybackEvents` 事件；详情页把 revision 当
  `LaunchedEffect` 的 key 整页重取（对应桌面 `dvPlayerPlaybackClosed` →
  `DetailCache.drop` + `load()`）。`PlaybackHolder.close()` 用 `closed`
  标记幂等：返回键路径会 close 两次，第二次不能再提前发通知。
- **退出快照兜底**：mpv 在 seek / EOF 瞬间 `duration` 会短暂为 0，
  `snapshot()` 退到 `_state`（已含 `lastDurationMs`）；只有时长和位置同时
  为 0 才回退位置，用户拖回开头（位置 0）照实保存。`save()` 在 `close()`
  之后不再写，避免 `ON_STOP` 用关闭前的内核缓存把 0 盖回旧位置。

**验证**（OnePlus NE2210，飞牛源，mpv 内核）：删本地记录、只有服务端 89 秒
时起播 `续播位置 local=0 server=89000 -> 89000`；中途退出
`上报进度 pos=90 → 100`、`上报停止 pos=101`，本地写 101700，再进从 101 秒
续上；片尾记录命中 `nearEnd` 从头播；详情页 `播放` → 播到 06:09 退出 →
变 `播放 06:09`，再进从 06:17 起（含缓冲）；片尾退出
`上报停止 pos=6186 dur=6186`。单测 `:player` 35 条、`:ui-phone` 84 条 0 失败。

#### 7.9.12 选集面板加长 + 每集观看记录（2026-12-11）

需求：「播放器里选集列表做长点太小了，选集都不方便。选集列表里的集
没有播放记录显示，把媒体页面的记录同步一下」。

- **面板加高**：竖屏底部抽屉高度上限 46% → **2/3 屏高**（横屏右侧竖面板
  76% 不动）。音轨 / 字幕列表本来就短，面板跟着内容收，不受影响。
- **横排卡片条改竖排列表**：选集面板从横排 `EpisodeStrip` 改成竖排
  `EpisodeRecordList`（一行一集：96×54 剧照 + 集号 + 分集名 / 时长）。
  ≤ 10 集用 Column + verticalScroll（面板跟内容收，短剧不撑出一大截空
  玻璃）；集数多才用 LazyColumn（剧照位图按需组合，一百多集不会一次全
  解出来）。打开时滚到当前集（上面留一行，和原横排卡片条同一约定）；
  当前集白框高亮 + 「播放中」角标，沿用原卡片条约定。视频下方的竖屏选集条
  （`PlayerPortraitDetails`）保持横排卡片不动，只改面板。手机面板本来就没有
  季切换（`loadEpisodes` 只取一季），本次不新增导航。
- **每集观看记录**：与「观看」页继续观看同源——核心 `records()`（跨源合并、
  按最近播放倒序；itemId 带源前缀，和 `children()` 的条目 id 一一对应）。
  记录挂在**实际播放的条目**上（剧集就是那一集的 id，`reportProgress` 报的
  就是它），按 itemId 精确匹配；`parentId` / `seriesId` 是「从记录找回容器」
  用的（详情页续播、桌面端 `Playlists`），不属于单集，不映射。映射是纯函数
  `withEpisodeRecords`（`EpisodeRecords.kt`）。显示形态跟媒体页一致：剧照底部
  3dp 细进度条（黑 40% 底、强调色填充），≤ 1% 不画（没开始）、≥ 98% 不画
  （已看完，满格条误导；98% 与观看页「已看完」同阈值），已看完的在集号行
  右侧标「已看完」。
- **取数时机**：起播**不拉**——`records()` 是服务器请求（Emby
  `/Items/Resume`、飞牛 `/play/list`），拉它会拖慢起播。起播就绪后在后台
  先拉一份（`RealPlayback`），选集面板每次打开再刷一次（`PlayerScreen`
  新增 `onEpisodePanelOpened` 回调，「打开即最新」）。失败 / 核心没就绪当
  没有记录，不挡播放；换集时 `remember(playingItemId)` 归零随新 load 重拉。
  Emby 的 records 只回最近 30 条（`/Items/Resume` 的 Limit），和继续观看页
  同一口径——更早的集没有记录、不显示进度。
- **实时**：当前集的进度条跟内核实时位置（records 每 10 秒才上报一次，面板
  要显示「现在看到哪」）；其它集用快照，本次会话里不会变。没有引入新的观察
  机制或持久化。
- **TV 端**：一并做了。`TvEpisode.progress` + 抽屉卡细进度条 / 「已看完」
  角标（阈值同手机）；记录随 `load()` 一起拉（TV 原有「选集和起播同一次
  load 里拿」的约定），换集重跑 load 即重拉。TV 抽屉尺寸不动（148dp 卡
  本来就够大）。
- **边界**：不 commit、不推送；`PlaybackActivity` 只做加法（新记录拉取 +
  透传参数），不碰标题拼装 / DV / 会话初始化路径，
  `load()` / `loadEpisodes()` / `PlayerUiModelFactory` 未动；core 未动。

**验证**（无满足条件的真机回归，按任务约定以代码级 + 单测为准）：

- JVM 单测 `:ui-phone` `EpisodeRecordsTest` 9 条（itemId 精确匹配 / 秒→毫秒 /
  父级记录不挂单集 / 同 id 取最近 / 空记录原样返回 / 预览数据无 id /
  已看完 98% 阈值 / 1% 起画阈值 / 时长未知 / 负数位置），0 失败。
- gradle 全量 `./gradlew testDebugUnitTest`：365 条，0 失败 0 错误，
  2 跳过（`SmbLiveTest` / `NfsLiveTest`，要真实 SMB/NFS 服务器，预存在）。
- `:app-phone` / `:app-tv` / `:ui-tv` / `:ui-phone` 编译通过（只有预存在警告）。

**真机验证方案**（有设备 / 构建产物后执行）：

1. `source scripts/android/env.sh && scripts/android/build-native.sh &&
   scripts/android/build-mpv.sh --stage`（本工作区未构建 native / mpv 产物），
   `./gradlew :app-phone:compileDebugKotlin`，装到手机
   （QS4832022001677，API 28 ≥ minSdk 26）。
2. 从「观看」页选一部**看过一半**的剧进播放页 → 底栏「选集」开面板：
   - 面板高度约 2/3 屏、竖排列表、打开即停在当前集（上一行可见）；
   - 看过的集：剧照底部细进度条；没看的集：无条；
   - 点一集换片 → 再开面板：新一集的条在涨（当前集跟实时位置），
     上一集的条停在退出位置（`reportStopped` 后 records 已更新）。
3. 看完一集（拖到片尾再退）→ 重进 → 面板该集显示「已看完」、无进度条。
4. 截图放 `/var/folders/yv/rzq878d168l8ysh97hdg0jn80000gn/T/opencode/`：
   竖屏面板 / 横屏右侧面板 / 已看完集 / 无记录（电影）各一张。
5. TV 盒子（192.168.0.217，Android 4.4.2 < minSdk 23，**装不上**）：
   TV 改动只能等满足 minSdk 的 TV 设备或模拟器（`-Pdvplayer.debugAbi=x86_64`）。

#### 7.9.13 详情页选中集：单击选中、双击播放，媒体信息跟随选中集（2026-12-11）

需求：「剧集详情页，点击改成选中，双击才播放（现在是点击就播放）」。
一并解决详情页媒体信息与播放器不一致（调查报告
`INVESTIGATION-android-detail-player-media-info.md`：详情页媒体信息只取一次、
目标固定「续播集 ?: 第 1 集」，点选其它集播放后详情页停在旧集信息上）。

- **单击 = 选中、双击 = 播放**：集卡点击不再直接起播——第一击立即选中
  （强调色描边高亮 + 媒体信息切到该集），300ms 内再点同一集才起播
  （`isEpisodeDoubleTap`，纯函数有单测）。选中不等双击超时，没有迟滞感；
  点了别的集会重置点击记录，跨两集连点不会误判成双击；双击起播后清记录，
  第三击不会再触发一次播放。
- **选中集**：`selectedEpisodeId` 状态。初始 = 续播集（有则）否则本季第 1 集
  （与原媒体信息目标同口径，但可切换）；切季后旧选中集不在集列表里自然失效。
  媒体信息区块按选中集重取 `mediaInfo`：独立的
  `LaunchedEffect(itemId, selectedEpisodeId)`，换 key 取消旧协程 + 回包后再确认
  一次选中没变，快速连选多集时旧回包不会盖掉新选中。成本：核心 hub 对
  mediaInfo 有 30 分钟缓存，来回切已看过的集不打服务器；重选同一集状态不变、
  不触发重取（天然去重），没有另加防抖。
- **播放按钮跟随选中集**：`playTarget` 首选选中集；按钮文案「播放 第 N 集
  01:53」的集号与位置取选中集（没记录就从头发、不显示时间）；选集分段
  高亮也跟随选中集（没解析出来再退续播集）。
- **时长口径**：标题 meta 行与兜底卡「时长」改用选中集的 `runtimeSeconds`
  （children 里就有），缺了再退系列级 `d.runtimeSeconds`——短剧的 TMDB 系列
  片长 45 分钟、每集实际 24 分钟，显示系列级值会和播放器对不上。
- **播放后刷新跟随「刚播的那集」**：`PlaybackEvents` 新增 `lastPlayedItemId`，
  `notifyPlaybackClosed(itemId)` 先落条目 id 再 +1 revision；`PlaybackHolder`
  记下当前会话的 `source.itemId`、退出时带上。详情页播放结束刷新后选中集
  优先取「刚播的那集」——续播集挑选会跳过 ≥99.5% 的集、回落到更旧的集，
  媒体信息若跟着它挑会再次和播放器不一致（调查报告场景 A 的残留）。
- **音轨 / 字幕偏好跟随选中集**：轨道选择弹窗与选中态都基于选中集的轨道表；
  选中变化重取 mediaInfo 后按那一集的轨道表重新对齐选择态——存过的下标越界
  （各集轨道布局不同）时，字幕退回「没选过」按默认规则重挑、音轨退回
  「不指定」交给播放器，都不写回 TrackPrefs（用户不是对这一集做的选择，
  其它集还要生效）。起播时播放器把下标套在实际播放（= 选中）那一集的
  轨道表上，口径一致。
- **边界**：只做 Android 手机端；TV 详情页没有媒体信息区块，不涉及。播放器
  取数始终是当前播放条目（`PlaybackActivity.load`），口径正确，未动；core 未动。
  报告 §4.4（兜底卡口径标注）/ §4.5（字段格式对齐）本轮未做：标注文案需三端
  对齐且兜底路径还覆盖「老版本服务器」、无法精确标注；字段格式对齐属体验
  打磨，详情页没有内核、与播放器本就不宜完全一致。

**验证**：

- 单测：`:ui-phone` `DetailSelectionTest` 13 条（选中集解析 9 + 双击判定 4）、
  `:data` `PlaybackEventsTest` 2 条（条目 id 透传 / 拿不到时清空）；gradle 全量
  `./gradlew testDebugUnitTest`：418 条，0 失败 0 错误，2 跳过
  （`SmbLiveTest` / `NfsLiveTest`，要真实服务器，预存在）。
- 真机验证（手机 5502，debug 包 `adb install -r` 覆盖安装，验证前备份
  `/data/data`、验证后恢复）：
  - 单击某集：高亮描边移到该集、「第 N 集」小字变强调色，**不起播**；
    媒体信息按该集重取（码率 940 → 746 kbps），播放按钮文案实时跟
    「播放 第 N 集」。验证中还抓出一处响应性 bug：按钮集号原先只在加载
    effect 里赋值，单击换集不重算——已改为按 `selectedEpisodeId` + 播放
    记录表实时派生。
  - 双击同一集：`PlaybackActivity` 起播（SurfaceView 24fps 正常出帧）。
  - 播放中退出回详情页：选中集跟随「刚播的那集」，按钮
    「播放 第 2 集 00:21」（新进度记录的位置），选集行自动定位到该集，
    meta 时长用该集 `runtimeSeconds`。
  - 局限：手边源的剧集都是单音轨 / 单字幕，轨道偏好跟随选中集的逻辑
    真机覆盖不到（越界退回的规则见上文，代码已核对）；「继续观看」里
    单集入口点进详情是空标题、无选集——源不给单集的 parentId / 标题，
    基线代码同路径，预存在，与本次改动无关。

#### 7.9.14 媒体首页加载链路审计与展示数据缓存（2026-12-14）

需求：「网络差打开媒体首页要等好久才出数据，加缓存让重开快显」。先审计加载
链路，再补缺的缓存，顺手做审计里成本低收益大的优化。

**加载链路（冷启动，真机实测 3 源：本地 + 飞牛 + Emby，外网地址）**：

| 阶段 | 并行性 | 联网 | 实测 |
| --- | --- | --- | --- |
| 源配置 `SourceStore.load()`（SharedPreferences + Keystore 凭据） | 单发 | 否 | 76ms |
| 卡片展示数据：统计磁盘缓存、线路别名（`inspectLines` 纯本地）、最后播放快照 | 并行读 | 否 | 毫秒级 |
| 建连 `hub.addManyStream`（每源一线程登录，谁连完谁先挂 / 先显示） | 核心内并行 | 是 | 2978ms |
| `hub.libraries()`（核心 `collect` 逐源**串行**查） | 串行 | 是 | 6658ms |
| 每库统计 `items(pageSize=1)`（本轮由串行改并行；核心 lists Gate 限 2 路） | 并行（限 2） | 是 | 5941ms |
| 连接落定后按源刷统计（10 分钟新鲜缓存，新鲜不联网） | 按源并行 | 是 | 后台 |
| 「最后播放」`records()`（核心合并时逐源串行） | 串行 | 是 | 后台 |

结论：卡片自己要的东西全在本地 / 磁盘（配置、统计缓存、别名、快照），首屏
不再等网络；还等网络的是连接轮尾段（libraries + 每库统计）与两个后台刷新。
`connect` 的分段计时打在 logcat `DvSource` tag，作为「打开要等多久」的审计
口径。`libraries()` 的串行在核心 `collect` 里，改它要三端一起重编验证，本轮
未动，记为后续项。

**缓存（cache-first、network-update；实时态不缓存）**：

- 统计：核心 `stats.rs` 按源一个 json（`cache/dv-source-stats/`）；打开先读
  缓存立即显示，连接落定后后台刷新；刷新失败保留旧值、改类型失效、文件损坏
  改名 `.corrupt` 留档（既有能力，本轮复核确认在位）。
- 最后播放：新增 `LastPlayedStore`（`files/dv_last_played.json`，sourceId →
  epoch 毫秒）。首次组合读快照立即显示；连接落定后刷 `records()` 合并回写——
  这轮没回来的源保留旧值（网络抖动不刷没卡片），已删除的源按存活配置剪掉，
  文件损坏当作没有。
- 线路别名 / 版式 / 排序 / 上次打开：本来就是本地（配置 `lineNames`、
  `LibraryPrefs`），不需要缓存。
- **连接状态 / 可达性 / 延迟不缓存**：状态点、头部计数、延迟都来自本轮建连
  结果（实时态实时请求）。

**本轮优化（语义不变）**：

- `DvRepository.connect()` 改走 `addManyStream`：卡片逐条点亮、逐条显示延迟，
  不再等最慢的源超时才一起更新（核心侧本就「谁连完谁先挂」，以前 Kotlin 等
  整轮返回值才写 `connections`）。
- `loadCounts` 由逐库串行改并行（核心列表类限 2 路并发，再多服务器更慢）。
- `connect` 加分段计时日志（`DvSource` tag）。

**真机验证（手机 720×1280，3 个外网源）**：

- 冷启动有缓存：10s（连接轮未结束）统计、最后播放、线路延迟全在；无缓存同
  时点统计行 / 最后播放行缺失，~20–30s 才齐。
- 热启（进程未杀）：2s 全量。
- 快照合并口径：服务器实值覆盖旧值、无记录的源保留旧值、新出现的源（本地
  进度）补上；清缓存后一轮成功刷新即重建。
- 单测：`:data` 新增 `LastPlayedStoreTest` 5 例；`:ui-phone` / `:app-phone`
  全绿；`:ui-tv` 编译通过（共用 `:data`）。

#### 7.9.15 播放页画面比例与方向：大屏分支、Media3 直出壳层定尺寸、显示比例来源（2026-12-29）

客户反馈三件事：pad 上默认画面比例不对；切换画面比例选项没反应；手机有时
比例不对、不自动横屏、竖屏拉伸。逐项根因与修法：

**① 大屏（pad）方向分支**

- 根因：播放页按手机假设用视频比例强制 `PORTRAIT` / `SENSOR_LANDSCAPE`
  （`PlaybackActivity`）。大屏设备兼容策略会对固定方向请求的应用 letterbox
  （官方适配指引：锁方向的应用在大屏会被 letterbox；Android 16 起对
  sw>=600dp 更会直接忽略方向限制）。pad 上只要视频期望方向与显示自然方向
  不一致，窗口就变成屏幕中间一条横带（letterbox）或窄竖 freeform 窗。
  `MainActivity` 在 sw>=600 已放开方向锁，播放页没有对应分支。
- 归类溯源更正：`dumpsys activity activities` 里的 `compat={320dpi
  always-compat}` 是 ActivityRecord dump 的固定样板——同一台 padpt 模拟器上
  系统 Launcher 的任务也带同样的串，公开 dump 记录里它自早期 Android 版本起
  就出现在每个 Activity 上，不是「仅手机兼容归类」的信号。manifest 的
  `supports-screens` 全档 + `resizeableActivity=true` + PiP 声明本就齐全，
  且没有应用侧 manifest 声明能让方向锁定的 Activity 豁免大屏 letterbox
  （per-app override 在 OEM / 系统侧）——修法只能是行为上的：大屏不请求
  固定方向。
- 修法：新增 `OrientationPolicy.requestedOrientationFor`（纯函数）统一决策——
  大屏（sw>=600dp）一律 `UNSPECIFIED`，方向交用户 / 系统，同时释放可能残留
  的手机模式方向锁（折叠屏展开屏幅跳档时按新屏幅重判，effect 键控
  `smallestScreenWidthDp`）；显式 mode（截图 / 验收）与手动旋转优先、不动；
  手机保留按显示比例自动选择。侧边旋转钮保留（显式用户动作）。

**② Media3 比例：壳层补 SurfaceView 定尺寸层（对齐 TV）**

- 根因：手机壳层给 ExoPlayer 的是裸 Surface（`setVideoSurface`），解码帧
  直出铺满 SurfaceView，`setVideoScalingMode` 不参与缩放（padpt 实证：五档
  选项渲染完全相同，连 Fit 都不留边）；`Media3Player.setAspect` 只把 Fill
  映射成 `SCALE_TO_FIT_WITH_CROPPING`、其余落 `SCALE_TO_FIT`，在裸 Surface
  下都不生效。TV 端早已用「壳层改 SurfaceView 尺寸」绕开（`embedAspectRatio`），
  手机壳层没有这一层（视频槽恒整屏）。
- 修法：`PlayerAspect.directOutputSizing`（纯函数）把五档映射成直出壳层
  定尺寸目标——Fit / Fill 跟随片源显示比例（Fill 另 `cover=true` 放大裁切
  铺满），16:9 / 4:3 强制画幅，Stretch 整屏；比例未知先整屏、报出后自动收紧。
  播放页视频槽改 `BoxWithConstraints`：`currentEngine == MEDIA3` 时按目标
  比例给 SurfaceView 定尺寸并居中（Fill 用 `requiredSize` 盖满窗口、溢出由
  窗口裁掉），字幕层保持整屏（PGS 位图坐标按 View 宽高计算，同 TV 口径）。
  mpv GL 路径不变（VO 自己按比例居中，SurfaceView 恒整屏）。
- 顺带修正 `Media3Player.attach` / `attachView` / `onVideoSize` /
  `media3VideoAspect` 的注释与 §10.9.2 的错误表述（原写「默认缩放按 Surface
  尺寸等比居中（和 mpv VO 一样）」，与裸 Surface 实测不符）。

**③ 方向判定：显示比例来源（含 PAR / 旋转）+ 兜底**

- 根因：会话报给 UI 的是原始解码帧宽高（mpv `width` / `height`、Media3
  `onVideoSizeChanged` 原始值），不含 PAR / 旋转：手机拍的竖屏短剧
  （1920×1080 帧 + 90° 旋转元数据）被算成 16:9 误判为横屏内容强制横放；
  anamorphic（SAR≠1）片源同样误判。内核其实算好了显示比例
  （`PlaybackState.videoAspect`：mpv `video-params/aspect`、Media3
  `media3VideoAspect`），TV 在读、手机会话不读。
- 修法：新增 `VideoAspectGate`（纯函数）管来源——显示比例优先、无条件覆盖；
  原始宽高只在内核还没给出显示参数（起播早期 / 音频流）时兜底，显示参数
  一可用即覆盖，不停在首值。比例未知（起播慢 / 卡缓冲 / 播放失败 / 音频流）
  不发方向请求——宁可停传感器跟随重力也不按错误假设强制；内核报出比例后
  effect 按新值重跑，不会永久失效。手机会话不再走 `onVideoSize` 原始宽高
  路径（回调保留，TV 拿它做出帧信号），避免旋转源先被原始值误判、再等
  轮询纠正的窗口。
- 0.95 阈值评估（结论：保留）：显示比例含 PAR / 旋转后，anamorphic 与旋转
  片源在来源处就算对，阈值只剩「近方形」边界的作用——显示比例在
  [0.95, 1.0) 的片源（含 1:1 方屏）按横屏内容处理。方屏片源少见，1:1 内容
  横屏窗只是左右留边，与竖屏观感差异小；把阈值改成 1.0 会让 1:1 停竖屏，
  没有明确收益，且侧边旋转钮随时可纠正（manualRotation 锁存）。
- 分屏评估（结论：无需改码）：分屏 / 多窗口下平台忽略 `requestedOrientation`
  （窗口方向由分屏决定），请求是无害空转；且保留发送意味着退出分屏回全屏
  时最后一次请求生效、方向自动对齐视频——若分屏期间跳过请求，回全屏会停在
  分屏前的方向。

**④ 单测**

- `OrientationPolicyTest`（`:app-phone`）：方向决策表——reportedAspect 采样
  （null / 非法 / 0.5 / 0.5625 / 0.94 / 0.95 / 1.0 / 4:3 / 16:9 / 2.39）×
  手机自动 / 大屏 / 显式 mode / 手动旋转 → requestedOrientation；
  `VideoAspectGate` 来源门控（显示覆盖、原始兜底、保持等待、竖屏短剧链路：
  原始兜底 1.778 → 显示比例 0.5625 覆盖 → PORTRAIT）。旋转元数据样片造不出
  （本机 ffmpeg 限制），竖屏短剧误判分支以该链路单测覆盖。
- `PlayerAspectTest`（`:ui-phone`）：五档 → 内核三参数
  （keepAspect / panscan / aspectOverride）与五档 → 直出壳层定尺寸映射；
  两条路径的五档签名两两互异（钉住「改比例没反应」回归）。
- `Media3VideoAspectTest`（`:player-media3`）补例：1920×1080 + 90° / 270°
  → 0.5625（竖屏短剧换算）。

**验证口径**：本轮以 padpt 模拟器（2560×1600 @320dpi，API 35）+ 单测验证；
手机真机回归（含 pad 结论、Media3 旋转源实播）待设备窗口再补。

### 7.10 工程化（单测 / CI / 凭据 / 控制器）

**单测**（纯 JVM，不依赖设备与 native）：

| 模块 | 覆盖 |
| --- | --- |
| `:player` | 路由顺序（非本地 → 原盘 → DV → HDR10+）、帧率匹配（整数倍 / 25p / 23.976）、DV 配置记录解析、续播与回退、切内核、缓存预算与淘汰 |
| `:core` | HTTP Range 解析（后缀 / 越界 / 416）、凭据作用域与脱敏、Plex 登录、弹幕设置、字幕样式、NFS 目录 |
| `:player-media3` | `.sup` 分段切分（90kHz→us、截断段、垃圾字节） |
| `:data` | 数据层：源地址 / 名称 / 类型与源移动、轨道标签、播放偏好与事件、播完计数、续播、播放标题、图像解码、首页推荐、亲子批次、搜索偏好、发现 API、更新检查与 APK 安装、Plex 兜底；17 款封面风格的渲染回归（Robolectric） |
| `:design` | 主题色对比度（7 预设 × 深浅全过 4.5:1） |
| `:ui-phone` | 弹幕解析 / 匹配 / 导入、DLNA 投屏、播放手势与亮度、剧集区间与跳过标记、首页库与线路别名、详情动作行 / 季 / 选集、源进度与已看标记、氛围取色、时长文案 |
| `:ui-tv` | TV 纯逻辑：拼音输入、备份线路、源表单校验与目录列举、键盘层、键路由、氛围取色、详情 / 观看 / 播放页文案与集映射 |
| `:app-tv` | 播放页黑屏看门狗与起播 stall 软解兜底、遥控器键路由、帧率标签与选集映射 |
| `:app-phone` | 播放进度记录 |

```bash
./gradlew :player:testDebugUnitTest :core:testDebugUnitTest \
          :player-media3:testDebugUnitTest :data:testDebugUnitTest \
          :design:testDebugUnitTest :ui-phone:testDebugUnitTest \
          :ui-tv:testDebugUnitTest :app-tv:testDebugUnitTest \
          :app-phone:testDebugUnitTest
```

为了让这些逻辑脱离平台跑，拆了四处：
- `FrameRateMatcher.pickMode(List<ModeInfo>, fps)`：不再直接吃 `Display.Mode`。
- `RoutingPolicy`：判定顺序与 `EngineRouter` 的平台探测分开。
- `parseByteRange(header, size)`：桥接的 Range 解析独立成 `ByteRange`。
- `SupSections.split`：`.sup` 只做字节切分，不构造 `Cue`。

`:data` 的渲染回归（`LibraryCollageRenderTest`，17 款封面风格 × 素材量
smoke + 取色通道断言）原为 androidTest，需要设备、进不了 CI；现用 Robolectric
在 JVM 上真跑 `android.graphics`（native runtime），随 `testDebugUnitTest`
进 CI。固定模拟 SDK 35（模拟 36+ 需要 Java 21，本项目是 JDK 17）。

**CI**（`.github/workflows/android.yml`）：

| job | 内容 |
| --- | --- |
| `unit-test` | JDK 17 + SDK 36，跑上面九个模块的单测 |
| `apk` | 装 NDK r28 + Rust + `cargo-ndk`、还原/编译 libmpv（arm64 + armeabi-v7a 两架构）、编双架构核心、编 `:app-phone` + `:app-tv`、`check-apk.sh` 校验 APK（打标签时跳过） |
| `release` | 只在 `android-phone-v*` / `android-tv-v*` 上跑：签名后出对应端的发版 APK，附到同名 Release |

libmpv 缓存同时盖两个架构的 prefix：`build/android-mpv/arm64/prefix` 和
`build/android-mpv/armeabi-v7a/prefix`（一个 cache 条目盖两架构），key 是
`build-mpv.sh` + `env.sh` 的哈希——改脚本才重编，日常 PR 直接命中。
`build-mpv.sh` 的 NDK prebuilt 目录与 CPU 数已改为按宿主探测
（darwin / linux、`sysctl` / `nproc`），否则 Linux runner 找不到 clang。

**发版（侧载 APK）**：三条版本线互不看齐——桌面端 `v0.1.x`（最新 tag
`v0.1.9`，`Info.plist` / `csproj`）、手机端 `android-phone-v0.1.x`（现
0.1.7）、TV 端 `android-tv-v0.1.0`。TV 界面还没做完，可以一直停在自己的
0.1.x。

| 环节 | 做法 |
| --- | --- |
| 版本号 | `apps/android/gradle.properties` 的 `dvplayer.phone.*` / `dvplayer.tv.*`，`versionCode = 大*10000+小*100+补丁`（0.1.0 → 100）；改版本用 `scripts/android/bump-version.sh phone 0.1.1`（TV 换成 `tv`） |
| 标签 | `android-phone-v0.1.1` / `android-tv-v0.1.0` 各发各的；标签上只跑 `release`，不出 debug 包 |
| 覆盖 | 标签里的版本用 `-Pdvplayer.<app>.versionName` / `.versionCode` 覆盖进对应模块的 APK，打完用 `aapt2 dump badging` 核对 |
| 签名 | 两端共用一套密钥；Secrets：`DVPLAYER_ANDROID_KEYSTORE_BASE64` / `_STORE_PASSWORD` / `_KEY_ALIAS` / `_KEY_PASSWORD`，用 `scripts/android/make-keystore.sh` 生成。缺密钥时 job 直接失败——debug 签名每次不同，用户没法覆盖安装 |
| 产物 | 按 ABI 拆成 `DVPlayer-Phone-<版本>-<abi>.apk` / `DVPlayer-TV-<版本>-<abi>.apk`（CI 的 `splits.abi`：手机 / TV 都出 arm64 + armeabi-v7a；真拆不出 ABI 时标 `universal`），各自附到同名 Release（手机端正式版、TV 在界面做完前 prerelease，都不抢 latest），正文在 `.github/release-notes-android-{phone,tv}.md` |

本机出签名包：设好那四个 `DVPLAYER_ANDROID_*` 变量后
`./gradlew :app-phone:assembleRelease`（TV 换成 `:app-tv`）；不设就退回 debug
签名，方便看界面。

**凭据**（`CredentialStore` / `CredentialScope`）：

- SMB / WebDAV 密码用 Android Keystore 的 AES-256-GCM 加密后进
  SharedPreferences，密钥不出 Keystore；解密失败直接删记录、让用户重输。
- 作用域是 `scheme://host:port`，同一台 NAS 换共享不用重输。
- 显式传密码时顺手加密保存，下次不传也能连；日志只打用户名，不打密码。

**播放控制**（`PlaybackController`）：

- 路由（含 4s 超时回退）、续播（显式优先；开头 3s、片尾 5s 内不续播）、
  Media3 → mpv 只回退一次、切内核，全部从验证页搬进 `:player`。
- 壳层只剩建 Surface、建 Activity、调 `load`；验证页改成调用它，
  单测覆盖了上述分支。

**16KB 页实测**（模拟器 `system-images;android-35;google_apis_ps16k;x86_64`，
`getconf PAGE_SIZE` = 16384）：`-Pdvplayer.debugAbi=x86_64` 打包 → 起
`PlayerTestActivity` → 加载 `libmpv.so` → DV 探测、章节、软解、出帧全正常，
没有 `invalid ELF alignment`；单独 `dlopen(..., RTLD_NOW)` + `dlsym("mpv_create")`
也通过。APK 由 `check-apk.sh` 校验：每个 `.so` 都 `Stored`、
`zipalign -c -P 16` 通过、ELF 每个 `PT_LOAD` ≥ `0x4000`。
`android-36.1` 是 pre-release，`system_server` 会反复重启，别用。

顺带修的一个真问题：SwiftShader 不认识 `EGL_KHR_gl_colorspace`，带
`EGL_GL_COLORSPACE_KHR` 一律 `EGL_BAD_ATTRIBUTE`。`rebuild_surface` 现在多了
第三档「不传属性创建」，这类实现（模拟器、部分老盒子）不再黑屏。

**凭据实测**（`tests/android/verify-credentials.sh`）：带密码列一次目录后，
SharedPreferences 里只有 `cred:smb://host:445 → iv:Base64(密文)`；第二次不传
密码能解出同一密码、仍列出 20 项，端到端验了「输入 → Base64 传输 → 解密 →
smbj 登录」整条链路。

早先设备侧出现过 `Authentication failed`，最后确认是测试输入的密码少一位
（同长度在 Mac 上也失败），不是 NTLM / Samba 签名问题。以后再遇到先跑门控的
`SmbLiveTest` 区分「密码错」与「smbj 兼容性」：

```bash
SMB_LIVE=1 SMB_USER=... SMB_PASS=... \
  ./gradlew :core:testDebugUnitTest --tests '*SmbLiveTest*'
```

`SmbVfs` 的认证失败日志打印 user / domain / 密码长度 / 异常类型，不打印密码。

### 7.11 应用内更新（检查 → 下载 → 系统安装器）

`ui-phone` 的 `UpdateChecker` / `ApkUpdater` 加上设置页「关于」里的
「检查更新」行（`UpdateRow` / `UpdateDialog`）。

**为什么不能查 `/releases/latest`**：Android 的 Release 用
`android-phone-v*` / `android-tv-v*` 标签，桌面端那条 `v*` 才是 latest（手机端
是正式版 `prerelease: false`，TV 在界面做完前 `prerelease: true`；两端都
`make_latest: false`，不抢桌面端的 latest）。所以列
`/releases?per_page=50`，自己筛 tag、跳过 draft、按数字段取最大版本；
版本号比较和挑版本是纯函数（`normalize` / `compareVersions` / `parseLatest`），
`UpdateCheckerTest` 用真实响应结构覆盖：0.1.10 > 0.1.9、预发布算数、无 `.apk`
资产退回上一版、坏 JSON 不崩。

**端与 ABI**：发版产物是 `DVPlayer-Phone-<版本>-<abi>.apk` /
`DVPlayer-TV-<版本>-<abi>.apk`，一个 Release 只出一端，但同一版按 ABI 拆成多个
资产，挑包规则是：

1. tag 过滤（手机只认 `android-phone-v*`）；
2. 资产名里的 `Phone` / `TV` 必须与端一致——就算哪天误附了另一端的包也装不上；
3. 按 `Build.SUPPORTED_ABIS` 的顺序挑对应的 ABI（`arm64` 与
   `arm64-v8a` 两种写法都认，`x86_64` 先于 `x86`）；
4. 没有匹配 ABI 时退到不带 ABI 后缀的通用包（拆包前的老 Release 才有）；
5. 两步都没有 → 这一版装不上，跳过它退到更旧但装得上的版本，不能当成「可更新」。

**流程**：

| 环节 | 做法 |
| --- | --- |
| 检查 | 手机 App 启动后在后台自动查一次（回到前台再补一次，命中缓存瞬时返回），进「关于」子页面也会补查一次；点行 / 「检查更新」走 `force`。成功结果（含「暂无更新」）在进程内缓存 10 分钟（键含版本、ABI、端），失败不缓存（断网、限流可立刻重试） |
| 提示 | 自动查到新版时，底部「设置」tab 图标右上角亮 7dp 红点（`DvTab.badge`），设置主页「关于」入口副标题改为「发现新版本 x」；结果回来时若 App 在前台，启动 / 回前台自动检查对同一版本只自动弹一次更新框（同一进程内不重复弹；在播放页或后台时只记状态，回来由红点承接）。手动 `force` 查到仍弹对话框。对话框是自绘的（不是 Material AlertDialog）：顶部图标 + 版本号，一行当前版本 / 安装包大小，中间是可滚动的说明（正文前 40 行，去掉重复的「更新内容」总标题，分组标题用强调色、列表项带圆点，缩进的软换行并回上一条，超出高度时底部渐隐），底部一颗实心「下载并安装」+「下载页 / 稍后」两个次要按钮。宽度上限 420dp（平板上不铺满）；窗口不够高时说明卡收缩，按钮始终在屏内 |
| 下载中 | 同一个对话框显示进度条、已下载 / 总大小与百分比，主按钮变灰写「下载中…」，返回键与「稍后」都不响应（别让人以为下载停了） |
| 下载 | `cacheDir/updates/` 下就用资产原名（`DVPlayer-Phone-0.1.2-arm64-v8a.apk`，同版多 ABI 不撞名），先写 `.part`，大小与 Release 记录的 `size` 一致才改名；同文件同大小直接复用 |
| 安装 | Android 8+ 先查 `canRequestPackageInstalls()`，没授权就 `ACTION_MANAGE_UNKNOWN_APP_SOURCES` 跳授权页并 Toast；`FileProvider`（authority `${applicationId}.updates`）只暴露 `updates/`，交系统安装器覆盖安装 |
| 兜底 | 对话框保留「下载页」，打不开安装器时手动去 GitHub 下 |

**真机验证**（HBY 5502，debug 0.1.0，48.0 MB）：

1. 进设置页自动查到 `android-phone-v0.1.1`（还没拆包，只有通用包），行显示
   「发现新版本 0.1.1」，没弹窗；点行弹对话框：当前版本、安装包 48.0 MB、
   更新内容、「下载页 / 稍后 / 下载并安装」；
2. 首次点下载跳「安装未知应用」授权页并提示，授权返回后对话框还在；
3. 再点下载：进度按 512 KB 回调（「正在下载 512 KB / 48.0 MB」、1%）；
4. 把完整 APK 放进 `cache/updates/` 再点下载，立刻复用并弹出系统安装器
   「是否为这一现有应用安装更新？」——FileProvider 与 intent 都通；
5. 拆包后的 `android-phone-v0.1.2`（资产 `DVPlayer-Phone-0.1.2-arm64-v8a.apk`）
   在本机（`ro.product.cpu.abilist` = `arm64-v8a,armeabi-v7a,armeabi`）
   上正确挑中 arm64 包，缓存里的文件名与资产原名一致（`.part` 也是这个名字）。
   多 ABI 并存、装不上退版本、TV 包不混入这几种情况由单测覆盖。
6. 窗口高度压到 443dp（`wm size 720x704`，相当于小屏横屏）时，说明卡收缩、
   主按钮与「下载页 / 稍后」仍在屏内；手机主界面 `MainActivity` 锁定竖屏，
   设置页本身不会出现横屏，平板宽度由 420dp 上限兜住。

最后一步点「安装」报「应用未安装」，原因是 debug 包与 Release 包签名不同
（`adb install` 同样返回 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`），不是代码
问题；真实用户从 Release 装的包同签名，这一跳要走签名一致的包才能端到端验。

**已知**：GitHub 直连在这边很慢（实测约 17 KB/s，48 MB 要几十分钟），应用内
下载适合小版本或网络好的环境；慢的时候「下载页」兜底可用。下载中对话框
不允许关闭（返回键与「稍后」都禁用），避免让人以为下载停了；进程被杀会留下
`.part`，下次同版本重新下（暂未做断点续传）。下载中页面销毁（配置重建 / 退出）
会取消协程，`.part` 留在缓存里、下次下载会截断重写（不在这里删除，避免老协程
醒来删掉重建后新一次下载正在写的文件）；这条只在代码里走过，没有在真机上专门
制造一次配置重建来验。

## 8. 设备与验证

| 设备 | 用途 | 必测 |
| --- | --- | --- |
| arm64 真机 / 模拟器 | 逻辑与 UI 回归 | JNI / JSON、导航、ViewModel |
| OnePlus NE2210（Android 16 / 骁龙 8 Gen 1） | 手机主验 | HDR10 / HDR10+、120Hz 帧率匹配、DV P5、AV1 软解 |
| HBY 5502（Android 9 / MT6765） | 低端降级 | SDR、软 / 硬解回退、无直通时 PCM 下混 |
| 低端 Android 9 盒子（Amlogic） | TV 冒烟 | 起播、焦点、4K 掉帧、直通 |
| DV 电视 / 支持 DV 的盒子 | DV / HDR / 直通 | P5 / P8、HDR10、HDR10+、TrueHD 直通 |

**OnePlus NE2210**（JSON：[devices/oneplus-ne2210.json](devices/oneplus-ne2210.json)）：
1440×3216，1080p/1440p × 60/90/120Hz；HDR `hdr10`/`hlg`/`hdr10_plus`，峰值 540nit，
**没有 DV**；AVC/HEVC/VP9 有 `qcom` 硬解，AV1 只有 `c2.android.av1-dav1d` 软解；
音频只有 `pcm_16`、无 HDMI 直通；页大小 4096（16KB 兼容见 §7.10 的模拟器
`dlopen` 实测）；有 PiP。

**HBY 5502**（JSON：[devices/hby-5502.json](devices/hby-5502.json)）：720×1280 单模式
57.5Hz；`supportedHdrTypes` 为空（连 HDR10 都不支持，用来验 SDR 降级）；无 AV1；
无 DV；音频只有 `pcm_16`/`pcm_float`、**没有任何直通**；GLES 3.2；有 PiP。它适合验
「按设备能力兜底」：没有 HDR / 直通 / AV1，路由应全落到 SDR + PCM + mpv / 软解。

**测试约定**（踩过的坑）：

- `am start` 不会亮屏。先 `input keyevent KEYCODE_WAKEUP`、
  `wm dismiss-keyguard`、`svc power stayon true`，否则 Surface 不可见、mpv 不出帧。
- `seek_to` / `shot_at` 是 long extra，`am` 必须用 `--el`；含空格的参数先换
  `%20`，凭据放前面、路径放最后（空格之后的 `--es` 会丢）。
- 续播会干扰测试：不传 `seek_to` 时会跳到上次位置。
- Android 16 上 `/sdcard/Android/data/<pkg>/files/` 的文件 mpv 用路径打不开
  （`loading failed`），放进内部 `filesDir` 正常；下载缓存因此落内部目录。
- Android 16 强制 edge-to-edge，状态栏会压画面，UI 按 inset 处理。
- 16KB 模拟器：`avdmanager create avd -k "system-images;android-35;google_apis_ps16k;x86_64"`
  建出来的 AVD 默认 `hw.ramSize=96M`、320×640，必须改成 4096 / 1080×1920，
  否则 boot 之后 `system_server` 一直重启。启动参数
  `-no-window -gpu swiftshader_indirect -no-audio -no-boot-anim
  -memory 3072 -cores 2`；swiftshader 偶尔 `bad color buffer handle` 崩掉。
- 装完 APK 先 `pm grant <pkg> android.permission.POST_NOTIFICATIONS`，
  否则通知权限对话框会盖住 Activity，Surface 拿不到前台。

```bash
./gradlew :app-phone:assembleDebug
scripts/android/build-mpv.sh --arch arm64 --stage   # 首次或换 mpv 版本
cargo ndk -t arm64-v8a -o core/src/main/jniLibs build -p dvplayer-media-jni --release
adb install -r apps/android/app-phone/build/outputs/apk/debug/app-phone-debug.apk
adb logcat -s DvPlayer:D DvMpv:D DvCaps:D
```

### 7.12 投屏（DLNA / UPnP，2026-12-02）

选了 **DLNA / UPnP**，不用 Google Cast：仓库里没有 Cast SDK、手机也不一定有
Play Services，而电视 / 盒子 / NAS 普遍支持 DLNA。整条链路自己实现，没有新增
三方依赖（`ui-phone/.../cast/`，7 个文件约 1.9k 行，另有 4 个测试文件）。

**链路**：

| 环节 | 做法 |
| --- | --- |
| 发现 | `DlnaDiscovery` 向 `239.255.255.250:1900` 发 M-SEARCH（`MediaRenderer:1` 与 `ssdp:all` 各一次，2 秒内重发），收 LOCATION 后取设备描述，找 `AVTransport` 服务；全程 3–5 秒。组播绑 **Wi-Fi 网卡**（`LanAddress`）并拿 `MulticastLock`——手机开 VPN 时默认路由会走 tun0，电视永远收不到，这是这类实现最常见的坑 |
| 控制 | `DlnaClient` 的 SOAP：`SetAVTransportURI`（带 DIDL-Lite 元数据，兼容不给元数据就不播的机型）、`Play` / `Pause` / `Stop` / `Seek`、`GetTransportInfo` / `GetPositionInfo`（投屏页每 2 秒轮询进度；连续三次失败或电视连续三轮 `STOPPED` 视为结束） |
| 送流 | `LanMediaServer`：在 Wi-Fi 上开随机端口的 HTTP 桥，路径带 12 字节随机 token。本地文件按 `Range` 读；网络源带着源配置的请求头（`Authorization` 等）向源站要，`Range` / `Content-Range` 透传，长度不明的响应转 chunked。桥对源站沿用源配置的「允许自签名」与 HTTP 代理，否则会「本地能播、投屏握手失败」。电视只需要一个普通 HTTP 地址，既不用拿到鉴权头，也访问不到 `127.0.0.1` |
| 界面 | 播放页顶栏新增投屏入口（`DvIcon.Cast`）；`CastSheet` 自绘底部卡片：搜索中 / 设备列表 / 连接中 / 失败重试；开始投屏后本地会话暂停，整页换成 `CastingScreen`——一张遥控卡：设备与在播内容在上、进度条（可拖动）+ 暂停/±10 秒 + 停止在下的竖排版，横屏 / 小窗自动换成横排紧凑卡；返回键等同「停止投屏」 |

**边界**：

- 同一 Wi-Fi；手机拿不到 site-local IPv4 时直接提示，不做跨网段 / 公网穿透。
- 只支持**本地文件**与 **HTTP(S)** 源；SMB / NFS / 原盘这类非 HTTP 源提示
  「这个源暂时不能投屏」（它们走 `VfsFile`，要接桥才能投，见 §7.8）。
- 投屏的是原始流，字幕轨随容器走；外挂字幕 / 音轨切换不单独投。
- 停止投屏会恢复本地播放，但不会把电视的进度同步回手机（进度以本地暂停点为准）。
- 控制器跟着播放页走：`PlaybackActivity` 声明了 `configChanges`，旋转不会重建，
  投屏不中断；退出播放页会发 `Stop` 并关桥，进程被杀则来不及发，电视按自己的超时停播。
- 投屏（含连接中）强制屏幕常亮：这时手机是媒体服务器，屏幕一睡 Wi-Fi 进省电，
  电视拉到一半会卡住。
- 电视那头见过 `PLAYING` 之后 `STOPPED` / `NO_MEDIA_PRESENT` 连续三轮，或连续三次
  轮询失败，视为投屏结束：收掉桥与 `Stop`，回到手机播放（投屏前本来就是暂停的则
  保持暂停），并弹一条提示。起播阶段报 `STOPPED` 是电视在缓冲，不计入；一直没
  播起来超过 30 秒才按失败处理。

**验证**（没有真电视，用仓库里的模拟渲染器）：

```bash
python3 scripts/android/dlna-mock.py          # 自动选局域网 IP，默认 8098
# 指定 IP / 端口 / 设备名
python3 scripts/android/dlna-mock.py --ip 192.168.0.15 --port 8098 --name "Mac 模拟电视"
```

它回 M-SEARCH、提供 device.xml 与 AVTransport，收到 `SetAVTransportURI` 后用
`Range` 拉 2KB 并打印 `[media]` 日志。NE2210（Android 16）+ 与 Mac 同 Wi-Fi
的实测：

| 项 | 结果 |
| --- | --- |
| SSDP 发现 | ✓ 列表出现「Mac 模拟电视 · DLNA 渲染器」，mock 日志有 `[ssdp] reply` 与 `GET /device.xml` |
| 起投（网络源，飞牛 https + 鉴权头） | ✓ mock 收到 `SetAVTransportURI` / `Play`，并从 `http://192.168.0.158:<port>/cast/<token>/…` 拉到 `HTTP 206`（`ftyp` 头正常），说明桥的鉴权转发与 Range 都通 |
| 投屏页 | ✓ 遥控卡：电视名 + `正在播放` 呼吸点、投屏内容、进度条；进度 01:36 / 05:00（`duration` 来自 mock 的 300 秒） |
| 暂停 / 继续 | ✓ 发 `Pause` / `Play`，状态胶囊切到灰色的 `已暂停`，主按钮变播放图标 |
| 拖动进度 / ±10 秒 | ✓ 拖到 47% 发 `Seek`（`<Target>00:03:19</Target>`），松手后进度与时间跟着电视走 |
| 横屏 | ✓ 高度不足时自动换横排紧凑卡，设备 / 进度 / 按键三行排满，全部按钮都在屏内 |
| 停止投屏 | ✓ 发 `Stop`、桥关闭（`DvCast: 投屏桥关闭`），回到本地播放并继续出画 |
| 本地文件 | 桥的 Range / HEAD / 416 / token 校验由 `LanMediaServerTest` 覆盖；真机上没有可用的本地视频源，未端到端 |

**单测**：`DlnaXmlTest`（设备描述、相对 controlURL、SOAP 转义、时间解析、
UPnP 错误、SSDP 头）、`DlnaClientTest`（SOAPAction、状态 / 进度、错误消息）、
`LanMediaServerTest`（本地文件 Range / HEAD / 416 / 错 token、网络源鉴权头与
`Range` 透传、补扩展名）。Android 单测的 classpath 没有 `com.sun.net.httpserver`，
本地 HTTP 服务用 `TinyHttpServer`（`ServerSocket` 手写，只够测试用）。

**待验**：真实电视 / 盒子的兼容性（各家对 DIDL 元数据、`Seek`、`Connection`
处理不一，索尼 / 三星 / 小米需要逐台过）、投屏中切集与自动下一集；桥对**自签名
源**与**代理源**的握手（代码已按源配置透传，但本机没有可用的自签 / 代理服务器
做端到端，公网 HTTPS 源走过而且只验了普通证书）；电视自己停播 / 断网后的回收
只由 `STOPPED` 三轮与轮询失败的逻辑覆盖，没有真实电视可复现。

### 7.13 Trakt（观看记录整合，2026-12-28）

连接自己的 Trakt 账号，详情页的续播进度会和 Trakt 上的进度合并：一台设备看到
一半，另一台接着看。裁决逻辑与 macOS / Windows 端同口径；数据只写到用户的
Trakt，不经过自己的服务器。

**数据层**（`data/.../trakt/`，6 个文件）：

| 文件 | 职责 |
| --- | --- |
| `TraktClient` | 设备码登录（发码 → 展示 8 位码与激活地址 → 轮询到授权）；token 刷新（refresh token 单次有效，必须串行；401 强刷后重试一次）；应用凭据（内置注入 + 设置页覆盖） |
| `TraktTokenStore` | token 落 Android Keystore（AES-256-GCM，同网盘凭据 `CredentialStore` 的安全口径） |
| `TraktAccess` | 单例入口；`initBuiltIn` 由两个 MainActivity 在启动时调用 |
| 匹配规则 | TMDB / IMDb id 优先 → 片名 + 年份；裁决「宁可没有也不挂错」；匹配结果落盘缓存 `trakt-matches.json` |
| `ResumeMerge` | 纯函数：电影 best = max(其它源进度, Trakt 进度)；≥99.5% 视为看完从头播；Trakt 超过本地 1% 以上才覆盖；片长未知不合并；Trakt 进度仅电影 |

API 面已备齐（scrobble start / pause / stop、评分、watchlist、collection），
播放上报的接线还没做（见下方遗留）。

**凭据注入**：`app-phone` / `app-tv` 的 `build.gradle.kts` 打包时读
`~/.config/dvplayer/trakt.env`（或 `DVPLAYER_TRAKT_CLIENT_ID` 等环境变量）写成
`BuildConfig.TRAKT_CLIENT_ID / TRAKT_CLIENT_SECRET`，运行时
`TraktAccess.initBuiltIn` 交给数据层（见 [SECRETS.md](SECRETS.md)）。没配就是
空值，设置页的 Trakt 区块出 Client ID / Secret 输入框。

**设置入口**（手机 / TV 形态同 macOS 的 Trakt 设置卡）：

- 手机：设置主页「内容与源」组的入口行（Trakt / 未连接摘要）→
  `TraktSettingsPage`（设备码轮询、已连接状态、断开、无凭据时的输入框、
  应用管理页链接）。
- TV：设置页「Trakt」组：账号行点按发起设备码登录（`TvTraktDeviceDialog`
  弹层：大字号码 + 激活地址 + 轮询状态，取消即停轮询）；凭据行走「发现」组
  同一套 `TvInputDialog` 键盘弹层惯例。

**续播合并接线**（详情页 → 播放页）：

- 详情页仅电影且已登录时拉 Trakt 进度，纯函数算合并起点；TV 的剧集守卫用
  `episodes.isNotEmpty()`（TV 详情对电影也会兜底出选中集 id，手机用
  `selectedEpisodeId != null`）。
- 合并意见经 onPlay 末参传出：手机 `(String, String?, Boolean, String?, Long?)`、
  TV `(String, Long?)`；null = 无意见，0 = 看完从头播，>0 = 起播候选秒。
- Activity 把非 null 的意见写进 `resume_ms` extra；播放页应用规则：
  `fromStart` 优先；0 → 0；>0 → `max(自然续播点, extra×1000)`，不回退到
  本地 / 服务端进度。
- 裁决不限 Trakt：跨源进度（`ItemSource.progress`）本身也参与 best。Android
  此前没有续播合并，这一并补上（没连 Trakt 也能生效）。

**单测**：`ResumeMergeTest` / `TraktMatchRulesTest` / `TraktParsingTest`（data）；
既有详情页 / 设置页 UI 测试按新签名适配。

**遗留**（本轮未做）：

- 播放中的 scrobble 接线：需要把 kind / tmdb / imdb / season / episode 经
  PlaySource / intent 传给播放状态机（`PlaybackSession` / `TvPlaybackSession`）；
- 详情页的 Trakt 按钮（评分 / 收藏 / 待看）；
- 剧集的跨源同集合并（本轮只做电影）；
- 设置页的自动同步开关（随 scrobble 一起做）。

## 9. 风险与未决

### 9.1 未完成项（2026-11-28 盘点）

> 本节是 2026-11-28 的盘点快照；TV 大屏（B1 / B2）、Media3 真机、PGS 等随后已完成，
> 见 §10 与 §10.9.x。下表过时项已就地更新，未逐项重写历史记录。

手机侧的 A0–A10 底层能力已闭环（§7），数据层 JNI 与手机界面也已接通
（§7.1.1、§7.9.3），剩下 TV 大屏、几处边角与需要外部条件的验证。下面按
「为什么还没完」分三类。

**缺外部条件**（代码就绪，等设备 / 素材）：

| 项 | 卡在哪 |
| --- | --- |
| 真机（OnePlus NE2210、HBY 5502） | HBY 5502 已完成播放页回归（§7.9.2）。仍缺：HDR 直出（该机 `HdrCapabilities` 为空）、120Hz 帧率匹配、AV1 软解性能、PiP / 前台服务长跑 |
| DV 电视 / 支持 DV 的盒子 | P5 / P8 在真实 HDR 屏上的观感（直出 vs tone mapping）、DV 分级与徽标；模拟器只有 SDR + SwiftShader |
| TV / 盒子 + AVR | A11 冒烟、tunneling、HDMI → AVR 直通、遥控器键位都没验 |
| 未加密的蓝光原盘（ISO / BDMV） | A8 只验了合成结构的路由；真实播放列表、章节、无缝分支、多角度未验（§7.7） |
| PGS / AV1 / VP9 样片 | PGS 已用《沙丘2》MKV 验证（5 条 `S_HDMV/PGS`）：Media3 的 `PgsParser` 正常出位图 cue（`onCues cue 1 位图 1 文本 0`）；mpv 能加载 `pgssub` 并建 OSD 纹理，但该片 10-bit HEVC 在 Mali-450 GL 下视频黑屏，整片改走 Media3（§10.9.3）。AV1 / VP9 仍缺样片，AV1 软解性能未测 |

**代码待实现**：

| 项 | 现状 |
| --- | --- |
| 手机 UI（`ui-phone`） | 库 / 源首页 / 分类 / 搜索 / 详情 / 观看 / 设置 / 添加源都已接通真实数据，按窗口宽度分档做平板适配（§7.9.3）；播放页接内核、选集可切集（§7.9.2）。还缺后台播放（引擎搬进前台服务） |
| TV 大屏 UI（B1 / B2） | 已落地（§10.1）：首页 / 详情 / 观看 / 发现 / 搜索 / 设置、播放页遥控器键位与标签行 / 面板 / 抽屉、内核切换与偏好 handoff（§3.3、§10.9.3） |
| TV 兼容矩阵（B3） | TV 默认 `AUTO` 路由与内核策略已定（§3.2）；tunneling / HDMI 直通策略仍待更多设备验证（§10.2、§10.3） |
| 原盘边读边播（B5，可选） | SMB / NFS 上的 BDMV 不能直接播：桥接只服务单文件，libbluray 要本地路径或可列目录的流（§7.8） |
| SMB 共享名枚举 | App 内没有，得用户知道共享名（桌面用 `tests/android/smb-enum.py` 代查） |
| `VfsEntry` 接核心虚拟源 | `dv_hub_replace` 未接（§7.8） |
| Android 16 本地网络访问 | 权限声明待 SDK 文档确认 |
| 播放器搬进前台服务 | 现在只有通知与 Surface 在前台服务；Activity 被回收时播放会停（§7.9 的边界） |
| NFS 非匿名导出 | uid / gid 只能构造时传，源配置里没暴露（§7.8） |
| 发布 | 侧载 APK 已接（手机 / TV 各自打标签出包，§7.10），手机端应用内更新已做（检查 → 下载 → 系统安装器，§7.11）；还差两个 applicationId 的商店条目 |

**待验**：

| 项 | 为什么现在验不了 |
| --- | --- |
| 网络源（fnos / Emby / Jellyfin）数据层 | JNI 链路只在 `local` 源上跑过 19 步；三家的登录、分页、搜索合并还需要可用的服务器（NAS 上没跑这些服务） |
| Media3 全链路 | 模拟器 `h264_mediacodec` 没有 JVM、10-bit HEVC 报 `ERROR_CODE_DECODING_FAILED`；已在 TV 真机（《沙丘2》10-bit HEVC / 《大河恋》8-bit H.264）回归，见 §10.9.3 |
| HDR10+ 自动切 Media3 | 路由单测过了，真机端到端（含切内核后续播）待验 |
| TLS 源级开关 | 关掉后 `DvMpv: TLS 校验=开 CA=...` 已在 NE2210 上确认，公网源可播；自签名被拦的实测来自验证页的 `--es tls_verify 1`，源级开关还没有自签服务器做端到端 |
| 投屏（真电视 / 盒子） | DLNA 全链路只在仓库的模拟渲染器（`scripts/android/dlna-mock.py`）上验过；各家电视对 DIDL 元数据、`Seek`、连接关闭处理不同，需要逐台回归（§7.12） |
| HDR 直出 | 模拟器没有 `EGL_KHR_gl_colorspace`，只验了回退（§7.4.1）；真机 PQ surface + 系统 HDR 待验 |
| 音频直通 | `ao_audiotrack` 的 IEC61937 未验，缺 AVR |
| 16KB 页真机 | 模拟器端到端过了（§7.10），真机待设备 |
| DV P5 观感 | 颜色已在模拟器闭环（§7.4，`verify-dv.sh` 可一键回归），arm64 那份 libplacebo 一直是对的；真实 HDR 屏上的观感仍待设备 |

### 9.2 风险登记

风险登记在 [PLAN.md](PLAN.md) §7，与 Android 直接相关的：

1. **libmpv 构建链**：已接 CI 缓存（§7.10）；16KB 页在 `android-35`
   16KB 模拟器上装 APK 起播验过，剩下真实 16KB 设备。
2. **TV / 盒子的 HDR 与 tunneling**：手机侧已验，盒子合成器只认 tunneled HDR 时
   要 Media3 补。
3. **mpv 的音频直通**：`ao_audiotrack` 的 IEC61937 支持未验证；不支持就路由 Media3。
4. **SMB 认证**：已解决，早先的 `Authentication failed` 是测试时密码输错
   （长度都对不上），不是设备侧 NTLM / Samba 签名问题；带密码与只带加密凭据
   两条路径都已实测通过（§7.10）。
5. **NFS**：已实测。协议层有回环上的真实 NFSv3 服务器测试，真机对 NAS
   的 `/fs/1000/nfs` 导出也跑通了浏览与 4K DV P5 起播（§7.8）。剩下的是
   极端情况：需要非匿名 uid 的导出、rpcbind 被墙只开 2049。

### 9.3 未决项（等产品决定）

| 未决项 | 待定 |
| --- | --- |
| applicationId | `com.dvplayer.app` / `com.dvplayer.app.tv` 两个商店条目 |
| 下载 | 手机 v1 是否必须；TV 明确不做 |
| NAS 原盘 | v1「先下载到缓存」是否可接受；边读边播排 B5 |
| 投屏 | 已按 DLNA / UPnP 实现（§7.12），模拟渲染器上端到端验过；真电视 / 盒子的兼容性清单待补 |
| Android 16 | 本地网络访问限制，待 SDK 文档确认权限声明 |
| NFS 身份 | 哪些 NAS 的导出需要非匿名 uid；是否在源配置里暴露 uid/gid |

## 10. M2-B TV

| # | 阶段 | 内容 |
| --- | --- | --- |
| B1 | 大屏 UI | Hero + 海报行、库、详情、搜索（屏幕键盘）、设置 |
| B2 | 播放器控制 | 遥控器键位、进度条、轨道 / 字幕面板、信息层（含当前内核） |
| B3 | 兼容矩阵 | tunneling 取舍、HDMI → AVR 直通、老盒子降级、TV 默认内核最终值 |
| B4 | 交付 | 侧载 APK（含更新检查）、Play TV 材料 |
| B5 | 原盘边读边播（可选） | libbluray 自定义 stream + 缓存 |

### 10.1 进展（2026-12-07）

最终设计见概念稿 v3（首页跨源聚合 + Hero 轮播；播放页 ↓ 键底部选集抽屉，
图片卡片横滑；键位 OK 播放/暂停、←→ seek、↑ 音频轨、↓ 选集面板、MENU 信息层）。

- **`:data` 共享层抽出**：`ui-phone/data` 机械迁出（`PhoneRepository` → `DvRepository`），
  手机 / TV 共用；CI 登记 `:data:testDebugUnitTest`。`coreKtx` 目录版本降回 1.18.0
  （1.19.x 要 compileSdk 37 / AGP 9.1，超基线）。
- **TV 骨架**：顶栏五 tab + 「源」按钮；焦点环 2dp 主色永不隐藏；初始焦点等窗口
  焦点到位再要（启动动画期间 requestFocus 会静默失败）。
- **首页**：`HomeFeed` 跨源聚合——继续观看 = hub `records()`；最近添加 = 对每个已连接源
  并发取首库第一页、按源轮流交错、流式填充。Hero 轮播走库候选管线
  （见下条「首页 Hero 取数」），无数据回退续播；源徽标标出处。
- **Hero 聚焦与播放（2026-12-08）**：Hero 原先纯展示（不进焦点序、无 OK），
  补上行卡片同款接法：可聚焦 + 2dp 焦点环、OK 直接进播放、聚焦时暂停 6s
  轮播（失焦自动恢复；同桌面端悬停暂停约定，UI-DESIGN §6.4）。模拟器验证：
  焦点环出现、7s 停轮播、OK 出画、失焦恢复轮播。
- **源列表**：网格卡片（品牌块 / 名称地址 / 状态点 / 库指标），顶栏「源」直达，BACK 收起。
- **验证**：HBY 5502 真机 `wm size 1440x810 @240dpi` 模拟 960×540dp 横屏 + DPAD 键事件；
  源配置用 run-as 从手机包种进 TV 包（两包数据目录独立，TV 首启为空属预期）。
- **TV 模拟器验证（2026-12-08）**：`dv36`（android-36 android-tv x86_64，硬件加速）
  冒烟全过——种源连接（fnos 凭据在 `dv_sources.xml` 内可跨设备种；本地源在 TV
  沙箱失败属预期）、首页聚合（Hero + 继续观看）、播放出画（https + mediacodec-copy
  硬解 + 字幕）、播放失败错误层（OK 重试 / BACK 退出）。截图存
  `/var/folders/.../opencode/tv36-{home,focus-ok,play3}.png`。底线 23 的静态门：
  merger 过 + `:app-tv:lintDebug` NewApi 0；23 运行时冒烟留给 Amlogic v7a 真盒子
  （emulator 37 的 QEMU2 起不了 32 位 ARM 镜像）。
- **TV 播放器键位 / 面板（2026-12-19，2026-12-26 按当前实现更新）**：控制层初始隐藏；
  按上 / 其它键只刷新淡出计时不唤出，仅 ↓ / MENU 唤出。底部标签行：`选集`（有剧集）/
  `标题`（原盘）/ `原画` / `字幕` / `音轨` / `倍速 · x` / `设置` / `信息`；焦点落在标签上
  即自动展开对应内容（选集 = 剧集抽屉，信息 = 信息层，其余 = 面板），←→ 移焦切标签并随切
  内容，↓ / OK 进面板内容第一项；面板内 ↑ 逐项上移、首项 ↑ 回标签行，OK 确认 / 操作、
  BACK 隐藏控制层；选集抽屉内 ↑ 从剧集行先回季胶囊行（多季），再回标签行；控制层（含焦点
  在标签行 / 面板 / 抽屉）4.5s 无操作自动淡出，起播加载 / 出错期间不淡出；BACK 隐藏。
  非控制态 OK 播放 / 暂停（错误重试，无会话时先 retryLoad）、←/→ seek ±10s（长按阶梯
  加速 10→30→60s，直播直链禁用）；控制层可见但焦点不在标签 / 面板时 ←/→ 补送焦点进
  标签行（`focusBarRequested`），不 seek（仅控制层隐藏态才 seek）；物理媒体键始终有效
  （播放 / 暂停、快进 / 快退（按住每步累计 ±10s、松开合并单次 seek，直播禁用）、停止退出、
  下一集 / 上一集）；直播隐藏倍速标签与 seek 提示。
  面板内容：选集（季胶囊 + 剧集横滑）、标题（原盘直选 / 盘内菜单）、原画（画面比例 适应 /
  16:9 / 4:3 / 拉伸填满 + 当前解码）、字幕（含「关」行；embed 下顶部提示不渲染字幕）、
  音轨、倍速（1.0× / 1.25× / 1.5× / 2.0× / 0.5× / 恢复原速）、设置（播放区顶部「内核」行：
  右侧当前内核名称徽标、可切时提示下一个内核、被 10-bit 策略锁定时显示原因并可点出 2.6s
  居中提示；随后 HDR 直出 / 音频直通 / 自动连播，高级区解码方式，即时生效并落盘
  `PlaybackPrefs`，解码方式仅 mpv 支持热切、embed 下禁用；底部显示内核 / 视频摘要、降级与
  说明文案）、信息层（输出规格 + 说明）。原「OK 播放/暂停、←→ seek、↑ 音轨循环、↓ 选集
  面板、MENU 信息层」与「↑↓ / MENU 唤出控制栏」口径作废。
- **播放页**：`TvPlaybackActivity` + 精简会话 `TvPlaybackSession`（无弹幕 / 投屏 /
  PiP），整屏 SurfaceView、续播点取本地与服务端较晚者、引擎走 `TvRoutePolicy`
  （`AUTO` 默认，规则见 §3.2）。
  键位见上条；控制层 4.5s 淡出，进度条含缓冲段。首页卡片 OK 已接播放。
- **详情页与首页路由（2026-12-08）**：`TvDetailActivity` + `TvDetailScreen`
  （整屏剧照铺底 + 左海报右文字 + 播放按钮，数据一到初始焦点落播放按钮）；
  取数走手机侧同一条 `DvRepository.detail` 管线。路由约定：**只有「继续观看」
  行直接进播放，其余媒体（最近添加卡片、Hero 轮播）先落详情页**；Hero 候选池
  空回退续播卡时按续播走播放。模拟器验证：详情渲染（剧照 / 海报 / 元信息行 /
  简介）、三条路由分支、详情页 OK 以正确 id 起播。
- **起播 stall：已定位机制、修掉放大器，活锁本体未修（2026-12-08 专查）**。
  现象：pos 恒 0 / 速度 0B/s，`[ffmpeg/video] h264_mediacodec` 报
  `Both surface and native_window are NULL` + `Input packet is missing PTS`
  后全静默；手动 seek / 暂停救不活。查下来的因果链（与最初猜测相反）：
  **不是服务端零字节**——stall 会话的 TCP 连接 rx_queue 积压 2.6~2.7MB 没人读
  （服务端一直在发）；是解码器先活锁：`MediaCodec_loop` 与一条原生线程各烧
  ≈1 核空转、mpv 的 `mpv-state`/`mpv-fps`/`vo` 线程 CPU 恒 0，libmpv 的
  dispatch/核心锁被活锁方长期持有（`mpv_get_property` 走 `run_locked` 攥这把锁），
  于是轮询线程与一切属性读永挂；demuxer 因背压停读，socket 积压。
  **放大器（已修）**：`TvPlaybackSession.close()` 在主线程（DisposableEffect
  onDispose）先 `snapshot()` 读 mpv 属性——撞上活锁的锁就是主线程陪葬，实测
  换集 / 退出触发 input-dispatch ANR 并被系统 signal 9 杀进程。修了三处：
  ① 会话加专用守护命令线程（`tv-play-cmd`），seek / pause / 选轨 / save / close
  全部投线程串行执行，主线程不再碰引擎同步调用；② close 整段移进命令线程；
  ③ `MpvNative.destroy` 的 join 改有界等（3s，等线程退出标志），超时 detach 并
  泄漏该 Player（泄漏一条线程好过拖死 UI）；标志置位后仍要 join 收尾——不 join
  就 delete 的话 joinable 的 std::thread 析构直接 std::terminate（实测 SIGABRT）。
  修后受控复测（tv4k 无头）：活锁中抽屉照开、换集照换、BACK 照退、pid 全程不变、
  无 ANR 无崩溃；健康播放 / 暂停 / seek / 退出回归全绿（destroy 在命令线程跑完）。
  **活锁本体（未修）**：复现文件稳定是《麦田现怪异味体》的集（ep1 / ep2 都锁，
  1080p 电影与竖屏短剧等其它文件正常）；该文件 425MB、MKV 容器，EBML Segment
  尺寸编码异常（`18538067 01000000`，非标准 unknown-size 写法）。指向
  mpv/ffmpeg mediacodec 对该 MKV 的活锁，客户端暂无最小修复手段（软解兜底 /
  重试策略改动面大），留作已知问题；受影响片目表现为「正在起播…」永驻但 UI 全活。
- **TV 详情页源卡形态再修（2026-12-15）**：验收看图两条再修。① 源胶囊
    改长方形圆角卡（999dp 全圆 → 10dp，照设置页行 / 玻璃胶囊矩形语言），
    两行布局：上行源名 + 当前 / 推荐标、下行分辨率 chip + 进度，行内两端
    摆放（卡定宽 208dp + weight 拉开，名左 / 标右、分辨率左 / 进度右）；
    字段集与 FlowRow 换行 / 焦点序不动，`TvSourcePill` 更名 `TvSourceCard`。
    ② 演职人员行 LazyRow 加 contentPadding：LazyRow 裁视口外绘制，边缘卡
    焦点放大后探出视口被切角，给放大留溢出位。验证（tv4k，截图 tv-404/
    24-28）：两源左右摆放 + 单源聚焦无裁切 + 人物卡左缘放大完整；单测
    4 例 / lint 0 error / 装机 md5 一致；种子（本地源同题条目凑两源）已清。
- **TV 详情页验收复核追修（2026-12-15）**：验收看图追加三条 + 上轮
    「播放源没显示全」一并处置。① 源行 LazyRow→FlowRow 换行（源多尾部裁切
    一眼看不全），焦点序即阅读顺序、跨行 DPAD 自然；② 数据面：取源 effect
    原按 itemId 只取一次，而 connect 流式异步、core 跨源搜索跳过未连接的源，
    建连期间进详情回空 / 部分且定格——改为先确保建连、snapshotFlow 等
    connections 对 configs 全部落定再取（10s 超时兜底），仍空退避重试两轮；
    ③ 动作行 / 源胶囊玻璃在清晰剧照上过透（实机截图复核），垫一层页面底色
    压暗底，玻璃 / 焦点环 / 放大语言保留；④ 源胶囊内容对齐手机 SourceCard：
    源名 + 分辨率 chip + 进度（看过 x% / 未看，`sourceProgressLabel` 单测钉）
    + 当前 / 推荐标（推荐 = 列表首位且非当前，同手机规则）。验证（tv4k，
    截图 tv-404/12-18）：7 源两行全可见 + 跨行焦点、清晰剧照上玻璃底可读、
    胶囊字段对齐；单测 4 例 / `:ui-tv:lintDebug` 0 error / 装机 md5 一致。
    观察项（范围外未动）：fnos 源条目标已看后资源胶囊进度仍「未看」
    （按钮已「已观看」），疑 core fnos detail is_watched 与 item_sources
    进度口径不同步，手机资源卡同口径，另案跟进。
- **已看态同步修复（2026-12-15）**：上面观察项的成因不在 core——
  `item_sources` 对 `is_watched` 已兜底成看完、`set_watched` 也失效了
  详情 / 搜索缓存；是详情页的资源列表只在进页取一次，标记成功后不重取，
  源卡停在旧进度。三端统一：`setWatched` 成功后重取 `itemSources`、失败
  留旧列表——手机 / TV 在标记协程 `onSuccess` 里重取，手机进度文案抽成
  纯函数 `sourceProgressLabel` 并由 `SourceProgressLabelTest` 钉两端同口径；
  macOS `DetailPage.toggleWatched` 成功后重取并刷跨源集进度，不复用
  `loadSources` 的 `?? []` 空列表兜底（失败不能把分栏清空）；桌面壳无搜索
  层缓存，搜索失效走 core 一条路径。验证：手机 / TV 两向真机重取；mac
  真跑 fnos 源《革命之路》标记已看→源卡「未看」→「看过 100%」同页刷新、
  反向标记回退（截图 watched-409/ 与 mac-409- 前缀）；`cargo test
  --workspace` 580 例、`:data` / `:ui-phone` / `:ui-tv` 单测、mac 构建全绿。
- **TV 详情页三块（2026-12-15）**：标记已看 / 播放源行 / 演职人员行三块
    增强，语义对齐手机详情页、TV 只做遥控器形态（`TvDetailScreen.kt` 重写，
    新增 `TvPersonWorks.kt` 作品覆盖层）。① 动作行播放 → 收藏 → 标记已看
    三枚玻璃胶囊；标记已看乐观更新 + 失败回滚 + Toast（`repo.setWatched`，
    同手机侧动作行口径）。② 播放源行 = 手机「资源」分栏同数据源
    （`repo.itemSources`）：每源一枚可聚焦胶囊（源名 + 分辨率 + 「当前」标），
    ←→ 换源、OK 用选中源起播，焦点环即选中指示；单源仍一行、单集 / 单季回空
    不渲染；独立异步取不挡首屏。③ 演职人员行 `repo.people`（角色缺省取 job），
    OK 取 `repo.personWorks`（桌面端 DetailPage 作品浮层同接口，`DvRepository`
    补包装）进整屏覆盖层：空则 Toast 不进页；海报网格同搜索页语言、初始焦点
    落首卡，OK 作品叠一层 `TvDetailActivity`、BACK 逐层退出（覆盖层开着时
    BACK 先收覆盖层）。布局：hero 区维持旧版居中观感，新区块插其下、整列可滚。
    验证（tv4k API 36 x86_64，截图 `tv-404/*.png`）：纯 keyevent 走通详情 →
    源行左右两态 → 标记已看前后两态 → 重进详情「已观看」持久化 → 演职人员
    （飞牛源《革命之路》萨姆·门德斯）跳作品列表再进作品详情；两源同题条目
    （本地源 NFO 种子）核「2 个来源」与「当前」标。`:ui-tv:testDebugUnitTest`
    （新增 `TvDetailTest` 钉标记已看文字 / 角色缺省口径）/ `:app-tv:assembleDebug`
    / 双模块 `lintDebug` 全绿，装机 md5 一致。
- **TV 交互四项（2026-12-15）**：① 遥控器设置键进应用内设置页——
   新文件 `TvKeys.kt` 纯函数路由（`tvNavKeyFor`：MENU→抽屉、175/176→设置页），
   MainActivity 的 window.callback 包装层单点消费（Compose 侧不再重复消费）；
   实测当前 compileSdk 的 KEYCODE_SETTINGS 常量是 176，且 176 在部分系统镜像
   被系统策略在派发前抢去拉起系统设置（键到不了应用），175 能到达——两个码
   都收。② 首页源管理撤弹层改跳设置页：源列表页（`TvSourceList.kt`）下线，
   首页源胶囊 / 抽屉「源管理」/ 无源引导统一跳设置页并把焦点送进媒体源区块
   首行「当前源」（`sourceFocusTick` 计数触发 FocusRequester 重试；设置页
   LazyColumn 改普通 Column + verticalScroll，行数有限、焦点行为更确定）；
   原源列表页标题行的手动切源能力搬进媒体源区块（「当前源」行 + 切换弹层）。
   ③ 首页 DOWN 链修复，两个根因：其一，初始焦点轮询（最多 ~5s 重试要播放
   按钮焦点 + 延迟复位回顶）在用户已按方向键后仍抢焦点 / 抢滚动，体感
   「按下没反应 / 跳回顶部」——加 `userNavigated`（首页 onPreviewKeyEvent
   收方向键即置位），轮询与回顶都让位；其二，源胶囊是内容之上的覆盖兄弟
   节点，焦点搜索从胶囊往下落不进内容子树（UP 到胶囊后 DOWN 按不动，master
   同样卡死，模拟器实测）——胶囊加显式 DOWN 路由（moveFocus 几何下搜，落空
   兜底要播放按钮焦点）。④ 媒体卡焦点放大：`TvKit.kt` 新增 `tvFocusScale`
   （tween 180ms，1.0→1.08，graphicsLayer 只改绘制不占布局、静止不挂层），
   续播行卡 / 海报卡 / 观看页记录卡套用；放大增量小于卡间距（14–16dp），
   不遮邻卡，焦点环保留。验证（tv4k API 36 x86_64，截图 `tv-403/*.png`）：
   键 175 进设置页无系统弹窗、胶囊 OK 跳设置页环落「当前源」、添加源弹层
   全流程、DOWN 单按 / 连按 12 次 / 上下往返 / 轮播切换期按全稳（行尾停住
   不跳顶、胶囊不再卡死）、焦点放大两帧对比；`:ui-tv:testDebugUnitTest`
   （新增 `TvKeysTest`）/ `:app-tv:assembleDebug` / 双模块 `lintDebug` 全绿，
   装机 md5 一致。排查副产品：模拟器上 `input tap` 会把窗口打进 touch mode，
   touch mode 下 View.requestFocus 返回 false、一切程序化焦点静默落空（重启
   模拟器即恢复）——验证脚本一律纯 keyevent，别用 tap 测焦点。
- **TV 三项优化（2026-12-14）**：三件事——① 观看页去掉页头
   hero 块（大标题「观看」+ 副标题），「继续观看 / 观看历史」子胶囊保留并
   上移为页面第一行（源列表页 / 设置页的同款页头不在本轮范围，保持不动）。
   ② 发现页换成手机端那样的豆瓣 / TMDB：复用 :data 的 DiscoverStore /
   DiscoverApi（按天缓存、手动刷新、标题 + 类型 + 年份匹配本地源），五栏目
   胶囊（热门电影 / 热门剧集 / 动漫 / 番剧 / 即将上映）+ 海报网格，卡片 OK
   先 matchNow，命中进媒体详情、没命中开外部资料页（整页覆盖、BACK 收，
   保留订阅与「打开媒体详情」，外链胶囊不上 TV——没有可靠浏览器）；原
   DiscoverFeed 跨源库聚合随本页下线（库浏览仍在源列表 / 设置页）；设置页
   新增「发现」组（TMDB Key / 代理、MoviePilot 地址 / Token、测试连接），
   输入走新弹层 TvInputDialog（TvKeyboard，与源表单同惯例不拉 IME）。
   ③ 手动切源：:data 新增 TvSourcePrefs（空 = 全部源聚合），源列表页标题行
   新增「当前源：X」胶囊开切换弹层（全部源 + 各源，初始焦点落当前档），
   选中即落盘，TvApp 按 activeSourceId 重拉首页；HomeFeed 的最近添加 /
   Hero / 继续观看按当前源过滤（偏好 id 不在配置里 = 源被删，退回全部），
   观看页记录同款过滤；切源后当前源没有带图候选时 hero 轮播清空（不留
   上一源内容漏进当前源视图；全部源聚合仍保留取数失败保留旧状态的兜底）；
   搜索仍跨源、发现匹配仍跨源（在库口径不变）。
- **TV 源管理（2026-12-14）**：添加 / 编辑表单对齐手机 AddSourceSheet 的口径——
  类型取 SourceKindCatalog 的 TV 子集（飞牛 / Emby / Jellyfin / Plex / 本地 / STRM；
  Plex 授权登录与网盘扫码 TV 做不了，Plex 降级为手填地址 + 令牌；IPTV 无 TV 屏）；
  字段与校验文案复用 :data 的 SourceAddress / friendlyError（名称留空用服务器名、
  编辑密码留空不改、默认端口只给新增补）；输入全走 TvKeyboard（地址 / 目录 / 凭据
  加符号层，端口层只收数字），不拉 IME。提交 = 校验 → 落盘 → 弹层内当场测连
  （repo.reconnect）：连上收弹层，连不上内联「已保存，但连接失败：…」留弹层，
  不做假失败。本地源口径：TV 端只读得到应用私有目录与共享存储
  （getExternalFilesDir），表单给「填入」胶囊快速落目录，保存前查存在 / 可读并
  说清缘由（不存在 / 不可读在入口拦下）；手机侧路径在 TV 沙箱仍读不到。入口：
  源列表页右上「＋ 添加源」、设置页媒体源区「添加源」行；源卡 / 源行 OK → 动作
  菜单（编辑 / 重连｜重试连接 / 删除 / 取消，删除二次确认初始焦点落取消）。
  增删后 `DvRepository.sourcesRevision` +1，首页 HomeFeed 与发现页 DiscoverFeed
  按修订号补拉一轮（DiscoverFeed 加 loadIfRevisionChanged）；列表状态点 / 库指标 /
  延迟是 repo 快照状态本就即刷，失败源卡红字带原因。构建侧：app-tv 打包补
  `pickFirst("**/libmpv.so")`（同 app-phone，解 core jniLibs 与 player-mpv CMake
  的同路径冲突）；x86_64 核心 .so 重编到 0.1.14（主仓遗留是 0.1.4）。
  模拟器验证（dv36 x86_64，截图 `tv36-src-*.png`）：类型弹层 → 表单 → 键盘打字 /
  符号层 → 校验报错 → 快速填入 → 保存测连成功 → 列表即刷 → 动作菜单 → 删除确认
  → 服务器源测连失败（core 报错内联 / 上卡）→ BACK 先收弹层再退页全路径；
  `:ui-tv` 新增 12 条单测（本地目录校验 / 类型口径 / 提交 id 复用）全绿、`:data` 124 条全绿。
  遗留缺口：备用线路（多 line）不可编辑、TV 无 p115 / quark / iptv、中文输入不在
  键盘内（文件浏览器下一条补齐）。
  修复（同日）：测连失败后再提交复用已落盘 id（`submitSourceId`），upsert 变
  更新不重复加源；编辑保存时 paths / credential / account 与 lines 同口径原样保留；
  键盘切到不开符号层的字段（端口）时复位符号层，避免层开着却切不回字母层。
- **TV 本地源目录浏览器 + 键盘输入可见（2026-12-14）**：本地源「目录」的主入口
  从手输改成应用内目录浏览器（新文件 `TvFolderBrowser.kt`，不依赖 SAF——多数 TV
  盒子没有系统文件选择器）：根 = 应用私有目录、共享存储·应用目录、共享存储公开
  目录（listFiles 读得动才列，manifest 不加存储权限）；OK 进子目录、「选择当前
  目录」回填表单，BACK 层级 = 子目录回上一层 → 根列表 → 关弹层；每行独立
  FocusRequester（只给首行 requester 时 DPAD 到不了第二行），初始焦点落第一行、
  无行可落时落「选择当前目录」。手输降为次级入口「手动输入目录」胶囊，快速填入
  胶囊保留。两处实证暴露的修复：浏览器关掉后焦点落顶栏——目录行 focused 在浏览器
  开着期间持续为 true、关闭时值没翻转、回还回调不重触发，目录行 focused 条件补
  `!browsingDirs`；目录视图用 LazyColumn 防条目多溢出。键盘输入可见性：面板头部
  本就有 label + 草稿实时回显（截图 tv36-br-12），这轮补空串占位「在这里输入…」（
  tv36-br-14），secret 字段仍显示 •；回显与占位二选一取「增强现态」，不加额外显示条。
  模拟器验证（dv36 arm64 包，截图 tv36-br-* / fin-*）：根列表 → 私有目录（空目录）
  → BACK 回根列表 → 共享目录 → movies → 选中 → 回填 → 添加并连接 → 「1 个已连接」；
  键盘点按实时回显、清空出占位；`:ui-tv` 15 条单测绿（新增目录过滤 / 排序 / 空表 3 条）、
  `:app-tv:assembleDebug` 绿、装机 APK 与构建包 md5 一致。
- **四屏落地（B1 补齐，2026-12-14）**：观看 / 发现 / 搜索 / 设置替换掉 B1 骨架页。
  观看 = 「继续观看 / 观看历史」两个子胶囊，都走 hub `records()`（与手机
  WatchScreen 同管线；手机是「继续观看 + 收藏」，TV 详情页没有收藏入口，这轮
  按任务口径做「观看历史」，收藏留缺口）；从播放页回来靠 ON_RESUME 重拉。
  发现 = `:data` 新增 `DiscoverFeed`：每个已连接源的每个库一行、交错流式填充
  （同 HomeFeed「最近添加」模式），不是手机侧豆瓣 / TMDB 的 `DiscoverStore`；
  重连后 hub 会把旧一代库也报回来（同标题两行），按（源, 标题）去重保留后一条。
  搜索 = 屏幕键盘（`TvKeyboard`：数字 + QWERTY + 空格 / 清空 / 搜索，全 DPAD
  不拉 IME）+ 300ms 防抖全源搜索 + 历史词落 `SearchPrefs`；中文输入不在本轮。
  设置 = 手机设置页的 TV 子集：媒体源（重连 / 删除确认）、播放（默认内核只读、
  缓存时长 / 播放缓冲档位弹层、HDR10+ / 自动下一集开关）、外观（主题色色块；
  TV 恒深色没有深浅档、没有 RGB 编辑器）、关于（版本 / 核心 / 检查更新
  `Target.Tv`）；字幕 / 弹幕 / 同步 / 发现设置不进子集。`AppearancePrefs.accentBase`
  接进 TvApp / 详情页 / 播放页的 `DvTheme`，设置页改色全端即时生效。
  BACK 语义：页内弹层（搜索键盘 / 设置弹层）先收，再「非首页 tab 回首页」。
  模拟器验证（dv36，x86_64 包，截图 `tv36-b1-*.png`）：四屏 DPAD 全路径、
  焦点环、弹层初始焦点、档位写入、换主题色再回蓝、BACK 两级语义；观看页的
  记录视图用 run-as 种 `local-library-progress-<源id>.json` 验证——播放起播
  stall（上条）未解，模拟器上真播落记录这条链路走不通；`:app-tv:lintDebug`
  NewApi 0、新增文件零 lint 错误、单测全绿。本地源指手机侧路径在 TV 沙箱仍
  读不到（本轮种源走应用沙箱内目录验证）。
- **libmpv 硬解修复（2026-12-07）**：ffmpeg mediacodec wrapper 报
  `No Java virtual machine has been registered`——没人调 `av_jni_set_java_vm`。
  `player-mpv` native 加 `JNI_OnLoad` 注册 JavaVM（libmpv.so 本就导出该符号，
  不需重编 libmpv）。修复后 1080p HEVC 走 `mediacodec-copy` 硬解出画，
  两端共享同一 native 同受益。
- **mpv 硬解在 TV 盒子上落软解的真因（2026-12-20 定位，SY900Pro / RK3528）**：
  `JNI_OnLoad` 之后 ffmpeg 拿到 JavaVM，能真正建 MediaCodec 了，但 mpv 走
  `vo=libmpv` + `hwdec=auto-safe`（= `*_mediacodec-copy`）时会**起播即崩在
  厂商 OMX 服务进程**：`omx@1.0-service` 调 `Rkvpu_Post_OutputFrame` 触发
  `stack corruption detected (-fstack-protector)` SIGABRT（tombstone 可查），
  随后 `ACodec` 收到 `OMX/mediaserver died`，`amediacodec` 抛
  `IllegalStateException` / `Error 0xffffffe0`，mpv 逐帧报
  `Failed to dequeue output buffer (status=-542398533)` 并静默回落到软解
  （`hwdec no`：4K H.264 渲染丢帧 30+/帧，缓冲音频 underrun 持续，即「卡」）。
  logcat 特征串 `Both surface and native_window are NULL` 只是 ffmpeg 建
  MediaCodec 时没给 surface（copy 模式要输出 ByteBuffer 本就传 null）的
  告警，**不是**失败原因，以前据此判断「硬解初始化失败」是误判。
  影响面：本机 `OMX.rk.video_decoder.avc` 与 `hevc` 都走同一 `libomxvpu_dec.so`
  的 `Rkvpu_Post_OutputFrame`，HEVC 同理；MediaCodec 直出路径（Media3 / 系统
  播放器，Dump 于 `dumpsys SurfaceFlinger` 或 ExoPlayer）同一硬件解码器工作
  正常（`OMX.rk.video_decoder.hevc` 解码 10-bit 1080p 出帧 `decode first frame
  out`、`first frame rendered`、drops 0；`OMX.rk.video_decoder.avc` 4K 同理），
  说明是 ffmpeg mediacodec-copy 的调用/缓冲方式触发了 Rockchip OMX 的栈溢出
  缺陷，而非 chip 能力问题。
  修复方向（未做，需要重编 native 并联网拉 FFmpeg 源码）：① 让 ffmpeg 的
  mediacodec 走 `hwaccel` surface 路径（需要给 ffmpeg 一个 Android Surface
  + `avcodec_get_hw_frames_parameters` 的 `AMediaCodec` 零拷贝配置，或升级
  FFmpeg 中 `mediacodecdec` 对 `native_window` 的支持）；② 复用 `libmpv`
  自带的 `mediacodec` hwdec（`hwdec=mediacodec` 而不是 `auto-safe/copy`），
  但 mpv 的 mediacodec hwdec 要 `--vo=gpu`/`--gpu-context=android`，而当前
  `vo=libmpv` render API 在 Mali-450 OpenGL ES 2.0 上 `gpu-next`（libplacebo）
  初始化直接失败（`OpenGL version too old (2 < 3)`），连 DV / HDR10+ 路径都
  已回退默认后端；③ 换 MediaCodec 包装（Media3）并把 mpv 只留给 DV / 原盘 / 特效字幕。
  **2026-12-20 采用 ③**：`TvRoutePolicy` 泛化为「设备有片源编码的平台硬解
  （`VideoDecoderProbe.hardwareCodecs()`）就交 Media3 直出硬解」，H.264 4K
  （Slow Travel）与 HEVC 10bit（大话西游）实测均走 `OMX.rk.video_decoder.avc/hevc`
  出帧、drops 0（此前 H.264 走 mpv 会撞同一 OMX 崩溃落软解）。
  另外本机只有 32 位 ABI（armeabi-v7a）、Mali-450 只有 GLES 2.0，DV P5 软解（libplacebo
  gpu-next）在该盒子上也无法工作——DV 发紫/特效字幕要真正在 mpv 上可用，
  前提是先把这个盒子换到支持 GLES 3.x 的 64 位设备，或在 `mpv_gl.cpp` 加
  纯 GLES2 的渲染后端（超出本轮范围）。
- **TV DV P5 路由 + 黑屏看门狗（2026-12-07）**：`DolbyVisionProbe.probeRemote`
  （HTTP Range + 源鉴权头 + 自签证书；不支持 Range 时顺序读头 1MB 兜底）；
  TV 侧 DV P5 改路由 Media3（带代理的源不切）；`Media3Player.setHttpHeaders`
  补鉴权头（否则 ExoPlayer 报 `PARSING_CONTAINER_UNSUPPORTED`）。4K DV P5 在
  老设备上两内核仍黑屏（见 §10.2），起播 8s 无视频帧时播放页盖提示层解释。
- **首页 Hero 取数（2026-12-07）**：照手机端 SourceHomeScreen 管线移植进
  `:data` 的 `HomeFeed`（仅 TV 用，手机零影响）：每个已连接源取第一库一页
  （24 条、最新入库在前）当候选 → 有图过滤 + 去重 + 打散 → 前 8 张基础卡先发布
  → 分批拉详情补全（chunked(3)，第一轮最多 24 条、横版图 ≥8 停；横版图 <4 时
  第二轮按 movie / tv kind 补、≥4 停）→ 按「有横版图 > 有简介 > 评分」排序发布；
  取数失败保留旧状态，候选池空回退续播卡。轮播索引不再随数据更新跳回第一屏。
  真机验证：候选 24 → 补到 8 张横版图 → heroes=8，6s 轮播正常。
- **选集抽屉与换集（2026-12-07）**：控制条里再按 ↓ 开底部抽屉
  （`episodesAvailable` 门控，没选集不开）；抽屉 = 季胶囊 + 剧集剧照横滑，
  当前集强调色描边 + 「正在播」角标，打开滚到当前集并拿焦点。取集和手机侧
  同一条路（集 → 季 → 整部剧拿季列表；上溯不到就把当前容器当集源；电影空），
  换季重拉该季的集。键位：抽屉内 ←→ 移焦、OK 换集（先收抽屉；load 的 producer
  先清值回带转圈加载胶囊的播放器壳（不再停在「正在连接媒体源」文字页）——produceState 换键不重置旧值，旧会话会在新 load
  完成前继续出声，手机侧同款先停旧会话；旧会话在 DisposableEffect 里 close）、↑ 收起且
  焦点回控制条；多季焦点先落当前季胶囊、↓ 进剧集行。
  集名第二行（2026-12-08 补）：刮削出来的集名显示在「第 N 集」下面
  （10sp 单行省略），没刮削（title 空或同集号串）不占位；同批修快速 ↓↓
  开抽屉的焦点竞态（第一下 ↓ 的 requestFocus 异步，连按第二下可能还落在
  「请求中」被当第一下；`focusBarRequested` 也算已在条内，且抽屉已开时
  控制条不再抢焦点）。真机验证：S03E01 续播开
  抽屉，标记 / 季胶囊 / 提示正确，换第 2 集标记跟随，↑ 焦点回控制条；黑屏提示层
  在抽屉开着时让位不压剧集卡。
- **轨道 / 字幕面板 + 规格 chips + 信息层（2026-12-07）**：控制条音轨 /
   字幕胶囊 OK 开横排可聚焦面板（选中态填强调色、开时焦点落选中行；字幕面板多
   一行「关」，含住旧开关）；←→ 移焦、OK 选中（选完关面板、焦点回控制条）、↑
   收起；面板外 ↑ 仍是音轨快速循环（键位不动）。信息层加「内核」「降级」行；
   底部实际输出 chips 按 §5：内核 / 实际解码编码 / 分辨率·帧率 / 动态范围 / 降级
   原因，拿不到的不占位。真机验证：面板开 / 选 / 收与焦点回条、信息层、chips 全
   对；4K DV 碟降级原因「DV P5 → 只播 BL」在 chips 和信息层都写清。附带发现：
   该设备无 EAC3 音频解码器，eac3 源起播数秒后 fatal（见 §10.2 矩阵）。

### 10.2 B3 兼容矩阵（首版，2026-12-07）

测试设备：HBY 5502（MediaTek，API 28）`wm size 1440x810 @240dpi` 模拟横屏；
TV 包 0.1.0。片源「决斗：复仇」（星球大战：幻境 S03E01，hevc 3840×2160，DV P5）。

| 内容 | mpv | Media3 | 结论 |
| --- | --- | --- | --- |
| 1080p HEVC | JVM 修复后 `mediacodec-copy` 硬解出画 | 未测 | OK |
| 4K HEVC 非 DV | 2026-12-15 复测（HBY 5502，API 28，见 §10.4）：mediacodec 硬解初始化失败（无 surface）落软解；软解出画但丢帧严重（渲染丢帧 2→41/12s）、A-V desync、音频 underrun；黑屏看门狗 8s 盖解释层 | 未测 | 本设备不流畅可播；降级解释符合设计意图，解释层判定/文案两处问题记 §10.4 |
| 4K DV P5 | 零拷贝 mediacodec 无 surface、copy 起不来；策略强制软解后软解不出帧 → 有声无画 | 容器 / 轨道解析正常（`dvhe.05.06`、续播正常），但 ExoPlayer 不初始化视频解码器 → 黑屏 | **老设备不可播**：播放页黑屏看门狗盖提示层（换 1080p 源或换设备） |
| EAC3 音频 | 未单测（ffmpeg 软解应出声） | 设备无 EAC3 解码器（`dumpsys media.codec` 无对应项）：起播数秒后 `ERROR_CODE_DECODER_INIT_FAILED`（`NO_UNSUPPORTED_SUBTYPE`），与换轨无关 | **Media3 路由必 fatal**：播放页出错误层，OK 重试可暂时恢复；DV 碟走 Media3 连带中招 |

降级记录：DV P5 在 mpv 侧强制软解是防绿紫色偏的既有策略（`MpvPlayer` P5 分支），
不因黑屏回退；老设备上的正确表现是「说清为什么黑」，不是硬解出偏色画面。

### 10.3 最低装机线与 ABI 矩阵（2026-12-08 定）

- **TV 最低线 = Android 6.0（API 23）**。依据是全依赖图扫描（101 个 AAR
  manifest）：现依赖线上 **53 个 artifact 全部声明 minSdk 23**——Compose 1.11.x、
  media3 1.11.1、activity 1.13、core 1.18、lifecycle 2.10+，这是 AndroidX 2025
  起的整体基线抬升，不是个别库。支持 21 的最后一代线是 2024 年的（activity
  1.8.x / core 1.16 / lifecycle 2.9.x / 老 Compose BOM / 更老的 media3）；再往下
  只有两条路，都不取：整栈降回 2024 代（手机侧连带、依赖长期老化），或
  `tools:overrideLibrary` 硬装（Google 明示可能运行时崩溃，等于在 23 设备上赌
  53 个库的 23+ API 路径）。**4.x / 5.x 明确声明不支持**（不是漏做：Compose
  界面物理到不了 4.x，5.x 的 TV 盒子市面基本绝迹）。手机端在 `app-phone` 显式
  覆盖回 minSdk 26 保持原行为底线；库模块跟 TV 走 23，对手机 APK 无影响
  （application 的 minSdk 取各模块最高）。
  - `androidx.tv:tv-material` 声明 minSdk 23（= 底线，本可保留），但 TV 只用到
    它的 `Text` 一个符号，已换 material3 同名组件并移除依赖（ui-tv / app-tv 六处
    import），少一个依赖面；以后给 TV 加依赖留意底线，manifest-merger 会直接报。
  - native 库 `--platform 21`（`build-native.sh` / `build-mpv.sh`）：21 ≤ 底线 23，
    符号集不比底线新即可，不必跟底线同步改（改了反而全量重建）。构建配方带
    API，平台变了旧标记自动失效重建（老标记没有 API 前缀，天然对不上）。
    两个踩过的坑都记在脚本注释里：① `is_done` 无配方参数的组件（mbedtls /
    ffmpeg / libdovi）曾留「标记在就算完成」的短路，平台换了旧产物照旧复用
    （x86_64 的 https 缺失就是这么漏的）；② libmpv 静态链 libavformat.a，
    ffmpeg 重建后 mpv 标记若判完成不重链，会把旧 ffmpeg 冻进 libmpv.so——
    mpv 配方里因此带 ffmpeg 产物 stamp，ffmpeg 一变 mpv 必重链。
- **API 23 路径审计**（TV 会跑到的代码里无未守卫的高版本 API）：
  `Display.hdrCapabilities` / `desiredMaxLuminance`（**24**，不是先前估的 26）在
  `TvPlaybackSession` 里改成显式 `SDK_INT >= N` 守卫 + `runCatching` 兜底（lint
  NewApi 认守卫不认异常兜底）；`EngineRouter.supportsHdr10Plus` 有 `< Q` 守卫；
  `MediaCodecList.ALL_CODECS`（23）恰达标线；通知渠道（26）的调用方只在手机端。
  `:app-tv:lintDebug` 的 **NewApi 清零**即底线静态门通过。
  - **lint 欠账（本轮不修，CI 不跑 lint）**：22 个 error 全是存量——
    RestrictedApi 13（TV 键位路由故意调 `ComponentActivity.dispatchKeyEvent`）、
    DiscouragedApi 2、UseKtx 1、NotificationPermission 1（共享 `:player` 进 TV 包
    但运行时不调 MediaSessionController）、GestureBackNavigation 1（B2 键位的
    back 处理）。修它们要动键位路由设计，超出本轮范围；记在这里防遗忘。
- **ABI 矩阵**：发版 = arm64 + **armeabi-v7a**（32 位 ARM 老盒子 / 老手机，
  手机与 TV 的 splits 都带这两个）；x86_64 只作模拟器调试（`-Pdvplayer.debugAbi=x86_64`）。
  v7a 的 FFmpeg cpu 钉 cortex-a9（armeabi-v7a 基线带 NEON）；32 位 ARM 只有
  4KB 页，`check-apk.sh` 对 v7a 只要求 `LOAD` 下限 `0x1000`（64 位要 `0x4000`；
  16KB 页只出现在 64 位 API 35+）。
- **验证环境**：TV 模拟器，镜像 ABI 必须和包 ABI 对上——日常用
  `system-images;android-36;android-tv;x86_64`（全库唯一 x86_64 TV 镜像，x86_64
  主机可硬件加速）。x86（32 位）TV 镜像和我们的任何包 ABI 都不匹配，弃用。
  重建/重启模拟器的三个坑（都踩过）：① `-gpu host` 在这台 Mac 走 AMD OpenGL
  窗口全黑，用 `-gpu swiftshader_indirect`；② `tv_1080p` 硬件 profile 自带
  `hw.keyboard = no`（TV 无键盘假设），宿主键盘接不进 guest（getevent 零 KEY
  事件），建 AVD 后要改 config.ini 为 `yes` 并冷启动；③ 杀实例后立刻重启会撞
  「multiple emulators with the same AVD」锁，等旧进程退干净再拉。Extended
  Controls 的 Remote controls 面板注入通道不可靠（按了零事件），手动测试用
  宿主键盘（窗口拿焦点后方向键 = D-pad）。
- **4K 载体（tv4k AVD，2026-12-08）**：`tv_4k` profile = 3840×2160 @640dpi，
  dp 画布 960×540 与 dv36（1920×1080 @320）一致——布局验证两边等价；4K 额外
  验真实像素密度与 4K 视频管线。这台 Mac 的坑：窗口 + SwiftShader 的 4K 冷启动
  十几分钟 adb 不上线（软件 raster 太贵）；**无头 + `-gpu host` 才跑得动**——
  窗口 `-gpu host` 在 AMD 卡上是 presentation 全黑（guest 渲染一直走硬件 GL，
  无头没有 presentation 环节，screencap 照常）。真实 4K 电视多为 320dpi 档
  （dp 1920×1080），要照那个口径改 tv4k 的 `hw.lcd.density` 即可。无头实例没法
  手动玩，键位用 adb 驱动、截图回传。
  **底线（23）的运行时冒烟做不了**：emulator 37.3.10 的 QEMU2 已弃经典引擎，
  32 位 ARM 镜像（v7a，23 唯一和包 ABI 匹配的 TV 镜像）起不来；x86_64 镜像最老
  36。底线验证改用静态门：manifest-merger（依赖声明 ≤ 底线，构建期强制）+
  lint NewApi（fatal 级，覆盖自有代码）；23 真机运行冒烟留给 §8 设备表里的
  Amlogic v7a 盒子。不再用 HBY 5502 低配真机做日常验证。

### 10.4 TV 端全路径冒烟与 4K HEVC 非 DV 补测（2026-12-15，HBY 5502 / API 28）

设备与包：HBY 5502（MediaTek，API 28，arm64-v8a），物理面板 720×1280 @260dpi，
TV 包横屏渲染 1280×720；包为当前 master 的 `:app-tv` arm64-v8a debug 包
（native 核心 0.1.14 本机重编，过 `check-apk.sh` 的 16KB 对齐门），设备侧
md5 与本地构建一致。这台是 API 28；TV 装机底线 API 23 的运行时冒烟仍无真机
验证（口径见 §10.3），不以本台冒充底线已闭环。

源：fnos 实例（肥牛）。Emby 实例的登录被服务端按用户设备数上限拒绝
（`LOGIN_DEVICE_LIMIT`），本轮无法枚举库与补测；补测片源改用 fnos 实例上的
4K HEVC 非 DV 条目。TV 端屏幕键盘无大写字母（符号层只有 `. : / - _ @ # +`），
含混合大小写凭据的源在 UI 里输不进去；本次源配置经设备端配置文件注入绕过
输入限制（见本节末问题清单第 1 条）。

冒烟结论（逐路径截图另存验证报告）：

- 首页：hero 轮播自动切换、继续观看行、焦点环与选中放大正常；左上角源胶囊
  OK 跳设置页媒体源区块。
- 观看页：继续观看 / 观看历史 / 收藏三视图与收藏入口正常；收藏空态给引导
  文案，详情页收藏后收藏视图端到端出现该条目。
- 发现页：豆瓣 / TMDB 热榜与分类页签正常；重连去重场景未主动触发，未验证。
- 搜索页：屏幕键盘 DPAD 全程可操作；拼音候选层中文输入正常（拼音缓冲 →
  候选行 → 上屏）；搜索回结果很快，加载态只体现为海报异步加载，未捕捉到
  独立的搜索中 spinner 帧。
- 设置页 / 源管理：添加表单、源类型列表、键盘输入可见、编辑表单预填与保存、
  源上下文菜单（编辑 / 重新连接 / 删除 / 取消）、切换源对话框均正常。
- 详情页：播放 / 收藏 / 标记已看动作行与播放源行正常；收藏与标记已看都是
  两态切换（标记已看双向验证，源卡状态跟随）。演职人员行在所测条目上未渲染
  （fnos 刮削无 cast 数据），演职人员跳转本轮未验证。
- 播放页：保持常亮（SCREEN_BRIGHT WakeLock）生效；选集抽屉的季胶囊 / 剧集行 /
  正在播标记正常，换集重载正常；规格 chips（内核 / 解码 / 分辨率·帧率）与
  信息层正常。TV 播放页没有源卡与收藏入口——源卡是手机侧功能、收藏在 TV
  详情页，与代码结构一致。

A3 补测（4K HEVC 非 DV）：所测条目为「星球大战：幻境」某集（hevc
3840×2160 HDR10，dv_profile=0，fnos 直链）。结果：`hevc_mediacodec` 硬解初始化
失败（Both surface and native_window are NULL → MediaCodec failed to start →
vd Could not open codec），落软解；软解出画但帧率严重不足（渲染丢帧 2→41/12s），
mpv 报 Audio/Video desynchronisation 与持续音频 underrun；黑屏看门狗 8s 判
noVideo=true 盖解释层。结论：本设备不流畅可播 4K HEVC 非 DV，与「老设备降级」
的设计意图一致；矩阵行同步更新（§10.2）。

记录的问题（只记录，不修）：

1. TV 屏幕键盘无大写字母：含混合大小写凭据的源（本环境 fnos / Emby 的口令都
   含大写）在 TV 端输不进去，添加表单对这类源实际不可用。
2. 黑屏看门狗 mpv 分支按「4K + 软解 = noVideo」判定：本设备软解 4K 实际出画
   （只是不流畅），解释层「解码器显示不了画面」与事实不符；且解释文案硬编码
   「Dolby Vision P5 4K 碟」，所测片源是 HDR10 非 DV，文案与片源不符。
3. 拼音词典覆盖有限：任意片名（非词典词）没有候选，中文输入只覆盖词典词；
   候选层机制本身正常。
4. 抽屉焦点起始位置偶发不一致（多数落首页、偶尔落其它项），且开抽屉后第一个
   方向键偶发被吞；影响小，导航仍可完成。

### 10.5 IPTV 直播：订阅 / 频道列表 / 直链播放（2026-12-16）

直播入口在抽屉「直播」。页头为订阅名 + 当前频道数，动作行是搜索 / 仅收藏 /
订阅 / 添加订阅，下面分组 chips 行（全部 + 各分组带计数），主体是频道
LazyColumn，进页首焦点落列表第一行。

订阅表单（与手机侧 IptvEditSheet 同源口径）：

- 字段：配置链接（必填）、配置名称、节目单地址、User-Agent、Referer、代理；
  开关为 Headers 应用于频道源、自动刷新、隐藏节目预览 / 隐藏延迟 / 隐藏台标 /
  隐藏分组。多行自定义 Header 首期不做。
- 校验：链接 trim 后非空且 http(s) 前缀，报错就地展示（「请填写配置链接。」
  「配置链接必须是 HTTP(S) 地址。」）；名称 / 链接 / 节目单 / UA / Referer /
  代理保存时一律 trim；id、频道缓存等表单不碰的字段原样保留。
- 键盘：配置名称开拼音候选层（要能输中文），其余字段开符号层（地址要打得
  出 `. : /`）。
- 刷新间隔九档（同手机侧）：15 / 30 / 60 / 180 / 360 / 720 / 1440 / 2880 /
  10080 分钟，即 15 分钟 – 7 天；文案整天优先、再小时、否则分钟。默认自动
  刷新开、1440 分钟。
- 保存语义：「仅保存」与「保存并刷新」两个动作。仅保存保留现有频道列表；
  保存抛错时弹层留在原处展示报错。

频道行：台标（hideLogo 关）/ 频道号 / 名称 / 分组标签（hideGroups 关）/ EPG
预览行「正在播：标题 起-止」（hidePreview 关）/ 延迟值（hideLatency 关；
hidePreview 开时预览与延迟一起隐藏）/ 收藏星（只读展示）。EPG 与延迟按订阅
批量拉（前 50），换订阅才重取、切分组不重取。收藏操作在行上按 MENU（两态
切换）；仅收藏、分组 chips 与搜索是叠加过滤，搜索确认后页头追加「· 搜索
「query」」。搜索弹层走屏幕键盘（与其它输入框同一键盘层）。

直链播放：行 OK 经核心解析起播计划（直链 + Headers + 代理），以 `--es
live_url …` 拉起播放页的直播直链分支（同手机 extras 约定，不经媒体库：无
详情 / 选集 / 续播 / DV 探测），引擎固定 MPV、startMs=0、allowSelfSigned。
直播键位口径：OK 播放暂停，播放失败盖失败层（OK 重试 · BACK 退出）；←→
seek 禁用（无时长语义，控制条也不出 seek 胶囊）；↑ 音轨循环 / 收起轨道面板
（直播无选集）；↓ 进控制条（条内再按不开选集抽屉）；MENU 信息层（内核 /
视频 / 音轨 / 字幕摘要）；BACK 停播退出，焦点回列表所播行。

订阅管理弹层：订阅卡 = 名称 + 打码地址、使用中勾或「使用」按钮、摘要标签
（自动刷新档位、EPG、频道数、分组数、收藏数）、最近刷新时间与最近错误；
动作行刷新 / 编辑 / 删除。删除带确认弹层（初始焦点落取消）。「默认节目单」
设置行在订阅与源文件都没填节目单地址时生效（全局 EPG），OK 进输入弹层。
BACK 分层：本弹层先收，内层删除确认 / 默认节目单输入各自再先收一层。动作
执行完页面重载数据、弹层留场。

实测（2026-12-16）：HBY 5502（API 28/arm64）全链路——抽屉进直播页、本地
种子订阅（自动刷新关、频道与 EPG 缓存全本地）、EPG 预览行、分组 chips、仅
收藏、行 MENU 收藏、订阅管理弹层、行 OK 起播（DPAD_CENTER 真机键路径）、出
帧与进度走动、OK 暂停/恢复（pos 停 / 续）、←→ 不 seek（pos 线性推进）、MENU
信息层、BACK 回列表焦点归位所播行。播放失败兜底为失败层（OK 重试 · BACK
退出），只记录。模拟器 5000 频道压测种子（5 分组 × 1000）：首屏渲染、连续
滚动焦点跟随、分组过滤（中央 1000）、搜索收窄（「0001」命中 1 条）均正常，
logcat 无 ANR；模拟器软件渲染环境偶发 700–1000ms Davey，未感知卡顿。

### 10.6 首页回顶修复：胶囊悬浮 Hero 顶上、随内容滚动（2026-12-18）

问题：首页「当前源」胶囊回顶通路没接上：焦点往卡片行下去之后焦点和页面都
回不到最上面，Hero 只能看一部分。方案：胶囊与 Hero 信息区同层——悬浮盖在
Hero 图左上（位在最顶上）、随内容一起滚动，不再是钉在视口的覆盖兄弟节点。

结构（TvHome.kt）：① Hero 与胶囊合进同一 Box（heroHeight 高），胶囊
align TopStart 盖在图上，属滚动内容子树；② 焦点 traversal 走默认搜索自然
上下往返（↑ 从播放钮回胶囊、↓ 进内容），撤掉此前的显式键路由 hack
（播放钮 onDpadUp / 胶囊 DOWN 路由）；③ 「焦点回顶 ⇒ 页面回顶」保留：焦点
落 Hero 动作钮或胶囊时 scrollState 复位回顶，回顶即 Hero 完整可见；④ 无源
引导态胶囊同口径悬浮顶部；有源无 Hero 态胶囊单独占顶部一条。无顶部遮罩
band。胶囊是单枚入口、没有并列源项，←→ 不动；OK 跳设置页媒体源区块，
行为不变。

验证（tv4k API 36 x86_64 模拟器）：首屏（胶囊悬浮 Hero 左上 + Hero 完整）、
下滚一段（胶囊随 Hero 滚出视口）、焦点回顶（↑ 回胶囊、焦点环落上、页面
回顶 Hero 完整）、胶囊 OK 跳设置页媒体源区块。:ui-tv 单测全绿（含胶囊
组合 + 回调用例），:app-tv 三 ABI debug 包构建通过（native 核心按当前
core/ 重编，版本串核验一致）。

### 10.7 播放打开过渡与缓冲状态（2026-12-19）

- 打开 / 切集不再停在独立连接文字页：手机 `PlayerLoadingScreen`、TV
  `TvPlaybackLoadingScreen` 直接渲染播放器壳（黑底 + 顶 / 底压暗；手机带
  片名与返回的顶栏），中间是带转圈动画的「正在加载…」胶囊（Canvas 轨道 +
  旋转弧，不依赖系统 ProgressView）。`PlaybackActivity` / `TvPlaybackRoute`
  对 `Load` 状态套 `Crossfade(tween(240))`，Loading → Ready 交叉淡入。
  手机 `onPlay` 增加第 4 参片名（详情页 / 观看页 → Intent `"title"`），
  打开阶段的壳顶栏就有标题；TV 媒体库条目片名未知时壳只留压暗 + 胶囊，
  片名随 Ready 页一起进来。（2026-12-26 注：两枚独立加载壳后续都已退役
  ——手机改播放页自身的准备态壳 `PlayerPreparingShell`（单屏状态机），
  TV 改播放屏自身的准备态（`TvPlaybackScreen` 的 `preparing`），加载
  一律在播放界面内显示，见 §10.12；本条其余口径不变。）
- 播放页起播加载：引擎 `PlaybackState.started`（Media3 `STATE_READY` / mpv
  播放位置开始推进）锁存进 `PlayerPlaybackState` / `TvPlaybackState`。手机
  `startupLoading`、TV `loadingNow` 在内核未起播且时长未知（或重试缓冲中）
  时浮大胶囊「正在加载…」（2026-12-26 起 TV 文案统一为全程「正在加载…」，
  见 §10.12）；直播等无时长流起播后靠 `started`
  收起，不会永驻加载层。两者都暂停 3 / 4.5 秒自动隐藏计时，起播后才开始
  正常隐藏倒计时。（2026-12-27 注：TV 侧起播加载已去掉胶囊背景——准备态与起播
  连接期只浮「正在加载…」文字提示（转圈 + 文字），黑底 / 画面直接可见；
  追加澄清后播放中「正在缓冲…」也改同一无背景形态，手机端不变，见 §10.14。）
- 播放中缓冲：引擎 `PlaybackState.buffering` 打通（mpv `paused-for-cache`、
  Media3 `STATE_BUFFERING && playWhenReady` → `PlayerPlaybackState` /
  `TvPlaybackState`），会话初始 `buffering = true`；暂停态不算缓冲。手机 /
  TV 都延迟 260ms 才浮小胶囊「正在缓冲…」（短闪不弹，手机面板 / 菜单开着
  时不盖），180ms 淡入 / 240–260ms 淡出，不盖画面与控制层。
- 审计补齐（2026-12-19）：换集 Crossfade 新旧播放层重叠时按会话身份保护
  Surface detach / 常亮标志 / 会话引用，旧层 dispose 不误清新会话；换集先
  立即关旧会话；手机 `produceState` 换键先清回 Loading；TV 媒体库加载失败
  OK / 播放键可重试（`ui.retryLoad` + `loadAttempt`）；内核切换等新内核
  `started` 后再收「正在切换内核…」，同片长不再误超时回滚。

### 10.8 TV 端 HDR / DV / 音频直通补齐（2026-12-19）

目标：TV 端按设备能力直通/降级 HDR10、HLG、Dolby Vision 与压缩音频，UI 显示内核
实际输出而不是文件声称格式。

- **`:player` 纯策略**（JVM 单测钉住）：
  - `HdrOutputPolicy`：显示端声明 HDR10 / HLG 即直出；`typesKnown` 区分「探测成功
    但显示端明确不支持任何 HDR」与「API 23 / 探测失败拿不到类型」，后者退回峰值
    ≥ 1000 nit；`hdrEnabled=false` 强制 SDR；DV P5 恒 SDR；DV P7 / P8 在 HDR10 显示端
    按 HDR10 直出，否则 SDR。`outputLabel` 由实际 gamma + `target-colorspace-hint`
    生成 `HDR10` / `HLG` / `DV P8 → HDR10` / `DV P5 → SDR` / `HDR10 → SDR` / `SDR`。
    （2026-12-25 更新：in-band RPU 已按 PTS 注入硬解帧，DV P7 / P8 改为一律
    SDR tone-map，无 HDR10 直出分支，标签 `DV Px → SDR`。）
  - `AudioPassthrough.mpvSpdif`：关闭返回空；设备声明了直通编码就取交集
    （`ac3` / `eac3`（含 JOC）/ `dts` / `dts-hd` / `truehd`）；设备未声明任何直通
    编码时返回全量 `ac3,eac3,dts,dts-hd,truehd` 尽力尝试，mpv 不支持时自动回落解码。
  - `DisplayHdrProbe`：API 24 守卫读 `Display.hdrCapabilities`（类型 + 峰值）并扫
    `MediaCodecList` 的 `video/dolby-vision`（硬件解码器优先，排除别名）
    `CodecProfileLevel.DolbyVisionProfile*` 归并出解码器覆盖的 DV profile 集合
    （`dvDecoderProfiles`；`dvProfileOf` 按 AOSP `Utils.cpp` / `Codec2Mapper` /
    Media3 `MediaCodecUtil.dolbyVisionStringToProfile` 官方表：DvheDtr=P4、
    DvheStn=P5、DvheDth=P6、DvheDtb=P7、DvheSt=P8、DvavSe=P9、Dvav110=P10，
    老旧 dvhe.der/den/dvav.per/pen 返回 null，单测钉住）；`typesKnown` 明确探测
    结果；`AudioOutputProbe` 读全部输出设备的 `AudioDeviceInfo.getEncodings()`
    （`ENCODING_DOLBY_TRUEHD` / `E_AC3_JOC` / `AC4` 按 API 25 / 28 守卫）。
  - `TvRoutePolicy`：见 §3.2（含「HDR 直出」开关参与路由与 Media3 标签口径）。
- **引擎**：
  - `PlayerEngine.OutputInfo(video, audio)` + `outputInfo()`；`MpvPlayer` 新增
    `displayHdrTypes` / `hdrPassthroughEnabled` / `setAudioPassthrough()`，输出标签
    用 `video-params/gamma` + `target-colorspace-hint` + `audio-out-params/format`
    （`spdif-*` 判真直通）+ `audio-codec-name`；`load()` 重置片源状态后会重新应用
    起播前探测到的 DV profile（重试路径同样保留）。`applyDolbyVisionRendering` /
    `maybeDecideHdrOutput` / `preDecideHdrOutput` 统一走 `HdrOutputPolicy`。
  - `Media3Player` 新增 `audioPassthrough` / `enableTunneling` / `handleAudioFocus` /
    `hdrPassthrough` 参数与 `DecodeOnlyAudioSink` 包装、解码器回退、`outputInfo()`
    推断（DV 片按显示端 `canOutputDv(profile)`（`dvCapable` + 解码器 profile 覆盖）、
    `hdrPassthrough` 与 codec profile 回报 `DV P5 直出` / `DV P5 → 只播 BL` /
    `DV P5 → SDR`，不把文件声称的 Dolby Vision 当实际输出）。
- **TV 会话 / UI**：`PlaybackPrefs` 新增 `hdrPassthrough` / `audioPassthrough`
  （默认均开）；`TvPlaybackSession` 读偏好与探测结果设置 mpv / Media3，状态按 1s
  节流补 `outputVideo` / `outputAudio`，Media3 失败时回调播放页回退 mpv 一次；
  `TvPlaybackActivity` 接 `TvRoutePolicy` 与 `hdrPassthrough` 路由；
  播放页规格行优先显示实际输出，信息层加「音频输出」行；`TvSpec` 拆出 `degradation`
  （降级，信息层「降级」行 / 规格 chip）与 `note`（非降级说明，信息层「说明」行 /
  规格 chip），原盘说明与软件解码重试提示归「说明」，代理降级与 Media3 回退归
  「降级」；黑屏解释兼容 `DV` / `Dolby Vision` 标签；设置页播放组在 HDR10+ 之后
  加「HDR 直出」「音频直通」两开关。
- **验证**：`:player:testDebugUnitTest`（新增 `HdrOutputPolicyTest` /
  `AudioPassthroughTest` / `TvRoutePolicyTest`）、`:ui-tv` 设置 / 播放文本单测通过；
  `:player` / `:player-mpv` / `:player-media3` 编译通过。**未在真机 TV 盒子 +
  HDR 电视 + AVR 上验证实际 HDMI 直通 / DV 元数据 / 音频直通**（本机无设备且无
  native `.so` 产物），直通失败均由内核回落解码，实际状态以播放页输出标签为准。

### 10.9 Media3 FFmpeg 音频解码扩展（2026-12-20）

- **根因**：设备在 HDMI Decode 模式下 EDID 只声明 PCM，`/vendor/etc/media_codecs_google_audio.xml`
  只有 mp3 / aac / amr / g711 / vorbis / opus / raw / flac，没有 AC3 / EAC3 / DTS /
  TrueHD 解码器。Media3 直通创建 AC3 AudioTrack 失败；`DecodeOnlyAudioSink` 强制解码
  也因 MediaCodec 无解码器而失败 → MKV（如大话西游）AC3 无声。飞牛 TV（`com.trim.tv`）
  有声是因为它自带 ijkplayer + FFmpeg 5.1（`--enable-decoder='ac3*' --enable-decoder='eac3*'
  --enable-decoder=dca --enable-decoder=truehd`）软解成 PCM 输出，不依赖设备解码器。
- **方案（用户选定）**：给 Media3 接 `androidx.media3.decoder.ffmpeg`（`FfmpegAudioRenderer`），
  只解码 AC3 / EAC3 / DTS / TrueHD 等 → PCM；视频继续走 Media3 `OMX.rk.*` 硬解。
  Media3 的 `libraries/decoder_ffmpeg` 不在 Maven 上，仓库不自带 FFmpeg，故新增模块
  `apps/android/player-media3-ffmpeg`：
  - `src/main/java/androidx/media3/decoder/ffmpeg/*.java`：上游 Media3 1.11.1 的
    `FfmpegAudioRenderer` / `FfmpegAudioDecoder` / `FfmpegLibrary` / `FfmpegDecoderException`
    （Apache-2.0，保留版权头）；
  - `src/main/jni/ffmpeg_jni.cc`、`CMakeLists.txt`：JNI 与 CMake，按 ABI 链接
    `libavutil.a` / `libswresample.a` / `libavcodec.a`（`ffmpeg/android-libs/<abi>/`）与
    FFmpeg 头文件（`ffmpeg/include/`）产出 `libffmpegJNI.so`；两者都**不进仓库**
    （`.gitignore` 忽略 `apps/android/player-media3-ffmpeg/src/main/jni/ffmpeg/`）。
  - `:player-media3-ffmpeg/build.gradle.kts`：只有 `src/main/jni/ffmpeg` 存在时才启用
    CMake（本机没编 ffmpeg 时仍可配置/单测，APK 里不带 `libffmpegJNI.so`）。
  - `Media3Player`：`renderersFactory` 在 `FfmpegLibrary.isAvailable()` 为 true 时设
    `setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)`，MediaCodec 不支持的音频
    自动回落到 `FfmpegAudioRenderer`；`FfmpegLibrary` 加载失败时返回 false，行为不变。
- **构建脚本**：`scripts/android/build-ffmpeg-audio.sh`（Linux / macOS，CI 用）：
  - 拉 FFmpeg `release/6.0` 源码包（`FFMPEG_VERSION` / `FFMPEG_URL` / `DVPLAYER_GH_PROXY` 可覆盖；
    残包自动重下）；
  - 用 NDK clang 交叉编译，`--disable-everything` 只开 `avutil` / `swresample` / `avcodec`
    与音频解码器（`FFMPEG_AUDIO_DECODERS` 默认 `ac3,eac3,dca,mlp,truehd,alac,mp3,amrnb,amrwb,pcm_mulaw,pcm_alaw`），
    产物统一落 `build/android-ffmpeg/out/<abi>/` 与 `build/android-ffmpeg/out/include/`；
  - `--stage` 把产物拷到模块 `src/main/jni/ffmpeg/`（`android-libs/<abi>/` + `include/`）；
  - `ABIS` 默认 `arm64-v8a armeabi-v7a`；`--clean` 清源码与产物。
- **CI**：`.github/workflows/android.yml` 的 `apk` / `release` job 在 Gradle 之前加
  `ffmpeg-cache`（`build/android-ffmpeg`，key 含脚本与 `ffmpeg_jni.cc` / `CMakeLists.txt`
  的 hash）与「编译或还原 FFmpeg 音频解码静态库」步骤：缓存未命中跑脚本 `--stage`，命中则
  从 `build/android-ffmpeg/out/` 拷进模块目录；之后 Gradle 打 APK 时 CMake 自动编出
  `libffmpegJNI.so`（`check-apk.sh` 对 `lib/**/*.so` 的 16KB ELF 对齐校验自动覆盖）。
- **mpv 硬解（SY900Pro / RK3528 / Mali-450，2026-12-20 真机结论）**：`hwdec=mediacodec,auto-safe`
  （aimagereader，非 copy）解码成功（`file loaded: vo=libmpv hwdec=mediacodec pixfmt=mediacodec`，
  OMX `OMX.rk.video_decoder.*` 出帧，无旧栈溢出崩溃），但 1080p 以上渲染链路受 Mali-450 限制：
  - 默认 AFBC（`omx_fbc_disable` 空/0）：OMX 输出 0x1a / 0x1b → `libGLES_mali.so` 映射成
    `dummy_mali_image` → 黑屏（10-bit 时 pos 卡 0ms）。
  - `omx_fbc_disable=1`（linear 0x15 / 0x17）：8-bit 1080p 渲染丢帧 0；4K H.264 出画但丢帧
    ~50%（Mali-450 dumb mode 4K→1080p 缩放慢）；10-bit（HEVC Main10 的 `nv12_10`）仍 dummy →
    黑屏。试过 `vendor.use_mpp_mode=1` + `vendor.omx.vpu.switch=mpp` 重启 mediacodec 仍输出
    0x17，无解（属性已还原）。
  - `omx_fbc_disable` 是系统属性：本机（SELinux Permissive、userdebug）普通 app 进程可
    `setprop` 且动态生效、无需重启 media.codec；enforcing 设备上可能被拒。
- **vo=mediacodec_embed 原型（2026-12-20，用户选定方向，待真机验证）**：让 mpv 的 MediaCodec
  直接输出到 Surface（SurfaceFlinger/HWC 合成），不经 EGL / GPU，规避 Mali 的 AFBC 黑屏、
  4K 缩放丢帧与 10-bit `nv12_10` 问题。改动：
  - `mpv_gl.cpp`：`MpvNative.create(verbose, embed)`；embed 模式下 `attach` 取 `NewGlobalRef(jsurface)`
    把 Java Surface 引用值作为 `wid`（ffmpeg 的 MediaCodec 用 `ANativeWindow_fromSurface` 取窗，
    不是 `ANativeWindow*`），渲染线程先设 `wid` 再设 `vo=mediacodec_embed`、`hwdec=mediacodec`
    （不用 auto-safe：它会把 `mediacodec-copy` 当白名单候选，RK 上必崩），不建
    `mpv_render_context` / EGL，直接以 `gl_ready` 表示 VO 就绪；`detach`/析构先切回
    `vo=libmpv` 再清 `wid=0`、释放 Surface 全局引用。`pending_generation` 记录最新
    attach 的世代，`file_generation <= ready_generation` 的文件在新 VO 就绪后加载，
    就绪后再 `play` 直接加载不留 pending；detach 保留暂存文件，Surface 重建后由
    下一次 attach 加载。
  - `MpvPlayer(verbose, embed)`：`setAspect` 改用 `video-zoom`（embed VO 忽略
    keepaspect/panscan/aspect-override）；原型阶段 `outputInfo()` 返回 null，
    2026-12-21 已改为回报实际视频 / 音频标签（见 §3.2）；外挂字幕不加载；
    `load()` 恢复 hwdec 用 `mediacodec`。
  - `TvPlaybackSession`：构造参数 `mpvEmbed`（原型阶段默认 false，路由尚未改）；
    原型阶段的 `debug.dvplayer.mpv_embed` 调试开关与 `live_embed` intent 已随正式
    路由接入移除（见 §10.9.1）；embed 下字幕轨切换跳过（embed VO 不渲染字幕 / OSD）。
  - 局限：embed VO 不渲染 OSD / 字幕（内嵌 ASS/SRT/PGS、外挂、`selectTrack(SUB)` 都画不出）；
    HDR dataspace / 静态元数据 / tone mapping / `target-colorspace-hint` / DV 整形都不经 mpv；
    `video-params/*`、`vo-configured`、`width/height` 等属性仍可用。
  - 真机结果（2026-12-20 晚）：embed VO 链路本身已打通——`embed VO 启用：wid=… vo=mediacodec_embed
    hwdec=mediacodec（ok=1）`、`file loaded: vo=mediacodec_embed hwdec=mediacodec`，OMX
    `OMX.rk.video_decoder.avc/hevc` 出帧，pos 正常推进（含 10-bit HEVC Main10），渲染丢帧 0；
    4K 时 HWC 拿到 `3840x2176 NV12 afbcd=1`（8-bit）/ `1920x1088 0x1b`（10-bit）的 buffer，
    数据经 MediaCodec 直接送到 Surface 了（Mali 的 dummy_device_error 只是 UI 层 EGL 映射错误，与 embed 播放无关）。**但 `screencap` 仍是纯黑 PNG（1920x1080 全 0）**：本机 HWC/DRM 的
    NV12 硬件层不走 GPU 合成，screencap 读的是 GPU 合成结果，抓不到视频画面——等于没法用截图判
    有画/无画，需要看实体屏幕；但 pos 推进、介质切换（更换文件）能验证解码+显示链活着。
  - （注：`file loaded: vo=mediacodec_embed hwdec=? pixfmt=? ...` 里 hwdec=? 出现在冷启动第一次
    加载，`hwdec-current` 此时未就绪，随后 5s 状态行 `hwdec mediacodec · 3840x2160` 正常。）
  - 验证方式：`:app-tv:assembleDebug` 后 `adb install -r`，`live_url` 测 4K H.264
    (`7d458944c942401b852122a2cab4f1f4`)、10-bit HEVC (`d166790b67db48119c5aa8276d2a60a4`)、
    1080p，`screencap` 核对画面非黑，logcat `DvMpv` 看 `embed VO 启用` / `file loaded:
    vo=mediacodec_embed hwdec=mediacodec` / pos 推进 / 渲染丢帧。
- **验证**：`MatroskaProbeTest` 修正测试里 3 字节 vint 首字节（`0x20 | …`）后
  `:player:testDebugUnitTest` 通过；`:app-tv:testDebugUnitTest` 通过；`:app-tv:assembleDebug`
  与 `:app-tv:lintDebug`（NewApi=0）通过。**待真机验证**：CI 编出带 `libffmpegJNI.so` 的
  APK 后，大话西游 AC3 出声、快进不回片头，Slow Travel 4K H.264 与生生不息 4K HEVC 仍走
  Media3 硬解。

#### 10.9.1 新路由真机验证 + embed 音频 + 设置页焦点（2026-12-21）

- **新路由（§3.2）真机**：大话西游 HEVC 10-bit MKV
  （`s-c9eeaa65:5d74b43297354262b7ec1a8f2de06c29`，`cues=false`）`AUTO` 路由到
  `MPV` / `MPV_EMBED`（日志 `pref=AUTO engine=MPV ... matroska=true，cues=false，embed=true，soft=false`
  / `MKV 无索引 → mpv 硬解`）：pos 正常推进、丢帧 0、快进 3 次（586s→618s）
  不回片头；10-bit HEVC（Main10）也正常推进（embed 直出不渲染字幕 / OSD，见 §10.9.3）。
  手动 `MEDIA3` 时对该无索引 MKV 退回 mpv（实测 Media3 播 MKV 快进仍回片头 pos 0，
  故手动 MEDIA3 对 `media3Seekable=false` 也走 mpv 并写 `MKV 无索引 → mpv 硬解
  （seek 可靠）`）。
- **embed 音频**：`TvPlaybackSession` 以 `deviceReportsPassthrough =
  audioEncodings.isNotEmpty()` 决定是否启用直通：设备只声明 PCM 时
  `engine.setAudioPassthrough(enabled = prefs.audioPassthrough && deviceReportsPassthrough)`
  并打 `Log.w`；native `mpv_gl.cpp` 在 `embed != JNI_FALSE` 时
  `set_option(p->mpv, "ao", "audiotrack")`。真机验证：`ao=audiotrack`、`Standby: no`、
  `HAL format: 0x1 (PCM_16_BIT)`、信号功率约 -52dB、AudioTrack 活跃（此前
  `audio-spdif` 被回落软解导致的 `AudioOut_D standby / numTracks=0` 无声消失）。
  `MpvPlayer.load()` 临时的 `load: ao=...` 诊断日志已删。
- **设置页「解码方式」选完焦点归还**：`TvPickerFocus` + `FocusRequester` 恢复
  焦点到触发行（解码方式 / 缓存时长 / 播放缓冲）；`TvSettingRow` 的
  `Modifier.focusRequester` 放回 `clickable` 之前。调试日志已清理；`restore()`
  改为 `suspend`，由 `LaunchedEffect(picker != null)` 的组合协程调用（不再自建
  `CoroutineScope` / `SupervisorJob`，页面离开自动取消；规避独立 scope 调
  `withFrameNanos` 抛 `DiagnosticCoroutineContextException` 的崩溃）。**真机焦点
  恢复待无触摸模式复测**：此前脚本用 `input tap` 打开/选择弹层会进入触摸模式，
  `clickable` 行在触摸模式不可聚焦导致 `requestFocus` 落空（遥控器 DPAD 操作不会
  进入触摸模式）；设备暂时不可达，待真机用 DPAD 复测选完回到「解码方式」行、
  `DPAD_DOWN` 到「缓存时长」以及 `dv_playback.xml` 的 `decode_preference`。
- 原型调试开关 `debug.dvplayer.mpv_embed`（SystemProperties）与 `--ez live_embed` 已随 embed 正式进路由一并移除（`live_url` 直链固定 mpv GL，媒体库按 `DecodeMode` 决定 embed）。
- **单测 / lint**：`:player:testDebugUnitTest`（含修正手动 `MEDIA3` 对无索引 MKV
  退回 mpv 的断言）、`:data:testDebugUnitTest`、`:app-tv:testDebugUnitTest`、
  `:app-tv:lintDebug`（0 errors / 11 warnings，NewApi=0）、`:app-tv:assembleDebug`
  通过；`:ui-tv:testDebugUnitTest` 中仅 `TvSourceFormTest` 两条本地目录校验用例
  因 Windows 临时目录是 `C:\...`（`checkLocalDir` 要求绝对路径以 `/` 开头）失败，
  与本次改动无关（Linux/macOS 通过），`TvSettingsUiTest` 等其余用例通过。
- **审查反馈修正（2026-12-21，未提交）**：
  - 路由：编码未知（本地源 `media_info` 无视频编码）或平台硬解集合为空（探测失败）
    不再被当成「无硬解」强制软解，按硬解起播；`routed` 死参数 / `EngineRouter`
    残留调用删除；`hdrEnabled` 与 `hdr10PlusToMedia3` 真正参与自动路由（关闭时
    非 DV 留 mpv，关闭 HDR 直出时禁用 embed 并一律留 mpv 做 SDR）；手动各档
    `mode` / `note` / `degradation` 与实际一致（`MPV_GL` 软解写原因、`MPV_EMBED`
    无能力或 HDR 关闭回退 GL、`MEDIA3` 缺索引 MKV 退回 mpv 并区分硬 / 软）；
  - `MatroskaProbe`：`Info.isMatroska` 改 `Boolean?`，读失败 / 超时 / HTTP 非
    200/206 / 头部不足返回 `null`（未知，保守按 mpv 优先），仅明确非 EBML 为
    `false`；`scanCues` 按 Media3 口径只在完整 SeekHead 无 Cues 或首个 Cluster 前
    无 SeekHead 时返回 `false`，头部截断 / 结构读不动返回 `null`；
  - `ReadyPlayback` 将路由软解（`MPV_SOFT` 或 stall 软解重试）同步到
    `ui.softwareDecode`；embed 会话 `decodeSwitchable=false`、`setSoftwareDecode`
    拒绝热切；embed 下 `spec.dynamicRange` 不再回退到片源声称的 `Dolby Vision`；
    `MpvPlayer.outputInfo()` 在 embed 下回报真实视频 / 音频标签；
  - `mpv_gl.cpp`：修复 embed `play()` 就绪后留下 pending 导致二次 `loadfile`
    回片头；GL `install_window` 就绪时同步 `ready_generation` 并保护读写；
    `render_loop` detach + 新 Surface 同次唤醒先 disable 再 enable；`detach` 清理
    未接管的 `pending_surface`，保留 `pending_file` 供再次 attach 时加载；
    `MPV_EVENT_COMMAND_REPLY` 按 `ev->error` 判错，
    `run_cmd_on_core` 返回真实成败；`enable_embed_vo` 失败回滚不置就绪态；
    `disable_embed_vo` 清 `ready_generation`；
  - 单测：`TvRoutePolicyTest` / `MatroskaProbeTest` 覆盖上述新口径；
    `:player:testDebugUnitTest` / `:data:testDebugUnitTest` /
    `:app-tv:testDebugUnitTest` / `:app-tv:lintDebug`（NewApi=0）/
    `:app-tv:assembleDebug` 通过，`:ui-tv:testDebugUnitTest` 仅上述两条既有
    Windows 路径用例失败。真机不可达，native 重编译与真机复测待设备恢复。

#### 10.9.2 TV 画面比例 + 面板 ↑ + Media3 字幕 / 比例（2026-12-26）

- **画面比例（`MPV_EMBED` 路由）**：`vo=mediacodec_embed`
  的 MediaCodec 帧铺满 Surface，不做 VO 缩放；壳层在 `ReadyPlayback` 里按
  `embedAspectRatio(ui.aspectMode, state.videoAspect)`（`""`=片源比例（含 PAR/旋转），
  `"16:9"` / `"4:3"` 固定比例，`"fill"` 整屏）给 `SurfaceView` 定尺寸并居中，多出的区域
  露出窗口黑底。`MpvPlayer.setAspect` 在 embed 下直接返回。真机（沙丘2 `1920x804`）：
  适应 holder `0,138-1920,942`；4:3 `1440x1080`、16:9/fill `1920x1080`，SurfaceView
  实例不变、丢帧 0。（2026-12-26 后带字幕且有 Cues 的 MKV 在 AUTO 下改交 Media3，见下条；
  《沙丘2》现默认 Media3，embed 画面比例仍用于无字幕 / 无索引 MKV 与手动 `MPV_EMBED`。）
- **Media3 画面比例（2026-12-26）**：`Media3Player` 不再用 `setVideoSurfaceView`
  （它走缩放器的缩放路径，SurfaceView 缩到 4:3 也只会等比适配 / 裁切画面，
  不会拉伸）；`attach(surface, w, h)` 直接 `player.setVideoSurface(surface)`——
  裸 Surface 路径没有缩放器，`setVideoScalingMode` 不参与缩放（手机侧实证：
  五档比例选项渲染相同，见 §7.9.15）；壳层对 `embed || actualEngineId == MEDIA3`
  统一按 `embedAspectRatio` 缩 `SurfaceView` 即可强制 16:9 / 4:3 / 拉伸填满
  （手机壳层已补同一层，见 §7.9.15）。
  `onVideoSizeChanged` 用 `media3VideoAspect`（含 PAR / 旋转）上报
  `PlaybackState.videoAspect`；`load()` 重置缓存比例并强制下一轮轮询重报 State/Tracks。
- **Media3 字幕（AUTO 路由）**：MKV 带字幕（内嵌 / 外挂）且 `cues=true` → Media3
  （§3.2 例外），解决 embed 下选字幕无反应；无字幕 / 无索引 MKV 仍留 mpv embed。
  首次 Tracks 到达时 Media3 按 `resolveAutoSubtitle` 强制选默认字幕（覆盖容器默认，
  除非已手动设过 `subtitlePreference`）；轨道表为空时不提前消费 `autoSubtitleApplied`。
  `selectTrack(SUB, "no")` → `setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)`，选具体轨
  恢复启用并 `setOverrideForType`。`applyPlaybackPreferences` 支持 Media3（倍速 / 比例 /
  轨恢复）。`TrackLabels` 识别标题 `CHS` / `CHT` token，`subtitleLabel` 显示
  `中文 · 简体[ + 英语]` / `中文 · 繁体[ + 英语]`；`resolveAutoSubtitle` 优先纯简体
  （非双语）轨，沙丘2 默认落到 `CHS`。
- 单测：`Media3VideoAspectTest`、`TvRoutePolicyTest`（新增 MKV 字幕 → Media3 / 无索引
  仍 mpv）、`TvAutoSubtitleTest`（Dune CHS 优先）、`TrackLabelsTest`（CHS/CHT）、
  `TvPlaybackActivityTest`（`embedAspectRatio`）、`TvKeyRoutingTest` / 面板 ↑。
- **Media3 无声（2026-12-26，本机 debug 打包）**：`app-tv-armeabi-v7a-debug.apk`
  必须带上 `player-media3-ffmpeg/src/main/jniLibs/<abi>/libffmpegJNI.so`（该目录本机不
  入库，打包前从 CI 产物拷进、打完删）。缺这库时 `FfmpegLibrary.isAvailable()` 为
  false、`FfmpegAudioRenderer` 不注册，沙丘2 的 EAC3 在本机（无 EAC3/AC3 解码器、
  EDID 只报 PCM）无声，日志 `LibraryLoader: Failed to load [ffmpegJNI]`。补齐后
  启动日志 `DefaultRenderersFactory: Loaded FfmpegAudioRenderer.`，AudioFlinger
  `Standby: no` 且信号功率约 -45dB，声音正常。`Media3Player` 构造时打一条
  `音频渲染：ffmpegJNI=..` 便于排查。

#### 10.9.3 MPV 10-bit 限制、内核切换 handoff 与 GL→embed 竞态修复（2026-12-26）

- **设备口径**：RK3528 / Mali-450 / GL ES 2.0（Android 9，TV 端 1920x1080）。
  8-bit H.264 MPV GL 硬解正常出画（`file loaded: vo=libmpv hwdec=mediacodec`）；
  10-bit HEVC《沙丘2》MPV GL 硬解纯黑（`mpv_render_context_create(gpu-next)` 需
  GL 3 → 回退旧 `gpu` / libmpv dumb mode，无法导入 10-bit 硬解帧），mpv 软解
  约 0.58x 实时不可用。
- **字幕能力与 8-bit / 10-bit 的关系（答疑口径）**：
  - 《大河恋》内嵌英文字幕是文本字幕，MPV 走 libass 正常显示；《沙丘2》MKV 的 5 条
    字幕全是 `S_HDMV/PGS`（`hdmv_pgs_subtitle`：`CHS&ENG` / `CHT&ENG` / `CHS` / `CHT` /
    `ENG`），是蓝光位图字幕。libass 不解析 PGS，mpv 通过内置 `pgssub` 解码 + OSD 渲染
    （实测日志有 `Using subtitle decoder pgssub`、`Reallocating OSD texture to 512x64`，
    即能加载并解出位图）；Media3 用 `PgsParser` 出位图 cue，由 `SubtitleView` 显示
    （实测 `onCues cue 1 位图 1 文本 0`）。
  - 因此「《沙丘2》不能走 MPV」的根因是 **10-bit HEVC 视频在这台 Mali-450 / GL ES 2.0
    设备上 MPV GL 黑屏、软解约 0.58x 实时不可用**，不是 10-bit 让字幕失效，也不是 MPV
    不认 PGS；换到支持 10-bit / GL ES 3 的设备时 MPV 的 libass / OSD 字幕渲染本身不受
    位深限制。
  - `vo=mediacodec_embed`（直链或 Media3 不可用时的硬解直出回退）完全不渲染任何字幕 /
    OSD（ASS / SRT / PGS 都不显示），与 8-bit / 10-bit 无关；播放页字幕面板顶部提示
    「embed 直出不渲染字幕」。
- **10-bit 产品策略**：`!glEs3Device && (sourceHighBitDepth || runtimeHighBitDepth)`
  时不给 MPV GL 起播：
  - 预判命中且 `media3FallbackUsable`（非原盘、无解密 / 音频直链 / 代理、非 DV）
    → 自动改用 Media3 硬解（`autoRenderNote` 写设置页底部 / 信息页「说明」）；
    Media3 不可用则自动改用 `mpv embed` 硬解直出（不渲染字幕）并提示。自动改过去的
    Media3 若起播失败（`engineFallback>0`），不会又自动改回 Media3，而是落 `mpv embed`
    兜底（不论是原路由 Media3 还是原路由 MPV 被 10-bit 策略改到 Media3）。
  - 用户从 Media3 手动切 MPV：目标是 MPV GL 时直接拦截保持 Media3，说明
    `10-bit 视频在此设备无法用 MPV GL 渲染，保持 Media3 硬解`；目标本身是合法 embed /
    软解（原路由 `MPV_EMBED` / `MPV_SOFT`、`fallbackToEmbed` 或 `mpvEmbedFallback`）时
    放行。
  - 运行期兜底：`TvPlaybackSession.maybeFallbackMpvRender()` 在硬解建立后发现
    `videoCodecProfile()` / 位深 / 像素格式 >8-bit，回调
    `onMpvRenderIncompatible(positionMs, handoffSnapshot())`；`ReadyPlayback`
    或自动改 Media3 续播（不回写 `kernelOverride`），或直接切 `mpv embed` 硬解直出，
    `DirectPlayback` / live 仍重建 `mpv embed` 会话。
- **内核切换与偏好 handoff**：设置页「播放」区顶部新增「内核」行
  （`kernelSwitchable` / `currentKernel` / `kernelBlockedNote`）；右侧显示当前内核名称
  徽标（`Media3` / `MPV`，不是开 / 关开关），副标题 `当前：X（OK 切到 Y）`；10-bit 被
  策略锁定时行内直接显示原因，OK 仍回调 `onSwitchKernel` 由上层弹 2.6s 居中提示
  （`TvPlaybackUi.showNotice` / `noticeHint`），不再静默。
  `TvPlaybackHandoff(speed, aspect, subtitleOff, subtitle identity, audio identity,
  externalSubtitleUrl)` 由旧会话 `handoffSnapshot()` 读取，新会话构造恢复 speed / aspect /
  subtitleOff / 外挂字幕直链（重新 `addSubtitle`），并在首次 Tracks 用 `matchedTrack`
  （index / language / title）匹配新引擎轨道 id；显式 handoff 存在时抑制自动默认字幕。
  Media3 只能在主线程操作。切到 MPV 统一走 GL（`embed=false`，保留 mpv 自己的字幕渲染：
  libass 文本 / PGS pgssub + OSD），仅原路由本就是 `mpv embed`（或 10-bit 失败 / 运行期
  回退到 embed 的合法路径）才 embed；`glEs3` 不再阻止 MPV GL（`mpv_gl.cpp` 只保留
  `gpu` 旧后端回退）。
- **GL→embed / 内核切换崩溃修复**：上述直链运行期回退后约 4s 发生 native
  SIGSEGV（tombstone：旧渲染线程 `draw_frame → eglSwapBuffers →
  __egl_platform_color_conversion_needed`，fault addr `0x2c`）。根因是会话 key
  变化时 `remember(session)` 立即移除旧 `SurfaceView`，旧 mpv GL 渲染线程卡在
  `eglSwapBuffers`，`destroy` 等 3s 超时后打印
  `destroy: 渲染线程 3s 未退出（内核活锁？），放弃 join，泄漏此播放器`，随后旧
  Surface 被销毁 / 复用导致驱动崩溃。修复：`TvPlaybackSession.closeAndThen`
  等旧内核（`engine.close()`、mpv 渲染线程退出）完成后再回主线程改状态重建会话，
  期间旧 SurfaceView 保持挂载；手动切内核与运行期回退均走该路径。修复后日志为
  `destroy: 等待渲染线程 → 渲染线程已退出 → 等待事件线程 → 释放 mpv → destroy: 完成`
  （约 145–330ms，无 3s 超时泄漏）。

#### 10.9.4 P7 双轨 MPV embed 死链与 Media3 缓冲 OOM 修复（2026-12-26，真机已复测）

样片：《歪心狼对阵 ACME》（DV P7 双轨 MKV，3840×2160，HEVC / matroska / cues /
subs），设备 RK3528 / Mali-450 / GL ES 2.0 / Android 9（Java 堆上限 256MB）。
本轮已连接真机 `192.168.2.19:5555` 实测，拿到完整 logcat 与 native trace。

- **P7 MPV_EMBED 死链根因（真机实测修正）**：
  - BL（3840×2160）MediaCodec 首帧已解（`omx_vdec: decode first frame out`）；
    EL（1920×1080）与 BL 共用同一个 Surface 配置硬解失败
    （`connect: already connected (cur=3 req=3)` /
    `configure failed err 0xffffffea` / `OMX.rk.video_decoder.hevc status =
    -542398533`）。
  - **旧假设被推翻**：原以为 `hwdec-software-fallback=no` 使 EL `force_eof` 后
    配对 filter 立即放行 BL。真机 trace 显示核心线程（Thread-9）阻塞在 BL 的
    `MediaCodec.dequeueOutputBuffer`（`ALooper::awaitResponse` 永挂），EL 的
    EOF **没有**到达 `f_enhancement_pair` 的 `pair_process`。BL 帧被 pair filter
    持有（`QUEUE_MAX=8`）+ `extra_hw_frames=8`，MediaCodec 输出 buffer 耗尽后
    `dequeueOutputBuffer` 在 OMX/Surface 路径同步等待不返回，核心线程停摆 →
    所有 `mpv_get_property` 在 `mp_dispatch_lock` 等待 → ANR / 黑屏。
  - **ANR 直接触发点**：`TvPlaybackActivity.LaunchedEffect` 在会话创建 2.5s 后
    于主线程调用 `reattachStalledSurfaceIfNeeded()`，其同步
    `MpvPlayer.getProperty("vo-configured")` 调用 `mpv_get_property` 永不返回。
  - 修复（ANR 路径，已实施）：
    1. `TvPlaybackSession` 增加 `detachedSinceAttach`：attach 复位、detach 置位；
       `reattachStalledSurfaceIfNeeded()` 经纯函数 `embedSurfaceReattachDue()` 判定，
       只有 embed + 有 Surface + 未配置 VO + attach 后确实 detach 过 + 距 attach
       ≥1.5s 才重挂，且重挂前消费该标志；慢起播不再触发重挂。
    2. `MpvPlayer` 增加 `cachedVoConfigured`（pollLoop 每 200ms 刷新）与
       `isVoConfigured()` 零锁读取；`reattachStalledSurfaceIfNeeded()` 改用缓存值，
       并加 `pollHeartbeatStalled` 闸门：内核活锁时跳过重挂（重挂也到不了内核），
       主线程不再同步调 `mpv_get_property`。
    3. `DvSupplement.embedDisablesSoftwareFallback(embed, profile)`：仅
       embed + P7 返回 true；`MpvPlayer` 据此设 `hwdec-software-fallback=no`。
       这是触发 mpv 层 `force_eof` 的前提，但单靠它不能让 pair filter 放行 BL，
       必须配合下面的 mpv 补丁。
  - **P7 embed 核心卡死根治（mpv 补丁 0002 + 0003，已推送 CI 重建并真机验证）**：
    - **0002（`0002-enhancement-pair-forced-eof-el.patch`）**：EL 硬解
      `avcodec_open2` 失败后，软解回退被禁使 `vd_lavc` 置 `force_eof=true` 但不
      return，软件 avctx 仍被打开并「成功」挂进 pair filter；EL 永不出帧且 EOF
      传不进 pair。补丁在 `mp_enhancement_pair_create` 的
      `mp_decoder_wrapper_reinit` 成功后查询 `VDCTRL_CHECK_FORCED_EOF`，若为
      true 则销毁刚建的 filter 返回 NULL，走现成 BL-only 路径（打 WARN
      `Enhancement-layer decoder unavailable (forced EOF); rendering base layer only.`）。
    - **0003（`0003-el-pair-idempotent-failure.patch`）**：0002 单独上线后实测
      不卡死但「画面一顿一顿」——`mp_output_chain_set_el_stream` 只在配对成功时
      记录 `p->el_sh`，失败时为 NULL，去重永不生效；`run_playloop` 每轮调
      `update_vo_chain_el_pair` 导致每 ~70ms 重建 EL MediaCodec（阻塞核心线程）
      并 `relink_filter_list`（实测累计 2600+ 次，BL 解码 0 丢帧但渲染每 5s 丢
      45–97 帧）。补丁改为无论成败都记录请求的 `el_sh`，同一指针直接返回。
    - **CI/构建注意**：libmpv 缓存 key 与 workflow `paths` 必须包含
      `patches/mpv/*.patch`（否则改补丁不触发 CI 或命中旧缓存）；本地 CMake
      `IMPORTED` 的 `libmpv.so` 来自
      `build/android-mpv/<ABI>/prefix/lib/libmpv.so`（优先级高于 jniLibs），
      替换预编译库必须替换该 prefix 路径并同步 jniLibs。
- **Media3 P7 播放 OOM 根因与修复**：
  - 手动切 Media3 时 `DolbyVisionFormats` 把 `dvhe.07.06` 归一化为
    `video/hevc`，`OMX.rk.video_decoder.hevc` 输出 3840×2160 10-bit PQ 首帧，
    位置正常推进（320s → 340s）；约 35s 后 `DefaultAllocator.allocate` OOM：
    `Failed to allocate a 65548 byte allocation ... max allowed footprint
    268435456`（Java 堆仅 256MB）。
  - `TvPlaybackSession` 与 `Media3Player` 默认都传 512MB `targetBufferBytes`；
    Media3 `DefaultLoadControl` 以 `totalBufferBytesAllocated >= targetBufferBytes`
    判断停载，`DefaultAllocator` 按 64KB 块分配、释放后保留在 `availableAllocations`
    直到 `trim()/reset()`，峰值接近 `targetBufferBytes`，远超 256MB 堆且无法触发
    `prioritizeTimeOverSizeThresholds` 的堆余量保护。
  - 修复：`CacheBudget.media3TargetBufferBytes(requestedBytes, maxHeapBytes)`
    按 `maxHeapBytes / 4` 封顶并夹到 `[1, Int.MAX_VALUE]`；`Media3Player` 用
    `Runtime.getRuntime().maxMemory()` 计算 `effectiveBufferBytes` 下发给
    `DefaultLoadControl` 并打日志（256MB 堆时 512MB → 64MB，约 10–17s 缓冲）。
- **单测**：`CacheBudgetTest`（256MB 堆封顶 64MB、大堆 / 极端值）、
  `DvSupplementTest`（仅 embed+P7 关闭软件回退）、
  `TvPlaybackResumeSeekTest`（慢起播未 detach 不重挂 / detach 后达标才重挂）；
  `:player:testDebugUnitTest`、`:player-media3:testDebugUnitTest`、
  `:app-tv:testDebugUnitTest` 全部通过。
- **真机验证（2026-12-26 16:29，仅 app 侧 ANR 修复、未上 mpv 补丁时）**：
  - P7 起播仍卡死（核心线程阻塞在 BL `dequeueOutputBuffer`），12s 后 stall 兜底
    触发软解重建。ANR 路径已封住（主线程不再同步 `getProperty`）。
  - 空 `audio-files` 已修（不再下发空字符串，消除 `Cannot open file ''` 日志）。
- **真机验证（2026-12-26 22:35，含 mpv 0002 + 0003 的 CI libmpv）**：
  - 路由 `MPV_EMBED`（`pref=AUTO`，`decode_preference=AUTO`），BL 硬解
    `OMX.hevc` 3840×2160（`hwdec mediacodec`）。
  - EL 硬解失败（`Could not open codec.` / `Software decoding fallback is disabled.`）
    后触发 0002 降级：`Enhancement-layer decoder unavailable (forced EOF);
    rendering base layer only.` **全程只出现 1 次**（`Failed to set up
    enhancement-layer pairing.` 同样 1 次），0003 保证不再反复重建。
  - 持续播放 2 分钟以上位置稳定推进（579s → 693s+，1 倍速），**渲染丢帧 0、
    解码丢帧 0**，无 `Too many packets`、无 `ANR in`、无崩溃；BL 相关
    MediaCodec 线程 `wchan` 均为正常 futex/nanosleep 等待，未卡
    `dequeueOutputBuffer`，不再依赖 12s stall 软解重建。
  - 预期降级说明：弃 EL 只渲 BL（完整 4K 基础层画面），无 HDR 显示设备上 PQ
    直出颜色偏淡属已知硬件限制。

#### 10.9.5 ass-media 渲染 ASS 与 pgssub 纯内存解码 PGS（Media3 硬解直出，2026-12-27）

- **总原则**：视频继续走 Media3 `Surface` 硬解直出（不碰 Mali GLES3、满帧）；不另开第二条网络拉流，
  不自绘全屏字幕 View、不用独立时钟；字幕显隐排期统一由 Media3 原生 `TextRenderer` 主时钟驱动、
  `SubtitleView`（全屏 `fillMaxSize`）绘制。
- **ASS / SSA（`ass-media` `0.6.0-rc01` + libass）**：
  - 本地离线 AAR（`ass-media`、`ass-kt`、`media3-effect`）在 `player-media3/libs/` 以 `api(files(...))`
    引入；`OVERLAY_CANVAS` 渲染模式（API 28 推荐），`maxRenderPixels=1920*1080`。
  - `AssHandler` → `AssRenderersFactory` 包装 `baseRenderersFactory`；MKV 提取器原位替换为
    `AssMatroskaExtractor` 并传组合 `SubtitleParser.Factory`（`AssMatroskaExtractor` 内嵌字体自动注入 libass）。
  - **保持 Media3 默认抽取期解析开启（true）**，使用 Wholphin 同款 `TextRenderer` 默认配置；关掉抽取期
    解析会导致 `AssSubtitleParserFactory.create` 不被调用、`AssHandler` 不建 ASS 轨。
  - 红线：不可再调用 `player.setVideoFrameMetadataListener`（`ass-media` 内部依赖它接帧时钟）。
  - 因项目用裸 `Surface`（`setVideoSurface`）而非 `SurfaceView` 播放，需在 `attach(surface,w,h)` 手动调
    `assHandler.onSurfaceSizeChanged(w,h)`（否则 `surfaceSize=0x0` 不显示）。`AssSubtitleView` 挂入
    `SubtitleView`（`MATCH_PARENT`，`gravity=CENTER`）；`build()` 后 `assHandler.init(player)`，`close()` 释放。
- **内嵌 PGS（FFmpeg `pgssub` 纯内存解码 → 标准位图 Cue → `SubtitleView`）**：
  - 组合解析工厂对内嵌 PGS 声明 `supportsFormat=false`，让 Matroska 不做抽取期位图 `CueEncoder`/`Parcel`
    打包（否则实测 `ExoPlayer:Loader` 单核 CPU 103% 打满、频繁 `BUFFERING`），原始 PGS 样本直通
    `TextRenderer`（`experimentalSetLegacyDecodingEnabled(true)`）解码线程。
  - `PgssubMemDecoderFactory` 基于官方 `SimpleDecoder`（一输入样本对应一输出，`timeUs` 严格取 `input.timeUs`），
    逐样本 `Util.maybeInflate` 解压后 JNI 同步调 `avcodec_decode_subtitle2(pgssub)`（与 mpv 同一解码器）。
  - JNI 在 `player-mpv` 的 `ass_overlay_jni.cpp`（编出 `libass_overlay.so`，链接 `libmpv.so` 导出的 `avcodec`
    符号、不重复编译 FFmpeg，头文件 vendored 在 `include/ffmpeg`）：只取 `AVSubtitleRect` 精确 `(x,y,w,h)` 与
    `0xAARRGGBB` 像素生成标准 `Cue`；位置配对由 `pgssub` 维护的 epoch 缓存保证。
  - **seek 前段只喂缓存**：早于 seek 目标被 `SimpleDecoder` 标为 `output.shouldBeSkipped=true` 的历史样本，
    只喂非 `END` 段给 `pgssub` 更新 ODS/PDS/PCS 缓存（`FeedOnly` 不解 RLE 像素、不建 Bitmap），几十毫秒补齐
    epoch 底图，消除旧方案把 5~8 秒历史位图逐个全量解码导致的字幕时间债。
  - **零时长/极短假清屏过滤**：原片常把 0 对象清屏显示集与下一组非空显示集编码成**完全相同的时间戳（`dt=0`）**
    或间隔 ≤250ms（若原样下发，`TextRenderer` 会在几毫秒内先清再画造成周期闪烁）。解码清屏集时最多等 60ms
    偷看 `SimpleDecoder` 队列下一样本 PTS（加 `lock` 锁），若间隔在 `0..320ms`（含 0）则跳过该清屏输出，旧字幕
    留到下一组按其原生 PTS 无缝替换；真结束（间隔 >320ms）按原 PTS 立即输出清屏，无固定尾延定时器。
  - **外挂 `.sup`**：仍走 `DvSubtitleParserFactory` / `SupSubtitleParser`；关字幕 / SRT 走 Media3 默认文本通道。
- **其它相关注意**：
  - Media3 的 TrueHD/DTS 软解扩展依赖 `libffmpegJNI.so`：本地打包须确保 ffmpeg 静态库已拷入
    `player-media3-ffmpeg` 的 `jniLibs`（否则 `FfmpegLibrary.isAvailable()` 为 false，TrueHD 在 Media3 上无声）。
  - `app-tv` / `app-phone` 的 `packaging.jniLibs` 加了 `pickFirst("**/libc++_shared.so")` 去重（`ass-kt` AAR 自带该库）。
- **真机验证（RK3528 / Android 9，192.168.2.19:5555，32 位 debug 包）**：
  - ASS：NAS 内嵌 ASS 片《地陷》路由 `MEDIA3`，`ass-media` 成功加载 libass、内嵌书法字体与描边正常显示，
    `OMX.rk.video_decoder.avc` 硬解 1.0 倍速、`drops 0`、crash 缓冲区为空。
  - PGS：《疯狂动物城2》（DV P8 4K HEVC + TrueHD + 多轨 PGS，选中 `CHS (中影国配特效)`）实测：Loader 线程
    CPU 由 103% 降至约 21%，起播/快进快退后位置与画面一致、周期闪烁消除、真结束清屏即时；连续播放日志
    `pos` 按 5s/5s 推进、`drops 0`、crash 缓冲区为空。`:player` / `:player-media3` / `:app-tv` 单测通过。

### 10.10 TV 详情页剧集列表：季切换 / 选集行 / OK 起播（2026-12-22）

问题：TV 详情页只显示 Hero、版本钮与播放源行，多季剧没有剧集列表，遥控器
上无法挑集、起播只能落默认集。口径对齐手机详情页的内容面（遥控器形态）：

- **数据管线**（TvDetailEpisodes.kt，纯逻辑 + 组合件）：季 / 单集条目入口
  上溯整部剧（resolveSeries / seriesTarget）→ `children` 列季 → 选中季
  `childrenAll` 分批去重取集 → 集号升序；records 里挑续播集
  （pickResumeEpisode）定默认选中集（resolveSelectedEpisode），进页自动滚
  到续播集。单季剧不设季行，电影不渲染剧集区。
- **交互**：季胶囊行切季（尾标「N 季 · M 集」），选集行卡片带 E%02d 角标、
  已看角标、观看进度条（0.01 / 0.995 阈值，与手机 EpisodeCard 同数据口径）；
  OK 直接起播该集（区别于手机单击选中 / 双击播放），选中集强调色标签。
- **播放路由**：versionTargetId 取选中集（无则 detail.playItemId → itemId），
  versionScope 按季 + 集作用域（VersionPrefs.scope 约定），播放按钮 defaultId
  跟选中集；版本 ask 路径复用 TvVersionSheet（sources=available + 选完起播）。
- **配套**：`DvRepository.children` 改 open（测试替身可覆写）；
  TvDetailTest / TvDetailScreenUiTest 覆盖纯逻辑与季 / 选集渲染、换季重取、
  点集起播、播放钮跟续播集、电影 / 单季不渲染季行。

验证（tv4k API 36 x86_64 模拟器）：种子剧「泪雨王国」（S01 5 集 / S02 3 集）
详情页出季行与选集行、OK 起播该集、切 S02 重载 3 集且尾标随季更新、已看角标
随播放记录出现。`:ui-tv` 438 例 / `:app-tv` 93 例 / `:data` 165 例全绿；
`:ui-tv:lintDebug` 仅 TvHomeFeedRaceTest / TvHomeUiTest 两处既有
RememberInComposition error（基线相同）；x86_64 debug 包装机核验 md5 一致。

### 10.11 TV 首页加载链路：请求去重、静默加载与错误态（2026-12-26）

TV 首页首屏链路的三段连续调整（tv4k API 36 x86_64 模拟器验证，
x86_64 debug 包装机核验 md5 一致）：

- **请求去重与提速**：首页原先「最近添加行」与「轮播候选」各发一次
  `items` 列表请求；改为每源单发 `items(lib, 1, 24, added desc)` 两处共用
  （行取前 12、轮播取候选）。轮播信息补全由串行改并行批 2（`async` /
  `awaitAll`），2.5s 预算 + 早退（够 4 张背景即停），与手机端
  `upgradeHeroes` 同口径。实测每源列表请求 2→1、补全 2.69s→0.64s、
  首屏轮播落定提前约 1.5s。
- **行区拆分**：封面卡行 ready 即组合（自带 catalog 管线），聚合行等 feed
  首轮发布；消掉「行区先整段骨架、再换真卡」的空窗帧与多一轮封面取数。
- **去骨架、静默加载**：删除 TV 首页全部骨架块（hero / 行区 / 聚合行 /
  封面卡行）。加载窗口改 Hero 区居中的静默加载胶囊（与播放页加载胶囊同
  视觉语言：深色玻璃底 + 转圈 + 「正在加载…」）；Hero 层与胶囊层互斥、
  原位淡入淡出（320 / 240ms 入、200ms 出），无退场空窗帧、无整屏硬切。
  占位盒在「加载中或已有轮播」时恒为 heroHeight，轮播到达时行区不上下跳；
  空库时盒收到内容高度、行区贴顶（同旧空版式）。封面卡行 ready 前或
  catalog 在途且零卡时整行不组合（不抢闪空态），落定后整行淡入；聚合行等
  feed 首轮发布整块淡入。TvHero 加空池守卫（退场动画期间 slides 翻空
  不组合）。手机端首页骨架保持原样，本次仅 TV 首页。
- **错误态与重试（2026-12-26 补）**：加载链路补错误态——一轮加载跑完且
  空手而归（没有任何可聚合的源：全部源没连上 / 当前源未连上；或所有可
  聚合的源 items 取数都失败）且屏上无内容（hero / 续播回退帧都没有）时，
  加载胶囊停转退场，Hero 区原位淡入错误态（图标 + 「内容加载失败」+
  一句话说明 + 重试按钮，版式沿无源引导语言）；重试经重拉接线再跑一轮
  load（`retryTick` 进重拉 keys，与首拉共用单飞语义与 heroGeneration
  世代守卫，不另起加载入口），成功则错误态原位淡出、内容淡入。源连上了
  但没有库 / items 为空属合法空态（`loadAllFailed` 为 false），照走
  「暂无内容」行占位、不进错误态。间隙窗（ready 已翻 true 但 effect 未
  启动）仍显示胶囊——错误态只在「加载已跑完且全失败」时出现，不回空白
  帧。错误态期间聚合行整块不组合（两行「暂无内容」占位与错误文案矛盾）；
  封面卡行走 catalog 管线、不受影响。源列表为空仍走添加源引导（既有
  行为，引导优先于错误态）。错误态初始焦点落重试钮：单发焦点请求在节点
  未挂上时会被吞（冷启动实测全树无聚焦），照 Hero 初始焦点口径轮询补要；
  重入（重试再次失败）环仍缺失、按一次方向键即回（已知次要项，不阻断重试）。
- **遗留**：connect 等待最慢源（登录慢的源主导加载窗口）；`load()` 内
  records → items 顺序拉取，二者可并行化；错误态的重试只重跑 feed 取数，
  建连层面的失败（全部源没连上）仍须到设置页重连源。

验证：`:ui-tv:testDebugUnitTest` 与 `:data:testDebugUnitTest` 全绿（ui-tv
504 例、data 213 例；骨架 tag 断言改加载胶囊口径）；冷启动连拍全程加载
窗口单胶囊、零骨架块。
错误态补充（2026-12-26）：新增五条用例并扩展一条既有用例（全源失败出
错误态、连上但 items 全失败出错误态、重试恢复——重拉接线再跑一轮、
错误态退场内容上屏、间隙窗仍出胶囊不出错误态、空源引导优先；合法空态
不进错误态并入「空行占位」用例）；两模块复跑全绿；tv4k 模拟器三场景：
不可达源冷启动出错误态且重试可点、空源列出引导、正常源胶囊→内容路径
不回归。

### 10.12 TV 播放入口：点播放直进播放界面，加载屏退役（2026-12-26）

点播放不再先经过独立的加载过渡屏、就绪后才换播放界面；界面就是播放屏
本身，取数 / 缓冲在播放界面内显示，对齐手机端播放页单屏状态机口径
（2026-12-24 手机已改，本次 TV 补齐）：

（2026-12-27 注：本节提到的「正在加载…」大胶囊已在 TV 侧去掉背景——准备态与
起播连接期只浮「正在加载…」文字提示（转圈 + 文字、无胶囊底）；顶栏 / 键路由 /
重试口径不变，见 §10.13 / §10.14。）

- **改造**：`TvPlaybackRoute` 的加载分支不再渲染独立的
  `TvPlaybackLoadingScreen`（已退役删除），改为渲染 `TvPlaybackScreen`
  准备态（新参 `preparing = true`）：视频区为空（窗口黑底）、中间浮
  「正在加载…」大胶囊、占位 `TvPlaybackState` 让 `loadingNow` 恒真。
  `Crossfade(tween(240))` 结构保留——现在交叉淡入的是同一播放屏的
  真实层（SurfaceView + 内核状态），观感为同一界面内容渐显，不再是
  换屏。加载失败分支不变（播放屏 + 错误层 + OK 重试）。
- **职责迁移**：`TvPlaybackLoadingScreen` 只承担显示（骨架压暗 + 胶囊），
  无会话构造等职责；会话构造一直在 `ReadyPlayback`（`Load.Ready` 之后），
  不受影响。原「切集时加载壳顶栏立即显示新集名」职责由播放屏准备态接管：
  顶栏可见条件放宽为「控制层可见 或（准备态且已有标题）」，`switchingTitle`
  拼好即上屏，不等新集 load 完成；首次打开无标题时不摆顶栏（播放界面
  全屏形态）。源未知（`sourceId` 空）时顶栏不摆源徽标，不显示「源」占位。
- **准备阶段等待的内容**（`load()` 一次取齐，与改前一致）：媒体源连接 /
  播放源直链、详情、媒体信息、DV 探测（本地 / 远端）、显示 HDR 能力、
  容器与索引探测（MKV Cues）、内核路由决策（`TvRoutePolicy`）、续播点、
  选集季列表、观看记录。胶囊文案全程统一：准备态与会话建立后的起播连接期
  共用同一「正在加载…」大胶囊，跨阶段连续、无文案切换（与手机端同口径，
  避免两段加载的换屏感）→ 起播后播放中缓冲另显「正在缓冲…」小胶囊（均界面内）。
- **不回归**：键路由（`routeTvKey`）无会话态语义不变（OK / 媒体播放键
  无重试入口时放行，seek 无会话不响应）；准备阶段按 ↓ 可唤出控制层但
  焦点请求不进标签行（`loadingNow` 期间消费清零）；控制层淡出在加载期间
  照常暂停。直播直链分支（`DirectPlayback`）本就不经加载屏，不变。

验证：`:ui-tv:testDebugUnitTest` 与 `:app-tv:testDebugUnitTest` 全绿
（加载屏显示路径用例改写为播放屏准备态用例：切集顶栏新集名、无标题不摆
顶栏、源未知不摆徽标、胶囊文案跨准备 → 会话建立连续不变、起播后收掉、
准备阶段唤出控制层不落焦）；
tv4k 模拟器实测「点播放 → 直进播放界面 → 界面内加载胶囊 → 内容起播」
全程录屏存证。

### 10.13 TV 播放三项优化：起播取数并行、加载胶囊移除、快进 / 快退键合并 seek（2026-12-27）

TV 播放页三项改动，都落在 app-tv / ui-tv，共享核心与其它端语义不变。

- **起播取数并行化**（`TvPlaybackActivity.load`）：对齐手机侧
  `PlaybackActivity.load` 的口径，串行取数改 `coroutineScope` + `async`
  并行——playSource / detail / mediaInfo 互不依赖一起起跑；选集链串在
  detail 后、观看记录链串在选集后（有集才拉）；DV 探测与容器 / 索引探测
  串在 playSource 后（都要直链）；设备能力探测（显示 HDR / GL ES / 平台
  硬解集合）不依赖片源，与取数链并行。各段 `timed` 打点，返回前汇总成
  一条「起播链路共 Xms | …」日志（与手机侧同口径），「转半天」类反馈从
  这一条就能读出慢在哪段。引擎 / DV 定案仍在返回前完成（会话在
  `Load.Ready` 之后才打开，起播前定案不变）。
- **起播加载胶囊移除**（`TvPlaybackScreen`）：准备态与起播连接期不再浮
  「正在加载…」大胶囊（含背景层），视频区即窗口黑底，内核首帧出来即出画；
  起播黑底间隙可接受（内核首帧间隙，手机端同为黑底）。播放中「正在缓冲…」
  小胶囊保留；`loadingNow` 仍用于控制层淡出 / 焦点门控（逻辑不变）。
  见 §10.12 注记；后续修正（加载文字提示保留、只去胶囊背景）见 §10.14。
- **快进 / 快退键合并 seek**（`TvKeyRouting.kt`）：物理快进 / 快退键从
  「按下即 ±10s」改为「按住累计、松开单次 seek」——新增纯状态机
  `TvSeekAccumulator` 与纯函数 `routeMediaSeekKey`，`routeTvKey` 移除
  FF/RW 分支（该函数只管 ACTION_DOWN，这两个键要吃 DOWN / repeat / UP
  三类事件）。首次 DOWN 记基准 = max(播放位置, 上次提交目标) 并计一步；
  系统重复每事件累计 ±10s（seek 提示随累计刷新）；UP 合并单次 `seekTo`
  并清按下态；短按仍跳一步。seek 进行中（引擎位置未更新）再按，以未落地
  的目标做 floor，不倒走旧位置；换会话（`onSession`）与其它 seek 入口
  （`onSeek`）`reset()` 清累计与 floor。←/→ 阶梯加速（10/30/60s、
  250ms 节流）语义不变；直播直链仍禁用（三类事件都吃掉，不累计不 seek）。
  单测钉在 `TvKeyRoutingTest`：短按松开跳一步 / 按住累计单次 seek /
  快退不低于零 / seek 中再按的 floor / 无按下 UP 放行 / 无会话消费不
  seek / 直播吃掉不 seek / reset 清状态。

验证（2026-12-27，tv4k 模拟器 x86_64，logcat 时间戳）：

- 起播链路（本地 test720.mkv、mpv 软解）：串行 118ms → 并行 92ms；
  click→首帧 391 → 366ms。
- 起播链路（fnos 网络源、Media3 硬解）：串行 604ms → 并行 432ms；
  click→首帧 2819 → 1706ms（-39%）。并行分段显示 DV 远端探测（400ms）
  是当前关键路径，后续优化空间在这里（探测结果缓存 / 延后到首帧后）。
- 胶囊：起播期视频区为干净黑底 / 已出画画面，无「正在加载…」胶囊
  （基线 / 复测截图对照：基线加载期视频上或黑底上浮胶囊）。
- 快进 / 快退：短按松开单次 ±10s seek（按下只累计不 seek）；按住 3s
  累计首按 + 重复为单次 seek（+20s），按住期间提示「快进 20s」可见；
  ←/→ 阶梯加速语义不变（单击仍 +10s）。
- 单测：`:app-tv:testDebugUnitTest`（TvKeyRoutingTest 75 用例）与
  `:ui-tv:testDebugUnitTest` 全绿。

### 10.14 TV 起播加载提示恢复文字、只去胶囊背景（2026-12-27）

§10.13 把准备态与起播连接期的「正在加载…」整体移除，实机复核发现起播间隙
（尤其慢源）没有任何加载反馈、像卡死。本条修正形态：提示保留、胶囊背景去掉。
随后追加澄清（实测复核）：播放中缓冲提示也统一为同一形态。

- **形态**（`TvPlaybackScreen`）：`loadingNow` 门控不变（`error == null &&
  !started && (durationMs == 0 || buffering)`），画面中央浮 `TvLoadingHint`：
  小转圈（20dp）+ 文字（15sp、白、带轻微黑色阴影保证在视频画面上可读），
  无深色玻璃胶囊底。准备态与会话建立后的起播连接期共用同一提示、同一文案
  「正在加载…」，跨阶段连续（与手机端「正在加载…」同口径）；内核报 started
  后淡出。转圈保留是加载动效反馈、不属于「背景」——静态文字停在纯黑屏上
  数秒像卡死。
- **播放中缓冲统一**（追加）：「正在缓冲…」同走 `TvLoadingHint`（testTag
  `tvBufferingHint`），无胶囊背景；`showBuffering` 门控不变（暂停不算缓冲、
  延迟 260ms 防短闪）。首页加载仍用 `TvBufferingPill` large 变体，不动。
- **不回退**：弹出 / 控制条互斥形态结构不动；`loadingNow` 的控制层淡出 /
  焦点门控逻辑不动。
- **单测**：`TvPlaybackScreenPreparingUiTest` / `TvPlaybackScreenUiTest` 断言
  按新行为改写——准备态 / 起播期「正在加载…」文字存在且无胶囊组件（testTag
  `tvStartupLoadingHint` 存在、`tvBufferingPill` 缺席），起播后收掉；播放中
  缓冲「正在缓冲…」文字 + `tvBufferingHint` 存在且 `tvBufferingPill` 缺席，
  暂停时不显示。
- **验证**（tv4k 模拟器 x86_64）：起播瞬间 / 准备态黑底 + 文字可见；播放中
  缓冲态同样无背景、转圈 + 文字可读（截图存证）。

### 10.15 TV 存储权限：设置页「存储权限」行 + 源表单保存前拦截（2026-12-28）

手机侧的共享存储读权限申请入口（添加本地源表单内「去授权」按钮）此前在
TV 端没有对应物：TV 用户只能自己去系统设置里找「特殊应用权限 → 所有文件
访问」，固件差异大时根本找不到。本条把 TV 端补齐，口径与手机侧同族
（API 30+ 走「所有文件访问」、API 23–29 走 READ_EXTERNAL_STORAGE 运行时框），
并统一两端清单声明。

- **设置页入口**（`TvSettings` 媒体源区块）：「存储权限」行，行值为授权态
  （已授权 / 未授权），按当前 API 档给引导文案；点击跳系统「所有文件访问」
  设置页。跳转链与手机侧一致：先试本应用专属页意图
  （`ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION` + `package:` 数据），
  打不开再试全量列表页意图；都失败则提示用户到系统设置手动开启——精简
  固件没有该页面时不硬造路径，如实报告。
- **回前台重校验**：从系统页返回（ON_RESUME）时重读授权态刷新行值，
  与手机侧口径一致；不靠回调、只认前台时点的真实状态。
- **源表单保存前拦截**（`TvSourceFormDialog`）：本地源先查共享存储授权
  再查目录可读（`tvLocalSubmitError`）。顺序不能反——未授权时共享存储
  路径对应用整体不可见，`File.exists()` 也会报不存在，先查可读性会误报
  「目录不存在」；拦截报错指向「设置 → 媒体源 → 存储权限」。应用私有目录
  不需要共享存储权限，没授权也照常放行（可读性校验不变）。
- **清单声明统一**（app-phone / app-tv 两份 AndroidManifest）：
  READ_EXTERNAL_STORAGE 加 `android:maxSdkVersion="32"`——API 33 起系统
  忽略本权限（媒体文件改走 READ_MEDIA_* 细粒度权限，任意目录走「所有文件
  访问」），声明兼容边界。TV 清单里「暂无应用内申请入口」的注释同步更新。
- **测试缝**（`TvStoragePermission.allFilesAccessQuery`）：「所有文件访问」
  授权态查询（`Environment.isExternalStorageManager`，binder 调用）抽成
  可注入的测试缝。Robolectric 对这个方法没有 shadow（真跑抛 AIOOBE）；
  给 Environment 挂自定义 shadow 又会破坏内置 ShadowEnvironment 对
  `getExternalStoragePublicDirectory` 的拦截（`ShadowContextImpl.getExternalFilesDir`
  跟着抛）。单测在 setUp 注入受控实现、跑完还原生产缺省（TV 屏幕测试
  底座 `TvScreenTestBase` 统一做，缺省未授权）。
- **单测**：`TvStoragePermissionTest`（共享存储路径判定、私有根排除、
  意图构造、分 API 档授权态、保存前拦截）+ `TvSettingsUiTest` 3 例
  （行形态、跳转意图、ON_RESUME 重校验）+ `TvSourceManagerUiTest` 2 例
  （未授权拦截报错、已授权落到可读性校验）；`:ui-tv` / `:app-tv` / `:data`
  全量单测绿。
- **验证**（tv4k 模拟器，API 36 ATV x86_64）：appops 置 deny 后行显示
  「未授权」+ 引导文案；DPAD 聚焦、OK 点击落到 ATV 的
  `AllFilesAccessActivity`（该镜像有专属页；列表页意图在此镜像上不可解析，
  与跳转链第一候选一致）；系统页开开关后返回，行值重校验翻转为「已授权」
  （链路实测验证过，截图未落盘存证）。
- **遗留**：真盒 192.168.0.217 不可达（ping 丢包、adb connect 超时），
  真机形态未复核；列表页意图在部分 ATV 镜像上不存在，仅专属页可解析。
