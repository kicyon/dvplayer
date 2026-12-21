package com.dvplayer.ui.tv

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 媒体库列表页的屏幕测试：库卡片网格（名称 / 条目数）、OK 进库浏览
 * （复用 [TvCloudLibrary]）、BACK 逐层回退（库页 → 列表页 → 关页）、空态引导。
 *
 * catalog 取数走 [com.dvplayer.data.CloudCatalogRepository.gateway] 的假核心
 * 转发（JVM 上 JNI 不可用）：按请求里的 op 回 home / status / list 的信封。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvLibraryUiTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        clearTvTestState(context)
    }

    /** 假核心转发：按 op 回信封；[librariesJson] 是 home 的库数组。 */
    private fun catalogGateway(librariesJson: String): (String) -> String = { payload ->
        when {
            payload.contains("\"op\":\"home\"") ->
                """{"ok":true,"data":{"shortcuts":[],"libraries":$librariesJson}}"""
            payload.contains("\"op\":\"status\"") ->
                """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
            payload.contains("\"op\":\"list\"") ->
                """{"ok":true,"data":{"items":[],"more":false}}"""
            else -> """{"ok":true,"data":{}}"""
        }
    }

    private fun render(repo: FakeDvRepo, onClose: () -> Unit = {}) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvLibraryScreen(repo = repo, onOpenDetail = { }, onClose = onClose)
                }
            }
        }
        settle()
    }

    private fun settle() = compose.waitForIdle()

    private fun awaitUi(maxWaitMs: Long = 8_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (true) {
            compose.waitForIdle()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) error("awaitUi 超时，条件未成立")
            Thread.sleep(25)
        }
    }

    @Test
    fun `grid lists libraries with counts and opens the library page`() {
        val repo = FakeDvRepo(context)
        repo.catalog.gateway = catalogGateway(
            """
            [
              {"id":7,"name":"琅琊榜馆","count":42,"mode":"tv"},
              {"id":8,"name":"电影库","count":120,"mode":"movie"}
            ]
            """.trimIndent(),
        )
        var closed = false
        render(repo, onClose = { closed = true })
        awaitUi { hasNode("琅琊榜馆") }
        compose.onNodeWithText("琅琊榜馆").assertExists()
        compose.onNodeWithText("42 个视频 · 剧集").assertExists()
        compose.onNodeWithText("电影库").assertExists()
        compose.onNodeWithText("120 个视频 · 电影").assertExists()
        assertTrue("列表层还没退过，不应关页", !closed)

        // OK 进库浏览：复用 TvCloudLibrary（动作钮「重新扫描」是库页特有）。
        compose.onNode(hasText("琅琊榜馆") and hasClickAction()).performClick()
        settle()
        awaitUi { hasNode("重新扫描") }
        compose.onNodeWithText("重新扫描").assertExists()

        // BACK：库页回列表页（不关页）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitUi { hasNode("42 个视频 · 剧集") }
        compose.onNodeWithText("42 个视频 · 剧集").assertExists()
        assertTrue("库页 BACK 只回列表层，不应关页", !closed)

        // BACK：列表页关页（宿主收回首页）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("列表层 BACK 必须关页", closed)
    }

    @Test
    fun `back on the list layer closes the screen`() {
        val repo = FakeDvRepo(context)
        repo.catalog.gateway = catalogGateway("[]")
        var closed = false
        render(repo, onClose = { closed = true })
        awaitUi { hasNode("还没有媒体库。") }
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertTrue("列表层 BACK 必须关页回首页", closed)
    }

    @Test
    fun `empty state shows guidance instead of a blank screen`() {
        val repo = FakeDvRepo(context)
        repo.catalog.gateway = catalogGateway("[]")
        render(repo)
        awaitUi { hasNode("还没有媒体库。") }
        compose.onNodeWithText("还没有媒体库。").assertExists()
        compose.onNodeWithText("可在设置页的网盘工作台浏览网盘文件，并新建媒体库。").assertExists()
    }

    private fun hasNode(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)
}