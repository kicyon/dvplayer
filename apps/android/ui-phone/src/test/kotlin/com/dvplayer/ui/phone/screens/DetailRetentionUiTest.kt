package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.dvplayer.core.CoreException
import com.dvplayer.core.ItemSource
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.core.Person
import com.dvplayer.core.PlayRecord
import com.dvplayer.data.DvRepository
import com.dvplayer.data.PlaybackEvents
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 详情页 Detail→Detail 嵌套返回的状态寄存：从详情页 A 进入详情页 B（演员作品 /
 * 相关影视 / 跨源资源条目同款导航——把 A 移出组合再放回模拟，与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制），返回 A 不重拉已取到的数据，滚动 /
 * 选中集 / 季选择都恢复。
 *
 * 续播 / 切季语义不劣化（616 批推迟本处的原因）：
 * - 播放结束（[PlaybackEvents.revision] +1）→ 照常重取，选中集切到刚播的那集；
 * - 切季 → 照常重取，选集按新季；返回嵌套页时季 / 选中集 / 选集都保住；
 * - 已看修订在外部变过（远端观看记录同步落地）→ 返回时静默重取，角标跟上。
 *
 * 取数走 [FakeRepo] 注入（核心 JNI 在 JVM 不可用，与 DetailSkeletonUiTest
 * 同一注入口径）；寄存缓存按（仓库, 条目 id）键控，每个用例独立仓库实例，
 * 不会串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// 视口加高到 1200dp：详情页内容被 heightIn(min = LocalDvWindow.height=780dp)
// 撑到 780dp+，默认 Robolectric 视口只有 ~470dp，集 / 季胶囊这些 LazyRow 整体
// 在视口外、视口外的 item 不组合（文本节点不存在）。布局分支读 LocalDvWindow
// （默认 360 宽，单列），与真实视口宽度无关，加高只扩大可见区域、不改布局。
@Config(sdk = [35], qualifiers = "w411dp-h1200dp")
class DetailRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：各取数口计次，夹具按 id 给。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        var detailCalls = 0
        var childrenCalls = 0
        var recordsCalls = 0
        var peopleCalls = 0
        var versionsCalls = 0

        val details = mutableMapOf<String, MediaDetail>()
        val childPages = mutableMapOf<String, List<MediaItem>>()
        val versionRows = mutableMapOf<String, List<ItemSource>>()
        var recordList: List<PlayRecord> = emptyList()

        /**
         * detailVersions 的兜底夹具：series 页的版本请求目标是选中集 id
         *（versionTargetId = selectedEpisodeId ?: effectiveId），按剧 id 给的
         * 夹具命不中。给非空兜底让版本卡区域始终渲染——它是普通 Column
         *（全组合），当滚动锚点把集 LazyRow 带进视口用。
         */
        var fallbackVersions: List<ItemSource> = emptyList()

        override suspend fun detail(itemId: String): MediaDetail {
            detailCalls++
            return details[itemId] ?: throw CoreException("没有夹具：$itemId")
        }

        override suspend fun children(
            parentId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> {
            childrenCalls++
            val items = childPages[parentId].orEmpty()
            return Page(items = items, total = items.size.toLong(), page = page, pageSize = pageSize)
        }

        override suspend fun records(): List<PlayRecord> {
            recordsCalls++
            return recordList
        }

        override suspend fun people(itemId: String): List<Person> {
            peopleCalls++
            return emptyList()
        }

        override suspend fun detailVersions(
            itemId: String,
            currentOnly: Boolean,
        ): List<ItemSource> {
            versionsCalls++
            return versionRows[itemId] ?: fallbackVersions
        }
    }

    private fun episode(id: String, title: String, number: Int) = MediaItem(
        id = id,
        title = title,
        kind = "episode",
        sourceId = "s1",
        episodeNumber = number,
    )

    private fun record(itemId: String, title: String, positionSeconds: Long, durationSeconds: Long) =
        PlayRecord(
            itemId = itemId,
            title = title,
            sourceId = "s1",
            positionSeconds = positionSeconds,
            durationSeconds = durationSeconds,
            lastPlayed = 1_700_000_000L,
        )

    private fun movie(id: String, title: String) =
        MediaDetail(id = id, title = title, kind = "movie")

    /** 等文本上屏：取数可能切调度器，waitForIdle 不等它，轮询到可见为止。 */
    private fun awaitText(text: String) {
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            compose.waitForIdle()
            if (compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()) return
            if (System.currentTimeMillis() >= deadline) {
                compose.onNodeWithText(text).assertExists()
            }
            Thread.sleep(25)
        }
    }

    /** 等条件成立（异步取数落地这类）。 */
    private fun awaitCondition(desc: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            compose.waitForIdle()
            if (condition()) return
            if (System.currentTimeMillis() >= deadline) fail("等待条件超时：$desc")
            Thread.sleep(25)
        }
    }

    /**
     * 把季胶囊 / 集卡片滚进视口：集列表是 LazyRow，测试小视口下整个 LazyRow
     * 在视口外时视口外的 item 不组合（文本节点不存在，awaitText 会超时）。
     * 版本卡区域是普通 Column（随页面全组合），拿它的首卡当锚点滚一下，
     * 其上方的季胶囊行与集卡片行就都进了视口。
     */
    private fun scrollEpisodesIntoView(anchorText: String) {
        // 「选集」标题在集加载完成后才组合——它出现即代表取数落地。
        awaitText("选集")
        awaitText(anchorText)
        compose.onNodeWithText(anchorText).performScrollTo()
    }

    /**
     * 等在飞 effect 落定再记基线：版本 effect 会随详情落地跑第二轮
     *（键里带 tmdbId / kind），不等它就把计数当基线会误判。
     * probe 放参数表最后：调用处用尾 lambda 语法。
     */
    private fun awaitStable(stableMs: Long = 600, probe: () -> Int) {
        var last = -1
        var lastChange = System.currentTimeMillis()
        while (System.currentTimeMillis() - lastChange < stableMs) {
            compose.waitForIdle()
            val now = probe()
            if (now != last) {
                last = now
                lastChange = System.currentTimeMillis()
            }
            Thread.sleep(25)
        }
        compose.waitForIdle()
    }

    /** 渲染 A / B 两页切换：showingA 翻转 = 媒体栈压栈 / 退栈（移出组合再放回）。 */
    private fun renderStack(
        repo: FakeRepo,
        aId: String,
        bId: String,
        showingA: () -> Boolean,
    ) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    val id = if (showingA()) aId else bId
                    DetailScreen(
                        repo = repo,
                        itemId = id,
                        onBack = {},
                        onPlay = { _, _, _, _ -> },
                        onOpenDetail = {},
                    )
                }
            }
        }
    }

    @Test
    fun `nested detail return keeps data and scroll without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        val aId = "ret-nested-a"
        val bId = "ret-nested-b"
        repo.details[aId] = movie(aId, "回归电影甲")
        repo.details[bId] = movie(bId, "嵌套电影乙")
        // 24 张资源卡把页面撑到任何测试屏都放不下，滚动位置才可断言。
        repo.versionRows[aId] = (1..24).map { i ->
            ItemSource(
                itemId = if (i == 1) aId else "$aId-src$i",
                sourceId = "s$i",
                sourceName = "源甲$i",
            )
        }
        repo.versionRows[bId] = listOf(
            ItemSource(itemId = bId, sourceId = "s1", sourceName = "源乙1"),
        )
        var showingA by mutableStateOf(true)
        renderStack(repo, aId, bId) { showingA }
        awaitText("回归电影甲")
        awaitText("源甲24")
        awaitStable { repo.detailCalls + repo.versionsCalls }
        assertEquals(1, repo.detailCalls)
        assertEquals(1, repo.childrenCalls)
        assertEquals(1, repo.recordsCalls)
        assertEquals(1, repo.peopleCalls)

        // 滚到底：最后一张资源卡可见。
        compose.onNodeWithText("源甲24").performScrollTo()
        compose.onNodeWithText("源甲24").assertIsDisplayed()

        // Detail→Detail：压入 B（A 移出组合），B 正常加载。
        showingA = false
        compose.waitForIdle()
        awaitText("嵌套电影乙")
        assertEquals(2, repo.detailCalls)
        awaitStable { repo.detailCalls + repo.versionsCalls }
        // 基线在压栈完成后记：B 的取数也算在内，返回后只比「有没有再涨」。
        val detailAfterNested = repo.detailCalls
        val childrenAfterNested = repo.childrenCalls
        val recordsAfterNested = repo.recordsCalls
        val peopleAfterNested = repo.peopleCalls
        val versionsAfterNested = repo.versionsCalls

        // 返回 A：不重拉、不闪骨架，数据 / 滚动位置都在。
        showingA = true
        compose.waitForIdle()
        awaitText("回归电影甲")
        compose.onNodeWithTag("detail-skeleton").assertDoesNotExist()
        assertEquals(detailAfterNested, repo.detailCalls)
        assertEquals(childrenAfterNested, repo.childrenCalls)
        assertEquals(recordsAfterNested, repo.recordsCalls)
        assertEquals(peopleAfterNested, repo.peopleCalls)
        assertEquals(versionsAfterNested, repo.versionsCalls)
        // 滚动位置恢复：滚到底的卡片仍然可见（回到顶部会把它裁出视口）。
        compose.onNodeWithText("源甲24").assertIsDisplayed()
    }

    @Test
    fun `playback revision refetches and jumps selection to played episode`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        val seriesId = "ret-play-series"
        val bId = "ret-play-b"
        repo.details[seriesId] = MediaDetail(id = seriesId, title = "播放剧", kind = "series")
        repo.details[bId] = movie(bId, "嵌套电影")
        repo.childPages[seriesId] = listOf(
            episode("$seriesId-e1", "第1集", 1),
            episode("$seriesId-e2", "第2集", 2),
            episode("$seriesId-e3", "第3集", 3),
        )
        // 入口续播点停在第 1 集（30%）。
        repo.recordList = listOf(record("$seriesId-e1", "第1集", 18, 60))
        // 版本卡区域是普通 Column（全组合），拿它当滚动锚点：测试小视口下集
        // LazyRow 整体在视口外、视口外的 item 不组合（文本节点不存在），先把
        // 锚点滚进视口，集卡片才会被组合出来。series 的版本请求目标是选中集
        // id，夹具走兜底（见 [FakeRepo.fallbackVersions]）。
        repo.fallbackVersions = listOf(
            ItemSource(itemId = "$seriesId-src1", sourceId = "s1", sourceName = "源甲1"),
        )
        var showingA by mutableStateOf(true)
        renderStack(repo, seriesId, bId) { showingA }
        scrollEpisodesIntoView("源甲1")
        // 集卡片有集号时渲染「第 N 集」（不渲染条目 title），见 EpisodeCard。
        awaitText("第 1 集")
        // 选中集 = 续播集：播放胶囊 meta 带集号与进度。
        compose.onNodeWithText("E1 · 00:18").assertExists()
        awaitStable { repo.detailCalls + repo.versionsCalls }
        assertEquals(1, repo.detailCalls)

        // 播放结束：进度先落地再发修订（与播放器同一顺序），revision +1 →
        // 主 effect 守卫失配 → 重取；选中集切到刚播的那集。
        repo.recordList = listOf(
            record("$seriesId-e3", "第3集", 30, 60),
            record("$seriesId-e1", "第1集", 18, 60),
        )
        PlaybackEvents.notifyPlaybackClosed("$seriesId-e3")
        awaitCondition("播放结束后重取") { repo.detailCalls >= 2 }
        compose.waitForIdle()
        compose.onNodeWithText("E3 · 00:30").assertExists()
        awaitStable { repo.detailCalls + repo.versionsCalls }
        assertEquals(2, repo.detailCalls)

        // Detail→Detail → 返回：修订没再变，不再重取，状态原样恢复。
        showingA = false
        compose.waitForIdle()
        awaitText("嵌套电影")
        awaitStable { repo.detailCalls + repo.versionsCalls }
        val detailAfterNested = repo.detailCalls
        showingA = true
        compose.waitForIdle()
        awaitText("第 1 集")
        assertEquals(detailAfterNested, repo.detailCalls)
        compose.onNodeWithText("E3 · 00:30").assertExists()
    }

    @Test
    fun `season switch refetches and nested return keeps season and selection`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        val seriesId = "ret-season-series"
        val s1 = "$seriesId-s1"
        val s2 = "$seriesId-s2"
        val bId = "ret-season-b"
        repo.details[seriesId] = MediaDetail(id = seriesId, title = "多季剧", kind = "series")
        repo.details[bId] = movie(bId, "嵌套电影")
        repo.childPages[seriesId] = listOf(
            MediaItem(id = s1, title = "第一季", kind = "season", sourceId = "s1", seasonNumber = 1),
            MediaItem(id = s2, title = "第二季", kind = "season", sourceId = "s1", seasonNumber = 2),
        )
        repo.childPages[s1] = listOf(
            episode("$s1-e1", "S1第一集", 1),
            episode("$s1-e2", "S1第二集", 2),
            episode("$s1-e3", "S1第三集", 3),
        )
        repo.childPages[s2] = listOf(
            episode("$s2-e1", "S2第一集", 1),
            episode("$s2-e2", "S2第二集", 2),
            episode("$s2-e3", "S2第三集", 3),
        )
        // S2 有一集看到一半：切季后续播 / 选中集跟着它走。
        repo.recordList = listOf(record("$s2-e2", "S2第二集", 60, 120))
        // 版本卡锚点：见 [scrollEpisodesIntoView] 的说明；夹具走兜底。
        repo.fallbackVersions = listOf(
            ItemSource(itemId = "$seriesId-src1", sourceId = "s1", sourceName = "源乙1"),
        )
        var showingA by mutableStateOf(true)
        renderStack(repo, seriesId, bId) { showingA }
        scrollEpisodesIntoView("源乙1")
        // 集卡片渲染「第 N 集」（各季同名，季别靠播放胶囊 meta 的季号区分）。
        awaitText("第 1 集")
        awaitStable { repo.detailCalls + repo.childrenCalls }
        // 默认停第一季，选中本季第 1 集（S1 没有续播集）。
        compose.onNodeWithText("S01").assertExists()
        compose.onNodeWithText("S02").assertExists()
        compose.onNodeWithText("S1 E1").assertExists()

        // 切季：照常重取（seasonTick 守卫失配），选集按新季、选中续播集。
        compose.onNodeWithText("S02").performClick()
        // 切季后卡片文本与 S1 同名，等带季号的 meta 出现确认新季落地。
        // 切季后选中 = 续播集（S2 第 2 集，不是首集）——这本身就是一个
        // 「非默认选中集」，嵌套返回时它被保住即证明选中集寄存生效。
        awaitText("S2 E2 · 01:00")
        awaitStable { repo.detailCalls + repo.childrenCalls }
        assertEquals(2, repo.detailCalls)
        compose.onNodeWithText("S2 E2 · 01:00").assertExists()

        // Detail→Detail → 返回：季 / 选中集 / 选集都保住，不重拉。
        showingA = false
        compose.waitForIdle()
        awaitText("嵌套电影")
        awaitStable { repo.detailCalls + repo.childrenCalls }
        val detailAfterNested = repo.detailCalls
        val childrenAfterNested = repo.childrenCalls
        showingA = true
        compose.waitForIdle()
        awaitText("第 1 集")
        assertEquals(detailAfterNested, repo.detailCalls)
        assertEquals(childrenAfterNested, repo.childrenCalls)
        // 仍停在 S2 且选中集保住：meta 还是 S2 的续播集（没退回首集 S2 E1），
        // S1 的 meta 已不在。
        compose.onNodeWithText("S2 E2 · 01:00").assertExists()
        compose.onNodeWithText("S1 E1").assertDoesNotExist()
    }

    @Test
    fun `watched change while nested refetches silently on return`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        val aId = "ret-watch-a"
        val bId = "ret-watch-b"
        repo.details[aId] = movie(aId, "已看剧甲")
        repo.details[bId] = movie(bId, "已看剧乙")
        var showingA by mutableStateOf(true)
        renderStack(repo, aId, bId) { showingA }
        awaitText("已看剧甲")
        assertEquals(1, repo.detailCalls)
        compose.onNodeWithText("标记已看").assertExists()

        // 在 B 页期间外部已看变更落地（远端观看记录同步同款信号）。
        showingA = false
        compose.waitForIdle()
        awaitText("已看剧乙")
        repo.notifyWatchChanged()
        repo.details[aId] = repo.details.getValue(aId).copy(isWatched = true)

        // 返回 A：已看修订守卫失配 → 静默重取，角标跟上（重取期间旧数据不空）。
        showingA = true
        compose.waitForIdle()
        awaitText("已观看")
        assertEquals(3, repo.detailCalls)
        compose.onNodeWithText("标记已看").assertDoesNotExist()
    }
}