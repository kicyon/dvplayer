package com.dvplayer.ui.phone.screens

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.data.DvRepository
import com.dvplayer.data.LibraryPrefs
import com.dvplayer.design.DvTheme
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
 * 源列表页（媒体栈根页）的状态保留：从源首页返回后网盘账号资料不重发；
 * 源配置变化（加 / 删源）时照常重取资料；「最后播放」records 是返回本页
 * 时的有意重取，保持原样。
 *
 * 「从源首页返回」用把 SourceListScreen 移出组合再放回模拟——与媒体栈
 * AnimatedContent 压栈 / 退栈同一机制。资料走 [com.dvplayer.data.CloudCatalogRepository.gateway]
 * 假核心转发（JVM 上 JNI 不可用），每个用例用独立的源 id，避免串状态。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class SourceListRetentionUiTest {

    @get:Rule
    val compose = createComposeRule()

    /** 取数替身：records 计次（返回本页会再刷，是有意行为）。 */
    private class FakeRepo(context: Context) : DvRepository(context) {
        var recordCalls = 0

        override suspend fun records(): List<PlayRecord> {
            recordCalls++
            return emptyList()
        }
    }

    /** 假核心转发：按 op 回信封；profile 计次。 */
    private class CountingGateway {
        var profileCalls = 0
        val fn = { payload: String ->
            when {
                payload.contains("\"op\":\"profile\"") -> {
                    profileCalls++
                    """{"ok":true,"data":{"name":"测试账号","userId":"u1","vip":false}}"""
                }
                else -> """{"ok":true,"data":{}}"""
            }
        }
    }

    private fun cloudSource(id: String) = SourceConfig(
        id = id,
        name = "网盘$id",
        kind = "p115",
        base = "https://$id.example.com",
    )

    private fun render(repo: FakeRepo, prefs: LibraryPrefs, showing: () -> Boolean) {
        compose.setContent {
            DvTheme(darkTheme = true) {
                if (showing()) {
                    SourceListScreen(
                        repo = repo,
                        prefs = prefs,
                        onOpenSource = {},
                        onReconnect = {},
                        onAddSource = {},
                        onEditSource = {},
                        onDeleteSource = {},
                    )
                }
            }
        }
    }

    /** 等文本上屏：取数可能切到 IO 调度器，waitForIdle 不等它，轮询到可见为止。 */
    private fun awaitText(text: String, substring: Boolean = false) {
        val deadline = System.currentTimeMillis() + 30_000
        while (true) {
            compose.waitForIdle()
            if (compose.onAllNodesWithText(text, substring = substring)
                    .fetchSemanticsNodes().isNotEmpty()
            ) {
                return
            }
            if (System.currentTimeMillis() >= deadline) {
                compose.onNodeWithText(text, substring = substring).assertExists()
            }
            Thread.sleep(25)
        }
    }

    @Test
    fun `returning from source home keeps profile without refetching`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        val gateway = CountingGateway()
        repo.catalog.gateway = gateway.fn
        repo.addSource(cloudSource("src-retain-sl"))
        repo.connections["src-retain-sl"] = SourceConnection(
            id = "src-retain-sl", name = "网盘src-retain-sl", kind = "p115", ok = true,
        )
        val prefs = LibraryPrefs(context)
        var showing by mutableStateOf(true)
        render(repo, prefs) { showing }
        compose.waitForIdle()
        // 资料卡上屏、profile 拉了一次（displayName 拼了 userId，用子串匹配）。
        awaitText("测试账号", substring = true)
        assertEquals(1, gateway.profileCalls)

        // 进源首页（本页移出组合）再返回：资料复用缓存，不重发。
        showing = false
        compose.waitForIdle()
        showing = true
        compose.waitForIdle()
        assertEquals(1, gateway.profileCalls)
        awaitText("测试账号", substring = true)

        // 「最后播放」是返回本页时的有意重取（播放完回来要跟上），不守卫。
        assertTrue(repo.recordCalls >= 2)
    }

    @Test
    fun `adding a source refetches profiles`() {
        val context = RuntimeEnvironment.getApplication()
        val repo = FakeRepo(context)
        val gateway = CountingGateway()
        repo.catalog.gateway = gateway.fn
        repo.addSource(cloudSource("src-add-sl"))
        val prefs = LibraryPrefs(context)
        compose.setContent {
            DvTheme(darkTheme = true) {
                SourceListScreen(
                    repo = repo,
                    prefs = prefs,
                    onOpenSource = {},
                    onReconnect = {},
                    onAddSource = {},
                    onEditSource = {},
                    onDeleteSource = {},
                )
            }
        }
        compose.waitForIdle()
        assertEquals(1, gateway.profileCalls)

        // 加第二个网盘源：资料键变了 → 照常重取（两个源各拉一次）。
        repo.addSource(cloudSource("src-add-2-sl"))
        compose.waitForIdle()
        assertEquals(3, gateway.profileCalls)
    }
}