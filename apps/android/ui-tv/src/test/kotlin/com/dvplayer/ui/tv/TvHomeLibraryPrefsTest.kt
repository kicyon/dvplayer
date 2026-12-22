package com.dvplayer.ui.tv

import com.dvplayer.core.CatalogLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TV 首页媒体库显示偏好（[TvHomeLibraryPrefs]）的口径测试：与手机侧
 * HomeLibraryConfig / HomeLibraryPrefs 同规则——配置顺序、新库追加、
 * 消失 id 忽略、别名清洗（trim + 字素截断）、隐藏与恢复默认。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class TvHomeLibraryPrefsTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun lib(id: Long, name: String = "库$id") =
        CatalogLibrary(id = id, name = name)

    private val libs = listOf(lib(1, "甲库"), lib(2, "乙库"), lib(3, "丙库"))

    @Before
    fun setUp() {
        clearTvTestState(context)
    }

    private fun prefs() = TvHomeLibraryPrefs(context)

    @Test
    fun `resolve follows server order when no config exists`() {
        val items = prefs().resolve(libs)
        assertEquals(listOf(1L, 2L, 3L), items.map { it.lib.id })
        assertEquals(listOf("甲库", "乙库", "丙库"), items.map { it.title })
        assertTrue(items.none { it.hidden })
    }

    @Test
    fun `move reorders the row`() {
        val prefs = prefs()
        prefs.move(libs, 3, 1)
        assertEquals(listOf(3L, 1L, 2L), prefs.resolve(libs).map { it.lib.id })
        // 同 id 移动无操作（revision 不动，省一次重渲染）。
        val before = prefs.revision
        prefs.move(libs, 1, 1)
        assertEquals(before, prefs.revision)
    }

    @Test
    fun `hidden stays off resolve visible list but keeps the entry`() {
        val prefs = prefs()
        prefs.setHidden(libs, 2, true)
        val items = prefs.resolve(libs)
        assertEquals(listOf(false, true, false), items.map { it.hidden })
        // 重复设同值无操作。
        val before = prefs.revision
        prefs.setHidden(libs, 2, true)
        assertEquals(before, prefs.revision)
    }

    @Test
    fun `rename trims, truncates and restores with blank`() {
        val prefs = prefs()
        prefs.rename(libs, 1, "  我的库  ")
        assertEquals("我的库", prefs.resolve(libs).first { it.lib.id == 1L }.title)
        // 超长别名按字素簇截断到 24。
        prefs.rename(libs, 1, "库".repeat(30))
        assertEquals(24, prefs.resolve(libs).first { it.lib.id == 1L }.alias.length)
        // 空串 = 恢复服务器原名。
        prefs.rename(libs, 1, "   ")
        val restored = prefs.resolve(libs).first { it.lib.id == 1L }
        assertEquals("甲库", restored.title)
        assertEquals("", restored.alias)
    }

    @Test
    fun `reset restores order, names and visibility`() {
        val prefs = prefs()
        prefs.move(libs, 3, 1)
        prefs.rename(libs, 2, "改过名")
        prefs.setHidden(libs, 1, true)
        prefs.reset()
        val items = prefs.resolve(libs)
        assertEquals(listOf(1L, 2L, 3L), items.map { it.lib.id })
        assertEquals(listOf("甲库", "乙库", "丙库"), items.map { it.title })
        assertTrue(items.none { it.hidden })
    }

    @Test
    fun `normalize keeps config order, appends new libs and drops gone ids`() {
        val prefs = prefs()
        // 先按 [3, 1] 排序落配置，再隐藏 3。
        prefs.move(libs, 1, 3)
        prefs.move(libs, 2, 3)
        prefs.setHidden(libs, 3, true)
        // 服务器列表变了：新库 4 出现、库 2 消失。
        val next = listOf(lib(3), lib(4, "丁库"), lib(1))
        val items = prefs.resolve(next)
        // 配置里还活着的按配置序在前（3 带隐藏标记、2 消失被丢），
        // 新库 4 追加到末尾并默认显示。
        assertEquals(listOf(3L, 1L, 4L), items.map { it.lib.id })
        assertEquals(true, items.first { it.lib.id == 3L }.hidden)
        assertEquals(false, items.first { it.lib.id == 4L }.hidden)
    }

    @Test
    fun `corrupt config entry is dropped without taking the rest`() {
        val prefs = prefs()
        prefs.rename(libs, 2, "乙改名")
        // 手工写一条缺 id 的坏条目：单条解码失败只丢那一条，不连坐整份。
        context.getSharedPreferences("dv_tv_home", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("libraries", """[{"id":2,"alias":"乙改名"},{"alias":"没id"}]""")
            .commit()
        val fresh = TvHomeLibraryPrefs(context)
        val items = fresh.resolve(libs)
        // 好条目保留（含别名、排配置位），坏条目丢弃，其余服务器库追加到末尾。
        assertEquals(listOf(2L, 1L, 3L), items.map { it.lib.id })
        assertEquals("乙改名", items.first { it.lib.id == 2L }.title)
    }

    @Test
    fun `truncateToGraphemes keeps surrogate pairs whole`() {
        // 区域指示符旗（🇨🇳，两个 RI 代理对）按一个字素簇计：截断不切成半面旗。
        val flagged = "🇨🇳".repeat(30)
        val cut = flagged.truncateToGraphemes(5)
        assertEquals(20, cut.length) // 5 面旗 × 4 码元
        // 普通 ASCII / 汉字按字素截。
        assertEquals("abc", "abcdef".truncateToGraphemes(3))
        assertEquals("一二三", "一二三四五".truncateToGraphemes(3))
        // 不超时原样返回。
        assertEquals("短", "短".truncateToGraphemes(24))
        assertEquals("", "".truncateToGraphemes(5))
    }

    @Test
    fun `revision drives recomposition signals`() {
        val prefs = prefs()
        val before = prefs.revision
        prefs.rename(libs, 1, "别名")
        assertTrue(prefs.revision > before)
        assertFalse(prefs.entries().isEmpty())
    }
}