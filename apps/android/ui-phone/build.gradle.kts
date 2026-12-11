plugins {
    id("dvplayer.android.library")
    id("dvplayer.android.compose")
    // GitHub Releases 的 JSON 直接映射成模型（更新检查）。
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.dvplayer.ui.phone"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    testOptions {
        // LibraryCollageRenderTest 走 Robolectric，需要合并后的资源
        // （coverTypeface 会从 resources 取得意黑字体）。
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":data"))
    implementation(project(":design"))
    implementation(project(":core"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.serialization.json)
    // 弹幕（弹弹play）网络请求，与 core 的 VFS 共用 okhttp。
    implementation(libs.okhttp)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    // 渲染回归测试在 JVM 上真跑 android.graphics（见 src/test 的
    // LibraryCollageRenderTest），原 androidTest 版本已迁入。
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.junit)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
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
