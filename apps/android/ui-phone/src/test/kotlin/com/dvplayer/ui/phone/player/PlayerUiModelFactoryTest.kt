package com.dvplayer.ui.phone.player

import com.dvplayer.core.MediaDetail
import com.dvplayer.core.PlaySource
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 播放页顶栏标题：对齐桌面端 `DisplayTitle` 口径（见 [PlayerUiModelFactory.displayTitle]）。
 *
 * 回归背景：源对未刮削条目 play.title / detail.title 都给空，顶栏原来直接显示
 * 「未命名」；飞牛服务端刮削失败自己写「（未命名）」、核心层兜「(未命名)」，
 * 这些占位标题也要过滤，剧集改用「剧名 + 第 N 集」拼装。
 */
class PlayerUiModelFactoryTest {

    private fun play(title: String) = PlaySource(
        itemId = "fnos:1",
        title = title,
        url = "http://nas.test/v/api/v1/media/range/x",
    )

    private fun titleOf(
        playTitle: String,
        detailTitle: String? = null,
        seriesTitle: String? = null,
        episodes: List<PlayerEpisode> = emptyList(),
        currentEpisodeNumber: Int? = null,
    ): String = PlayerUiModelFactory.from(
        detail = detailTitle?.let {
            MediaDetail(id = "fnos:1", title = it, kind = "episode")
        },
        play = play(playTitle),
        info = null,
        sourceName = "测试源",
        sourceKind = "fnos",
        episodes = episodes,
        seriesTitle = seriesTitle,
        currentEpisodeNumber = currentEpisodeNumber,
    ).title

    @Test
    fun `真标题直接用`() {
        assertEquals("漫长的季节", titleOf("漫长的季节"))
        // play.title 是占位时退 detail.title。
        assertEquals("漫长的季节", titleOf("（未命名）", "漫长的季节"))
    }

    @Test
    fun `未命名未知占位被过滤`() {
        // 飞牛全角括号 / 核心半角括号 / 裸「未命名」：都不算数，也不许再顶出来。
        assertEquals("正在播放", titleOf("（未命名）"))
        assertEquals("正在播放", titleOf("(未命名)"))
        assertEquals("正在播放", titleOf("未知"))
    }

    @Test
    fun `play与detail都空时按剧名集号拼装`() {
        // 未刮削条目：两条标题都空。有剧名和当前集 → 「剧名  第 N 集」。
        assertEquals(
            "漫长的季节  第 3 集",
            titleOf("", "", seriesTitle = "漫长的季节", currentEpisodeNumber = 3),
        )
        // 没有剧名（单集 / 电影入口）：集号标签也比占位强。
        assertEquals("第 3 集", titleOf("", "", currentEpisodeNumber = 3))
    }

    @Test
    fun `剧集拼剧名集号而不是集自己的标题`() {
        // 桌面端口径：有剧名就拼，哪怕集有真标题（分集名在选集面板里看）。
        assertEquals(
            "漫长的季节  第 3 集",
            titleOf("旧案重提", null, seriesTitle = "漫长的季节", currentEpisodeNumber = 3),
        )
        // 选集列表里当前那条的「第 N 集」优先于集号参数。
        assertEquals(
            "漫长的季节  第 3 集",
            titleOf(
                "", null, seriesTitle = "漫长的季节",
                episodes = listOf(
                    PlayerEpisode(id = "e2", title = "第 2 集", duration = ""),
                    PlayerEpisode(id = "e3", title = "第 3 集", duration = "", current = true),
                ),
            ),
        )
    }

    @Test
    fun `最终兜底是正在播放`() {
        // 没标题、没剧名、没集号：桌面端同一文案，不再显示「未命名」。
        assertEquals("正在播放", titleOf(""))
        // 剧名自己是占位时不参与拼装。
        assertEquals(
            "正在播放",
            titleOf("", "", seriesTitle = "（未命名）", currentEpisodeNumber = null),
        )
    }

    @Test
    fun `直播频道名不受拼装影响`() {
        // 直播没有选集 / 剧名：频道名照用。
        assertEquals("CCTV-1", titleOf("CCTV-1"))
        // 直播标题为空时也有兜底。
        assertEquals("正在播放", titleOf(""))
    }
}
