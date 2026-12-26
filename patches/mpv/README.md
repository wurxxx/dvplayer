# mpv 补丁

## 当前补丁：0001-decode-dovi-rpu-sidechannel

给 mpv 加 Dolby Vision RPU 侧通道（`video/decode/dovi_rpu.c/h` + `vd_lavc.c`
接线 + `meson.build` 一行）：硬件解码器内部消费码流，解出的帧不带 DV side
data，DV 基线层经硬解到渲染端只是普通 HDR10 PQ（偏红/偏艳的根因之一）。
该补丁在发包收口嗅探带内 RPU NAL（伪装类型 62），用 FFmpeg 内部 DOVI API
解析后按 PTS 严格匹配重新挂回解码帧，与软解 HEVC 的行为对齐。

应用方式：`scripts/android/build-mpv.sh` 在解压 mpv 源码后自动应用本目录
全部 `*.patch`（幂等：反向 `--check` 通过即已应用、跳过；两个方向都
`--check` 不过即报错退出，防止补丁与 commit 悄悄失配）。

依赖说明：`dovi_rpu.c` 引用 FFmpeg **内部头**（`libavcodec/dovi_rpu.h`、
`h2645_parse.h`、`hevc/hevc.h`），这些头不随 `--prefix` 安装，构建脚本给
mpv 的 CFLAGS 追加了 `-I$FFMPEG_SRC`（钉版源码树为权威）。换 FFmpeg 版本
时需确认这些头仍兼容。

绑定：补丁基于 `MPV_COMMIT=1eb941f`（与 `build-mpv.sh` 一致）。换 commit
时按下面「教训」一节处理。生成方式：干净 tarball 解压为 `a/`、改动树为
`b/`（排除 `.tarball` 标记文件），`diff -ruN a b` 输出即补丁。

## 当前补丁：0002-enhancement-pair-forced-eof-el

修 EL 硬解失败 + 软解回退被禁时的起播死锁（RK3528 / Mali-450 / GL ES 2.0
真机实测的 P7 双轨 MKV 卡死、黑屏、ANR 根因）。机制：vd_lavc 的 fallback
循环在所有硬解 avcodec_open2 失败且 `software_fallback == INT_MAX`（回退
被禁）时置 `force_eof`，但**不 return**——软件 avctx 仍被打开，
`vd_lavc::create` 因 `avctx != NULL` 照常返回解码器，于是
`mp_enhancement_pair_create` 里的 `mp_decoder_wrapper_reinit` 「成功」。
pair filter 建起来后扣住 BL 帧等永不出帧的 EL（EL 的 EOF 不会传进
pair：EL dec_thread 阻塞在 `mp_dispatch_queue_process(INFINITY)`），
BL 的 MediaCodec 输出缓冲被耗尽，`dequeueOutputBuffer` 永挂。

补丁在 reinit 成功后立即用 `VDCTRL_CHECK_FORCED_EOF` 查询 EL 解码器：
若已 forced EOF，拆掉 pair（`talloc_free(f)`）返回 NULL，走现成的
「rendering base layer only」路径（`f_output_chain.c` 对 NULL 的处理：
释放 wrapper、不加 pair、relink）。BL 4K 本身是完整画面，弃 EL 只渲 BL
是有效降级（无 HDR 显示设备上可接受；EL 轨携带的 DV RPU 不再镜像到 BL，
属预期）。

范围说明：只修**创建期** force_eof（本 bug 的场景：reinit 返回时
force_eof 已置位——`vd_lavc::create` 同步调 reinit）。建对之后 EL 才死
的运行时场景（pair_process 需要兜底）未处理，复现再单独加。

## 当前补丁：0003-el-pair-idempotent-failure

配套 0002 修「降级成 BL-only 后画面一顿一顿」。`mp_output_chain_set_el_stream`
（`f_output_chain.c`）原去重条件为 `p->el_sh == el_sh && (!el_sh || p->el_pair)`，
且 `p->el_sh` 只在配对成功时才赋值——一旦 `mp_enhancement_pair_create`
返回 NULL（例如 0002 的 forced EOF 降级），`p->el_sh` 一直是 NULL，去重永不
生效。而 `run_playloop` 每轮都调 `update_vo_chain_el_pair` → 本函数：每轮
重新创建 EL 解码器、试起 MediaCodec（数十毫秒阻塞，跑在负责渲染调度的核心
线程上）、再 `relink_filter_list` 重建 filter 链。实测每秒十几次循环 2600+
次，BL 硬解本身零丢帧但渲染端大量丢帧（卡顿来源）。

补丁改为按请求的 `el_sh` 指针记录（成功失败都记，同一 `el_sh` 直接返回），
保证注释承诺的「幂等」在失败时也成立；传 NULL（解绑）或换成别的流仍可再次
尝试。

## 当前补丁：0004-gles2-dovi-reshape-legacy-gpu

在 legacy `"gpu"` 渲染器（OpenGL ES 2.0 / 不支持 `gpu-next` 的设备，如 RK3528
Mali-450）中补齐 Dolby Vision BL（典型为 Profile 5 IPT-PQ-C2）reshape + 解码。
`init_video` 的 `mp_image_params_restore_dovi_mapping()` 会把 `image_params.repr.sys`
改回 `sys_orig`，导致 legacy `gpu` 不做 DV reshape 直接把 IPT-PQ-C2 当 YCbCr 画，
画面严重偏紫。本补丁只改 `video/out/gpu/video.c`，不改 `shader_cache` / `gpu-next`。

实现要点：
- 按帧检测 `mpi->params.repr.sys == PL_COLOR_SYSTEM_DOLBYVISION` 且非 `nlq_active`（跳过 FEL），
  在 `pass_convert_yuv` 中跳过普通 YUV→RGB 矩阵，改调 `pass_dovi_reshape_bl`。状态检测放在
  `pass_render_frame` 的 `dumb_mode` 早退之前，兼容 `libmpv_render` 在 GLES2 上自动开启的
  dumb_mode（`pass_render_frame_dumb` 内部同样调用 `pass_convert_yuv` 并共用 `colormanage`）。
- 数学顺序对齐 libplacebo `pl_shader_decode_color_ex`：还原 `code/2^depth`（`color.rgb * 255/256`）
  → RPU poly/MMR reshape → `dovi->nonlinear` 矩阵与 `nonlinear_offset` → PQ EOTF →
  `dovi_lms2rgb * dovi->linear`，直接输出线性 BT.2020 RGB（以 `MP_REF_WHITE` 归一化）。
- Mali-450 fragment 仅支持 mediump（fp16），`pow(v, 1/78.84)` 严重失真，因此 PQ EOTF
  使用 4096 格 LUT 纹理（256x16 RGBA8，R/G 存 `sqrt(EOTF(v))` 高低 8 位）查表后平方；
  行列索引分解仅用 `<=256` 数值，避免 fp16 整数舍入（4095→4096）导致纹理回绕。
- `pass_scale_main` 与 `update_surface` 跳过对已线性化数据的 `pass_linearize`；
  `pass_colormanage` 以 `src.transfer=LINEAR, src.primaries=BT_2020` 调用，tone mapping
  临时改用纯算术的 `TONE_MAPPING_MOBIUS`（避免 PQ/BT.2390 的 `pow` 精度问题），
  最后按 `dst.transfer`（sRGB / BT.1886 等，`pow(x, 1/2.2)` 实测精度达标）做 delinearize。
- PQ LUT 惰性创建，`uninit_rendering` 中随 `dovi_lut` 释放。仅作用于 legacy `gpu` 渲染路径。

## 曾经有过的补丁：0001-view-cametal-layer

早期 mpv 的 `video/out/mac/view.swift` 在 `isOpaque` 里写的是 `layer as? MetalLayer`，
而 `MetalLayer` 定义在 `metal_layer.swift`，那个文件只在 `-Dmetal=enabled` 时进编译。
我们编的是 render API（不带 metal），`MetalLayer` 类型不存在，
编译会报找不到类型。补丁做了两件事：

1. `import QuartzCore`（为了 `CAMetalLayer`）
2. `layer as? MetalLayer` → `layer as? CAMetalLayer`

## 为什么删掉了

mpv commit `1eb941f`（2026-11 用的版本）上游已经自己改成了 `CAMetalLayer`，
补丁的第 2 处改成「改一个不存在的东西」，`git apply` 直接失败：

```
error: patch failed: video/out/mac/view.swift:29
error: video/out/mac/view.swift: patch does not apply
```

第 1 处（`import QuartzCore`）也不需要了：`view.swift` 只 `import Cocoa`，
而 Cocoa 会转发 QuartzCore，`CAMetalLayer` 直接可用。

这个失败只在干净 checkout 上出现。开发机的 `build/src/mpv` 是历史遗留的
「补丁已应用」状态，所以本机一直没暴露——CI 上第一次跑就撞上了。

以后再给 mpv 打补丁时，注意两点：

- **在干净 checkout 上验证**：`git clone` 一份到临时目录，`git apply --check` 过一遍。
  本机 `build/src/mpv` 可能已经带着上次的改动，不能作为验证依据。
- **补丁要跟着 mpv commit 走**：`MPV_COMMIT` 在 `scripts/build-deps-macos.sh` 里，
  换 commit 时补丁的上下文行很可能对不上，要么更新补丁要么删掉。
