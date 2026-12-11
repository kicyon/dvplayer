plugins {
    id("dvplayer.android.application")
    id("dvplayer.android.compose")
}

android {
    namespace = "com.dvplayer.app.tv"

    defaultConfig {
        applicationId = "com.dvplayer.app.tv"

        // TV 端自己的版本线：界面还没做完，不跟手机端一起涨（见 gradle.properties）。
        versionName = providers.gradleProperty("dvplayer.tv.versionName").getOrElse("0.1.0")
        versionCode = providers.gradleProperty("dvplayer.tv.versionCode").orNull?.toIntOrNull() ?: 100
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
    // 沉浸式全屏：WindowCompat / WindowInsetsControllerCompat。
    implementation(libs.androidx.core.ktx)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    debugImplementation(libs.compose.ui.tooling)
}
