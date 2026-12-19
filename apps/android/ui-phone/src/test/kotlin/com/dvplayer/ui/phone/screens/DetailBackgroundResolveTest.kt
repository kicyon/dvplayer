package com.dvplayer.ui.phone.screens

import com.dvplayer.core.MediaDetail
import com.dvplayer.core.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 详情页背景图派生（[resolveDetailBackground]）。
 *
 * 口径：选中的季有自己的横版图（backdrop）才换季图；没有就保持剧级现状
 * （剧 backdrop ?? 海报兜底）——与主流客户端一致，季从无横版图的源（如
 * fnOS）天然保持剧级背景。网络首载、缓存命中重进、显式切季、进入跟随
 * 初始季都走这一条派生，单一口径（与桌面端 macOS `DetailPage.backgroundPath`
 * / Windows `DetailBackground.Resolve` 对齐）。
 */
class DetailBackgroundResolveTest {

    /** 背景派生用例用的最小季条目：只关心 id / backdrop / poster。 */
    private fun season(id: String, backdrop: String?, poster: String? = null) = MediaItem(
        id = id,
        title = "季",
        kind = "season",
        sourceId = "src",
        posterPath = poster,
        backdropPath = backdrop,
        seasonNumber = 1,
    )

    /** 背景派生用例用的最小详情：只关心海报 / 横版图两个字段。 */
    private fun detail(backdrop: String?, poster: String?) = MediaDetail(
        id = "series",
        title = "详情",
        kind = "series",
        posterPath = poster,
        backdropPath = backdrop,
    )

    @Test
    fun `选中的季有自己的横版图时优先于剧级`() {
        val d = detail(backdrop = "series-backdrop", poster = "series-poster")
        val seasons = listOf(
            season("s1", backdrop = null),
            season("s2", backdrop = "season2-backdrop"),
        )
        // 选中的季有自己的横版图：换季图。
        assertEquals("season2-backdrop", resolveDetailBackground(d, seasons, "s2"))
        // 季没有横版图：保持剧级 backdrop，不落季海报。
        assertEquals("series-backdrop", resolveDetailBackground(d, seasons, "s1"))
    }

    @Test
    fun `剧级没有任何图时季横版图照样生效`() {
        // 剧级没有任何图、选中的季有：照样换季图。
        val d = detail(backdrop = null, poster = null)
        val seasons = listOf(season("s1", backdrop = "season1-backdrop"))
        assertEquals("season1-backdrop", resolveDetailBackground(d, seasons, "s1"))
    }

    @Test
    fun `全无横版图时落海报兜底，空白不算有图`() {
        val d = detail(backdrop = null, poster = "series-poster")
        val seasons = listOf(season("s1", backdrop = "  "))
        // 季 backdrop 空白不算有；全无横版图时落海报兜底（原口径）。
        assertEquals("series-poster", resolveDetailBackground(d, seasons, "s1"))
        // 什么图都没有：不铺背景。
        assertNull(resolveDetailBackground(null, seasons, null))
    }

    @Test
    fun `选中季id不在季列表里时落剧级`() {
        val d = detail(backdrop = "series-backdrop", poster = null)
        val seasons = listOf(season("s1", backdrop = "season1-backdrop"))
        // 选中季 id 不在季列表里（缓存季 id 过期等）：落剧级。
        assertEquals("series-backdrop", resolveDetailBackground(d, seasons, "missing"))
        // 没选季（电影 / 未刮削目录 / 首帧季列表未到）：剧级现状。
        assertEquals("series-backdrop", resolveDetailBackground(d, seasons, null))
        // 季列表为空：剧级现状。
        assertEquals("series-backdrop", resolveDetailBackground(d, emptyList(), "s1"))
    }

    @Test
    fun `空串不算图`() {
        val d = detail(backdrop = "", poster = "")
        val seasons = listOf(season("s1", backdrop = ""))
        // 空串不算图：全无图时不铺背景。
        assertNull(resolveDetailBackground(d, seasons, "s1"))
        // 剧级 backdrop 空串、海报有：落海报。
        val d2 = detail(backdrop = "", poster = "series-poster")
        assertEquals("series-poster", resolveDetailBackground(d2, seasons, "s1"))
    }

    @Test
    fun `季只有竖版海报时保持剧级背景`() {
        // fnOS 形态：季只有竖版海报、从无横版图——切季背景保持剧级不动，
        // 不会拿季海报去换背景。
        val d = detail(backdrop = "series-backdrop", poster = "series-poster")
        val seasons = listOf(
            season("s1", backdrop = null, poster = "season1-poster"),
            season("s2", backdrop = null, poster = "season2-poster"),
        )
        assertEquals("series-backdrop", resolveDetailBackground(d, seasons, "s1"))
        assertEquals("series-backdrop", resolveDetailBackground(d, seasons, "s2"))
    }

    @Test
    fun `详情没到时季横版图仍可派生`() {
        // 与桌面端同口径：detail 为 null 时季图仍可派生
        //（详情页实际是详情先到、季数组后到；钉住语义一致性）。
        val seasons = listOf(season("s1", backdrop = "season1-backdrop"))
        assertEquals("season1-backdrop", resolveDetailBackground(null, seasons, "s1"))
    }

    @Test
    fun phone_uses_portrait_poster_and_falls_back_to_backdrop() {
        val d = detail(backdrop = "series-backdrop", poster = "series-poster")
        val seasons = listOf(
            season("s1", backdrop = null, poster = "season1-poster"),
            season("s2", backdrop = "season2-backdrop", poster = "season2-poster"),
        )
        // 手机竖屏：竖版海报优先，选中季有竖版海报时切季跟着换季海报。
        assertEquals("season2-poster", resolveDetailHero(d, seasons, "s2", tablet = false))
        assertEquals("season1-poster", resolveDetailHero(d, seasons, "s1", tablet = false))
        // 季没有竖版海报：用剧级海报，季横版图不会盖过剧级海报。
        val dNoSeasonPoster = detail(backdrop = "series-backdrop", poster = "series-poster")
        val noSeasonPoster = listOf(season("s2", backdrop = "season2-backdrop", poster = null))
        assertEquals("series-poster", resolveDetailHero(dNoSeasonPoster, noSeasonPoster, "s2", tablet = false))
        // 没海报：横版图兜底（与 resolveDetailBackground 同口径；季若有竖版海报仍优先）。
        val noPoster = detail(backdrop = "series-backdrop", poster = null)
        val noPosterSeasons = listOf(
            season("s1", backdrop = null),
            season("s2", backdrop = "season2-backdrop"),
        )
        assertEquals("season2-backdrop", resolveDetailHero(noPoster, noPosterSeasons, "s2", tablet = false))
        assertEquals("series-backdrop", resolveDetailHero(noPoster, noPosterSeasons, "s1", tablet = false))
        // 剧级没海报、选中季只有竖版海报：用季竖版海报，不落季横版图。
        val seasonPosterOnly = listOf(season("s2", backdrop = "season2-backdrop", poster = "season2-poster"))
        assertEquals("season2-poster", resolveDetailHero(noPoster, seasonPosterOnly, "s2", tablet = false))
        // 什么图都没有：不铺背景。
        assertNull(resolveDetailHero(detail(backdrop = null, poster = " "), emptyList(), null, tablet = false))
    }

    @Test
    fun tablet_uses_backdrop_like_background_resolve() {
        val d = detail(backdrop = "series-backdrop", poster = "series-poster")
        val seasons = listOf(
            season("s1", backdrop = null, poster = "season1-poster"),
            season("s2", backdrop = "season2-backdrop", poster = "season2-poster"),
        )
        assertEquals("season2-backdrop", resolveDetailHero(d, seasons, "s2", tablet = true))
        assertEquals("series-backdrop", resolveDetailHero(d, seasons, "s1", tablet = true))
        // 全无横版图：落海报兜底。
        val posterOnly = detail(backdrop = null, poster = "series-poster")
        assertEquals("series-poster", resolveDetailHero(posterOnly, seasons, "s1", tablet = true))
        // 与 resolveDetailBackground 逐项一致。
        for (s in listOf<String?>("s1", "s2", "missing", null)) {
            assertEquals(
                resolveDetailBackground(d, seasons, s),
                resolveDetailHero(d, seasons, s, tablet = true),
            )
        }
    }
}
