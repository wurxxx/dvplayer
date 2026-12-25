plugins {
    id("dvplayer.android.library")
}

android {
    namespace = "com.dvplayer.player.media3"
}

dependencies {
    api(project(":player"))
    api(libs.androidx.media3.exoplayer)
    // HLS：media3-exoplayer 不打包 HlsMediaSource，缺了它所有 .m3u8 起播
    // 直接 ClassNotFoundException（Android 真机实测）。
    api(libs.androidx.media3.exoplayer.hls)
    implementation(project(":player-media3-ffmpeg"))
    implementation(libs.androidx.media3.ui)

    testImplementation(libs.junit)
}
