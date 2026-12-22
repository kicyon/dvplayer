package com.dvplayer.data

import com.dvplayer.core.LiveProgramme
import com.dvplayer.core.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Test

/** 直播节目单状态与频道分组口径。 */
class LiveLibraryTest {

    private fun programme(
        startMs: Long = 0,
        endMs: Long? = null,
        canCatchup: Boolean = false,
        isLive: Boolean = false,
    ) = LiveProgramme(
        id = "p",
        title = "节目",
        startMs = startMs,
        endMs = endMs,
        canCatchup = canCatchup,
        isLive = isLive,
    )

    @Test
    fun `status prefers live flag window then catchup`() {
        val now = 1_000L
        assertEquals(LiveProgrammeState.Live, liveProgrammeState(programme(isLive = true), now))
        assertEquals(LiveProgrammeState.Live, liveProgrammeState(programme(startMs = 500, endMs = 1_500), now))
        assertEquals(LiveProgrammeState.Catchup, liveProgrammeState(programme(endMs = 900, canCatchup = true), now))
        assertEquals(LiveProgrammeState.Upcoming, liveProgrammeState(programme(startMs = 2_000, endMs = 3_000), now))
        assertEquals("直播中", LiveProgrammeState.Live.label)
        assertEquals("回看", LiveProgrammeState.Catchup.label)
        assertEquals("未开始", LiveProgrammeState.Upcoming.label)
    }

    @Test
    fun `channels group by parent title keeping order`() {
        val channels = listOf(
            MediaItem(id = "a", title = "CCTV1", kind = "video", sourceId = "s", parentTitle = "央视"),
            MediaItem(id = "b", title = "湖南卫视", kind = "video", sourceId = "s", parentTitle = "卫视"),
            MediaItem(id = "c", title = "CCTV2", kind = "video", sourceId = "s", parentTitle = "央视"),
            MediaItem(id = "d", title = "无名", kind = "video", sourceId = "s"),
        )
        val groups = groupLiveChannels(channels)
        assertEquals(listOf("央视", "卫视", "未分组"), groups.map { it.title })
        assertEquals(listOf("a", "c"), groups.first().channels.map { it.id })
        assertEquals(listOf("d"), groups.last().channels.map { it.id })
    }
}
