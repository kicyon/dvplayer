plugins {
    id("dvplayer.android.library")
    // 共享核心的 JSON 模型与 GitHub Releases / 弹弹play 的 JSON 直接映射。
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.dvplayer.data"

    testOptions {
        // LibraryCollageRenderTest 走 Robolectric，需要合并后的资源
        // （coverTypeface 会从 resources 取得意黑字体）。
        unitTests.isIncludeAndroidResources = true
    }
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
    // 渲染回归测试在 JVM 上真跑 android.graphics（随 LibraryCollage 一起迁入，
    // 见 src/test 的 LibraryCollageRenderTest）。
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
