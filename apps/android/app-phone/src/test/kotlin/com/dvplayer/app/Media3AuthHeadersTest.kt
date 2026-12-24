package com.dvplayer.app

import com.dvplayer.core.HttpHeader
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Media3 源鉴权头透传（[media3AuthHeaders]）的映射测试。
 *
 * 回归背景：手机播放会话曾只给 mpv 设 `http-header-fields`，Media3 路径从不
 * 挂鉴权头——Emby 源缺 X-Emby-Token 被源站 401，Media3 内核 2/2 起播失败。
 * TV 端会话一直有对应调用，手机镜像补齐。
 */
class Media3AuthHeadersTest {

    @Test
    fun `有头时按 name-value 成对透传且保序`() {
        val out = media3AuthHeaders(
            listOf(
                HttpHeader("X-Emby-Token", "token-value"),
                HttpHeader("X-Emby-Device", "DvPlayer"),
            ),
        )
        assertEquals(
            listOf("X-Emby-Token" to "token-value", "X-Emby-Device" to "DvPlayer"),
            out,
        )
    }

    @Test
    fun `无头时为空列表`() {
        // 空列表传给 setHttpHeaders 是 no-op（保持数据源默认行为），不会误清默认头。
        assertEquals(emptyList<Pair<String, String>>(), media3AuthHeaders(emptyList()))
    }
}