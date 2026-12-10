package com.dvplayer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleStyleTest {
    @Test
    fun `defaults match the other platforms`() {
        val style = SubtitleStyle()
        assertEquals("", style.font)
        assertEquals(1.0, style.size, 0.0001)
        assertFalse(style.bold)
        assertEquals(1.0, style.opacity, 0.0001)
        assertEquals(SubtitlePreset.DEFAULT, style.preset)
        assertEquals(1.65, style.outlineSize, 0.0001)
        assertEquals("#FF000000", style.outlineColor)
        assertEquals(0.0, style.shadowOffset, 0.0001)
        assertEquals(0.0, style.shadowSize, 0.0001)
        assertEquals("#80000000", style.shadowColor)
        assertFalse(style.assOverride)
        assertEquals(100.0, style.position, 0.0001)
        assertEquals(0.8, style.secondaryRatio, 0.0001)
        assertEquals(90.0, style.secondaryPosition, 0.0001)
    }

    @Test
    fun `preset only changes outline and shadow`() {
        var style = SubtitleStyle(
            font = "serif", size = 1.25, bold = true, opacity = 0.75,
            assOverride = true, position = 80.0, secondaryRatio = 0.7,
            secondaryPosition = 70.0,
        ).applying(SubtitlePreset.OUTLINE)
        assertEquals(SubtitlePreset.OUTLINE, style.preset)
        assertEquals(2.5, style.outlineSize, 0.0001)
        assertEquals(0.0, style.shadowOffset, 0.0001)
        assertEquals("serif", style.font)
        assertEquals(1.25, style.size, 0.0001)
        assertTrue(style.bold)
        assertEquals(0.75, style.opacity, 0.0001)
        assertTrue(style.assOverride)

        style = style.applying(SubtitlePreset.SHADOW)
        assertEquals(SubtitlePreset.SHADOW, style.preset)
        assertEquals(0.0, style.outlineSize, 0.0001)
        assertEquals(2.5, style.shadowOffset, 0.0001)
        assertEquals(2.0, style.shadowSize, 0.0001)
        assertEquals("#B3000000", style.shadowColor)
        assertEquals(1.25, style.size, 0.0001)
    }

    @Test
    fun `normalization clamps bad values and colors`() {
        val style = SubtitleStyle(
            font = "comic-sans", size = 9.0, opacity = -1.0,
            outlineSize = -4.0, outlineColor = "red",
            shadowOffset = 99.0, shadowSize = -2.0, shadowColor = "#12",
            position = 200.0, secondaryRatio = 0.0, secondaryPosition = -20.0,
        ).normalized()
        assertEquals("", style.font)
        assertEquals(SubtitleStyle.MAX_SIZE, style.size, 0.0001)
        assertEquals(SubtitleStyle.MIN_OPACITY, style.opacity, 0.0001)
        assertEquals(0.0, style.outlineSize, 0.0001)
        assertEquals("#FF000000", style.outlineColor)
        assertEquals(SubtitleStyle.MAX_SHADOW_OFFSET, style.shadowOffset, 0.0001)
        assertEquals(0.0, style.shadowSize, 0.0001)
        assertEquals("#80000000", style.shadowColor)
        assertEquals(100.0, style.position, 0.0001)
        assertEquals(SubtitleStyle.MIN_SECONDARY_RATIO, style.secondaryRatio, 0.0001)
        assertEquals(0.0, style.secondaryPosition, 0.0001)
    }

    @Test
    fun `codec falls back per missing or corrupt field`() {
        val style = SubtitleStyleCodec.decode(
            mapOf(
                "font" to 7,
                "size" to "big",
                "bold" to true,
                "opacity" to -3,
                "preset" to "striped",
                "outlineSize" to 2.25,
                "outlineColor" to "not-a-color",
                "shadowOffset" to "far",
                "shadowSize" to 1.5,
                "shadowColor" to "#99FFFFFF",
                "assOverride" to true,
                "position" to 40.0,
                "secondaryRatio" to 0.5,
                "secondaryPosition" to 30,
            ),
        )
        assertEquals("", style.font)
        assertEquals(1.0, style.size, 0.0001)
        assertTrue(style.bold)
        assertEquals(SubtitleStyle.MIN_OPACITY, style.opacity, 0.0001)
        assertEquals(SubtitlePreset.DEFAULT, style.preset)
        assertEquals(2.25, style.outlineSize, 0.0001)
        assertEquals("#FF000000", style.outlineColor)
        assertEquals(0.0, style.shadowOffset, 0.0001)
        assertEquals(1.5, style.shadowSize, 0.0001)
        assertEquals("#99FFFFFF", style.shadowColor)
        assertTrue(style.assOverride)
        assertEquals(40.0, style.position, 0.0001)
        assertEquals(0.5, style.secondaryRatio, 0.0001)
        assertEquals(30.0, style.secondaryPosition, 0.0001)
    }

    @Test
    fun `empty prefs decode to defaults`() {
        assertEquals(SubtitleStyle(), SubtitleStyleCodec.decode(emptyMap()))
        assertEquals(SubtitleStyle(), SubtitleStyleCodec.decode(mapOf("size" to "not-a-number")))
    }

    @Test
    fun `codec round trips every field`() {
        val style = SubtitleStyle(
            font = "mono", size = 1.3, bold = true, opacity = 0.6,
            preset = SubtitlePreset.SHADOW, outlineSize = 0.25,
            outlineColor = "#FF8E8E93", shadowOffset = 3.0, shadowSize = 1.5,
            shadowColor = "#990A84FF", assOverride = true, position = 88.0,
            secondaryRatio = 0.65, secondaryPosition = 60.0,
        )
        assertEquals(style, SubtitleStyleCodec.decode(SubtitleStyleCodec.encode(style)))
    }

    @Test
    fun `color parsing uses aarrggbb`() {
        assertEquals("#80FFFFFF", SubtitleColor.white(0.5))
        assertEquals("#80FF0000", SubtitleColor.parse("#80FF0000")?.hex)
        assertEquals("#FF00FF00", SubtitleColor.parse("00FF00")?.hex)
        assertNull(SubtitleColor.parse("nope"))
        assertNull(SubtitleColor.parse("#12345"))
    }
}
