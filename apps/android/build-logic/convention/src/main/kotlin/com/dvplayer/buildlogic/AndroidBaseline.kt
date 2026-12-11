package com.dvplayer.buildlogic

import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

/**
 * 两个 application / library 模块共用的基线，数值见 docs/M2-ANDROID.md §7 与
 * apps/android/README.md：
 *
 * - minSdk 23（Android 6.0），compileSdk / targetSdk 36
 * - JDK 17（桌面端是 11，别混）
 * - 16KB 页：native 库不压缩打包
 *
 * minSdk 23 是 TV 端的装机底线，也是当前依赖线的 AndroidX 基线：Compose 1.11 /
 * media3 1.11 / activity 1.13 / core 1.18 / lifecycle 2.10+ 全部声明 minSdk 23
 * （2025 起的整体抬升，全依赖图扫描 53 个 artifact，见 docs/M2-ANDROID.md §10.3）。
 * 再往下（4.x / 5.x）只能整栈降回 2024 代依赖或 overrideLibrary 硬装，都不取；
 * 4.x / 5.x 明确声明不支持。手机端在 app-phone/build.gradle.kts 里显式覆盖回 26，
 * 保持现有行为底线；库模块跟 TV 走 23，对手机 APK 无影响（application 的 minSdk
 * 取各模块最高）。
 */
internal object AndroidBaseline {
    const val COMPILE_SDK = 36
    const val TARGET_SDK = 36
    const val MIN_SDK = 23

    val JAVA_VERSION: JavaVersion = JavaVersion.VERSION_17
}

/** Kotlin 的 jvmTarget 和 Java 的 compileOptions 必须一致，否则 AGP 会报错。 */
internal fun Project.configureKotlinJvmTarget() {
    tasks.withType(KotlinJvmCompile::class.java).configureEach {
        compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
    }
}
