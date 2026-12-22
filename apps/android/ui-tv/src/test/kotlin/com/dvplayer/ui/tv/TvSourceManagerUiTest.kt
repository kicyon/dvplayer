package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 源管理弹层组的链路覆盖：[TvSourceManager] 状态机经 [TvSourceManagerDialogs]
 * 上屏——类型弹层选类型进表单、表单编辑回填与提交契约（测连成功收弹层 /
 * 失败留弹层且再提交 upsert 同一 id / 校验文案就地报错）、动作菜单的状态行
 * 与编辑 / 重连 / 删除入口、删除确认的删与不删、BACK 收菜单。
 *
 * 落盘走真 [com.dvplayer.data.DvRepository] 的 SharedPreferences 实现
 * （Robolectric 同款，:data 的 DvRepositoryMoveSourceTest 口径）；测连走
 * [FakeDvRepo] 的 reconnect 替身（真实现绑核心 hub，JVM 不可用）。
 * TvSourceManager 纯状态机本身已在 TvSourceManagerTest 覆盖，这里只钉 UI 链。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvSourceManagerUiTest : TvScreenTestBase() {

    private lateinit var repo: FakeDvRepo
    private lateinit var manager: TvSourceManager

    @Before
    fun setUp() {
        clearTvTestState(context)
        repo = FakeDvRepo(context)
        manager = TvSourceManager()
    }

    private fun renderDialogs() {
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    val scope = rememberCoroutineScope()
                    TvSourceManagerDialogs(manager, scope)
                }
            }
        }
    }

    private fun awaitText(text: String) {
        awaitUi {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    // ------------------------------------------------------------ 类型弹层 → 表单

    @Test
    fun `kind picker opens the form for the picked kind`() {
        manager.openAdd()
        renderDialogs()
        compose.onNodeWithText("添加源").assertExists()
        compose.onNodeWithText("选择源类型").assertExists()
        compose.onNodeWithText("Emby").performClick()
        settle()
        assertFalse(manager.kindPicker)
        assertEquals("emby", manager.form?.presetKind)
        // 表单标题跟着选中的类型走（同既有 fnos 用例口径）。
        compose.onNodeWithText("添加 Emby").assertExists()
    }

    @Test
    fun `kind picker routes custom to the dedicated import dialog`() {
        manager.openAdd()
        renderDialogs()
        compose.onNodeWithText("自定义源").performClick()
        settle()
        assertFalse(manager.kindPicker)
        assertNull("自定义源不能进普通服务器表单", manager.form)
        assertEquals(null, manager.custom?.initial)
        compose.onNodeWithText("添加 自定义源").assertExists()
        compose.onNodeWithText("解析预览").assertDoesNotExist()
        compose.onNodeWithText("识别来源").assertDoesNotExist()
        compose.onNodeWithText("探测所选").assertDoesNotExist()
        compose.onNodeWithText("导入密钥").assertDoesNotExist()
        compose.onNodeWithText("记住导入密钥").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 表单：回填 / 提交

    @Test
    fun `edit form prefills the config and closes on successful connect`() {
        val cfg = SourceConfig(
            id = "s1",
            name = "客厅",
            kind = "emby",
            base = "http://192.168.1.10:8096",
        )
        manager.form = TvSourceFormTarget(cfg, null)
        renderDialogs()
        // 编辑标题 + 三个字段都按旧配置回填。
        compose.onNodeWithText("编辑 Emby").assertExists()
        compose.onNodeWithText("客厅").assertExists()
        compose.onNodeWithText("192.168.1.10").assertExists()
        compose.onNodeWithText("8096").assertExists()
        // 编辑态提交钮是「保存」；测连成功收弹层。
        compose.onNodeWithText("保存").assertExists()
        repo.reconnectResult = SourceConnection(id = "s1", name = "客厅", kind = "emby", ok = true)
        compose.onNodeWithText("保存").performClick()
        settle()
        assertNull(manager.form)
        compose.onNodeWithText("保存").assertDoesNotExist()
    }

    @Test
    fun `failed connect keeps the form and resubmit upserts the same id`() {
        manager.form = TvSourceFormTarget(null, "emby")
        renderDialogs()
        // 键盘填地址（同既有键盘用例的按键口径）；emby 名称可留空用服务器名。
        compose.onNodeWithText("192.168.1.10").performClick()
        compose.onNodeWithText("a").performClick()
        compose.onNodeWithText("b").performClick()
        compose.onNodeWithText("完成").performClick()
        // 第一次提交：落盘 + 测连。fake 没有连接结果 → 失败留弹层给如实文案。
        compose.onNodeWithText("添加并连接").performClick()
        awaitText("已保存，但连接失败：连接失败")
        assertEquals(1, repo.configs.size)
        val firstId = repo.configs.single().id
        // 再提交一次：savedId 复用，upsert 变更新，不重复加源。
        compose.onNodeWithText("添加并连接").performClick()
        awaitUi { repo.reconnectCalls.size == 2 }
        assertEquals("两次提交各测连一次", 2, repo.reconnectCalls.size)
        assertEquals("upsert 不应加出第二条", 1, repo.configs.size)
        assertEquals(firstId, repo.configs.single().id)
    }

    @Test
    fun `local source submit blocks on empty dir`() {
        manager.form = TvSourceFormTarget(null, "local")
        renderDialogs()
        // 本地源名称默认填类型中文名，目录为空：提交被校验拦下，文案就地给出。
        compose.onNodeWithText("添加并连接").performClick()
        compose.onNodeWithText("目录不能为空").assertExists()
        assertTrue("校验拦截不应落盘", repo.configs.isEmpty())
    }

    // ------------------------------------------------------------ 密码保存契约

    /** 带密码的 emby 源：编辑表单脱敏回显与保存语义的用例底座。 */
    private fun seedPasswordSource(): SourceConfig {
        val cfg = SourceConfig(
            id = "s1",
            name = "客厅",
            kind = "emby",
            base = "http://192.168.1.10:8096",
            password = "oldpass",
        )
        repo.addSource(cfg)
        return repo.configs.single()
    }

    @Test
    fun `edit form echoes the stored password masked and saving untouched keeps it`() {
        val cfg = seedPasswordSource()
        manager.form = TvSourceFormTarget(cfg, null)
        renderDialogs()
        // 已存密码脱敏回显（非空白）：7 个圆点，不是空白也不是旧占位。
        compose.onNodeWithText("•".repeat(7)).assertExists()
        repo.reconnectResult = SourceConnection(id = "s1", name = "客厅", kind = "emby", ok = true)
        compose.onNodeWithText("保存").performClick()
        settle()
        assertNull(manager.form)
        // 回显后未编辑即保存 = 沿用原凭据（留空草稿的保存语义不变）。
        assertEquals("oldpass", repo.configs.single().password)
    }

    @Test
    fun `edit form overwrites the stored password when a new one is typed`() {
        val cfg = seedPasswordSource()
        manager.form = TvSourceFormTarget(cfg, null)
        renderDialogs()
        // 编辑表单字段列在卡片限高内滚动（同真机口径），密码行在折叠线下：
        // 先滚进可视区再点，否则命中的是被裁剪的零边界节点。
        compose.onNodeWithText("•".repeat(7)).performScrollTo()
        // 进密码键盘敲新值（草稿从空开始，旧密码不回填）。
        compose.onNodeWithText("•".repeat(7)).performClick()
        compose.onNodeWithText("n").performClick()
        compose.onNodeWithText("e").performClick()
        compose.onNodeWithText("w").performClick()
        compose.onNodeWithText("完成").performClick()
        // 新密码脱敏回显（旧的 7 点撤下）。
        compose.onNodeWithText("•".repeat(3)).assertExists()
        compose.onNodeWithText("•".repeat(7)).assertDoesNotExist()
        repo.reconnectResult = SourceConnection(id = "s1", name = "客厅", kind = "emby", ok = true)
        compose.onNodeWithText("保存").performClick()
        settle()
        // 编辑后保存 = 新值覆盖。
        assertEquals("new", repo.configs.single().password)
    }

    // ------------------------------------------------------------ 动作菜单

    @Test
    fun `action sheet shows idle status and reconnects`() {
        repo.seedSource("s1", "客厅")
        manager.openActions(repo.configs.single())
        renderDialogs()
        compose.onNodeWithText("客厅").assertExists()
        // 无连接结果、不在重连中 → 未连接；非失败态的动作文案是「重新连接」。
        compose.onNodeWithText("未连接").assertExists()
        compose.onNodeWithText("重新连接").assertExists()
        compose.onNodeWithText("重新连接").performClick()
        settle()
        assertNull(manager.actionsFor)
        assertEquals(listOf("s1"), repo.reconnectCalls.toList())
    }

    @Test
    fun `action sheet shows failure reason and retry label`() {
        repo.seedSource("s1", "客厅")
        repo.connections["s1"] = SourceConnection(
            id = "s1",
            name = "客厅",
            kind = "plex",
            ok = false,
            error = "connection refused",
        )
        manager.openActions(repo.configs.single())
        renderDialogs()
        compose.onNodeWithText("失败").assertExists()
        // 错误经 friendlyError 翻成人话。
        compose.onNodeWithText("服务器拒绝了连接").assertExists()
        compose.onNodeWithText("重试连接").assertExists()
    }

    @Test
    fun `action sheet edit opens the prefilled form`() {
        repo.seedSource("s1", "客厅")
        manager.openActions(repo.configs.single())
        renderDialogs()
        compose.onNodeWithText("编辑").performClick()
        settle()
        assertNull(manager.actionsFor)
        assertEquals("s1", manager.form?.initial?.id)
        compose.onNodeWithText("客厅").assertExists()
    }

    @Test
    fun `action sheet delete opens the confirm`() {
        repo.seedSource("s1", "客厅")
        manager.openActions(repo.configs.single())
        renderDialogs()
        compose.onNodeWithText("删除").performClick()
        settle()
        assertNull(manager.actionsFor)
        assertEquals("s1", manager.deleteTarget?.id)
        compose.onNodeWithText("删除源「客厅」？").assertExists()
    }

    @Test
    fun `back closes the action sheet`() {
        repo.seedSource("s1", "客厅")
        manager.openActions(repo.configs.single())
        renderDialogs()
        compose.activity.onBackPressedDispatcher.onBackPressed()
        settle()
        assertNull(manager.actionsFor)
    }

    // ------------------------------------------------------------ 删除确认

    @Test
    fun `delete confirm removes the source and dismisses`() {
        repo.seedSource("s1", "客厅")
        manager.openDelete(repo.configs.single())
        renderDialogs()
        compose.onNodeWithText("删除源「客厅」？").assertExists()
        compose.onNodeWithText("删除后需要重新添加这个源。").assertExists()
        compose.onNodeWithText("删除").performClick()
        settle()
        assertNull(manager.deleteTarget)
        assertTrue("确认后源应被移除", repo.configs.isEmpty())
    }

    @Test
    fun `delete confirm cancel keeps the source`() {
        repo.seedSource("s1", "客厅")
        manager.openDelete(repo.configs.single())
        renderDialogs()
        compose.onNodeWithText("取消").performClick()
        settle()
        assertNull(manager.deleteTarget)
        assertEquals(1, repo.configs.size)
        compose.onNodeWithText("删除源「客厅」？").assertDoesNotExist()
    }
}
