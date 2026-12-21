package com.dvplayer.ui.tv

import com.dvplayer.core.MediaItem
import com.dvplayer.data.SearchScopePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 搜索首字母直筛纯逻辑单测：汉字→首字母映射（多音字取第一读音）、
 * 标题→首字母串、子序列匹配、双通道合并去重、缓存键。
 *
 * 词典口径与 [TvPinyinInputTest] 同源（[PinyinIndex.BUILTIN]）；
 * 断言值按内置词典实际数据钉死（琅=lang 琊=ya 榜=bang 战=zhan 狼=lang
 * 流=liu 浪=lang 地=de 球=qiu 沙=sha 丘=qiu）。
 */
class TvPinyinInitialsTest {

    private val charInitials = buildCharInitials(PinyinIndex.BUILTIN)

    private fun item(id: String, title: String) = MediaItem(
        id = id,
        title = title,
        kind = "movie",
        sourceId = "s1",
    )

    // ------------------------------------------------------------ 汉字→首字母映射

    @Test
    fun `常用汉字映射到音节首字母`() {
        assertEquals('z', charInitials['张'])
        assertEquals('l', charInitials['狼'])
        assertEquals('b', charInitials['榜'])
        assertEquals('s', charInitials['沙'])
        assertEquals('y', charInitials['琊'])
    }

    @Test
    fun `多音字取词典第一读音`() {
        // 地（de/di）、长（chang/zhang）等多音字：映射值必须来自单字表里
        // 该字第一次出现的音节（频率序兜底），不断言具体读音随词典变。
        for (ch in "地长张狼") {
            val initial = charInitials[ch]
            assertTrue("常用字应在映射里：$ch", initial != null)
            assertTrue(
                "首字母必须来自单字表真实音节：$ch",
                PinyinIndex.BUILTIN.singleChars.any { (syllable, chars) ->
                    syllable.startsWith(initial.toString()) && chars.contains(ch)
                },
            )
        }
        // 地 的第一读音是 de（地→d 而不是 di 的例外也照取第一读音口径）。
        assertEquals('d', charInitials['地'])
    }

    @Test
    fun `未收录汉字不进映射`() {
        // 精选词典不追全量：生僻字 / 地名用字不在表里就不进映射，
        // 由 titleInitials 跳过（覆盖局限，见 TvPinyinInitials 类注释）。
        assertNull(charInitials['囧'])
        assertNull(charInitials['㐄'])
    }

    // ------------------------------------------------------------ 标题→首字母串

    @Test
    fun `中文标题逐字取首字母`() {
        assertEquals("lyb", titleInitials("琅琊榜", charInitials))
        assertEquals("zl", titleInitials("战狼", charInitials))
        assertEquals("lldq", titleInitials("流浪地球", charInitials))
        assertEquals("sq", titleInitials("沙丘", charInitials))
    }

    @Test
    fun `未收录汉字被跳过不影响其余字`() {
        // 「囧」不在词典：战狼囧 → zl（囧掉串），其余字照常。
        assertEquals("zl", titleInitials("战狼囧", charInitials))
        assertEquals("lyb2", titleInitials("琅琊榜2", charInitials))
    }

    @Test
    fun `英文数字保留小写标点空白跳过`() {
        assertEquals("inception", titleInitials("Inception", charInitials))
        assertEquals("avengers4", titleInitials("Avengers: 4", charInitials))
        assertEquals("bb", titleInitials("B-B", charInitials))
    }

    @Test
    fun `混合标题按字符序拼接`() {
        assertEquals("sq2", titleInitials("沙丘2", charInitials))
        assertEquals("", titleInitials("", charInitials))
        assertEquals("", titleInitials("！@# ", charInitials))
    }

    // ------------------------------------------------------------ 查询合法性

    @Test
    fun `首字母查询判定`() {
        assertTrue(isInitialQuery("l"))
        assertTrue(isInitialQuery("lyb"))
        assertTrue(isInitialQuery("LYB"))
        assertTrue(isInitialQuery(" lyb "))
        assertFalse("空查询不做本地过滤", isInitialQuery(""))
        assertFalse("空白不做本地过滤", isInitialQuery("   "))
        assertFalse("含汉字交服务端 / 拼音键盘", isInitialQuery("琅琊"))
        assertFalse("含数字不做首字母匹配", isInitialQuery("l2"))
        assertFalse("含标点不做首字母匹配", isInitialQuery("l-y"))
    }

    // ------------------------------------------------------------ 子序列匹配

    @Test
    fun `子序列匹配按序不要求连续`() {
        assertTrue(matchesInitials("lyb", "lyb"))
        assertTrue(matchesInitials("lyb", "l"))
        assertTrue(matchesInitials("lyb", "yb"))
        assertTrue(matchesInitials("lyb", "lb"))
        assertTrue("全拼串也按子序列", matchesInitials("langyabang", "lyb"))
        assertFalse("顺序不对不命中", matchesInitials("lyb", "byl"))
        assertFalse("缺字母不命中", matchesInitials("lb", "lyb"))
        assertFalse("空查询恒不命中", matchesInitials("lyb", ""))
        assertFalse("空首字母串不命中", matchesInitials("", "l"))
    }

    @Test
    fun `匹配大小写不敏感`() {
        assertTrue(matchesInitials("lyb", "LYB"))
        assertTrue(matchesInitials("LYB", "lyb"))
    }

    // ------------------------------------------------------------ 本地过滤

    @Test
    fun `过滤保持原顺序且非首字母查询返回空`() {
        val items = listOf(
            item("1", "琅琊榜"),
            item("2", "流浪地球"),
            item("3", "战狼"),
            item("4", "Inception"),
        )
        val hit = filterByInitials(items, "l", charInitials)
        assertEquals(listOf("1", "2", "3"), hit.map { it.id })
        assertEquals(
            "精确首字母拼写收敛到单条",
            listOf("1"),
            filterByInitials(items, "lyb", charInitials).map { it.id },
        )
        assertEquals(
            "英文标题同样可首字母命中",
            listOf("4"),
            filterByInitials(items, "inc", charInitials).map { it.id },
        )
        assertEquals("汉字查询不做本地过滤", emptyList<MediaItem>(), filterByInitials(items, "狼", charInitials))
    }

    // ------------------------------------------------------------ 双通道合并

    @Test
    fun `合并本地在前服务端补充且按 id 去重`() {
        val local = listOf(item("a", "琅琊榜"), item("b", "流浪地球"))
        val server = listOf(item("b", "流浪地球"), item("c", "沙丘"), item("a", "琅琊榜"))
        val merged = mergeSearchResults(local, server)
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        assertEquals("合并结果不得有重复条目", merged.size, merged.map { it.id }.distinct().size)
    }

    @Test
    fun `一路为空时合并退化为另一路`() {
        val server = listOf(item("c", "沙丘"))
        assertEquals(server, mergeSearchResults(emptyList(), server))
        val local = listOf(item("a", "琅琊榜"))
        assertEquals(local, mergeSearchResults(local, emptyList()))
        assertEquals(emptyList<MediaItem>(), mergeSearchResults(emptyList(), emptyList()))
    }

    // ------------------------------------------------------------ 缓存键

    @Test
    fun `缓存键随范围变化且顺序无关`() {
        val planA = SearchScopePlan(sources = listOf("s1", "s2"), libraries = listOf("l1"))
        val planB = SearchScopePlan(sources = listOf("s2", "s1"), libraries = listOf("l1"))
        val planC = SearchScopePlan(sources = listOf("s1"), libraries = listOf("l1"))
        val planD = SearchScopePlan()
        assertEquals("同范围同键（成员顺序无关）", initialIndexKey(planA), initialIndexKey(planB))
        assertFalse("范围变则键变", initialIndexKey(planA) == initialIndexKey(planC))
        assertFalse("全部范围与单源范围键不同", initialIndexKey(planA) == initialIndexKey(planD))
    }

    @Test
    fun `缓存读写与清空`() {
        TvInitialIndexCache.clear()
        assertNull(TvInitialIndexCache.get("k1"))
        val items = listOf(item("a", "琅琊榜"))
        TvInitialIndexCache.put("k1", items)
        assertEquals(items, TvInitialIndexCache.get("k1"))
        TvInitialIndexCache.clear()
        assertNull(TvInitialIndexCache.get("k1"))
    }
}