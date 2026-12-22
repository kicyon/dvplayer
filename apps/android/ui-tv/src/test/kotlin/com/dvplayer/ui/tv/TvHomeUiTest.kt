package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.MediaLibrary
import com.dvplayer.core.Page
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.HomeFeed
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
import kotlin.concurrent.thread

/**
 * 首页的无源引导 / Hero 渲染与回调 / 续播回退帧 / 卡片行路由 / 加载态覆盖。
 *
 * 取数走 [FakeDvRepo]：feed 是真实的 [HomeFeed]（行 / hero 只能经 load()
 * 写入），候选 / 库 / 记录都由 fake 喂；hero 详情补全走 fake 的 detail 口
 * （默认抛错，管线按失败跳过）。加载管线跑在 IO / 后台线程，落点时机用
 * [awaitUi] 收敛。
 *
 * 轮播换帧（6s）与初始焦点重试循环在测试时钟下挂起，不影响断言；
 * 焦点落点（播放钮初始焦点）不在 Robolectric 断言范围，需真盒验证。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvHomeUiTest : TvScreenTestBase() {

    @Before
    fun setUp() {
        clearTvTestState(context)
        blockNetworkFast()
    }

    private fun mediaItem(
        id: String,
        title: String,
        sourceId: String = "s1",
        poster: String? = "/p/$id.jpg",
    ) = MediaItem(id = id, title = title, kind = "movie", sourceId = sourceId, posterPath = poster)

    private fun playRecord(
        itemId: String,
        title: String,
        sourceId: String = "s1",
        position: Long = 300,
        duration: Long = 1200,
    ) = PlayRecord(
        itemId = itemId,
        title = title,
        sourceId = sourceId,
        positionSeconds = position,
        durationSeconds = duration,
    )

    private fun library(sourceId: String = "s1") =
        MediaLibrary(id = "lib-$sourceId", title = "库", sourceId = sourceId)

    private fun render(
        repo: FakeDvRepo,
        feed: HomeFeed,
        onOpenDetail: (String) -> Unit = {},
        onPlayItem: (String) -> Unit = {},
        onAddSource: () -> Unit = {},
        sourceLabel: String = "全部源",
        onOpenLibrary: () -> Unit = {},
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    HomeScreen(
                        feed, onOpenDetail, onPlayItem, onAddSource,
                        FocusRequester(), sourceLabel, onOpenLibrary = onOpenLibrary,
                    )
                }
            }
        }
        settle()
    }

    @Test
    fun `library entry card shows in the row area and fires the callback`() {
        // 有源态行区首行渲染媒体库入口卡；OK 走 onOpenLibrary（宿主开列表页）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            makeReady()
        }
        var opened = false
        render(repo, HomeFeed(repo), onOpenLibrary = { opened = true })
        compose.onNodeWithText("媒体库").assertExists()
        compose.onNode(hasText("媒体库") and hasClickAction()).performClick()
        assertTrue(opened)
    }

    @Test
    fun `no source guide hides the library entry card`() {
        // 无源引导态不渲染行区，入口卡也不出现（引导占满视口）；
        // 引导不是加载态，骨架也不出现。
        val repo = FakeDvRepo(context).apply { makeReady() }
        render(repo, HomeFeed(repo))
        compose.onNodeWithText("还没有源").assertExists()
        compose.onNodeWithText("媒体库").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeSkeleton").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeHeroSkeleton").assertDoesNotExist()
    }

    @Test
    fun `no source guide shows and add source fires the callback`() {
        // 引导条件：ready 且无源——空配置 connect 提前返回置 ready。
        val repo = FakeDvRepo(context).apply { makeReady() }
        var added = false
        render(repo, HomeFeed(repo), onAddSource = { added = true })
        compose.onNodeWithText("还没有源").assertExists()
        compose.onNodeWithText("先添加一个媒体源，首页才会展示内容。").assertExists()
        compose.onNode(hasText("添加源") and hasClickAction()).performClick()
        assertTrue(added)
    }

    @Test
    fun `source chip overlays the home and fires the callback`() {
        // 胶囊悬浮盖在 Hero 左上、随内容滚动（自定义标签上屏），OK 走 onAddSource。
        val repo = FakeDvRepo(context).apply { makeReady() }
        var added = false
        render(repo, HomeFeed(repo), sourceLabel = "源一", onAddSource = { added = true })
        compose.onNodeWithText("源一").assertExists()
        compose.onNode(hasText("源一") and hasClickAction()).performClick()
        assertTrue(added)
    }

    @Test
    fun `hero renders enriched data and routes play and detail`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "沙丘")))
            detailResult = MediaDetail(
                id = "s1:m1",
                title = "沙丘",
                kind = "movie",
                overview = "厄拉科斯的故事",
                rating = 8.6,
                genres = listOf("科幻"),
                backdropPath = "/bd1.jpg",
            )
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var played: String? = null
        var opened: String? = null
        render(repo, feed, onOpenDetail = { opened = it }, onPlayItem = { played = it })
        // 详情补全的字段上屏：简介 / 评分徽章 / 类型 chips。
        compose.onNodeWithText("厄拉科斯的故事").assertExists()
        compose.onNodeWithText("★ 8.6").assertExists()
        compose.onNodeWithText("科幻").assertExists()
        // 播放 / 详情两钮各自路由（候选池只有一条，首帧确定）。
        compose.onNodeWithText("播放").performClick()
        assertEquals("s1:m1", played)
        compose.onNodeWithText("详情").performClick()
        assertEquals("s1:m1", opened)
    }

    @Test
    fun `folder kind items stay out of the hero carousel`() {
        // 飞牛的 Directory 是未刮削目录：有竖版海报、没有横版图 / 简介。
        // 桌面 hero 排除 isFolder（LibrariesPage.buildHeroPool），TV 同口径——
        // 候选池只留内容条目；「最近添加」行不动（桌面 / 手机的库行同样
        // 不过滤目录，三端一致）。
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            itemsResult = Page(
                items = listOf(
                    mediaItem("s1:m1", "电影一部"),
                    MediaItem(
                        id = "s1:f1",
                        title = "未刮削目录",
                        kind = "folder",
                        sourceId = "s1",
                        posterPath = "/p/f1.jpg",
                    ),
                ),
            )
            // detail 不设：hero 补全管线按失败跳过，只断基础卡。
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        // hero 只有一张基础卡，目录条目不在其中。
        assertEquals(listOf("s1:m1"), feed.heroes.map { it.itemId })
        // 行口径不变：目录条目照常进「最近添加」。
        val recent = feed.rows.first { it.key == "recent" }.cards.map { it.itemId }
        assertEquals(listOf("s1:m1", "s1:f1"), recent)
    }

    @Test
    fun `resume records fall back into the hero carousel`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            recordsResult = listOf(
                playRecord("s1:r1", "某剧 第七集").copy(
                    seriesTitle = "某剧",
                    seasonNumber = 1,
                    episodeNumber = 7,
                ),
            )
            // items 为空：hero 候选池空，回退续播卡。
            libraryResult = listOf(library())
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var played: String? = null
        render(repo, feed, onPlayItem = { played = it })
        // 回退帧带播放 / 详情两钮（常规行卡没有），播放直进记录条目。
        compose.onNodeWithText("播放").assertExists()
        compose.onNodeWithText("详情").assertExists()
        compose.onNodeWithText("播放").performClick()
        assertEquals("s1:r1", played)
    }

    @Test
    fun `resume row card click plays the item`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            // 无已连源：最近添加行为空；续播行带卡，hero 候选池空回退续播帧。
            recordsResult = listOf(playRecord("s1:r1", "追到一半", "s1", position = 300, duration = 1200))
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var played: String? = null
        render(repo, feed, onPlayItem = { played = it })
        // 续播卡的剩余时间角标在可点击盒内（与观看页同口径）。
        compose.onNode(hasText(remainingLabel(900)) and hasClickAction()).performClick()
        assertEquals("s1:r1", played)
    }

    @Test
    fun `recent row card click opens detail`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s2", "源二")
            markConnected("s2")
            libraryResult = listOf(library("s2"))
            // 无图：hero 候选池空、无回退帧，行区贴顶完整在首屏内。
            itemsResult = Page(items = listOf(mediaItem("s2:m1", "最近添加的片", "s2", poster = null)))
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        var opened: String? = null
        render(repo, feed, onOpenDetail = { opened = it })
        // 经源徽标点卡 → 详情页（非续播行的路由约定）。
        compose.onNode(hasText("源二") and hasClickAction()).performClick()
        assertEquals("s2:m1", opened)
    }

    @Test
    fun `loading hint holds until the feed lands`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            recordsResult = listOf(playRecord("s1:r1", "追到一半"))
            itemsResult = Page(items = listOf(mediaItem("s1:m1", "最近添加的片")))
            gate = CompletableDeferred()
        }
        val feed = HomeFeed(repo)
        // 后台线程跑加载管线：records 被闸门挂住，feed 停在 loading。
        val loader = thread { runBlocking { feed.load() } }
        render(repo, feed)
        awaitUi { feed.loading }
        compose.waitForIdle()
        // 加载态：首页骨架占位（hero 大图区 + 行区），真卡还不在。
        compose.onNodeWithTag("tvHomeHeroSkeleton").assertExists()
        compose.onNodeWithTag("tvHomeSkeleton").assertExists()
        compose.onNodeWithText("追到一半").assertDoesNotExist()
        // 放行：行填充、hero 基础卡上屏，骨架逐块退场。
        repo.gate!!.complete(Unit)
        loader.join(8_000)
        compose.waitForIdle()
        compose.onNodeWithTag("tvHomeSkeleton").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeHeroSkeleton").assertDoesNotExist()
        compose.onNodeWithText("追到一半").assertExists()
    }

    @Test
    fun `skeleton covers the pre-ready connect window`() {
        // 仓库未就绪（connect 进行中）：首屏是骨架占位，不是无源引导也不是空版式。
        val repo = FakeDvRepo(context)
        render(repo, HomeFeed(repo))
        compose.onNodeWithTag("tvHomeHeroSkeleton").assertExists()
        compose.onNodeWithTag("tvHomeSkeleton").assertExists()
        compose.onNodeWithText("还没有源").assertDoesNotExist()
        compose.onNodeWithText("媒体库").assertDoesNotExist()
    }

    @Test
    fun `empty rows show placeholders when not loading`() {
        val repo = FakeDvRepo(context).apply {
            seedSource("s1", "源一")
            markConnected("s1")
            libraryResult = listOf(library())
            // 记录与列表都空：两行都走空文案。
        }
        val feed = HomeFeed(repo)
        runBlocking { feed.load() }
        render(repo, feed)
        // 加载结束（行已发布、hero 无数据）：骨架退场，两行各一条空文案。
        compose.onNodeWithTag("tvHomeSkeleton").assertDoesNotExist()
        compose.onNodeWithTag("tvHomeHeroSkeleton").assertDoesNotExist()
        // 继续观看 / 最近添加两行各一条空文案。
        assertEquals(2, compose.onAllNodesWithText("暂无内容").fetchSemanticsNodes().size)
        // 有源（未连上）不显示无源引导。
        compose.onNodeWithText("还没有源").assertDoesNotExist()
    }
}
