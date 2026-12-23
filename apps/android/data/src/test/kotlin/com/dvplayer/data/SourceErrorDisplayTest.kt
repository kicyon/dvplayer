package com.dvplayer.data

import com.dvplayer.core.SourceConnection
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 连接 / 登录错误的分类显示。
 *
 * 钉住两件口径：
 * 1. [friendlyError] 把认证类（密码错 / 令牌失效 / 无权限）和连接类
 *    （不可达 / 超时 / 拒绝 / DNS）分开收文案，密码错不再被归并成
 *    「连不上」一类连接失败文案；
 * 2. [sourceErrorSummary] 是卡片 / 行内共用的那一句：分类文案的首段，
 *    失败源不再一律显示「连接失败」。
 *
 * 文案形态取自核心真实输出：emby / jellyfin 的 read_body 把非 2xx 收成
 * `api error {status}: {服务器消息}`；飞牛是 `api error -2: …` 信封；
 * 多线路汇总是 hub login_one 的「N 条线路…」。
 */
class SourceErrorDisplayTest {

    @Test
    fun `auth failures map to credential wording`() {
        // emby / jellyfin：read_body 对 401 的结构化错误。
        assertEquals(
            "用户名或密码不对",
            friendlyError("api error 401: Invalid username or password"),
        )
        // 登录上下文补状态码的形态。
        assertEquals(
            "用户名或密码不对",
            friendlyError("Emby 登录失败（HTTP 403）：Forbidden"),
        )
        // reqwest 状态码语境。
        assertEquals(
            "用户名或密码不对",
            friendlyError("http error: HTTP status client error (401 Unauthorized) for url (http://a/x)"),
        )
    }

    @Test
    fun `fnos auth envelope maps to credential wording`() {
        // 飞牛信封 Auth Failed（密码错或令牌失效）。
        assertEquals(
            "用户名或密码不对或登录已失效",
            friendlyError("api error -2: 用户名或密码错误"),
        )
        // 无逗号：卡片摘要整句保留。
        assertEquals(
            "用户名或密码不对或登录已失效",
            sourceErrorSummary(conn("api error -2: 用户名或密码错误")),
        )
    }

    @Test
    fun `plex structured auth code maps to credential wording`() {
        assertEquals(
            "服务器拒绝了登录，请重新登录",
            friendlyError("Media source requires authentication"),
        )
    }

    @Test
    fun `connection failures keep connectivity wording`() {
        assertEquals(
            "连不上服务器，检查地址和网络",
            friendlyError(
                "http error: error sending request for url (http://a/x)" +
                    " <- client error (Request) <- operation timed out",
            ),
        )
        assertEquals(
            "服务器拒绝了连接",
            friendlyError("Connection refused (os error 61)"),
        )
        assertEquals(
            "域名解析失败",
            friendlyError("failed to lookup address information: No such host"),
        )
        assertEquals("连接失败", friendlyError(null))
        assertEquals("连接失败", friendlyError("   "))
    }

    @Test
    fun `port 401 in url is not mistaken for wrong password`() {
        // 连到 401 端口失败：状态码不在状态码语境里，不该报密码错。
        val text =
            "http error: error sending request for url (http://nas:401/x)" +
                " <- client error (Connect) <- tcp connect error <- Connection refused (os error 61)"
        assertEquals("连不上服务器，检查地址和网络", friendlyError(text))
    }

    @Test
    fun `mixed line aggregate keeps the auth class visible`() {
        // hub login_one 的混合汇总：认证 + 连接两类都报。
        val mixed =
            "2 条线路都没连上（1 条认证失败、1 条连接失败）：api error 401: Invalid username or password"
        assertEquals("用户名或密码不对", sourceErrorSummary(conn(mixed)))
        // 全认证汇总。
        assertEquals(
            "用户名或密码不对或登录已失效",
            sourceErrorSummary(conn("2 条线路都登录失败：api error -2: 用户名或密码错误")),
        )
        // 全连接汇总：仍是连接文案。
        assertEquals(
            "连不上服务器",
            sourceErrorSummary(
                conn("2 条线路都连不上：http error: error sending request for url (http://a/x) <- operation timed out"),
            ),
        )
    }

    @Test
    fun `error line shows while reconnecting and hides when connected`() {
        // 重连中（busy）失败原因照显示：整页灰的时候也要看得到原因。
        assertEquals(
            "用户名或密码不对",
            sourceErrorLine(conn("api error 401: Invalid username or password")),
        )
        // 连上了不给错误行（延迟行接管同一位置）。
        assertEquals(
            null,
            sourceErrorLine(
                SourceConnection(
                    id = "s1",
                    name = "源",
                    kind = "emby",
                    ok = true,
                    latencyMs = 35,
                ),
            ),
        )
        // 还没有连接结果（未连接）：不给。
        assertEquals(null, sourceErrorLine(null))
        // 离线索引算已连接：不给错误行。
        assertEquals(
            null,
            sourceErrorLine(
                SourceConnection(
                    id = "s1",
                    name = "源",
                    kind = "p115",
                    ok = false,
                    offlineIndex = true,
                    error = "NETWORK_UNAVAILABLE: offline",
                ),
            ),
        )
    }

    private fun conn(error: String?) = SourceConnection(
        id = "s1",
        name = "源",
        kind = "emby",
        ok = false,
        error = error,
    )
}