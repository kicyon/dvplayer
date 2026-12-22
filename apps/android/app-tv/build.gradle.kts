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

    // 同 app-phone：libmpv.so 可能同时来自 player-mpv（CMake 打包）与
    // core（jniLibs 拷贝），跑过 CMake 的工作区 mergeDebugNativeLibs 会撞
    // 同路径重复；去重保留一份。
    packaging {
        jniLibs {
            pickFirst("**/libmpv.so")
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
}
