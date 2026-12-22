package com.dvplayer.ui.phone.screens.cloud

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.screens.RequestGate
import com.dvplayer.ui.phone.screens.awaitAtLeast
import com.dvplayer.ui.phone.screens.awaitText
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 网盘账号首页的状态保留：进详情 / 目录页返回后首页内容不重拉、「继续观看」
 * 原样还在；点刷新、目录修订变化（notifyCatalogChanged）时照常重拉。
 *
 * 「进详情再返回」用把 CloudAccountHomeScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制。catalog 取数走
 * [com.dvplayer.data.CloudCatalogRepository.gateway] 假核心转发（JVM 上
 * JNI 不可用）。每个用例用独立的 sourceId：状态缓存按源寄存，避免用例
 * 之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CloudAccountHomeRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：records 计次并回一条该源的播放记录。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        var sourceId: String = ""

        /** records 计次（事件驱动等待用）。 */
        val recordsGate = RequestGate()

        override suspend fun records(): List<PlayRecord> {
            recordsGate.record()
            return listOf(
                PlayRecord(
                    itemId = "$sourceId-item1",
                    title = "继续观看作品",
                    sourceId = sourceId,
                ),
            )
        }
    }

    private fun homeJson(sourceId: String) =
        """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":901,"name":"网盘库","count":3,""" +
            """"roots":[{"source":"$sourceId","raw":"0","name":"根目录","kind":"folder",""" +
            """"itemId":"$sourceId:root"}]}]}}"""

    private fun render(repo: FakeRepo, showing: () -> Boolean) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (showing()) {
                    CompositionLocalProvider(LocalRepo provides repo) {
                        CloudAccountHomeScreen(
                            repo = repo,
                            sourceId = repo.sourceId,
                            onOpenSwitcher = {},
                            onOpenFiles = {},
                            onOpenLibrary = { _, _ -> },
                            onOpenDetail = {},
                            onOpenWatch = {},
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `returning from detail keeps home without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context).also { it.sourceId = "src-retain-cah" }
        val homeGate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeGate.record()
                    homeJson(repo.sourceId)
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo) { showing }
        compose.waitForIdle()
        assertTrue("账号首页首组合应发出 home 请求", homeGate.awaitAtLeast(compose, 1))
        awaitText(compose, "继续观看")
        awaitText(compose, "继续观看作品")
        awaitText(compose, "网盘库")
        assertEquals(1, homeGate.count())

        // 进详情（本页移出组合）再返回：首页复用缓存，不重发 home。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(1, homeGate.count())
        awaitText(compose, "继续观看作品")
        // 「继续观看」是播放记录，每次进入顺手刷一次（SourceHomeScreen
        // 的 refreshWatches 同口径），不守卫。
        assertTrue("返回本页应重刷播放记录", repo.recordsGate.awaitAtLeast(compose, 2))
        assertEquals(2, repo.recordsGate.count())
    }

    @Test
    fun `tapping refresh counter refetches home`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context).also { it.sourceId = "src-refresh-cah" }
        val homeGate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeGate.record()
                    homeJson(repo.sourceId)
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo) { true }
        compose.waitForIdle()
        assertTrue("账号首页首组合应发出 home 请求", homeGate.awaitAtLeast(compose, 1))
        assertEquals(1, homeGate.count())

        // 点「媒体库」栏目的计数胶囊（手动刷新）：tick +1 → 照常重拉。
        awaitText(compose, "1 个")
        compose.onNodeWithText("1 个").performClick()
        assertTrue("点刷新应重拉 home", homeGate.awaitAtLeast(compose, 2))
        assertEquals(2, homeGate.count())
    }

    @Test
    fun `catalog revision change refetches home on return`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context).also { it.sourceId = "src-rev-cah" }
        val homeGate = RequestGate()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeGate.record()
                    homeJson(repo.sourceId)
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var showing by mutableStateOf(true)
        render(repo) { showing }
        compose.waitForIdle()
        assertTrue("账号首页首组合应发出 home 请求", homeGate.awaitAtLeast(compose, 1))
        awaitText(compose, "网盘库")
        assertEquals(1, homeGate.count())

        // 建库 / 解绑等会 bump catalogRevision：返回时静默重拉一次，
        // 让库列表跟上（旧内容先留着，不闪加载态）。
        repo.notifyCatalogChanged()
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertTrue("返回时应静默重拉 home", homeGate.awaitAtLeast(compose, 2))
        assertEquals(2, homeGate.count())
        awaitText(compose, "网盘库")
    }
}