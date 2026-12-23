package com.dvplayer.ui.phone.player

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 进度条手势分发：
 *
 * - 按下后总移动超过 [ChapterRules.TAP_MOVEMENT_THRESHOLD_DP] → 拖动：
 *   onSeekStart / onSeeking 跟手 / onSeekEnd 松手提交——轨道任意位置按下都
 *   进这条路径（按下点贴近圆点时 knob 跟手；落点离圆点远时第一个 onSeeking
 *   就把 knob 接到手指位置），全程不算点按；
 * - 总移动小于阈值、松手 → 点按：回调 [PlayerProgress.onTap] 跳触点。
 *
 * 历史口径三版：最初 detectDragGestures 全轨道拖（纯点按零回调）；随后改
 * 自管手势收窄到「仅圆点拖」——热区外按下拖动零回调（用户感知「滑了没
 * 反应」）；现在拖动不再按落点收窄，热区外拖动第一个 onSeeking 即跳到触点
 * 再接管。点按口径自始至终不变。
 *
 * 跑在 Robolectric JVM 上（与 [com.dvplayer.ui.phone.screens.SettingsFieldSecretRevealUiTest]
 * 同一套 createComposeRule 配置）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class PlayerProgressGestureTest {

    @get:Rule
    val compose = createComposeRule()

    /**
     * 历史上的「仅圆点拖」热区半径（dp）：实现已不再按落点收窄，此常量只用于
     * 边界一致性用例——验证旧热区边界内外 1px 的拖动行为完全一致。
     */
    private val legacyKnobTouchRadiusDp = 16.dp

    private val events = mutableListOf<String>()

    /** 组合期间拿到的密度：边界换算 px 用，不写死密度。 */
    private var density: Density = Density(1f)

    /** 圆点放在轨道正中（positionMs 取时长一半），方便瞄准「圆点上 / 空白处」按下。 */
    private fun setContent() {
        compose.setContent {
            density = LocalDensity.current
            PlayerProgress(
                positionMs = 30_000,
                bufferedMs = 0,
                durationMs = 60_000,
                onSeeking = { events += "seeking:%.3f".format(it) },
                onSeekStart = { events += "start" },
                onSeekEnd = { events += "end" },
                onTap = { events += "tap:%.3f".format(it) },
                modifier = Modifier
                    .size(width = 200.dp, height = 20.dp)
                    .testTag("progress"),
            )
        }
    }

    /** 节点像素 bounds：touch 注入用节点内局部坐标，阈值换算也跟密度走。 */
    private fun bounds(): androidx.compose.ui.geometry.Rect =
        compose.onNodeWithTag("progress").fetchSemanticsNode().boundsInRoot

    /** 圆点中心 x（px）：已看比例 0.5 → 轨道正中。 */
    private fun knobX(): Float = bounds().width / 2f

    /** 历史热区半径（px）。 */
    private fun legacyTouchRadiusPx(): Float =
        with(density) { legacyKnobTouchRadiusDp.toPx() }

    @Test
    fun `tap on the track seeks to the touched position without drag callbacks`() {
        setContent()
        val b = bounds()
        // 圆点左侧的空白轨道：按下即松，只回调点按（跳触点比例）。
        val tapX = b.width * 0.25f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(tapX, b.height / 2f))
            up()
        }
        assertEquals(listOf("tap:0.250"), events)
    }

    @Test
    fun `tap on the knob is still a tap`() {
        setContent()
        val b = bounds()
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(knobX(), b.height / 2f))
            up()
        }
        assertEquals(listOf("tap:0.500"), events)
    }

    @Test
    fun `jitter within the tap threshold is still a tap`() {
        setContent()
        val b = bounds()
        val center = Offset(knobX(), b.height / 2f)
        // 阈值内的小位移（2px）：任何密度下都不到 5dp，仍算点按。
        val jittered = Offset(center.x + 2f, center.y)
        compose.onNodeWithTag("progress").performTouchInput {
            down(center)
            moveTo(jittered)
            up()
        }
        // 松手点算触点：比例按实际 px 换算，不写死密度。
        val expected = "tap:%.3f".format(jittered.x / b.width)
        assertEquals(listOf(expected), events)
    }

    @Test
    fun `press on the knob and drag previews along the track and commits on release without tap`() {
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(knobX(), midY))
            moveTo(Offset(b.width * 0.2f, midY))
            moveTo(Offset(b.width * 0.8f, midY))
            up()
        }
        // 圆点上按下、移动超阈值进拖动 —— 起点一次 onSeekStart，
        // 跟手两次 onSeeking，松手一次 onSeekEnd；全程不算点按。
        assertEquals(
            listOf("start", "seeking:0.200", "seeking:0.800", "end"),
            events,
        )
    }

    @Test
    fun `press on empty track and drag jumps to the touch point then takes over`() {
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        // 0.1 宽度处距圆点（0.5 宽度）很远：按下拖动不再零回调——超阈值那一帧
        // 先 onSeekStart + onSeeking(触点比例) 把 knob 接到手指位置，之后照常
        // 接管，松手提交。
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(b.width * 0.1f, midY))
            moveTo(Offset(b.width * 0.5f, midY))
            moveTo(Offset(b.width * 0.9f, midY))
            up()
        }
        assertEquals(
            listOf("start", "seeking:0.500", "seeking:0.900", "end"),
            events,
        )
    }

    @Test
    fun `press near the left end of the track drags the same way`() {
        // 轨道左端（旧口径离圆点最远的死区）：与轨道中段同一路径。
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(b.width * 0.02f, midY))
            moveTo(Offset(b.width * 0.5f, midY))
            up()
        }
        assertEquals(
            listOf("start", "seeking:0.500", "end"),
            events,
        )
    }

    @Test
    fun `press near the right end of the track drags the same way`() {
        // 轨道右端（旧口径离圆点最远的死区）：与轨道中段同一路径。
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(b.width * 0.98f, midY))
            moveTo(Offset(b.width * 0.5f, midY))
            up()
        }
        assertEquals(
            listOf("start", "seeking:0.500", "end"),
            events,
        )
    }

    @Test
    fun `press far from the knob with sub-threshold movement is still a tap`() {
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        // 热区外按下但移动不到阈值：仍是点按（跳触点），拖动不触发。
        val downX = b.width * 0.1f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(downX, midY))
            moveTo(Offset(downX + 2f, midY))
            up()
        }
        assertEquals(listOf("tap:%.3f".format((downX + 2f) / b.width)), events)
    }

    @Test
    fun `press just inside the knob touch hot zone can drag`() {
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        val downX = knobX() + legacyTouchRadiusPx() - 1f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(downX, midY))
            moveTo(Offset(downX + 80f, midY))
            up()
        }
        assertEquals(
            listOf("start", "seeking:%.3f".format((downX + 80f) / b.width), "end"),
            events,
        )
    }

    @Test
    fun `press just outside the knob touch hot zone drags identically`() {
        setContent()
        val b = bounds()
        val midY = b.height / 2f
        val downX = knobX() + legacyTouchRadiusPx() + 1f
        compose.onNodeWithTag("progress").performTouchInput {
            down(Offset(downX, midY))
            moveTo(Offset(downX + 80f, midY))
            up()
        }
        // 旧热区边界外 1px：与边界内行为一致（start / seeking / end），
        // 不再有「落点差 1px 整段拖动无反馈」。
        assertEquals(
            listOf("start", "seeking:%.3f".format((downX + 80f) / b.width), "end"),
            events,
        )
    }
}