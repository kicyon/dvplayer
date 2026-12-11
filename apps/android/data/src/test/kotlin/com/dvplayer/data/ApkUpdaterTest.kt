package com.dvplayer.data

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 下载落盘与缓存清理——出错会「装半个包」或「误删旧包」的地方，用临时目录
 * 直接测，不需要设备。
 */
class ApkUpdaterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `大小一致才落盘`() {
        val bytes = ByteArray(16) { it.toByte() }
        val temp = tmp.newFile("a.apk.part").apply { writeBytes(bytes) }
        val target = File(tmp.root, "a.apk")

        ApkUpdater.commitDownload(temp, target, bytes.size.toLong())

        assertTrue(target.isFile)
        assertFalse(temp.exists())
        assertEquals(bytes.size.toLong(), target.length())
        assertArrayEquals(bytes, target.readBytes())
    }

    @Test
    fun `大小不符不落盘`() {
        val temp = tmp.newFile("a.apk.part").apply { writeBytes(ByteArray(10)) }
        val target = File(tmp.root, "a.apk")

        var failed = false
        try {
            ApkUpdater.commitDownload(temp, target, 11)
        } catch (expected: IOException) {
            failed = true
        }
        assertTrue("大小不符应当报错", failed)
        assertFalse("报错后不能留下半个包", target.exists())
    }

    @Test
    fun `空文件不落盘`() {
        val temp = tmp.newFile("a.apk.part")
        val target = File(tmp.root, "a.apk")

        var failed = false
        try {
            // 0 表示大小未知（不校验），空文件仍要拦下来。
            ApkUpdater.commitDownload(temp, target, 0)
        } catch (expected: IOException) {
            failed = true
        }
        assertTrue(failed)
        assertFalse(target.exists())
    }

    @Test
    fun `prune 只留当前版本与未下完的 part`() {
        val dir = tmp.newFolder()
        val keep = File(dir, "DVPlayer-Phone-0.1.2-arm64.apk").apply { writeText("apk") }
        val part = File(dir, "DVPlayer-Phone-0.1.2-arm64.apk.part").apply { writeText("part") }
        val old = File(dir, "DVPlayer-Phone-0.1.1.apk").apply { writeText("old") }
        // 0.1.10 以前会被 contains(0.1.1) 误判成新版保留下来。
        val older = File(dir, "DVPlayer-Phone-0.1.10-arm64.apk").apply { writeText("older") }

        ApkUpdater.pruneFolder(dir, keep.name)

        assertTrue(keep.exists())
        assertTrue(part.exists())
        assertFalse(old.exists())
        assertFalse(older.exists())
    }

    @Test
    fun `prune 没有要保留的版本时清空`() {
        val dir = tmp.newFolder()
        val a = File(dir, "a.apk").apply { writeText("a") }
        val b = File(dir, "b.apk.part").apply { writeText("b") }

        ApkUpdater.pruneFolder(dir, null)

        assertFalse(a.exists())
        assertFalse(b.exists())
    }
}
