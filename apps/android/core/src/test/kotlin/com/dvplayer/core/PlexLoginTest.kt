package com.dvplayer.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plex 登录的 DTO 解析。
 *
 * 这些结构直接对应核心 `dv_plex_login_*` 的 JSON；字段名对不上就会让登录界面
 * 拿不到服务器，所以按核心实际输出逐条钉住。
 */
class PlexLoginTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    @Test
    fun `start reply decodes session and url`() {
        val text = """{"ok":true,"data":{"session":"plex-1","authUrl":"https://app.plex.tv/auth#?code=x","pollAfterMs":2000}}"""
        val envelope = json.decodeFromString(PlexEnvelopeTest.serializer(), text)
        assertTrue(envelope.ok)
        assertEquals("plex-1", envelope.data?.session)
        assertTrue(envelope.data?.authUrl?.startsWith("https://app.plex.tv/auth") == true)
    }

    @Test
    fun `awaiting user has no servers`() {
        val poll = json.decodeFromString(PlexLoginPoll.serializer(),
            """{"phase":"awaiting_user","servers":[],"pollAfterMs":2000}""")
        assertFalse(poll.isAuthorized)
        assertFalse(poll.isExpired)
        assertEquals(0, poll.servers.size)
    }

    @Test
    fun `authorized reply carries server address and token`() {
        val text = """{"phase":"authorized","servers":[{"machineId":"abc","name":"KiwiPlex","base":"http://10.0.0.188:32400","token":"tok-123","owned":true,"online":true,"httpsRequired":false,"productVersion":"1.41.2","lines":["https://10-0-0-188.xyz.plex.direct:32400"]}],"pollAfterMs":0}"""
        val poll = json.decodeFromString(PlexLoginPoll.serializer(), text)
        assertTrue(poll.isAuthorized)
        val server = poll.servers.single()
        assertEquals("KiwiPlex", server.name)
        assertEquals("http://10.0.0.188:32400", server.base)
        assertEquals("tok-123", server.token)
        assertEquals(listOf("https://10-0-0-188.xyz.plex.direct:32400"), server.lines)
    }

    @Test
    fun `expired reply is recognised`() {
        val poll = json.decodeFromString(PlexLoginPoll.serializer(),
            """{"phase":"expired","servers":[],"pollAfterMs":0}""")
        assertTrue(poll.isExpired)
    }

    @Test
    fun `error reply exposes string code`() {
        val text = """{"ok":false,"error":"This Plex login is not in progress","code":"SESSION_UNKNOWN","retryable":false}"""
        val envelope = json.decodeFromString(PlexEnvelopeTest.serializer(), text)
        assertFalse(envelope.ok)
        // 核心的错误码是字符串，不是通用 CoreEnvelope 的 Long。
        assertEquals("SESSION_UNKNOWN", envelope.code)
    }

    /** 和 PlexLogin 内部 `PlexEnvelope` 同形；单独定义以便直接测反序列化。 */
    @kotlinx.serialization.Serializable
    private data class PlexEnvelopeTest(
        val ok: Boolean,
        val data: PlexLoginStart? = null,
        val error: String? = null,
        val code: String? = null,
        val retryable: Boolean = false,
    )
}
