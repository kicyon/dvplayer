package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 「播放结束了」事件的条目 id 透传（item 177）。
 *
 * 详情页靠 revision 唤醒重取、靠 [PlaybackEvents.lastPlayedItemId] 把选中集
 * 切到「刚播的那集」——续播集挑选会跳过已看完（≥99.5%）的集，只按它挑会让
 * 媒体信息停在不一致的旧集上。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackEventsTest {

    @Test
    fun `播放结束通知带上刚播的条目 id，revision 加一`() {
        val before = PlaybackEvents.revision.value
        PlaybackEvents.notifyPlaybackClosed("e5")
        assertEquals("e5", PlaybackEvents.lastPlayedItemId.value)
        assertEquals(before + 1, PlaybackEvents.revision.value)
    }

    @Test
    fun `拿不到条目 id 时清掉上一轮的记录`() {
        PlaybackEvents.notifyPlaybackClosed("e5")
        PlaybackEvents.notifyPlaybackClosed()
        assertNull(PlaybackEvents.lastPlayedItemId.value)
    }
}