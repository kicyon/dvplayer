package com.dvplayer.ui.tv

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 双击 BACK 退出确认门的单测：第一下提示、窗口内第二下退出、超窗重新起算、
 * reset 清待确认、退出后自清。时钟注入假钟（毫秒手动推进），不碰平台。
 */
class TvBackExitGateTest {

    /** 假钟：手动推进，起点取正值（真实 SystemClock 不会为 0）。 */
    private class FakeClock(var now: Long = 1_000L) {
        fun advanceBy(ms: Long) { now += ms }

        fun sampler(): () -> Long = { now }
    }

    @Test
    fun `第一下提示窗口内第二下退出`() {
        val clock = FakeClock()
        val gate = TvBackExitGate(clock.sampler())
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate.onBack())
        // 窗口内任意时刻的第二下都退出（含边界值，见下一个测试）。
        clock.advanceBy(1_999)
        assertEquals(TvBackExitGate.Decision.EXIT, gate.onBack())
    }

    @Test
    fun `窗口边界含等于 超窗重新起算`() {
        val clock = FakeClock()
        val gate = TvBackExitGate(clock.sampler())
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate.onBack()) // t=1000
        // 恰好窗口时长：算窗口内，退出。
        clock.advanceBy(TvBackExitGate.WINDOW_MS)
        assertEquals(TvBackExitGate.Decision.EXIT, gate.onBack())

        // 重新起算：超窗的第二下视为新第一下（再提示），之后窗口内才退出。
        val gate2 = TvBackExitGate(clock.sampler())
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate2.onBack()) // t=3000
        clock.advanceBy(TvBackExitGate.WINDOW_MS + 1)
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate2.onBack()) // t=5001 超窗
        clock.advanceBy(TvBackExitGate.WINDOW_MS)
        assertEquals(TvBackExitGate.Decision.EXIT, gate2.onBack()) // t=7001 窗口内
    }

    @Test
    fun `reset 后重新从第一下起算`() {
        val clock = FakeClock()
        val gate = TvBackExitGate(clock.sampler())
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate.onBack())
        // 控制层唤出 / 抽屉、tab 变化等状态变化后 reset：下一次 BACK 是新第一下。
        gate.reset()
        clock.advanceBy(100)
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate.onBack())
        clock.advanceBy(100)
        assertEquals(TvBackExitGate.Decision.EXIT, gate.onBack())
    }

    @Test
    fun `退出后自清 再按仍是提示`() {
        // 退出判定后页面应已 finish；万一没退成（finish 失败），门自清，
        // 再按 BACK 不会连环退出，重新走提示。
        val clock = FakeClock()
        val gate = TvBackExitGate(clock.sampler())
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate.onBack())
        clock.advanceBy(500)
        assertEquals(TvBackExitGate.Decision.EXIT, gate.onBack())
        assertEquals(TvBackExitGate.Decision.SHOW_HINT, gate.onBack())
    }
}