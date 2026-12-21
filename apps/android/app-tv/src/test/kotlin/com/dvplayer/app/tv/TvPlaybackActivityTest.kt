package com.dvplayer.app.tv

import com.dvplayer.core.MediaItem
import com.dvplayer.core.PlayRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 播放页 Activity 纯逻辑的单测：帧率标签的格式化口径、集列表 →
 * 抽屉卡的映射（过滤可播、按集号排、标当前集、挂观看进度）。
 */
class TvPlaybackActivityTest {

    // ------------------------------------------------------------ fpsLabel

    @Test
    fun `fpsLabel 整数显整数`() {
        assertEquals("24fps", fpsLabel(24.0))
        assertEquals("25fps", fpsLabel(25.0))
        assertEquals("50fps", fpsLabel(50.0))
        assertEquals("60fps", fpsLabel(60.0))
    }

    @Test
    fun `fpsLabel 非整数保留到三位小数并去尾零`() {
        assertEquals("23.976fps", fpsLabel(23.976))
        assertEquals("59.94fps", fpsLabel(59.94))
        // 尾部的 0 剪掉：23.10 显 23.1。
        assertEquals("23.1fps", fpsLabel(23.1))
    }

    // ------------------------------------------------------------ mapEpisodes

    private fun ep(
        id: String,
        title: String,
        kind: String = "episode",
        episodeNumber: Int? = null,
        posterPath: String? = null,
        backdropPath: String? = null,
    ) = MediaItem(
        id = id,
        title = title,
        kind = kind,
        sourceId = "s1",
        episodeNumber = episodeNumber,
        posterPath = posterPath,
        backdropPath = backdropPath,
    )

    @Test
    fun `mapEpisodes 只留可播的集`() {
        val mapped = mapEpisodes(
            listOf(
                ep("e1", "第一集", episodeNumber = 1),
                ep("season1", "第一季", kind = "season"),
                ep("folder1", "文件夹", kind = "folder"),
                ep("v1", "视频", kind = "video"),
            ),
            currentId = "e1",
        )
        // season / folder 不可播也不是集：滤掉；video 可播：留。
        assertEquals(listOf("e1", "v1"), mapped.map { it.id })
    }

    @Test
    fun `mapEpisodes 按集号排无集号的排最后`() {
        val mapped = mapEpisodes(
            listOf(
                ep("e3", "第三集", episodeNumber = 3),
                ep("e1", "第一集", episodeNumber = 1),
                ep("e2", "第二集", episodeNumber = 2),
                ep("nx", "无集号"),
            ),
            currentId = "",
        )
        assertEquals(listOf("e1", "e2", "e3", "nx"), mapped.map { it.id })
    }

    @Test
    fun `mapEpisodes 标当前集`() {
        val mapped = mapEpisodes(
            listOf(ep("e1", "第一集", episodeNumber = 1), ep("e2", "第二集", episodeNumber = 2)),
            currentId = "e2",
        )
        assertFalse(mapped[0].current)
        assertTrue(mapped[1].current)
    }

    @Test
    fun `mapEpisodes 集号标签与集名`() {
        val mapped = mapEpisodes(
            listOf(
                ep("e1", "第一集名", episodeNumber = 1),
                ep("e2", "第 2 集", episodeNumber = 2),
                ep("e3", "   ", episodeNumber = 3),
                ep("e4", "  第四集名  ", episodeNumber = 4),
            ),
            currentId = "",
        )
        assertEquals("第 1 集", mapped[0].title)
        assertEquals("第一集名", mapped[0].name)
        // 集名与集号标签同串：不重复摆第二行。
        assertEquals("第 2 集", mapped[1].title)
        assertNull(mapped[1].name)
        // 空白集名：没有。
        assertEquals("第 3 集", mapped[2].title)
        assertNull(mapped[2].name)
        // 首尾空白剪掉。
        assertEquals("第 4 集", mapped[3].title)
        assertEquals("第四集名", mapped[3].name)
    }

    @Test
    fun `mapEpisodes 无集号的集按行序编号`() {
        val mapped = mapEpisodes(listOf(ep("v1", "视频", kind = "video")), currentId = "")
        // 过滤后只剩一条、下标 0：第 1 集。
        assertEquals("第 1 集", mapped[0].title)
    }

    @Test
    fun `mapEpisodes 剧照横版优先`() {
        val mapped = mapEpisodes(
            listOf(
                ep("e1", "第一集", episodeNumber = 1, posterPath = "p1", backdropPath = "b1"),
                ep("e2", "第二集", episodeNumber = 2, posterPath = "p2"),
            ),
            currentId = "",
        )
        assertEquals("b1", mapped[0].image)
        assertEquals("p2", mapped[1].image)
    }

    @Test
    fun `mapEpisodes 按条目 id 挂观看进度`() {
        val records = listOf(
            PlayRecord(
                itemId = "e2",
                title = "第二集",
                sourceId = "s1",
                positionSeconds = 50,
                durationSeconds = 100,
            ),
        )
        val mapped = mapEpisodes(
            listOf(ep("e1", "第一集", episodeNumber = 1), ep("e2", "第二集", episodeNumber = 2)),
            currentId = "e1",
            records = records,
        )
        // 精确匹配条目 id：e2 有记录（50/100），e1 没有。
        assertEquals(0f, mapped[0].progress)
        assertEquals(0.5f, mapped[1].progress)
    }

    @Test
    fun `mapEpisodes 无记录时进度为零`() {
        val mapped = mapEpisodes(
            listOf(ep("e1", "第一集", episodeNumber = 1)),
            currentId = "e1",
        )
        assertEquals(0f, mapped[0].progress)
    }

    // ------------------------------------------------------------ parseLiveHeaders

    @Test
    fun `parseLiveHeaders 解析 name-value 数组`() {
        val headers = parseLiveHeaders(
            """[{"name":"User-Agent","value":"TV"},{"name":"Referer","value":"https://a/b"}]""",
        )
        assertEquals(2, headers.size)
        assertEquals("User-Agent", headers[0].name)
        assertEquals("TV", headers[0].value)
        assertEquals("Referer", headers[1].name)
    }

    @Test
    fun `parseLiveHeaders 空输入与坏 JSON 都给空表`() {
        assertTrue(parseLiveHeaders(null).isEmpty())
        assertTrue(parseLiveHeaders("").isEmpty())
        assertTrue(parseLiveHeaders("not json").isEmpty())
        assertTrue(parseLiveHeaders("""{"name":"x"}""").isEmpty())
    }

    @Test
    fun `parseLiveHeaders 跳过无名条目`() {
        val headers = parseLiveHeaders(
            """[{"name":"","value":"x"},{"value":"y"},{"name":"K","value":"v"}]""",
        )
        assertEquals(1, headers.size)
        assertEquals("K", headers[0].name)
    }

    // ------------------------------------------------------------ episodeTopBarTitle

    @Test
    fun `episodeTopBarTitle 剧名加中文括号季集号加集名`() {
        assertEquals(
            "泪雨王国（第1季 第3集 决斗：复仇）",
            episodeTopBarTitle(
                seriesTitle = "泪雨王国",
                seasonNumber = 1,
                episodeNumber = 3,
                episodeName = "决斗：复仇",
                numLabel = "第 3 集",
                fallback = "旧案重提",
            ),
        )
    }

    @Test
    fun `episodeTopBarTitle 季集号阿拉伯数字不补零`() {
        assertEquals(
            "剧（第2季 第7集 名）",
            episodeTopBarTitle("剧", 2, 7, "名", null, "兜底"),
        )
        // 三位集号不截：第103集 原样摆。
        assertEquals(
            "剧（第1季 第103集 名）",
            episodeTopBarTitle("剧", 1, 103, "名", null, "兜底"),
        )
    }

    @Test
    fun `episodeTopBarTitle 集名缺失只摆剧名加季集号`() {
        assertEquals(
            "泪雨王国（第1季 第3集）",
            episodeTopBarTitle("泪雨王国", 1, 3, null, "第 3 集", "兜底"),
        )
        // 集名是刮削占位同样省。
        assertEquals(
            "泪雨王国（第1季 第3集）",
            episodeTopBarTitle("泪雨王国", 1, 3, "（未命名）", "第 3 集", "兜底"),
        )
    }

    @Test
    fun `episodeTopBarTitle 季号缺失省季 集号缺失省集`() {
        assertEquals(
            "泪雨王国（第3集 决斗：复仇）",
            episodeTopBarTitle("泪雨王国", null, 3, "决斗：复仇", null, "兜底"),
        )
        assertEquals(
            "泪雨王国（第1季 决斗：复仇）",
            episodeTopBarTitle("泪雨王国", 1, null, "决斗：复仇", null, "兜底"),
        )
        // 集号非正不摆第0集。
        assertEquals(
            "泪雨王国（第1季）",
            episodeTopBarTitle("泪雨王国", 1, 0, null, null, "兜底"),
        )
        // 第0季是有效特别篇，保留。
        assertEquals(
            "泪雨王国（第0季 第1集 特别篇）",
            episodeTopBarTitle("泪雨王国", 0, 1, "特别篇", null, "兜底"),
        )
        // 季集号全缺只剩集名：括号跟着剧名走，仍带括号。
        assertEquals(
            "泪雨王国（决斗：复仇）",
            episodeTopBarTitle("泪雨王国", null, null, "决斗：复仇", null, "兜底"),
        )
        // 括号内容全空（季集名全缺）：只摆剧名、不带空括号。
        assertEquals(
            "泪雨王国",
            episodeTopBarTitle("泪雨王国", null, null, null, null, "兜底"),
        )
    }

    @Test
    fun `episodeTopBarTitle 剧名缺失不带括号只摆季集号集名`() {
        assertEquals(
            "第1季 第3集 决斗：复仇",
            episodeTopBarTitle(null, 1, 3, "决斗：复仇", null, "兜底"),
        )
        // 剧名是刮削占位同样省、不带括号。
        assertEquals(
            "第1季 第3集 决斗：复仇",
            episodeTopBarTitle("（未命名）", 1, 3, "决斗：复仇", null, "兜底"),
        )
    }

    @Test
    fun `episodeTopBarTitle 集名剥剧名前缀与集号串`() {
        // 源把剧名当前缀重复摆进集名：剥掉后只剩真集名。
        assertEquals(
            "泪雨王国（第1季 第3集 决斗：复仇）",
            episodeTopBarTitle("泪雨王国", 1, 3, "泪雨王国 决斗：复仇", null, "兜底"),
        )
        // 集名就是集号标签串本身：不重复摆。
        assertEquals(
            "泪雨王国（第1季 第3集）",
            episodeTopBarTitle("泪雨王国", 1, 3, "第 3 集", "第 3 集", "兜底"),
        )
    }

    @Test
    fun `episodeTopBarTitle 什么都拼不出回退原标题链`() {
        assertEquals(
            "旧案重提",
            episodeTopBarTitle(null, null, null, null, null, "旧案重提"),
        )
        // 占位剧名 + 占位集名 + 无号：全省 → 回退。
        assertEquals(
            "旧案重提",
            episodeTopBarTitle("（未命名）", null, null, "(未知)", "第 3 集", "旧案重提"),
        )
    }
}
