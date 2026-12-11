package com.dvplayer.ui.phone.screens

import com.dvplayer.core.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 详情页「选中集」与单击 / 双击判定的纯逻辑（item 177）。
 *
 * 交互口径：单击 = 选中（高亮 + 媒体信息切到该集），双击 = 播放该集。
 * 初始选中 = 续播集（有则）否则第 1 集；播放结束回来优先「刚播的那集」——
 * 续播集挑选会跳过已看完（≥99.5%）的集，跟着它挑媒体信息会停在不一致的旧集上。
 */
class DetailSelectionTest {

    private fun episode(id: String) = MediaItem(
        id = id,
        title = id,
        kind = "episode",
        sourceId = "s1",
        episodeNumber = id.removePrefix("e").toIntOrNull(),
    )

    private val episodes = listOf(episode("e1"), episode("e2"), episode("e3"))

    // —— resolveSelectedEpisode ——

    @Test
    fun `首次进入选中续播集`() {
        assertEquals(
            "e2",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e2",
                fallbackId = "series",
                keptSelectionId = null,
                cameFromPlayback = false,
                lastPlayedItemId = null,
            ),
        )
    }

    @Test
    fun `没有续播集时选中第 1 集`() {
        assertEquals(
            "e1",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = null,
                fallbackId = "series",
                keptSelectionId = null,
                cameFromPlayback = false,
                lastPlayedItemId = null,
            ),
        )
    }

    @Test
    fun `集列表为空时退到播放条目兜底`() {
        assertEquals(
            "movie-1",
            resolveSelectedEpisode(
                episodes = emptyList(),
                resumeEpisodeId = null,
                fallbackId = "movie-1",
                keptSelectionId = null,
                cameFromPlayback = false,
                lastPlayedItemId = null,
            ),
        )
    }

    @Test
    fun `用户已选的集还在列表里就保留`() {
        // 切季重取 / 播放结束刷新都会重跑解析：不能把用户手动选的集冲掉。
        assertEquals(
            "e3",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e1",
                fallbackId = "series",
                keptSelectionId = "e3",
                cameFromPlayback = false,
                lastPlayedItemId = "e1",
            ),
        )
    }

    @Test
    fun `切季后旧选中集不在列表里就重新解析`() {
        assertEquals(
            "e2",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e2",
                fallbackId = "series",
                keptSelectionId = "other-season-e5",
                cameFromPlayback = false,
                lastPlayedItemId = null,
            ),
        )
    }

    @Test
    fun `播放结束回来优先刚播的那集`() {
        // 续播挑选跳过已看完的集时会回落到旧集；选中集必须跟「刚播的那集」。
        assertEquals(
            "e3",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e1",
                fallbackId = "series",
                keptSelectionId = "e1",
                cameFromPlayback = true,
                lastPlayedItemId = "e3",
            ),
        )
    }

    @Test
    fun `刚播的那集不在本季列表里就退回保留或续播集`() {
        assertEquals(
            "e2",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e2",
                fallbackId = "series",
                keptSelectionId = null,
                cameFromPlayback = true,
                lastPlayedItemId = "movie-9",
            ),
        )
        assertEquals(
            "e1",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e1",
                fallbackId = "series",
                keptSelectionId = "e1",
                cameFromPlayback = true,
                lastPlayedItemId = "movie-9",
            ),
        )
    }

    @Test
    fun `不是播放结束回来时刚播的集不抢占选中`() {
        // 进程里上一次播放留下的 lastPlayedItemId 不能影响首次进入的选中集。
        assertEquals(
            "e2",
            resolveSelectedEpisode(
                episodes = episodes,
                resumeEpisodeId = "e2",
                fallbackId = "series",
                keptSelectionId = null,
                cameFromPlayback = false,
                lastPlayedItemId = "e3",
            ),
        )
    }

    @Test
    fun `全部落空时返回 null`() {
        assertNull(
            resolveSelectedEpisode(
                episodes = emptyList(),
                resumeEpisodeId = null,
                fallbackId = null,
                keptSelectionId = null,
                cameFromPlayback = false,
                lastPlayedItemId = null,
            ),
        )
    }

    // —— isEpisodeDoubleTap ——

    @Test
    fun `窗口内点第二下同一集算双击`() {
        assertTrue(isEpisodeDoubleTap("e2", 1000L, "e2", 1200L))
        // 窗口边界（含）也算。
        assertTrue(
            isEpisodeDoubleTap("e2", 1000L, "e2", 1000L + EpisodeDoubleTapWindowMillis),
        )
    }

    @Test
    fun `超出窗口不算双击`() {
        assertFalse(
            isEpisodeDoubleTap("e2", 1000L, "e2", 1000L + EpisodeDoubleTapWindowMillis + 1),
        )
    }

    @Test
    fun `点了别的集不算双击`() {
        // 连点 E1、E2 是「改选 E2」，不是双击起播。
        assertFalse(isEpisodeDoubleTap("e1", 1000L, "e2", 1100L))
    }

    @Test
    fun `没有上一击或时钟异常不算双击`() {
        assertFalse(isEpisodeDoubleTap(null, 0L, "e2", 1000L))
        assertFalse(isEpisodeDoubleTap("e2", 1200L, "e2", 1000L))
    }
}