package com.dvplayer.ui.phone.danmaku

import com.dvplayer.core.DanmakuSettings
import com.dvplayer.core.DanmakuSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DanmakuAccessPolicyTest {

    @Test
    fun `内置源缺凭据时跳过`() {
        val settings = DanmakuSettings(enabled = true)
        assertEquals(
            DanmakuAccess.SkipMissingBuiltInCredential,
            DanmakuAccessPolicy.resolve(settings, "", ""),
        )
    }

    @Test
    fun `内置源有凭据时签名`() {
        val settings = DanmakuSettings(enabled = true)
        assertEquals(
            DanmakuAccess.Send("app", "secret"),
            DanmakuAccessPolicy.resolve(settings, "app", "secret"),
        )
    }

    @Test
    fun `自定义源不需要内置凭据且不混用`() {
        val custom = DanmakuSource("自建", "http://10.0.0.2:9321/TOKEN")
        val settings = DanmakuSettings(
            enabled = true,
            customSources = listOf(custom),
            sourceUrl = custom.url,
        )
        // 即使打包时注入了内置凭据，也不签给自定义地址。
        assertEquals(
            DanmakuAccess.Send("", ""),
            DanmakuAccessPolicy.resolve(settings, "app", "secret"),
        )
        assertEquals(
            DanmakuAccess.Send("", ""),
            DanmakuAccessPolicy.resolve(settings, "", ""),
        )
    }

    @Test
    fun `自定义源停用后回落内置源仍要凭据`() {
        val custom = DanmakuSource("自建", "http://10.0.0.2:9321/TOKEN")
        val settings = DanmakuSettings(
            enabled = true,
            customSources = listOf(custom.copy(enabled = false)),
            sourceUrl = custom.url,
        )
        assertEquals(DanmakuSettings.BUILT_IN_URL, settings.activeSourceUrl)
        assertEquals(
            DanmakuAccess.SkipMissingBuiltInCredential,
            DanmakuAccessPolicy.resolve(settings, "", ""),
        )
    }

    @Test
    fun `显示与否同时看总开关和本集开关`() {
        val master = DanmakuSettings(enabled = true)
        assertTrue(master.isVisible(itemEnabled = true))
        assertFalse(master.isVisible(itemEnabled = false))
        val masterOff = DanmakuSettings(enabled = false)
        assertFalse(masterOff.isVisible(itemEnabled = true))
        assertFalse(masterOff.isVisible(itemEnabled = false))
    }

    @Test
    fun `显示重置不动总开关和源`() {
        val custom = DanmakuSource("自建", "http://10.0.0.2:9321/TOKEN")
        val settings = DanmakuSettings(
            enabled = true,
            areaPercent = 30,
            fontPercent = 150,
            fixedToScroll = true,
            customSources = listOf(custom),
            sourceUrl = custom.url,
            blockKeywords = listOf("剧透"),
        )
        val reset = settings.resetDisplay()
        assertTrue(reset.enabled)
        assertEquals(custom.url, reset.sourceUrl)
        assertEquals(listOf("剧透"), reset.blockKeywords)
        assertEquals(50, reset.areaPercent)
        assertEquals(100, reset.fontPercent)
        assertFalse(reset.fixedToScroll)
    }
}
