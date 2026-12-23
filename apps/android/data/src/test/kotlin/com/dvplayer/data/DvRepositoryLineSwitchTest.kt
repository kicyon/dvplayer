package com.dvplayer.data

import android.content.Context
import com.dvplayer.core.SourceConfig
import com.dvplayer.core.SourceConnection
import com.dvplayer.core.config.SourceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 线路手动切换的持久化与隔离语义。
 *
 * 钉住两条断言：
 * 1. **选线 → 重开显示已选**：[DvRepository.switchLine] 把选中的线路写进 `base`
 *    并标记 [SourceConfig.linePinned]；重新读存储（对话框重开 / 冷启动回读
 *    走的就是同一条 `SourceStore.load()`）拿到的 `base` 就是已选线路——
 *    线路对话框的「当前线路」打勾由核心按 `url == base` 给出（core/media
 *    lines.rs 的 inspect 已有 Rust 测试钉住），所以 base 对 = 回显对。
 *    切线后的重连若因所选线路连不上而回退到备用线路，[DvRepository.adoptActiveLines]
 *    不得把 `base` 盖回去（手动选择优先）；从未手动选过的源照旧采纳自动回退。
 * 2. **A 源选线不影响 B 源**：切换只动命中的那一条，内存与落盘都不碰别的源。
 *
 * 存储是 SharedPreferences + JSON，用 Robolectric 的真实现；源一律用
 * 参与多线路的 HTTP 类型（emby）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DvRepositoryLineSwitchTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    private fun server(id: String, base: String, vararg lines: String) = SourceConfig(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        base = base,
        lines = lines.toList(),
    )

    private val l1 = "http://10.0.0.11:8096"
    private val l2 = "https://media.example.com"
    private val l3 = "http://10.0.0.13:8096"

    /** 落盘的那份配置；「重开回读」与冷启动读的是同一份。 */
    private fun stored(id: String): SourceConfig? =
        SourceStore(context).load().firstOrNull { it.id == id }

    private fun conn(id: String, ok: Boolean, base: String?) = SourceConnection(
        id = id,
        name = id.uppercase(),
        kind = "emby",
        ok = ok,
        base = base,
    )

    @Before
    fun clearStore() {
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    private fun repoWith(vararg sources: SourceConfig): DvRepository {
        val repo = DvRepository(context)
        sources.forEach { repo.addSource(it) }
        return repo
    }

    @Test
    fun `switched line is persisted and read back as the current one`() {
        val repo = repoWith(server("a", l1, l2, l3))

        assertTrue(repo.switchLine("a", l2))

        // 内存里的配置：选中的当 base，其余按原顺序留作备用。
        val inMemory = repo.configs.first { it.id == "a" }
        assertEquals(l2, inMemory.base)
        assertEquals(listOf(l2, l1, l3), inMemory.allLines)
        assertTrue("手动选线必须标记 linePinned", inMemory.linePinned)

        // 重开回读：新开一个 store（等价于对话框重开 / 冷启动）读到的就是已选线路。
        val persisted = stored("a")!!
        assertEquals(l2, persisted.base)
        assertTrue(persisted.linePinned)
        // 对话框打勾口径（核心 inspect 按 url == base）：已选线路会被标为当前。
        assertTrue(persisted.base in persisted.allLines)
    }

    @Test
    fun `fallback after a manual switch does not overwrite the chosen line`() {
        val repo = repoWith(server("a", l1, l2, l3))
        assertTrue(repo.switchLine("a", l2))

        // 模拟切线后的重连：选中的 l2 连不上，核心回退到 l1 连上并回报 base=l1。
        // 旧行为会把 base 盖回 l1（重开对话框就看不到已选线路）；钉住不盖。
        repo.adoptActiveLines(
            listOf(conn("a", ok = true, base = l1)),
            attemptedBase = mapOf("a" to l2),
        )

        assertEquals("手动选择的线路不得被自动回退盖掉", l2, repo.configs.first { it.id == "a" }.base)
        assertEquals(l2, stored("a")!!.base)
    }

    @Test
    fun `automatic fallback is still adopted when the user never chose a line`() {
        val repo = repoWith(server("a", l1, l2, l3))
        assertFalse("初始配置没有手动选线标记", repo.configs.first { it.id == "a" }.linePinned)

        // 没手动选过的源：核心自动回退到哪条就采纳哪条（原有「下次先试它」能力保留）。
        repo.adoptActiveLines(
            listOf(conn("a", ok = true, base = l3)),
            attemptedBase = mapOf("a" to l1),
        )

        assertEquals(l3, repo.configs.first { it.id == "a" }.base)
        assertEquals(l3, stored("a")!!.base)
        assertFalse("自动采纳不产生手动选线标记", stored("a")!!.linePinned)
    }

    @Test
    fun `adoption still skips rounds where the base changed mid-flight`() {
        val repo = repoWith(server("a", l1, l2, l3))

        // 连接轮开始时 base=l1；轮内用户编辑了源（base 变成 l2，未选线、无标记）：
        // 旧轮的 attemptedBase=l1 与当前 base 不一致，结果不写回（原有守卫保留）。
        repo.addSource(server("a", l2, l1, l3))
        repo.adoptActiveLines(
            listOf(conn("a", ok = true, base = l3)),
            attemptedBase = mapOf("a" to l1),
        )
        assertEquals(l2, repo.configs.first { it.id == "a" }.base)
        assertEquals(l2, stored("a")!!.base)
    }

    @Test
    fun `switching one source leaves the other untouched`() {
        val repo = repoWith(
            server("a", l1, l2, l3),
            server("b", l1, l2),
        )

        assertTrue(repo.switchLine("a", l2))

        // A 源：已切到 l2。
        assertEquals(l2, repo.configs.first { it.id == "a" }.base)
        // B 源：内存与落盘都原样——base / lines / 标记都不被 A 的选择牵动。
        val b = repo.configs.first { it.id == "b" }
        assertEquals(l1, b.base)
        assertEquals(listOf(l2), b.lines)
        assertFalse(b.linePinned)
        val storedB = stored("b")!!
        assertEquals(l1, storedB.base)
        assertEquals(listOf(l2), storedB.lines)
        assertFalse(storedB.linePinned)
        // A 的切换没有把 B 挤出存储。
        assertEquals(listOf("a", "b"), SourceStore(context).load().map { it.id })
    }

    @Test
    fun `switchLine rejects invalid targets without writing`() {
        val repo = repoWith(server("a", l1, l2))
        repo.addSource(SourceConfig(id = "local-1", name = "本地", kind = "local", base = "/mnt/x"))
        val before = storedJson()

        assertFalse("不存在的源", repo.switchLine("ghost", l2))
        assertFalse("和当前线路一样", repo.switchLine("a", l1))
        assertFalse("不在候选里", repo.switchLine("a", "http://10.9.9.9:8096"))
        assertFalse("本地目录不参与多线路", repo.switchLine("local-1", l2))

        assertEquals(before, storedJson())
    }

    private fun storedJson(): String? =
        context.getSharedPreferences("dv_sources", Context.MODE_PRIVATE)
            .getString("sources_json", null)
}
