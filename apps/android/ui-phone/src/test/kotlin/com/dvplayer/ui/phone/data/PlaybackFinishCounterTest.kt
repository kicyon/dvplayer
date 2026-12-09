package com.dvplayer.ui.phone.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「播放完成」翻转计数与本地源 kind 判断。
 *
 * 回归点（T5 → T6 口径补充）：本地库看完 ≥95% 后返回首页，每库行角标要
 * 自动出现；进度每 10 秒保存一次，越过 95% 后每次保存都满足口径，只有
 * 「未看完 → 看完」的翻转才计数，避免 watchedRevision 反复加一、首页
 * 每次返回都重拉。口径必须和核心 finished_entry（local.rs）一致：恰好
 * 95% 算看完、94% 不算、时长未知不猜。
 */
class PlaybackFinishCounterTest {

    @Test
    fun `恰好95比例算看完94不算`() {
        assertTrue(PlaybackFinishCounter.isFinishedRatio(95, 100))
        assertFalse(PlaybackFinishCounter.isFinishedRatio(94, 100))
        assertTrue(PlaybackFinishCounter.isFinishedRatio(100, 100))
        // 与核心一致的浮点口径：95 秒 / 200 秒 = 47.5% 不算。
        assertFalse(PlaybackFinishCounter.isFinishedRatio(95, 200))
    }

    @Test
    fun `时长未知不猜`() {
        assertFalse(PlaybackFinishCounter.isFinishedRatio(100, 0))
        assertFalse(PlaybackFinishCounter.isFinishedRatio(0, 0))
        assertFalse(PlaybackFinishCounter.isFinishedRatio(-1, 100))
    }

    @Test
    fun `跨过阈值只计第一次`() {
        val counter = PlaybackFinishCounter()
        // 播放中每 10 秒保存一次：只有首次翻过 95% 的那一次计数。
        assertTrue(counter.note("s1:f/a", 96, 100))
        assertFalse(counter.note("s1:f/a", 97, 100))
        assertFalse(counter.note("s1:f/a", 100, 100))
    }

    @Test
    fun `未达95比例的保存不计数`() {
        val counter = PlaybackFinishCounter()
        assertFalse(counter.note("s1:f/a", 30, 100))
        assertFalse(counter.note("s1:f/a", 94, 100))
        assertFalse(counter.note("s1:f/a", 0, 100))
    }

    @Test
    fun `跌回95比例以下再看完可以重新计数`() {
        val counter = PlaybackFinishCounter()
        assertTrue(counter.note("s1:f/a", 96, 100))
        // 取消标记后重看 / 往前快进：状态跌回去后再次跨阈值要再计一次。
        assertFalse(counter.note("s1:f/a", 50, 100))
        assertTrue(counter.note("s1:f/a", 95, 100))
        assertFalse(counter.note("s1:f/a", 96, 100))
    }

    @Test
    fun `不同条目独立去重`() {
        val counter = PlaybackFinishCounter()
        assertTrue(counter.note("s1:f/a", 96, 100))
        // 一部剧的最后一集：与电影各自独立计数。
        assertTrue(counter.note("s1:f/b", 96, 100))
        assertFalse(counter.note("s1:f/a", 97, 100))
        assertFalse(counter.note("s1:f/b", 97, 100))
    }

    @Test
    fun `本地源kind与核心create同口径`() {
        assertTrue(isLocalSourceKind("local"))
        assertTrue(isLocalSourceKind(" Local "))
        assertTrue(isLocalSourceKind("folder"))
        assertTrue(isLocalSourceKind("FOLDER"))
        assertFalse(isLocalSourceKind("emby"))
        assertFalse(isLocalSourceKind("jellyfin"))
        assertFalse(isLocalSourceKind("fnos"))
        assertFalse(isLocalSourceKind("plex"))
        assertFalse(isLocalSourceKind(""))
        assertFalse(isLocalSourceKind(null))
    }
}