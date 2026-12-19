package com.dvplayer.ui.tv

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.dvplayer.design.DvTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 播放屏（[TvPlaybackScreen]，仅 Compose 层）的交互覆盖：控制条胶囊的
 * 回调契约（seek / 暂停 / 选集 / 音轨 / 字幕 / 信息开合）、轨道与字幕面板、
 * 选集抽屉（季胶囊 / 剧集卡 / 已看完角标）、信息层（随控制层淡出）、
 * 黑屏解释层、起播加载层、错误层、控制层 4.5s 淡出与按键重现、seek 提示自清。
 *
 * 视频槽传空内容（SurfaceView 在 app-tv 的设备回归域），TvPlaybackUi /
 * 状态全部显式注入；[FakeDvRepo] 只供 SourceBadge 读 configs。键位路由
 * （Activity 分发、焦点进出控制条）不在本层，转真盒清单。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w1280dp-h720dp")
class TvPlaybackScreenUiTest : TvScreenTestBase() {

    private val seekCalls = mutableListOf<Long>()
    private var pauseCalls = 0
    private var cycleAudioCalls = 0
    private var toggleSubtitleCalls = 0
    private val seasonCalls = mutableListOf<Int>()
    private val playedEpisodeCalls = mutableListOf<String>()
    private val trackCalls = mutableListOf<Pair<TvTrackPanelKind, String?>>()

    @Before
    fun setUp() {
        clearTvTestState(context)
        seekCalls.clear()
        pauseCalls = 0
        cycleAudioCalls = 0
        toggleSubtitleCalls = 0
        seasonCalls.clear()
        playedEpisodeCalls.clear()
        trackCalls.clear()
    }

    private fun render(
        ui: TvPlaybackUi = TvPlaybackUi(),
        title: String = "某片",
        sourceId: String = "",
        state: TvPlaybackState = TvPlaybackState(
            positionMs = 90_000,
            durationMs = 2_700_000,
        ),
        error: String? = null,
        seasons: List<TvSeason> = emptyList(),
        activeSeason: Int = 0,
        episodes: List<TvEpisode> = emptyList(),
        spec: TvSpec? = null,
    ) {
        val repo = FakeDvRepo(context)
        if (sourceId.isNotBlank()) repo.seedSource(sourceId, "源一")
        compose.setContent {
            CompositionLocalProvider(LocalDvRepo provides repo) {
                DvTheme(darkTheme = true) {
                    TvPlaybackScreen(
                        ui = ui,
                        title = title,
                        sourceId = sourceId,
                        state = state,
                        error = error,
                        onRetry = {},
                        onSeek = { seekCalls += it },
                        onTogglePause = { pauseCalls++ },
                        onCycleAudio = { cycleAudioCalls++ },
                        onToggleSubtitle = { toggleSubtitleCalls++ },
                        seasons = seasons,
                        activeSeason = activeSeason,
                        episodes = episodes,
                        onSeasonSelect = { seasonCalls += it },
                        onPlayEpisode = { playedEpisodeCalls += it },
                        spec = spec,
                        onSelectTrack = { kind, id -> trackCalls += kind to id },
                    ) { /* 视频槽：设备域，测试传空。 */ }
                }
            }
        }
    }

    private fun assertTextCount(text: String, expected: Int) {
        assertEquals(
            "文本「$text」应出现 $expected 处",
            expected,
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().size,
        )
    }

    // ------------------------------------------------------------ 控制条

    @Test
    fun `control bar shows title badge clock chips and key hint`() {
        render(sourceId = "s1")
        compose.onNodeWithText("某片").assertExists()
        compose.onNodeWithText("源一").assertExists()
        compose.onNodeWithText("01:30").assertExists()
        compose.onNodeWithText("45:00").assertExists()
        compose.onNodeWithText("后退 10s").assertExists()
        // paused 缺省 true → 传输钮是「播放」。
        compose.onNodeWithText("播放").assertExists()
        compose.onNodeWithText("前进 10s").assertExists()
        compose.onNodeWithText("音轨 —").assertExists()
        compose.onNodeWithText("字幕 关").assertExists()
        compose.onNodeWithText("信息").assertExists()
        // 无选集（episodesAvailable 缺省 false）：选集胶囊不出，别摆死胶囊。
        compose.onNodeWithText("选集").assertDoesNotExist()
        compose.onNodeWithText("OK 播放/暂停 · ←/→ 快进/快退（长按加速）· ↑↓/MENU 控制条")
            .assertExists()
        // 时长已知：不起播加载层。
        compose.onNodeWithText("正在起播…").assertDoesNotExist()
    }

    @Test
    fun `pause chip label follows state and click toggles`() {
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000, paused = false))
        compose.onNodeWithText("暂停").assertExists()
        compose.onNodeWithText("暂停").performClick()
        assertEquals(1, pauseCalls)
    }

    @Test
    fun `seek chips invoke onSeek with ten second steps`() {
        render()
        compose.onNodeWithText("后退 10s").performClick()
        compose.onNodeWithText("前进 10s").performClick()
        assertEquals(listOf(-10_000L, 10_000L), seekCalls)
    }

    @Test
    fun `audio chip opens the track panel when tracks exist`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                audios = listOf(
                    TvTrack("a1", "国语音轨", selected = true),
                    TvTrack("a2", "英语音轨", selected = false),
                ),
            ),
        )
        compose.onNodeWithText("音轨 国语音轨").assertExists()
        compose.onNodeWithText("音轨 国语音轨").performClick()
        settle()
        assertEquals(TvTrackPanelKind.AUDIO, ui.trackPanel)
        // 面板顶掉控制条（让位，别叠在一起）。
        advanceFrames()
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        // 面板内容：标题 + 两条轨道。
        compose.onNodeWithText("音轨").assertExists()
        compose.onNodeWithText("英语音轨").assertExists()
        // 选轨：回调带面板种类与轨道 id。
        compose.onNodeWithText("英语音轨").performClick()
        assertEquals(listOf(TvTrackPanelKind.AUDIO to "a2"), trackCalls)
    }

    @Test
    fun `audio chip cycles when there are no tracks`() {
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000))
        compose.onNodeWithText("音轨 —").performClick()
        assertEquals(1, cycleAudioCalls)
    }

    @Test
    fun `subtitle chip opens the panel with an off row`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                subtitles = listOf(
                    TvTrack("s1", "中文", selected = true),
                    TvTrack("s2", "英文", selected = false),
                ),
            ),
        )
        // 有选中字幕 → 胶囊是「字幕 开」。
        compose.onNodeWithText("字幕 开").assertExists()
        compose.onNodeWithText("字幕 开").performClick()
        settle()
        assertEquals(TvTrackPanelKind.SUBTITLE, ui.trackPanel)
        advanceFrames()
        compose.onNodeWithText("字幕").assertExists()
        // 面板多一行「关」；点它交 null。
        compose.onNodeWithText("关").performClick()
        assertEquals(listOf(TvTrackPanelKind.SUBTITLE to null), trackCalls)
    }

    @Test
    fun `subtitle chip toggles directly when there are no tracks`() {
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000))
        compose.onNodeWithText("字幕 关").performClick()
        assertEquals(1, toggleSubtitleCalls)
    }

    @Test
    fun `episode chip opens the drawer when episodes are available`() {
        // 选集胶囊：有选集才出，OK 激活开抽屉（两段式 ↓ 已删）。
        val ui = TvPlaybackUi().apply { episodesAvailable = true }
        render(
            ui = ui,
            episodes = listOf(
                TvEpisode(id = "e1", title = "第 1 集", image = null, current = true),
            ),
        )
        compose.onNodeWithText("选集").assertExists()
        compose.onNodeWithText("选集").performClick()
        settle()
        assertTrue(ui.drawerOpen)
    }

    @Test
    fun `episode chip stays away on live even with episodes`() {
        // 直播没有选集：即使 episodesAvailable 为真也不出胶囊。
        val ui = TvPlaybackUi().apply {
            live = true
            episodesAvailable = true
        }
        render(ui = ui, state = TvPlaybackState(positionMs = 0, durationMs = 0))
        compose.onNodeWithText("选集").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 规格 chips

    @Test
    fun `spec pills render the fields that are known`() {
        render(
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                videoCodec = "hev1",
            ),
            spec = TvSpec(
                kernel = "mpv",
                resolution = "3840×2160 · 23.976fps",
                dynamicRange = "Dolby Vision",
                note = "DV P5 只播 BL",
            ),
        )
        compose.onNodeWithText("mpv").assertExists()
        compose.onNodeWithText("hev1").assertExists()
        compose.onNodeWithText("3840×2160 · 23.976fps").assertExists()
        compose.onNodeWithText("Dolby Vision").assertExists()
        compose.onNodeWithText("DV P5 只播 BL").assertExists()
    }

    // ------------------------------------------------------------ 信息层

    @Test
    fun `info chip opens the info layer with the session fields`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                videoCodec = "hev1",
                audios = listOf(TvTrack("a1", "国语音轨", selected = true)),
                subtitles = listOf(
                    TvTrack("s1", "中文", selected = true),
                    TvTrack("s2", "英文", selected = false),
                ),
            ),
            spec = TvSpec(
                kernel = "mpv",
                resolution = "1920×1080",
                dynamicRange = null,
                note = "降级原因",
            ),
        )
        compose.onNodeWithText("信息").performClick()
        settle()
        assertTrue(ui.infoOpen)
        advanceFrames()
        compose.onNodeWithText("内核").assertExists()
        // mpv / 降级原因各两处：控制条的 SpecPill 与信息层同源同值。
        assertTextCount("mpv", 2)
        // 视频行：编码 · 分辨率 · 动态范围拼接（动态范围缺省不占位）。
        compose.onNodeWithText("hev1 · 1920×1080").assertExists()
        compose.onNodeWithText("国语音轨").assertExists()
        compose.onNodeWithText("开 / 2 条").assertExists()
        // note 是非降级说明，信息层归在「说明」行；「降级」行不占位。
        compose.onNodeWithText("说明").assertExists()
        compose.onNodeWithText("降级").assertDoesNotExist()
        assertTextCount("降级原因", 2)
        // 胶囊开合：再按一次收起信息面板（信息层并入控制层后的关闭路径）。
        compose.onNodeWithText("信息").performClick()
        settle()
        assertFalse(ui.infoOpen)
    }

    @Test
    fun `info layer puts degradation under the degradation row`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 60_000),
            spec = TvSpec(
                kernel = "mpv",
                resolution = "3840×2160",
                dynamicRange = "DV P5 → SDR",
                degradation = "DV P5 → SDR（需代理）",
                note = "DV 原盘 → mpv 整形",
            ),
        )
        ui.infoOpen = true
        settle()
        advanceFrames()
        compose.onNodeWithText("降级").assertExists()
        compose.onNodeWithText("说明").assertExists()
        assertTextCount("DV P5 → SDR（需代理）", 2)
        assertTextCount("DV 原盘 → mpv 整形", 2)
    }

    @Test
    fun `info layer shows dashes when nothing is known`() {
        val ui = TvPlaybackUi()
        render(ui = ui, state = TvPlaybackState(positionMs = 0, durationMs = 60_000))
        ui.infoOpen = true
        settle()
        advanceFrames()
        // 无 spec：内核 / 降级 / 说明行不占位；视频与音轨两行都给「—」。
        compose.onNodeWithText("内核").assertDoesNotExist()
        compose.onNodeWithText("降级").assertDoesNotExist()
        compose.onNodeWithText("说明").assertDoesNotExist()
        assertTextCount("—", 2)
        compose.onNodeWithText("关 / 0 条").assertExists()
    }

    @Test
    fun `info panel closes together with the control bar on fade`() {
        // 信息面板并入控制层：控制条淡出时一起收，不再单独悬在屏上。
        val ui = TvPlaybackUi()
        render(ui = ui)
        compose.onNodeWithText("信息").performClick()
        settle()
        assertTrue(ui.infoOpen)
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        assertFalse(ui.infoOpen)
        compose.onNodeWithText("关 / 0 条").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 选集抽屉

    @Test
    fun `episode drawer replaces the bar and plays an episode`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            episodes = listOf(
                TvEpisode(id = "e1", title = "第 1 集", image = null, current = false),
                TvEpisode(id = "e2", title = "第 2 集", image = null, current = true),
            ),
        )
        ui.drawerOpen = true
        settle()
        advanceFrames()
        // 抽屉开着时控制条让位。
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("第 1 集").assertExists()
        compose.onNodeWithText("第 2 集").assertExists()
        // 当前集角标与单季提示行。
        compose.onNodeWithText("正在播").assertExists()
        compose.onNodeWithText("OK 换集 · ←→ 移焦 · ↑ 收起抽屉").assertExists()
        // 点集卡换集（卡整体可点）。
        compose.onNodeWithText("第 1 集").performClick()
        assertEquals(listOf("e1"), playedEpisodeCalls)
    }

    @Test
    fun `multi season drawer shows season chips and selects`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            seasons = listOf(TvSeason(id = "1", title = "第一季"), TvSeason(id = "2", title = "第二季")),
            activeSeason = 0,
            episodes = listOf(TvEpisode(id = "e1", title = "第 1 集", image = null, current = true)),
        )
        ui.drawerOpen = true
        settle()
        advanceFrames()
        compose.onNodeWithText("第一季").assertExists()
        compose.onNodeWithText("第二季").assertExists()
        compose.onNodeWithText("OK 选季 · ↓ 剧集 · ↑ 收起抽屉").assertExists()
        compose.onNodeWithText("第二季").performClick()
        assertEquals(listOf(1), seasonCalls)
    }

    @Test
    fun `drawer without episodes hints instead of an empty list`() {
        val ui = TvPlaybackUi()
        render(ui = ui)
        ui.drawerOpen = true
        settle()
        advanceFrames()
        compose.onNodeWithText("这条没有选集").assertExists()
    }

    @Test
    fun `finished episode shows the finished badge and not the progress bar`() {
        val ui = TvPlaybackUi()
        render(
            ui = ui,
            episodes = listOf(
                TvEpisode(id = "e1", title = "第 1 集", image = null, current = false, progress = 1f),
                TvEpisode(id = "e2", title = "第 2 集", image = null, current = true, progress = 0.4f),
            ),
        )
        ui.drawerOpen = true
        settle()
        advanceFrames()
        // ≥ 98% 算看完：标「已看完」；中间进度不画角标（进度条无文本语义）。
        compose.onNodeWithText("已看完").assertExists()
        assertEquals(1, compose.onAllNodes(hasText("已看完")).fetchSemanticsNodes().size)
        // 两集卡都在：看完的那集没有「正在播」。
        compose.onNodeWithText("第 1 集").assertExists()
        compose.onNodeWithText("第 2 集").assertExists()
    }

    // ------------------------------------------------------------ 黑屏 / 加载 / 错误

    @Test
    fun `no video watchdog explains on screen`() {
        render(
            state = TvPlaybackState(
                positionMs = 0,
                durationMs = 60_000,
                noVideo = true,
                videoCodec = "dvh1",
            ),
            spec = TvSpec(
                kernel = "mpv",
                resolution = "3840×2160",
                dynamicRange = "Dolby Vision",
                note = null,
            ),
        )
        // Dolby Vision 口径的文案（纯函数口径已在 TvPlaybackTextTest，这里钉上屏）。
        compose.onNodeWithText(
            "Dolby Vision 片源（dvh1 · 3840×2160）：这台设备没有出画面。" +
                "可换非 Dolby Vision 片源，或换支持 Dolby Vision 的设备。",
        ).assertExists()
    }

    @Test
    fun `no video hint is hidden while the drawer is open`() {
        val ui = TvPlaybackUi()
        render(state = TvPlaybackState(positionMs = 0, durationMs = 60_000, noVideo = true))
        ui.drawerOpen = true
        settle()
        advanceFrames()
        compose.onNode(hasText("没有出画面")).assertDoesNotExist()
    }

    @Test
    fun `loading layer shows until the duration is known`() {
        render(state = TvPlaybackState(positionMs = 0, durationMs = 0))
        compose.onNodeWithText("正在起播…").assertExists()
    }

    @Test
    fun `error layer replaces the controls and states the reason`() {
        render(
            state = TvPlaybackState(positionMs = 0, durationMs = 60_000),
            error = "内核初始化失败",
        )
        compose.onNodeWithText("播放失败").assertExists()
        compose.onNodeWithText("内核初始化失败").assertExists()
        compose.onNodeWithText("按 OK 重试 · BACK 退出").assertExists()
        // 控制层让位。
        advanceFrames()
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("正在起播…").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 淡出 / 重现 / seek 提示

    @Test
    fun `controls fade out after 4_5s idle and return on a new key`() {
        val ui = TvPlaybackUi()
        render(ui = ui)
        compose.onNodeWithText("后退 10s").assertExists()
        // 4.5s 无操作 + 淡出动画走完。
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("某片").assertDoesNotExist()
        // 有按键（tick 自增）：控制层重现。
        ui.controlsTick += 1
        settle()
        advanceFrames()
        compose.onNodeWithText("后退 10s").assertExists()
    }

    @Test
    fun `controls stay put while the bar holds focus`() {
        val ui = TvPlaybackUi().apply { barFocused = true }
        render(ui = ui)
        compose.mainClock.advanceTimeBy(4_600)
        advanceFrames()
        compose.onNodeWithText("后退 10s").assertExists()
    }

    @Test
    fun `seek hint shows and clears itself after 0_9s`() {
        val ui = TvPlaybackUi().apply { seekHint = "快进 10s" }
        render(ui = ui)
        compose.onNodeWithText("快进 10s").assertExists()
        compose.mainClock.advanceTimeBy(1_000)
        settle()
        compose.onNodeWithText("快进 10s").assertDoesNotExist()
    }

    // ------------------------------------------------------------ 直播直链

    @Test
    fun `live hides seek chips and shows the live marker`() {
        val ui = TvPlaybackUi().apply { live = true }
        render(
            ui = ui,
            title = "CCTV-1 综合",
            state = TvPlaybackState(positionMs = 90_000, durationMs = 0, started = true),
        )
        // 时长位显「直播」，不摆 00:00。
        compose.onNodeWithText("直播").assertExists()
        // seek 胶囊不出（直播无时长语义）。
        compose.onNodeWithText("后退 10s").assertDoesNotExist()
        compose.onNodeWithText("前进 10s").assertDoesNotExist()
        // 键位提示换成直播口径（无 ←→ seek；选集胶囊也不出）。
        compose
            .onNodeWithText("OK 播放/暂停 · ↑↓/MENU 控制条 · 媒体键 播放/停止")
            .assertExists()
        compose.onNodeWithText("选集").assertDoesNotExist()
        // 已起播（started=true）后直播时长恒为 0 也不压起播加载层。
        compose.onNodeWithText("正在起播…").assertDoesNotExist()
    }

    @Test
    fun `live shows the startup pill until playback has started`() {
        val ui = TvPlaybackUi().apply { live = true }
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 0, paused = false, started = false),
        )
        // 起播连接期即使 buffering 初值被首条状态覆盖，也仍有起播加载提示。
        compose.onNodeWithText("正在起播…").assertExists()
    }

    @Test
    fun `live buffering after start shows the small buffering pill`() {
        val ui = TvPlaybackUi().apply { live = true }
        render(
            ui = ui,
            state = TvPlaybackState(
                positionMs = 90_000,
                durationMs = 0,
                paused = false,
                buffering = true,
                started = true,
            ),
        )
        compose.mainClock.advanceTimeBy(300)
        advanceFrames()
        compose.onNodeWithText("正在缓冲…").assertExists()
        compose.onNodeWithText("正在起播…").assertDoesNotExist()
    }

    @Test
    fun `paused buffering does not show the buffering pill`() {
        // 暂停时内核可能仍报 buffering（暂停中 seek / paused-for-cache），
        // 用户自己按的暂停不该一直挂「正在缓冲…」。
        render(
            state = TvPlaybackState(
                positionMs = 90_000,
                durationMs = 60_000,
                paused = true,
                buffering = true,
                started = true,
            ),
        )
        compose.mainClock.advanceTimeBy(400)
        advanceFrames()
        compose.onNodeWithText("正在缓冲…").assertDoesNotExist()
    }

    @Test
    fun `live with focused bar shows the bar hint without episodes`() {
        val ui = TvPlaybackUi().apply {
            live = true
            barFocused = true
        }
        render(
            ui = ui,
            state = TvPlaybackState(positionMs = 0, durationMs = 0),
        )
        compose.onNodeWithText("OK 激活 · ←→ 移焦 · ↑ 退出控制条").assertExists()
    }

    @Test
    fun `non live keeps the startup overlay at zero duration`() {
        // 对照组：普通条目时长未知时照旧压「正在起播…」。
        render(state = TvPlaybackState(positionMs = 0, durationMs = 0))
        compose.onNodeWithText("正在起播…").assertExists()
    }
}
