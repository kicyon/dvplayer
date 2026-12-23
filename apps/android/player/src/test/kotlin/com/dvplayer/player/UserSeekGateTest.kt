package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [UserSeekGate] 的决策口径：内核时长就绪才立即 seek，未知就挂起原目标。
 *
 * 钉住的是「拖进度条跳到片尾」的回归：UI 的总时长按「内核 → 服务端」兜底，
 * 服务端有、内核没有时 UI 拦不住，盲发 `seek absolute` 给时长未知的内核会
 * 跳片尾（手机 / TV 实测同型）。
 */
class UserSeekGateTest {

    @Test
    fun `内核时长已知时立即 seek 目标原值`() {
        val decision = UserSeekGate.decide(kernelDurationMs = 5_400_000, targetMs = 82_000)
        assertEquals(UserSeekGate.Decision.SeekNow(82_000), decision)
    }

    @Test
    fun `内核时长已知为零附近也不挂起`() {
        // 时长刚报出（哪怕只有 1ms）：语义上已就绪，照发。
        val decision = UserSeekGate.decide(kernelDurationMs = 1, targetMs = 0)
        assertEquals(UserSeekGate.Decision.SeekNow(0), decision)
    }

    @Test
    fun `内核时长未知（0）时挂起目标原值`() {
        // 0 = 时长还没报出（ExoPlayer TIME_UNSET 被内核归一成 0）。
        val decision = UserSeekGate.decide(kernelDurationMs = 0, targetMs = 82_000)
        assertEquals(UserSeekGate.Decision.Hold(82_000), decision)
    }

    @Test
    fun `内核时长未知（负值）时挂起目标原值`() {
        // mpv 的 duration 未知报 -1，MpvPlayer 原样透出为 -1000ms。
        val decision = UserSeekGate.decide(kernelDurationMs = -1_000, targetMs = 82_000)
        assertEquals(UserSeekGate.Decision.Hold(82_000), decision)
    }

    @Test
    fun `挂起的目标不被改写成片尾或零`() {
        // 用户主动 seek 照办：挂起期间目标保持原值，落地时不做「片尾附近 →
        // 从头播」的续播兜底（那是 pendingSeek 续播专用语义）。
        val duration = 90 * 60 * 1000L
        for (target in listOf(0L, 82_000L, duration - 1_000L)) {
            val decision = UserSeekGate.decide(kernelDurationMs = 0, targetMs = target)
            assertEquals(UserSeekGate.Decision.Hold(target), decision)
        }
    }
}