package com.dvplayer.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [shouldReportPlayback]：播放回写门控的口径。
 *
 * 「最后播放」只认成功播放：没播（位置 0）不写；时长没解析出来不写。
 * 还原修复（把位置门控去掉、只按时长放行）时 `opens player without playing`
 * 一例必失败。
 */
class PlaybackReportGateTest {

    @Test
    fun `position 0 means the item was never played`() {
        // 打开播放器不起播就退出：时长已知也不能写「最后播放」。
        assertFalse(shouldReportPlayback(0, 120_000))
        assertFalse(shouldReportPlayback(0, 0))
        assertFalse(shouldReportPlayback(-1, 120_000))
    }

    @Test
    fun `unknown duration means nothing to report`() {
        // 时长还没解析出来：写了服务端会当成 0 秒的片子。
        assertFalse(shouldReportPlayback(30_000, 0))
        assertFalse(shouldReportPlayback(30_000, -5))
    }

    @Test
    fun `real playback passes the gate`() {
        assertTrue(shouldReportPlayback(1, 120_000))
        assertTrue(shouldReportPlayback(30_000, 120_000))
        // 播到片尾停：位置接近时长也算播过。
        assertTrue(shouldReportPlayback(119_999, 120_000))
    }
}