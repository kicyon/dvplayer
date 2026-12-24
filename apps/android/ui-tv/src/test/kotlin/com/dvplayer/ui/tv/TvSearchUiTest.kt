package com.dvplayer.ui.tv

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.MediaItem
import com.dvplayer.core.SearchResult
import com.dvplayer.core.SourceFailure
import com.dvplayer.data.SearchPrefs
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 搜索页的搜索状态机与键盘收合覆盖：防抖（加载态 / 只记最终词 / 空词清空）、
 * 部分源失败与全失败的错误文案、结果卡路由、历史词块、BACK 先收键盘。
 *
 * 范围切换契约（与手机搜索页同口径）：
 * - 选单源 → 切回「所有媒体库」：重新发起 sources / libraries 都为空的全量
 *   搜索，chip 与实际参数严格一致；
 * - 全部范围零命中且单源失败：主消息仍是「没有找到」，失败源只出行内提示，
 *   不得顶替主消息。
 *
 * 协程时序口径：**自动时钟（默认）+ 显式推进**。敲键与点击后
 * `waitForIdle()` 收敛渲染；防抖窗口用 `mainClock.advanceTimeBy(300)` 精确
 * 跨过。实测 waitForIdle 不会吃掉挂起的 delay（防抖在两次敲键之间不会误触发），
 * 所以「只记最终词」可以直接断言。
 *
 * 不用手动时钟（autoAdvance=false）：Robolectric 下实测真实屏幕上的
 * performClick / OnClick 语义动作在手动时钟里不生效（探针与全量失败各一轮），
 * 自动时钟无此问题——时间控制一律走 advanceTimeBy。
 *
 * 取数走 [FakeDvRepo]（search 可控返回 / 抛错）；卡片点击经合并语义定位
 * （海报卡的可点击盒内只有源徽标，标题在盒外）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvSearchUiTest {

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private lateinit var searchPrefs: SearchPrefs

    @Before
    fun setUp() {
        clearTvTestState(context)
        searchPrefs = SearchPrefs(context)
    }

    /** 收敛渲染与挂起的工作（不动虚拟时间）。 */
    private fun settle() = compose.waitForIdle()

    private fun mediaItem(id: String, title: String, sourceId: String = "s1") = MediaItem(
        id = id,
        title = title,
        kind = "movie",
        sourceId = sourceId,
    )

    private fun render(repo: FakeDvRepo, onOpenDetail: (String) -> Unit = {}) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvSearchScreen(searchPrefs, onOpenDetail)
                }
            }
        }
        settle()
    }

    private fun clickKey(text: String) = compose.onNodeWithText(text).performClick()

    /** 敲入字母（默认英文层，字母直接进查询）。 */
    private fun type(vararg letters: String) {
        letters.forEach { letter ->
            clickKey(letter)
            settle()
        }
    }

    @Test
    fun `typing debounces and only the final word is searched`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            searchResult = SearchResult(items = listOf(mediaItem("s1:m1", "沙丘")))
        }
        render(repo)
        // 连敲三个字母：每次重启防抖，中间词不搜。
        type("a", "b", "c")
        // 收键盘进结果区：防抖还没到点，加载态上屏。
        clickKey("搜索")
        settle()
        compose.onNodeWithText("搜索中…").assertExists()
        // 跨过 300ms 防抖窗口：只搜最终词。
        compose.mainClock.advanceTimeBy(300)
        settle()
        assertEquals(listOf("abc"), repo.searchQueries.toList())
        // 历史只记最终词（中间词 a / ab 不留）。
        assertEquals(listOf("abc"), searchPrefs.history)
        compose.onNodeWithText("1 个结果").assertExists()
        compose.onNodeWithText("沙丘").assertExists()
        compose.onNodeWithText("搜索中…").assertDoesNotExist()
    }

    @Test
    fun `clearing the query resets results and shows history`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            searchResult = SearchResult(items = listOf(mediaItem("s1:m1", "沙丘")))
        }
        render(repo)
        type("a")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        compose.onNodeWithText("1 个结果").assertExists()
        // 清除：空词复位结果与搜索态，历史块顶上来。
        clickKey("清除")
        settle()
        compose.onNodeWithText("1 个结果").assertDoesNotExist()
        compose.onNodeWithText("搜索历史").assertExists()
        compose.onNodeWithText("a").assertExists()
        // 空词不再发起搜索。
        val callsAfterClear = repo.searchQueries.size
        compose.mainClock.advanceTimeBy(600)
        settle()
        assertEquals(callsAfterClear, repo.searchQueries.size)
    }

    @Test
    fun `partial source failure shows the not-responding hint`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            searchResult = SearchResult(
                items = listOf(mediaItem("s1:m1", "沙丘")),
                failed = listOf(SourceFailure(sourceId = "s2", sourceName = "源二", error = "timeout")),
            )
        }
        render(repo)
        type("s", "h", "a")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        // 有结果 + 部分源失败：计数与「N 个源没响应」同屏。
        compose.onNodeWithText("1 个结果").assertExists()
        compose.onNodeWithText("有 1 个源没响应").assertExists()
    }

    @Test
    fun `all sources failing shows the error text`() {
        val repo = FakeDvRepo(context).apply {
            searchError = RuntimeException("源全部超时")
        }
        render(repo)
        type("x")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        // 无结果 + 全失败：错误文案顶替「没有找到」。
        compose.onNodeWithText("源全部超时").assertExists()
        compose.onNodeWithText("没有找到「x」").assertDoesNotExist()
    }

    @Test
    fun `zero hits with one source failing keeps the not-found message`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            // 全部范围零命中、恰有一个源失败：主消息必须仍是「没有找到」，
            // 失败源只出行内提示——顶替主消息会让「全部零命中」与
            // 「范围停在旧单源」在屏幕上无法区分。
            searchResult = SearchResult(
                items = emptyList(),
                failed = listOf(SourceFailure(sourceId = "s2", sourceName = "源二", error = "timeout")),
            )
        }
        render(repo)
        type("x")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        compose.onNodeWithText("没有找到「x」").assertExists()
        compose.onNodeWithText("有 1 个源没响应").assertExists()
    }

    @Test
    fun `switching scope back to all re-issues the full search`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            seedSource("s2", "源二")
        }
        render(repo)
        type("s", "a")
        compose.mainClock.advanceTimeBy(300)
        settle()
        // 默认全部范围：sources / libraries 都为空。
        assertEquals(listOf("q=sa|sources=[]|libs=[]"), repo.discoverCalls.toList())
        // 选单源：只搜该源，chip 同步。
        compose.onNodeWithText("范围：", substring = true).performClick()
        settle()
        clickKey("整个源 · 源一")
        settle()
        compose.mainClock.advanceTimeBy(300)
        settle()
        assertEquals("q=sa|sources=[s1]|libs=[]", repo.discoverCalls.last())
        compose.onNodeWithText("范围：源一").assertExists()
        // 切回「所有媒体库」：必须重新发起全量搜索，chip 回到全部。
        compose.onNodeWithText("范围：", substring = true).performClick()
        settle()
        clickKey("所有媒体库")
        settle()
        compose.mainClock.advanceTimeBy(300)
        settle()
        assertEquals("q=sa|sources=[]|libs=[]", repo.discoverCalls.last())
        compose.onNodeWithText("范围：所有媒体库").assertExists()
    }

    @Test
    fun `no match shows the not-found text`() {
        val repo = FakeDvRepo(context)
        render(repo)
        type("x")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        compose.onNodeWithText("没有找到「x」").assertExists()
    }

    @Test
    fun `back closes the keyboard first`() {
        val repo = FakeDvRepo(context)
        render(repo)
        type("a")
        // BACK：先收键盘（搜索页自己的 BackHandler），结果区带出加载 / 结果。
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        // 键盘撤下：清空键消失，切换钮翻「输入」。
        compose.onNodeWithText("清空").assertDoesNotExist()
        compose.onNodeWithText("输入").assertExists()
        // 仍在搜索页：点「输入」键盘重新弹回。
        clickKey("输入")
        settle()
        compose.onNodeWithText("清空").assertExists()
    }

    @Test
    fun `search key closes keyboard and shows results`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            searchResult = SearchResult(items = listOf(mediaItem("s1:m1", "沙丘")))
        }
        render(repo)
        type("s", "h", "a")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        // 键盘撤下、结果上屏、切换钮翻「输入」。
        compose.onNodeWithText("清空").assertDoesNotExist()
        compose.onNodeWithText("1 个结果").assertExists()
        compose.onNodeWithText("输入").assertExists()
    }

    @Test
    fun `result card click routes to detail`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            searchResult = SearchResult(items = listOf(mediaItem("s1:m1", "沙丘")))
        }
        var opened: String? = null
        render(repo, onOpenDetail = { opened = it })
        type("s", "h", "a")
        compose.mainClock.advanceTimeBy(300)
        settle()
        clickKey("搜索")
        settle()
        // 海报卡的可点击盒内是源徽标（标题在盒外）：经徽标合并节点点击。
        compose.onNode(hasText("主源") and hasClickAction()).performClick()
        assertEquals("s1:m1", opened)
    }

    @Test
    fun `history pick searches the picked word`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "主源")
            searchResult = SearchResult(items = listOf(mediaItem("s1:m2", "旧词的结果")))
        }
        searchPrefs.remember("旧词")
        render(repo)
        // 空词 + 未搜索 + 有历史：收键盘看历史块。
        clickKey("收起")
        settle()
        compose.onNodeWithText("搜索历史").assertExists()
        clickKey("旧词")
        settle()
        // 点历史词即发起搜索（防抖窗口内先加载态）。
        compose.mainClock.advanceTimeBy(300)
        settle()
        assertEquals(listOf("旧词"), repo.searchQueries.toList())
        compose.onNodeWithText("旧词的结果").assertExists()
    }

    @Test
    fun `history clear wipes the block`() {
        val repo = FakeDvRepo(context)
        searchPrefs.remember("旧词")
        render(repo)
        clickKey("收起")
        settle()
        compose.onNodeWithText("搜索历史").assertExists()
        clickKey("清空")
        settle()
        compose.onNodeWithText("搜索历史").assertDoesNotExist()
        assertEquals(emptyList<String>(), searchPrefs.history)
    }
}
