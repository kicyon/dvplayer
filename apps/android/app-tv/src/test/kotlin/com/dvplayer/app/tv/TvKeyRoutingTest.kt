package com.dvplayer.app.tv

import android.view.KeyEvent
import com.dvplayer.ui.tv.TvEpisode
import com.dvplayer.ui.tv.TvPlaybackUi
import com.dvplayer.ui.tv.TvTrackPanelKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放页键路由判定的单测：逐条钉住遥控器键语义——OK 让位 / 重试 / 暂停、
 * ↑↓ / MENU 唤出控制栏（不暂停、不切音轨）、↑ 收起抽屉 / 面板、←→ seek ±10s
 * 与长按阶梯加速、物理媒体键（播放暂停 / 快进快退 / 停止 / 上下集）、
 * 会话缺失时的让位、非 ACTION_DOWN 放行。键语义或判定顺序的任何变化
 * 都先在这里红。
 */
class TvKeyRoutingTest {

    /** 假会话：只记调用，不碰引擎。 */
    private class FakeControls(
        override var errorText: String? = null,
        override var positionMs: Long = 0,
    ) : TvPlaybackControls {
        val calls = mutableListOf<String>()
        override fun togglePause() { calls += "togglePause" }
        override fun retry() { calls += "retry" }
        override fun seekTo(positionMs: Long) {
            calls += "seekTo:$positionMs"
            this.positionMs = positionMs
        }

        override fun stop() { calls += "stop" }
    }

    private val down = KeyEvent.ACTION_DOWN

    // ------------------------------------------------------------ OK 键

    @Test
    fun `OK 在抽屉开着时放行`() {
        val ui = TvPlaybackUi().apply { drawerOpen = true }
        val controls = FakeControls()
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertTrue(controls.calls.isEmpty())
    }

    @Test
    fun `OK 在面板开着时放行`() {
        val ui = TvPlaybackUi().apply { trackPanel = TvTrackPanelKind.AUDIO }
        val controls = FakeControls()
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertTrue(controls.calls.isEmpty())
    }

    @Test
    fun `OK 在焦点于控制条时放行`() {
        val ui = TvPlaybackUi().apply { barFocused = true }
        val controls = FakeControls()
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertTrue(controls.calls.isEmpty())
    }

    @Test
    fun `OK 在会话缺失时放行`() {
        val ui = TvPlaybackUi()
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, null))
    }

    @Test
    fun `OK 在加载失败时触发重新加载`() {
        var retries = 0
        val ui = TvPlaybackUi().apply { retryLoad = { retries++ } }
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, null))
        assertEquals(1, retries)
    }

    @Test
    fun `OK 有错误时重试`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls(errorText = "解码失败")
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertEquals(listOf("retry"), controls.calls)
    }

    @Test
    fun `OK 无错误时切换暂停`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertEquals(listOf("togglePause"), controls.calls)
    }

    @Test
    fun `OK 暂停的同时唤出控制条`() {
        // OK = 暂停 + 显示控制条：显示靠 controlsTick（任何键都加），
        // 屏幕层据此让控制层重现。
        val ui = TvPlaybackUi().apply { controlsVisible = false }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertEquals(1, ui.controlsTick)
    }

    // ------------------------------------------------------------ MENU 键

    @Test
    fun `MENU 唤出控制栏且消费`() {
        // MENU 职责并入控制栏：不再单独开合信息层，行为与 ↑↓ 统一。
        val ui = TvPlaybackUi()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MENU, ui, null))
        assertTrue(ui.focusBarRequested)
        assertTrue(ui.controlsVisible)
        assertFalse(ui.infoOpen)
    }

    @Test
    fun `唤出控制条的键同步翻 controlsVisible`() {
        // 竞态回归：focusBarRequested 的消费（requestFocus）与淡出计时同轮跑，
        // controlsVisible 若等 LaunchedEffect 异步翻旗，淡出后第一下 ↑ 时胶囊
        // 还没组合、requestFocus 落空、焦点进不了条。三个唤出键都必须在
        // routeTvKey 返回前同步置真。
        val up = TvPlaybackUi()
        routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, up, null)
        assertTrue(up.controlsVisible)
        val downUi = TvPlaybackUi()
        routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, downUi, null)
        assertTrue(downUi.controlsVisible)
        val menu = TvPlaybackUi()
        routeTvKey(down, KeyEvent.KEYCODE_MENU, menu, null)
        assertTrue(menu.controlsVisible)
        // 收抽屉 / 收面板回条的两个分支同样要翻回来（抽屉开着时条被让位隐藏）。
        val drawer = TvPlaybackUi().apply { drawerOpen = true }
        routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, drawer, null)
        assertTrue(drawer.controlsVisible)
        val panel = TvPlaybackUi().apply { trackPanel = TvTrackPanelKind.AUDIO }
        routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, panel, null)
        assertTrue(panel.controlsVisible)
    }

    @Test
    fun `MENU 不需要会话`() {
        // 唤控制栏与播放会话无关：会话为 null 也消费。
        val ui = TvPlaybackUi()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MENU, ui, null))
        assertTrue(ui.focusBarRequested)
    }

    // ------------------------------------------------------------ ↓ 键

    @Test
    fun `DOWN 在抽屉或面板开着时放行`() {
        val drawerUi = TvPlaybackUi().apply { drawerOpen = true }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, drawerUi, FakeControls()))
        val panelUi = TvPlaybackUi().apply { trackPanel = TvTrackPanelKind.SUBTITLE }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, panelUi, FakeControls()))
    }

    @Test
    fun `第一下 DOWN 把焦点送进控制条`() {
        val ui = TvPlaybackUi()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, ui, FakeControls()))
        assertTrue(ui.focusBarRequested)
        assertTrue(ui.controlsVisible)
    }

    @Test
    fun `条内再按 DOWN 不再开选集抽屉`() {
        // 两段式（条内 ↓ 开选集）已删：抽屉只走控制条「选集」胶囊。
        val ui = TvPlaybackUi().apply {
            episodesAvailable = true
            barFocused = true
        }
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, ui, FakeControls()))
        assertFalse(ui.drawerOpen)
    }

    @Test
    fun `连按两次 DOWN 也不开选集抽屉`() {
        val ui = TvPlaybackUi().apply { episodesAvailable = true }
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, ui, FakeControls()))
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, ui, FakeControls()))
        assertFalse(ui.drawerOpen)
    }

    // ------------------------------------------------------------ ↑ 键

    @Test
    fun `UP 先收抽屉且焦点回控制条`() {
        // 抽屉从控制条里打开时 barFocused 还挂着 true：必须先判抽屉。
        val ui = TvPlaybackUi().apply {
            drawerOpen = true
            barFocused = true
        }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, ui, controls))
        assertFalse(ui.drawerOpen)
        assertFalse(ui.barFocused)
        assertTrue(ui.focusBarRequested)
        assertTrue("收抽屉这一步不该碰会话", controls.calls.isEmpty())
    }

    @Test
    fun `UP 收面板且焦点回控制条`() {
        val ui = TvPlaybackUi().apply { trackPanel = TvTrackPanelKind.AUDIO }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, ui, controls))
        assertNull(ui.trackPanel)
        assertFalse(ui.barFocused)
        assertTrue(ui.focusBarRequested)
        assertTrue(controls.calls.isEmpty())
    }

    @Test
    fun `UP 在条焦点时退出控制条`() {
        val ui = TvPlaybackUi().apply { barFocused = true }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, ui, controls))
        assertFalse(ui.barFocused)
        assertTrue(controls.calls.isEmpty())
    }

    @Test
    fun `UP 在什么都没开时唤出控制栏且不切音轨`() {
        // 官方 peek 口径：↑ 唤出控件预览 / 控制栏；切音轨收回「音轨」胶囊。
        val ui = TvPlaybackUi()
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, ui, controls))
        assertTrue(ui.focusBarRequested)
        assertTrue("↑ 不再碰会话（不切音轨 / 不暂停）", controls.calls.isEmpty())
    }

    @Test
    fun `UP 在会话缺失时仍消费键`() {
        val ui = TvPlaybackUi()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, ui, null))
        assertTrue(ui.focusBarRequested)
    }

    // ------------------------------------------------------------ ←→ 键

    @Test
    fun `右键快进 10 秒`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls(positionMs = 65_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, ui, controls))
        assertEquals(listOf("seekTo:75000"), controls.calls)
        assertEquals("快进 10s", ui.seekHint)
    }

    @Test
    fun `左键快退 10 秒`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls(positionMs = 65_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, ui, controls))
        assertEquals(listOf("seekTo:55000"), controls.calls)
        assertEquals("快退 10s", ui.seekHint)
    }

    @Test
    fun `快退不低于零`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls(positionMs = 5_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, ui, controls))
        assertEquals(listOf("seekTo:0"), controls.calls)
    }

    @Test
    fun `长按阶梯加速 10s-30s-60s`() {
        // 单击 10s；≥0.6s 中按 30s；≥1.5s 长按 60s。HUD 提示跟步长走。
        val short = TvPlaybackUi()
        val shortControls = FakeControls(positionMs = 100_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, short, shortControls, holdMs = 599))
        assertEquals(listOf("seekTo:110000"), shortControls.calls)
        assertEquals("快进 10s", short.seekHint)

        val mid = TvPlaybackUi()
        val midControls = FakeControls(positionMs = 100_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, mid, midControls, holdMs = 600))
        assertEquals(listOf("seekTo:130000"), midControls.calls)
        assertEquals("快进 30s", mid.seekHint)

        val long = TvPlaybackUi()
        val longControls = FakeControls(positionMs = 100_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, long, longControls, holdMs = 1_500))
        assertEquals(listOf("seekTo:160000"), longControls.calls)
        assertEquals("快进 60s", long.seekHint)

        // 左键同阶梯（快退方向）。
        val back = TvPlaybackUi()
        val backControls = FakeControls(positionMs = 100_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, back, backControls, holdMs = 1_500))
        assertEquals(listOf("seekTo:40000"), backControls.calls)
        assertEquals("快退 60s", back.seekHint)
    }

    @Test
    fun `节流窗内的长按重复消费不 seek`() {
        // seekAllowed=false：键吃掉（不进默认链），但不 seek、不出提示。
        val ui = TvPlaybackUi()
        val controls = FakeControls(positionMs = 100_000)
        assertTrue(
            routeTvKey(
                down, KeyEvent.KEYCODE_DPAD_RIGHT, ui, controls,
                holdMs = 800, seekAllowed = false,
            ),
        )
        assertTrue(controls.calls.isEmpty())
        assertNull(ui.seekHint)
    }

    @Test
    fun `阶梯步长纯函数三档`() {
        assertEquals(10_000L, seekStepMs(0))
        assertEquals(10_000L, seekStepMs(599))
        assertEquals(30_000L, seekStepMs(600))
        assertEquals(30_000L, seekStepMs(1_499))
        assertEquals(60_000L, seekStepMs(1_500))
        assertEquals(60_000L, seekStepMs(10_000))
    }

    @Test
    fun `左右键在抽屉面板条焦点或会话缺失时放行`() {
        val drawerUi = TvPlaybackUi().apply { drawerOpen = true }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, drawerUi, FakeControls()))
        val panelUi = TvPlaybackUi().apply { trackPanel = TvTrackPanelKind.AUDIO }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, panelUi, FakeControls()))
        val barUi = TvPlaybackUi().apply { barFocused = true }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, barUi, FakeControls()))
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, TvPlaybackUi(), null))
    }

    // ------------------------------------------------------------ 物理媒体键

    @Test
    fun `播放暂停键切换暂停且消费`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ui, controls))
        assertEquals(listOf("togglePause"), controls.calls)
    }

    @Test
    fun `播放暂停键有错时重试`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls(errorText = "流断了")
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ui, controls))
        assertEquals(listOf("retry"), controls.calls)
    }

    @Test
    fun `播放暂停键在会话缺失时仍消费`() {
        val ui = TvPlaybackUi()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ui, null))
    }

    @Test
    fun `播放暂停键在抽屉开着时也生效`() {
        // 媒体键始终有效：不让位 UI 状态。
        val ui = TvPlaybackUi().apply { drawerOpen = true }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, ui, controls))
        assertEquals(listOf("togglePause"), controls.calls)
    }

    @Test
    fun `快进快退媒体键 seek 10 秒`() {
        val ffUi = TvPlaybackUi()
        val ff = FakeControls(positionMs = 65_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, ffUi, ff))
        assertEquals(listOf("seekTo:75000"), ff.calls)
        assertEquals("快进 10s", ffUi.seekHint)

        val rwUi = TvPlaybackUi()
        val rw = FakeControls(positionMs = 65_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_REWIND, rwUi, rw))
        assertEquals(listOf("seekTo:55000"), rw.calls)
        assertEquals("快退 10s", rwUi.seekHint)
    }

    @Test
    fun `快进快退媒体键在会话缺失时消费不 seek`() {
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, TvPlaybackUi(), null))
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_REWIND, TvPlaybackUi(), null))
    }

    @Test
    fun `停止键消费并停会话`() {
        // 停止 = 退出播放：会话释放内核；页面退出由 Activity 收尾。
        val ui = TvPlaybackUi().apply { drawerOpen = true }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_STOP, ui, controls))
        assertEquals(listOf("stop"), controls.calls)
    }

    @Test
    fun `停止键在会话缺失时仍消费`() {
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_STOP, TvPlaybackUi(), null))
    }

    @Test
    fun `下一集上一集键走入口回调`() {
        val deltas = mutableListOf<Int>()
        val ui = TvPlaybackUi().apply { playNeighborEpisode = { deltas += it } }
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_NEXT, ui, FakeControls()))
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_PREVIOUS, ui, FakeControls()))
        assertEquals(listOf(1, -1), deltas)
    }

    @Test
    fun `无选集时上下集键忽略不报错`() {
        // 入口为 null（没有选集 / 直播 / 未注册）：消费掉、不出错。
        val ui = TvPlaybackUi()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_NEXT, ui, FakeControls()))
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_PREVIOUS, ui, null))
    }

    // ------------------------------------------------------------ 通用语义

    @Test
    fun `非 ACTION_DOWN 一律放行且不动状态`() {
        val ui = TvPlaybackUi()
        val controls = FakeControls()
        assertFalse(routeTvKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER, ui, controls))
        assertFalse(routeTvKey(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MENU, ui, controls))
        assertEquals(0, ui.controlsTick)
        assertFalse(ui.infoOpen)
    }

    @Test
    fun `未处理的键放行但仍算控制条活动`() {
        // BACK 等不在这里消费（放行进默认链），但控制层要重新出现：
        // controlsTick 照加。
        val ui = TvPlaybackUi()
        val controls = FakeControls()
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_BACK, ui, controls))
        assertEquals(1, ui.controlsTick)
        assertTrue(controls.calls.isEmpty())
    }

    @Test
    fun `每次 ACTION_DOWN 都算控制条活动`() {
        val ui = TvPlaybackUi()
        routeTvKey(down, KeyEvent.KEYCODE_BACK, ui, null)
        routeTvKey(down, KeyEvent.KEYCODE_MENU, ui, null)
        assertEquals(2, ui.controlsTick)
    }

    // ------------------------------------------------------------ 直播直链（seek 禁用）

    @Test
    fun `直播下左右键吃掉不 seek`() {
        // 直播无时长语义：←→ 消费掉但不动会话、不出提示。
        val ui = TvPlaybackUi().apply { live = true }
        val controls = FakeControls(positionMs = 65_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, ui, controls))
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, ui, controls))
        assertTrue(controls.calls.isEmpty())
        assertNull(ui.seekHint)
    }

    @Test
    fun `直播下左右键在条焦点或会话缺失时仍放行`() {
        val liveUi = TvPlaybackUi().apply {
            live = true
            barFocused = true
        }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_RIGHT, liveUi, FakeControls()))
        val nullControls = TvPlaybackUi().apply { live = true }
        assertFalse(routeTvKey(down, KeyEvent.KEYCODE_DPAD_LEFT, nullControls, null))
    }

    @Test
    fun `直播下快进快退媒体键吃掉不 seek`() {
        val ui = TvPlaybackUi().apply { live = true }
        val controls = FakeControls(positionMs = 65_000)
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, ui, controls))
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MEDIA_REWIND, ui, controls))
        assertTrue(controls.calls.isEmpty())
        assertNull(ui.seekHint)
    }

    @Test
    fun `直播下 OK 暂停与重试照旧`() {
        val pauseUi = TvPlaybackUi().apply { live = true }
        val pauseControls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, pauseUi, pauseControls))
        assertEquals(listOf("togglePause"), pauseControls.calls)

        val retryUi = TvPlaybackUi().apply { live = true }
        val retryControls = FakeControls(errorText = "流断了")
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_CENTER, retryUi, retryControls))
        assertEquals(listOf("retry"), retryControls.calls)
    }

    @Test
    fun `直播下 UP 唤出控制栏 MENU 同`() {
        // 直播也一样：↑ 不切音轨，只唤控制栏；MENU 同。
        val ui = TvPlaybackUi().apply { live = true }
        val controls = FakeControls()
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_UP, ui, controls))
        assertTrue(ui.focusBarRequested)
        assertTrue(controls.calls.isEmpty())
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_MENU, ui, controls))
        assertTrue(ui.focusBarRequested)
    }

    @Test
    fun `直播下 DOWN 送焦点进控制条但不开选集抽屉`() {
        // 直播无选集（episodesAvailable 恒 false）：两段式已删，怎么按都不开。
        val ui = TvPlaybackUi().apply { live = true }
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, ui, FakeControls()))
        assertTrue(ui.focusBarRequested)
        assertFalse(ui.drawerOpen)
        ui.barFocused = true
        assertTrue(routeTvKey(down, KeyEvent.KEYCODE_DPAD_DOWN, ui, FakeControls()))
        assertFalse(ui.drawerOpen)
    }

    // ------------------------------------------------------------ 邻集纯函数

    private fun episode(id: String) =
        TvEpisode(id = id, title = id, image = null, current = false)

    @Test
    fun `邻集函数按列表顺序取下一集上一集`() {
        val list = listOf(episode("e1"), episode("e2"), episode("e3"))
        assertEquals("e3", neighborEpisodeId(list, "e2", 1))
        assertEquals("e1", neighborEpisodeId(list, "e2", -1))
    }

    @Test
    fun `邻集函数边界与缺参照给空`() {
        val list = listOf(episode("e1"), episode("e2"))
        // 首 / 尾边界、当前集不在列表、空列表、delta 0：都 null（忽略不报错）。
        assertNull(neighborEpisodeId(list, "e1", -1))
        assertNull(neighborEpisodeId(list, "e2", 1))
        assertNull(neighborEpisodeId(list, "nope", 1))
        assertNull(neighborEpisodeId(emptyList(), "e1", 1))
        assertNull(neighborEpisodeId(list, "e1", 0))
    }
}