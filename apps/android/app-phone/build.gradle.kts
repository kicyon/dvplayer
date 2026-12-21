import java.io.File

plugins {
    id("dvplayer.android.application")
    id("dvplayer.android.compose")
}

/**
 * 弹幕（弹弹play）凭据：打包时从本地密钥文件读取，写成 BuildConfig 常量。
 * 和桌面端同一个来源（见 docs/SECRETS.md），仓库里不出现。
 * 取值顺序：环境变量 > DVPLAYER_DANMAKU_ENV 指定的文件 > 默认路径。
 * 都没有时为空串 → 运行时安静关闭弹幕（开发构建行为）。
 */
fun readDanmakuEnv(): Pair<String, String> {
    val env = System.getenv()
    val directId = env["DVPLAYER_DANMAKU_APP_ID"]
    val directSecret = env["DVPLAYER_DANMAKU_APP_SECRET"]
    if (!directId.isNullOrBlank() && !directSecret.isNullOrBlank()) return directId to directSecret

    val file = env["DVPLAYER_DANMAKU_ENV"]?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: File(System.getProperty("user.home"), ".config/dvplayer/danmaku.env")
    val values = HashMap<String, String>()
    if (file.isFile) {
        file.readLines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val idx = trimmed.indexOf('=')
                if (idx > 0) values[trimmed.substring(0, idx).trim()] = trimmed.substring(idx + 1).trim()
            }
        }
    }
    return (directId ?: values["DANMAKU_APP_ID"].orEmpty()) to
        (directSecret ?: values["DANMAKU_APP_SECRET"].orEmpty())
}

fun escapeBuildConfig(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.dvplayer.app"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.dvplayer.app"

        // 手机端装机底线保持 26：通知渠道 / MediaSession 等行为都按 26+ 验证过，
        // 不跟 TV 的 23（AndroidX 基线）一起降。库模块的 23 不影响这里。
        minSdk = 26

        // 手机端自己的版本线，和桌面端、TV 端都无关（见 gradle.properties）。
        versionName = providers.gradleProperty("dvplayer.phone.versionName").getOrElse("0.1.0")
        versionCode = providers.gradleProperty("dvplayer.phone.versionCode").orNull?.toIntOrNull() ?: 100

        val (danmakuId, danmakuSecret) = readDanmakuEnv()
        buildConfigField("String", "DANMAKU_APP_ID", "\"${escapeBuildConfig(danmakuId)}\"")
        buildConfigField("String", "DANMAKU_APP_SECRET", "\"${escapeBuildConfig(danmakuSecret)}\"")
    }

    // libmpv.so 可能同时来自 player-mpv（CMake 打包）与 core（jniLibs 拷贝），
    // 跑过 CMake 的工作区 mergeDebugNativeLibs 会撞同路径重复；去重保留一份。
    packaging {
        jniLibs {
            pickFirst("**/libmpv.so")
        }
    }
}

dependencies {
    implementation(project(":ui-phone"))
    implementation(project(":data"))
    // 播放页 Activity 要自己套一层 DvTheme（ui-phone 的 design 是 implementation，不传递）。
    implementation(project(":design"))
    implementation(project(":core"))
    implementation(project(":player-mpv"))
    implementation(project(":player-media3"))
    implementation(project(":player-media3-ffmpeg"))
    implementation(libs.androidx.media3.ui)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.androidx.activity.compose)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
}
