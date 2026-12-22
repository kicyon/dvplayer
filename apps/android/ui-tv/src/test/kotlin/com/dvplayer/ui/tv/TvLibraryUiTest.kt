package com.dvplayer.ui.tv

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.design.DvTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
 * 媒体库页的屏幕测试：拼贴卡网格（名称 / 条目数）、OK 进库浏览
 * （复用 [TvCloudLibrary]）、BACK 逐层回退（库页 → 列表页 → 关页）、
 * 加载骨架、空态引导、返回不重拉（列表数据页级持有）。
 *
 * catalog 取数走 [com.dvplayer.data.CloudCatalogRepository.gateway] 的假核心
 * 转发（JVM 上 JNI 不可用）：按请求里的 op 回 home / status / list 的信封。
 * 拼贴封面在 JVM 上合成不出位图（仓库位图口回 null），卡片走回退链
 * （标题 / meta 可见），封面态由模拟器实跑核对。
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

    @Test
    fun `loading shows the skeleton grid and replaces it with library cards`() {
        val repo = FakeDvRepo(context)
        val gate = CompletableDeferred<Unit>()
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    // 挂起在假核心里，钉住加载态（home 在 IO 线程跑，阻塞它不挡主线程）。
                    runBlocking { gate.await() }
                    """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":7,"name":"琅琊榜馆","count":42,"mode":"tv"}]}}"""
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo)
        // 加载态：骨架网格（与拼贴卡同版式），不是旧版式的一行文字。
        compose.onNodeWithContentDescription("正在读取媒体库…").assertExists()
        compose.onNodeWithText("琅琊榜馆").assertDoesNotExist()
        gate.complete(Unit)
        awaitUi { hasNode("琅琊榜馆") }
        // 数据回来：骨架撤掉、真卡片顶上。
        compose.onNodeWithContentDescription("正在读取媒体库…").assertDoesNotExist()
        compose.onNodeWithText("琅琊榜馆").assertExists()
        compose.onNodeWithText("42 个视频 · 剧集").assertExists()
    }

    @Test
    fun `returning from the library page does not refetch the list`() {
        val repo = FakeDvRepo(context)
        val homeCalls = AtomicInteger(0)
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> {
                    homeCalls.incrementAndGet()
                    """{"ok":true,"data":{"shortcuts":[],"libraries":[{"id":7,"name":"琅琊榜馆","count":42,"mode":"tv"},{"id":8,"name":"电影库","count":120,"mode":"movie"}]}}"""
                }
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                payload.contains("\"op\":\"list\"") ->
                    """{"ok":true,"data":{"items":[],"more":false}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo)
        awaitUi { hasNode("琅琊榜馆") }
        assertEquals("列表首次加载只拉一次 home", 1, homeCalls.get())

        // OK 进库浏览：库页有自己的 home / status / list 取数。
        compose.onNode(hasText("琅琊榜馆") and hasClickAction()).performClick()
        settle()
        awaitUi { hasNode("重新扫描") }
        awaitUi { homeCalls.get() >= 2 }

        // BACK 回列表：列表层数据页级持有，不得重拉（重拉会闪加载态、丢滚动）。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        awaitUi { hasNode("42 个视频 · 剧集") }
        compose.waitForIdle()
        assertEquals("返回时列表不得重拉 home", 2, homeCalls.get())
    }

    private fun hasNode(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)
}