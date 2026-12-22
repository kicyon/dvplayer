package com.dvplayer.ui.tv

import com.dvplayer.core.SourceConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源管理弹层组状态机的单测：类型弹层 / 表单 / 动作菜单 / 删除确认
 * 四件事的开关与互斥——开一个弹层时旧的互斥项要清掉，closeAll 全清。
 */
class TvSourceManagerTest {

    private val cfg = SourceConfig(id = "s1", name = "影片库", kind = "local", base = "/movies")
    private val other = SourceConfig(id = "s2", name = "剧集库", kind = "local", base = "/tv")

    @Test
    fun `初始全关`() {
        val m = TvSourceManager()
        assertFalse(m.kindPicker)
        assertNull(m.form)
        assertNull(m.actionsFor)
        assertNull(m.deleteTarget)
    }

    @Test
    fun `openAdd 只开类型弹层`() {
        val m = TvSourceManager()
        m.openAdd()
        assertTrue(m.kindPicker)
        assertNull(m.form)
    }

    @Test
    fun `openEdit 开表单并清动作菜单`() {
        val m = TvSourceManager().apply { openActions(cfg) }
        m.openEdit(cfg)
        assertNull("编辑时动作菜单必须收掉", m.actionsFor)
        assertEquals(cfg, m.form?.initial)
        assertNull("编辑进入的表单不预设类型", m.form?.presetKind)
        assertNull(m.custom)
    }

    @Test
    fun `openEdit 自定义源走独立管理弹层`() {
        val custom = SourceConfig(id = "c1", name = "自定义", kind = "custom", base = "cs-1234")
        val m = TvSourceManager().apply { openActions(custom) }
        m.openEdit(custom)
        assertNull(m.actionsFor)
        assertNull("自定义源不能进普通服务器表单", m.form)
        assertEquals(custom, m.custom?.initial)
    }

    @Test
    fun `openActions 只挂动作目标`() {
        val m = TvSourceManager()
        m.openActions(cfg)
        assertSame(cfg, m.actionsFor)
        assertNull(m.form)
        assertNull(m.deleteTarget)
    }

    @Test
    fun `openDelete 开删除确认并清动作菜单`() {
        val m = TvSourceManager().apply { openActions(cfg) }
        m.openDelete(other)
        assertNull("删除确认弹出时动作菜单必须收掉", m.actionsFor)
        assertSame(other, m.deleteTarget)
        assertNull(m.form)
    }

    @Test
    fun `closeAll 全清`() {
        val m = TvSourceManager().apply {
            openAdd()
            openActions(cfg)
            openDelete(other)
        }
        m.closeAll()
        assertFalse(m.kindPicker)
        assertNull(m.form)
        assertNull(m.actionsFor)
        assertNull(m.deleteTarget)
    }

    @Test
    fun `openLive 切到直播库目标并清掉动作菜单`() {
        val custom = SourceConfig(id = "c1", name = "自定义", kind = "custom", base = "cs-1234")
        val m = TvSourceManager().apply { openActions(custom) }
        val target = TvLiveTarget(sourceId = "c1", libraryId = "l-1", title = "直播")
        m.openLive(target)
        assertNull(m.actionsFor)
        assertSame(target, m.live)
        m.closeAll()
        assertNull(m.live)
    }
}
