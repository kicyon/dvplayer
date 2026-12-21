plugins {
    id("dvplayer.android.library")
}

android {
    namespace = "com.dvplayer.player.media3.ffmpeg"

    // FFmpeg 静态库由 scripts/android/build-ffmpeg-audio.sh 只编 arm64-v8a +
    // armeabi-v7a 两个架构（给 Rockchip 盒/arm 设备补音频解码）。与 player-mpv 的
    // abiFilters 对齐，把 CMake 限制到这两个架构：否则 AGP 默认建全部 ABI（含
    // x86/x86_64），而那两个架构没有 .a，CMakeLists 的「找不到 FFmpeg 静态库」
    // 会 FATAL。无产物的 ABI 不带 libffmpegJNI.so，运行期 FfmpegLibrary.isAvailable()
    // 为 false、Media3 回落 MediaCodec（与本模块「可选扩展」设计一致）。
    defaultConfig {
        ndk {
            abiFilters.add("arm64-v8a")
            abiFilters.add("armeabi-v7a")
        }
    }

    // ffmpeg 静态库（libavcodec.a / libswresample.a / libavutil.a）由
    // scripts/android/build-ffmpeg-audio.sh 产出到 src/main/jni/ffmpeg/android-libs/<abi>/
    // （不进仓库）。没有产出时跳过 CMake：Gradle 照常配置/单测，APK 里没有
    // libffmpegJNI.so，FfmpegLibrary.isAvailable() 运行期为 false，Media3 自动回落到
    // MediaCodec。要出带给音频扩展的包，按 .github/workflows/android.yml 的步骤跑脚本。
    val ffmpegDir = file("src/main/jni/ffmpeg")
    if (ffmpegDir.isDirectory) {
        externalNativeBuild {
            cmake {
                path = file("src/main/jni/CMakeLists.txt")
                version = "3.22.1+"
            }
        }
    } else {
        logger.info("player-media3-ffmpeg: 未找到 src/main/jni/ffmpeg，跳过 CMake（只编 Java 层）")
    }
}

dependencies {
    api(libs.androidx.media3.exoplayer)
    api(libs.androidx.media3.decoder)
    // Media3 的 FFmpeg 扩展源码用 androidx.annotation.Nullable 与
    // org.checkerframework.checker.nullness.qual.MonotonicNonNull（media3 里是
    // compileOnly，拿不到），这里显式带上。
    compileOnly("androidx.annotation:annotation:1.6.0")
    compileOnly("org.checkerframework:checker-qual:3.43.0")

    testImplementation(libs.junit)
}
