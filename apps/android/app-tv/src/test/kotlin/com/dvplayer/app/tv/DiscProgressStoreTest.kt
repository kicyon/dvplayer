package com.dvplayer.app.tv

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 盘按标题进度存储单测：键设计（对齐桌面 LocalProgressStore 的
 * `iso:<盘名>:mpls<id>`）、读写往返、坏文件兼容。
 */
class DiscProgressStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(name: String = "disc-progress.json"): DiscProgressStore =
        DiscProgressStore(File(tmp.root, name))

    @Test
    fun `盘名口径对齐桌面 deviceName`() {
        // 文件去扩展名（X.iso → X）。
        assertEquals("TESTDISC", DiscProgressStore.discName("/a/b/TESTDISC.iso", false))
        // 无扩展名文件原样。
        assertEquals("README", DiscProgressStore.discName("/a/README", false))
        // 目录取目录名。
        assertEquals("MOVIE", DiscProgressStore.discName("/a/MOVIE", true))
        // BDMV 目录取上一级（<根>/BDMV 与 <根> 同一张盘）。
        assertEquals("MOVIE", DiscProgressStore.discName("/a/MOVIE/BDMV", true))
        assertEquals("movie", DiscProgressStore.discName("/a/movie/bdmv/", true))
        // 顶层 BDMV（没有上一级）原样。
        assertEquals("BDMV", DiscProgressStore.discName("/BDMV", true))
    }

    @Test
    fun `键格式对齐桌面 iso 盘名 mpls id`() {
        assertEquals("iso:TESTDISC:mpls3", DiscProgressStore.titleKey("TESTDISC", 3))
        assertEquals("iso:TESTDISC:main", DiscProgressStore.mainKey("TESTDISC"))
    }

    @Test
    fun `读写往返与同键覆盖`() {
        val s = store()
        assertNull(s.get("iso:TESTDISC:main"))
        s.save("iso:TESTDISC:main", 1_745_000, 5_316_000)
        s.save("iso:TESTDISC:mpls0", 60_000, 300_000)
        assertArrayEquals(longArrayOf(1_745_000, 5_316_000), s.get("iso:TESTDISC:main"))
        assertArrayEquals(longArrayOf(60_000, 300_000), s.get("iso:TESTDISC:mpls0"))
        // 同键覆盖（续播点随播放前进）。
        s.save("iso:TESTDISC:main", 2_000_000, 5_316_000)
        assertArrayEquals(longArrayOf(2_000_000, 5_316_000), s.get("iso:TESTDISC:main"))
        assertNull(s.get("iso:OTHER:main"))
    }

    @Test
    fun `盘名含特殊字符往返`() {
        val s = store()
        val key = DiscProgressStore.titleKey("My \"Disc\" 2", 1)
        s.save(key, 10, 20)
        assertArrayEquals(longArrayOf(10, 20), s.get(key))
    }

    @Test
    fun `坏文件空文件不炸`() {
        // 缺文件。
        assertNull(store("missing.json").get("x"))
        // 空文件 / 半截 JSON / 非 JSON。
        tmp.newFile("empty.json").writeText("")
        assertNull(store("empty.json").get("x"))
        tmp.newFile("broken.json").writeText("""{"iso:A:main": [12, """)
        assertNull(store("broken.json").get("x"))
        tmp.newFile("garbage.json").writeText("not json at all")
        assertNull(store("garbage.json").get("x"))
    }

    @Test
    fun `落盘是合法扁平 JSON`() {
        val s = store()
        s.save("iso:A:main", 1, 2)
        s.save("iso:A:mpls0", 3, 4)
        val text = File(tmp.root, "disc-progress.json").readText()
        // 扁平两元组数组形态，键与数值都在。
        assertEquals(
            """{
  "iso:A:main": [1, 2],
  "iso:A:mpls0": [3, 4]
}
""",
            text,
        )
    }
}