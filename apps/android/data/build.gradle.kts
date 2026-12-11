plugins {
    id("dvplayer.android.library")
    // 共享核心的 JSON 模型与 GitHub Releases / 弹弹play 的 JSON 直接映射。
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.dvplayer.data"
}

dependencies {
    implementation(project(":design"))
    implementation(project(":core"))
    // ApkUpdater 装 APK 用 FileProvider。
    implementation(libs.androidx.core.ktx)
    // DiscoverApi 的网络请求，与 core 的 VFS 共用 okhttp。
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)

    // 仓库层直接暴露 snapshot state（mutableStateOf / mutableStateMapOf），
    // 手机与 TV 的屏幕共用同一份状态；Color/toArgb 在 ui-graphics 里。
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)

    testImplementation(libs.junit)
}
