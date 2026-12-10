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

    // —— T6-O1 对账（reconcile）——

    @Test
    fun `取消已看后重置再看到阈值正常计数`() {
        val counter = PlaybackFinishCounter()
        // 上一轮播放看完：翻转计了一次。
        assertTrue(counter.note("s1:f/a", 96, 100))
        // 详情页取消已看 → setWatched / 起播对账：拨回「未看完」，对账本身不计。
        counter.reconcile("s1:f/a", false)
        // 不重启进程重看到 ≥95%：必须再计一次（修复前被上一轮的 true 吃掉）。
        assertTrue(counter.note("s1:f/a", 95, 100))
        // 翻转去重语义保持：同轮后续 ≥95% 保存不再计。
        assertFalse(counter.note("s1:f/a", 96, 100))
        assertFalse(counter.note("s1:f/a", 100, 100))
    }

    @Test
    fun `起播对账后首次保存已跨阈也计数_RunB反例`() {
        val counter = PlaybackFinishCounter()
        // 上一轮看完。
        assertTrue(counter.note("s1:f/a", 90, 90))
        // 回归把核心进度种子回未看完（80/90）；起播时按核心状态对账。
        counter.reconcile("s1:f/a", false)
        // 从 80s 续播：第一次周期保存就已经 ≥95%——修复前计数器还记着上一轮
        // 的「已看完」，不计数不重拉；对账后必须计。
        assertTrue(counter.note("s1:f/a", 89, 90))
        assertFalse(counter.note("s1:f/a", 90, 90))
    }

    @Test
    fun `对账为已看后再跨阈不计数`() {
        val counter = PlaybackFinishCounter()
        // 核心已看完（上一轮看过 / 进程重启后起播对账读到已看）。
        counter.reconcile("s1:f/a", true)
        // 从近尾段续播：首次保存就 ≥95%，核心状态没变，不该再 bump。
        assertFalse(counter.note("s1:f/a", 96, 100))
        assertFalse(counter.note("s1:f/a", 100, 100))
        // 用户从头重看：先有 <95% 的保存把状态拉回未看完，再跨阈照常计数。
        assertFalse(counter.note("s1:f/a", 50, 100))
        assertTrue(counter.note("s1:f/a", 95, 100))
    }

    @Test
    fun `对账只影响被对账的条目`() {
        val counter = PlaybackFinishCounter()
        assertTrue(counter.note("s1:f/a", 96, 100))
        assertTrue(counter.note("s1:f/b", 96, 100))
        // 只有 a 被取消已看并对账。
        counter.reconcile("s1:f/a", false)
        // b 不受影响：≥95% 的重复保存仍不计数。
        assertFalse(counter.note("s1:f/b", 97, 100))
        // a 回到未看完：跨阈计数。
        assertTrue(counter.note("s1:f/a", 96, 100))
    }

    @Test
    fun `对账本身不计数_重启后已看条目起播不多计`() {
        // 进程重启后计数器为空；对核心已看完的条目起播对账置「已看完」，
        // 从近尾段续播的首次保存虽已跨阈也不再多计——顺带消除了 T6 评审
        // 接受的「重启后多计一次 bump」（仅多一次无害重拉）。
        val counter = PlaybackFinishCounter()
        counter.reconcile("s1:f/a", true)
        assertFalse(counter.note("s1:f/a", 96, 100))
        assertFalse(counter.note("s1:f/a", 100, 100))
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