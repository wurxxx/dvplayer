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
| 解码 | 平台 `MediaCodec`；DV（P5 / P7 / P8）一律软解 |
| DV P7 | 公共 API 拿不到增强层，只播 BL |
| DV | libplacebo + libdovi 做 DV 整形（P5 IPTPQc2、P7 FEL 的 EL、P8 的 RPU），必须软解 |
| DV P8 | BL 本身就是 HDR10，硬解即可 |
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
| 3 | DV（P5 / P7 / P8） | mpv | 平台解码器丢 DV 元数据；libplacebo 整形，一律软解 |
| 4 | 设备不支持 HDR10+ | mpv | 不必解 SEI |
| 5 | 片源带 ST2094-40（HDR10+） | Media3 | 只有平台 MediaCodec 能把动态元数据交给显示端 |
| 6 | 其余 | mpv | 默认内核，负责 ASS / 原盘 / 软解 |

DV 必须排在 HDR10+ 之前：P7 的 SEI 会被 HDR10+ 探针误认成 ST2094-40（实测过）。
本地文件先探 DV，再用 `Hdr10PlusProbe` 解 12 帧看输出格式里有没有
`hdr10-plus-info`。

运行时失败跨内核重试一次（只 Media3 → mpv，Intent 带 `fallback=1`），不来回踢皮球；
用户手动指定优先。

### 3.3 切换

不是无缝，是「停一个、按当前位置重开」，约 1 秒空档；seek 用精确模式，从最近
关键帧起。UI 显示「正在切换内核…」。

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

- **mpv**：原盘、ASS（libass，含内嵌字体）、DV 整形（P5/P7/P8，软解）、DTS / TrueHD 软解、
  HDR10 / HLG 直出（已验）。
- **Media3**：HDR10 / HDR10+ 直通（含动态元数据）、tunneling（设备支持时）、
  平台直通；ASS 只有基础文本。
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
  `cargo ndk` 出 `arm64-v8a`（x86_64 只给模拟器，默认不编不打包）；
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
绿紫，必须软解；P7 / P8 的 BL 本身就是 HDR10 兼容层，硬解丢的是 EL 和 RPU，
色相不会错（见上表），4K24 硬解还有余量。但要**按 SDR 呈现**才不会暗、艳，
见下面的 `tone-mapping=mobius`。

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

**修完元数据还不够：Android 拿不到 DV 的 RPU，只能按裸 HDR10 映射**（2026-11-30 定案）。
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
  复位成 0，不会串到别的片。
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

### 7.4.2 SDR 片「整体抬亮」（2026-11-30 定案：SDR surface 多编码一次 sRGB）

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
  （B3 / A11）验。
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

布局定稿后播放页接到 `:player` 的 `PlayerEngine`，UI 不再模拟状态。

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
| < 600dp | compact | 单列：海报在上、信息在下；海报网格 3 列（设计定稿，大屏手机也不加列） |
| 600–839dp | medium | 详情改「左海报 200dp + 右信息」双栏；网格 4 列；列表页内容收进 760dp 居中 |
| ≥ 840dp | expanded | 详情海报 250dp；网格 5 列 |
| ≥ 1200dp | wide | 网格 6 列 |

底部 tab 在宽屏只限宽居中（`DvSpace.TabBarMaxWidth = 500dp`），不加侧栏。

**详情页背景**（`HeroBackdrop` 的 `imageOnly` 分支，以及平板的整页铺图分支）。
两个档位不一样，因为「文字压不压在图上」决定了对比度从哪里来：

| | 手机（compact） | 平板（medium 以上） |
| --- | --- | --- |
| 图 | 按宽度铺满、完整显示（两边不裁、不拉伸），顶部内容完整 | 同一张图铺满第一屏，下部继续模糊成同源氛围色 |
| 渐变 | 图内 88dp：0 透明 → 图下沿 100% 页面底色（浅色白 / 深色黑） | 310dp 起淡、500dp 收完，同样落到页面底色 |
| 信息层 | 一张面板从图下沿往上盖 56dp，顶角 22dp、铺页面底色：图的下边缘收在板子后面，圆角外侧露出一点图，边缘才有厚度 | 无面板，文字直接压在模糊图上 |
| 文字 | 落在面板上：浅色主题深色字，深色主题白字 | 压在图上：恒白字 |

- 手机正文从「图高 + 30dp」开始，图高由背景量出来回调（首帧兜底 240dp），
  所以文字永远不压图。面板整体上提 56dp 后，正文实际落在「图高 + 30dp」的位置，
  只是背景由纯色换成了被圆角切过的板子。
- 源里没有带图的条目时，首页 hero 高度降到 96dp（只放返回键和源名），
  不留一整屏空白。
- **首屏骨架（2026-12-03）**：进源首页后，继续观看 / 我的媒体 / 每库第一行
  要按库逐个请求，慢的时候会空好几秒。数据回来前按真实卡片尺寸铺一层呼吸
  骨架（hero 392dp、16:9 大卡 200dp、库卡 232×126、2:3 海报 104dp），数据
  回来时直接替换、位置不跳；本地源没有带图条目时 hero 从骨架高度收到 96dp，
  用 220ms 过渡，不会像页面塌了一下。每个源只铺一次，从详情返回时用缓存不再闪。
- **空态判定**：本地源常常没有带图条目，`heroes` 为空但列表里有东西；「这个
  源里还没有内容」只在继续观看和所有库行都为空时出现（以前没图就误报）。
- 图**不再自己淡出**：清晰到自己的下沿（下沿那 56dp 被信息板盖住），下沿
  再接一条 **150dp 的模糊尾带**（把图下沿那一条裁出来重度模糊，`glassTail`）。
  信息板的半透明渐变压在这条带上，颜色从图里一路流进页面底色。
  以前图自己淡 88dp、板子再压上来 56dp，两段渐变的终点错开 32dp，看着就是
  一刀切；换成「图 → 糊掉的图 → 底色」之后既没有第二块颜色也没有硬边。
- 手机图上沿不加任何白/黑蒙层，只在顶部叠 120dp、22% 的黑给返回按钮留对比。
- 信息板是**半透明**的：`background` 从 4%（板子上沿压在图上的位置）→ 56dp
  处 62% → 尾带 42% 处 93% → 206dp 全实，再叠一条从 0 渐入的 240dp 强调色
  冷光和顶部 1dp 高光（白 16%）。板子上沿的 4% 几乎全透，所以看不到一道横切；
  往下一路把图（和尾带）压到页面底色，这就是「渐变的玻璃」。
- 图高上限 **屏高 30%**（横竖统一）：竖版剧照按宽度铺满是整屏高，横图也常常
  到三分之一屏，统一压到 30%、超出的**上下居中裁**（`ContentScale.Crop`），
  保证图、标题、chips、播放键、收藏一屏都露出来。屏高取 `LocalDvWindow.height`
  ——这个 Composable 在滚动容器里，`constraints.maxHeight` 是 `Infinity`，
  拿它算比例会得到无穷大（上限等于没设）。
- 详情页调色板跟随 App 的深浅设置（`DvTheme.palette`，不再自己读
  `isSystemInDarkTheme()`，否则「固定浅色 / 深色」下会和其它页不一致，强调色
  也会掉回默认蓝）。浅色主题下
  图上的 chip / 圆形操作钮换成白玻璃 + 深色图标，播放按钮改强调色；平板因为
  文字压在图上，这些控件仍走白色半透。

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
  首页 hero 的底部渐隐起点从 0.50 提前到 0.42；深色下 hero 标题补一层
  黑色 45% / blur 14 的软阴影——白字压在亮剧照上时，光靠渐隐对比度不够。
- hero 底边不是「图 → 一个中间色 → 页面底色」。过渡的每一档都取**图上同一行
  的平均色**（`rowProfile`，8×16 采样，16 行），只是随着往下越来越暗，最后
  十几行才换成页面底色。目标色和图上那一行同色相，就不会出现「半灰」那段
  ——之前亮图到纯黑之间那条灰带就是「三层」的来源。alpha 用 smoothstep
  排布（两端导数为 0），看不出渐变从哪一行开始。
- hero 不再做模糊：底边压暗就能收干净，多一层模糊反而多出一条「模糊带」。
- 详情页的播放键是强调色渐变胶囊（顶部提亮 18%、底部压深 20%）+ 1dp 白色
  描边；规格 chip 是「一档浅底 + 1dp 发丝边」的玻璃片，不再用白 0.22 的灰块。
- 字体回到系统 `sans-serif`：之前只给数字与英文打包的 Space Grotesk 与中文
  混排时落差太明显，已连字体文件与 OFL 许可一起删掉；数字保留 `tnum`。海报卡改
  12dp 圆角 + 发丝边 + 按压 0.97 回弹；首页 hero 文字按主题取白 / 深色，轮播
  指示改成拉长胶囊。

**真机验证**（HBY 5502 / 720×1280 / density 260）

| 项 | 结果 |
| --- | --- |
| 手机浅色 | ✓ 图完整、下沿 88dp 渐到白、正文深色、白玻璃控件可辨 |
| 手机深色 | ✓ 渐到黑、正文白字、胶囊与圆钮回到白色半透 |
| 平板 720×1280dp（`wm size 1440x2560; wm density 320`） | ✓ 双栏、海报 200dp、白字压在模糊图上 |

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
  `scripts/make-source-icons.py` 生成），拷进 `ui-phone/src/main/res/drawable-xxhdpi/`
  的 `source_*.png`。`SourceIcon` 按种类取图，别名与桌面 `SourceIcon.name` 一致
  （`feiniu → fnos`、`cifs → smb`，不认识的回退本地）。彩色图不做 tint、不套
  底色，状态点做在图标右下角。
- **卡片材质**：深色 `#0B0F16 → #0A0D14` 竖向渐变 + 左上角一团源色（径向
  26%，浅色 12%）+ 顶部中间亮两头淡的 1dp 高光；源色取图标主色（飞牛
  `#2E6BFF`、Emby `#52B54B`、Jellyfin `#9A63D2`、本地 `#46586E`、SMB
  `#2A6CB8`、NFS `#C05020`、WebDAV `#0F7A96`）。无阴影、无模糊。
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
  `setTargetBufferBytes`，这个 API 收 Int 字节，平台上限约 2 GB。设置改动在下一次
  新建会话生效（播放中进不了设置页）。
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

Owner 反馈：「播放器里选集列表做长点太小了，选集都不方便。选集列表里的集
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
  透传参数），不碰 item 162 在改的标题拼装 / DV / 会话初始化路径，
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

Owner 原话（item 175）：「剧集详情页，点击改成选中，双击才播放（现在是点击就播放）」。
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
    真机覆盖不到（越界退回的规则见上文，代码评审过）；「继续观看」里
    单集入口点进详情是空标题、无选集——源不给单集的 parentId / 标题，
    基线代码同路径，预存在，与本次改动无关。

### 7.10 工程化（单测 / CI / 凭据 / 控制器）

**单测**（纯 JVM，不依赖设备与 native）：

| 模块 | 覆盖 |
| --- | --- |
| `:player` | 路由顺序（非本地 → 原盘 → DV → HDR10+）、帧率匹配（整数倍 / 25p / 23.976）、DV 配置记录解析、续播与回退、切内核 |
| `:core` | HTTP Range 解析（后缀 / 越界 / 416）、凭据作用域与脱敏 |
| `:player-media3` | `.sup` 分段切分（90kHz→us、截断段、垃圾字节） |
| `:ui-phone` | 音轨 / 字幕标签、源地址解析、更新检查（挑版本、挑 ABI、比版本号）、更新对话框的正文行解析；17 款封面风格的渲染回归（Robolectric） |

```bash
./gradlew :player:testDebugUnitTest :core:testDebugUnitTest \
          :player-media3:testDebugUnitTest :ui-phone:testDebugUnitTest
```

为了让这些逻辑脱离平台跑，拆了四处：
- `FrameRateMatcher.pickMode(List<ModeInfo>, fps)`：不再直接吃 `Display.Mode`。
- `RoutingPolicy`：判定顺序与 `EngineRouter` 的平台探测分开。
- `parseByteRange(header, size)`：桥接的 Range 解析独立成 `ByteRange`。
- `SupSections.split`：`.sup` 只做字节切分，不构造 `Cue`。

`:ui-phone` 的渲染回归（`LibraryCollageRenderTest`，17 款封面风格 × 素材量
smoke + 取色通道断言）原为 androidTest，需要设备、进不了 CI；现用 Robolectric
在 JVM 上真跑 `android.graphics`（native runtime），随 `testDebugUnitTest`
进 CI。固定模拟 SDK 35（模拟 36+ 需要 Java 21，本项目是 JDK 17）。

**CI**（`.github/workflows/android.yml`）：

| job | 内容 |
| --- | --- |
| `unit-test` | JDK 17 + SDK 36，跑上面四个模块的单测 |
| `apk` | 装 NDK r28 + Rust + `cargo-ndk`、还原/编译 libmpv（arm64 + armeabi-v7a 两架构）、编双架构核心、编 `:app-phone` + `:app-tv`、`check-apk.sh` 校验 APK（打标签时跳过） |
| `release` | 只在 `android-phone-v*` / `android-tv-v*` 上跑：签名后出对应端的发版 APK，附到同名 Release |

libmpv 缓存同时盖两个架构的 prefix：`build/android-mpv/arm64/prefix` 和
`build/android-mpv/armeabi-v7a/prefix`（一个 cache 条目盖两架构），key 是
`build-mpv.sh` + `env.sh` 的哈希——改脚本才重编，日常 PR 直接命中。
`build-mpv.sh` 的 NDK prebuilt 目录与 CPU 数已改为按宿主探测
（darwin / linux、`sysctl` / `nproc`），否则 Linux runner 找不到 clang。

**发版（侧载 APK）**：三条版本线互不看齐——桌面端 `v0.1.7`（`Info.plist` /
`csproj`）、手机端 `android-phone-v0.1.0`、TV 端 `android-tv-v0.1.0`。
TV 界面还没做完，可以一直停在自己的 0.1.x。

| 环节 | 做法 |
| --- | --- |
| 版本号 | `apps/android/gradle.properties` 的 `dvplayer.phone.*` / `dvplayer.tv.*`，`versionCode = 大*10000+小*100+补丁`（0.1.0 → 100）；改版本用 `scripts/android/bump-version.sh phone 0.1.1`（TV 换成 `tv`） |
| 标签 | `android-phone-v0.1.1` / `android-tv-v0.1.0` 各发各的；标签上只跑 `release`，不出 debug 包 |
| 覆盖 | 标签里的版本用 `-Pdvplayer.<app>.versionName` / `.versionCode` 覆盖进对应模块的 APK，打完用 `aapt2 dump badging` 核对 |
| 签名 | 两端共用一套密钥；Secrets：`DVPLAYER_ANDROID_KEYSTORE_BASE64` / `_STORE_PASSWORD` / `_KEY_ALIAS` / `_KEY_PASSWORD`，用 `scripts/android/make-keystore.sh` 生成。缺密钥时 job 直接失败——debug 签名每次不同，用户没法覆盖安装 |
| 产物 | 按 ABI 拆成 `DVPlayer-Phone-<版本>-<abi>.apk` / `DVPlayer-TV-<版本>-<abi>.apk`（CI 的 `splits.abi`：手机只出 arm64，TV 出 arm64 + armeabi-v7a；真拆不出 ABI 时标 `universal`），各自附到同名 Release（手机端正式版、TV 在界面做完前 prerelease，都不抢 latest），正文在 `.github/release-notes-android-{phone,tv}.md` |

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
| 检查 | 进「关于」子页面自动查一次（item 282 设置页分组前的口径是进设置页自动查；入口搬进子页面后检查跟着搬），点行 / 「检查更新」走 `force`；成功结果（含「暂无更新」）在进程内缓存 10 分钟（键含版本、ABI、端），失败不缓存（断网、限流可立刻重试） |
| 提示 | 自动查到的版本只在行里写「发现新版本 x」；手动 `force` 查到才弹对话框。对话框是自绘的（不是 Material AlertDialog）：顶部图标 + 版本号，一行当前版本 / 安装包大小，中间是可滚动的说明（正文前 40 行，去掉重复的「更新内容」总标题，分组标题用强调色、列表项带圆点，缩进的软换行并回上一条，超出高度时底部渐隐），底部一颗实心「下载并安装」+「下载页 / 稍后」两个次要按钮。宽度上限 420dp（平板上不铺满）；窗口不够高时说明卡收缩，按钮始终在屏内 |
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

## 9. 风险与未决

### 9.1 未完成项（2026-11-28 盘点）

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
| PGS / AV1 / VP9 样片 | 缺片源；mpv 侧 PGS、AV1 软解性能未测（PLAN §5.1） |

**代码待实现**：

| 项 | 现状 |
| --- | --- |
| 手机 UI（`ui-phone`） | 库 / 源首页 / 分类 / 搜索 / 详情 / 观看 / 设置 / 添加源都已接通真实数据，按窗口宽度分档做平板适配（§7.9.3）；播放页接内核、选集可切集（§7.9.2）。还缺后台播放（引擎搬进前台服务） |
| TV 大屏 UI（B1 / B2） | `:ui-tv` 只有 `TvApp()` 50 行、`:app-tv` 只有 `MainActivity`，而且 `app-tv` 连 `:player` / `:core` 依赖都没有；TV 上现在跑不了播放回归 |
| TV 兼容矩阵（B3） | TV 默认内核、tunneling 取舍、HDMI 直通策略未定（§10） |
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
| Media3 全链路 | 模拟器 `h264_mediacodec` 没有 JVM、10-bit HEVC 报 `ERROR_CODE_DECODING_FAILED`，只能在真机回归 |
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

设计定稿见概念稿 v3（首页跨源聚合 + Hero 轮播；播放页 ↓ 键底部选集抽屉，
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
- **播放页（B2-a）**：`TvPlaybackActivity` + 精简会话 `TvPlaybackSession`（无弹幕 / 投屏 /
  PiP），整屏 SurfaceView、续播点取本地与服务端较晚者、引擎走 `EngineRouter`（默认 mpv）。
  键位：OK 播放/暂停（错误时重试）、←→ seek ±10s、↑ 音轨循环、MENU 信息层、BACK 停播退出；
  控制层有按键出现、4.5s 淡出，进度条含缓冲段。首页卡片 OK 已接播放。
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
- **未落地**：搜索 / 观看 / 发现 / 设置屏；
  本地源在 TV 沙箱读不到手机侧路径（源列表显示失败，待源管理 / 权限链路）。
- **libmpv 硬解修复（2026-12-07）**：ffmpeg mediacodec wrapper 报
  `No Java virtual machine has been registered`——没人调 `av_jni_set_java_vm`。
  `player-mpv` native 加 `JNI_OnLoad` 注册 JavaVM（libmpv.so 本就导出该符号，
  不需重编 libmpv）。修复后 1080p HEVC 走 `mediacodec-copy` 硬解出画，
  两端共享同一 native 同受益。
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
- **选集抽屉与换集（B2-b，2026-12-07）**：控制条里再按 ↓ 开底部抽屉
  （`episodesAvailable` 门控，没选集不开）；抽屉 = 季胶囊 + 剧集剧照横滑，
  当前集强调色描边 + 「正在播」角标，打开滚到当前集并拿焦点。取集和手机侧
  同一条路（集 → 季 → 整部剧拿季列表；上溯不到就把当前容器当集源；电影空），
  换季重拉该季的集。键位：抽屉内 ←→ 移焦、OK 换集（先收抽屉；load 的 producer
  先清值出「正在连接媒体源」——produceState 换键不重置旧值，旧会话会在新 load
  完成前继续出声，手机侧同款先停旧会话；旧会话在 DisposableEffect 里 close）、↑ 收起且
  焦点回控制条；多季焦点先落当前季胶囊、↓ 进剧集行。
  集名第二行（2026-12-08 补）：刮削出来的集名显示在「第 N 集」下面
  （10sp 单行省略），没刮削（title 空或同集号串）不占位；同批修快速 ↓↓
  开抽屉的焦点竞态（第一下 ↓ 的 requestFocus 异步，连按第二下可能还落在
  「请求中」被当第一下；`focusBarRequested` 也算已在条内，且抽屉已开时
  控制条不再抢焦点）。真机验证：S03E01 续播开
  抽屉，标记 / 季胶囊 / 提示正确，换第 2 集标记跟随，↑ 焦点回控制条；黑屏提示层
  在抽屉开着时让位不压剧集卡。
- **轨道 / 字幕面板 + 规格 chips + 信息层（B2-c，2026-12-07）**：控制条音轨 /
   字幕胶囊 OK 开横排可聚焦面板（选中态填强调色、开时焦点落选中行；字幕面板多
   一行「关」，含住旧开关）；←→ 移焦、OK 选中（选完关面板、焦点回控制条）、↑
   收起；面板外 ↑ 仍是音轨快速循环（定稿键位不动）。信息层加「内核」「降级」行；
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
| 4K HEVC 非 DV | 未测（修复前软解 4K 不出画） | 未测 | 待补 |
| 4K DV P5 | 零拷贝 mediacodec 无 surface、copy 起不来；策略强制软解后软解不出帧 → 有声无画 | 容器 / 轨道解析正常（`dvhe.05.06`、续播正常），但 ExoPlayer 不初始化视频解码器 → 黑屏 | **老设备不可播**：播放页黑屏看门狗盖提示层（换 1080p 源或换设备） |
| EAC3 音频 | 未单测（ffmpeg 软解应出声） | 设备无 EAC3 解码器（`dumpsys media.codec` 无对应项）：起播数秒后 `ERROR_CODE_DECODER_INIT_FAILED`（`NO_UNSUPPORTED_SUBTYPE`），与换轨无关 | **Media3 路由必 fatal**：播放页出错误层，OK 重试可暂时恢复；DV 碟走 Media3 连带中招 |

降级记录：DV P5 在 mpv 侧强制软解是防绿紫色偏的既有策略（`MpvPlayer` P5 分支），
不因黑屏回退；老设备上的正确表现是「说清为什么黑」，不是硬解出偏色画面。

### 10.3 最低装机线与 ABI 矩阵（2026-12-08 定稿）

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
- **ABI 矩阵**：发版 = arm64 + **armeabi-v7a**（32 位 ARM 老盒子；splits 只给
  app-tv 加 v7a，手机端暂不加）；x86_64 只作模拟器调试（`-Pdvplayer.debugAbi=x86_64`）。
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
