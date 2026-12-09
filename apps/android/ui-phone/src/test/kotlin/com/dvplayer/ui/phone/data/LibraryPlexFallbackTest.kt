package com.dvplayer.ui.phone.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plex 回退图的三端统一判据：拼贴未启用 + plex → 回退图。
 *
 * 回归背景：Android 原来用「封面 key 为空」当判据，而 connecting /
 * reconnecting / 源未就绪时 key 也为空——拼贴开着也会闪过回退图，
 * 与 macOS（!collage.enabled）、Windows（!options.Enabled）漂移。
 */
class LibraryPlexFallbackTest {
    @Test
    fun `collage disabled on a plex source shows the fallback`() {
        assertTrue(usePlexLibraryFallback(false, "plex"))
    }

    @Test
    fun `collage enabled never shows the fallback even on plex`() {
        // 拼贴开着时连接中 / 未就绪都不该出回退图，等拼贴封面出来或走原兜底。
        assertFalse(usePlexLibraryFallback(true, "plex"))
    }

    @Test
    fun `non plex sources never show the fallback`() {
        assertFalse(usePlexLibraryFallback(false, "emby"))
        assertFalse(usePlexLibraryFallback(false, "jellyfin"))
        assertFalse(usePlexLibraryFallback(false, ""))
        assertFalse(usePlexLibraryFallback(false, null))
    }

    @Test
    fun `source kind match is case insensitive`() {
        assertTrue(usePlexLibraryFallback(false, "Plex"))
        assertTrue(usePlexLibraryFallback(false, "PLEX"))
    }
}
