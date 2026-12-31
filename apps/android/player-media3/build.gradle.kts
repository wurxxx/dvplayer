plugins {
    id("dvplayer.android.library")
}

android {
    namespace = "com.dvplayer.player.media3"
}

dependencies {
    api(project(":player"))
    implementation(project(":core"))
    api(libs.androidx.media3.exoplayer)
    // HLS：media3-exoplayer 不打包 HlsMediaSource，缺了它所有 .m3u8 起播
    // 直接 ClassNotFoundException（Android 真机实测）。
    api(libs.androidx.media3.exoplayer.hls)
    implementation(project(":player-media3-ffmpeg"))
    implementation(libs.androidx.media3.ui)

    // 离线集成 io.github.peerless2012:ass-media:0.6.0-rc01（官方 libass Media3 扩展）：
    // 本地 AAR 含 Media3 1.11.1 的 ass-media、ass-kt（自带 libass.so/libasskt.so 各 ABI）与 media3-effect，
    // 避免离线 Gradle 解析不到 media3-effect 传递依赖；api 暴露给 app-tv / app-phone 以挂载 AssSubtitleView。
    api(
        files(
            "libs/ass-media-0.6.0-rc01.aar",
            "libs/ass-kt-0.6.0-rc01.aar",
            "libs/media3-effect-1.11.1.aar",
        ),
    )

    testImplementation(libs.junit)
    // 应用线程开关的接线单测要真实 Handler / Looper（Robolectric）。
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
