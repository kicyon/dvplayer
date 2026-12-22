package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.core.ListQuery
import com.dvplayer.core.MediaItem
import com.dvplayer.core.Page
import com.dvplayer.data.DvRepository
import com.dvplayer.design.DvTheme
import com.dvplayer.ui.phone.ui.LocalRepo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 分类页（库内宫格）的状态保留：进详情返回后不重拉首屏、列表原样还在；
 * 换筛选 / 排序时照常重拉。
 *
 * 「进详情再返回」用把 CategoryScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制（下层页离开组合，remember 全丢）。
 * 取数走 [FakeRepo] 注入（核心 JNI 在 JVM 不可用，与 SourceHomeCacheTest
 * 同一注入口径）。每个用例用独立的 sourceId / libraryId：状态缓存按
 * （源, 库）寄存，避免用例之间互相串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CategoryScreenRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：记录每次 items 请求的「库#页#排序」。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        val requests = mutableListOf<String>()

        override suspend fun items(
            libraryId: String,
            page: Int,
            pageSize: Int,
            query: ListQuery?,
        ): Page<MediaItem> {
            requests += "$libraryId#$page#${query?.sort ?: "-"}"
            return Page(
                items = (1..pageSize).map {
                    MediaItem(
                        id = "$libraryId-$page-$it",
                        title = "条目$it",
                        kind = "movie",
                        sourceId = "src",
                    )
                },
                total = 500,
                page = page,
                pageSize = pageSize,
            )
        }
    }

    @Test
    fun `returning from detail keeps the grid without refetching`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        var showing by mutableStateOf(true)
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    if (showing) {
                        CategoryScreen(
                            repo = repo,
                            sourceId = "src-retain",
                            libraryId = "lib-retain",
                            title = "测试库",
                            onBack = {},
                            onOpenDetail = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        // 首屏：拉一次，条目上屏。
        compose.onNodeWithText("条目1").assertExists()
        assertEquals(listOf("lib-retain#1#added"), repo.requests)

        // 进详情（本页移出组合）再返回（重新入组合）。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()

        // 返回后不重拉：请求数不变、列表原样还在
        //（滚动位置由外置的 LazyGridState 一起保住）。
        assertEquals(1, repo.requests.size)
        compose.onNodeWithText("条目1").assertExists()
    }

    @Test
    fun `changing sort still refetches the first screen`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    CategoryScreen(
                        repo = repo,
                        sourceId = "src-sort",
                        libraryId = "lib-sort",
                        title = "测试库",
                        onBack = {},
                        onOpenDetail = {},
                    )
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, repo.requests.size)
        // 切「名称」：筛选变了 → 按新排序重拉首屏（保留语义不能挡住正常换筛选）。
        compose.onNodeWithText("名称").performClick()
        compose.waitForIdle()
        assertEquals(2, repo.requests.size)
        assertEquals("lib-sort#1#name", repo.requests.last())
    }

    @Test
    fun `watched revision change refetches silently on return`() {
        val repo = FakeRepo(RuntimeEnvironment.getApplication())
        var showing by mutableStateOf(true)
        compose.setContent {
            DvTheme(darkTheme = true) {
                CompositionLocalProvider(LocalRepo provides repo) {
                    if (showing) {
                        CategoryScreen(
                            repo = repo,
                            sourceId = "src-watched",
                            libraryId = "lib-watched",
                            title = "测试库",
                            onBack = {},
                            onOpenDetail = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, repo.requests.size)
        compose.onNodeWithText("条目1").assertExists()

        // 详情页标记 / 取消已看会 bump watchedRevision：返回时静默重拉一次，
        // 让「已看」角标跟上（列表先留着，不闪加载态）。
        repo.notifyWatchChanged()
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()

        assertEquals(2, repo.requests.size)
        compose.onNodeWithText("条目1").assertExists()
    }
}