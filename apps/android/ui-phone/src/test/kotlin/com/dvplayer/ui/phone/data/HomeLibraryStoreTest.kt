package com.dvplayer.ui.phone.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首页库配置的写路径（[HomeLibraryStore]）：排序 / 隐藏 / 改名 / JSON 编解码。
 *
 * 与 macOS `HomeLibrariesTests`、Windows `DvPlayer.HomeLibraryTests` 对齐：
 * 规则函数三端各一份纯函数，这里钉住的是「改动即时保存」那条链路的边界。
 */
class HomeLibraryStoreTest {

    private fun list(vararg entries: HomeLibraryEntry) = entries.toMutableList()

    // —— move ——

    @Test
    fun `move 把库挪到目标位置`() {
        val entries = list(
            HomeLibraryEntry("a"), HomeLibraryEntry("b"), HomeLibraryEntry("c"),
        )
        val moved = HomeLibraryStore.move(entries, "c", "a")
        assertEquals(listOf("c", "a", "b"), moved?.map { it.id })
    }

    @Test
    fun `move 到自身或未知 id 不变化`() {
        val entries = list(HomeLibraryEntry("a"), HomeLibraryEntry("b"))
        assertNull(HomeLibraryStore.move(entries, "a", "a"))
        assertNull(HomeLibraryStore.move(entries, "a", "gone"))
        assertNull(HomeLibraryStore.move(entries, "gone", "b"))
    }

    // —— setHidden ——

    @Test
    fun `setHidden 切换状态`() {
        val entries = list(HomeLibraryEntry("a"), HomeLibraryEntry("b", hidden = true))
        val shown = HomeLibraryStore.setHidden(entries, "b", false)
        assertEquals(false, shown?.first { it.id == "b" }?.hidden)
        // 状态一样就不算改动（不写盘、不 bump revision）。注意上一个调用
        // 已经原地把 b 改成可见了，这里用新列表验「同状态」。
        assertNull(HomeLibraryStore.setHidden(list(HomeLibraryEntry("b", hidden = true)), "b", true))
        assertNull(HomeLibraryStore.setHidden(entries, "gone", true))
    }

    // —— rename ——

    @Test
    fun `rename 去空白并按字素簇截断`() {
        val entries = list(HomeLibraryEntry("a"))
        val renamed = HomeLibraryStore.rename(entries, "a", "  电影🎬  ")
        assertEquals("电影🎬", renamed?.single()?.alias)

        val long = "🎬".repeat(30)
        val cut = HomeLibraryStore.rename(entries, "a", long)
        assertEquals(HomeLibraryConfig.MAX_ALIAS, cut?.single()?.alias?.graphemeCount())
        assertEquals("🎬".repeat(HomeLibraryConfig.MAX_ALIAS), cut?.single()?.alias)

        // 空 = 恢复原名；和现值一样 = 不变化。
        assertEquals("", HomeLibraryStore.rename(entries, "a", "   ")?.single()?.alias)
        assertNull(HomeLibraryStore.rename(entries, "a", ""))
        assertNull(HomeLibraryStore.rename(entries, "gone", "新名字"))
    }

    // —— JSON 编解码 ——

    @Test
    fun `encode decode round-trip`() {
        val entries = listOf(
            HomeLibraryEntry("b", "番剧", hidden = true),
            HomeLibraryEntry("a"),
        )
        assertEquals(entries, HomeLibraryStore.decode(HomeLibraryStore.encode(entries)))
    }

    @Test
    fun `旧格式（org-json 时代写入的数据）仍可解出`() {
        val raw = """[{"id":"a","alias":"电影","hidden":true},{"id":"b"}]"""
        val decoded = HomeLibraryStore.decode(raw)
        assertEquals(HomeLibraryEntry("a", "电影", hidden = true), decoded[0])
        assertEquals(HomeLibraryEntry("b"), decoded[1])
    }

    @Test
    fun `损坏数据兜底为空列表`() {
        assertTrue(HomeLibraryStore.decode(null).isEmpty())
        assertTrue(HomeLibraryStore.decode("").isEmpty())
        assertTrue(HomeLibraryStore.decode("这不是 JSON").isEmpty())
        // 顶层不是数组（比如被写成了一个对象）也整份兜底。
        assertTrue(HomeLibraryStore.decode("""{"id":"a"}""").isEmpty())
    }

    @Test
    fun `单条损坏只丢那一条`() {
        val raw = """[{"id":"a","alias":"x"},{"oops":1},{"id":"b","hidden":true}]"""
        val decoded = HomeLibraryStore.decode(raw)
        assertEquals(listOf("a", "b"), decoded.map { it.id })
        // 缺 alias / hidden 字段的条目按默认值补齐。
        assertEquals("", decoded[1].alias)
        assertTrue(decoded[1].hidden)
    }

    @Test
    fun `空 id 条目被丢弃`() {
        val raw = """[{"id":"  ","alias":"x"},{"id":"a"}]"""
        assertEquals(listOf("a"), HomeLibraryStore.decode(raw).map { it.id })
    }

    private fun String.graphemeCount(): Int {
        val iterator = java.text.BreakIterator.getCharacterInstance()
        iterator.setText(this)
        var count = 0
        var boundary = iterator.next()
        // 与生产代码同款防御：首个边界依 JDK 实现可能是起点 0，不算字形。
        if (boundary == 0) boundary = iterator.next()
        while (boundary != java.text.BreakIterator.DONE) {
            count++
            boundary = iterator.next()
        }
        return count
    }
}
