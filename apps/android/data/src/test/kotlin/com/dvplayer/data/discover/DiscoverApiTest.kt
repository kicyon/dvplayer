package com.dvplayer.data.discover

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoverApiTest {

    @Test
    fun `normalize title drops bracket season and punctuation`() {
        assertEquals("可能的爱", DiscoverApi.normalizeTitle("可能的爱（2026）"))
        assertEquals("三界婚书二胎夫君是真神", DiscoverApi.normalizeTitle("三界婚书，二胎夫君是真神 第2季"))
        // 大小写 / 全角空格也归一，跨源去重才稳。
        assertEquals("spiderman", DiscoverApi.normalizeTitle("　Spider-Man　"))
    }

    @Test
    fun `match key separates movie and tv`() {
        assertEquals("可能的爱#movie", DiscoverApi.matchKey("可能的爱（2026）", DiscoverKind.Movie))
        assertEquals("可能的爱#tv", DiscoverApi.matchKey("可能的爱（2026）", DiscoverKind.Tv))
    }

    @Test
    fun `proxy accepts bare host port and socks5`() {
        assertNull(DiscoverApi.parseProxy("  "))
        val http = DiscoverApi.parseProxy("127.0.0.1:7897")!!
        assertEquals(java.net.Proxy.Type.HTTP, http.type())
        assertEquals(7897, (http.address() as java.net.InetSocketAddress).port)

        val socks = DiscoverApi.parseProxy("socks5://example.com:1080")!!
        assertEquals(java.net.Proxy.Type.SOCKS, socks.type())
        assertEquals("example.com", (socks.address() as java.net.InetSocketAddress).hostString)
    }

    @Test
    fun `douban poster is upgraded to large`() {
        assertTrue(
            DiscoverApi.upgradeDoubanImage(
                "https://img9.doubanio.com/view/photo/s_ratio_poster/public/p1.jpg",
            ).contains("/view/photo/l/public/"),
        )
        assertTrue(
            DiscoverApi.upgradeDoubanImage(
                "https://img9.doubanio.com/view/photo/m_ratio_poster/public/p1.jpg",
            ).contains("/view/photo/l/public/"),
        )
    }
}
