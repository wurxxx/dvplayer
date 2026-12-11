package com.dvplayer.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

class DvPlayerAndroidApplicationConventionPlugin : Plugin<Project> {

    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.application")
            pluginManager.apply("org.jetbrains.kotlin.android")

            // 发版签名：密钥放在 CI 的 Secrets 里，落地成文件后由环境变量指过来。
            // 没有就退回 debug 签名——本机 assembleRelease 照常能装，CI 的 release
            // job 会自己检查密钥在不在，不靠这里的兜底。
            val keystoreEnv = System.getenv("DVPLAYER_ANDROID_KEYSTORE")?.takeIf { it.isNotBlank() }
            val keystore = keystoreEnv?.let(::File)?.takeIf { it.isFile }
            if (keystoreEnv != null && keystore == null) {
                logger.warn("DVPLAYER_ANDROID_KEYSTORE 指的文件不存在：$keystoreEnv，这次用 debug 签名。")
            }

            extensions.configure<ApplicationExtension> {
                compileSdk = AndroidBaseline.COMPILE_SDK

                defaultConfig {
                    minSdk = AndroidBaseline.MIN_SDK
                    targetSdk = AndroidBaseline.TARGET_SDK
                    vectorDrawables.useSupportLibrary = true

                    // ABI 由下面的 splits 决定；同时设置 abiFilters 会和 splits
                    // 冲突（AGP 直接报错），所以这里不再写 ndk.abiFilters。
                }

                compileOptions {
                    sourceCompatibility = AndroidBaseline.JAVA_VERSION
                    targetCompatibility = AndroidBaseline.JAVA_VERSION
                }

                packaging {
                    jniLibs {
                        // 不压缩、安装时不解包：16KB 页设备上才能直接 mmap 加载。
                        useLegacyPackaging = false
                    }
                    resources {
                        excludes += "/META-INF/{AL2.0,LGPL2.1}"
                    }
                }

                // 按 ABI 拆包：每个架构一个 APK，谁也不白带别人的 .so。
                // 发版只编 arm64；x86_64 只在 -Pdvplayer.debugAbi=x86_64 时
                // （16KB 页模拟器）额外出一份。不生成 universal APK。
                splits {
                    abi {
                        isEnable = true
                        reset()
                        include("arm64-v8a")
                        // TV 发版多出一份 32 位 ARM 包（老盒子）；手机端暂不加。
                        if (target.name == "app-tv") include("armeabi-v7a")
                        if (target.providers.gradleProperty("dvplayer.debugAbi").orNull == "x86_64") {
                            include("x86_64")
                        }
                        isUniversalApk = false
                    }
                }

                signingConfigs {
                    if (keystore != null) {
                        create("release") {
                            storeFile = keystore
                            storePassword = System.getenv("DVPLAYER_ANDROID_STORE_PASSWORD")
                            keyAlias = System.getenv("DVPLAYER_ANDROID_KEY_ALIAS")
                            keyPassword = System.getenv("DVPLAYER_ANDROID_KEY_PASSWORD")
                        }
                    }
                }

                buildTypes {
                    getByName("release") {
                        isMinifyEnabled = false
                        // 发版密钥缺失时用 debug 签名，和原来各模块里的写法等价。
                        signingConfig = signingConfigs.findByName("release")
                            ?: signingConfigs.getByName("debug")
                    }
                }
            }

            registerNativeLibsFreshnessCheck()

            configureKotlinJvmTarget()
        }
    }

    /**
     * 打包前校验 native 库新旧（bug 211/213，飞牛每库计数与桌面端不一致）。
     *
     * jniLibs 不进仓库、gradle 也不编 Rust：改了 core/ 之后忘了重跑
     * scripts/android/build-native.sh，修复前的旧核心会被原样打进 APK，
     * 而且毫无提示。这里在 preBuild 前比对 jniLibs 的 .so 与 core/ 源码的
     * mtime：缺失、或 .so 比源码旧，直接失败；确实要原样打包可加
     * -Pdvplayer.skipNativeCheck=true 跳过。
     */
    private fun Project.registerNativeLibsFreshnessCheck() {
        // 接收者还是 Project 时把模块名抓出来：doLast 里的 name 是 Task.name
        // （恒为 checkNativeLibs），直接用会永远匹配不上 app-tv。
        val appName = name
        val check = tasks.register("checkNativeLibs") {
            doLast {
                if (providers.gradleProperty("dvplayer.skipNativeCheck").orNull == "true") {
                    logger.warn("已按 -Pdvplayer.skipNativeCheck=true 跳过 native 库新旧校验。")
                    return@doLast
                }

                val repoRoot = rootProject.projectDir.parentFile.parentFile
                val coreDir = repoRoot.resolve("core")
                val jniLibsDir = rootProject.projectDir.resolve("core/src/main/jniLibs")

                // 真正编进 libdvplayer_media_jni.so 的源码：两个 crate 的 src
                // 加 Cargo 配置。tests / examples / benches 不影响库产物，不算。
                val sourceFiles = fileTree(coreDir) {
                    include("media/src/**/*.rs", "media-jni/src/**/*.rs")
                }.files + listOf(
                    coreDir.resolve("Cargo.toml"),
                    coreDir.resolve("Cargo.lock"),
                    coreDir.resolve("media/Cargo.toml"),
                    coreDir.resolve("media-jni/Cargo.toml"),
                ).filter { it.isFile }
                val newestSource = sourceFiles.maxOfOrNull { it.lastModified() } ?: 0L

                // ABI 跟 splits 一致：手机只装 arm64-v8a；TV 多一份
                // armeabi-v7a；模拟器调试多 x86_64。
                val abis = buildList {
                    add("arm64-v8a")
                    if (appName == "app-tv") add("armeabi-v7a")
                    if (providers.gradleProperty("dvplayer.debugAbi").orNull == "x86_64") add("x86_64")
                }

                val problems = mutableListOf<String>()
                for (abi in abis) {
                    val dir = jniLibsDir.resolve(abi)
                    val coreSo = dir.resolve("libdvplayer_media_jni.so")
                    val mpvSo = dir.resolve("libmpv.so")
                    if (!coreSo.isFile) {
                        problems += "缺少 $coreSo"
                    } else if (newestSource > 0 && coreSo.lastModified() < newestSource) {
                        problems += "$coreSo 比 core/ 源码旧（.so ${fmt(coreSo.lastModified())} < 源码 ${fmt(newestSource)}）"
                    }
                    if (!mpvSo.isFile) problems += "缺少 $mpvSo"
                }

                if (problems.isNotEmpty()) {
                    throw GradleException(
                        buildString {
                            appendLine("native 库过旧或缺失，原样打包会出带旧核心的 APK（bug 211/213）：")
                            problems.forEach { appendLine("  - $it") }
                            appendLine()
                            appendLine("处置：重跑 scripts/android/build-native.sh（改了 mpv 再跑 build-mpv.sh --stage）后重新打包。")
                            appendLine("确实要原样打包：gradle 加 -Pdvplayer.skipNativeCheck=true。")
                        }
                    )
                }
                logger.lifecycle("native 库新旧校验通过：${abis.size} 个 ABI，核心 .so 不比 core/ 源码旧。")
            }
        }
        tasks.named("preBuild") { dependsOn(check) }
    }

    private fun fmt(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm").format(Date(millis))
}
