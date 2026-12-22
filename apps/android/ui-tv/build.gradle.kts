plugins {
    id("dvplayer.android.library")
    id("dvplayer.android.compose")
    // 首页媒体库显示偏好的本机 JSON 编解码（:data / :ui-phone 同款插件）。
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.dvplayer.ui.tv"

    testOptions {
        // Robolectric 测试需要合并后的资源（与 :data 同款配置）。
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":data"))
    implementation(project(":design"))
    implementation(project(":core"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    // tv-material 只用到一个 Text 符号，换 material3 同名组件，少一个依赖面。
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    // 源管理的纯逻辑（本地目录校验、类型口径）在 JVM 上直接测。
    testImplementation(libs.junit)
    // 「发现」设置字段等要读 SharedPreferences 的逻辑走 Robolectric 真实现
    // （:data 同款模式，android-all jar 同一构建内共享缓存）。
    testImplementation(libs.robolectric)
    // Compose UI 测试（createComposeRule / pressKey / onNodeWithText），
    // 跑在 Robolectric JVM 上，随 :ui-tv:testDebugUnitTest 进 CI。
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    // 测试宿主 ComponentActivity 的 manifest（ui-test 官方要求 debugImplementation）。
    debugImplementation(libs.compose.ui.test.manifest)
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
