package com.dvplayer.ui.phone.danmaku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuMatchTest {

    @Test
    fun `集号命中不会误伤两位数`() {
        assertTrue(DanmakuMatch.matchesEpisode("第1话", 1))
        assertTrue(DanmakuMatch.matchesEpisode("第 2 集", 2))
        // 「第1」不能命中「第10」：数字后面还是数字就不算。
        assertFalse(DanmakuMatch.matchesEpisode("第10话", 1))
    }

    @Test
    fun `优先按标题命中集号`() {
        val body = """
            {"animes":[{"animeTitle":"某剧","type":"tvseries","episodes":[
              {"episodeId":101,"episodeTitle":"第1话"},
              {"episodeId":102,"episodeTitle":"第2话"}
            ]}]}
        """.trimIndent()
        assertEquals(102, DanmakuMatch.episodeIdFromSearch(body, 2))
    }

    @Test
    fun `无标题命中时退回索引再退回第一条`() {
        val body = """
            {"animes":[{"episodeId":0,"animeTitle":"某剧","episodes":[
              {"episodeId":201},
              {"episodeId":202},
              {"episodeId":203}
            ]}]}
        """.trimIndent()
        assertEquals(202, DanmakuMatch.episodeIdFromSearch(body, 2))
        // 超出条数 → 第一条
        assertEquals(201, DanmakuMatch.episodeIdFromSearch(body, 9))
    }

    @Test
    fun `没有 animes 返回 null`() {
        assertNull(DanmakuMatch.episodeIdFromSearch("""{"animes":[]}""", 1))
        assertNull(DanmakuMatch.episodeIdFromSearch("oops", 1))
    }

    @Test
    fun `电影只认 type movie 且片名归一化相等`() {
        val body = """
            {"animes":[
              {"animeTitle":"进击的巨人 剧场版","type":"movie","episodes":[{"episodeId":900}]},
              {"animeTitle":"进击的巨人","type":"tvseries","episodes":[{"episodeId":1}]}
            ]}
        """.trimIndent()
        assertEquals(900, DanmakuMatch.movieEpisodeIdFromSearch(body, "进击的巨人剧场版"))
        assertNull(DanmakuMatch.movieEpisodeIdFromSearch(body, "进击的巨人"))
    }

    @Test
    fun `匹配年份只调顺序`() {
        val body = """
            {"animes":[
              {"animeTitle":"某剧","year":"2019","episodes":[{"episodeId":19,"episodeTitle":"第1话"}]},
              {"animeTitle":"某剧","year":"2013","episodes":[{"episodeId":13,"episodeTitle":"第1话"}]}
            ]}
        """.trimIndent()
        // 不开年份：第一条。
        assertEquals(19, DanmakuMatch.episodeIdFromSearch(body, 1))
        // 开年份且同年：排到前面（±1 年内都算同年）。
        assertEquals(13, DanmakuMatch.episodeIdFromSearch(body, 1, preferYear = 2014))
        // 没有一条带年份时维持原顺序。
        val noYear = """{"animes":[{"animeTitle":"A","episodes":[{"episodeId":1}]},{"animeTitle":"B","year":"2013","episodes":[{"episodeId":2}]}]}"""
        assertEquals(2, DanmakuMatch.episodeIdFromSearch(noYear, 1, preferYear = 2013))
        assertEquals(1, DanmakuMatch.episodeIdFromSearch(noYear, 1, preferYear = 2020))
    }

    @Test
    fun `电影年份优先同年`() {
        val body = """
            {"animes":[
              {"animeTitle":"某剧场版","type":"movie","year":"2020","episodes":[{"episodeId":20}]},
              {"animeTitle":"某剧场版","type":"movie","year":"2010","episodes":[{"episodeId":10}]}
            ]}
        """.trimIndent()
        assertEquals(10, DanmakuMatch.movieEpisodeIdFromSearch(body, "某剧场版", preferYear = 2010))
        assertEquals(20, DanmakuMatch.movieEpisodeIdFromSearch(body, "某剧场版"))
    }

    @Test
    fun `手动搜索拍平成候选`() {
        val body = """
            {"animes":[
              {"animeTitle":"某剧","year":"2024","episodes":[
                {"episodeId":1,"episodeTitle":"第1话"},
                {"episodeId":2,"episodeTitle":"第2话"}
              ]},
              {"animeTitle":"另一部","episodes":[{"episodeId":3,"episodeTitle":"上"}]}
            ]}
        """.trimIndent()
        val results = DanmakuMatch.searchResults(body)
        assertEquals(3, results.size)
        assertEquals(DanmakuSearchResult("某剧", 2024, "第1话", 1), results[0])
        assertEquals(null, results[2].year)
        // 年份偏好只调整片序，不丢候选。
        val preferred = DanmakuMatch.searchResults(body, preferYear = 2024)
        assertEquals("某剧", preferred.first().animeTitle)
    }
}
