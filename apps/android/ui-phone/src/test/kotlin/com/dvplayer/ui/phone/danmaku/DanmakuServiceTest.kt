package com.dvplayer.ui.phone.danmaku

import com.dvplayer.core.DanmakuSettings
import com.dvplayer.core.DanmakuSource
import com.dvplayer.ui.phone.cast.TinyHttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自定义源 URL 拼接与签名头：用本地 mock HTTP，不碰外网。 */
class DanmakuServiceTest {

    private val emptySearch = """{"animes":[]}"""

    @Test
    fun `自定义源 token 路径保留且不带签名头`() = runBlocking {
        var seenPath = ""
        var seenHeaders = emptyMap<String, String>()
        val server = TinyHttpServer { _, path, headers, _ ->
            seenPath = path
            seenHeaders = headers
            TinyHttpServer.Reply(200, body = emptySearch.toByteArray())
        }
        server.start()
        try {
            val custom = DanmakuSource("自建", server.baseUrl + "/TOKEN")
            val settings = DanmakuSettings(
                enabled = true,
                customSources = listOf(custom),
                sourceUrl = custom.url,
            )
            val results = DanmakuService(settings.activeSourceUrl)
                .search("某剧", 1, null, settings, "", "")
            assertTrue(results.isEmpty())
            assertEquals("/TOKEN/api/v2/search/episodes", seenPath)
            assertFalse(seenHeaders.containsKey("x-appid"))
            assertFalse(seenHeaders.containsKey("x-timestamp"))
            assertFalse(seenHeaders.containsKey("x-signature"))
            assertEquals("application/json", seenHeaders["accept"])
            assertEquals("DVPlayer/1.0", seenHeaders["user-agent"])
        } finally {
            server.close()
        }
    }

    @Test
    fun `自定义源末尾斜杠也拼在 token 之后`() = runBlocking {
        var seenPath = ""
        val server = TinyHttpServer { _, path, _, _ ->
            seenPath = path
            TinyHttpServer.Reply(200, body = emptySearch.toByteArray())
        }
        server.start()
        try {
            val custom = DanmakuSource("自建", server.baseUrl + "/TOKEN/")
            val settings = DanmakuSettings(
                enabled = true,
                customSources = listOf(custom),
                sourceUrl = custom.url,
            )
            DanmakuService(settings.activeSourceUrl).search("某剧", 1, null, settings, "", "")
            assertEquals("/TOKEN/api/v2/search/episodes", seenPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `内置源有凭据时发送签名头`() = runBlocking {
        var seenHeaders = emptyMap<String, String>()
        val server = TinyHttpServer { _, _, headers, _ ->
            seenHeaders = headers
            TinyHttpServer.Reply(200, body = emptySearch.toByteArray())
        }
        server.start()
        try {
            val settings = DanmakuSettings(enabled = true)
            DanmakuService(server.baseUrl).search("某剧", 1, null, settings, "app", "secret")
            assertEquals("app", seenHeaders["x-appid"])
            assertTrue(seenHeaders.containsKey("x-timestamp"))
            assertTrue(seenHeaders.containsKey("x-signature"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `ping 大响应不判失败`() = runBlocking {
        // ping 只取响应码、不读响应体：超过旧 64KB 读取上限的健康源
        // 不能被误判为失败（修复前 readLimited 超限抛异常 → 显示检测失败）。
        val big = ByteArray(100 * 1024) { 'x'.code.toByte() }
        val server = TinyHttpServer { _, _, _, _ ->
            TinyHttpServer.Reply(200, body = big)
        }
        server.start()
        try {
            val result = DanmakuService(server.baseUrl).ping(server.baseUrl)
            assertTrue(result.isSuccess)
            assertEquals(200, result.getOrNull())
        } finally {
            server.close()
        }
    }
}
