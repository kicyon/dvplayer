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
}

dependencies {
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
    androidTestImplementation(libs.junit)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
