package com.dvplayer.ui.phone.player

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 播放按钮点按的动作规则（[playTapAction]，[PlayerScreen] 的 `switchPause` 消费）。
 *
 * keep-open 播完停在最后一帧：点播放 = 从头重播。`seekTo` 对播完的会话会直接恢复
 * 播放，所以 REPLAY 分支不能再补一次 togglePause——它读内核此刻的状态（已是播放）
 * 取反，会把刚恢复的播放又按回暂停，「点一次播放反而变成暂停」。老实现就是这么写
 * 的；[PlayTap] 的 when 分支互斥，规则定死即行为定死：REPLAY 与 TOGGLE 永不同时发生。
 *
 * 整屏 Robolectric 测试（PlayerScreenEndedReplayTest）因 backdrop 库产物是
 * class 65（Java 21）而沙箱只有 17 跑不起来，改为抽纯规则钉契约。
 */
class PlayerTapActionTest {

    @Test
    fun `ended state always replays, kernel or not`() {
        // 播完态点播放 = 重播，跟有没有内核无关（演示模式 ended 恒假，走不到）。
        assertEquals(PlayTap.REPLAY, playTapAction(ended = true, hasKernel = true))
        assertEquals(PlayTap.REPLAY, playTapAction(ended = true, hasKernel = false))
    }

    @Test
    fun `live state with kernel toggles pause`() {
        assertEquals(PlayTap.TOGGLE, playTapAction(ended = false, hasKernel = true))
    }

    @Test
    fun `demo without kernel only flips the simulated state`() {
        assertEquals(PlayTap.DEMO_TOGGLE, playTapAction(ended = false, hasKernel = false))
    }
}