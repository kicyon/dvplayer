package com.dvplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 播放器标题规整：刮削占位的「（未命名）」「(未命名)」「未知」不算数。
 *
 * 口径照 Windows `PlayWindow.IsRealTitle`（含「未命名」或「未知」即占位）：
 * 飞牛服务端刮削失败自己写全角「（未命名）」，Emby / Jellyfin 核心层
 * 对空名条目兜半角「(未命名)」，展示前都要过滤，手机 / TV 共用这一份。
 */
class PlayerTitlesTest {

    @Test
    fun `空标题返回null`() {
        assertNull(PlayerTitles.realTitle(null))
        assertNull(PlayerTitles.realTitle(""))
        assertNull(PlayerTitles.realTitle("   "))
    }

    @Test
    fun `全角半角的未命名都被过滤`() {
        // 飞牛服务端刮削失败时写全角括号。
        assertNull(PlayerTitles.realTitle("（未命名）"))
        // Emby / Jellyfin 核心层 map_item 对空 name 兜半角括号。
        assertNull(PlayerTitles.realTitle("(未命名)"))
        assertNull(PlayerTitles.realTitle("未命名"))
    }

    @Test
    fun `未知占位同样被过滤`() {
        assertNull(PlayerTitles.realTitle("（未知）"))
        assertNull(PlayerTitles.realTitle("未知"))
    }

    @Test
    fun `占位判定是子串匹配与桌面端一致`() {
        // Windows IsRealTitle 用 Contains：命中即不算数，这里保持同一口径。
        assertNull(PlayerTitles.realTitle("刮削失败未命名"))
        assertNull(PlayerTitles.realTitle("未知地区纪实"))
    }

    @Test
    fun `真标题去首尾空白后原样返回`() {
        assertEquals("漫长的季节", PlayerTitles.realTitle(" 漫长的季节 "))
        assertEquals("第十八年前", PlayerTitles.realTitle("第十八年前"))
    }
}
