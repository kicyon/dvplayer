package com.dvplayer.ui.tv

import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import com.dvplayer.core.SourceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 观看页记录卡文案的单测：标题「剧名 · 第 N 集」的拼法、副标题的
 * `SxxExx` / 已看完 / 剩余时间口径。文案变化会被这里钉住。
 */
class TvWatchTest {

    private fun record(
        title: String,
        seriesTitle: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        positionSeconds: Long = 0,
        durationSeconds: Long = 0,
    ) = PlayRecord(
        itemId = "i1",
        title = title,
        sourceId = "s1",
        seriesTitle = seriesTitle,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        positionSeconds = positionSeconds,
        durationSeconds = durationSeconds,
    )

    // ------------------------------------------------------------ recordTitle

    @Test
    fun `剧名加集号拼成 剧名·第N集`() {
        val title = recordTitle(record("单集文件名", seriesTitle = "  剧名  ", episodeNumber = 3))
        assertEquals("剧名 · 第 3 集", title)
    }

    @Test
    fun `只有剧名且标题为空时用剧名`() {
        assertEquals("剧名", recordTitle(record("", seriesTitle = "剧名")))
    }

    @Test
    fun `只有剧名时优先剧名`() {
        // 核心已补齐 seriesTitle：有剧名就优先用它，不退回单集文件名。
        assertEquals("剧名", recordTitle(record("片名", seriesTitle = "剧名")))
    }

    @Test
    fun `集号非正数当没有集号`() {
        assertEquals("剧名", recordTitle(record("片名", seriesTitle = "剧名", episodeNumber = 0)))
        assertEquals("剧名", recordTitle(record("片名", seriesTitle = "剧名", episodeNumber = -2)))
    }

    @Test
    fun `剧名为空白当没有剧名`() {
        assertEquals("片名", recordTitle(record("片名", seriesTitle = "   ", episodeNumber = 2)))
    }

    // ------------------------------------------------------------ recordSub

    @Test
    fun `季集号拼成SxxExx加剩余时间`() {
        val sub = recordSub(record("片名", seasonNumber = 5, episodeNumber = 1, positionSeconds = 60, durationSeconds = 3000))
        assertEquals("S05E01 · 剩 49 分钟", sub)
    }

    @Test
    fun `只有集号时拼Exx`() {
        val sub = recordSub(record("片名", episodeNumber = 12, positionSeconds = 0, durationSeconds = 600))
        assertEquals("E12 · 剩 10 分钟", sub)
    }

    @Test
    fun `季号非正数当没有季号`() {
        val sub = recordSub(record("片名", seasonNumber = 0, episodeNumber = 7, durationSeconds = 120))
        assertEquals("E07 · 剩 2 分钟", sub)
    }

    @Test
    fun `看到阈值以上算已看完`() {
        // progress = 98/100 = 0.98 ≥ 0.98。
        assertEquals("E01 · 已看完", recordSub(record("片名", episodeNumber = 1, positionSeconds = 98, durationSeconds = 100)))
        // 差一点到阈值：仍报剩余时间。
        assertEquals("E01 · 剩 1 分钟", recordSub(record("片名", episodeNumber = 1, positionSeconds = 97, durationSeconds = 100)))
    }

    @Test
    fun `时长未知算已看完`() {
        // duration 为 0：没有剩余可言，不报「剩 X」。
        assertEquals("E01 · 已看完", recordSub(record("片名", episodeNumber = 1, positionSeconds = 30, durationSeconds = 0)))
    }

    @Test
    fun `没有集号时只有剩余时间`() {
        assertEquals("剩 30 分钟", recordSub(record("电影名", positionSeconds = 0, durationSeconds = 1800)))
    }

    // ---------------------------------------------------- 按源过滤与三视图分类

    private fun cfg(id: String) = SourceConfig(id = id, name = "源$id", kind = "local", base = "/movies")

    private fun rec(sourceId: String, positionSeconds: Long = 0, durationSeconds: Long = 0) =
        PlayRecord(
            itemId = "i-$sourceId-$positionSeconds",
            title = "片名",
            sourceId = sourceId,
            positionSeconds = positionSeconds,
            durationSeconds = durationSeconds,
        )

    @Test
    fun `当前源为空是全部源`() {
        // activeId 空串：没有源的 id 是空串，生效 id 退回 null，过滤全量放行。
        val activeId = scopedSourceId("", listOf(cfg("s1")))
        assertNull(activeId)
        val records = listOf(rec("s1"), rec("s2"))
        assertEquals(records, filterBySource(records, activeId) { it.sourceId })
    }

    @Test
    fun `当前源命中按源过滤`() {
        val activeId = scopedSourceId("s2", listOf(cfg("s1"), cfg("s2")))
        assertEquals("s2", activeId)
        val records = listOf(rec("s1"), rec("s2"))
        assertEquals(listOf("s2"), filterBySource(records, activeId) { it.sourceId }.map { it.sourceId })
        // 收藏（MediaItem）同一套过滤口径。
        val favorites = listOf(
            MediaItem(id = "f1", title = "甲", kind = "movie", sourceId = "s1"),
            MediaItem(id = "f2", title = "乙", kind = "movie", sourceId = "s2"),
        )
        assertEquals(listOf("f2"), filterBySource(favorites, activeId) { it.sourceId }.map { it.id })
    }

    @Test
    fun `源被删退回全部源`() {
        // 存的 id 不在配置里（源被删）：退回 null = 全部源，偏好本身不清。
        assertNull(scopedSourceId("deleted-id", listOf(cfg("s1"))))
    }

    @Test
    fun `继续观看只留有进度且没看到尾的`() {
        val records = listOf(
            rec("s1", positionSeconds = 0, durationSeconds = 100),   // 没进度：不进继续
            rec("s1", positionSeconds = 50, durationSeconds = 100),  // 进度 0.5：进
            rec("s1", positionSeconds = 96, durationSeconds = 100),  // 0.96 < 0.97：进
            rec("s1", positionSeconds = 97, durationSeconds = 100),  // 0.97 到阈值：出
            rec("s1", positionSeconds = 100, durationSeconds = 100), // 看完：出
            rec("s1", positionSeconds = 30, durationSeconds = 0),    // 时长未知：按没看完，进
        )
        assertEquals(listOf(50L, 96L, 30L), continueViewOf(records).map { it.positionSeconds })
    }
}
