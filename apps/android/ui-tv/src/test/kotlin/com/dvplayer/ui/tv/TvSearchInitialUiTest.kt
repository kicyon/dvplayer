package com.dvplayer.ui.tv

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.DiscoveryResult
import com.dvplayer.core.MediaItem
import com.dvplayer.core.SearchResult
import com.dvplayer.data.SearchPrefs
import com.dvplayer.design.DvTheme
import org.junit.After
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
 * 搜索双通道（本地首字母直筛 + 服务端 discover）的屏幕测试。
 *
 * 索引拉取走 [FakeDvRepo.browseResult]（空词浏览注入点），用户搜索仍走
 * [FakeDvRepo.searchResult]；[FakeDvRepo.makeReady] 置 hub 就绪触发索引拉取。
 * 进程级 [TvInitialIndexCache] 在每个用例前后清空，避免范围键串数据。
 *
 * 时序口径同 [TvSearchUiTest]：自动时钟 + advanceTimeBy(300) 跨防抖窗口；
 * 本地结果不等防抖（收键盘即上屏），用它钉「本地先出」。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvSearchInitialUiTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context get() = RuntimeEnvironment.getApplication()

    private lateinit var searchPrefs: SearchPrefs

    @Before
    fun setUp() {
        clearTvTestState(context)
        TvInitialIndexCache.clear()
        searchPrefs = SearchPrefs(context)
    }

    @After
    fun tearDown() {
        TvInitialIndexCache.clear()
    }

    private fun mediaItem(id: String, title: String) = MediaItem(
        id = id,
        title = title,
        kind = "movie",
        sourceId = "s1",
    )

    private fun readyRepo(
        browse: List<MediaItem>,
        server: List<MediaItem> = emptyList(),
    ) = FakeDvRepo(context).apply {
        seedSource("s1", "主源")
        makeReady()
        browseResult = DiscoveryResult(items = browse, total = browse.size, more = false)
        searchResult = SearchResult(items = server)
    }

    private fun render(repo: FakeDvRepo) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSearchScreen(searchPrefs) { }
                }
            }
        }
        settle()
    }

    private fun settle() = compose.waitForIdle()

    private fun clickKey(text: String) = compose.onNodeWithText(text).performClick()

    private fun type(vararg letters: String) {
        letters.forEach { letter ->
            clickKey(letter)
            settle()
        }
    }

    /** 等索引拉取落定（空词 discover 已发出且渲染收敛）。 */
    private fun awaitIndex(repo: FakeDvRepo) {
        awaitUi { repo.searchQueries.contains("") }
        settle()
    }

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
    fun `initial query shows local results before the server returns`() {
        val repo = readyRepo(
            browse = listOf(
                mediaItem("s1:lyb", "琅琊榜"),
                mediaItem("s1:lldq", "流浪地球"),
            ),
            server = emptyList(),
        )
        render(repo)
        awaitIndex(repo)
        type("l", "y", "b")
        // 收键盘进结果区：本地结果不等防抖直接上屏（服务端还在 300ms 窗口里）。
        clickKey("搜索")
        settle()
        compose.onNodeWithText("琅琊榜").assertExists()
        compose.onNodeWithText("1 个结果").assertExists()
        // 服务端（空结果）回来后本地结果保留，不闪现空态。
        compose.mainClock.advanceTimeBy(300)
        settle()
        compose.onNodeWithText("琅琊榜").assertExists()
        compose.onNodeWithText("1 个结果").assertExists()
    }

    @Test
    fun `single letter lists every title whose initials contain it`() {
        val repo = readyRepo(
            browse = listOf(
                mediaItem("s1:lyb", "琅琊榜"),
                mediaItem("s1:zl", "战狼"),
                mediaItem("s1:inc", "Inception"),
            ),
        )
        render(repo)
        awaitIndex(repo)
        type("l")
        clickKey("搜索")
        settle()
        // 琅琊榜(l/y/b) 与 战狼(z/l) 命中，Inception 不含 l 不命中。
        compose.onNodeWithText("琅琊榜").assertExists()
        compose.onNodeWithText("战狼").assertExists()
        compose.onNodeWithText("Inception").assertDoesNotExist()
        compose.onNodeWithText("2 个结果").assertExists()
    }

    @Test
    fun `server results supplement local and dedupe by id`() {
        // 服务端回同一条琅琊榜 + 一条沙丘：合并后不重复、本地在前。
        val langya = mediaItem("s1:lyb", "琅琊榜")
        val repo = readyRepo(
            browse = listOf(langya),
            server = listOf(langya, mediaItem("s1:sq", "沙丘")),
        )
        render(repo)
        awaitIndex(repo)
        type("l")
        clickKey("搜索")
        settle()
        compose.mainClock.advanceTimeBy(300)
        settle()
        compose.onNodeWithText("2 个结果").assertExists()
        // 合并去重：琅琊榜只有一个标题节点（重复条目曾崩过结果网格的 key）。
        assertEquals(
            1,
            compose.onAllNodesWithText("琅琊榜").fetchSemanticsNodes().size,
        )
        compose.onNodeWithText("沙丘").assertExists()
    }

    @Test
    fun `chinese query skips local filter and uses the server channel`() {
        val repo = readyRepo(
            browse = listOf(mediaItem("s1:lyb", "琅琊榜")),
            server = listOf(mediaItem("s1:sq", "沙丘")),
        )
        render(repo)
        awaitIndex(repo)
        // 拼音键盘中文层：敲 lang → 候选上屏「狼」→ 查询词是汉字。
        clickKey("中")
        settle()
        type("l", "a", "n", "g")
        settle()
        // 候选行出现（键盘中文模式不回归），点候选上屏。
        compose.onNodeWithText("狼").assertExists()
        clickKey("狼")
        settle()
        clickKey("搜索")
        settle()
        compose.mainClock.advanceTimeBy(300)
        settle()
        // 汉字查询不做本地首字母过滤：索引里的琅琊榜不出，只走服务端（沙丘）。
        compose.onNodeWithText("沙丘").assertExists()
        compose.onNodeWithText("琅琊榜").assertDoesNotExist()
    }

    @Test
    fun `miss on both channels shows the not-found text`() {
        val repo = readyRepo(
            browse = listOf(mediaItem("s1:lyb", "琅琊榜")),
            server = emptyList(),
        )
        render(repo)
        awaitIndex(repo)
        type("x", "y", "z")
        clickKey("搜索")
        settle()
        compose.mainClock.advanceTimeBy(300)
        settle()
        compose.onNodeWithText("没有找到「xyz」").assertExists()
    }

    @Test
    fun `index is fetched once per scope`() {
        val repo = readyRepo(browse = listOf(mediaItem("s1:lyb", "琅琊榜")))
        render(repo)
        awaitIndex(repo)
        settle()
        // 空词浏览只为索引发一次（缓存命中不再拉）。
        val browseCalls = repo.searchQueries.count { it.isEmpty() }
        assertEquals(1, browseCalls)
        assertTrue(repo.searchQueries.contains(""))
    }
}