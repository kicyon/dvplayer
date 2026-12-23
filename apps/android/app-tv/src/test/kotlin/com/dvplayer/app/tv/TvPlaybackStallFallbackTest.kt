package com.dvplayer.app.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 起播 stall 软解兜底判据单测：stallFallbackDue 只认「没关 + 没错误 + 内核
 * 轮询心跳停摆 + 片源有视频轨」，任一不成立即不触发；一次性门保证软解重建后
 * 仍不出帧也不二次重建。判据零 libmpv 属性依赖（活锁时属性读永挂；「时长没
 * 拿到」一类值判据对本地源有冻结前竞态，故用轮询心跳），这里钉住各分支口径。
 */
class TvPlaybackStallFallbackTest {

    @Test
    fun `无错误有视频且轮询停摆才触发`() {
        assertTrue(
            stallFallbackDue(
                closed = false,
                errorPresent = false,
                pollStalled = true,
                sourceHasVideo = true,
            ),
        )
    }

    @Test
    fun `有错误不触发`() {
        // 错误走错误层（有重试入口），不叠软解重建。
        assertFalse(
            stallFallbackDue(
                closed = false,
                errorPresent = true,
                pollStalled = true,
                sourceHasVideo = true,
            ),
        )
    }

    @Test
    fun `纯音频片源不触发`() {
        assertFalse(
            stallFallbackDue(
                closed = false,
                errorPresent = false,
                pollStalled = true,
                sourceHasVideo = false,
            ),
        )
    }

    @Test
    fun `轮询心跳健康不触发`() {
        // 慢源只是起播慢：轮询线程照走（值不变也刷心跳），不重建。
        assertFalse(
            stallFallbackDue(
                closed = false,
                errorPresent = false,
                pollStalled = false,
                sourceHasVideo = true,
            ),
        )
    }

    @Test
    fun `会话已关不触发`() {
        assertFalse(
            stallFallbackDue(
                closed = true,
                errorPresent = false,
                pollStalled = true,
                sourceHasVideo = true,
            ),
        )
    }

    @Test
    fun `进后台不触发（判定顺延到回前台）`() {
        // HOME 后播放已暂停，轮询心跳停摆 / 无进展特征会误报——后台期不重建，
        // 否则拆 / 建 VO 命令在核心锁上排成长队，重进应用黑屏（2026-12 tv4k 实锤）。
        assertFalse(
            stallFallbackDue(
                closed = false,
                errorPresent = false,
                pollStalled = true,
                sourceHasVideo = true,
                foreground = false,
            ),
        )
    }

    @Test
    fun `回前台心跳仍停摆照常触发`() {
        // 后台期顺延的判定回前台重采：真活锁（心跳仍停摆）照样命中兜底。
        assertTrue(
            stallFallbackDue(
                closed = false,
                errorPresent = false,
                pollStalled = true,
                sourceHasVideo = true,
                foreground = true,
            ),
        )
    }

    @Test
    fun `一次性门首次命中后锁定`() {
        val gate = StallFallbackGate()
        assertTrue(gate.tryConsume(true))
        // 软解重建实例若再 stall：门已锁，不再二次重建。
        assertFalse(gate.tryConsume(true))
    }

    @Test
    fun `一次性门未命中不消耗`() {
        val gate = StallFallbackGate()
        assertFalse(gate.tryConsume(false))
        // 后续真正命中仍能触发（窗口判定是时点采样，不是一次性消耗）。
        assertTrue(gate.tryConsume(true))
    }
}