package com.dvplayer.ui.phone.data

import com.dvplayer.core.MediaLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.BreakIterator

/**
 * 首页媒体库的排序 / 别名 / 可见性规则。
 *
 * 三端共用同一套语义（macOS、Windows 各有一份纯函数），这里把边界钉住：
 * 默认顺序、配置顺序、新库追加、已删除的库忽略、别名清洗、隐藏。
 */
class HomeLibraryConfigTest {

    private fun lib(id: String, title: String = id) =
        MediaLibrary(id = id, title = title, sourceId = "src")

    private fun resolve(
        libs: List<MediaLibrary>,
        entries: List<HomeLibraryEntry>,
    ) = HomeLibraryConfig.resolve(libs, entries) { "clean:$it" }

    @Test
    fun `没有配置时按服务器顺序且全部显示`() {
        val libs = listOf(lib("a", "电影"), lib("b", "国产动漫"))
        val resolved = resolve(libs, emptyList())
        assertEquals(listOf("a", "b"), resolved.map { it.library.id })
        assertEquals(listOf("clean:电影", "clean:国产动漫"), resolved.map { it.title })
        assertTrue(resolved.none { it.hidden })
    }

    @Test
    fun `配置顺序优先，别名不再走原名清洗`() {
        val libs = listOf(lib("a", "电影"), lib("b", "国产动漫"))
        val resolved = resolve(
            libs,
            listOf(HomeLibraryEntry("b", "番剧"), HomeLibraryEntry("a")),
        )
        assertEquals(listOf("b", "a"), resolved.map { it.library.id })
        assertEquals(listOf("番剧", "clean:电影"), resolved.map { it.title })
    }

    @Test
    fun `服务器新增的库追加到末尾并默认显示`() {
        val libs = listOf(lib("a"), lib("b"), lib("c"))
        val resolved = resolve(libs, listOf(HomeLibraryEntry("b", hidden = true)))
        assertEquals(listOf("b", "a", "c"), resolved.map { it.library.id })
        assertTrue(resolved.first { it.library.id == "b" }.hidden)
        assertFalse(resolved.first { it.library.id == "c" }.hidden)
    }

    @Test
    fun `配置里已删除的库被忽略，重复 id 只保留一条`() {
        val libs = listOf(lib("a"))
        val resolved = resolve(
            libs,
            listOf(
                HomeLibraryEntry("gone", "旧库"),
                HomeLibraryEntry("a", "第一"),
                HomeLibraryEntry("a", "第二"),
            ),
        )
        assertEquals(listOf("a"), resolved.map { it.library.id })
        assertEquals(listOf("第一"), resolved.map { it.title })
    }

    @Test
    fun `别名去首尾空白并限制长度`() {
        val libs = listOf(lib("a"))
        val long = "字".repeat(HomeLibraryConfig.MAX_ALIAS + 8)
        val resolved = resolve(libs, listOf(HomeLibraryEntry("a", "  $long  ")))
        assertEquals(HomeLibraryConfig.MAX_ALIAS, resolved.single().title.length)
        assertFalse(resolved.single().title.startsWith(" "))
    }

    @Test
    fun `空白别名回退到清洗后的原名`() {
        val libs = listOf(lib("a", "Movie.2024.1080p"))
        val resolved = resolve(libs, listOf(HomeLibraryEntry("a", "   ")))
        assertEquals("clean:Movie.2024.1080p", resolved.single().title)
    }

    @Test
    fun `空库列表解析为空`() {
        assertTrue(resolve(emptyList(), listOf(HomeLibraryEntry("a"))).isEmpty())
    }

    // —— S5：截断按字素簇，不切代理对（三端同口径）——

    @Test
    fun `ASCII 按个数截`() {
        assertEquals("a".repeat(24), "a".repeat(30).truncateToGraphemes(24))
        // 短于上限原样返回。
        assertEquals("abc", "abc".truncateToGraphemes(24))
        assertEquals("", "".truncateToGraphemes(24))
    }

    @Test
    fun `emoji 代理对不被切成半个`() {
        // 🎬 是增补平面字符（UTF-16 代理对）：按 UTF-16 码元 take(24)
        // 只能得到 12 个 emoji，还可能切出孤立代理对。
        val cut = "🎬".repeat(30).truncateToGraphemes(24)
        assertEquals(24, cut.unicodeScalarsSafeCount())
        assertEquals("🎬".repeat(24), cut)
        assertNoLoneSurrogates(cut)
    }

    @Test
    fun `旗帜与组合字符按整簇截`() {
        // 旗帜 = 两个区域指示符码位拼一个字形簇（4 个 UTF-16 码元）。
        val flag = "🇨🇳"
        val cutFlag = flag.repeat(30).truncateToGraphemes(24)
        assertEquals("🇨🇳".repeat(24), cutFlag)
        assertEquals(24 * 4, cutFlag.length)
        assertNoLoneSurrogates(cutFlag)

        // e + 组合音标：基字和音标不能拆开。
        val cutCombining = "e\u0301".repeat(30).truncateToGraphemes(24)
        assertEquals("e\u0301".repeat(24), cutCombining)
        assertEquals(48, cutCombining.length)
    }

    @Test
    fun `混合串截断边界完整`() {
        val mixed = "电影" + "🍿".repeat(20) + "abc"
        assertEquals("电影" + "🍿".repeat(20) + "ab", mixed.truncateToGraphemes(24))
    }

    private fun assertNoLoneSurrogates(s: String) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue("高代理位后面必须跟低代理位", i + 1 < s.length && Character.isLowSurrogate(s[i + 1]))
                i += 2
            } else {
                assertFalse("不能出现孤立的低代理位", Character.isLowSurrogate(c))
                i++
            }
        }
    }

    /** 用 BreakIterator 数一遍字素簇，断言截出来的正好是 max 个完整字形。 */
    private fun String.unicodeScalarsSafeCount(): Int {
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(this)
        var count = 0
        var boundary = iterator.next()
        if (boundary == 0) boundary = iterator.next() // 起点边界不算字形
        while (boundary != BreakIterator.DONE) {
            count++
            boundary = iterator.next()
        }
        return count
    }
}
