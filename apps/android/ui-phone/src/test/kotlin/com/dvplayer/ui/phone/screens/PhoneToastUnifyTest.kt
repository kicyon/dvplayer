package com.dvplayer.ui.phone.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.dvplayer.data.DiscoverPrefs
import com.dvplayer.data.UpdateChecker
import com.dvplayer.design.DvToastDuration
import com.dvplayer.design.DvToastHost
import com.dvplayer.design.DvToasts
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 手机端系统 Toast 统一为暗色应用内通知（DvToasts.show + DvToastHost）后的
 * 调用点抽验：普通页与弹层各一处，确认通知经组件宿主显示、到期自动消失。
 *
 * 跑在 Robolectric JVM 上（与 :ui-tv 同一套 createComposeRule 配置）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PhoneToastUnifyTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `discover settings card save shows in-app toast and auto dismisses`() {
        // 普通页调用点：发现页外部服务设置卡的「保存」。空输入下安全存储走
        // 清除分支返回成功，提示落「已保存」档。
        val prefs = DiscoverPrefs(ApplicationProvider.getApplicationContext())
        compose.setContent {
            Box {
                DiscoverSettingsCard(prefs = prefs, onLocalChange = {})
                // 生产里宿主在 PhoneApp 根部；这里直组卡片，宿主随组合补上。
                DvToastHost(Modifier.align(Alignment.BottomCenter))
            }
        }
        compose.onNodeWithText("保存").performClick()
        // 保存成功走统一暗色应用内通知（替代系统 Toast 的白底卡片）。
        compose.onNodeWithText("已保存").assertExists()
        // 时长对齐原 LENGTH_SHORT 档（约 2 秒）：到期自动消失。
        compose.mainClock.advanceTimeBy(DvToastDuration.SHORT_MS)
        compose.waitForIdle()
        compose.onNodeWithText("已保存").assertDoesNotExist()
    }

    @Test
    fun `update dialog shows in-app toast over the dialog and auto dismisses`() {
        // 弹层调用点：更新对话框里点「下载页」打不开链接时的提示。UpdateDialog
        // 是独立窗口，自带一个宿主（多宿主独立渲染、只有最上层可见），通知
        // 在对话框之上显示。
        val release = UpdateChecker.Release(
            version = "0.1.9",
            notes = "修复了一些问题",
            apkUrl = "https://example.com/app.apk",
        )
        compose.setContent {
            UpdateDialog(
                currentVersion = "0.1.8",
                release = release,
                downloading = null,
                onDismiss = {},
                onOpenPage = { DvToasts.show("没有可用的浏览器") },
                onDownload = {},
            )
        }
        compose.onNodeWithText("下载页").performClick()
        compose.onNodeWithText("没有可用的浏览器").assertExists()
        compose.mainClock.advanceTimeBy(DvToastDuration.SHORT_MS)
        compose.waitForIdle()
        compose.onNodeWithText("没有可用的浏览器").assertDoesNotExist()
    }
}