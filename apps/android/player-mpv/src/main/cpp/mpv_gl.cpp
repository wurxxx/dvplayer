// libmpv + EGL/OpenGL ES 渲染层（A4 最小出画 + A5 HDR 输出）。
//
// 结构：
//   - mpv 的 event 线程独立跑（mpv_wait_event 会阻塞）；
//   - EGLDisplay / EGLContext / EGLSurface 与 mpv_render_context 全部归渲染线程所有，
//     attach/detach 只是把 Surface 投递给渲染线程，避免跨线程 makeCurrent；
//   - mpv_render_context 的 update 回调只置标志 + 唤醒，真正绘制在渲染线程里。
//
// HDR：事件线程监听 video-params/primaries 与 gamma，算出目标 dataspace；
// 渲染线程据此重建 EGLSurface（EGL_GL_COLORSPACE_BT2020_PQ_EXT 等）并调用
// ANativeWindow_setBuffersDataSpace。两者必须一起做，只改其中一个不会真的进 HDR。
#include <jni.h>

#include <android/data_space.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <dlfcn.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>

#include <mpv/client.h>
#include <mpv/render_gl.h>

// JNI_OnLoad 里把 JavaVM 交给 ffmpeg（libavcodec/jni.h 的 av_jni_set_java_vm）。
// ffmpeg 头没有 extern "C" 守卫，C++ 里包含必须自己包，否则链接找 mangled 符号。
extern "C" {
#include <libavcodec/jni.h>
}

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <initializer_list>
#include <alloca.h>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define LOG_TAG "DvMpv"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

// ffmpeg 的 mediacodec wrapper 靠 av_jni_get_java_vm() 拿 JVM：没人注册就报
// "No Java virtual machine has been registered"，硬解整条失败，4K 片回软解扛不住
// （有声无画）。System.loadLibrary("dvplayer_mpv") 会触发 JNI_OnLoad，在这里把 VM
// 一次性交给 ffmpeg；注册过后再设别的 VM 会报错，所以只调这一次。
JavaVM *g_vm = nullptr;

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void * /*reserved*/) {
    g_vm = vm;
    const int err = av_jni_set_java_vm(vm, nullptr);
    if (err < 0) {
        LOGE("av_jni_set_java_vm 失败（%d），硬解不可用", err);
    } else {
        LOGI("JavaVM 已注册给 ffmpeg，mediacodec 硬解可用");
    }
    return JNI_VERSION_1_6;
}

namespace {

constexpr int32_t kDataspaceSrgb = ADATASPACE_SRGB;
// ADATASPACE_* 在 API 28 才进 NDK 头，这里是同名的字面值，运行时由系统解释。
constexpr int32_t kDataspaceBt2020Pq = ADATASPACE_BT2020_PQ;
constexpr int32_t kDataspaceBt2020Hlg = ADATASPACE_BT2020_HLG;

void *egl_proc_address(void *ctx, const char *name) {
    (void)ctx;
    return reinterpret_cast<void *>(eglGetProcAddress(name));
}

// ANativeWindow_setBuffersDataSpace 是 __INTRODUCED_IN(28)，minSdk 是 26，
// 直接调用会链接失败，所以运行时 dlsym。
using SetBuffersDataSpaceFn = int32_t (*)(ANativeWindow *, int32_t);

SetBuffersDataSpaceFn set_buffers_dataspace() {
    static SetBuffersDataSpaceFn fn = [] {
        void *lib = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
        if (!lib) {
            return static_cast<SetBuffersDataSpaceFn>(nullptr);
        }
        return reinterpret_cast<SetBuffersDataSpaceFn>(
            dlsym(lib, "ANativeWindow_setBuffersDataSpace"));
    }();
    return fn;
}

// 静态 HDR 元数据走 EGL 的 surface 扩展，随 buffer 一起交给 SurfaceFlinger：
//   EGL_EXT_surface_SMPTE2086_metadata / EGL_EXT_surface_CTA861_3_metadata
// 这比 ASurfaceControl_* 可靠：后者只能建一个 child layer，元数据挂不在
// SurfaceView 自己的 buffer layer 上，SF 侧的 `hdr metadata types` 仍是 0。
// HDR10+ 的动态元数据（ST2094-40）没有公开写入接口，必须走平台解码器（Media3）。
// 常量用 NDK eglext.h 里的 EGL_SMPTE2086_*_EXT / EGL_CTA861_3_*_EXT。

/** eglSurfaceAttrib 的浮点属性要按 IEEE-754 位模式塞进 EGLint。 */
EGLint float_bits(float v) {
    EGLint out = 0;
    static_assert(sizeof(out) == sizeof(v), "float 与 EGLint 尺寸不一致");
    memcpy(&out, &v, sizeof(out));
    return out;
}

struct Player {
    mpv_handle *mpv = nullptr;
    mpv_render_context *render = nullptr;

    // vo=mediacodec_embed 模式（TV 盒子跳过 GPU）：mpv 的 MediaCodec 直接解码输出到
    // Surface（SurfaceFlinger 合成），不走 EGL / mpv_render_context。wid 必须是 Java
    // Surface 对象的 JNI 引用（ffmpeg 的 MediaCodec 用 ANativeWindow_fromSurface 取窗），
    // 不是 ANativeWindow*。attach/detach 时经由 pending_* 交渲染线程切换。
    std::atomic<bool> embed{false};
    jobject embed_surface = nullptr;       // 全局引用（NewGlobalRef 后在渲染线程持有）
    bool embed_active = false;             // 渲染线程：当前 vo=mediacodec_embed + wid 已设
    jobject pending_surface = nullptr;     // attach 投递的全局引用，渲染线程接管或释放
    bool detach_surface = false;
    int pending_generation = 0;            // 每次 attach/detach 递增：旧世代攒下的 pending_file 作废
    int ready_generation = 0;              // 渲染线程：当前 embed VO 就绪的世代
    // 渲染线程通过 mpv_command_async 让事件线程改 vo/wid/hwdec，等 COMMAND_REPLY 再继续。
    std::mutex vo_mu;
    std::condition_variable vo_cv;
    bool vo_reply_done = false;
    int vo_reply_error = 0;
    unsigned long long vo_reply_id = 0;

    std::thread render_thread;
    std::thread event_thread;
    // 线程退出标志：destroy 有界等它们收尾用。内核活锁时线程可能永远卡在 mpv
    // 调用里，标志置不上——destroy 等不到就 detach 并泄漏，不陪葬调用线程。
    std::atomic<bool> render_done{false};
    std::atomic<bool> event_done{false};

    // attach / detach 与渲染线程之间的交接口
    std::mutex mu;
    std::condition_variable cv;
    ANativeWindow *pending_window = nullptr;  // 非空表示要换窗口
    bool detach_requested = false;
    std::atomic<bool> quit{false};
    std::atomic<bool> redraw{false};

    // GL 就绪前 loadfile 会让 mpv 认为「没有视频输出」，只播音频；
    // 所以先把文件攒起来，等 render context 建好再真正加载。
    std::string pending_file;
    bool has_pending = false;
    int file_generation = 0;               // 与 pending_file 同世代的 pending_generation 值
    int pending_width = 0;
    int pending_height = 0;
    // loadfile 是否真的交给 mpv 了（GL 就绪前会一直攒着）。Kotlin 侧的起播
    // 看门狗靠它区分「还没开始打开」和「打开失败退回 idle」。
    std::atomic<bool> file_issued{false};
    // mpv 是否真的打开了当前文件（MPV_EVENT_FILE_LOADED 置位）。Kotlin 侧的 DV
    // 补判窗从这里起算：loadfile 要等 GL 就绪 / 暂存释放 / HTTP open，从 load()
    // 起算 5 秒余量太少（实测 0.47s，慢机必越过）。play() 复位，换片不串。
    std::atomic<bool> file_loaded{false};
    // 实际渲染出的视频帧数：只计带 MPV_RENDER_UPDATE_FRAME 的帧（force_render
    // 重画旧缓冲区不算）。补判的「首帧前不放弃」闸门用它；play() 清零。
    std::atomic<uint64_t> video_frames{0};

    // 最近一次打开 / 播放失败的原因：错误级日志，或 end-file 的 error。
    // 事件线程写，JNI 读走即清空，给界面显示「为什么播不了」。
    std::mutex err_mu;
    std::string last_error;

    // 事件线程写、渲染线程读
    std::atomic<int32_t> desired_dataspace{kDataspaceSrgb};
    // HDR 直出开关：false 时 mpv 做 HDR→SDR tone mapping，surface 固定 sRGB。
    std::atomic<bool> hdr_passthrough{true};
    // 设备 / 窗口给不了 HDR surface（EGL 没有 colorspace 扩展，或创建失败）。
    // 一旦置位就不要再打开直出：把 PQ 画进 sRGB 缓冲区会整屏偏色。
    std::atomic<bool> hdr_surface_unavailable{false};
    // 当前片源是杜比视界。只有 DV 走 SDR 时才需要 BL-only 补偿（MediaCodec 只给
    // 基础层、没有 RPU）；普通 HDR10 套上去会把暗部压死（gamma=-13 的锅）。
    std::atomic<bool> is_dolby_vision{false};
    // DV profile（Java 层传入）：5 = P5，必走软解，解码器带 RPU/DOVI side data
    // （decoder format dolbyvision），libplacebo 已正确 reshape，不套 BL-only 补偿；
    // 7/8 = 硬解 BL-only，MediaCodec 丢 RPU/DOVI side data，画面发灰需补偿；-1 = 非 DV。
    std::atomic<int> dv_profile{-1};
    std::atomic<bool> surface_dirty{false};
    std::string primaries;
    std::string gamma;

    // 以下只允许渲染线程访问
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    EGLConfig config = nullptr;
    ANativeWindow *window = nullptr;  // 持有引用，直到 detach
    bool hdr_static_applied = false;
    int32_t applied_dataspace = -1;
    int32_t surface_dataspace = kDataspaceSrgb;
    int width = 0;
    int height = 0;
    // 换 surface / 换 colorspace 后即使没有新帧也要重画一次，否则 PiP 缩放
    // 或 HDR 切换后画面会停在黑的缓冲区上。只在渲染线程读写。
    bool force_render = false;
    // 「渲染第 N 帧」日志已经打到第几帧（只打前 3 帧）。原来用进程级 static，
    // 多实例会互相吃掉日志配额；改成每播放器各记各的。只在渲染线程读写。
    uint64_t logged_frames = 0;
    std::atomic<bool> gl_ready{false};
    bool has_pq_colorspace = false;
    bool has_hlg_colorspace = false;
    bool has_gl_colorspace = false;
    bool has_smpte2086_meta = false;
    bool has_cta861_meta = false;
};

/** bridge 线程可用（JNI_OnLoad 已保存 JavaVM）。 */
JNIEnv *attach_render_thread() {
    if (!g_vm) {
        LOGE("JavaVM 未保存，embed 模式不可用");
        return nullptr;
    }
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        return env;
    }
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
        LOGE("AttachCurrentThread 失败");
        return nullptr;
    }
    return env;
}

void delete_global_ref(jobject ref) {
    if (!ref) {
        return;
    }
    JNIEnv *env = attach_render_thread();
    if (env) {
        env->DeleteGlobalRef(ref);
    }
}

void on_render_update(void *ctx) {
    auto *p = static_cast<Player *>(ctx);
    p->redraw.store(true, std::memory_order_release);
    p->cv.notify_one();
}

bool init_egl(Player *p) {
    if (p->display != EGL_NO_DISPLAY) {
        return true;
    }

    p->display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (p->display == EGL_NO_DISPLAY) {
        LOGE("eglGetDisplay 失败: 0x%x", eglGetError());
        return false;
    }
    if (!eglInitialize(p->display, nullptr, nullptr)) {
        LOGE("eglInitialize 失败: 0x%x", eglGetError());
        p->display = EGL_NO_DISPLAY;
        return false;
    }

    const char *exts = eglQueryString(p->display, EGL_EXTENSIONS);
    p->has_gl_colorspace = exts && strstr(exts, "EGL_KHR_gl_colorspace");
    p->has_pq_colorspace = exts && strstr(exts, "EGL_EXT_gl_colorspace_bt2020_pq");
    p->has_hlg_colorspace = exts && strstr(exts, "EGL_EXT_gl_colorspace_bt2020_hlg");
    p->has_smpte2086_meta = exts && strstr(exts, "EGL_EXT_surface_SMPTE2086_metadata");
    p->has_cta861_meta = exts && strstr(exts, "EGL_EXT_surface_CTA861_3_metadata");
    if (exts) {
        LOGI("EGL 扩展: %.*s", 900, exts);
    }

    const EGLint attribs[] = {
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_ALPHA_SIZE, 8,
        EGL_NONE,
    };
    EGLint num_configs = 0;
    if (!eglChooseConfig(p->display, attribs, &p->config, 1, &num_configs) || num_configs < 1) {
        LOGE("eglChooseConfig 失败: 0x%x", eglGetError());
        return false;
    }

    const EGLint ctx_attribs[] = {EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE};
    p->context = eglCreateContext(p->display, p->config, EGL_NO_CONTEXT, ctx_attribs);
    if (p->context == EGL_NO_CONTEXT) {
        LOGE("eglCreateContext 失败: 0x%x", eglGetError());
        return false;
    }
    LOGI("EGL 就绪: %s · PQ colorspace %s · HLG colorspace %s",
         eglQueryString(p->display, EGL_VERSION), p->has_pq_colorspace ? "有" : "无",
         p->has_hlg_colorspace ? "有" : "无");
    return true;
}

void load_file(Player *p, const std::string &url) {
    const char *args[] = {"loadfile", url.c_str(), nullptr};
    int err = mpv_command(p->mpv, args);
    if (err < 0) {
        LOGE("loadfile 失败: %s", mpv_error_string(err));
    } else {
        LOGI("loadfile %s", url.c_str());
        p->file_issued.store(true, std::memory_order_release);
    }
}

bool create_render_context(Player *p) {
    if (p->render) {
        return true;
    }
    mpv_opengl_init_params init_params = {egl_proc_address, nullptr};
    int advanced = 1;
    const char *backend = "gpu-next";
    // 必须显式要 gpu-next：走默认探测时，gpu-next 初始化失败会被**静默**回退到
    // 老的 gpu 渲染器，而老渲染器会把 DV 映射剥掉（P5 直接渲染成绿紫），
    // HDR10+ / target-colorspace-hint 也不完整。失败时再用默认后端兜底，
    // 但会把原因打进日志。
    mpv_render_param params[] = {
        {MPV_RENDER_PARAM_API_TYPE, const_cast<char *>(MPV_RENDER_API_TYPE_OPENGL)},
        {MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, &init_params},
        {MPV_RENDER_PARAM_ADVANCED_CONTROL, &advanced},
        {MPV_RENDER_PARAM_RENDERER, const_cast<char *>(backend)},
        {MPV_RENDER_PARAM_INVALID, nullptr},
    };
    int err = mpv_render_context_create(&p->render, p->mpv, params);
    if (err < 0) {
        LOGE("mpv_render_context_create(gpu-next) 失败: %s", mpv_error_string(err));
        mpv_render_param fallback[] = {
            {MPV_RENDER_PARAM_API_TYPE, const_cast<char *>(MPV_RENDER_API_TYPE_OPENGL)},
            {MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, &init_params},
            {MPV_RENDER_PARAM_ADVANCED_CONTROL, &advanced},
            {MPV_RENDER_PARAM_INVALID, nullptr},
        };
        err = mpv_render_context_create(&p->render, p->mpv, fallback);
        if (err < 0) {
            LOGE("mpv_render_context_create 失败: %s", mpv_error_string(err));
            return false;
        }
        LOGE("已回退默认渲染后端（DV / HDR10+ 会不完整）");
    }
    mpv_render_context_set_update_callback(p->render, on_render_update, p);
    return true;
}

/**
 * 设备 / 窗口给不了 HDR surface：把 mpv 切回 SDR tone mapping。
 * 只改 surface dataspace 是不够的——mpv 若还按 target-colorspace-hint=yes 输出
 * PQ，画面会被当成 sRGB 解释，整屏发灰 / 偏色（模拟器 SwiftShader 就是这种）。
 * 只在渲染线程（重建 surface 时）调用，此时不在 mpv_render_context_render 里。
 */
void force_sdr_output(Player *p, const char *why) {
    p->hdr_surface_unavailable.store(true, std::memory_order_release);
    if (!p->hdr_passthrough.exchange(false, std::memory_order_acq_rel)) {
        // 已经是 SDR：surface 本来就是 sRGB，直接返回。
        p->desired_dataspace.store(kDataspaceSrgb, std::memory_order_release);
        return;
    }
    int err = 0;
    // 与 macOS 产品播放器（MpvEngine.swift）同一条 HDR→SDR 链路：曲线用
    // `tone-mapping=mobius`，prim / trc / compute-peak 走 auto（SDR surface 就是
    // sRGB，gpu-next 自己从 swapchain 推）。`target-peak` 不照抄 Mac 的 100：
    // 同一个值在 Android 上实测偏亮（中位 190 vs Mac 141），按 Mac 参考帧校准到 300。
    // 这些属性必须在这里设：Kotlin 侧在 load 前 setProperty 写不进去（读回仍是 auto）。
    err |= mpv_set_property_string(p->mpv, "target-colorspace-hint", "no");
    err |= mpv_set_property_string(p->mpv, "target-prim", "auto");
    err |= mpv_set_property_string(p->mpv, "target-trc", "auto");
    err |= mpv_set_property_string(p->mpv, "tone-mapping", "mobius");
    err |= mpv_set_property_string(p->mpv, "target-peak", "300");
    err |= mpv_set_property_string(p->mpv, "hdr-compute-peak", "auto");
    // surface 已经是 sRGB，不需要再走一次 surface_dirty 重建。
    p->desired_dataspace.store(kDataspaceSrgb, std::memory_order_release);
    LOGW("%s：改由 mpv 做 HDR→SDR tone mapping（err=%d）", why, err);
}

/**
 * dataspace → EGL surface 的 GL colorspace；0 表示不带 colorspace 属性建面。
 *
 * SDR 必须返回 0（无属性）。传 EGL_GL_COLORSPACE_SRGB_KHR 会让驱动把默认
 * framebuffer 当 sRGB 目标，而 gpu-next 写进去的已经是 sRGB 编码值，硬件再
 * 编码一次 —— 黑位被抬没、整幅发白（NE2210 实测 p1 21→76、p50 108→171，
 * 正好等于把参考帧再编码一次 sRGB）。mpv 官方 Android 后端（context_android.c）
 * 也是无属性建面；HBY 5502 没有这个扩展、走无属性，所以一直是对的。
 */
EGLint egl_colorspace_for(Player *p, int32_t dataspace) {
    if (dataspace == kDataspaceBt2020Pq && p->has_pq_colorspace) {
        return EGL_GL_COLORSPACE_BT2020_PQ_EXT;
    }
    if (dataspace == kDataspaceBt2020Hlg && p->has_hlg_colorspace) {
        return EGL_GL_COLORSPACE_BT2020_HLG_EXT;
    }
    return 0;
}

/** 用指定 colorspace 重建 EGLSurface（换窗口、切 HDR 都走这里）。 */
bool rebuild_surface(Player *p, EGLint colorspace) {
    if (!init_egl(p)) {
        return false;
    }
    if (!p->window) {
        return false;
    }

    // 没有 EGL_KHR_gl_colorspace 就等于没有任何 colorspace 能力：连 SRGB 属性都
    // 传不进去（会 EGL_BAD_ATTRIBUTE），只能无属性建面。这时必须让 mpv 做
    // tone mapping，否则 PQ 数据被当成 sRGB 显示。
    if (!p->has_gl_colorspace) {
        force_sdr_output(p, "EGL 无 EGL_KHR_gl_colorspace");
        colorspace = 0;
    }

    if (p->surface != EGL_NO_SURFACE) {
        eglMakeCurrent(p->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(p->display, p->surface);
        p->surface = EGL_NO_SURFACE;
    }

    EGLint used_colorspace = colorspace;
    // colorspace == 0 是 SDR 的常规路径：无属性建面，让默认 framebuffer 保持
    // 线性 RGBA8。带 EGL_GL_COLORSPACE_SRGB_KHR 会被驱动当 sRGB 目标，导致
    // gpu-next 已编码的像素被硬件再编码一次（见 egl_colorspace_for 的注释）。
    // 设备没有 EGL_KHR_gl_colorspace 时，EGL_GL_COLORSPACE_KHR 这个属性本身
    // 就是非法的（EGL_BAD_ATTRIBUTE），也必须无属性建面。早期版本这里先试一次
    // 带属性的、再试一次带 SRGB 属性的，两次都失败后才无属性建面：MTK 等驱动
    // 在被拒绝两次后窗口会进入坏状态，最后连无属性创建都返回 EGL_BAD_ALLOC，
    // 整条 HDR / SDR 出画路径直接断掉（HBY 5502 实测）。
    if (!p->has_gl_colorspace || colorspace == 0) {
        p->surface = eglCreateWindowSurface(p->display, p->config, p->window, nullptr);
        if (p->surface == EGL_NO_SURFACE) {
            LOGE("eglCreateWindowSurface(无属性) 失败: 0x%x", eglGetError());
            return false;
        }
        used_colorspace = 0;
    } else {
        const EGLint attribs[] = {EGL_GL_COLORSPACE_KHR, colorspace, EGL_NONE};
        p->surface = eglCreateWindowSurface(p->display, p->config, p->window, attribs);
        if (p->surface == EGL_NO_SURFACE) {
            const EGLint first_err = eglGetError();
            LOGE("eglCreateWindowSurface(colorspace 0x%x) 失败: 0x%x，改用无属性创建",
                 colorspace, first_err);
            // 无属性建面 = SDR：必须让 mpv 做 tone mapping，别把 PQ 塞进线性面。
            p->surface = eglCreateWindowSurface(p->display, p->config, p->window, nullptr);
            if (p->surface == EGL_NO_SURFACE) {
                LOGE("无属性创建也失败: 0x%x", eglGetError());
                return false;
            }
            used_colorspace = 0;
            force_sdr_output(p, "HDR colorspace 创建失败，回退无属性 SDR surface");
        }
    }

    if (used_colorspace == EGL_GL_COLORSPACE_BT2020_PQ_EXT) {
        p->surface_dataspace = kDataspaceBt2020Pq;
    } else if (used_colorspace == EGL_GL_COLORSPACE_BT2020_HLG_EXT) {
        p->surface_dataspace = kDataspaceBt2020Hlg;
    } else {
        p->surface_dataspace = kDataspaceSrgb;
    }
    // 想要 HDR 却只拿到无属性 / sRGB 面（扩展在、但窗口/驱动不认这个 colorspace）：
    // 同样不能让 mpv 继续按 PQ 直出，否则整屏偏色。
    if (colorspace != 0 && p->surface_dataspace == kDataspaceSrgb) {
        force_sdr_output(p, "HDR colorspace 创建失败，回退无属性 SDR surface");
    }
    if (!eglMakeCurrent(p->display, p->surface, p->surface, p->context)) {
        LOGE("eglMakeCurrent 失败: 0x%x", eglGetError());
        return false;
    }

    p->applied_dataspace = -1;  // 强制重新设置 window dataspace
    p->hdr_static_applied = false;
    p->force_render = true;
    p->gl_ready.store(create_render_context(p), std::memory_order_release);
    p->redraw.store(true, std::memory_order_release);
    LOGI("EGLSurface 重建：colorspace 0x%x（0=无属性）· %dx%d", used_colorspace, p->width,
         p->height);
    return p->gl_ready.load(std::memory_order_acquire);
}

/**
 * 把片源的静态 HDR 元数据挂到 EGLSurface 上（SMPTE2086 / CTA861_3 扩展）。
 * 元数据随 buffer 一起进 SurfaceFlinger，`dumpsys SurfaceFlinger --layers`
 * 能看到 hdr metadata types。动态 HDR10+ 不在这里：平台没有公开写入接口，
 * 只能走平台解码器（Media3）。
 * 返回 true 表示已经写入；false 会在下一帧重试（属性可能还没就绪）。
 */
bool apply_static_hdr(Player *p) {
    // PQ 与 HLG 都试：EGL_EXT_surface_SMPTE2086_metadata 在多数实现上只对
    // PQ surface 生效，HLG 写入会被忽略，但先写上去由显示端决定。
    if (p->surface_dataspace == kDataspaceSrgb || !p->hdr_passthrough.load()) {
        return false;
    }
    if (p->surface == EGL_NO_SURFACE || !p->has_smpte2086_meta) {
        return false;
    }

    // mpv 的属性读取是线程安全的，直接在渲染线程取当前值。
    auto read_prop = [p](const char *name) -> float {
        double value = 0.0;
        if (mpv_get_property(p->mpv, name, MPV_FORMAT_DOUBLE, &value) < 0) {
            return 0.0f;
        }
        return static_cast<float>(value);
    };
    const float max_luma = read_prop("video-params/max-luma");
    const float min_luma = read_prop("video-params/min-luma");
    const float max_cll = read_prop("video-params/max-cll");
    const float max_fall = read_prop("video-params/max-fall");
    if (!(max_luma > 0.0f)) {
        return false;
    }
    // 10000 是 PQ 的名义峰值，也就是「元数据缺失」时 libplacebo 填的默认值，
    // 不是片源的真实峰值。写进 EGL 会让显示端按 10000 尼特做 tone mapping，
    // 整幅画面被压暗、发灰（DV P7 的 BL 硬解实测平均亮度只有软解的 40%）。
    // 这种情况什么都不写：显示端对「没有静态元数据的 HDR10」按默认约 1000
    // 尼特处理，肉眼与参考一致。
    if (max_luma >= 9999.0f && max_cll <= 0.0f && max_fall <= 0.0f) {
        LOGI("静态 HDR 元数据缺失（max=%.0f 只是 PQ 名义峰值），不写，交给显示端默认",
             max_luma);
        return true;  // 已经决定，不再逐帧重试
    }

    auto set_f = [p](EGLint attr, float value) {
        if (!eglSurfaceAttrib(p->display, p->surface, attr, float_bits(value))) {
            LOGW("eglSurfaceAttrib 0x%x 失败: 0x%x", attr, eglGetError());
        }
    };

    // BT.2020 主色 + D65。片源是 HDR10，这里报的就是容器色域。
    set_f(EGL_SMPTE2086_DISPLAY_PRIMARY_RX_EXT, 0.708f);
    set_f(EGL_SMPTE2086_DISPLAY_PRIMARY_RY_EXT, 0.292f);
    set_f(EGL_SMPTE2086_DISPLAY_PRIMARY_GX_EXT, 0.170f);
    set_f(EGL_SMPTE2086_DISPLAY_PRIMARY_GY_EXT, 0.797f);
    set_f(EGL_SMPTE2086_DISPLAY_PRIMARY_BX_EXT, 0.131f);
    set_f(EGL_SMPTE2086_DISPLAY_PRIMARY_BY_EXT, 0.046f);
    set_f(EGL_SMPTE2086_WHITE_POINT_X_EXT, 0.3127f);
    set_f(EGL_SMPTE2086_WHITE_POINT_Y_EXT, 0.3290f);
    set_f(EGL_SMPTE2086_MAX_LUMINANCE_EXT, max_luma);
    // min_luma 为 0 表示未知，用一个很小的正数表示「接近纯黑」。
    set_f(EGL_SMPTE2086_MIN_LUMINANCE_EXT, min_luma > 0.0f ? min_luma : 0.0001f);
    if (p->has_cta861_meta && (max_cll > 0.0f || max_fall > 0.0f)) {
        set_f(EGL_CTA861_3_MAX_CONTENT_LIGHT_LEVEL_EXT, max_cll);
        set_f(EGL_CTA861_3_MAX_FRAME_AVERAGE_LEVEL_EXT, max_fall);
    }
    LOGI("静态 HDR 元数据(EGL)：max=%.0f min=%.4f cll=%.0f fall=%.0f", max_luma, min_luma,
         max_cll, max_fall);
    return true;
}

/** 第一次拿到 window：存引用并建面。 */
bool install_window(Player *p, ANativeWindow *win, int w, int h) {
    if (p->window) {
        ANativeWindow_release(p->window);
    }
    p->window = win;
    p->width = w;
    p->height = h;
    return rebuild_surface(p, egl_colorspace_for(p, p->desired_dataspace.load()));
}

void release_surface(Player *p) {
    if (p->display == EGL_NO_DISPLAY) {
        return;
    }
    eglMakeCurrent(p->display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (p->surface != EGL_NO_SURFACE) {
        eglDestroySurface(p->display, p->surface);
        p->surface = EGL_NO_SURFACE;
    }
    p->gl_ready.store(false, std::memory_order_release);
}

void draw_frame(Player *p) {
    if (!p->render || !p->gl_ready.load(std::memory_order_acquire)) {
        return;
    }
    if (!eglMakeCurrent(p->display, p->surface, p->surface, p->context)) {
        LOGE("渲染线程 makeCurrent 失败: 0x%x", eglGetError());
        return;
    }

    // dataspace 要在分配新 buffer 之前设好，新的一帧才会带 HDR 标记。
    const int32_t ds = p->surface_dataspace;
    if (p->window && ds != p->applied_dataspace) {
        auto fn = set_buffers_dataspace();
        if (fn) {
            int32_t err = fn(p->window, ds);
            if (err == 0) {
                p->applied_dataspace = ds;
                LOGI("window dataspace -> 0x%x", ds);
            } else {
                LOGW("setBuffersDataSpace(0x%x) 失败: %d", ds, err);
            }
        }
    }

    const uint64_t flags = mpv_render_context_update(p->render);
    // 新 surface 是未初始化的缓冲区；没有新帧时手动重画上一帧。
    if (!(flags & MPV_RENDER_UPDATE_FRAME) && !p->force_render) {
        return;
    }
    p->force_render = false;

    mpv_opengl_fbo fbo{0, p->width, p->height, 0};
    int flip_y = 1;
    mpv_render_param params[] = {
        {MPV_RENDER_PARAM_OPENGL_FBO, &fbo},
        {MPV_RENDER_PARAM_FLIP_Y, &flip_y},
        {MPV_RENDER_PARAM_INVALID, nullptr},
    };
    int err = mpv_render_context_render(p->render, params);
    if (err < 0) {
        LOGE("mpv_render_context_render 失败: %s", mpv_error_string(err));
        return;
    }
    // 静态元数据要在 swap 之前挂到 EGLSurface 上，才会随这一帧的 buffer 走。
    // 属性还没就绪（max_luma 为 0）时返回 false，下一帧再试。
    if (!p->hdr_static_applied && p->surface_dataspace != kDataspaceSrgb &&
        p->hdr_passthrough.load(std::memory_order_acquire)) {
        p->hdr_static_applied = apply_static_hdr(p);
    }
    eglSwapBuffers(p->display, p->surface);
    // advanced control 打开时必须报告 swap，否则 mpv 的帧调度会停摆。
    mpv_render_context_report_swap(p->render);

    // 计数放在 swap 之后：带 MPV_RENDER_UPDATE_FRAME 的才是真出来的新帧
    // （force_render 只是重画旧缓冲区）。DV 补判的「首帧前不放弃」闸门读它。
    if (flags & MPV_RENDER_UPDATE_FRAME) {
        p->video_frames.fetch_add(1, std::memory_order_release);
    }
    if (p->logged_frames < 3) {
        ++p->logged_frames;
        LOGI("渲染第 %llu 帧 flags=0x%llx dataspace=0x%x",
             static_cast<unsigned long long>(p->logged_frames),
             static_cast<unsigned long long>(flags), p->applied_dataspace);
    }
}

/**
 * 渲染线程：启用 vo=mediacodec_embed + wid=Surface 的 JNI 全局引用。
 * 接管 surf 的所有权（disable_embed_vo / 析构时释放）。
 */
/**
 * 渲染线程不能直接调 mpv_set_property_string / mpv_command：mpv 的 core 锁被
 * 事件线程攥着（mpv_wait_event 期间持锁），只有事件线程自己能安全改属性。
 * 这里把一条 mpv 命令 async 排队给事件线程、等 COMMAND_REPLY 再返回（有界 3s）。
 */
bool run_cmd_on_core(Player *p, std::initializer_list<const char *> args, const char *what) {
    const char **argv = static_cast<const char **>(alloca((args.size() + 1) * sizeof(char *)));
    size_t i = 0;
    for (const char *a : args) {
        argv[i++] = a;
    }
    argv[i] = nullptr;
    unsigned long long my_id = 0;
    {
        std::lock_guard<std::mutex> lock(p->vo_mu);
        my_id = ++p->vo_reply_id;
        p->vo_reply_done = false;
        p->vo_reply_error = 0;
    }
    int err = mpv_command_async(p->mpv, my_id, argv);
    if (err < 0) {
        LOGE("%s: mpv_command_async 失败: %s", what, mpv_error_string(err));
        return false;
    }
    std::unique_lock<std::mutex> lock(p->vo_mu);
    bool replied = p->vo_cv.wait_for(lock, std::chrono::seconds(3),
                                     [p] { return p->vo_reply_done; });
    if (!replied) {
        LOGE("%s: 等事件线程回复超时", what);
        return false;
    }
    if (p->vo_reply_error < 0) {
        LOGE("%s: 命令失败: %s", what, mpv_error_string(p->vo_reply_error));
        return false;
    }
    return true;
}

void disable_embed_vo(Player *p);

void enable_embed_vo(Player *p, jobject surf, int generation) {
    if (!attach_render_thread()) {
        delete_global_ref(surf);
        return;
    }
    if (p->embed_surface) {
        delete_global_ref(p->embed_surface);
        p->embed_surface = nullptr;
    }
    p->embed_surface = surf;
    {
        std::lock_guard<std::mutex> lock(p->mu);
        p->embed_active = false;
        p->ready_generation = 0;
    }
    p->gl_ready.store(false, std::memory_order_release);
    // wid 是 Java Surface 对象引用，ffmpeg 的 MediaCodec 用 ANativeWindow_fromSurface
    // 取窗；这不是 ANativeWindow*，所以 embed 模式在 Kotlin attach 里不调 fromSurface。
    char wid[32];
    snprintf(wid, sizeof(wid), "%lld", static_cast<long long>(reinterpret_cast<intptr_t>(surf)));
    // 顺序：先离开 auto-safe（否则切 vo 时按 auto-safe 重建视频链会选到 RK 必崩的
    // mediacodec-copy）→ wid → vo。wid 与 vo 都带 UPDATE_VO，先设 wid 再设 vo，
    // 由 vo 一次性以新 wid 初始化 VO（mediacodec_embed.preinit 要求 WinID != 0）。
    bool ok = true;
    ok = run_cmd_on_core(p, {"set", "hwdec", "mediacodec"}, "set hwdec") && ok;
    ok = run_cmd_on_core(p, {"set", "wid", wid}, "set wid") && ok;
    ok = run_cmd_on_core(p, {"set", "vo", "mediacodec_embed"}, "set vo") && ok;
    if (!ok) {
        LOGE("embed VO 启用失败（wid=%s），回滚到 libmpv", wid);
        disable_embed_vo(p);
        return;
    }
    {
        std::lock_guard<std::mutex> lock(p->mu);
        p->embed_active = true;
        p->ready_generation = generation > 0 ? generation : 1;
    }
    p->gl_ready.store(true, std::memory_order_release);
    LOGI("embed VO 启用：wid=%s vo=mediacodec_embed hwdec=mediacodec（ok=1）", wid);
}

/** 渲染线程：关掉 embed VO（先把 vo 还原再清 wid，再释放 Surface 全局引用）。 */
void disable_embed_vo(Player *p) {
    if (!p->embed_active && !p->embed_surface) {
        return;
    }
    // 先切回 libmpv 再清 wid：mediacodec_embed 的 preinit 遇到 WinID=0 会 assert。
    bool ok = true;
    ok = run_cmd_on_core(p, {"set", "vo", "libmpv"}, "set vo libmpv") && ok;
    ok = run_cmd_on_core(p, {"set", "wid", "0"}, "set wid 0") && ok;
    ok = run_cmd_on_core(p, {"set", "hwdec", "mediacodec,auto-safe"}, "set hwdec auto-safe") && ok;
    {
        std::lock_guard<std::mutex> lock(p->mu);
        p->embed_active = false;
        p->ready_generation = 0;
    }
    p->gl_ready.store(false, std::memory_order_release);
    if (p->embed_surface) {
        delete_global_ref(p->embed_surface);
        p->embed_surface = nullptr;
    }
    if (!ok) {
        LOGE("embed VO 关闭：部分命令未成功");
    }
    LOGI("embed VO 关闭");
}

/** 取出并加载暂存的文件（GL 就绪前 play 攒下的）。 */
void load_pending_if_ready(Player *p) {
    std::string pending;
    {
        std::lock_guard<std::mutex> guard(p->mu);
        // 文件必须属于当前就绪的 VO 世代：file_generation 不能晚于
        // ready_generation（detach 后新 attach 的世代号更大，旧世代暂存的文件
        // 仍会加载到新 Surface）。
        if (p->has_pending && p->ready_generation > 0 &&
            p->file_generation <= p->ready_generation) {
            pending.swap(p->pending_file);
            p->has_pending = false;
        }
    }
    if (!pending.empty()) {
        LOGI("embed VO 就绪，加载暂存文件 %s", pending.c_str());
        load_file(p, pending);
    }
}

void render_loop(Player *p) {
    std::unique_lock<std::mutex> lock(p->mu);
    while (!p->quit) {
        p->cv.wait(lock, [p] {
            return p->quit || p->pending_window != nullptr || p->pending_surface != nullptr ||
                   p->detach_requested || p->detach_surface ||
                   p->surface_dirty.load(std::memory_order_acquire) ||
                   p->redraw.load(std::memory_order_acquire);
        });
        if (p->quit) {
            break;
        }

        ANativeWindow *win = p->pending_window;
        p->pending_window = nullptr;
        const int w = p->pending_width;
        const int h = p->pending_height;
        jobject surf = p->pending_surface;
        p->pending_surface = nullptr;
        const bool detach = p->detach_requested;
        const bool detach_surf = p->detach_surface;
        p->detach_requested = false;
        p->detach_surface = false;
        const int generation = p->pending_generation;
        const bool colorspace_change = p->surface_dirty.exchange(false);
        p->redraw.store(false, std::memory_order_release);
        lock.unlock();

        if (p->embed.load(std::memory_order_acquire)) {
            // embed 模式下不走 EGL：pending_window 只可能是旧队列里残留的，直接放掉。
            // 注意只能在这一支释放：非 embed 的 detach / install_window 分支还要用 win，
            // 提前释放会双重 ANativeWindow_release（会话重建时 attach+detach 同帧入队
            // 就踩中，refcount 归零后 decStrong 空指针崩溃）。
            if (win) {
                ANativeWindow_release(win);
            }
            const bool was_detach = detach_surf || detach;
            if (was_detach) {
                disable_embed_vo(p);
            }
            if (surf) {
                // detach 与 attach 落在同一次唤醒：先关旧 VO，再用新 Surface 重新
                // 启用，不能把新 Surface 当成旧的一起释放。
                enable_embed_vo(p, surf, generation);
            } else if (!was_detach) {
                // 没有新 Surface 的唤醒（colorspace 变化 / redraw 等）：只补加载待播文件。
                load_pending_if_ready(p);
                lock.lock();
                continue;
            }
            load_pending_if_ready(p);
            lock.lock();
            continue;
        }

        if (detach) {
            if (win) {
                ANativeWindow_release(win);
            }
            release_surface(p);
            if (p->window) {
                ANativeWindow_release(p->window);
                p->window = nullptr;
            }
            load_pending_if_ready(p);
        } else if (win != nullptr) {
            install_window(p, win, w, h);
            if (p->gl_ready.load(std::memory_order_acquire)) {
                std::lock_guard<std::mutex> guard(p->mu);
                p->ready_generation = generation > 0 ? generation : 1;
            }
            load_pending_if_ready(p);
        } else if (colorspace_change && p->window) {
            rebuild_surface(p, egl_colorspace_for(p, p->desired_dataspace.load()));
        }

        draw_frame(p);
        lock.lock();
    }
    lock.unlock();

    // embed VO：不建 render context / 不画 EGL，直接把 Surface 交给 MediaCodec。
    if (p->render) {
        // free 之前必须保证本线程持有 current context：libplacebo 的销毁期 GL 调用
        // 依赖调用线程已绑定 context（mpv 建它时不传 make_current 回调）。换内核路径
        // 上 detach 已把 context 解绑、surface 销毁，旧代码在这里无 context 直接
        // free，部分老驱动（PowerVR / Android 9）的 glClientWaitSync 会返回越界值，
        // 触发 libplacebo 断言 abort。surface 已释放时改 surfaceless 绑定
        // （EGL_KHR_surfaceless_context）；绑定失败就放弃 free、泄漏这个 render
        // context——泄漏一个 context 好过无 context 跑销毁 GL。
        EGLSurface draw = p->surface;
        bool current = p->display != EGL_NO_DISPLAY && p->context != EGL_NO_CONTEXT &&
                       eglMakeCurrent(p->display, draw, draw, p->context) == EGL_TRUE;
        if (current) {
            mpv_render_context_free(p->render);
            p->render = nullptr;
        } else {
            LOGW("destroy: GL context 绑定失败 (0x%x)，泄漏 render context 避免销毁崩溃",
                 eglGetError());
        }
    }
    if (p->embed_active) {
        // 退出路径事件线程可能已退，不能阻塞等回复；async 发出去由 core 收尾。
        const char *vo_args[] = {"set", "vo", "libmpv", nullptr};
        const char *wid_args[] = {"set", "wid", "0", nullptr};
        mpv_command_async(p->mpv, 0, vo_args);
        mpv_command_async(p->mpv, 0, wid_args);
        p->embed_active = false;
    }
    if (p->embed_surface) {
        delete_global_ref(p->embed_surface);
        p->embed_surface = nullptr;
    }
    p->render_done.store(true);
    p->cv.notify_all();
}

int32_t pick_dataspace(const std::string &primaries, const std::string &gamma) {
    const bool bt2020 = primaries == "bt.2020" || primaries == "bt2020";
    if (bt2020 && gamma == "pq") {
        return kDataspaceBt2020Pq;
    }
    if (bt2020 && gamma == "hlg") {
        return kDataspaceBt2020Hlg;
    }
    return kDataspaceSrgb;
}

void update_colorspace(Player *p) {
    std::string prim;
    std::string g;
    {
        std::lock_guard<std::mutex> lock(p->mu);
        prim = p->primaries;
        g = p->gamma;
    }
    const bool want_hdr = p->hdr_passthrough.load(std::memory_order_acquire);
    // `target-colorspace-hint=yes` 只对真 HDR（PQ / HLG）有意义：它让 mpv 按
    // 片源的色域 / 传递函数原样输出，交给 HDR surface。SDR 片开着它，BT.2020 的
    // 像素会被原样送进声明为 sRGB（BT.709 色域）的 surface —— 色域错配，广色域
    // SDR 片（prim=bt.2020 gamma=bt.1886）整幅偏亮、偏青。所以 SDR 一律关掉，
    // 让 gpu-next 自己转到 sRGB。
    const bool src_hdr = (g == "pq" || g == "hlg");
    // 直通只有在片源本身就是 HDR 时才成立；SDR 片一律让 gpu-next 转到 sRGB。
    const bool passthrough = want_hdr && src_hdr;
    mpv_set_property_string(p->mpv, "target-colorspace-hint", passthrough ? "yes" : "no");
    const int32_t ds = passthrough ? pick_dataspace(prim, g) : kDataspaceSrgb;
    if (ds != p->desired_dataspace.load(std::memory_order_acquire)) {
        p->desired_dataspace.store(ds, std::memory_order_release);
        p->surface_dirty.store(true, std::memory_order_release);
        LOGI("色彩空间变化：prim=%s gamma=%s hdr=%s hint=%s -> dataspace 0x%x", prim.c_str(),
             g.c_str(), passthrough ? "on" : "sdr", passthrough ? "yes" : "no", ds);
        p->cv.notify_one();
    }
}

void event_loop(Player *p) {
    // 不能用 -1 无限等：destroy 时 mpv_terminate_destroy 在部分驱动 / 平台上
    // 不会唤醒阻塞中的 wait_event，join 就永远回不来（真机 MT6762 实测）。
    // 200ms 超时 + quit 标记，最坏 200ms 就能退出。
    while (!p->quit.load(std::memory_order_acquire)) {
        mpv_event *ev = mpv_wait_event(p->mpv, 0.2);
        switch (ev->event_id) {
        case MPV_EVENT_NONE:
            break;
        case MPV_EVENT_SHUTDOWN:
            LOGI("mpv 已 shutdown");
            return;
        case MPV_EVENT_LOG_MESSAGE: {
            auto *msg = static_cast<mpv_event_log_message *>(ev->data);
            __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "[%s] %s", msg->prefix,
                                msg->text);
            // 只留错误级：warn 里常有「找不到封面」这类不影响播放的噪音。
            if (msg->log_level <= MPV_LOG_LEVEL_ERROR && msg->text && msg->text[0]) {
                std::lock_guard<std::mutex> lock(p->err_mu);
                p->last_error = msg->text;
                // mpv 的日志自带换行。
                while (!p->last_error.empty() &&
                       (p->last_error.back() == '\n' || p->last_error.back() == '\r')) {
                    p->last_error.pop_back();
                }
            }
            break;
        }
        case MPV_EVENT_END_FILE: {
            auto *end = static_cast<mpv_event_end_file *>(ev->data);
            LOGI("播放结束: reason=%d error=%s", end->reason,
                 end->error < 0 ? mpv_error_string(end->error) : "none");
            if (end->reason == MPV_END_FILE_REASON_ERROR && end->error < 0) {
                std::lock_guard<std::mutex> lock(p->err_mu);
                // 日志里的 FFmpeg 原因（如 "Failed to recognize file format."）
                // 比 loading failed 具体，别覆盖它。
                if (p->last_error.empty()) {
                    p->last_error = mpv_error_string(end->error);
                }
            }
            break;
        }
        case MPV_EVENT_FILE_LOADED: {
            // DV 补判窗的锚点：文件真的打开了（demuxer 解析完容器头）。
            p->file_loaded.store(true, std::memory_order_release);
            char *vo = mpv_get_property_string(p->mpv, "current-vo");
            char *hwdec = mpv_get_property_string(p->mpv, "hwdec-current");
            char *pixfmt = mpv_get_property_string(p->mpv, "video-params/pixelformat");
            char *prim = mpv_get_property_string(p->mpv, "video-params/primaries");
            char *gamma = mpv_get_property_string(p->mpv, "video-params/gamma");
            LOGI("file loaded: vo=%s hwdec=%s pixfmt=%s prim=%s gamma=%s", vo ? vo : "?",
                 hwdec ? hwdec : "?", pixfmt ? pixfmt : "?", prim ? prim : "?",
                 gamma ? gamma : "?");
            mpv_free(vo);
            mpv_free(hwdec);
            mpv_free(pixfmt);
            mpv_free(prim);
            mpv_free(gamma);
            break;
        }
        case MPV_EVENT_COMMAND_REPLY: {
            // 异步命令的错误码在 ev->error（mpv_event_command::result 是成功时的
            // 返回值，多数 set 命令是 MPV_FORMAT_NONE）。
            if (ev->error < 0) {
                LOGE("async 命令失败（id %llu）：%s", ev->reply_userdata,
                     mpv_error_string(ev->error));
            }
            {
                std::lock_guard<std::mutex> lock(p->vo_mu);
                if (ev->reply_userdata == p->vo_reply_id && p->vo_reply_id != 0) {
                    p->vo_reply_done = true;
                    p->vo_reply_error = ev->error;
                }
            }
            p->vo_cv.notify_all();
            break;
        }
        case MPV_EVENT_PROPERTY_CHANGE: {
            auto *prop = static_cast<mpv_event_property *>(ev->data);
            if (prop->format != MPV_FORMAT_STRING || !prop->data) {
                break;
            }
            const char *value = *static_cast<char **>(prop->data);
            {
                std::lock_guard<std::mutex> lock(p->mu);
                if (strcmp(prop->name, "video-params/primaries") == 0) {
                    p->primaries = value ? value : "";
                } else if (strcmp(prop->name, "video-params/gamma") == 0) {
                    p->gamma = value ? value : "";
                }
            }
            update_colorspace(p);
            break;
        }
        default:
            break;
        }
    }
    p->event_done.store(true);
    p->cv.notify_all();
}

void set_option(mpv_handle *mpv, const char *name, const char *value) {
    int err = mpv_set_option_string(mpv, name, value);
    if (err < 0) {
        LOGW("option %s=%s 失败: %s", name, value, mpv_error_string(err));
    }
}

/** 等线程的退出标志，最多 ms 毫秒；超时返回 false（调用方 detach 并泄漏）。 */
bool wait_thread_done(Player *p, const std::atomic<bool> &done, int ms) {
    std::unique_lock<std::mutex> lock(p->mu);
    return p->cv.wait_for(lock, std::chrono::milliseconds(ms),
                          [&done] { return done.load(std::memory_order_acquire); });
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_dvplayer_player_mpv_MpvNative_create(JNIEnv *, jobject, jboolean verbose, jboolean embed) {
    auto *p = new Player();
    p->mpv = mpv_create();
    if (!p->mpv) {
        LOGE("mpv_create 失败");
        delete p;
        return 0;
    }

    // 只保留一条渲染路径：OpenGL ES。直通 / 硬解由 A6 之后的策略决定。
    set_option(p->mpv, "config", "no");
    set_option(p->mpv, "terminal", "no");
    set_option(p->mpv, "idle", "yes");
    // embed VO 走 MediaCodec 直出，不经 GPU：音频交给 Android AudioTrack 输出
    // （ao=audiotrack，ffmpeg/系统可用的解码器都走它；`audiotrack` 会被 mpv 选为
    // 默认 ao）。纯 PCM 设备上 AC3/EAC3 由系统音频服务解成 PCM 出 HDMI。
    // 保持 gl 路径默认 ao：GL 路径用 mpv 自己的音频输出链，不受影响。
    if (embed != JNI_FALSE) {
        set_option(p->mpv, "ao", "audiotrack");
    }
    set_option(p->mpv, "vo", "libmpv");
    set_option(p->mpv, "gpu-api", "opengl");
    // Android 上 hwdec 优先 mediacodec（非 -copy）→ 走 mpv 的 aimagereader hwdec
    // （AImageReader → EGLImage → OES 纹理），不经 ffmpeg mediacodec-copy 的
    // ByteBuffer 路径，绕开 Rockchip OMX 在 Rkvpu_Post_OutputFrame 的栈溢出崩溃；
    // 只有 libmpv 编进了 android-media-ndk（build-mpv.sh -Dandroid-media-ndk=enabled）
    // 时才有这个 driver。非 Android 或未编入时保持 auto-safe（= mediacodec-copy）。
    // 用 "mediacodec,auto-safe" 而不是直接 "mediacodec"：如果构建里没有 aimagereader，
    // mpv 会跳过不支持的项，继续按 auto-safe 选，不会直接落软解。
    // embed 模式下 auto-safe 会把 mediacodec-copy 也当白名单候选（RK 上它必崩），
    // 所以 attach 启用 embed 时改设 "mediacodec"（见 enable_embed_vo）。
    set_option(p->mpv, "hwdec", "mediacodec,auto-safe");
    // 默认不启用 embed；JNI attach 时按 mpv_embed 请求切 vo/wid。
    p->embed.store(embed != JNI_FALSE, std::memory_order_release);
    // 起播前先关：真 HDR 片在 FILE_LOADED 之后由 update_colorspace() 按片源的
    // 传递函数决定要不要开（`pq` / `hlg` 才开）。SDR 片必须保持关，否则 BT.2020
    // 的 SDR 内容会被原样塞进 sRGB surface，整幅偏亮偏青。
    set_option(p->mpv, "target-colorspace-hint", "no");
    // ffmpeg 的 https 走静态 mbedTLS。Android 的系统 CA 不在 mbedTLS 的默认
    // 路径里，开校验会让所有 https 直接失败；局域网 NAS 也多为自签证书。
    // 所以默认不校验，需要时用 tls-ca-file（源级开关待接）。
    set_option(p->mpv, "tls-verify", "no");
    set_option(p->mpv, "msg-level", verbose ? "all=v" : "all=warn");
    // 控制层由 Compose 画，mpv 的 OSD（暂停 / seek 时的左上角时间码）要关掉。
    set_option(p->mpv, "osd-level", "0");
    set_option(p->mpv, "osd-on-seek", "no");
    set_option(p->mpv, "osd-duration", "0");

    // libmpv 默认不产生日志事件；默认只要 warn（错误与告警），排障时用 verbose。
    // msg-level 是 pre-parse 选项，只能在 initialize 之前定，不能运行期改。
    mpv_request_log_messages(p->mpv, verbose ? "v" : "warn");

    int err = mpv_initialize(p->mpv);
    if (err < 0) {
        LOGE("mpv_initialize 失败: %s", mpv_error_string(err));
        mpv_terminate_destroy(p->mpv);
        delete p;
        return 0;
    }

    // 色彩属性变化会驱动 EGLSurface / dataspace 切换。
    mpv_observe_property(p->mpv, 1, "video-params/primaries", MPV_FORMAT_STRING);
    mpv_observe_property(p->mpv, 2, "video-params/gamma", MPV_FORMAT_STRING);

    p->event_thread = std::thread(event_loop, p);
    p->render_thread = std::thread(render_loop, p);
    char *version = mpv_get_property_string(p->mpv, "mpv-version");
    LOGI("%s", version ? version : "mpv ?");
    mpv_free(version);
    return reinterpret_cast<jlong>(p);
}

JNIEXPORT void JNICALL
Java_com_dvplayer_player_mpv_MpvNative_attach(JNIEnv *env, jobject, jlong handle,
                                              jobject jsurface, jint width, jint height) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return;
    }
    if (p->embed.load(std::memory_order_acquire)) {
        if (!jsurface) {
            LOGE("embed attach: surface 为空");
            return;
        }
        // embed 模式：Surface 直接给 mpv 的 MediaCodec（经 ffmpeg JNI），
        // wid 是 Surface 对象的 JNI 全局引用（不是 ANativeWindow*）。
        jobject ref = env->NewGlobalRef(jsurface);
        if (!ref) {
            LOGE("NewGlobalRef(surface) 失败");
            return;
        }
        {
            std::lock_guard<std::mutex> lock(p->mu);
            if (p->pending_surface) {
                delete_global_ref(p->pending_surface);
            }
            p->pending_surface = ref;
            p->pending_width = width;
            p->pending_height = height;
            p->pending_generation++;
        }
        p->cv.notify_one();
        return;
    }
    ANativeWindow *win = ANativeWindow_fromSurface(env, jsurface);
    if (!win) {
        LOGE("ANativeWindow_fromSurface 失败");
        return;
    }

    {
        std::lock_guard<std::mutex> lock(p->mu);
        if (p->pending_window) {
            ANativeWindow_release(p->pending_window);
        }
        p->pending_window = win;
        p->pending_width = width;
        p->pending_height = height;
        p->pending_generation++;
    }
    p->cv.notify_one();
}

JNIEXPORT void JNICALL
Java_com_dvplayer_player_mpv_MpvNative_detach(JNIEnv *env, jobject, jlong handle) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return;
    }
    jobject stale_surface = nullptr;
    {
        std::lock_guard<std::mutex> lock(p->mu);
        if (p->embed.load(std::memory_order_acquire)) {
            p->detach_surface = true;
            // 排在 detach 之前、渲染线程还没接管的 attach 已被 detach 作废：释放掉，
            // 免得把一个旧 Surface 当成 detach 之后的新 attach 重新启用。
            stale_surface = p->pending_surface;
            p->pending_surface = nullptr;
        } else {
            p->detach_requested = true;
        }
        p->pending_generation++;
        // 保留 pending_file：起播瞬间 Surface 重建（surfaceDestroyed →
        // surfaceCreated）会话不会重新 play，新 attach 的世代号递增后
        // load_pending_if_ready 满足 file_generation <= ready_generation，
        // 会把暂存的当前 URL 加载到新 Surface。
    }
    if (stale_surface) {
        env->DeleteGlobalRef(stale_surface);
    }
    p->cv.notify_one();
}

JNIEXPORT void JNICALL
Java_com_dvplayer_player_mpv_MpvNative_play(JNIEnv *env, jobject, jlong handle, jstring jurl) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return;
    }
    const char *url = env->GetStringUTFChars(jurl, nullptr);
    std::string copy(url);
    env->ReleaseStringUTFChars(jurl, url);

    // 新的一次打开：清掉上一次留下的原因，免得界面显示旧错误。
    {
        std::lock_guard<std::mutex> lock(p->err_mu);
        p->last_error.clear();
    }
    // DV 补判的两个锚点也按文件复位：文件打开事件与首帧计数（否则上一部的
    // 状态会串到这部——比如上一部已出过首帧，新片还没打开就被当成「首帧已出」）。
    p->file_loaded.store(false, std::memory_order_release);
    p->video_frames.store(0, std::memory_order_release);

    if (p->embed.load(std::memory_order_acquire)) {
        // embed 模式：等 attach 设好 wid/vo 之后由渲染线程加载，这里只是暂存。
        // 若上次 detach 过（Surface 重建），也会等新的 attach 再加载。
        std::string ready;
        {
            std::lock_guard<std::mutex> lock(p->mu);
            if (p->gl_ready.load(std::memory_order_acquire) &&
                p->ready_generation > 0 &&
                p->pending_generation <= p->ready_generation) {
                // 已经就绪：直接加载，不能留下 pending（后续 update_colorspace
                // 唤醒渲染线程会把同一个文件再 load 一次，直接回片头）。
                ready = copy;
                p->pending_file.clear();
                p->has_pending = false;
            } else {
                p->pending_file = copy;
                p->has_pending = true;
                p->file_generation = p->pending_generation;
            }
        }
        if (!ready.empty()) {
            load_file(p, ready);
            return;
        }
        LOGI("embed VO 未就绪，暂存 %s", copy.c_str());
        return;
    }

    // GL 还没就绪就先攒着；install_window 建好 render context 后会加载。
    // 判断和暂存都放在 p->mu 里：否则可能出现「渲染线程刚建好 context、
    // 检查完 has_pending 之后，我们才写入 pending_file」的窗口，文件就不加载了。
    // 与 embed 一致：就绪（且世代不早于当前 VO）时直接加载并清 pending，
    // 否则暂存等 attach 就绪后加载。
    std::string ready;
    {
        std::lock_guard<std::mutex> lock(p->mu);
        if (p->gl_ready.load(std::memory_order_acquire) &&
            p->ready_generation > 0 &&
            p->pending_generation <= p->ready_generation) {
            ready = copy;
            p->pending_file.clear();
            p->has_pending = false;
        } else {
            p->pending_file = copy;
            p->has_pending = true;
            p->file_generation = p->pending_generation;
            LOGI("GL 未就绪，暂存 %s", copy.c_str());
        }
    }
    if (!ready.empty()) {
        load_file(p, ready);
    }
}

JNIEXPORT jstring JNICALL
Java_com_dvplayer_player_mpv_MpvNative_command(JNIEnv *env, jobject, jlong handle,
                                                jobjectArray jargs) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return env->NewStringUTF("handle 为空");
    }

    const jsize count = env->GetArrayLength(jargs);
    std::vector<const char *> args;
    args.reserve(static_cast<size_t>(count) + 1);
    for (jsize i = 0; i < count; ++i) {
        auto *s = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
        args.push_back(env->GetStringUTFChars(s, nullptr));
        env->DeleteLocalRef(s);
    }
    args.push_back(nullptr);

    int err = mpv_command(p->mpv, args.data());
    for (jsize i = 0; i < count; ++i) {
        auto *s = static_cast<jstring>(env->GetObjectArrayElement(jargs, i));
        env->ReleaseStringUTFChars(s, args[static_cast<size_t>(i)]);
        env->DeleteLocalRef(s);
    }

    if (err < 0) {
        return env->NewStringUTF(mpv_error_string(err));
    }
    return nullptr;
}

JNIEXPORT jstring JNICALL
Java_com_dvplayer_player_mpv_MpvNative_setProperty(JNIEnv *env, jobject, jlong handle,
                                                    jstring jname, jstring jvalue) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return env->NewStringUTF("handle 为空");
    }
    const char *name = env->GetStringUTFChars(jname, nullptr);
    const char *value = env->GetStringUTFChars(jvalue, nullptr);
    int err = mpv_set_property_string(p->mpv, name, value);
    env->ReleaseStringUTFChars(jname, name);
    env->ReleaseStringUTFChars(jvalue, value);
    if (err < 0) {
        return env->NewStringUTF(mpv_error_string(err));
    }
    return nullptr;
}

JNIEXPORT jstring JNICALL
Java_com_dvplayer_player_mpv_MpvNative_getProperty(JNIEnv *env, jobject, jlong handle,
                                                    jstring jname) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return nullptr;
    }
    const char *name = env->GetStringUTFChars(jname, nullptr);
    char *value = mpv_get_property_string(p->mpv, name);
    env->ReleaseStringUTFChars(jname, name);
    if (!value) {
        return nullptr;
    }
    jstring result = env->NewStringUTF(value);
    mpv_free(value);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_dvplayer_player_mpv_MpvNative_fileIssued(JNIEnv *, jobject, jlong handle) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return JNI_FALSE;
    }
    return p->file_issued.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

/** mpv 是否真的打开了当前文件（FILE_LOADED 事件）。DV 补判窗的锚点；play() 复位。 */
JNIEXPORT jboolean JNICALL
Java_com_dvplayer_player_mpv_MpvNative_fileLoaded(JNIEnv *, jobject, jlong handle) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return JNI_FALSE;
    }
    return p->file_loaded.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
}

/** 实际渲染出的视频帧数（不含重画旧缓冲区）。补判的「首帧前不放弃」闸门用；play() 清零。 */
JNIEXPORT jlong JNICALL
Java_com_dvplayer_player_mpv_MpvNative_videoFrameCount(JNIEnv *, jobject, jlong handle) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return 0;
    }
    return static_cast<jlong>(p->video_frames.load(std::memory_order_acquire));
}

/**
 * 取走「最近一次打开 / 播放失败的原因」。取走即清空，避免同一个错误反复弹出。
 */
JNIEXPORT jstring JNICALL
Java_com_dvplayer_player_mpv_MpvNative_takeLastError(JNIEnv *env, jobject, jlong handle) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return nullptr;
    }
    std::lock_guard<std::mutex> lock(p->err_mu);
    if (p->last_error.empty()) {
        return nullptr;
    }
    jstring result = env->NewStringUTF(p->last_error.c_str());
    p->last_error.clear();
    return result;
}

JNIEXPORT void JNICALL
Java_com_dvplayer_player_mpv_MpvNative_setDolbyVision(JNIEnv *, jobject, jlong handle,
                                                      jboolean enabled, jint profile) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return;
    }
    p->is_dolby_vision.store(enabled == JNI_TRUE, std::memory_order_release);
    p->dv_profile.store(profile, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_dvplayer_player_mpv_MpvNative_setHdrPassthrough(JNIEnv *, jobject, jlong handle,
                                                         jboolean enabled) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return;
    }
    bool on = enabled == JNI_TRUE;
    if (on && p->hdr_surface_unavailable.load(std::memory_order_acquire)) {
        LOGW("setHdrPassthrough(true) 忽略：设备给不了 HDR surface，继续 SDR tone mapping");
        on = false;
    }
    p->hdr_passthrough.store(on, std::memory_order_release);
    int err = 0;
    if (on) {
        // 回到直出：把片源的 PQ / HLG 交给显示端，不做 tone mapping。
        err |= mpv_set_property_string(p->mpv, "target-colorspace-hint", "yes");
        err |= mpv_set_property_string(p->mpv, "target-prim", "auto");
        err |= mpv_set_property_string(p->mpv, "target-trc", "auto");
        // 直出时撤掉 SDR 补偿，免得串到下一次回退。
        err |= mpv_set_property_string(p->mpv, "contrast", "0");
        err |= mpv_set_property_string(p->mpv, "saturation", "0");
        err |= mpv_set_property_string(p->mpv, "gamma", "0");
    } else {
        // 回退 SDR：参数与 force_sdr_output 保持一致。
        err |= mpv_set_property_string(p->mpv, "target-colorspace-hint", "no");
        err |= mpv_set_property_string(p->mpv, "target-prim", "auto");
        err |= mpv_set_property_string(p->mpv, "target-trc", "auto");
        err |= mpv_set_property_string(p->mpv, "tone-mapping", "mobius");
        err |= mpv_set_property_string(p->mpv, "target-peak", "300");
        err |= mpv_set_property_string(p->mpv, "hdr-compute-peak", "auto");
        // DV 的 BL-only 补偿只给硬解 BL-only（无 RPU/DOVI side data）：Android 的
        // MediaCodec 只给 BL（`nv12`、无 DOVI），同一套 mobius 下色度只有一半、暗部
        // 整体抬起，按 Mac 参考帧的直方图做固定补偿（实测 中位 140.5 vs 141.6、
        // 色度 43.1 vs 41.6）。
        //
        // 软解 P5 不套补偿：P5 必走软解（DvSupplement 切软解），解码器带 RPU/DOVI
        // side data（decoder format `dolbyvision`），libplacebo 已正确 reshape；再叠
        // BL-only 补偿会放大 reshape 偏差，实测暗场偏色。
        //
        // **只对 DV 硬解生效**：普通 HDR10 没有 BL-only 的问题，套上这套参数
        // （尤其 gamma=-13）会把暗部直接压死——用户实测「和没修一样」。
        if (p->is_dolby_vision.load(std::memory_order_acquire)
            && p->dv_profile.load(std::memory_order_acquire) != 5) {
            err |= mpv_set_property_string(p->mpv, "contrast", "20");
            err |= mpv_set_property_string(p->mpv, "saturation", "45");
            err |= mpv_set_property_string(p->mpv, "gamma", "-13");
        } else {
            // 普通 HDR10 / HLG：只做 mobius tone mapping，不动对比度和 gamma。
            err |= mpv_set_property_string(p->mpv, "contrast", "0");
            err |= mpv_set_property_string(p->mpv, "saturation", "0");
            err |= mpv_set_property_string(p->mpv, "gamma", "0");
        }
    }
    // 属性本身没变，需要主动重算一次 dataspace 并重建 surface。
    update_colorspace(p);
    p->redraw.store(true, std::memory_order_release);
    p->cv.notify_one();
    LOGI("HDR 直出 -> %s（option err=%d）", on ? "on" : "SDR tone mapping", err);
}

JNIEXPORT void JNICALL
Java_com_dvplayer_player_mpv_MpvNative_destroy(JNIEnv *, jobject, jlong handle) {
    auto *p = reinterpret_cast<Player *>(handle);
    if (!p) {
        return;
    }

    {
        std::lock_guard<std::mutex> lock(p->mu);
        p->quit = true;
        if (p->pending_window) {
            ANativeWindow_release(p->pending_window);
            p->pending_window = nullptr;
        }
        if (p->pending_surface) {
            delete_global_ref(p->pending_surface);
            p->pending_surface = nullptr;
        }
    }
    p->cv.notify_all();
    LOGI("destroy: 等渲染线程");
    if (p->render_thread.joinable()) {
        if (!wait_thread_done(p, p->render_done, 3000)) {
            // 内核活锁（mediacodec 冻住 + 线程空转，见 docs §10.1）时渲染线程
            // 可能永远卡在 mpv 调用里：join 会把调用线程（常是主线程）一起吊死
            // （2026-12 实测 ANR + 杀进程）。等 3s 放弃：detach 并泄漏这个
            // Player——泄漏一条线程好过拖死 UI。
            LOGW("destroy: 渲染线程 3s 未退出（内核活锁？），放弃 join，泄漏此播放器");
            p->render_thread.detach();
            return;
        }
        // 标志置位后线程已到函数尾巴，join 立刻返回；不 join 就 delete 的话
        // joinable 的 std::thread 析构直接 std::terminate（实测 SIGABRT）。
        p->render_thread.join();
    }
    LOGI("destroy: 渲染线程已退出");

    // render context 已经在渲染线程里释放掉了，这里只收 EGL 的尾。
    if (p->display != EGL_NO_DISPLAY) {
        release_surface(p);
        eglDestroyContext(p->display, p->context);
        eglTerminate(p->display);
        p->display = EGL_NO_DISPLAY;
    }
    if (p->window) {
        ANativeWindow_release(p->window);
        p->window = nullptr;
    }

    // 渲染线程退出前已 disable_embed_vo 并释放 embed_surface。
    if (p->embed_surface) {
        delete_global_ref(p->embed_surface);
        p->embed_surface = nullptr;
    }
    LOGI("destroy: 等事件线程");
    // 先让 wait_event 立刻返回，再 join；事件线程退出后才真正销毁 mpv 句柄。
    mpv_wakeup(p->mpv);
    if (p->event_thread.joinable()) {
        if (!wait_thread_done(p, p->event_done, 3000)) {
            LOGW("destroy: 事件线程 3s 未退出（内核活锁？），放弃 join，泄漏此播放器");
            p->event_thread.detach();
            return;
        }
        p->event_thread.join();
    }
    LOGI("destroy: 释放 mpv");
    mpv_terminate_destroy(p->mpv);
    LOGI("destroy: 完成");
    delete p;
}

}  // extern "C"
