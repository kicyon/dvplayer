package com.dvplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * DV 补判放弃窗（[DvProfileWindow]）的规则测试。
 *
 * 回归背景（真机实测）：旧实现从 load() 起算 5 秒放弃窗，而 mpv 真正 open
 * 文件要等 GL 就绪 / 暂存 / HTTP 远程流，实测余量只剩 0.47s——越窗即永久放弃，
 * DV P5 留在硬解整片偏色。新规则：窗口锚在「文件真正打开」，且放弃不得早于
 * 首帧（切换只有首帧前才来得及）。
 */
class DvProfileWindowTest {

    private fun decide(
        nowMs: Long,
        loadAtMs: Long = 0,
        fileOpenAtMs: Long = 0,
        firstFrameCount: Long = 0,
        tracksKnown: Boolean = false,
        hasVideoTrack: Boolean = true,
    ): DvProfileWindow.GiveUpReason? = DvProfileWindow.decideGiveUp(
        nowMs = nowMs,
        loadAtMs = loadAtMs,
        fileOpenAtMs = fileOpenAtMs,
        firstFrameCount = firstFrameCount,
        tracksKnown = tracksKnown,
        hasVideoTrack = hasVideoTrack,
    )

    @Test
    fun `文件还没打开时窗口不起算`() {
        // 慢 GL / 远程流：load 后 10 秒文件还没 open（fileOpenAtMs=0），
        // 旧实现在这里早就放弃了；新规则继续等。
        assertNull(decide(nowMs = 10_000))
    }

    @Test
    fun `窗口从文件打开起算而不是 load`() {
        // load 后 4 秒才真正 open（GL 暂存 + HTTP open 吃掉的时间）。
        // open 后第 4 秒：窗口（5s）还没过期，继续等。
        assertNull(decide(nowMs = 8_000, fileOpenAtMs = 4_000, firstFrameCount = 1))
        // open 后第 5 秒开外且首帧已出：放弃。
        assertEquals(
            DvProfileWindow.GiveUpReason.WINDOW_EXPIRED,
            decide(nowMs = 9_500, fileOpenAtMs = 4_000, firstFrameCount = 1),
        )
    }

    @Test
    fun `首帧未出时窗口过期也不放弃`() {
        // 窗口早已过期（open 后 8 秒），但首帧还没渲染出来：
        // 放弃必须不早于首帧——早弃 = 整片硬解 DV 偏色。
        assertNull(decide(nowMs = 12_000, fileOpenAtMs = 4_000, firstFrameCount = 0))
        // 首帧出来后下一轮才放弃。
        assertEquals(
            DvProfileWindow.GiveUpReason.WINDOW_EXPIRED,
            decide(nowMs = 12_000, fileOpenAtMs = 4_000, firstFrameCount = 1),
        )
    }

    @Test
    fun `无视频轨立即放弃`() {
        // 音频流 / 纯音轨：DV 补判无意义，不用等窗口也不用等首帧。
        assertEquals(
            DvProfileWindow.GiveUpReason.NO_VIDEO_TRACK,
            decide(nowMs = 1_000, tracksKnown = true, hasVideoTrack = false),
        )
    }

    @Test
    fun `首帧始终不来时绝对超时兜底`() {
        // 病态源（解码器始终不初始化）/ embed 直出模式（没有帧计数）：
        // 30 秒后放弃，免得无限轮询属性。
        assertEquals(
            DvProfileWindow.GiveUpReason.TIMEOUT,
            decide(nowMs = DvProfileWindow.ABSOLUTE_TIMEOUT_MS + 1),
        )
        // 30 秒内继续等。
        assertNull(decide(nowMs = DvProfileWindow.ABSOLUTE_TIMEOUT_MS - 1))
    }

    @Test
    fun `窗口过期且首帧已出时优先于绝对超时`() {
        // 打开很晚（20 秒）但窗口规则先命中：原因按窗口过期报，不按超时。
        assertEquals(
            DvProfileWindow.GiveUpReason.WINDOW_EXPIRED,
            decide(nowMs = 26_000, fileOpenAtMs = 20_000, firstFrameCount = 1),
        )
    }
}