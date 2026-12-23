package com.dvplayer.data

import com.dvplayer.core.PlayRecord
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 「继续观看」卡进详情的目标 id：与 macOS `AppState.continueDetailId` /
 * Windows `ContinueDetailTarget.For` 同一规则。回归：红果自定义源的
 * `detail` 只认剧 id，续播卡直接带单集 id 会报「剧集 ID 无效」。
 */
class ContinueDetailTest {

    private fun record(
        itemId: String,
        parentId: String? = null,
        seriesId: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
    ) = PlayRecord(
        itemId = itemId,
        title = "标题",
        sourceId = "src",
        parentId = parentId,
        seriesId = seriesId,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
    )

    @Test
    fun episodeRecordTargetsItsSeason() {
        val entry = record("ep-1", parentId = "season-1", seriesId = "series-1", episodeNumber = 3)
        assertEquals("season-1", entry.continueDetailId())
    }

    @Test
    fun episodeRecordWithoutParentFallsBackToSeries() {
        val entry = record("ep-1", seriesId = "series-1", episodeNumber = 3)
        assertEquals("series-1", entry.continueDetailId())
    }

    @Test
    fun seasonRecordTargetsParentSeries() {
        val entry = record("season-1", parentId = "series-1", seasonNumber = 2)
        assertEquals("series-1", entry.continueDetailId())
    }

    @Test
    fun movieRecordKeepsItselfNotLibraryParent() {
        // 电影记录的 parentId 是库根，跟过去会进目录浏览器。
        val entry = record("movie-1", parentId = "lib-1")
        assertEquals("movie-1", entry.continueDetailId())
    }

    @Test
    fun episodeRecordWithoutAnyParentKeepsItself() {
        val entry = record("ep-1", episodeNumber = 3)
        assertEquals("ep-1", entry.continueDetailId())
    }

    @Test
    fun blankParentFallsBackToSeries() {
        val entry = record("ep-1", parentId = " ", seriesId = "series-1", episodeNumber = 1)
        assertEquals("series-1", entry.continueDetailId())
    }
}
