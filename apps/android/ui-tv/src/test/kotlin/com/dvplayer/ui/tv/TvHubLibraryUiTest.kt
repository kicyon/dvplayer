package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.CoreException
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 服务器库内容页（[TvHubLibrary]）的屏幕测试：宫格渲染（标题 / 条目数）、
 * 卡点击路由详情、空库空态、读取失败 + 重试、「加载更多」尾部追加。
 *
 * 取数走 [FakeDvRepo.items]（hub 管线取数口的替身）：[FakeDvRepo.itemsByPage]
 * 按页注入钉分页语义，[FakeDvRepo.itemsError] 钉失败分支。海报在 JVM 上取不
 * 到位图（仓库位图口回 null），卡面走占位底；封面观感由模拟器实跑核对。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvHubLibraryUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
    }

    private fun mediaItem(id: String, title: String) =
        MediaItem(id = id, title = title, kind = "movie", sourceId = "s1")

    private fun render(
        repo: FakeDvRepo,
        onOpenDetail: (String) -> Unit = {},
        onBack: () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvHubLibrary(
                        repo = repo,
                        libraryId = "fnos-guid-1",
                        initialTitle = "飞牛电影库",
                        onOpenDetail = onOpenDetail,
                        onBack = onBack,
                    )
                }
            }
        }
        settle()
    }

    @Test
    fun `grid renders items and card click routes detail`() {
        val repo = FakeDvRepo(context).apply {
            makeReady()
            itemsResult = Page(
                items = listOf(mediaItem("m1", "沙丘"), mediaItem("m2", "沙丘2")),
                total = 2,
                page = 1,
                pageSize = 60,
            )
        }
        var opened: String? = null
        render(repo, onOpenDetail = { opened = it })
        awaitUi { hasNode("沙丘") }
        // 头部：库标题 + 条目数；宫格条目上屏。
        compose.onNodeWithText("飞牛电影库").assertExists()
        compose.onNodeWithText("2 个条目").assertExists()
        compose.onNodeWithText("沙丘2").assertExists()
        // 卡 OK：可点击节点在海报 Box（testTag 定位首卡；与 TvRecordCard 同，
        // DPAD OK 与指针点击同一落点）。
        compose.onAllNodesWithTag("hub-library-card")[0].performClick()
        assertEquals("m1", opened)
    }

    @Test
    fun `cards show resolution and watched badges per existing criteria`() {
        // 角标口径同手机侧 PosterCard：右上角分辨率角标；已看角标顶掉它（同一
        // 角标位同一时刻只显示一个）；已看判据 = isWatched 为 true 或进度 ≥ 0.995。
        val repo = FakeDvRepo(context).apply {
            makeReady()
            itemsResult = Page(
                items = listOf(
                    mediaItem("m1", "分辨率卡").copy(resolution = "1080P"),
                    mediaItem("m2", "已看卡").copy(isWatched = true, resolution = "2160P"),
                    mediaItem("m3", "部分观看卡").copy(progress = 0.4),
                ),
                total = 3,
                page = 1,
                pageSize = 60,
            )
        }
        render(repo)
        awaitUi { hasNode("分辨率卡") }
        compose.onNodeWithText("1080P").assertExists()
        // 已看顶掉分辨率角标：2160P 不上屏，已看角标上屏且仅一个（m3 未看完）。
        compose.onNodeWithText("2160P").assertDoesNotExist()
        assertEquals(
            1,
            compose.onAllNodesWithText("已看").fetchSemanticsNodes().size,
        )
    }

    @Test
    fun `empty library shows the empty hint`() {
        val repo = FakeDvRepo(context).apply { makeReady() }
        render(repo)
        awaitUi { hasNode("这个库还没有条目") }
        compose.onNodeWithText("这个库还没有条目").assertExists()
    }

    @Test
    fun `error shows retry and retry refetches`() {
        val repo = FakeDvRepo(context).apply {
            makeReady()
            itemsError = CoreException("连接超时")
        }
        render(repo)
        awaitUi { hasNode("读取失败：连接超时") }
        compose.onNodeWithText("重试").assertExists()
        // 恢复注入后点重试：重拉成功，失败文案退场、条目上屏。
        repo.itemsError = null
        repo.itemsResult = Page(
            items = listOf(mediaItem("m1", "沙丘")),
            total = 1,
            page = 1,
            pageSize = 60,
        )
        compose.onNodeWithText("重试").performClick()
        awaitUi { hasNode("沙丘") }
        compose.onNodeWithText("读取失败：连接超时").assertDoesNotExist()
    }

    @Test
    fun `load more appends the next page`() {
        val repo = FakeDvRepo(context).apply {
            makeReady()
            // 每页 60 条、共 120 条：第一页 hasMore，第二页取完收回「加载更多」。
            itemsByPage = mapOf(
                1 to Page(
                    items = listOf(mediaItem("m1", "条目一")),
                    total = 120, page = 1, pageSize = 60,
                ),
                2 to Page(
                    items = listOf(mediaItem("m2", "条目二")),
                    total = 120, page = 2, pageSize = 60,
                ),
            )
        }
        render(repo)
        awaitUi { hasNode("加载更多") }
        compose.onNodeWithText("加载更多").performClick()
        // 下一页追加到宫格尾部；total 已取完，「加载更多」退场。
        awaitUi { hasNode("条目二") }
        compose.onNodeWithText("加载更多").assertDoesNotExist()
        compose.onNodeWithText("条目一").assertExists()
        compose.onNodeWithText("120 个条目").assertExists()
    }

    /** awaitUi 的轮询条件用：文案节点在屏（组合还在跑时 fetch 可能抛，吞掉）。 */
    private fun hasNode(text: String): Boolean = runCatching {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }.getOrDefault(false)
}