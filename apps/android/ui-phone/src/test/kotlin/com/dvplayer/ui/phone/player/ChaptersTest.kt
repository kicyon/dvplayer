package com.dvplayer.ui.phone.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 章节快照派生与章节列表展示规则（Windows ChaptersTests / macOS ChaptersTests
 * 同构，覆盖同一组场景；Android 引擎层已把 chapter-list 解析成 [PlayerChapter]，
 * 没有解析层用例）：
 * 1. 正在播的章：按播放位置取「起点不超过位置」的最后一章，边界 / 空表 / 首章前；
 * 2. 行标题：章节标题原样、全空白退回「第 N 章」。
 */
class ChaptersTest {

    private val sample = listOf(
        PlayerChapter(0, "OP", 0),
        PlayerChapter(1, "本文", 9_000),
        PlayerChapter(2, "ED", 27_000),
    )

    // MARK: - 正在播的章

    @Test
    fun `current index follows position`() {
        // 位置落在哪一章，高亮就是哪一章（起点 ≤ 位置的最后一章）。
        assertEquals(0, ChapterRules.currentIndex(sample, 0))
        assertEquals(0, ChapterRules.currentIndex(sample, 5_000))
        assertEquals(1, ChapterRules.currentIndex(sample, 9_000))
        assertEquals(1, ChapterRules.currentIndex(sample, 26_900))
        assertEquals(2, ChapterRules.currentIndex(sample, 27_000))
        assertEquals(2, ChapterRules.currentIndex(sample, 30_000))
    }

    @Test
    fun `current index before first chapter is null`() {
        // 首章不从 0 开始、位置还在它前面：没有「正在播的章」，不高亮。
        val chapters = listOf(PlayerChapter(0, "A", 5_000))
        assertNull(ChapterRules.currentIndex(chapters, 4_900))
        assertEquals(0, ChapterRules.currentIndex(chapters, 5_000))
    }

    @Test
    fun `current index empty chapters is null`() {
        // 无章节：任何位置都没有高亮（章节按钮此时也不出现）。
        assertNull(ChapterRules.currentIndex(emptyList(), 10_000))
        assertNull(ChapterRules.currentIndex(emptyList(), 0))
    }

    // MARK: - 行标题

    @Test
    fun `display title uses chapter title`() {
        // 有标题用标题（两端空白裁掉）。
        assertEquals("本文", ChapterRules.displayTitle(PlayerChapter(1, "本文", 9_000)))
        assertEquals("OP", ChapterRules.displayTitle(PlayerChapter(0, "  OP  ", 0)))
    }

    @Test
    fun `display title falls back to chapter number`() {
        // 缺 / 全空白标题退回「第 N 章」，N = 章号 + 1。
        assertEquals("第 2 章", ChapterRules.displayTitle(PlayerChapter(1, "", 9_000)))
        assertEquals("第 3 章", ChapterRules.displayTitle(PlayerChapter(2, "   ", 27_000)))
    }

    // MARK: - 点按 / 拖动手势判定

    @Test
    fun `movement below threshold is a tap`() {
        // 手指几乎没动（阈值内）= 点按；斜向位移按欧氏距离算。
        assertTrue(ChapterRules.isTapMovement(100f, 200f, 101f, 200f, 10f))
        assertTrue(ChapterRules.isTapMovement(0f, 0f, 3f, 4f, 10f))
    }

    @Test
    fun `movement at or above threshold is a drag`() {
        // 达到 / 超过阈值 = 拖动；边界值（等于阈值）不算点按。
        assertFalse(ChapterRules.isTapMovement(0f, 0f, 6f, 8f, 10f))
        assertFalse(ChapterRules.isTapMovement(0f, 0f, 0f, 30f, 10f))
        assertFalse(ChapterRules.isTapMovement(50f, 50f, 200f, 50f, 10f))
    }
}