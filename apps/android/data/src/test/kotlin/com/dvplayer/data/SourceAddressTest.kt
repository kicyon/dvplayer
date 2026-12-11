package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 地址栏的解析 / 拼装。
 *
 * 关键回归点：逐字符输入完整 URL 时不能中途拆分（`192.168.1.1` + `:8` 拆走端口后
 * 后面的 `096` 会接回主机栏），所以拆分只在整段粘贴时发生，保存前再用 [SourceAddress.compose]
 * 把主机栏里残留的协议 / 端口统一收干净。
 */
class SourceAddressTest {

    @Test
    fun `完整地址拆成三要素`() {
        val parts = SourceAddress.parse("https://speedtest.ydnkj.com:8443/web/index.html")
        assertNotNull(parts)
        assertEquals("https", parts!!.scheme)
        assertEquals("speedtest.ydnkj.com", parts.host)
        assertEquals(8443, parts.port)
    }

    @Test
    fun `没有协议时用兜底协议`() {
        val parts = SourceAddress.parse("192.168.1.10:8096")!!
        assertEquals("http", parts.scheme)
        assertEquals("192.168.1.10", parts.host)
        assertEquals(8096, parts.port)
    }

    @Test
    fun `裸域名和 IP 也能解析`() {
        assertEquals("media.example.com", SourceAddress.parse("media.example.com")!!.host)
        assertNull(SourceAddress.parse("192.168.1.10")!!.port)
    }

    @Test
    fun `IPv6 字面量`() {
        val parts = SourceAddress.parse("[::1]:8096")!!
        assertEquals("::1", parts.host)
        assertEquals(8096, parts.port)
        // 拼回去要带方括号，否则冒号会被当成端口分隔。
        assertEquals("http://[::1]:8096", parts.toUrl())
    }

    @Test
    fun `粘贴带路径的地址只留主机和端口`() {
        assertEquals("http://192.168.1.10:8096", SourceAddress.parse("http://192.168.1.10:8096/apps/emby")!!.toUrl())
    }

    @Test
    fun `只在整段地址时才拆`() {
        assertTrue(SourceAddress.shouldSplit("https://media.example.com"))
        assertTrue(SourceAddress.shouldSplit("192.168.1.10:8096"))
        assertTrue(SourceAddress.shouldSplit("[::1]:8096"))
        assertTrue(SourceAddress.shouldSplit("media.example.com:8005"))
    }

    @Test
    fun `逐字符输入的中途形态不拆`() {
        // 敲 `https:` 时冒号后还没有端口，不能把 `https:` 当主机。
        assertFalse(SourceAddress.shouldSplit("https:"))
        assertFalse(SourceAddress.shouldSplit("http:/"))
        assertFalse(SourceAddress.shouldSplit("192.168.1.1:"))
        assertFalse(SourceAddress.shouldSplit("192.168.1.10"))
    }

    @Test
    fun `只剩冒号的写法不算地址`() {
        // 主机加了个空端口，或者 IPv6 没写方括号，都连不上，别拼成怪 URL。
        assertNull(SourceAddress.parse("10.0.0.5:"))
        assertNull(SourceAddress.parse("::1"))
    }

    @Test
    fun `三栏拼装`() {
        assertEquals("http://192.168.1.10:8096", SourceAddress.compose("http", "192.168.1.10", "8096"))
        assertEquals("http://192.168.1.10", SourceAddress.compose("http", "192.168.1.10", ""))
        assertEquals("https://media.example.com", SourceAddress.compose("https", "media.example.com", ""))
    }

    @Test
    fun `主机栏残留的协议和端口在保存时收干净`() {
        // 逐字符敲完整 URL 后，文本整段留在主机栏里。
        assertEquals("http://192.168.1.10:8096", SourceAddress.compose("https", "http://192.168.1.10:8096", ""))
        // 端口栏是用户最后的选择，优先于主机栏里的端口。
        assertEquals("http://192.168.1.10:8443", SourceAddress.compose("https", "http://192.168.1.10:8096", "8443"))
    }

    @Test
    fun `默认端口`() {
        assertEquals(8096, SourceAddress.defaultPort("emby"))
        assertEquals(8096, SourceAddress.defaultPort("jellyfin"))
        assertEquals(8005, SourceAddress.defaultPort("fnos"))
        assertEquals(8005, SourceAddress.defaultPort("feiniu"))
        assertNull(SourceAddress.defaultPort("local"))
    }

    @Test
    fun `新建时端口留空补类型默认端口`() {
        assertEquals("http://192.168.1.10:8096", SourceAddress.compose("http", "192.168.1.10", "", 8096))
        assertEquals("http://192.168.1.10:9000", SourceAddress.compose("http", "192.168.1.10", "9000", 8096))
        // 编辑时 fallbackPort 传 null：留空就真的不带端口（老配置的 80 / 443 反代不被改掉）。
        assertEquals("http://192.168.1.10", SourceAddress.compose("http", "192.168.1.10", "", null))
    }

    @Test
    fun `多线路只对 HTTP 服务器源生效`() {
        assertTrue(SourceAddress.supportsLines("fnos"))
        assertTrue(SourceAddress.supportsLines("feiniu"))
        assertTrue(SourceAddress.supportsLines("emby"))
        assertTrue(SourceAddress.supportsLines("Emby"))
        assertTrue(SourceAddress.supportsLines("jellyfin"))
        assertFalse(SourceAddress.supportsLines("local"))
        assertFalse(SourceAddress.supportsLines("smb"))
    }

    @Test
    fun `校验拦得住的写法`() {
        assertNotNull(SourceAddress.validate("192.168.1.300", ""))
        assertNotNull(SourceAddress.validate("192.168.1.10", "70000"))
        assertNotNull(SourceAddress.validate("192.168.1.10", "abc"))
        assertNull(SourceAddress.validate("192.168.1.10", "8096"))
        assertNull(SourceAddress.validate("http://192.168.1.10:8096", ""))
    }
}
