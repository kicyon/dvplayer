package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.design.DvTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

/**
 * 媒体库宫格页（[TvCloudLibrary]）的屏幕测试：宫格渲染（标题 / meta）、
 * 类型筛选（list 请求带 kind）、卡点击开操作弹层并路由详情、空态与加载文案。
 *
 * catalog 取数走 [com.dvplayer.data.CloudCatalogRepository.gateway] 的假核心
 * 转发（JVM 上 JNI 不可用）：按请求里的 op 回 home / status / list 的信封。
 * 海报在 JVM 上取不到位图（仓库位图口回 null），卡面走占位底；封面观感由
 * 模拟器实跑核对。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvCloudLibraryUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
    }

    /** 宫格页测试库（id 7）的 home 信封。 */
    private val homeJson = """{"shortcuts":[],"libraries":[{"id":7,"name":"测试库","count":2,"mode":"auto"}]}"""

    private fun render(
        repo: FakeDvRepo,
        onOpenDetail: (String) -> Unit = {},
        onBack: () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvCloudLibrary(
                        repo = repo,
                        libraryId = 7,
                        initialTitle = "测试库",
                        onOpenDetail = onOpenDetail,
                        onBack = onBack,
                    )
                }
            }
        }
        settle()
    }

    /** 一条影视条目的 JSON：[itemId] 空 = 未匹配（操作弹层不出详情行）。 */
    private fun rowJson(
        raw: String,
        title: String,
        itemId: String = "",
        year: Int? = null,
        kind: String = "",
    ): String = buildString {
        append("""{"node":{"source":"s1","raw":"$raw","name":"$raw","kind":"file","itemId":"$itemId"},"title":"$title"""")
        if (itemId.isNotBlank()) append(""","state":"matched"""")
        year?.let { append(""","year":$it""") }
        if (kind.isNotBlank()) append(""","kind":"$kind"""")
        append("}")
    }

    @Test
    fun `grid renders rows with title and meta`() {
        val repo = FakeDvRepo(context).apply { makeReady() }
        val rows = "[${rowJson("Dune", "沙丘", "s1:m1", year = 2024, kind = "movie")}]"
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> """{"ok":true,"data":$homeJson}"""
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                payload.contains("\"op\":\"list\"") -> """{"ok":true,"data":{"items":$rows,"more":false}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo)
        awaitUi { hasNode("沙丘") }
        // 标题 + meta（年 · 类型）上屏；刮削状态词不再进卡面（筛选钮已覆盖）。
        compose.onNodeWithText("沙丘").assertExists()
        compose.onNodeWithText("2024 · 电影").assertExists()
        compose.onNodeWithText("已匹配").assertDoesNotExist()
        // 头部固定控件在（返回 / 重新扫描 / 筛选钮）。
        compose.onNodeWithText("重新扫描").assertExists()
        compose.onNodeWithText("测试库").assertExists()
    }

    @Test
    fun `kind filter refetches the list with the chosen kind`() {
        val repo = FakeDvRepo(context).apply { makeReady() }
        val listCalls = AtomicInteger(0)
        var lastListPayload = ""
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> """{"ok":true,"data":$homeJson}"""
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                payload.contains("\"op\":\"list\"") -> {
                    listCalls.incrementAndGet()
                    lastListPayload = payload
                    """{"ok":true,"data":{"items":[],"more":false}}"""
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo)
        awaitUi { listCalls.get() >= 1 }
        assertTrue("首次列表请求默认全类型", lastListPayload.contains("\"kind\":\"all\""))
        // 点「电影」筛选钮（胶囊文案，meta 的「电影」不同词）→ 重拉带 kind=movie。
        compose.onNodeWithText("电影").performClick()
        awaitUi { lastListPayload.contains("\"kind\":\"movie\"") }
        assertEquals("筛选后空结果走空态", 1, compose.onAllNodesWithText("没有符合条件的条目").fetchSemanticsNodes().size)
    }

    @Test
    fun `card click opens the action sheet and routes detail`() {
        val repo = FakeDvRepo(context).apply { makeReady() }
        val rows = "[${rowJson("Dune", "沙丘", "s1:m1", year = 2024, kind = "movie")}]"
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> """{"ok":true,"data":$homeJson}"""
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                payload.contains("\"op\":\"list\"") -> """{"ok":true,"data":{"items":$rows,"more":false}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
        var opened: String? = null
        render(repo, onOpenDetail = { opened = it })
        awaitUi { hasNode("沙丘") }
        compose.onNode(hasText("沙丘") and hasClickAction()).performClick()
        settle()
        // 操作弹层：条目名标题 + 动作行（语义同列表版：打开详情 / 播放）。
        compose.onNodeWithText("打开详情 / 播放").assertExists()
        compose.onNodeWithText("匹配影片…").assertExists()
        compose.onNodeWithText("打开详情 / 播放").performClick()
        assertEquals("s1:m1", opened)
    }

    @Test
    fun `empty list shows the empty hint`() {
        val repo = FakeDvRepo(context).apply { makeReady() }
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"home\"") -> """{"ok":true,"data":$homeJson}"""
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                payload.contains("\"op\":\"list\"") ->
                    """{"ok":true,"data":{"items":[],"more":false}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo)
        awaitUi { hasNode("没有符合条件的条目") }
        compose.onNodeWithText("没有符合条件的条目").assertExists()
    }

    @Test
    fun `loading holds the reading hint until the list lands`() {
        val repo = FakeDvRepo(context).apply { makeReady() }
        val gate = CompletableDeferred<Unit>()
        val rows = "[${rowJson("Dune", "沙丘", "s1:m1", year = 2024, kind = "movie")}]"
        repo.catalog.gateway = { payload ->
            when {
                payload.contains("\"op\":\"list\"") -> {
                    // 挂起在假核心里，钉住加载文案（list 在 IO 线程跑）。
                    runBlocking { gate.await() }
                    """{"ok":true,"data":{"items":$rows,"more":false}}"""
                }
                payload.contains("\"op\":\"home\"") -> """{"ok":true,"data":$homeJson}"""
                payload.contains("\"op\":\"status\"") ->
                    """{"ok":true,"data":{"running":false,"message":"","files":0,"dirs":0,"scraped":0}}"""
                else -> """{"ok":true,"data":{}}"""
            }
        }
        render(repo)
        compose.onNodeWithText("正在读取媒体库条目…").assertExists()
        compose.onNodeWithText("沙丘").assertDoesNotExist()
        gate.complete(Unit)
        awaitUi { hasNode("沙丘") }
        compose.onNodeWithText("正在读取媒体库条目…").assertDoesNotExist()
    }

    /** awaitUi 的轮询条件用：文案节点在屏（组合还在跑时 fetch 可能抛，吞掉）。 */
    private fun hasNode(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)
}