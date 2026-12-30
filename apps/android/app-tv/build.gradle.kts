import java.io.File

plugins {
    id("dvplayer.android.application")
    id("dvplayer.android.compose")
}

/**
 * Trakt 应用凭据：打包时从本地密钥文件读取，写成 BuildConfig 常量。
 * 与 app-phone 同一套注入方式（见 docs/SECRETS.md），仓库里不出现。
 * 取值顺序：环境变量 > DVPLAYER_TRAKT_ENV 指定的文件 > 默认路径。
 * 都没有时为空串 → 运行时走设置页的自建应用输入框（开发构建行为）。
 */
fun readTraktEnv(): Pair<String, String> {
    val env = System.getenv()
    val directId = env["DVPLAYER_TRAKT_CLIENT_ID"]
    val directSecret = env["DVPLAYER_TRAKT_CLIENT_SECRET"]
    if (!directId.isNullOrBlank()) return directId to (directSecret ?: "")

    val file = env["DVPLAYER_TRAKT_ENV"]?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: File(System.getProperty("user.home"), ".config/dvplayer/trakt.env")
    val values = HashMap<String, String>()
    if (file.isFile) {
        file.readLines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val idx = trimmed.indexOf('=')
                if (idx > 0) values[trimmed.substring(0, idx).trim()] = trimmed.substring(idx + 1).trim()
            }
        }
    }
    return (directId ?: values["TRAKT_CLIENT_ID"].orEmpty()) to
        (directSecret ?: values["TRAKT_CLIENT_SECRET"].orEmpty())
}

fun escapeBuildConfig(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.dvplayer.app.tv"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.dvplayer.app.tv"

        // TV 端自己的版本线：界面还没做完，不跟手机端一起涨（见 gradle.properties）。
        versionName = providers.gradleProperty("dvplayer.tv.versionName").getOrElse("0.1.0")
        versionCode = providers.gradleProperty("dvplayer.tv.versionCode").orNull?.toIntOrNull() ?: 100

        val (traktId, traktSecret) = readTraktEnv()
        buildConfigField("String", "TRAKT_CLIENT_ID", "\"${escapeBuildConfig(traktId)}\"")
        buildConfigField("String", "TRAKT_CLIENT_SECRET", "\"${escapeBuildConfig(traktSecret)}\"")
    }

    // 同 app-phone：libmpv.so 可能同时来自 player-mpv（CMake 打包）与
    // core（jniLibs 拷贝），跑过 CMake 的工作区 mergeDebugNativeLibs 会撞
    // 同路径重复；去重保留一份。
    packaging {
        jniLibs {
            pickFirst("**/libmpv.so")
            pickFirst("**/libc++_shared.so")
        }
    }
}

dependencies {
    implementation(project(":ui-tv"))
    implementation(project(":data"))
    implementation(project(":design"))
    implementation(project(":core"))
    // 播放页：引擎契约 + 两个内核（默认 mpv，HDR10+ 路由到 Media3）。
    implementation(project(":player"))
    implementation(project(":player-mpv"))
    implementation(project(":player-media3"))
    implementation(project(":player-media3-ffmpeg"))
    // 沉浸式全屏：WindowCompat / WindowInsetsControllerCompat。
    implementation(libs.androidx.core.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    // Media3 字幕 cue 的 SubtitleView 叠层（播放页 Media3 内核时接线；mpv 自己画字幕）。
    implementation(libs.androidx.media3.ui)
    // 直播请求头 extras 的 JSON 解析（与 :core 同一份库，APK 无新增体积）。
    implementation(libs.kotlinx.serialization.json)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    // 播放会话退出时序 / 命令路由的单测要真实 Handler / Looper（Robolectric）。
    testImplementation(libs.robolectric)
}

tasks.withType<Test>().configureEach {
    // Robolectric 运行时才下载 android-all jar（约 200MB，缓存进 ~/.m2）。
    // 开发机直连 Maven Central 太慢，按 settings.gradle.kts 的同一约定走
    // 阿里云镜像；CI 上 DVPLAYER_MAVEN_MIRROR 为空，直连官方仓库。
    val mirror = System.getenv("DVPLAYER_MAVEN_MIRROR")?.trim()?.trimEnd('/')
    if (!mirror.isNullOrEmpty()) {
        systemProperty("robolectric.dependency.repo.url", "$mirror/central")
    }
}
