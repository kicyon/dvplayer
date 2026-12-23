package com.dvplayer.ui.phone.danmaku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuMatchTest {

    /** 便捷入口：只要 episodeId（标题透明展示在别的用例里单独断言）。 */
    private fun matchId(
        body: String,
        episode: Int,
        preferYear: Int? = null,
        episodeTitle: String? = null,
        sourceEpisodeCount: Int? = null,
    ): Int? = DanmakuMatch.matchEpisode(
        body, episode, preferYear, episodeTitle, sourceEpisodeCount,
    )?.episodeId

    /** 综艺《一路迎光》形态：日期型期号 + 加更 + 预告混在分集里。 */
    private val varietyBody = """
        {"animes":[{"animeTitle":"一路迎光","type":"variety","year":"2026","episodes":[
          {"episodeId":501,"episodeTitle":"20261213期"},
          {"episodeId":502,"episodeTitle":"20261220期"},
          {"episodeId":503,"episodeTitle":"20261220期加更版"},
          {"episodeId":504,"episodeTitle":"20261227期预告"}
        ]}]}
    """.trimIndent()

    @Test
    fun `集号命中不会误伤两位数`() {
        assertTrue(DanmakuMatch.matchesEpisode("第1话", 1))
        assertTrue(DanmakuMatch.matchesEpisode("第 2 集", 2))
        // 综艺的「第N期」同样命中（含日期型编号写法）。
        assertTrue(DanmakuMatch.matchesEpisode("第12期", 12))
        // 「第1」不能命中「第10」：数字后面还是数字就不算。
        assertFalse(DanmakuMatch.matchesEpisode("第10话", 1))
        assertFalse(DanmakuMatch.matchesEpisode("第20261220期", 1))
    }

    @Test
    fun `优先按标题命中集号`() {
        val body = """
            {"animes":[{"animeTitle":"某剧","type":"tvseries","episodes":[
              {"episodeId":101,"episodeTitle":"第1话"},
              {"episodeId":102,"episodeTitle":"第2话"}
            ]}]}
        """.trimIndent()
        assertEquals(102, matchId(body, 2))
    }

    @Test
    fun `无标题命中时索引兜底要求分集数一致`() {
        val body = """
            {"animes":[{"episodeId":0,"animeTitle":"某剧","episodes":[
              {"episodeId":201},
              {"episodeId":202},
              {"episodeId":203}
            ]}]}
        """.trimIndent()
        // 分集数一致（3 == 3）：索引兜底启用。
        assertEquals(202, matchId(body, 2, sourceEpisodeCount = 3))
        // 分集数不一致：不再静默错配（综艺在弹弹play 常含加更 / 预告分条）。
        assertNull(matchId(body, 2, sourceEpisodeCount = 2))
        // 播放源集数未知：护栏无法验证，也不静默兜底。
        assertNull(matchId(body, 2))
        // 集号越界：不再退回第一条（firstOrNull 收紧）。
        assertNull(matchId(body, 9, sourceEpisodeCount = 3))
    }

    @Test
    fun `没有 animes 返回 null`() {
        assertNull(matchId("""{"animes":[]}""", 1))
        assertNull(matchId("oops", 1))
    }

    @Test
    fun `综艺日期型期号按日期对齐`() {
        // 播放源集标题带日期 → 对齐同一天的正片，加更版 / 预告不抢。
        assertEquals(502, matchId(varietyBody, 2, episodeTitle = "20261220期"))
        // 日期不带「期」尾、带分隔符、候选带分隔符，都按归一化日期对齐。
        assertEquals(502, matchId(varietyBody, 2, episodeTitle = "20261220"))
        assertEquals(502, matchId(varietyBody, 2, episodeTitle = "2026-12-20"))
        val dashed = """
            {"animes":[{"animeTitle":"一路迎光","episodes":[
              {"episodeId":511,"episodeTitle":"2026-12-20期"},
              {"episodeId":512,"episodeTitle":"2026年12月13日"}
            ]}]}
        """.trimIndent()
        assertEquals(511, matchId(dashed, 2, episodeTitle = "20261220期"))
        // 播放源就是加更版 / 预告：按日期 + 标记对齐到对应条目。
        assertEquals(503, matchId(varietyBody, 2, episodeTitle = "20261220期加更版"))
        assertEquals(504, matchId(varietyBody, 4, episodeTitle = "20261227期预告"))
    }

    @Test
    fun `第N期上下按播放源标题二次筛选`() {
        val splitBody = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":601,"episodeTitle":"第12期(上)"},
              {"episodeId":602,"episodeTitle":"第12期(下)"}
            ]}]}
        """.trimIndent()
        // 播下集拿上集弹幕是本次修复的主症状：按标题里的「下」二次筛选。
        assertEquals(602, matchId(splitBody, 12, episodeTitle = "第12期(下)"))
        assertEquals(601, matchId(splitBody, 12, episodeTitle = "第12期(上)"))
        // 标题写法不同（无括号）也能对上：关键字按「期上 / 期下」识别。
        assertEquals(602, matchId(splitBody, 12, episodeTitle = "第12期下"))
        // 播放源标题没有标记：候选全带标记时维持首条（旧行为）。
        assertEquals(601, matchId(splitBody, 12, episodeTitle = "第12期"))
        // 同日期只有「上」而播的是「下」：不静默换集。
        val onlyUpper = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":611,"episodeTitle":"20261220期(上)"}
            ]}]}
        """.trimIndent()
        assertNull(matchId(onlyUpper, 12, episodeTitle = "20261220期(下)"))
    }

    @Test
    fun `预告不参与正片匹配`() {
        val body = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":701,"episodeTitle":"20261220期预告"},
              {"episodeId":702,"episodeTitle":"20261220期"}
            ]}]}
        """.trimIndent()
        // 播正片：预告候选被排除，拿同日正片。
        assertEquals(702, matchId(body, 2, episodeTitle = "20261220期"))
        // 播放源明确是预告：才拿预告。
        assertEquals(701, matchId(body, 2, episodeTitle = "20261220期预告"))
        // 集号路径同样排除预告。
        val numbered = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":711,"episodeTitle":"第12期预告"},
              {"episodeId":712,"episodeTitle":"第12期"}
            ]}]}
        """.trimIndent()
        assertEquals(712, matchId(numbered, 12))
    }

    @Test
    fun `分集数不一致护栏触发不静默错配`() {
        // 弹弹play 该作 4 条（含加更 / 预告），播放源只有 3 集：索引必错位。
        assertNull(matchId(varietyBody, 3, sourceEpisodeCount = 3))
        // 分集数一致时索引兜底才启用。
        assertEquals(503, matchId(varietyBody, 3, sourceEpisodeCount = 4))
        // 集数未知：护栏无法验证，不加载（引导手动搜索）。
        assertNull(matchId(varietyBody, 3))
        // 旧逻辑的「退回第一条」已收紧：越界集号不再静默给首条弹幕。
        assertNull(matchId(varietyBody, 99, sourceEpisodeCount = 4))
    }

    @Test
    fun `强标记唯一命中时按标记对齐`() {
        // 播放源集标题是「加更版」这类没有集号的写法：全库唯一命中才对齐。
        val single = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":801,"episodeTitle":"第12期加更版"}
            ]}]}
        """.trimIndent()
        assertEquals(801, matchId(single, 13, episodeTitle = "加更版"))
        // 多条命中有歧义：不猜。
        val ambiguous = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":811,"episodeTitle":"第11期加更版"},
              {"episodeId":812,"episodeTitle":"第12期加更版"}
            ]}]}
        """.trimIndent()
        assertNull(matchId(ambiguous, 13, episodeTitle = "加更版"))
        // 上 / 下不做唯一命中对齐（单字标记歧义大），必须和集号 / 日期一起出现。
        val lone = """
            {"animes":[{"animeTitle":"某综艺","episodes":[
              {"episodeId":821,"episodeTitle":"第12期上"}
            ]}]}
        """.trimIndent()
        assertNull(matchId(lone, 13, episodeTitle = "上"))
    }

    @Test
    fun `匹配结果带回作品与集标题`() {
        val match = DanmakuMatch.matchEpisode(varietyBody, 2, episodeTitle = "20261220期")
        assertEquals(502, match?.episodeId)
        assertEquals("一路迎光", match?.animeTitle)
        assertEquals("20261220期", match?.episodeTitle)
        // 电影路径的标题口径：片名即作品名。
        val movieBody = """
            {"animes":[{"animeTitle":"某剧场版","type":"movie","episodes":[{"episodeId":900}]}]}
        """.trimIndent()
        assertNull(DanmakuMatch.matchEpisode(movieBody, 1))
    }

    @Test
    fun `状态条文案透明展示匹配到的作品与集`() {
        assertEquals(
            "弹弹play：一路迎光 20261220期 · 弹幕 123",
            DanmakuMatchStatus.text("弹弹play", "一路迎光", "20261220期", 123),
        )
        // 自定义源用源名。
        assertEquals(
            "自建源：某剧 第2话 · 弹幕 9",
            DanmakuMatchStatus.text("自建源", "某剧", "第2话", 9),
        )
        // 标题缺失（老数据 / 解析不出）：退回只报条数。
        assertEquals("弹幕 5", DanmakuMatchStatus.text(null, null, null, 5))
        assertEquals("弹幕 5", DanmakuMatchStatus.text("  ", "", "  ", 5))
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
        assertEquals(19, matchId(body, 1))
        // 开年份且同年：排到前面（±1 年内都算同年）。
        assertEquals(13, matchId(body, 1, preferYear = 2014))
        // 没有一条带年份时维持原顺序。
        val noYear = """{"animes":[{"animeTitle":"A","episodes":[{"episodeId":1,"episodeTitle":"第1话"}]},{"animeTitle":"B","year":"2013","episodes":[{"episodeId":2,"episodeTitle":"第1话"}]}]}"""
        assertEquals(2, matchId(noYear, 1, preferYear = 2013))
        assertEquals(1, matchId(noYear, 1, preferYear = 2020))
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

    @Test
    fun `日期识别只认合法年月日`() {
        assertEquals("20261220", DanmakuMatch.extractDateToken("20261220期"))
        assertEquals("20261220", DanmakuMatch.extractDateToken("20261220"))
        assertEquals("20261220", DanmakuMatch.extractDateToken("2026-12-20"))
        assertEquals("20261220", DanmakuMatch.extractDateToken("2026.12.20"))
        assertEquals("20261220", DanmakuMatch.extractDateToken("2026年12月20日"))
        assertEquals("20261220", DanmakuMatch.extractDateToken("第20261220期"))
        // 年月日越界、位数不对、前后还粘着数字的都不算。
        assertNull(DanmakuMatch.extractDateToken("20261340期"))
        assertNull(DanmakuMatch.extractDateToken("2026122"))
        assertNull(DanmakuMatch.extractDateToken("120261220期"))
        assertNull(DanmakuMatch.extractDateToken("第12期"))
        assertNull(DanmakuMatch.extractDateToken(""))
    }

    @Test
    fun `分集标记识别`() {
        assertEquals("上", DanmakuMatch.extractPartMarker("第12期(上)"))
        assertEquals("下", DanmakuMatch.extractPartMarker("第12期（下）"))
        assertEquals("下", DanmakuMatch.extractPartMarker("第12期下"))
        assertEquals("加更", DanmakuMatch.extractPartMarker("加更版"))
        assertEquals("加更", DanmakuMatch.extractPartMarker("第12期加更版"))
        assertEquals("超前营业", DanmakuMatch.extractPartMarker("超前营业"))
        assertEquals("预告", DanmakuMatch.extractPartMarker("第12期预告"))
        // 空格隔开的「上」是节目名的一部分，不是分集标记。
        assertNull(DanmakuMatch.extractPartMarker("第35期 上春山"))
        assertNull(DanmakuMatch.extractPartMarker("第12期"))
        assertNull(DanmakuMatch.extractPartMarker(""))
    }
}
