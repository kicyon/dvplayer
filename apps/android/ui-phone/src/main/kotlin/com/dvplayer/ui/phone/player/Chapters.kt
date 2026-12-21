package com.dvplayer.ui.phone.player

import kotlin.math.hypot

/**
 * 章节快照里的一章：[index] 是 0 基章号（内核 `chapter` 属性的同一个数），
 * [startMs] 是该章起点（毫秒，和播放位置同一时间基）。
 *
 * 界面层自己的模型（不依赖 `:player` 的 [com.dvplayer.player.ChapterInfo]），
 * 由 [PlaybackSession] 从引擎快照映射过来；Windows / macOS 端的
 * `Chapters` 纯函数与本文件语义同构。
 */
data class PlayerChapter(
    val index: Int,
    val title: String,
    val startMs: Long,
)

/**
 * 章节快照派生与章节列表展示规则（纯函数，无状态）：
 * 章节按钮 / 章节面板和单元测试共用。
 *
 * 语义与桌面两端对齐（Windows `Chapters` / macOS `Chapters`）：
 * - 正在播的章：起点不超过播放位置的最后一章；无章节、或位置还在首章
 *   起点之前返回 null（列表面板不高亮任何一行）；
 * - 行标题：章节标题（全空白按空处理）；空了退回「第 N 章」（N = 章号 + 1）。
 */
object ChapterRules {

    /**
     * 正在播的章号：起点不超过 [positionMs] 的最后一章（章按起点升序，内核保证）。
     * 无章节、或位置在首章起点之前返回 null。
     */
    fun currentIndex(chapters: List<PlayerChapter>, positionMs: Long): Int? =
        chapters.lastOrNull { it.startMs <= positionMs }?.index

    /** 列表面板的行标题：章节标题；空 / 全空白退回「第 N 章」（N = 章号 + 1）。 */
    fun displayTitle(chapter: PlayerChapter): String {
        val title = chapter.title.trim()
        return if (title.isEmpty()) "第 ${chapter.index + 1} 章" else title
    }

    /**
     * 进度条手势总移动小于这个值（dp）算点按（区别于拖动）。
     *
     * 和桌面两端的点按口径一致；进度条的自管手势（见 PlayerProgress）用它区分
     * 「点按 seek」和「拖动预览」。
     */
    const val TAP_MOVEMENT_THRESHOLD_DP = 5

    /** 手势总移动小于 [thresholdPx] 才算点按（拖动不受影响）。 */
    fun isTapMovement(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        thresholdPx: Float,
    ): Boolean = hypot(endX - startX, endY - startY) < thresholdPx
}